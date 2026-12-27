package com.grader.paper;

import lombok.Data;

import java.util.ArrayList;
import java.util.List;

/**
 * 试卷结构化分析结果：题目树（含回填的答案）与两次模型调用的诊断信息。
 */
@Data
public class PaperAnalysisResult {

    private String paperTitle;

    private String subject;

    private String grade;

    private String totalScore;

    private Integer pageCount;

    /** 题目树根节点列表（顺序即试卷顺序） */
    private List<PaperQuestionNode> tree = new ArrayList<>();

    /** 叶子（原子题目）数量 */
    private int leafCount;

    private long treeElapsedMs;

    private long answerElapsedMs;

    /** 结构性告警 */
    private List<String> warnings = new ArrayList<>();

    private String treeRawJson;

    private String answerRawJson;
}
