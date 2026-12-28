package com.grader.grading;

import com.alibaba.fastjson2.JSON;
import com.alibaba.fastjson2.JSONObject;
import com.grader.answercard.AnswerCardContext;
import com.grader.answercard.AnswerCardCrop;
import com.grader.answercard.AnswerCardLayout;
import com.grader.answercard.AnswerCardProcessor;
import com.grader.answercard.ImageToolbox;
import com.grader.common.BizException;
import com.grader.common.FlowCancelledException;
import com.grader.config.GraderProperties;
import com.grader.service.FlowCancelService;
import com.grader.file.FileStorageService;
import com.grader.llm.ChatResult;
import com.grader.llm.ModelClient;
import com.grader.llm.ModelUsageTracker;
import com.grader.llm.prompts.GradingPrompts;
import com.grader.llm.prompts.PaperPrompts;
import com.grader.model.Statuses;
import com.grader.model.entity.GradingTask;
import com.grader.model.entity.HomeworkGroup;
import com.grader.model.entity.QuestionResult;
import com.grader.model.entity.TaskPage;
import com.grader.paper.PaperAnalysisResult;
import com.grader.paper.PaperAnalysisService;
import com.grader.paper.PaperQuestionIndex;
import com.grader.repository.ExportPackageRepository;
import com.grader.repository.GradingTaskRepository;
import com.grader.repository.HomeworkGroupRepository;
import com.grader.repository.QuestionResultRepository;
import com.grader.repository.TaskPageRepository;
import jakarta.annotation.Resource;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.apache.commons.lang3.StringUtils;
import org.springframework.stereotype.Service;

import javax.imageio.ImageIO;
import java.awt.Color;
import java.awt.Font;
import java.awt.Graphics2D;
import java.awt.image.BufferedImage;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.Executor;

