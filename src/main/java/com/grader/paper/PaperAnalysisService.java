package com.grader.paper;

import com.alibaba.fastjson2.JSON;
import com.alibaba.fastjson2.JSONArray;
import com.alibaba.fastjson2.JSONObject;
import com.grader.common.BizException;
import com.grader.common.FlowCancelledException;
import com.grader.file.FileStorageService;
import com.grader.service.FlowCancelService;
import com.grader.llm.ChatResult;
import com.grader.llm.JsonSupport;
import com.grader.llm.ModelClient;
import com.grader.llm.prompts.PaperPrompts;
import com.grader.model.Statuses;
import com.grader.model.entity.GradingTask;
import com.grader.model.entity.TaskPage;
import com.grader.repository.GradingTaskRepository;
import com.grader.repository.TaskPageRepository;
import jakarta.annotation.Resource;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.apache.commons.lang3.StringUtils;
import org.springframework.stereotype.Service;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.IdentityHashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.Executor;
import java.util.function.BooleanSupplier;
import java.util.regex.Pattern;

/**
 * 试卷原卷异步结构化分析：两步 VLM 调用（题目树 → 标准答案与批改建议）。
 *
 * <p>原卷分析是可选增强：失败只记录 paperError，不阻塞答卷上传与批改。</p>
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class PaperAnalysisService {

    private static final String STEP_TREE = "第一步（题目树）";
    private static final String STEP_ANSWER = "第二步（标准答案与批改建议）";
    private static final int MAX_JSON_CHARS = 15 * 1024 * 1024;
    private static final Pattern UNIQUE_MARK = Pattern.compile("答案唯一");
    private static final Pattern SCORING_MARK =
            Pattern.compile("评分标准|评分要点|分步给分|步骤给分|要点给分|按步骤|按要点|按过程");

    private final GradingTaskRepository taskRepository;
    private final TaskPageRepository pageRepository;
    private final FileStorageService storage;
    private final ModelClient modelClient;
    private final FlowCancelService flowCancelService;

    @Resource(name = "paperAnalysisExecutor")
    private Executor paperAnalysisExecutor;

    /**
     * 异步触发原卷分析。仅在有原卷页时生效。
     */
    public void triggerAnalysis(Long taskId) {
        GradingTask task = requireTask(taskId);
        List<TaskPage> pages = pageRepository.findByTaskIdAndRoleOrderByPageNoAsc(taskId, Statuses.ROLE_PAPER);
        if (pages.isEmpty()) {
            throw new BizException("请先上传试卷原卷");
        }
        task.setPaperStatus(Statuses.PAPER_ANALYZING);
        task.setPaperError(null);
        taskRepository.save(task);
        paperAnalysisExecutor.execute(() -> analyseInternal(taskId));
    }

    /**
     * 同步执行原卷分析（测试/直连调用使用）。
     */
    public void analyseSync(Long taskId) {
        GradingTask task = requireTask(taskId);
        task.setPaperStatus(Statuses.PAPER_ANALYZING);
        task.setPaperError(null);
        taskRepository.save(task);
        analyseInternal(taskId);
    }

    private void analyseInternal(Long taskId) {
        long startMs = System.currentTimeMillis();
        FlowCancelService.CancelToken token = flowCancelService.register(
                FlowCancelService.FlowType.PAPER_ANALYSIS, taskId, "paper");
        try {
            GradingTask task = requireTask(taskId);
            if (Statuses.PAPER_CANCELLED.equals(task.getPaperStatus())
                    || flowCancelService.isCancelled(token)) {
                log.info("[原卷分析] 启动前已终止，跳过：taskId={}", taskId);
                return;
            }
            List<TaskPage> pages = pageRepository.findByTaskIdAndRoleOrderByPageNoAsc(taskId, Statuses.ROLE_PAPER);
            if (pages.isEmpty()) {
                markFailed(taskId, "没有可分析的原卷页面");
                return;
            }
            List<String> imagePaths = new ArrayList<>();
            for (TaskPage page : pages) {
                imagePaths.add(storage.resolve(page.getStoragePath()).toString());
            }
            PaperAnalysisResult result = analyseImages(imagePaths, () -> flowCancelService.isCancelled(token));
            if (flowCancelService.isCancelled(token)) {
                log.info("[原卷分析] 已终止：taskId={}", taskId);
                return;
            }
            String json = toJson(result);
            synchronized (flowCancelService.lockFor(FlowCancelService.FlowType.PAPER_ANALYSIS, taskId)) {
                GradingTask update = requireTask(taskId);
                if (Statuses.PAPER_CANCELLED.equals(update.getPaperStatus())
                        || flowCancelService.isCancelled(token)) {
                    log.info("[原卷分析] 结果丢弃（已终止）：taskId={}", taskId);
                    return;
                }
                update.setPaperAnalysisJson(json);
                update.setPaperStatus(Statuses.PAPER_DONE);
                update.setPaperError(null);
                taskRepository.save(update);
            }
            log.info("[原卷分析] 完成：taskId={}, 页数={}, 叶子数={}, 告警数={}, costMs={}",
                    taskId, imagePaths.size(), result.getLeafCount(), result.getWarnings().size(),
                    System.currentTimeMillis() - startMs);
        } catch (Exception e) {
            if (flowCancelService.isCancelled(token) || e instanceof FlowCancelledException) {
                log.info("[原卷分析] 已终止：taskId={}", taskId);
                return;
            }
            log.error("[原卷分析] 失败：taskId={}, 原因={}", taskId, e.getMessage(), e);
            markFailed(taskId, e.getMessage());
        } finally {
            flowCancelService.unregister(token);
        }
    }

    /**
     * 终止正在进行的原卷分析。
     */
    public void cancelAnalysis(Long taskId) {
        GradingTask task = requireTask(taskId);
        if (!Statuses.PAPER_ANALYZING.equals(task.getPaperStatus())) {
            throw new BizException("当前没有正在进行的试卷分析");
        }
        synchronized (flowCancelService.lockFor(FlowCancelService.FlowType.PAPER_ANALYSIS, taskId)) {
            // 再次校验，避免与刚分析完成的线程竞争
            GradingTask current = requireTask(taskId);
            if (!Statuses.PAPER_ANALYZING.equals(current.getPaperStatus())) {
                throw new BizException("当前没有正在进行的试卷分析");
            }
            flowCancelService.cancel(FlowCancelService.FlowType.PAPER_ANALYSIS, taskId, true);
            current.setPaperStatus(Statuses.PAPER_CANCELLED);
            current.setPaperError("已终止");
            taskRepository.save(current);
        }
        log.info("[原卷分析] 用户终止：taskId={}", taskId);
    }

    /**
     * 同步执行「题目树 → 答案与批改建议」（测试可直接调用）。
     */
    public PaperAnalysisResult analyseImages(List<String> imagePaths) {
        return analyseImages(imagePaths, () -> false);
    }

    PaperAnalysisResult analyseImages(List<String> imagePaths, BooleanSupplier cancelled) {
        if (imagePaths == null || imagePaths.isEmpty()) {
            throw new IllegalArgumentException("至少需要一张原卷图片");
        }
        checkCancelled(cancelled);
        // 第一步：题目树
        String treeUserPrompt = PaperPrompts.buildTreeUserPrompt(imagePaths.size());
        ChatResult treeResp = modelClient.chat(PaperPrompts.TREE_SYSTEM, treeUserPrompt, imagePaths);
        checkCancelled(cancelled);
        PaperAnalysisResult result = parseTreeResponse(treeResp, imagePaths.size());
        // 第二步：标准答案与批改建议
        String treeJson = PaperTreeUtils.toPromptJson(result);
        String answerUserPrompt = PaperPrompts.buildAnswerUserPrompt(treeJson, imagePaths.size(), 0);
        ChatResult answerResp = modelClient.chat(PaperPrompts.ANSWER_SYSTEM, answerUserPrompt, imagePaths);
        checkCancelled(cancelled);
        fillAnswers(result, answerResp);
        PaperTreeUtils.assignQids(result.getTree());
        return result;
    }

    private static void checkCancelled(BooleanSupplier cancelled) {
        if (cancelled != null && cancelled.getAsBoolean()) {
            throw new FlowCancelledException("原卷分析已终止");
        }
    }

    private PaperAnalysisResult parseTreeResponse(ChatResult response, int imageCount) {
        JSONObject json = JsonSupport.parseObject(response.getContent(), STEP_TREE);
        JSONArray array = asArray(json.get("tree"));
        if (array == null || array.isEmpty()) {
            array = asArray(json.get(JsonSupport.UNNAMED_ARRAY_KEY));
        }
        if (array == null || array.isEmpty()) {
            throw new RuntimeException(STEP_TREE + "：模型输出缺少 tree 数组");
        }
        List<PaperQuestionNode> tree;
        try {
            tree = JSON.parseArray(array.toJSONString(), PaperQuestionNode.class);
        } catch (Exception e) {
            throw new RuntimeException(STEP_TREE + "：题目树字段结构不符合约定，解析失败（" + e.getMessage() + "）", e);
        }
        PaperTreeUtils.normalize(tree);
        int leafCount = PaperTreeUtils.collectLeaves(tree).size();
        if (leafCount == 0) {
            throw new RuntimeException(STEP_TREE + "：未解析出任何题目（叶子节点数为 0），请检查原卷图片是否清晰完整");
        }
        PaperAnalysisResult result = new PaperAnalysisResult();
        fillPaperMeta(json.getJSONObject("paper"), imageCount, result);
        result.setTree(tree);
        result.setLeafCount(leafCount);
        result.setTreeElapsedMs(response.getElapsedMs());
        result.setTreeRawJson(response.getContent());
        if (leafCount > 100) {
            result.getWarnings().add("叶子节点数 " + leafCount + " 偏多（拆到「空」后属正常），"
                    + "第二步需带上全部题干与图片，若报上下文超限请减少页数或调大 maxTokens");
        }
        return result;
    }

    private void fillPaperMeta(JSONObject paper, Integer imageCount, PaperAnalysisResult result) {
        if (paper == null) {
            result.setPageCount(imageCount);
            return;
        }
        result.setPaperTitle(StringUtils.trimToNull(paper.getString("title")));
        result.setSubject(StringUtils.trimToNull(paper.getString("subject")));
        result.setGrade(StringUtils.trimToNull(paper.getString("grade")));
        result.setTotalScore(StringUtils.trimToNull(paper.getString("totalScore")));
        Integer pageCount = parsePageCount(paper.getString("pageCount"));
        result.setPageCount(pageCount == null ? imageCount : pageCount);
    }

    private Integer parsePageCount(String raw) {
        if (StringUtils.isBlank(raw)) {
            return null;
        }
        String digits = raw.replaceAll("\\D", "");
        if (digits.isEmpty() || digits.length() > 3) {
            return null;
        }
        int value = Integer.parseInt(digits);
        return value > 0 ? value : null;
    }

    private void fillAnswers(PaperAnalysisResult result, ChatResult response) {
        List<PaperQuestionNode> leaves = PaperTreeUtils.collectLeaves(result.getTree());
        if (leaves.isEmpty()) {
            result.getWarnings().add("题目树没有叶子节点，已跳过第二步");
            return;
        }
        result.setAnswerRawJson(response.getContent());
        result.setAnswerElapsedMs(response.getElapsedMs());
        List<PaperLeafAnswer> answers = parseAnswers(response.getContent());
        mergeAnswers(leaves, answers, result.getWarnings());
        log.info("[原卷分析] 第二步完成：叶子数={}, 模型返回答案数={}, costMs={}",
                leaves.size(), answers.size(), response.getElapsedMs());
    }

    private List<PaperLeafAnswer> parseAnswers(String content) {
        JSONObject json = JsonSupport.parseObject(content, STEP_ANSWER);
        JSONArray array = json.getJSONArray("answers");
        if (array == null || array.isEmpty()) {
            array = json.getJSONArray(JsonSupport.UNNAMED_ARRAY_KEY);
        }
        if (array == null || array.isEmpty()) {
            throw new RuntimeException(STEP_ANSWER + "：模型输出缺少 answers 数组");
        }
        return JSON.parseArray(array.toJSONString(), PaperLeafAnswer.class);
    }

    private void mergeAnswers(List<PaperQuestionNode> leaves, List<PaperLeafAnswer> answers, List<String> warnings) {
        Map<String, PaperLeafAnswer> byLeafId = new HashMap<>();
        Map<String, PaperLeafAnswer> byQuestionNo = new HashMap<>();
        for (PaperLeafAnswer answer : answers) {
            if (answer == null) {
                continue;
            }
            String leafId = StringUtils.trimToEmpty(answer.getLeafId());
            if (!leafId.isEmpty() && byLeafId.putIfAbsent(leafId, answer) != null) {
                warnings.add("模型对 leafId " + leafId + " 返回了多条答案，仅采用第一条");
            }
            String questionNo = StringUtils.trimToEmpty(answer.getQuestionNo());
            if (!questionNo.isEmpty()) {
                byQuestionNo.putIfAbsent(questionNo, answer);
            }
        }
        Map<String, Integer> questionNoCount = new HashMap<>();
        for (PaperQuestionNode leaf : leaves) {
            String qn = StringUtils.trimToEmpty(leaf.getQuestionNo());
            if (!qn.isEmpty()) {
                questionNoCount.merge(qn, 1, Integer::sum);
            }
        }
        Set<String> leafIds = new HashSet<>();
        Set<PaperLeafAnswer> consumed = Collections.newSetFromMap(new IdentityHashMap<>());
        for (PaperQuestionNode leaf : leaves) {
            leafIds.add(leaf.getId());
            PaperLeafAnswer answer = byLeafId.get(leaf.getId());
            if (answer != null) {
                consumed.add(answer);
            } else {
                String qn = StringUtils.trimToEmpty(leaf.getQuestionNo());
                if (!qn.isEmpty() && questionNoCount.getOrDefault(qn, 0) == 1) {
                    PaperLeafAnswer candidate = byQuestionNo.get(qn);
                    if (candidate != null && !consumed.contains(candidate)) {
                        answer = candidate;
                        consumed.add(candidate);
                        warnings.add("叶子 " + describe(leaf) + " 的答案按题号兜底匹配（该题号在本卷唯一），请人工核对");
                    }
                }
            }
            if (answer == null) {
                warnings.add("叶子 " + describe(leaf) + " 未获得答案");
                continue;
            }
            applyAnswer(leaf, answer, warnings);
        }
        for (PaperLeafAnswer answer : answers) {
            if (answer == null) {
                continue;
            }
            String leafId = StringUtils.trimToEmpty(answer.getLeafId());
            if (!leafId.isEmpty() && !leafIds.contains(leafId)) {
                warnings.add("模型返回了题目树中不存在的 leafId: " + leafId);
            }
        }
    }

    private void applyAnswer(PaperQuestionNode leaf, PaperLeafAnswer answer, List<String> warnings) {
        if (StringUtils.isBlank(answer.getStandardAnswer())) {
            warnings.add("叶子 " + describe(leaf) + " 的标准答案为空");
        }
        if (StringUtils.isBlank(answer.getSolution())) {
            warnings.add("叶子 " + describe(leaf) + " 缺少解题思路（solution 必填）");
        }
        leaf.setStandardAnswer(answer.getStandardAnswer());
        leaf.setSolution(answer.getSolution());
        leaf.setGradingSuggestion(answer.getGradingSuggestion());
        leaf.setAnswerType(answer.getAnswerType());
        leaf.setConfidence(answer.getConfidence());
        String suggestion = answer.getGradingSuggestion();
        if (StringUtils.isNotBlank(suggestion)
                && UNIQUE_MARK.matcher(suggestion).find() && SCORING_MARK.matcher(suggestion).find()) {
            warnings.add("叶子 " + describe(leaf) + " 的批改建议同时出现「答案唯一」与「评分标准」，两者互斥，请人工确认");
        }
    }

    private String describe(PaperQuestionNode leaf) {
        String questionNo = StringUtils.trimToEmpty(leaf.getQuestionNo());
        return questionNo.isEmpty() ? leaf.getId() : leaf.getId() + "（题号 " + questionNo + "）";
    }

    private JSONArray asArray(Object value) {
        if (value instanceof JSONArray array) {
            return array;
        }
        if (value instanceof JSONObject object) {
            JSONArray wrapped = new JSONArray();
            wrapped.add(object);
            return wrapped;
        }
        return null;
    }

    private String toJson(PaperAnalysisResult result) {
        String json = JSON.toJSONString(result);
        if (json.length() <= MAX_JSON_CHARS) {
            return json;
        }
        log.warn("[原卷分析] 结果 JSON 长度 {} 超过预留上限 {}，丢弃模型原始输出后落库", json.length(), MAX_JSON_CHARS);
        result.setTreeRawJson(null);
        result.setAnswerRawJson(null);
        return JSON.toJSONString(result);
    }

    private void markFailed(Long taskId, String message) {
        try {
            GradingTask task = requireTask(taskId);
            task.setPaperStatus(Statuses.PAPER_FAILED);
            task.setPaperError(JsonSupport.abbreviate(message == null ? "原卷分析失败" : message, 1500));
            taskRepository.save(task);
        } catch (Exception e) {
            log.error("[原卷分析] 回写失败状态异常：taskId={}, 原因={}", taskId, e.getMessage());
        }
    }

    /**
     * 读取任务的原卷分析结果；未完成或解析失败返回 null。
     */
    public PaperAnalysisResult loadResult(Long taskId) {
        GradingTask task = taskRepository.findById(taskId).orElse(null);
        if (task == null || StringUtils.isBlank(task.getPaperAnalysisJson())) {
            return null;
        }
        try {
            return JSON.parseObject(task.getPaperAnalysisJson(), PaperAnalysisResult.class);
        } catch (Exception e) {
            log.warn("[原卷分析] 解析已保存结果失败：taskId={}, 原因={}", taskId, e.getMessage());
            return null;
        }
    }

    /** 原卷分析摘要（给前端展示） */
    public Map<String, Object> summary(Long taskId) {
        GradingTask task = requireTask(taskId);
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("paperStatus", task.getPaperStatus());
        out.put("paperError", task.getPaperError());
        PaperAnalysisResult result = loadResult(taskId);
        if (result != null) {
            Map<String, Object> meta = new LinkedHashMap<>();
            meta.put("paperTitle", result.getPaperTitle());
            meta.put("subject", result.getSubject());
            meta.put("grade", result.getGrade());
            meta.put("totalScore", result.getTotalScore());
            meta.put("pageCount", result.getPageCount());
            meta.put("leafCount", result.getLeafCount());
            meta.put("warnings", result.getWarnings());
            out.put("meta", meta);
            List<Map<String, Object>> questions = new ArrayList<>();
            for (PaperQuestionIndex.Item item : PaperQuestionIndex.from(result).items()) {
                Map<String, Object> q = new LinkedHashMap<>();
                q.put("questionId", item.getQuestionId());
                q.put("questionNo", item.getQuestionNo());
                q.put("questionText", item.getQuestionText());
                q.put("questionType", item.getQuestionType());
                q.put("score", item.getScore());
                q.put("standardAnswer", item.getStandardAnswer());
                q.put("gradingSuggestion", item.getGradingSuggestion());
                q.put("pageNo", item.getPageNo());
                questions.add(q);
            }
            out.put("questions", questions);
        }
        return out;
    }

    private GradingTask requireTask(Long taskId) {
        return taskRepository.findById(taskId)
                .orElseThrow(() -> new BizException("任务不存在：" + taskId));
    }
}
