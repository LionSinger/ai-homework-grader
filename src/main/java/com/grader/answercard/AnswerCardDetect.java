package com.grader.answercard;

import com.alibaba.fastjson2.JSONArray;
import lombok.Getter;

/**
 * 答题卡版面检测结果：一次视觉模型调用判断是否存在涂卡区，并给出选择题区/填空题区包围盒。
 * 坐标均为整页归一化 0~1000。
 */
@Getter
public class AnswerCardDetect {

    private final boolean hasCard;
    private final JSONArray cardRegion;
    private final JSONArray choiceRegion;
    private final JSONArray blankRegion;
    private final Double choiceScore;
    private final Double blankScore;

    public AnswerCardDetect(boolean hasCard, JSONArray cardRegion, JSONArray choiceRegion, JSONArray blankRegion,
                            Double choiceScore, Double blankScore) {
        this.hasCard = hasCard;
        this.cardRegion = cardRegion;
        this.choiceRegion = choiceRegion;
        this.blankRegion = blankRegion;
        this.choiceScore = choiceScore;
        this.blankScore = blankScore;
    }

    public static AnswerCardDetect empty() {
        return new AnswerCardDetect(false, null, null, null, null, null);
    }
}
