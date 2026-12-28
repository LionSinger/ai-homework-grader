package com.grader.answercard;

import lombok.Getter;
import lombok.Setter;

import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.Map;
import java.util.Set;

/**
 * 一份作业的答题卡处理上下文：涂卡区/版面、填涂提取结果与选择题题号集合。
 */
@Getter
@Setter
public class AnswerCardContext {

    /** 是否答题卡模式（影响 q_bbox / a_bbox 的回退口径） */
    private boolean answerCardMode;

    /** 带卡页的页码 → 版面布局（独立服务一份作业通常只在首页检测涂卡区） */
    private Map<Integer, AnswerCardLayout> layoutsByPage = new LinkedHashMap<>();

    /** 带卡页的页码 → 试卷题目 qid → 印刷题号（用于结构分析提示词） */
    private Map<Integer, Map<String, String>> printedNoByPage = new LinkedHashMap<>();

    /** 试卷题目 qid（leafId） → 学生填涂选项（如 A / BC） */
    private Map<String, String> choiceAnswers = new LinkedHashMap<>();

    /** 选择题的 qid 集合（无论是否作答，均走本地题号定位） */
    private Set<String> choiceQuestionIds = new LinkedHashSet<>();

    /** 版面检测所在页（组内页码，从 1 开始） */
    private Integer pageNumber;

    /** 区块题数：选择题数量（切分边界）；null 表示未计数或计数失败 */
    private Integer choiceCount;

    /** 区块题数：填空题数量（切分边界）；null 表示未计数或计数失败 */
    private Integer blankCount;

    public AnswerCardLayout layoutOfPage(int pageNo) {
        return layoutsByPage.get(pageNo);
    }

    public AnswerCardImage cardOfPage(int pageNo) {
        AnswerCardLayout layout = layoutsByPage.get(pageNo);
        return layout == null ? null : layout.getCard();
    }

    public boolean hasChoiceAnswers() {
        return !choiceAnswers.isEmpty();
    }

    public boolean isChoiceQuestion(String questionId) {
        return questionId != null && choiceQuestionIds.contains(questionId);
    }
}
