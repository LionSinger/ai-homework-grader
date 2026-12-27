package com.grader.answercard;

import com.alibaba.fastjson2.JSONArray;
import com.alibaba.fastjson2.JSONObject;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.apache.commons.lang3.StringUtils;
import org.springframework.stereotype.Service;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * 从涂卡区图片提取题号 → 学生填涂选项。
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class ChoiceAnswerExtractor {

    private final VisionJsonClient visionJsonClient;

    public Map<String, String> extract(AnswerCardImage card) {
        if (card == null || card.getColorCard() == null) {
            return Map.of();
        }
        try {
            String imageDataUri = ImageToolbox.toJpegDataUri(card.getColorCard());
            JSONObject response = visionJsonClient.invoke(PromptResources.ANSWER_CARD_CHOICE_EXTRACT, imageDataUri,
                    ChoiceAnswerExtractor::hasAnswerContract);
            Map<String, String> answers = parseAnswers(response);
            log.info("[答题卡/选择题信息] 提取到 {} 条填涂结果：{}", answers.size(), answers);
            return answers;
        } catch (Exception e) {
            log.warn("[答题卡/选择题信息] 提取失败，按无填涂信息批改: {}", e.getMessage());
            return Map.of();
        }
    }

    static boolean hasAnswerContract(JSONObject response) {
        return response != null
                && !(response.size() == 1 && response.containsKey(VisionJsonClient.UNNAMED_ARRAY_KEY));
    }

    static Map<String, String> parseAnswers(JSONObject response) {
        Map<String, String> answers = new LinkedHashMap<>();
        if (response == null) {
            return answers;
        }
        Object container = response.get("answers");
        if (container == null) {
            container = response.get(VisionJsonClient.UNNAMED_ARRAY_KEY);
        }
        if (container instanceof JSONObject answerObject) {
            for (String key : answerObject.keySet()) {
                put(answers, key, answerObject.getString(key));
            }
            return answers;
        }
        if (container instanceof JSONArray answerArray) {
            for (int i = 0; i < answerArray.size(); i++) {
                JSONObject item = answerArray.getJSONObject(i);
                if (item == null) continue;
                String no = firstNonBlank(item.getString("no"), item.getString("question_id"),
                        item.getString("questionNo"), item.getString("questionId"));
                String selected = firstNonBlank(item.getString("selected"), item.getString("answer"),
                        item.getString("option"));
                put(answers, no, selected);
            }
            return answers;
        }
        for (String key : response.keySet()) {
            if ("hasCard".equalsIgnoreCase(key) || "region".equalsIgnoreCase(key)) continue;
            put(answers, key, response.getString(key));
        }
        return answers;
    }

    private static void put(Map<String, String> answers, String no, String selected) {
        if (StringUtils.isBlank(no) || StringUtils.isBlank(selected)) {
            return;
        }
        answers.put(no.trim(), selected.replaceAll("[\\s,，、;；]", "").toUpperCase());
    }

    private static String firstNonBlank(String... values) {
        for (String value : values) {
            if (StringUtils.isNotBlank(value)) return value;
        }
        return null;
    }
}
