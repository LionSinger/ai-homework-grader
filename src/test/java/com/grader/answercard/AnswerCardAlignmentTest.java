package com.grader.answercard;

import com.alibaba.fastjson2.JSONArray;
import com.alibaba.fastjson2.JSONObject;
import org.junit.jupiter.api.Test;

import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

class AnswerCardAlignmentTest {

    @Test
    void shouldParseChoiceAnswersFromArrayAndObjectForms() {
        JSONObject arrayForm = JSONObject.parseObject(
                "{\"answers\":[{\"no\":\"1\",\"selected\":\"a\"},{\"no\":\"2\",\"selected\":\"b,c\"},{\"no\":\"3\",\"selected\":\"\"}]}");
        Map<String, String> fromArray = ChoiceAnswerExtractor.parseAnswers(arrayForm);
        assertThat(fromArray).containsEntry("1", "A").containsEntry("2", "BC").doesNotContainKey("3");

        JSONObject objectForm = JSONObject.parseObject("{\"1\":\"A\",\"2\":\"BD\"}");
        assertThat(ChoiceAnswerExtractor.parseAnswers(objectForm)).containsEntry("1", "A").containsEntry("2", "BD");
    }

    @Test
    void shouldRejectZeroAndDegenerateBbox() {
        assertThat(BboxPair.normalize(JSONArray.parseArray("[0,0,0,0]"))).isNull();
        assertThat(BboxPair.normalize(JSONArray.parseArray("[10,20,10,40]"))).isNull();
        assertThat(BboxPair.isDegenerateBbox(JSONArray.parseArray("[10,20,11,40]"))).isTrue();
        assertThat(BboxPair.isDegenerateBbox(JSONArray.parseArray("[10,20,60,40]"))).isFalse();
        assertThat(BboxPair.normalize(JSONArray.parseArray("[10,20,60,40]"))).containsExactly(10, 20, 60, 40);
    }

    @Test
    void shouldRecognizeChoiceQuestionTypes() {
        assertThat(AnswerCardProcessor.isChoiceType("选择题")).isTrue();
        assertThat(AnswerCardProcessor.isChoiceType("single_choice")).isTrue();
        assertThat(AnswerCardProcessor.isChoiceType("填空题")).isFalse();
    }

    @Test
    void shouldCheckCardCellsUsableWithTailTolerance() {
        assertThat(AnswerCardProcessor.isCardCellsUsable(55, java.util.List.of("1", "55"))).isTrue();
        assertThat(AnswerCardProcessor.isCardCellsUsable(50, java.util.List.of("1", "55"))).isFalse();
        assertThat(AnswerCardProcessor.isCardCellsUsable(60, java.util.List.of("1", "55"))).isTrue();
        assertThat(AnswerCardProcessor.isCardCellsUsable(61, java.util.List.of("1", "55"))).isFalse();
        assertThat(AnswerCardProcessor.isCardCellsUsable(55, java.util.List.of())).isFalse();
    }
}
