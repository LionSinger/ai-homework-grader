package com.grader.orientation;

import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 整批方向规律共识核心行为测试。
 */
class DirectionConsensusTest {

    @Test
    void shouldCorrectOutlierByUnimodalPattern() {
        int[] degrees = {90, 90, 0, 90};
        double[] scores = {0.95, 0.95, 0.95, 0.95};

        DirectionConsensus.ConsensusResult result = DirectionConsensus.solve(
                degrees, scores, DirectionConsensus.DEFAULT_LOW_CONF,
                DirectionConsensus.DEFAULT_LAMBDA, DirectionConsensus.DEFAULT_MAX_PERIOD);

        assertThat(result.unclear()).isFalse();
        assertThat(result.kind()).isEqualTo("unimodal");
        assertThat(result.matched()).isEqualTo(3);
        assertThat(result.outliers()).isEqualTo(1);
        for (DirectionConsensus.PageDecision page : result.pages()) {
            assertThat(page.suggestedDeg()).isEqualTo(90);
        }
        assertThat(result.pages().get(2).originalDeg()).isEqualTo(0);
        assertThat(result.pages().get(2).source()).isEqualTo("vote");
    }

    @Test
    void shouldFillLowConfidencePageByPeriodicPattern() {
        // 周期 2：[90, 270] 交替；第 3 页低置信度为 0°，由规律填充为 90°
        int[] degrees = {90, 270, 0, 270, 90, 270};
        double[] scores = {0.95, 0.95, 0.30, 0.95, 0.95, 0.95};

        DirectionConsensus.ConsensusResult result = DirectionConsensus.solve(
                degrees, scores, DirectionConsensus.DEFAULT_LOW_CONF, 0.5, DirectionConsensus.DEFAULT_MAX_PERIOD);

        assertThat(result.unclear()).isFalse();
        assertThat(result.kind()).isEqualTo("periodic");
        assertThat(result.pages().get(2).suggestedDeg()).isEqualTo(90);
        assertThat(result.pages().get(2).source()).isEqualTo("period");
        assertThat(result.pages().get(0).suggestedDeg()).isEqualTo(90);
        assertThat(result.pages().get(1).suggestedDeg()).isEqualTo(270);
    }

    @Test
    void shouldReturnUnclearWhenFewerThanFourPages() {
        int[] degrees = {90, 0, 90};
        double[] scores = {0.95, 0.95, 0.95};

        DirectionConsensus.ConsensusResult result = DirectionConsensus.solve(
                degrees, scores, DirectionConsensus.DEFAULT_LOW_CONF,
                DirectionConsensus.DEFAULT_LAMBDA, DirectionConsensus.DEFAULT_MAX_PERIOD);

        assertThat(result.unclear()).isTrue();
        assertThat(result.pages()).hasSize(3);
        for (int i = 0; i < degrees.length; i++) {
            assertThat(result.pages().get(i).suggestedDeg()).isEqualTo(degrees[i]);
        }
    }
}
