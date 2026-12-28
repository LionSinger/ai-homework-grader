package com.grader.answercard;

import com.alibaba.fastjson2.JSONObject;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;

/**
 * 答题卡「选择题区 / 填空题区」区块题数识别。
 *
 * <p>口径：选择题按题号计；填空题按空计（一题多空按多空分别计），与试卷叶子拆分的口径一致。
 * 独立服务为单任务批改，不做跨线程题数选举，本作业自算自用。</p>
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class AnswerCardRegionCountService {

    private static final int COUNT_MAX = 500;

    private static final String FALLBACK_COUNT_PROMPT = """
            # 题目数量统计
            请只统计这张图片中「REGION_TYPE」的题目数量，不要定位坐标、不要作答、不要输出任何解释性文字。
            计数口径：
            1. 选择题：每一个独立题号算 1 道，不看选项个数；
            2. 填空题：每一个空（下划线、括号、横线、方框）算 1 道；同一题有多个空时按多个空分别计数。
            只输出 JSON：{"count": 整数}
            """;

    private final VisionJsonClient visionJsonClient;

    /**
     * 数出裁切块内的题目数量。
     *
     * @param crop       裁切块；为空或裁切图缺失时返回 {@code null}
     * @param regionType 题型名（「选择题」/「填空题」）
     * @return 题目数量；调用失败或输出无法解析时返回 {@code null}（调用方回退题型筛选）
     */
    public Integer count(AnswerCardCrop crop, String regionType) {
        if (crop == null || crop.getModelImage() == null) {
            return null;
        }
        try {
            String prompt = FALLBACK_COUNT_PROMPT.replace("REGION_TYPE", regionType == null ? "" : regionType);
            String imageDataUri = ImageToolbox.toJpegDataUri(crop.getModelImage());
            JSONObject response = visionJsonClient.invoke(prompt, imageDataUri, obj -> parseCount(obj) != null);
            Integer count = parseCount(response);
            log.info("[答题卡/区块题数] {} 数量={}", regionType, count);
            return count;
        } catch (Exception e) {
            log.warn("[答题卡/区块题数] {} 计数失败，回退题型筛选: {}", regionType, e.getMessage());
            return null;
        }
    }

    static Integer parseCount(JSONObject response) {
        if (response == null) {
            return null;
        }
        Integer value = firstInt(response, "count", "questionCount", "choiceCount", "blankCount", "total", "num");
        if (value == null || value < 0 || value > COUNT_MAX) {
            return null;
        }
        return value;
    }

    private static Integer firstInt(JSONObject obj, String... keys) {
        for (String key : keys) {
            Object raw = obj.get(key);
            if (raw instanceof Number number) {
                return number.intValue();
            }
            if (raw instanceof String text && text.trim().matches("\\d+")) {
                return Integer.parseInt(text.trim());
            }
        }
        return null;
    }
}
