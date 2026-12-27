package com.grader.grading;

import lombok.Data;

/**
 * 批改解析中间结果（统一“无原卷单轮分析”与“有原卷逐题批改”两种模型输出）。
 */
@Data
public class GradeItem {

    private String questionId;

    private String questionNo;

    private String questionText;

    private String questionType;

    private String standardAnswer;

    private String studentAnswer;

    private String solution;

    private String gradingSuggestion;

    /** 正确 / 部分正确 / 错误 / 未作答 */
    private String verdict;

    /** 1 正确 / 2 半对 / 0 错误 */
    private int isCorrect;

    private Double questionScore;

    private Double answerScore;

    private String answerAnalysis;

    private String errorAnalysis;

    private Integer pageNumber;

    private String qBbox;

    private String aBbox;
}
