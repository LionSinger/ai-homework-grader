package com.grader.paper;

import lombok.Data;

/**
 * 第二步大模型单条作答结果。
 */
@Data
public class PaperLeafAnswer {

    /** 与题目树叶子节点 id 完全一致 */
    private String leafId;

    private String questionNo;

    private String answerType;

    private String standardAnswer;

    private String solution;

    private String gradingSuggestion;

    private String confidence;
}
