package com.grader.grading;

import com.grader.paper.PaperAnalysisResult;
import com.grader.paper.PaperQuestionIndex;
import com.grader.paper.PaperQuestionNode;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 答题卡分路切分单元测试：按区块题数优先，题数缺失时按题型回退。
 */
class GradingRouteSplitTest {

    @Test
    void shouldSplitByRegionCountsAndCardChoiceIds() {
        List<PaperQuestionIndex.Item> leaves = List.of(
                leaf("1", "choice"),
                leaf("2", "choice"),
                leaf("3", "fill"),
                leaf("4", "essay"));

        GradingService.RouteSplit split = GradingService.splitRouteLeaves(leaves, 2, 1, Set.of("1"));

        assertThat(split.cardChoice()).extracting(PaperQuestionIndex.Item::getQuestionId).containsExactly("1");
        assertThat(split.choiceCrop()).extracting(PaperQuestionIndex.Item::getQuestionId).containsExactly("2");
        assertThat(split.blankCrop()).extracting(PaperQuestionIndex.Item::getQuestionId).containsExactly("3");
        assertThat(split.remaining()).extracting(PaperQuestionIndex.Item::getQuestionId).containsExactly("4");
    }

    @Test
    void shouldFallbackToQuestionTypeWhenCountsMissing() {
        List<PaperQuestionIndex.Item> leaves = List.of(
                leaf("1", "choice"),
                leaf("2", "fill"),
                leaf("3", "essay"),
                leaf("4", "single_choice"));

        GradingService.RouteSplit split = GradingService.splitRouteLeaves(leaves, null, null, Set.of());

        assertThat(split.cardChoice()).isEmpty();
        assertThat(split.choiceCrop()).extracting(PaperQuestionIndex.Item::getQuestionId).containsExactly("1", "4");
        assertThat(split.blankCrop()).extracting(PaperQuestionIndex.Item::getQuestionId).containsExactly("2");
        assertThat(split.remaining()).extracting(PaperQuestionIndex.Item::getQuestionId).containsExactly("3");
    }

    private static PaperQuestionIndex.Item leaf(String qid, String type) {
        PaperQuestionNode node = new PaperQuestionNode();
        node.setId(qid);
        node.setQid(qid);
        node.setNodeType("question");
        node.setQuestionNo(qid);
        node.setCustomQuestionType(type);
        PaperAnalysisResult result = new PaperAnalysisResult();
        result.setTree(List.of(node));
        return PaperQuestionIndex.from(result).items().get(0);
    }
}
