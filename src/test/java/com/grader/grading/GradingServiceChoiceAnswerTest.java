package com.grader.grading;

import com.grader.answercard.AnswerCardContext;
import com.grader.model.Statuses;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 涂卡选择题回填单元测试：对错判定必须沿用模型输出的 is_correct，不能用标准答案字符串比对。
 */
class GradingServiceChoiceAnswerTest {

    @Test
    void shouldKeepModelCorrectVerdictWhenStandardAnswerContainsOptionText() {
        GradeItem item = choiceItem("21", "C. See various wild animals.",
                2.5, Statuses.VERDICT_CORRECT, 1, 2.5);
        item.setStudentAnswer("C");
        item.setErrorAnalysis("");
        AnswerCardContext context = choiceContext("21", "C");

        GradingService.applyChoiceAnswers(List.of(item), context);

        assertThat(item.getStudentAnswer()).isEqualTo("C");
        assertThat(item.getVerdict()).isEqualTo(Statuses.VERDICT_CORRECT);
        assertThat(item.getIsCorrect()).isEqualTo(1);
        assertThat(item.getAnswerScore()).isEqualTo(2.5);
        assertThat(item.getErrorAnalysis()).isEmpty();
    }

    @Test
    void shouldKeepModelWrongVerdictWhenStandardAnswerMissing() {
        GradeItem item = choiceItem("1", "无法确定：缺少听力录音原文及官方答案",
                1.5, Statuses.VERDICT_WRONG, 0, 0.0);
        item.setStudentAnswer("A");
        item.setErrorAnalysis("答案错误");
        AnswerCardContext context = choiceContext("1", "A");

        GradingService.applyChoiceAnswers(List.of(item), context);

        assertThat(item.getVerdict()).isEqualTo(Statuses.VERDICT_WRONG);
        assertThat(item.getIsCorrect()).isEqualTo(0);
        assertThat(item.getAnswerScore()).isEqualTo(0.0);
        assertThat(item.getErrorAnalysis()).isEqualTo("答案错误");
    }

    @Test
    void shouldKeepModelPartialVerdictAndScoreWhenBackfillStudentAnswer() {
        GradeItem item = choiceItem("41", "D. brightly",
                1.0, Statuses.VERDICT_PARTIAL, 2, 0.5);
        item.setStudentAnswer("");
        item.setErrorAnalysis("部分扣分");
        AnswerCardContext context = choiceContext("41", "D");

        GradingService.applyChoiceAnswers(List.of(item), context);

        assertThat(item.getStudentAnswer()).isEqualTo("D");
        assertThat(item.getVerdict()).isEqualTo(Statuses.VERDICT_PARTIAL);
        assertThat(item.getIsCorrect()).isEqualTo(2);
        assertThat(item.getAnswerScore()).isEqualTo(0.5);
        assertThat(item.getErrorAnalysis()).isEqualTo("部分扣分");
    }

    private static GradeItem choiceItem(String questionId, String standardAnswer, double fullScore,
                                        String verdict, int isCorrect, double answerScore) {
        GradeItem item = new GradeItem();
        item.setQuestionId(questionId);
        item.setQuestionNo(questionId);
        item.setQuestionType("choice");
        item.setStandardAnswer(standardAnswer);
        item.setQuestionScore(fullScore);
        item.setVerdict(verdict);
        item.setIsCorrect(isCorrect);
        item.setAnswerScore(answerScore);
        return item;
    }

    private static AnswerCardContext choiceContext(String questionId, String answer) {
        AnswerCardContext context = new AnswerCardContext();
        context.setChoiceAnswers(Map.of(questionId, answer));
        return context;
    }
}
