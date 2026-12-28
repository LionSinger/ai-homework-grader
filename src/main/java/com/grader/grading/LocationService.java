package com.grader.grading;

import com.alibaba.fastjson2.JSON;
import com.alibaba.fastjson2.JSONArray;
import com.alibaba.fastjson2.JSONObject;
import com.grader.answercard.AnswerCardContext;
import com.grader.answercard.AnswerCardCrop;
import com.grader.answercard.AnswerCardImage;
import com.grader.answercard.AnswerCardLayout;
import com.grader.answercard.BboxPair;
import com.grader.answercard.ChoiceQuestionLocator;
import com.grader.answercard.ImageToolbox;
import com.grader.file.FileStorageService;
import com.grader.llm.ChatResult;
import com.grader.llm.JsonSupport;
import com.grader.llm.ModelClient;
import com.grader.llm.ModelConfigService;
import com.grader.llm.prompts.GradingPrompts;
import com.grader.model.entity.HomeworkGroup;
import com.grader.model.entity.QuestionResult;
import com.grader.model.entity.TaskPage;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.apache.commons.lang3.StringUtils;
import org.springframework.stereotype.Service;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * 留痕定位：
 * - 涂卡区选择题优先用本地 CV（ChoiceQuestionLocator/CardGridLocator）定位；
 * - 其余题目用模型按三框协议（id_bbox_2d / ans_bbox_2d / area_bbox_2d）定位；
 * - 过滤全 0 与退化框（跨度<=1），按 q_bbox=id→area、a_bbox=ans→id→area 回退；
 * - 同页大量重复框时追加格式要求重试一次。
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class LocationService {

    private final ModelClient modelClient;
    private final ModelConfigService modelConfigService;
    private final FileStorageService storage;
    private final ChoiceQuestionLocator choiceQuestionLocator;

    public void locate(HomeworkGroup group, List<TaskPage> groupPages, List<QuestionResult> questions) {
        locate(group, groupPages, questions, new AnswerCardContext());
    }

    public void locate(HomeworkGroup group, List<TaskPage> groupPages, List<QuestionResult> questions,
                       AnswerCardContext cardContext) {
        if (groupPages == null || groupPages.isEmpty() || questions == null || questions.isEmpty()) {
            return;
        }
        int pageCount = groupPages.size();
        Map<Integer, List<QuestionResult>> byPage = new LinkedHashMap<>();
        for (int i = 1; i <= pageCount; i++) {
            byPage.put(i, new ArrayList<>());
        }
        for (QuestionResult q : questions) {
            int pageNo = q.getPageNo() == null ? 1 : q.getPageNo();
            pageNo = Math.max(1, Math.min(pageCount, pageNo));
            q.setPageNo(pageNo);
            byPage.get(pageNo).add(q);
        }
        String locationModel = modelConfigService.resolve().effectiveLocationModel();
        for (Map.Entry<Integer, List<QuestionResult>> entry : byPage.entrySet()) {
            int pageNo = entry.getKey();
            List<QuestionResult> onPage = entry.getValue();
            if (onPage.isEmpty()) {
                continue;
            }
            TaskPage page = groupPages.get(pageNo - 1);
            String pagePath = storage.resolve(page.getStoragePath()).toString();
            // 1) 涂卡区选择题本地题号定位
            Set<String> handled = locateChoiceByCard(pageNo, onPage, cardContext);
            // 2) 版面裁切块定位：无涂卡区时选择题区/填空题区走裁切图；有涂卡区时填空题区走裁切图
            handled.addAll(locateByLayoutCrops(pageNo, onPage, locationModel, cardContext, handled));
            // 3) 其余题目整页模型定位
            List<QuestionResult> remaining = onPage.stream()
                    .filter(q -> !handled.contains(q.getQuestionId()))
                    .toList();
            if (remaining.isEmpty()) {
                continue;
            }
            try {
                locatePage(pageNo, pagePath, remaining, locationModel,
                        cardContext != null && cardContext.isAnswerCardMode());
            } catch (Exception e) {
                log.warn("[留痕定位] 失败：groupId={}, 第{}页, 原因={}", group.getId(), pageNo, e.getMessage());
            }
        }
    }

    /**
     * 按答题卡版面裁切块定位：
     * - 无涂卡区时：选择题区裁切块定位选择题，填空题区裁切块定位填空题；
     * - 有涂卡区时：填空题区裁切块定位填空题（选择题已由涂卡区本地定位）。
     * 未命中裁切块坐标的题目不加入 handled，继续走整页定位兜底。
     */
    private Set<String> locateByLayoutCrops(int pageNo, List<QuestionResult> onPage, String locationModel,
                                            AnswerCardContext ctx, Set<String> alreadyHandled) {
        Set<String> handled = new LinkedHashSet<>();
        if (ctx == null) {
            return handled;
        }
        AnswerCardLayout layout = ctx.layoutOfPage(pageNo);
        if (layout == null || !layout.hasCrop()) {
            return handled;
        }
        // 无涂卡区时选择题走选择题区裁切；有涂卡区时选择题已由涂卡区本地定位
        if (layout.getChoice() != null && !layout.hasCard()) {
            List<QuestionResult> choices = onPage.stream()
                    .filter(q -> !alreadyHandled.contains(q.getQuestionId()))
                    .filter(q -> ctx.isChoiceQuestion(q.getQuestionId()) || isChoiceType(q.getQuestionType()))
                    .toList();
            if (!choices.isEmpty()) {
                try {
                    handled.addAll(locatePageWithCrop(pageNo, layout.getChoice(), choices, locationModel,
                            ctx.isAnswerCardMode()));
                } catch (Exception e) {
                    log.warn("[留痕定位] 选择题区裁切定位失败：page={}, 原因={}", pageNo, e.getMessage());
                }
            }
        }
        if (layout.getBlank() != null) {
            List<QuestionResult> blanks = onPage.stream()
                    .filter(q -> !alreadyHandled.contains(q.getQuestionId()))
                    .filter(q -> !handled.contains(q.getQuestionId()))
                    .filter(q -> isBlankType(q.getQuestionType()))
                    .toList();
            if (!blanks.isEmpty()) {
                try {
                    handled.addAll(locatePageWithCrop(pageNo, layout.getBlank(), blanks, locationModel,
                            ctx.isAnswerCardMode()));
                } catch (Exception e) {
                    log.warn("[留痕定位] 填空题区裁切定位失败：page={}, 原因={}", pageNo, e.getMessage());
                }
            }
        }
        return handled;
    }

    private Set<String> locatePageWithCrop(int pageNo, AnswerCardCrop crop, List<QuestionResult> questions,
                                           String locationModel, boolean answerCardMode) {
        Set<String> matched = new LinkedHashSet<>();
        if (questions.isEmpty() || crop == null || crop.getModelImage() == null) {
            return matched;
        }
        List<Map<String, Object>> list = buildLocationList(questions);
        String userPrompt = GradingPrompts.buildLocationUserPrompt(JSON.toJSONString(list), pageNo);
        String dataUri = ImageToolbox.toJpegDataUri(crop.getModelImage());
        JSONArray array = fetchArray(locationModel, userPrompt, List.of(dataUri));
        if (isDuplicated(questions, array, answerCardMode) && questions.size() >= 3) {
            log.warn("[留痕定位] page={} 裁切块检测到大量重复定位框，追加格式要求重试一次", pageNo);
            try {
                JSONArray retried = fetchArray(locationModel,
                        userPrompt + GradingPrompts.JSON_RETRY_SUFFIX, List.of(dataUri));
                if (score(retried, answerCardMode) > score(array, answerCardMode)) {
                    array = retried;
                }
            } catch (Exception e) {
                log.warn("[留痕定位] 裁切块重复框重试失败，沿用首次结果：{}", e.getMessage());
            }
        }
        Map<String, QuestionResult> byId = new LinkedHashMap<>();
        for (QuestionResult q : questions) {
            byId.put(q.getQuestionId(), q);
        }
        for (int i = 0; i < array.size(); i++) {
            JSONObject item = array.getJSONObject(i);
            if (item == null) {
                continue;
            }
            String qid = firstText(item, "question_id", "questionId", "id");
            QuestionResult q = byId.get(qid);
            if (q == null) {
                continue;
            }
            JSONArray localQ = resolveQBox(item, answerCardMode);
            JSONArray localA = resolveABox(item, answerCardMode);
            JSONArray pageQ = localQ == null ? null : crop.toPageBox(localQ);
            JSONArray pageA = localA == null ? null : crop.toPageBox(localA);
            if (pageQ != null) {
                q.setQBbox(JSON.toJSONString(pageQ));
            }
            if (pageA != null) {
                q.setABbox(JSON.toJSONString(pageA));
            }
            if (pageQ != null || pageA != null) {
                matched.add(qid);
            }
        }
        log.info("[留痕定位] page={}, 裁切定位题目数={}, 命中={}, answerCardMode={}",
                pageNo, questions.size(), matched.size(), answerCardMode);
        return matched;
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

    private Set<String> locateChoiceByCard(int pageNo, List<QuestionResult> onPage, AnswerCardContext ctx) {
        Set<String> handled = new LinkedHashSet<>();
        if (ctx == null) {
            return handled;
        }
        AnswerCardImage card = ctx.cardOfPage(pageNo);
        if (card == null) {
            return handled;
        }
        List<QuestionResult> choices = onPage.stream()
                .filter(q -> ctx.isChoiceQuestion(q.getQuestionId()))
                .toList();
        if (choices.isEmpty()) {
            return handled;
        }
        List<String> qids = choices.stream().map(QuestionResult::getQuestionId).toList();
        Map<String, String> printed = ctx.getPrintedNoByPage().getOrDefault(pageNo, Map.of());
        List<String> promptIds = new ArrayList<>();
        for (String qid : qids) {
            promptIds.add(printed.getOrDefault(qid, qid));
        }
        Map<String, BboxPair> boxes = choiceQuestionLocator.locate(card, qids, promptIds);
        for (QuestionResult q : choices) {
            handled.add(q.getQuestionId());
            BboxPair pair = boxes.get(q.getQuestionId());
            if (pair == null) {
                continue;
            }
            JSONArray qBox = firstUsable(pair.getAreaBbox(), pair.getIdBbox());
            JSONArray aBox = firstUsable(pair.getAnsBbox(), pair.getIdBbox(), pair.getAreaBbox());
            if (qBox != null) {
                q.setQBbox(JSON.toJSONString(qBox));
            }
            if (aBox != null) {
                q.setABbox(JSON.toJSONString(aBox));
            }
        }
        log.info("[留痕定位] 涂卡选择题本地定位 page={}, 题数={}, 命中={}", pageNo, choices.size(), boxes.size());
        return handled;
    }

    private List<Map<String, Object>> buildLocationList(List<QuestionResult> questions) {
        List<Map<String, Object>> list = new ArrayList<>();
        for (QuestionResult q : questions) {
            Map<String, Object> item = new LinkedHashMap<>();
            item.put("question_id", q.getQuestionId());
            item.put("question_no", StringUtils.defaultString(q.getQuestionNo()));
            item.put("student_answer", StringUtils.defaultString(q.getStudentAnswer()));
            list.add(item);
        }
        return list;
    }

    private void locatePage(int pageNo, String pagePath, List<QuestionResult> questions,
                            String locationModel, boolean answerCardMode) {
        List<Map<String, Object>> list = buildLocationList(questions);
        String userPrompt = GradingPrompts.buildLocationUserPrompt(JSON.toJSONString(list), pageNo);
        JSONArray array = fetchArray(locationModel, userPrompt, pagePath);
        Map<String, QuestionResult> byId = new LinkedHashMap<>();
        for (QuestionResult q : questions) {
            byId.put(q.getQuestionId(), q);
        }
        // 同页大量题目复用同一个框视为模型定位失败，追加格式要求重试一次并择优
        if (isDuplicated(questions, array, answerCardMode) && questions.size() >= 3) {
            log.warn("[留痕定位] page={} 检测到大量重复定位框，追加格式要求重试一次", pageNo);
            try {
                JSONArray retried = fetchArray(locationModel, userPrompt + GradingPrompts.JSON_RETRY_SUFFIX, pagePath);
                if (score(retried, answerCardMode) > score(array, answerCardMode)) {
                    array = retried;
                }
            } catch (Exception e) {
                log.warn("[留痕定位] 重复框重试失败，沿用首次结果：{}", e.getMessage());
            }
        }
        int matched = 0;
        for (int i = 0; i < array.size(); i++) {
            JSONObject item = array.getJSONObject(i);
            if (item == null) {
                continue;
            }
            String qid = firstText(item, "question_id", "questionId", "id");
            QuestionResult q = byId.get(qid);
            if (q == null) {
                continue;
            }
            JSONArray qBox = resolveQBox(item, answerCardMode);
            JSONArray aBox = resolveABox(item, answerCardMode);
            if (qBox != null) {
                q.setQBbox(JSON.toJSONString(qBox));
            }
            if (aBox != null) {
                q.setABbox(JSON.toJSONString(aBox));
            }
            if (qBox != null || aBox != null) {
                matched++;
            }
        }
        log.info("[留痕定位] page={}, 题目数={}, 命中坐标数={}, answerCardMode={}",
                pageNo, questions.size(), matched, answerCardMode);
    }

    private JSONArray fetchArray(String locationModel, String userPrompt, String pagePath) {
        return fetchArray(locationModel, userPrompt, List.of(pagePath));
    }

    private JSONArray fetchArray(String locationModel, String userPrompt, List<String> imageSources) {
        try {
            ChatResult result = modelClient.chat(locationModel, GradingPrompts.LOCATION_SYSTEM,
                    userPrompt, imageSources);
            return JsonSupport.parseArray(result.getContent(), "坐标定位");
        } catch (RuntimeException first) {
            ChatResult retry = modelClient.chat(locationModel, GradingPrompts.LOCATION_SYSTEM,
                    userPrompt + GradingPrompts.JSON_RETRY_SUFFIX, imageSources);
            return JsonSupport.parseArray(retry.getContent(), "坐标定位");
        }
    }

    /**
     * 三框协议解析 + 退化框过滤 + q_bbox=a_bbox 回退口径：
     * - q_bbox：答题卡模式 id→area；同卷模式 id→area（legacy q_bbox 兼容）
     * - a_bbox：答题卡模式 ans→id→area；同卷模式仅 ans（legacy a_bbox）
     */
    private static JSONArray resolveQBox(JSONObject item, boolean answerCardMode) {
        JSONArray id = arr(item, "id_bbox_2d", "id_bbox", "idBbox");
        JSONArray area = arr(item, "area_bbox_2d", "area_bbox", "areaBbox");
        JSONArray legacyQ = arr(item, "q_bbox", "qBbox", "bbox_2d");
        if (!answerCardMode) {
            return firstUsable(legacyQ, id, area);
        }
        return firstUsable(id, area, legacyQ);
    }

    private static JSONArray resolveABox(JSONObject item, boolean answerCardMode) {
        JSONArray ans = arr(item, "ans_bbox_2d", "ans_bbox", "a_bbox", "aBbox");
        JSONArray id = arr(item, "id_bbox_2d", "id_bbox", "idBbox");
        JSONArray area = arr(item, "area_bbox_2d", "area_bbox", "areaBbox");
        if (!answerCardMode) {
            return firstUsable(ans);
        }
        return firstUsable(ans, id, area);
    }

    private static JSONArray arr(JSONObject obj, String... keys) {
        for (String key : keys) {
            JSONArray value = obj.getJSONArray(key);
            if (value != null && value.size() >= 4) {
                return value;
            }
            String text = obj.getString(key);
            if (StringUtils.isNotBlank(text)) {
                try {
                    JSONArray parsed = JSONArray.parse(text);
                    if (parsed != null && parsed.size() >= 4) {
                        return parsed;
                    }
                } catch (Exception ignore) {
                    // 忽略非法格式
                }
            }
        }
        return null;
    }

    /** 按顺序取第一个可用框（非全 0、合法矩形、非退化框） */
    static JSONArray firstUsable(JSONArray... candidates) {
        for (JSONArray candidate : candidates) {
            JSONArray normalized = BboxPair.normalize(candidate);
            if (normalized != null && !BboxPair.isDegenerateBbox(normalized)) {
                return normalized;
            }
        }
        return null;
    }

    private static boolean isDuplicated(List<QuestionResult> questions, JSONArray array, boolean answerCardMode) {
        Set<String> distinct = new HashSetWrapper();
        int located = 0;
        Map<String, QuestionResult> byId = new HashMap<>();
        for (QuestionResult q : questions) {
            byId.put(q.getQuestionId(), q);
        }
        for (int i = 0; i < array.size(); i++) {
            JSONObject item = array.getJSONObject(i);
            if (item == null) continue;
            String qid = firstText(item, "question_id", "questionId", "id");
            if (!byId.containsKey(qid)) continue;
            JSONArray qBox = resolveQBox(item, answerCardMode);
            JSONArray aBox = resolveABox(item, answerCardMode);
            JSONArray anchor = aBox != null ? aBox : qBox;
            if (anchor != null) {
                located++;
                distinct.add(JSON.toJSONString(anchor));
            }
        }
        return located >= 3 && distinct.size() == 1;
    }

    private static int score(JSONArray array, boolean answerCardMode) {
        int count = 0;
        Set<String> distinct = new HashSetWrapper();
        for (int i = 0; i < array.size(); i++) {
            JSONObject item = array.getJSONObject(i);
            if (item == null) continue;
            JSONArray qBox = resolveQBox(item, answerCardMode);
            JSONArray aBox = resolveABox(item, answerCardMode);
            JSONArray anchor = aBox != null ? aBox : qBox;
            if (anchor != null) {
                count++;
                distinct.add(JSON.toJSONString(anchor));
            }
        }
        return count + distinct.size() * 10;
    }

    private static final class HashSetWrapper extends java.util.HashSet<String> {
    }

    private static String firstText(JSONObject obj, String... keys) {
        for (String key : keys) {
            Object value = obj.get(key);
            if (value != null) {
                String text = String.valueOf(value).trim();
                if (!text.isEmpty()) {
                    return text;
                }
            }
        }
        return null;
    }
}
