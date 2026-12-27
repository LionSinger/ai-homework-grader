package com.grader.paper;

import lombok.Data;

import java.util.ArrayList;
import java.util.List;

/**
 * 题目树节点（第一步模型输出结构，第二步答案回填到同一节点）。
 */
@Data
public class PaperQuestionNode {

    /** 全树唯一且稳定；模型漏填时由 PaperTreeUtils 按路径补全 */
    private String id;

    /** 派生题号（如 11.3.1），供批改与结果对齐使用 */
    private String qid;

    /** section：大题/分组/材料等非作答节点；question：可作答题目 */
    private String nodeType;

    /** 试卷上印的题号原文，如 "1"、"(1)"、"三" */
    private String questionNo;

    /** 分组标题或小题标题 */
    private String title;

    /** 题干原文 */
    private String stem;

    /** 该题主要出现在第几页，从 1 开始 */
    private Integer pageNo;

    /** 分值（字符串以兼容 "2" / "2分"） */
    private String score;

    /** choice / fill / essay */
    private String customQuestionType;

    private List<PaperQuestionNode> children = new ArrayList<>();

    // 以下由第二步回填，仅叶子节点有值
    private String standardAnswer;

    private String solution;

    private String gradingSuggestion;

    private String answerType;

    private String confidence;

    /** 叶子判定只看结构（无子节点即为原子题目） */
    public boolean leaf() {
        return children == null || children.isEmpty();
    }
}
