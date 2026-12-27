package com.grader.llm;

import com.alibaba.fastjson2.JSONObject;
import lombok.Getter;

/**
 * 线程级模型用量统计：在批改一份作业的线程内开启上下文后，
 * 该线程上所有模型调用的 token 用量与估算费用都会累计到当前作业。
 */
public final class ModelUsageTracker {

    private static final ThreadLocal<Context> CURRENT = new ThreadLocal<>();

    private ModelUsageTracker() {
    }

    /** 开启当前线程的统计上下文（每份作业开始时调用） */
    public static Context begin() {
        Context context = new Context();
        CURRENT.set(context);
        return context;
    }

    /** 结束统计并清理线程上下文 */
    public static void end(Context context) {
        if (context != null && CURRENT.get() == context) {
            CURRENT.remove();
        } else if (context == null) {
            CURRENT.remove();
        }
    }

    /**
     * 记录一次模型调用的 usage 与估算费用（无上下文时忽略，例如原卷分析）。
     */
    public static void record(JSONObject usage, double inputPricePerMillion, double outputPricePerMillion) {
        Context context = CURRENT.get();
        if (context == null) {
            return;
        }
        context.callCount++;
        if (usage == null || usage.isEmpty()) {
            return;
        }
        long input = firstPositiveLong(usage, "input_tokens", "prompt_tokens", "inputTokens", "promptTokens");
        long output = firstPositiveLong(usage, "output_tokens", "completion_tokens", "outputTokens", "completionTokens");
        long total = firstPositiveLong(usage, "total_tokens", "totalTokens");
        if (input <= 0 && output <= 0 && total <= 0) {
            return;
        }
        if (input <= 0 && total > 0 && output > 0) {
            input = Math.max(0, total - output);
        }
        if (output <= 0 && total > 0 && input > 0) {
            output = Math.max(0, total - input);
        }
        if (total <= 0) {
            total = input + output;
        }
        context.inputTokens += input;
        context.outputTokens += output;
        context.totalTokens += total;
        context.cost += input / 1_000_000.0 * Math.max(0, inputPricePerMillion)
                + output / 1_000_000.0 * Math.max(0, outputPricePerMillion);
    }

    public static Snapshot snapshot(Context context) {
        if (context == null) {
            return new Snapshot(0, 0, 0, 0, 0.0);
        }
        return new Snapshot(context.inputTokens, context.outputTokens, context.totalTokens,
                context.callCount, Math.round(context.cost * 1_000_000d) / 1_000_000d);
    }

    private static long firstPositiveLong(JSONObject usage, String... keys) {
        for (String key : keys) {
            Object value = usage.get(key);
            if (value instanceof Number number && number.longValue() > 0) {
                return number.longValue();
            }
            if (value instanceof String text && !text.isBlank()) {
                try {
                    long parsed = Long.parseLong(text.trim());
                    if (parsed > 0) {
                        return parsed;
                    }
                } catch (NumberFormatException ignore) {
                    // 忽略非法值
                }
            }
        }
        return 0;
    }

    /** 统计上下文（仅记录累加值，不暴露给业务修改） */
    @Getter
    public static final class Context {
        private long inputTokens;
        private long outputTokens;
        private long totalTokens;
        private long callCount;
        private double cost;
    }

    /** 一份作业的用量快照 */
    public record Snapshot(long inputTokens, long outputTokens, long totalTokens, long callCount, double cost) {
    }
}