/**
 * 批改主流程编排：作业分组 → 逐组模型批改 → 坐标定位 → 标注图 → 状态聚合 → 失败重试。
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class GradingService {

    private static final Object TASK_STATUS_LOCK = new Object();

    private final GradingTaskRepository taskRepository;
    private final TaskPageRepository pageRepository;
    private final HomeworkGroupRepository groupRepository;
    private final QuestionResultRepository questionResultRepository;
    private final ExportPackageRepository exportPackageRepository;
    private final FileStorageService storage;
    private final ModelClient modelClient;
    private final PaperAnalysisService paperAnalysisService;
    private final LocationService locationService;
    private final AnnotationService annotationService;
    private final AnswerCardProcessor answerCardProcessor;
    private final FlowCancelService flowCancelService;
    private final GraderProperties properties;

    @Resource(name = "gradingExecutor")
    private Executor gradingExecutor;

    // ------------------------------------------------------------------ 启动 / 重试

    /**
     * 开始批改：按“每份页数”把答卷页分组为作业1、作业2…，并异步逐组批改。
     */
    public Map<String, Object> startGrading(Long taskId) {
        GradingTask task = requireTask(taskId);
        if (Statuses.TASK_GRADING.equals(task.getStatus())) {
            throw new BizException("任务正在批改中，请稍候");
        }
        if (task.getPerPaperPages() < 1) {
            throw new BizException("每份页数必须大于 0");
        }
        List<TaskPage> answerPages = pageRepository
                .findByTaskIdAndRoleOrderByPageNoAsc(taskId, Statuses.ROLE_ANSWER);
        if (answerPages.isEmpty()) {
            throw new BizException("请先上传答卷");
        }
        // 答题卡模式必须基于原卷分析结果批改；原卷（非答题卡模式）不需要
        if (Statuses.isAnswerSheetType(task.getAnswerType())) {
            requirePaperIndexForAnswerSheet(task);
        }
        // 清空旧的作业组、批改结果与导出包
        questionResultRepository.deleteByTaskId(taskId);
        groupRepository.deleteByTaskId(taskId);
        exportPackageRepository.deleteByTaskId(taskId);
        storage.deleteRecursively(storage.taskDir(taskId).resolve("groups"));
        storage.deleteRecursively(storage.taskDir(taskId).resolve("exports"));

        int totalPages = answerPages.size();
        int perPages = task.getPerPaperPages();
        List<HomeworkGroup> groups = new ArrayList<>();
        int seq = 0;
        for (int start = 1; start <= totalPages; start += perPages) {
            seq++;
            int end = Math.min(totalPages, start + perPages - 1);
            HomeworkGroup group = new HomeworkGroup();
            group.setTaskId(taskId);
            group.setSeqNo(seq);
            group.setStartPageNo(start);
            group.setEndPageNo(end);
            group.setPageCount(end - start + 1);
            group.setStatus(Statuses.GROUP_PENDING);
            groups.add(group);
        }
        groupRepository.saveAll(groups);

        task.setStatus(Statuses.TASK_GRADING);
        taskRepository.save(task);

        for (HomeworkGroup group : groups) {
            submitGroup(group.getId());
        }
        log.info("[批改] 任务已开始：taskId={}, 答卷页数={}, 每份页数={}, 作业组数={}",
                taskId, totalPages, perPages, groups.size());
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("taskId", taskId);
        out.put("totalPages", totalPages);
        out.put("perPaperPages", perPages);
        out.put("groupCount", groups.size());
        out.put("status", task.getStatus());
        return out;
    }

    /** 重试单个作业组 */
    public Map<String, Object> retryGroup(Long groupId) {
        HomeworkGroup group = requireGroup(groupId);
        if (Statuses.GROUP_GRADING.equals(group.getStatus())) {
            throw new BizException("该作业正在批改中，请稍候");
        }
        GradingTask task = requireTask(group.getTaskId());
        if (Statuses.isAnswerSheetType(task.getAnswerType())) {
            requirePaperIndexForAnswerSheet(task);
        }
        group.setStatus(Statuses.GROUP_PENDING);
        group.setErrorMessage(null);
        // 人工触发重试视为新一轮，重置尝试次数以获得完整重试机会
        group.setAttempts(0);
        groupRepository.save(group);
        task.setStatus(Statuses.TASK_GRADING);
        taskRepository.save(task);
        submitGroup(groupId);
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("groupId", groupId);
        out.put("status", group.getStatus());
        return out;
    }

    /**
     * 终止某任务的整个批改流程：置终止标记并中断运行中的作业线程，
     * 未开始的作业组直接置为已终止；已完成的作业组结果保留。
     */
    public void cancelGrading(Long taskId) {
        synchronized (TASK_STATUS_LOCK) {
            GradingTask task = requireTask(taskId);
            if (!Statuses.TASK_GRADING.equals(task.getStatus())) {
                throw new BizException("当前没有正在进行的批改");
            }
            flowCancelService.cancel(FlowCancelService.FlowType.GRADING, taskId, true);
            task.setStatus(Statuses.TASK_CANCELLED);
            taskRepository.save(task);
            List<HomeworkGroup> groups = groupRepository.findByTaskIdOrderBySeqNoAsc(taskId);
            for (HomeworkGroup group : groups) {
                if (Statuses.GROUP_PENDING.equals(group.getStatus())
                        || Statuses.GROUP_GRADING.equals(group.getStatus())) {
                    group.setStatus(Statuses.GROUP_CANCELLED);
                    group.setErrorMessage("已终止");
                }
            }
            groupRepository.saveAll(groups);
        }
        log.info("[批改] 用户终止任务批改：taskId={}", taskId);
    }

    private void submitGroup(Long groupId) {
        gradingExecutor.execute(() -> gradeGroupSafely(groupId));
    }

    // ------------------------------------------------------------------ 单组批改

    private void gradeGroupSafely(Long groupId) {
        HomeworkGroup group = requireGroup(groupId);
        Long taskId = group.getTaskId();
        long startMs = System.currentTimeMillis();
        FlowCancelService.CancelToken token = flowCancelService.register(
                FlowCancelService.FlowType.GRADING, taskId, "group-" + groupId);
        ModelUsageTracker.Context usageContext = ModelUsageTracker.begin();
        try {
            int maxAttempts = Math.max(1, properties.getGrading().getMaxAttempts());
            Exception lastError = null;
            while (true) {
                if (isTaskCancelled(taskId, token)) {
                    markGroupCancelled(groupId);
                    return;
                }
                HomeworkGroup current = requireGroup(groupId);
                int attempts = current.getAttempts() + 1;
                current.setAttempts(attempts);
                current.setStatus(Statuses.GROUP_GRADING);
                current.setErrorMessage(null);
                groupRepository.save(current);
                try {
                    gradeGroupOnce(groupId, token);
                    return;
                } catch (Exception e) {
                    if (flowCancelService.isCancelled(token) || e instanceof FlowCancelledException
                            || isTaskCancelled(taskId, token)) {
                        log.info("[批改] 作业批改已终止：taskId={}, 作业={}, groupId={}",
                                taskId, current.getSeqNo(), groupId);
                        markGroupCancelled(groupId);
                        return;
                    }
                    lastError = e;
                    log.error("[批改] 作业批改失败：taskId={}, 作业={}, 第{}次尝试, 原因={}",
                            taskId, current.getSeqNo(), attempts, e.getMessage(), e);
                    if (attempts >= maxAttempts) {
                        break;
                    }
                    sleepQuietly(properties.getGrading().getRetryBackoffMs());
                }
            }
            if (isTaskCancelled(taskId, token)) {
                markGroupCancelled(groupId);
                return;
            }
            HomeworkGroup failed = requireGroup(groupId);
            failed.setStatus(Statuses.GROUP_FAILED);
            failed.setErrorMessage(lastError == null ? "批改失败" : truncate(lastError.getMessage(), 1500));
            groupRepository.save(failed);
        } finally {
            long elapsedMs = System.currentTimeMillis() - startMs;
            ModelUsageTracker.Snapshot snapshot = ModelUsageTracker.snapshot(usageContext);
            ModelUsageTracker.end(usageContext);
            try {
                persistGroupMetrics(groupId, elapsedMs, snapshot);
            } catch (Exception e) {
                log.warn("[批改] 回写作业耗时/费用统计失败：groupId={}, 原因={}", groupId, e.getMessage());
            } finally {
                flowCancelService.unregister(token);
                try {
                    afterGroupFinished(taskId);
                } catch (Exception e) {
                    log.warn("[批改] 任务状态聚合失败：taskId={}, 原因={}", taskId, e.getMessage());
                }
            }
        }
    }

    private void persistGroupMetrics(Long groupId, long elapsedMs, ModelUsageTracker.Snapshot snapshot) {
        HomeworkGroup latest = requireGroup(groupId);
        latest.setElapsedMs(elapsedMs);
        latest.setInputTokens(snapshot.inputTokens());
        latest.setOutputTokens(snapshot.outputTokens());
        latest.setTotalTokens(snapshot.totalTokens());
        latest.setTokenCost(snapshot.cost());
        latest.setModelCallCount((int) Math.min(Integer.MAX_VALUE, snapshot.callCount()));
        groupRepository.save(latest);
    }

    private boolean isTaskCancelled(Long taskId, FlowCancelService.CancelToken token) {
        if (flowCancelService.isCancelled(token)) {
            return true;
        }
        GradingTask task = taskRepository.findById(taskId).orElse(null);
        return task != null && Statuses.TASK_CANCELLED.equals(task.getStatus());
    }

    private void markGroupCancelled(Long groupId) {
        HomeworkGroup cancelled = requireGroup(groupId);
        if (!Statuses.GROUP_GRADED.equals(cancelled.getStatus())) {
            cancelled.setStatus(Statuses.GROUP_CANCELLED);
            cancelled.setErrorMessage("已终止");
            groupRepository.save(cancelled);
        }
    }

    private void checkCancelled(Long taskId, FlowCancelService.CancelToken token) {
        if (token != null && flowCancelService.isCancelled(token)) {
            throw new FlowCancelledException("批改已终止");
        }
        if (taskId != null) {
            GradingTask task = taskRepository.findById(taskId).orElse(null);
            if (task != null && Statuses.TASK_CANCELLED.equals(task.getStatus())) {
                throw new FlowCancelledException("批改已终止");
            }
        }
    }

    private void gradeGroupOnce(Long groupId, FlowCancelService.CancelToken token) {
        HomeworkGroup group = requireGroup(groupId);
        Long taskId = group.getTaskId();
        GradingTask task = requireTask(taskId);
        checkCancelled(taskId, token);
        List<TaskPage> allAnswerPages = pageRepository
                .findByTaskIdAndRoleOrderByPageNoAsc(taskId, Statuses.ROLE_ANSWER);
        List<TaskPage> groupPages = allAnswerPages.stream()
                .filter(p -> p.getPageNo() >= group.getStartPageNo() && p.getPageNo() <= group.getEndPageNo())
                .sorted(Comparator.comparingInt(TaskPage::getPageNo))
                .toList();
        if (groupPages.isEmpty()) {
            throw new IllegalStateException("作业组没有对应的答卷页");
        }
        List<String> pagePaths = groupPages.stream()
                .map(p -> storage.resolve(p.getStoragePath()).toString())
                .toList();
        int pageCount = groupPages.size();

        // 作答类型决定批改模式：
        // 答题卡 = 基于原卷题目清单批改；原卷 = 非答题卡模式，统一使用单轮合并分析提示词
        boolean paperBased = Statuses.isAnswerSheetType(task.getAnswerType());
        PaperQuestionIndex index = null;
        AnswerCardContext cardContext = new AnswerCardContext();
        if (paperBased) {
            PaperAnalysisResult paperResult = paperAnalysisService.loadResult(taskId);
            index = PaperQuestionIndex.from(paperResult);
            if (paperResult == null || index.items().isEmpty()) {
                throw new IllegalStateException("答题卡模式缺少原卷分析结果，请先上传试卷原卷并等待分析完成");
            }
            // 答题卡前置处理：涂卡区检测裁切 + 填涂提取 + 印刷题号映射
            cardContext = answerCardProcessor.prepare(groupPages, index);
            checkCancelled(taskId, token);
        }

        List<GradeItem> items;
        if (paperBased) {
            // 答题卡模式优先按区块分路批改（涂卡选择题 / 区块裁切 / 剩余题目）；
            // 不适用分路（未检出可用版面）或分路全部失败时回退单次整卷批改
            items = tryGradeByRoutes(taskId, token, index, pagePaths, pageCount, cardContext);
            if (items == null) {
                items = callGradingModel(true, index, pagePaths, pageCount, cardContext);
            }
            checkCancelled(taskId, token);
            items = reconcileWithPaper(index, items, pageCount);
            applyChoiceAnswers(items, cardContext);
            checkCancelled(taskId, token);
        } else {
            items = callGradingModel(false, index, pagePaths, pageCount, cardContext);
            checkCancelled(taskId, token);
        }

        // 落库批改结果
        questionResultRepository.deleteByGroupId(groupId);
        List<QuestionResult> saved = new ArrayList<>();
        int seq = 0;
        for (GradeItem item : items) {
            seq++;
            QuestionResult q = new QuestionResult();
            q.setGroupId(groupId);
            q.setTaskId(taskId);
            q.setSeqNo(seq);
            q.setQuestionId(StringUtils.defaultIfBlank(item.getQuestionId(), "q" + seq));
            q.setQuestionNo(StringUtils.defaultString(item.getQuestionNo()));
            q.setQuestionText(StringUtils.defaultString(item.getQuestionText()));
            q.setQuestionType(StringUtils.defaultString(item.getQuestionType()));
            q.setStandardAnswer(StringUtils.defaultString(item.getStandardAnswer()));
            q.setStudentAnswer(StringUtils.defaultString(item.getStudentAnswer()));
            q.setSolution(StringUtils.defaultString(item.getSolution()));
            q.setGradingSuggestion(StringUtils.defaultString(item.getGradingSuggestion()));
            q.setVerdict(item.getVerdict());
            q.setIsCorrect(item.getIsCorrect());
            q.setQuestionScore(item.getQuestionScore());
            q.setAnswerScore(item.getAnswerScore());
            q.setAnswerAnalysis(StringUtils.defaultString(item.getAnswerAnalysis()));
            q.setErrorAnalysis(StringUtils.defaultString(item.getErrorAnalysis()));
            q.setPageNo(clampPage(item.getPageNumber(), pageCount));
            q.setQBbox(item.getQBbox());
            q.setABbox(item.getABbox());
            saved.add(q);
        }
        saved = questionResultRepository.saveAll(saved);

        // 留痕定位（失败不阻塞）
        checkCancelled(taskId, token);
        try {
            locationService.locate(group, groupPages, saved, cardContext);
            saved = questionResultRepository.saveAll(saved);
        } catch (FlowCancelledException e) {
            throw e;
        } catch (Exception e) {
            log.warn("[批改] 坐标定位失败（不阻塞）：groupId={}, 原因={}", groupId, e.getMessage());
        }

        // 整卷标注图（失败不阻塞批改结果）
        checkCancelled(taskId, token);
        try {
            List<String> annotated = annotationService.annotate(taskId, group.getSeqNo(), groupPages, saved,
                    paperBased, task.getAnswerType());
            group.setAnnotatedImages(JSON.toJSONString(annotated));
        } catch (FlowCancelledException e) {
            throw e;
        } catch (Exception e) {
            log.warn("[批改] 标注图生成失败（不阻塞）：groupId={}, 原因={}", groupId, e.getMessage());
        }

        checkCancelled(taskId, token);
        recomputeSummary(group, saved);
        synchronized (TASK_STATUS_LOCK) {
            GradingTask latest = taskRepository.findById(taskId).orElse(null);
            if (flowCancelService.isCancelled(token)
                    || (latest != null && Statuses.TASK_CANCELLED.equals(latest.getStatus()))) {
                throw new FlowCancelledException("批改已终止");
            }
            group.setStatus(Statuses.GROUP_GRADED);
            group.setErrorMessage(null);
            group.setGradedAt(LocalDateTime.now());
            groupRepository.save(group);
        }
        log.info("[批改] 作业完成：taskId={}, 作业{}={}, 题数={}, 得分={}, 满分={}",
                taskId, group.getSeqNo(), group.getId(), saved.size(), group.getTotalScore(), group.getMaxScore());
    }

    /**
     * 校验答题卡模式所需原卷分析结果并返回题目索引。
     */
    private PaperQuestionIndex requirePaperIndexForAnswerSheet(GradingTask task) {
        PaperAnalysisResult paperResult = paperAnalysisService.loadResult(task.getId());
        PaperQuestionIndex index = PaperQuestionIndex.from(paperResult);
        if (paperResult == null || index.items().isEmpty()) {
            if (Statuses.PAPER_ANALYZING.equals(task.getPaperStatus())) {
                throw new BizException("原卷分析中，请等待原卷分析完成后开始批改");
            }
            throw new BizException("答题卡模式需要先上传试卷原卷并等待原卷分析完成");
        }
        return index;
    }

    private List<GradeItem> callGradingModel(boolean paperBased, PaperQuestionIndex index,
                                             List<String> pagePaths, int pageCount,
                                             AnswerCardContext cardContext) {
        // 作答图左上角写「第X页」，模型输出的 page_number 以此标识为准
        List<String> images = stampPageMarks(pagePaths);
        if (paperBased) {
            String questionListJson = JSON.toJSONString(buildQuestionListPayload(index));
            String userPrompt = GradingPrompts.buildPaperBasedUserPrompt(questionListJson, pageCount);
            if (cardContext != null && cardContext.hasChoiceAnswers()) {
                userPrompt += GradingPrompts.buildChoiceAnswerSection(JSON.toJSONString(cardContext.getChoiceAnswers()));
            }
            ChatResult result = modelClient.chat(GradingPrompts.PAPER_BASED_SYSTEM, userPrompt, images);
            try {
                return GradingResultParser.parse(result.getContent(), true);
            } catch (RuntimeException parseError) {
                log.warn("[批改] 有原卷批改输出解析失败，追加格式要求重试一次：{}", parseError.getMessage());
                ChatResult retry = modelClient.chat(GradingPrompts.PAPER_BASED_SYSTEM,
                        userPrompt + GradingPrompts.JSON_RETRY_SUFFIX, images);
                return GradingResultParser.parse(retry.getContent(), true);
            }
        }
        String userPrompt = PaperPrompts.buildSinglePassUserPrompt(pageCount);
        ChatResult result = modelClient.chat(PaperPrompts.SINGLE_PASS_SYSTEM, userPrompt, images);
        try {
            return GradingResultParser.parse(result.getContent(), false);
        } catch (RuntimeException parseError) {
            log.warn("[批改] 无原卷批改输出解析失败，追加格式要求重试一次：{}", parseError.getMessage());
            ChatResult retry = modelClient.chat(PaperPrompts.SINGLE_PASS_SYSTEM,
                    userPrompt + GradingPrompts.JSON_RETRY_SUFFIX, images);
            return GradingResultParser.parse(result.getContent(), false);
        }
    }

    /**
     * 给每页作答图左上角叠加「第X页」页码标识，返回 JPEG Data URI 列表（顺序即页码顺序）。
     */
    private List<String> stampPageMarks(List<String> pagePaths) {
        List<String> images = new ArrayList<>();
        for (int i = 0; i < pagePaths.size(); i++) {
            try {
                BufferedImage source = ImageIO.read(new java.io.File(pagePaths.get(i)));
                if (source == null) {
                    images.add(pagePaths.get(i));
                    continue;
                }
                BufferedImage canvas = new BufferedImage(source.getWidth(), source.getHeight(), BufferedImage.TYPE_INT_RGB);
                Graphics2D g = canvas.createGraphics();
                try {
                    g.drawImage(source, 0, 0, null);
                    String text = "第" + (i + 1) + "页";
                    int fontSize = Math.max(18, Math.round(canvas.getHeight() / 70f));
                    g.setFont(new Font("SansSerif", Font.BOLD, fontSize));
                    int tw = g.getFontMetrics().stringWidth(text);
                    int pad = Math.max(4, fontSize / 4);
                    int x = 8;
                    int y = 8;
                    g.setColor(new Color(255, 255, 255, 220));
                    g.fillRect(x, y, tw + pad * 2, fontSize + pad * 2);
                    g.setColor(new Color(220, 38, 38));
                    g.drawString(text, x + pad, y + pad + g.getFontMetrics().getAscent());
                } finally {
                    g.dispose();
                }
                images.add(ImageToolbox.toJpegDataUri(canvas));
            } catch (Exception e) {
                log.warn("[批改] 作答图页码标识失败，使用原图：page={}, 原因={}", i + 1, e.getMessage());
                images.add(pagePaths.get(i));
            }
        }
        return images;
    }

    /**
     * 涂卡区填涂答案作为选择题学生作答的回填依据（避免通用视觉模型读不出气泡卡导致整段选择题未作答）。
     * 对错判定、得分与错因直接采用模型结果中的 is_correct，不再在本地用标准答案字符串比对。
     */
    static void applyChoiceAnswers(List<GradeItem> items, AnswerCardContext cardContext) {
        if (items == null || cardContext == null || cardContext.getChoiceAnswers().isEmpty()) {
            return;
        }
        Map<String, GradeItem> byId = new LinkedHashMap<>();
        for (GradeItem item : items) {
            if (StringUtils.isNotBlank(item.getQuestionId())) {
                byId.put(item.getQuestionId(), item);
            }
        }
        int applied = 0;
        for (Map.Entry<String, String> entry : cardContext.getChoiceAnswers().entrySet()) {
            GradeItem item = byId.get(entry.getKey());
            if (item == null) {
                continue;
            }
            String studentAnswer = normalizeChoiceLetters(entry.getValue());
            if (studentAnswer.isEmpty()) {
                continue;
            }
            item.setStudentAnswer(studentAnswer);
            if (StringUtils.isBlank(item.getAnswerAnalysis())) {
                item.setAnswerAnalysis("学生作答来自涂卡区填涂结果");
            }
            applied++;
        }
        log.info("[批改] 涂卡选择题填涂答案回填完成：可回填={}, 实际回填={}", cardContext.getChoiceAnswers().size(), applied);
    }

    private static String normalizeChoiceLetters(String raw) {
        if (raw == null) return "";
        String upper = raw.toUpperCase();
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < upper.length(); i++) {
            char c = upper.charAt(i);
            if (c >= 'A' && c <= 'Z') {
                sb.append(c);
            }
        }
        String letters = sb.toString();
        java.util.TreeSet<Character> sorted = new java.util.TreeSet<>();
        for (int i = 0; i < letters.length(); i++) {
            sorted.add(letters.charAt(i));
        }
        StringBuilder out = new StringBuilder();
        for (Character c : sorted) {
            out.append(c);
        }
        return out.toString();
    }

    private List<Map<String, Object>> buildQuestionListPayload(PaperQuestionIndex index) {
        return buildQuestionListPayload(index.items(), null);
    }

    private List<Map<String, Object>> buildQuestionListPayload(List<PaperQuestionIndex.Item> items, Double missingScore) {
        List<Map<String, Object>> list = new ArrayList<>();
        for (PaperQuestionIndex.Item item : items) {
            Map<String, Object> q = new LinkedHashMap<>();
            q.put("question_id", item.getQuestionId());
            q.put("question_no", item.getQuestionNo());
            q.put("question_text", item.getQuestionText());
            q.put("question_type", item.getQuestionType());
            q.put("question_score", StringUtils.isNotBlank(item.getScore()) ? item.getScore() : missingScore);
            q.put("standard_answer", item.getStandardAnswer());
            q.put("solution", item.getSolution());
            q.put("grading_suggestion", item.getGradingSuggestion());
            list.add(q);
        }
        return list;
    }

    /**
     * 答题卡分路批改：按「涂卡区选择题 / 选择题区裁切 / 填空题区裁切 / 剩余题目」拆分题目，
     * 分别以纯文本、对应裁切图、全部作答页调用模型，合并结果。
     *
     * <p>参考既有答题卡流程：前两路失败时该组题目降级到「剩余题目」整页批改；
     * 全部失败或无可用版面时返回 {@code null}，由调用方回退单次整卷批改。</p>
     */
    private List<GradeItem> tryGradeByRoutes(Long taskId, FlowCancelService.CancelToken token,
                                             PaperQuestionIndex index, List<String> pagePaths,
                                             int pageCount, AnswerCardContext cardContext) {
        if (index == null || cardContext == null) {
            return null;
        }
        AnswerCardLayout layout = cardContext.layoutOfPage(1);
        if (layout == null || layout.isEmpty()) {
            return null;
        }
        int pageNumber = cardContext.getPageNumber() == null ? 1 : cardContext.getPageNumber();
        RouteSplit split = splitRouteLeaves(index.items(), cardContext.getChoiceCount(),
                cardContext.getBlankCount(), cardContext.getChoiceAnswers().keySet());
        if (split.cardChoice().isEmpty() && split.choiceCrop().isEmpty()
                && split.blankCrop().isEmpty() && split.remaining().isEmpty()) {
            return null;
        }
        List<GradeItem> merged = new ArrayList<>();
        List<PaperQuestionIndex.Item> degraded = new ArrayList<>();
        int calls = 0;

        // 1. 涂卡区选择题：纯文本（题干 + 标准答案 + 涂卡选项），不传图片
        if (!split.cardChoice().isEmpty()) {
            checkCancelled(taskId, token);
            calls++;
            Double cardScore = layout.getChoiceScore();
            String prompt = GradingPrompts.buildRoutePrompt("涂卡区选择题",
                    buildRoutePayload(split.cardChoice(), cardScore),
                    buildCardAnswersJson(split.cardChoice(), cardContext.getChoiceAnswers()), false);
            List<GradeItem> part = callRoute("涂卡区选择题", prompt, List.of(),
                    split.cardChoice(), degraded, pageNumber);
            applyBlockScore(part, split.cardChoice(), cardScore);
            merged.addAll(part);
            checkCancelled(taskId, token);
        }

        // 2. 区块裁切：非涂卡选择题区 / 填空题区各一次（传对应裁切图）；缺裁切块时降级到剩余题目
        if (!split.choiceCrop().isEmpty()) {
            if (layout.getChoice() != null) {
                checkCancelled(taskId, token);
                calls++;
                merged.addAll(callCropRoute("选择题区", split.choiceCrop(), layout.getChoice(),
                        layout.getChoiceScore(), pageNumber, degraded));
            } else {
                degraded.addAll(split.choiceCrop());
            }
        }
        if (!split.blankCrop().isEmpty()) {
            if (layout.getBlank() != null) {
                checkCancelled(taskId, token);
                calls++;
                merged.addAll(callCropRoute("填空题区", split.blankCrop(), layout.getBlank(),
                        layout.getBlankScore(), pageNumber, degraded));
            } else {
                degraded.addAll(split.blankCrop());
            }
        }

        // 3. 剩余题目 + 前两路降级的题目：全部作答页（左上角标注「第X页」）
        List<PaperQuestionIndex.Item> remaining = new ArrayList<>(split.remaining());
        remaining.addAll(degraded);
        if (!remaining.isEmpty()) {
            checkCancelled(taskId, token);
            calls++;
            List<String> images = stampPageMarks(pagePaths);
            String prompt = GradingPrompts.buildRoutePrompt("剩余题目",
                    buildRoutePayload(remaining, null), null, true);
            List<GradeItem> part = callRoute("剩余题目", prompt, images, remaining, null, null);
            if (part.isEmpty()) {
                log.warn("[分路批改] 剩余题目无结果，重试一次：taskId={}, 题数={}", taskId, remaining.size());
                part = callRoute("剩余题目", prompt, images, remaining, null, null);
            }
            normalizeRoutePageNumbers(part, pageCount);
            merged.addAll(part);
            checkCancelled(taskId, token);
        }

        if (merged.isEmpty()) {
            log.warn("[分路批改] 所有分路均无有效结果，回退单次整卷批改：taskId={}", taskId);
            return null;
        }
        log.info("[分路批改] 完成：taskId={}, 涂卡选择={}, 选择裁切={}, 填空裁切={}, 剩余={}, 降级={}, 调用={}次, 合并题数={}",
                taskId, split.cardChoice().size(), split.choiceCrop().size(), split.blankCrop().size(),
                split.remaining().size(), degraded.size(), calls, merged.size());
        return merged;
    }

    private List<GradeItem> callCropRoute(String routeName, List<PaperQuestionIndex.Item> leaves,
                                          AnswerCardCrop crop, Double blockScore, int pageNumber,
                                          List<PaperQuestionIndex.Item> degraded) {
        String prompt = GradingPrompts.buildRoutePrompt(routeName,
                buildRoutePayload(leaves, blockScore), null, false);
        List<String> images = List.of(ImageToolbox.toJpegDataUri(crop.getModelImage()));
        List<GradeItem> part = callRoute(routeName, prompt, images, leaves, degraded, pageNumber);
        applyBlockScore(part, leaves, blockScore);
        return part;
    }

    private List<GradeItem> callRoute(String routeName, String prompt, List<String> images,
                                      List<PaperQuestionIndex.Item> onFail,
                                      List<PaperQuestionIndex.Item> degraded, Integer forcePageNumber) {
        if (StringUtils.isBlank(prompt)) {
            log.warn("[分路批改] {} 提示词为空", routeName);
            addDegraded(degraded, onFail);
            return List.of();
        }
        try {
            ChatResult result = modelClient.chat(GradingPrompts.ROUTE_SYSTEM, prompt, images);
            List<GradeItem> part = GradingResultParser.parse(result.getContent(), true);
            if (part.isEmpty()) {
                log.warn("[分路批改] {} 无有效结果", routeName);
                addDegraded(degraded, onFail);
                return List.of();
            }
            if (forcePageNumber != null) {
                part.forEach(item -> item.setPageNumber(forcePageNumber));
            }
            log.info("[分路批改] {} 题数={}, 图片={}张", routeName, part.size(), images.size());
            return part;
        } catch (FlowCancelledException e) {
            throw e;
        } catch (Exception e) {
            log.warn("[分路批改] {} 调用失败，题目降级到整页批改：{}", routeName, e.getMessage());
            addDegraded(degraded, onFail);
            return List.of();
        }
    }

    private String buildRoutePayload(List<PaperQuestionIndex.Item> leaves, Double missingScore) {
        if (leaves == null || leaves.isEmpty()) {
            return null;
        }
        Map<String, Object> root = new LinkedHashMap<>();
        root.put("questions", buildQuestionListPayload(leaves, missingScore));
        return JSON.toJSONString(root);
    }

    private static String buildCardAnswersJson(List<PaperQuestionIndex.Item> leaves,
                                               Map<String, String> cardAnswers) {
        if (leaves == null || leaves.isEmpty() || cardAnswers == null || cardAnswers.isEmpty()) {
            return null;
        }
        Map<String, String> out = new LinkedHashMap<>();
        for (PaperQuestionIndex.Item leaf : leaves) {
            String answer = cardAnswers.get(leaf.getQuestionId());
            if (StringUtils.isNotBlank(answer)) {
                out.put(leaf.getQuestionId(), answer);
            }
        }
        return out.isEmpty() ? null : JSON.toJSONString(out);
    }

    private static void applyBlockScore(List<GradeItem> part, List<PaperQuestionIndex.Item> leaves,
                                        Double blockScore) {
        if (blockScore == null || blockScore <= 0 || part == null || part.isEmpty()
                || leaves == null || leaves.isEmpty()) {
            return;
        }
        Map<String, PaperQuestionIndex.Item> byId = new LinkedHashMap<>();
        for (PaperQuestionIndex.Item leaf : leaves) {
            byId.putIfAbsent(leaf.getQuestionId(), leaf);
        }
        for (GradeItem item : part) {
            PaperQuestionIndex.Item leaf = byId.get(item.getQuestionId());
            if (leaf != null && StringUtils.isBlank(leaf.getScore())) {
                item.setQuestionScore(blockScore);
            }
        }
    }

    private static void addDegraded(List<PaperQuestionIndex.Item> degraded,
                                    List<PaperQuestionIndex.Item> leaves) {
        if (degraded != null && leaves != null && !leaves.isEmpty()) {
            degraded.addAll(leaves);
        }
    }

    private static void normalizeRoutePageNumbers(List<GradeItem> part, int pageCount) {
        if (part == null || part.isEmpty() || pageCount <= 0) {
            return;
        }
        if (pageCount == 1) {
            int fixed = 0;
            for (GradeItem item : part) {
                Integer page = item.getPageNumber();
                if (page == null || page != 1) {
                    item.setPageNumber(1);
                    fixed++;
                }
            }
            if (fixed > 0) {
                log.warn("[分路批改] 剩余题目 {} 题页码为空或不是第 1 页，已纠正", fixed);
            }
            return;
        }
        int dropped = 0;
        for (GradeItem item : part) {
            Integer page = item.getPageNumber();
            if (page != null && (page < 1 || page > pageCount)) {
                item.setPageNumber(null);
                dropped++;
            }
        }
        if (dropped > 0) {
            log.warn("[分路批改] 剩余题目 {} 题页码超出本次作答页范围(1~{}), 已置空", dropped, pageCount);
        }
    }

    /**
     * 按区块题数把试卷题目分成四组：
     * 涂卡区选择题（纯文本）/ 非涂卡选择题（选择区裁切）/ 填空题（填空区裁切）/ 剩余题目（全部作答页）。
     * 区块题数缺失时按题型回退。
     */
    static RouteSplit splitRouteLeaves(List<PaperQuestionIndex.Item> leaves, Integer choiceCount,
                                       Integer blankCount, Set<String> cardChoiceIds) {
        List<PaperQuestionIndex.Item> cardChoice = new ArrayList<>();
        List<PaperQuestionIndex.Item> choiceCrop = new ArrayList<>();
        List<PaperQuestionIndex.Item> blankCrop = new ArrayList<>();
        List<PaperQuestionIndex.Item> remaining = new ArrayList<>();
        if (leaves == null || leaves.isEmpty()) {
            return new RouteSplit(cardChoice, choiceCrop, blankCrop, remaining);
        }
        List<PaperQuestionIndex.Item> choiceLeaves = new ArrayList<>();
        List<PaperQuestionIndex.Item> blankLeaves = new ArrayList<>();
        if (choiceCount != null || blankCount != null) {
            int total = leaves.size();
            int choiceSize = Math.max(0, choiceCount == null ? 0 : choiceCount);
            int blankSize = Math.max(0, blankCount == null ? 0 : blankCount);
            if (choiceSize > total) {
                choiceSize = total;
            }
            if (choiceSize + blankSize > total) {
                blankSize = total - choiceSize;
            }
            choiceLeaves.addAll(leaves.subList(0, choiceSize));
            blankLeaves.addAll(leaves.subList(choiceSize, choiceSize + blankSize));
            remaining.addAll(leaves.subList(choiceSize + blankSize, total));
        } else {
            for (PaperQuestionIndex.Item leaf : leaves) {
                String type = StringUtils.defaultString(leaf.getQuestionType());
                if (isChoiceType(type)) {
                    choiceLeaves.add(leaf);
                } else if (isBlankType(type)) {
                    blankLeaves.add(leaf);
                } else {
                    remaining.add(leaf);
                }
            }
        }
        Set<String> cardIds = cardChoiceIds == null ? Set.of() : cardChoiceIds;
        for (PaperQuestionIndex.Item leaf : choiceLeaves) {
            if (cardIds.contains(leaf.getQuestionId())) {
                cardChoice.add(leaf);
            } else {
                choiceCrop.add(leaf);
            }
        }
        blankCrop.addAll(blankLeaves);
        return new RouteSplit(cardChoice, choiceCrop, blankCrop, remaining);
    }

    private static boolean isChoiceType(String raw) {
        if (StringUtils.isBlank(raw)) {
            return false;
        }
        String t = raw.trim().toLowerCase();
        return t.contains("选择") || t.contains("choice") || t.contains("单选")
                || t.contains("多选") || t.equals("single") || t.equals("multiple") || t.equals("multi");
    }

    private static boolean isBlankType(String raw) {
        if (StringUtils.isBlank(raw)) {
            return false;
        }
        String t = raw.trim().toLowerCase();
        return t.contains("填空") || t.contains("blank") || t.equals("fill");
    }

    record RouteSplit(List<PaperQuestionIndex.Item> cardChoice,
                      List<PaperQuestionIndex.Item> choiceCrop,
                      List<PaperQuestionIndex.Item> blankCrop,
                      List<PaperQuestionIndex.Item> remaining) {
    }

    /**
     * 有原卷时按题目清单对齐：缺失的题目按“未作答”补齐，模型多返回的题目丢弃并记日志。
     */
    private List<GradeItem> reconcileWithPaper(PaperQuestionIndex index, List<GradeItem> parsed, int pageCount) {
        Map<String, GradeItem> byId = new LinkedHashMap<>();
        Map<String, List<GradeItem>> byNo = new LinkedHashMap<>();
        for (GradeItem item : parsed) {
            if (StringUtils.isNotBlank(item.getQuestionId())) {
                byId.putIfAbsent(item.getQuestionId(), item);
            }
            if (StringUtils.isNotBlank(item.getQuestionNo())) {
                byNo.computeIfAbsent(item.getQuestionNo(), k -> new ArrayList<>()).add(item);
            }
        }
        List<GradeItem> aligned = new ArrayList<>();
        for (PaperQuestionIndex.Item paperItem : index.items()) {
            GradeItem g = byId.get(paperItem.getQuestionId());
            if (g == null && StringUtils.isNotBlank(paperItem.getQuestionNo())) {
                List<GradeItem> candidates = byNo.get(paperItem.getQuestionNo());
                if (candidates != null && candidates.size() == 1) {
                    g = candidates.get(0);
                }
            }
            if (g == null) {
                g = new GradeItem();
                g.setQuestionId(paperItem.getQuestionId());
                g.setQuestionNo(paperItem.getQuestionNo());
                g.setQuestionText(paperItem.getQuestionText());
                g.setQuestionType(paperItem.getQuestionType());
                g.setStandardAnswer(paperItem.getStandardAnswer());
                g.setSolution(paperItem.getSolution());
                g.setGradingSuggestion(paperItem.getGradingSuggestion());
                g.setQuestionScore(parseScore(paperItem.getScore()));
                g.setStudentAnswer("");
                g.setVerdict(Statuses.VERDICT_UNANSWERED);
                g.setIsCorrect(0);
                g.setAnswerScore(g.getQuestionScore() == null ? null : 0.0);
                g.setAnswerAnalysis("");
                g.setErrorAnalysis("未作答");
                g.setPageNumber(1);
                log.warn("[批改] 模型输出缺少题目 {}（题号 {}），已按未作答补齐",
                        paperItem.getQuestionId(), paperItem.getQuestionNo());
            } else {
                if (StringUtils.isBlank(g.getQuestionId())) {
                    g.setQuestionId(paperItem.getQuestionId());
                }
                if (StringUtils.isBlank(g.getQuestionNo())) {
                    g.setQuestionNo(paperItem.getQuestionNo());
                }
                if (StringUtils.isBlank(g.getQuestionText())) {
                    g.setQuestionText(paperItem.getQuestionText());
                }
                if (StringUtils.isBlank(g.getStandardAnswer())) {
                    g.setStandardAnswer(paperItem.getStandardAnswer());
                }
                if (StringUtils.isBlank(g.getQuestionType())) {
                    g.setQuestionType(paperItem.getQuestionType());
                }
                if (StringUtils.isBlank(g.getSolution())) {
                    g.setSolution(paperItem.getSolution());
                }
                if (StringUtils.isBlank(g.getGradingSuggestion())) {
                    g.setGradingSuggestion(paperItem.getGradingSuggestion());
                }
                if (g.getQuestionScore() == null) {
                    g.setQuestionScore(parseScore(paperItem.getScore()));
                }
                // 统一使用清单的 question_id 作为结果题号
                g.setQuestionId(paperItem.getQuestionId());
            }
            g.setPageNumber(clampPage(g.getPageNumber(), pageCount));
            aligned.add(g);
        }
        return aligned;
    }

    private static Double parseScore(String score) {
        if (StringUtils.isBlank(score)) {
            return null;
        }
        try {
            String digits = score.replaceAll("[^0-9.]", "");
            if (digits.isEmpty()) {
                return null;
            }
            return Double.parseDouble(digits);
        } catch (Exception e) {
            return null;
        }
    }

    private static int clampPage(Integer page, int pageCount) {
        if (page == null) {
            return 1;
        }
        return Math.max(1, Math.min(Math.max(1, pageCount), page));
    }

    /** 重新汇总作业组统计（得分、满分、各结论数量） */
    public void recomputeSummary(HomeworkGroup group, List<QuestionResult> questions) {
        double total = 0;
        double max = 0;
        boolean hasMax = false;
        int correct = 0;
        int partial = 0;
        int wrong = 0;
        int unanswered = 0;
        for (QuestionResult q : questions) {
            if (q.getAnswerScore() != null) {
                total += q.getAnswerScore();
            }
            if (q.getQuestionScore() != null) {
                max += q.getQuestionScore();
                hasMax = true;
            }
            switch (StringUtils.defaultIfBlank(q.getVerdict(), Statuses.VERDICT_UNANSWERED)) {
                case Statuses.VERDICT_CORRECT -> correct++;
                case Statuses.VERDICT_PARTIAL -> partial++;
                case Statuses.VERDICT_UNANSWERED -> unanswered++;
                default -> wrong++;
            }
        }
        group.setTotalScore(round2(total));
        group.setMaxScore(hasMax ? round2(max) : null);
        group.setCorrectCount(correct);
        group.setPartialCount(partial);
        group.setWrongCount(wrong);
        group.setUnansweredCount(unanswered);
    }

    private static double round2(double v) {
        return Math.round(v * 100.0) / 100.0;
    }

    // ------------------------------------------------------------------ 状态聚合

    private void afterGroupFinished(Long taskId) {
        synchronized (TASK_STATUS_LOCK) {
            GradingTask task = taskRepository.findById(taskId).orElse(null);
            if (task == null) {
                return;
            }
            // 用户已终止的任务保持终止状态，不被收尾线程覆盖
            if (Statuses.TASK_CANCELLED.equals(task.getStatus())) {
                return;
            }
            long total = groupRepository.countByTaskId(taskId);
            long graded = groupRepository.countByTaskIdAndStatus(taskId, Statuses.GROUP_GRADED);
            long failed = groupRepository.countByTaskIdAndStatus(taskId, Statuses.GROUP_FAILED);
            long running = groupRepository.countByTaskIdAndStatus(taskId, Statuses.GROUP_GRADING)
                    + groupRepository.countByTaskIdAndStatus(taskId, Statuses.GROUP_PENDING);
            if (running > 0) {
                task.setStatus(Statuses.TASK_GRADING);
            } else if (graded == total && total > 0) {
                task.setStatus(Statuses.TASK_GRADED);
            } else if (graded > 0) {
                task.setStatus(Statuses.TASK_PARTIAL_SUCCESS);
            } else if (failed > 0) {
                task.setStatus(Statuses.TASK_FAILED);
            }
            taskRepository.save(task);
        }
    }

    // ------------------------------------------------------------------ 查询

    public List<Map<String, Object>> listGroups(Long taskId) {
        requireTask(taskId);
        List<Map<String, Object>> out = new ArrayList<>();
        for (HomeworkGroup g : groupRepository.findByTaskIdOrderBySeqNoAsc(taskId)) {
            out.add(groupSummary(g));
        }
        return out;
    }

    public Map<String, Object> groupSummary(HomeworkGroup g) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("id", g.getId());
        m.put("taskId", g.getTaskId());
        m.put("seqNo", g.getSeqNo());
        m.put("name", "作业" + g.getSeqNo());
        m.put("startPageNo", g.getStartPageNo());
        m.put("endPageNo", g.getEndPageNo());
        m.put("pageCount", g.getPageCount());
        m.put("status", g.getStatus());
        m.put("errorMessage", g.getErrorMessage());
        m.put("attempts", g.getAttempts());
        m.put("totalScore", g.getTotalScore());
        m.put("maxScore", g.getMaxScore());
        m.put("correctCount", g.getCorrectCount());
        m.put("partialCount", g.getPartialCount());
        m.put("wrongCount", g.getWrongCount());
        m.put("unansweredCount", g.getUnansweredCount());
        m.put("elapsedMs", g.getElapsedMs());
        m.put("inputTokens", g.getInputTokens());
        m.put("outputTokens", g.getOutputTokens());
        m.put("totalTokens", g.getTotalTokens());
        m.put("tokenCost", g.getTokenCost());
        m.put("modelCallCount", g.getModelCallCount());
        m.put("gradedAt", g.getGradedAt());
        return m;
    }

    /**
     * 作业详情：含每一页的原图/标注图地址与逐题结果。
     */
    public Map<String, Object> groupDetail(Long groupId) {
        HomeworkGroup group = requireGroup(groupId);
        GradingTask task = requireTask(group.getTaskId());
        List<TaskPage> allAnswerPages = pageRepository
                .findByTaskIdAndRoleOrderByPageNoAsc(task.getId(), Statuses.ROLE_ANSWER);
        List<TaskPage> groupPages = allAnswerPages.stream()
                .filter(p -> p.getPageNo() >= group.getStartPageNo() && p.getPageNo() <= group.getEndPageNo())
                .sorted(Comparator.comparingInt(TaskPage::getPageNo))
                .toList();
        List<String> annotatedPaths = new ArrayList<>();
        if (StringUtils.isNotBlank(group.getAnnotatedImages())) {
            try {
                annotatedPaths = JSON.parseArray(group.getAnnotatedImages(), String.class);
            } catch (Exception e) {
                log.warn("[查询] 解析标注图列表失败：groupId={}", groupId);
            }
        }
        List<Map<String, Object>> pages = new ArrayList<>();
        for (int i = 0; i < groupPages.size(); i++) {
            TaskPage p = groupPages.get(i);
            Map<String, Object> pm = new LinkedHashMap<>();
            pm.put("pageNo", i + 1);
            pm.put("globalPageNo", p.getPageNo());
            pm.put("imageUrl", fileUrl(p.getStoragePath()));
            pm.put("annotatedUrl", i < annotatedPaths.size() ? fileUrl(annotatedPaths.get(i)) : null);
            pages.add(pm);
        }
        List<QuestionResult> questions = questionResultRepository.findByGroupIdOrderBySeqNoAsc(groupId);

        Map<String, Object> out = new LinkedHashMap<>();
        Map<String, Object> groupMap = groupSummary(group);
        groupMap.put("taskName", task.getName());
        groupMap.put("perPaperPages", task.getPerPaperPages());
        out.put("group", groupMap);
        out.put("pages", pages);
        out.put("questions", questions);
        return out;
    }

    public Map<String, Object> taskDetail(Long taskId) {
        GradingTask task = requireTask(taskId);
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("id", task.getId());
        out.put("name", task.getName());
        out.put("perPaperPages", task.getPerPaperPages());
        out.put("answerType", Statuses.normalizeAnswerType(task.getAnswerType()));
        out.put("status", task.getStatus());
        out.put("paperStatus", task.getPaperStatus());
        out.put("paperError", task.getPaperError());
        out.put("answerPageCount", pageRepository.countByTaskIdAndRole(taskId, Statuses.ROLE_ANSWER));
        out.put("paperPageCount", pageRepository.countByTaskIdAndRole(taskId, Statuses.ROLE_PAPER));
        out.put("createdAt", task.getCreatedAt());
        out.put("updatedAt", task.getUpdatedAt());
        out.put("groups", listGroups(taskId));
        exportPackageRepository.findFirstByTaskIdOrderByIdDesc(taskId).ifPresent(exp -> {
            Map<String, Object> e = new LinkedHashMap<>();
            e.put("id", exp.getId());
            e.put("fileName", exp.getFileName());
            e.put("sizeBytes", exp.getSizeBytes());
            e.put("status", exp.getStatus());
            e.put("createdAt", exp.getCreatedAt());
            out.put("export", e);
        });
        return out;
    }

    public List<Map<String, Object>> listTasks(String keyword) {
        List<GradingTask> tasks = StringUtils.isBlank(keyword)
                ? taskRepository.findAllByOrderByIdDesc()
                : taskRepository.findByNameContainingOrderByIdDesc(keyword.trim());
        List<Map<String, Object>> out = new ArrayList<>();
        for (GradingTask t : tasks) {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("id", t.getId());
            m.put("name", t.getName());
            m.put("perPaperPages", t.getPerPaperPages());
            m.put("answerType", Statuses.normalizeAnswerType(t.getAnswerType()));
            m.put("status", t.getStatus());
            m.put("paperStatus", t.getPaperStatus());
            long total = groupRepository.countByTaskId(t.getId());
            long graded = groupRepository.countByTaskIdAndStatus(t.getId(), Statuses.GROUP_GRADED);
            long failed = groupRepository.countByTaskIdAndStatus(t.getId(), Statuses.GROUP_FAILED);
            m.put("groupCount", total);
            m.put("gradedCount", graded);
            m.put("failedCount", failed);
            m.put("answerPageCount", pageRepository.countByTaskIdAndRole(t.getId(), Statuses.ROLE_ANSWER));
            m.put("createdAt", t.getCreatedAt());
            out.add(m);
        }
        return out;
    }

    public static String fileUrl(String relativePath) {
        if (StringUtils.isBlank(relativePath)) {
            return null;
        }
        return "/api/files?path=" + URLEncoder.encode(relativePath, StandardCharsets.UTF_8);
    }

    // ------------------------------------------------------------------ 工具

    public GradingTask requireTask(Long taskId) {
        return taskRepository.findById(taskId)
                .orElseThrow(() -> new BizException("任务不存在：" + taskId));
    }

    public HomeworkGroup requireGroup(Long groupId) {
        return groupRepository.findById(groupId)
                .orElseThrow(() -> new BizException("作业不存在：" + groupId));
    }

    public List<TaskPage> groupPages(HomeworkGroup group) {
        return pageRepository.findByTaskIdAndRoleOrderByPageNoAsc(group.getTaskId(), Statuses.ROLE_ANSWER)
                .stream()
                .filter(p -> p.getPageNo() >= group.getStartPageNo() && p.getPageNo() <= group.getEndPageNo())
                .sorted(Comparator.comparingInt(TaskPage::getPageNo))
                .toList();
    }

    private static void sleepQuietly(long ms) {
        if (ms <= 0) {
            return;
        }
        try {
            Thread.sleep(ms);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    private static String truncate(String text, int max) {
        if (text == null) {
            return "";
        }
        return text.length() <= max ? text : text.substring(0, max) + "…";
    }
}
