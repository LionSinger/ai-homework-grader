package com.grader.llm;

import com.alibaba.fastjson2.JSONObject;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.within;

class ModelUsageTrackerTest {

    @Test
    void shouldAccumulateTokensAndCostAcrossCalls() {
        ModelUsageTracker.Context context = ModelUsageTracker.begin();
        try {
            // OpenAI 风格 usage：输入 500,000 tokens、输出 250,000 tokens，单价 2/8 元每百万
            ModelUsageTracker.record(JSONObject.parseObject(
                    "{\"prompt_tokens\":500000,\"completion_tokens\":250000,\"total_tokens\":750000}"), 2.0, 8.0);
            // DashScope 风格 usage：输入 100,000、输出 50,000
            ModelUsageTracker.record(JSONObject.parseObject(
                    "{\"input_tokens\":100000,\"output_tokens\":50000,\"total_tokens\":150000}"), 2.0, 8.0);
            // 无 usage 仍计一次调用
            ModelUsageTracker.record(null, 2.0, 8.0);

            ModelUsageTracker.Snapshot snapshot = ModelUsageTracker.snapshot(context);
            assertThat(snapshot.inputTokens()).isEqualTo(600_000);
            assertThat(snapshot.outputTokens()).isEqualTo(300_000);
            assertThat(snapshot.totalTokens()).isEqualTo(900_000);
            assertThat(snapshot.callCount()).isEqualTo(3);
            // 0.6 * 2 + 0.3 * 8 = 1.2 + 2.4 = 3.6 元
            assertThat(snapshot.cost()).isCloseTo(3.6, within(1e-6));
        } finally {
            ModelUsageTracker.end(context);
        }
    }

    @Test
    void shouldIgnoreUsageOutsideContextAndFillMissingTokensFromTotal() {
        ModelUsageTracker.record(JSONObject.parseObject("{\"input_tokens\":100}"), 1.0, 2.0);
        ModelUsageTracker.Context context = ModelUsageTracker.begin();
        try {
            ModelUsageTracker.record(JSONObject.parseObject(
                    "{\"prompt_tokens\":1000,\"total_tokens\":1500}"), 1.0, 2.0);
            ModelUsageTracker.Snapshot snapshot = ModelUsageTracker.snapshot(context);
            assertThat(snapshot.inputTokens()).isEqualTo(1000);
            assertThat(snapshot.outputTokens()).isEqualTo(500);
            assertThat(snapshot.totalTokens()).isEqualTo(1500);
            assertThat(snapshot.cost()).isCloseTo(0.002, within(1e-9));
        } finally {
            ModelUsageTracker.end(context);
        }
    }
}
