package com.grader.grading;

import com.grader.model.Statuses;
import com.grader.model.entity.QuestionResult;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.within;

class AnnotationAlignmentTest {

    @Test
    void shouldNotAnnotateUnansweredOrBlankAnswer() {
        QuestionResult unanswered = new QuestionResult();
        unanswered.setVerdict(Statuses.VERDICT_UNANSWERED);
        unanswered.setStudentAnswer("");
        assertThat(AnnotationService.shouldAnnotate(unanswered)).isFalse();

        QuestionResult noAnswerText = new QuestionResult();
        noAnswerText.setVerdict(Statuses.VERDICT_WRONG);
        noAnswerText.setStudentAnswer("  ");
        assertThat(AnnotationService.shouldAnnotate(noAnswerText)).isFalse();

        QuestionResult answered = new QuestionResult();
        answered.setVerdict(Statuses.VERDICT_WRONG);
        answered.setStudentAnswer("5");
        assertThat(AnnotationService.shouldAnnotate(answered)).isTrue();
    }

    @Test
    void shouldComputeMeanABboxHeightOverNonEssayQuestionsOnly() {
        QuestionResult fill1 = new QuestionResult();
        fill1.setQuestionType("填空题");
        fill1.setABbox("[100,100,200,200]"); // 高度 100
        QuestionResult fill2 = new QuestionResult();
        fill2.setQuestionType("fill");
        fill2.setABbox("[100,300,200,500]"); // 高度 200
        QuestionResult essay = new QuestionResult();
        essay.setQuestionType("解答");
        essay.setABbox("[100,600,900,990]"); // 不参与统计
        double mean = AnnotationService.meanNonEssayABboxHeightRatio(List.of(fill1, fill2, essay));
        assertThat(mean).isCloseTo(150.0, within(0.001));
    }

    @Test
    void shouldResolveTopicFontSizeFromMeanHeight() {
        // 均值 100（归一化）在 1000px 高页面上 → 100px，错因字号取一半 = 50px
        assertThat(AnnotationService.resolveErrorAnalysisFontSize(100, 1000)).isCloseTo(50f, within(0.01f));
        assertThat(AnnotationService.resolveErrorAnalysisFontSize(0, 1000)).isGreaterThanOrEqualTo(18f);
    }
}
