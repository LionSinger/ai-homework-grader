package com.grader.grading;

import org.junit.jupiter.api.Test;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 批改结果解析单元测试：覆盖逐题数组格式（有原卷）与单轮树形格式（无原卷）。
 */
class GradingResultParserTest {

    @Test
    void shouldParseQuestionArray() {
        String raw = """
                {
                  "questions": [
                    {"question_id": "1", "question_no": "1", "question_text": "1+1=?", "question_type": "fill",
                     "standard_answer": "2", "student_answer": "2", "is_correct": "正确",
                     "question_score": 10, "student_score": 10, "answer_analysis": "正确", "error_analysis": "",
                     "page_number": 1},
                    {"question_id": "2", "question_no": "2", "question_text": "2+2=?", "question_type": "fill",
                     "standard_answer": "4", "student_answer": "5", "is_correct": "错误",
                     "question_score": 10, "student_score": 0, "answer_analysis": "错误", "error_analysis": "计算失误",
                     "page_number": 2,
                     "q_bbox": [100, 100, 500, 300], "a_bbox": [120, 320, 480, 500]}
                  ]
                }
                """;
        List<GradeItem> items = GradingResultParser.parse(raw, true);
        assertThat(items).hasSize(2);
        GradeItem first = items.get(0);
        assertThat(first.getQuestionId()).isEqualTo("1");
        assertThat(first.getVerdict()).isEqualTo("正确");
        assertThat(first.getIsCorrect()).isEqualTo(1);
        assertThat(first.getAnswerScore()).isEqualTo(10.0);
        GradeItem second = items.get(1);
        assertThat(second.getVerdict()).isEqualTo("错误");
        assertThat(second.getIsCorrect()).isEqualTo(0);
        assertThat(second.getErrorAnalysis()).isEqualTo("计算失误");
        assertThat(second.getPageNumber()).isEqualTo(2);
        assertThat(second.getQBbox()).isEqualTo("[100,100,500,300]");
        assertThat(second.getABbox()).isEqualTo("[120,320,480,500]");
    }

    @Test
    void shouldComputePartialScoreWhenMissing() {
        String raw = """
                [{"question_id": "q1", "student_answer": "部分答案", "is_correct": "部分正确",
                  "question_score": 8}]
                """;
        List<GradeItem> items = GradingResultParser.parse(raw, false);
        assertThat(items).hasSize(1);
        assertThat(items.get(0).getVerdict()).isEqualTo("部分正确");
        assertThat(items.get(0).getIsCorrect()).isEqualTo(2);
        assertThat(items.get(0).getAnswerScore()).isEqualTo(4.0);
    }

    @Test
    void shouldParseSinglePassTree() {
        String raw = """
                {
                  "id": "paper", "nodeType": "paper", "title": "数学试卷",
                  "children": [
                    {"id": "一", "nodeType": "section", "title": "一、填空题", "stem": "", "children": [
                      {"id": "一-1", "nodeType": "question", "questionNo": "1", "stem": "1+1=?",
                       "pageNo": 1, "score": "10",
                       "questionType": {"category": "fill", "label": "填空题"},
                       "standardAnswer": "2", "solution": "1+1=2", "gradingSuggestion": "答案唯一。本题 10 分。",
                       "studentAnswer": "2", "isCorrect": "正确", "studentScore": "10", "errorReason": "",
                       "children": []},
                      {"id": "一-2", "nodeType": "question", "questionNo": "2", "stem": "2+2=?",
                       "pageNo": 2, "score": "10",
                       "questionType": {"category": "essay", "label": "解答题"},
                       "standardAnswer": "4", "solution": "2+2=4", "gradingSuggestion": "评分标准。满分 10 分。",
                       "studentAnswer": "3", "isCorrect": "错误", "studentScore": "0", "errorReason": "计算失误",
                       "children": []}
                    ]}
                  ]
                }
                """;
        List<GradeItem> items = GradingResultParser.parse(raw, false);
        assertThat(items).hasSize(2);
        assertThat(items.get(0).getQuestionId()).isEqualTo("一-1");
        assertThat(items.get(0).getQuestionType()).isEqualTo("fill");
        assertThat(items.get(0).getVerdict()).isEqualTo("正确");
        assertThat(items.get(0).getPageNumber()).isEqualTo(1);
        assertThat(items.get(1).getVerdict()).isEqualTo("错误");
        assertThat(items.get(1).getAnswerScore()).isEqualTo(0.0);
        assertThat(items.get(1).getErrorAnalysis()).isEqualTo("计算失误");
        assertThat(items.get(1).getPageNumber()).isEqualTo(2);
    }

    @Test
    void shouldWrapCodeBlockAndRepairEscapes() {
        String raw = "```json\n{\"questions\":[{\"question_id\":\"1\",\"student_answer\":\"\\\\frac{1}{2}\","
                + "\"standard_answer\":\"\\\\frac{1}{2}\",\"is_correct\":\"正确\",\"question_score\":4}]}\n```";
        List<GradeItem> items = GradingResultParser.parse(raw, true);
        assertThat(items).hasSize(1);
        assertThat(items.get(0).getVerdict()).isEqualTo("正确");
        assertThat(items.get(0).getAnswerScore()).isEqualTo(4.0);
    }

    @Test
    void shouldNormalizeVerdicts() {
        assertThat(GradingResultParser.normalizeVerdict("正确", "")).isEqualTo("正确");
        assertThat(GradingResultParser.normalizeVerdict("部分正确", "")).isEqualTo("部分正确");
        assertThat(GradingResultParser.normalizeVerdict("半对", "")).isEqualTo("部分正确");
        assertThat(GradingResultParser.normalizeVerdict("未作答", "")).isEqualTo("未作答");
        assertThat(GradingResultParser.normalizeVerdict("", "")).isEqualTo("未作答");
        assertThat(GradingResultParser.normalizeVerdict("", "有作答")).isEqualTo("错误");
    }
}
