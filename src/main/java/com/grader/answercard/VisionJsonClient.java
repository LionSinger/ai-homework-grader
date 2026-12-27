package com.grader.answercard;

import com.alibaba.fastjson2.JSON;
import com.alibaba.fastjson2.JSONArray;
import com.alibaba.fastjson2.JSONObject;
import com.grader.llm.ChatResult;
import com.grader.llm.JsonSupport;
import com.grader.llm.ModelClient;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.apache.commons.lang3.StringUtils;
import org.springframework.stereotype.Component;

import java.util.List;
import java.util.function.Predicate;

/**
 * 答题卡流程的视觉模型 JSON 调用封装：系统提示词留空，图片以 Data URI 传入，
 * 自动兼容顶层数组响应（包装为 {@code _array}），支持基于契约的最小重试。
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class VisionJsonClient {

    /** 模型省略对象包装、直接输出顶层数组时的包装键 */
    public static final String UNNAMED_ARRAY_KEY = "_array";

    private final ModelClient modelClient;

    public JSONObject invoke(String prompt, String imageDataUri, Predicate<JSONObject> accept) {
        return invoke(null, prompt, imageDataUri, accept);
    }

    public JSONObject invoke(String modelOverride, String prompt, String imageDataUri,
                             Predicate<JSONObject> accept) {
        for (int attempt = 1; attempt <= 2; attempt++) {
            try {
                ChatResult result = modelClient.chat(modelOverride, "", prompt, List.of(imageDataUri));
                JSONObject parsed = parseObject(result.getContent());
                if (parsed != null && (accept == null || accept.test(parsed))) {
                    return parsed;
                }
                log.warn("[答题卡/视觉模型] 第{}次响应不满足契约，重试：{}", attempt, abbreviate(result.getContent()));
            } catch (Exception e) {
                log.warn("[答题卡/视觉模型] 第{}次调用/解析失败：{}", attempt, e.getMessage());
            }
        }
        return null;
    }

    public static JSONObject parseObject(String content) {
        String text = StringUtils.trimToEmpty(JsonSupport.cleanCodeBlock(content));
        if (text.isEmpty()) {
            return null;
        }
        try {
            JSONObject obj = JSON.parseObject(text);
            if (obj != null) {
                return obj;
            }
        } catch (Exception ignore) {
            // 继续尝试数组形态
        }
        try {
            JSONArray arr = JSON.parseArray(text);
            if (arr != null) {
                JSONObject wrapper = new JSONObject();
                wrapper.put(UNNAMED_ARRAY_KEY, arr);
                return wrapper;
            }
        } catch (Exception ignore) {
            // 解析失败
        }
        return null;
    }

    private static String abbreviate(String text) {
        String value = StringUtils.defaultString(text);
        return value.length() <= 200 ? value : value.substring(0, 200) + "…";
    }
}
