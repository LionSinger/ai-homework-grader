package com.grader.orientation;

import java.util.ArrayList;
import java.util.List;

/**
 * 整批方向规律推断与偏离修正（纯函数，无外部依赖）。
 *
 * <p>把每页的真实方向视为隐变量，
 * 逐页方向判定给出带噪观测（角度 + 置信度），用「分段 × 周期」动态规划在零标注下恢复整批规律，
 * 并把与规律不一致的页修正回规律值。</p>
 *
 * <p>解码模型：{@code min Σ_段 (段内未解释页数 + lambda × 段内周期长度 p)}，每段是周期 p 的循环，
 * {@code predict[i] = 该段各相位众数[(i - 段起点) % p]}。{@code lambda} 越大越保守（少段、更激进地
 * 修偏离页）；{@code lambda → 0} 时每页自成一段，等价于不修正。</p>
 *
 * <p>能力边界：只处理 90° 倍数；规律依赖页序，顺序错了规律就错；
 * 与规律"恰好一致"的误判在观测层面无法发现；有效页少于 4 页时一律判断为
 * {@code unclear} 且一页都不改。</p>
 */
public final class DirectionConsensus {

    /** 默认低置信阈值：低于该值不参与众数统计 */
    public static final double DEFAULT_LOW_CONF = 0.5D;

    /** 默认复杂度惩罚：每多一个参数（每段、每个周期长度）必须多解释 2 页 */
    public static final double DEFAULT_LAMBDA = 2.0D;

    /** 默认周期搜索上限：真实业务周期 2~4 占绝大多数，大于 24 等价于"无规律" */
    public static final int DEFAULT_MAX_PERIOD = 24;

    /** 推断规律所需的最少有效页数 */
    private static final int MIN_EFFECTIVE_PAGES = 4;

    /** 一致率门槛系数：匹配页数不得少于有效页的 70% */
    private static final double MIN_MATCHED_RATIO = 0.70D;

    /** 偏离上限系数：偏离页不得超过有效页的 20% */
    private static final double MAX_OUTLIER_RATIO = 0.20D;

    /** 门槛下限：匹配页至少 3 页、偏离页最多 2 页（小样本时避免 0 容忍） */
    private static final int MIN_MATCHED_FLOOR = 3;
    private static final int MAX_OUTLIER_FLOOR = 2;

    /** 段数超过该值时 label 使用粗粒度描述 */
    private static final int LABEL_SEGMENT_LIMIT = 5;

    private static final int DIRECTION_COUNT = 4;
    private static final int DEGREE_STEP = 90;
    private static final double COST_INFINITY = Double.MAX_VALUE / 4;

    private DirectionConsensus() {
    }

    /**
     * 推断整批方向规律。
     *
     * @param judgeDegrees 每页判定角度（0/90/180/270，顺序即页序）
     * @param judgeScore   每页判定置信度（0~1）
     * @param lowConf      低置信阈值；低于该值的页不参与众数统计
     * @param lambda       复杂度惩罚（单位：页）；{@code <= 0} 时回退默认值
     * @param maxPeriod    周期搜索上限；{@code <= 0} 时回退默认值
     * @return 共识结果；无法推断规律时 {@code kind=unclear} 且建议角度等于原判定
     */
    public static ConsensusResult solve(int[] judgeDegrees, double[] judgeScore, double lowConf,
                                        double lambda, int maxPeriod) {
        validate(judgeDegrees, judgeScore);
        int n = judgeDegrees.length;
        double effLambda = lambda > 0 ? lambda : DEFAULT_LAMBDA;
        int effMaxPeriod = maxPeriod > 0 ? maxPeriod : DEFAULT_MAX_PERIOD;

        // Step 0：低置信判定。低置信页不参与众数统计，但仍保留原判定作为建议值
        int effective = 0;
        for (double score : judgeScore) {
            if (score >= lowConf) {
                effective++;
            }
        }
        int uncertain = n - effective;
        if (n < MIN_EFFECTIVE_PAGES || effective < MIN_EFFECTIVE_PAGES) {
            return unclear(judgeDegrees, judgeScore, effective, uncertain, effLambda, effMaxPeriod,
                    "有效页不足（需至少 " + MIN_EFFECTIVE_PAGES + " 页方向判定可用的页面才能推断规律）");
        }

        int pMax = Math.max(1, Math.min(effMaxPeriod, n));
        double[] dp = new double[n + 1];
        int[] backJ = new int[n + 1];
        int[] backP = new int[n + 1];
        for (int i = 1; i <= n; i++) {
            dp[i] = COST_INFINITY;
        }

        // Step 1：DP 求最优分段。循环顺序必须外层 j、内层 p、内层 i：
        // 这样 dp[j] 在处理 j 时已最终化，且每对 (j,i) 只松弛一次
        for (int j = 0; j < n; j++) {
            if (dp[j] >= COST_INFINITY) {
                continue;
            }
            double baseCost = dp[j];
            int limit = Math.min(pMax, n - j);
            for (int p = 1; p <= limit; p++) {
                int[][] counts = new int[p][DIRECTION_COUNT];
                int[] maxPerPhase = new int[p];
                int matched = 0;
                for (int i = j; i < n; i++) {
                    if (judgeScore[i] >= lowConf) {
                        int phase = (i - j) % p;
                        int dir = judgeDegrees[i] / DEGREE_STEP;
                        counts[phase][dir]++;
                        if (counts[phase][dir] > maxPerPhase[phase]) {
                            maxPerPhase[phase] = counts[phase][dir];
                            matched++;
                        }
                    }
                    double cost = baseCost + ((i - j + 1) - matched) + effLambda * p;
                    if (cost < dp[i + 1]) {
                        dp[i + 1] = cost;
                        backJ[i + 1] = j;
                        backP[i + 1] = p;
                    }
                }
            }
        }
        if (dp[n] >= COST_INFINITY) {
            return unclear(judgeDegrees, judgeScore, effective, uncertain, effLambda, effMaxPeriod,
                    "未找到可行分段（页数或置信度不足）");
        }

        // Step 2：回溯分段
        List<int[]> segments = new ArrayList<>();
        int cursor = n;
        while (cursor > 0) {
            int start = backJ[cursor];
            int period = backP[cursor];
            segments.add(0, new int[]{start, cursor, period});
            if (start >= cursor) {
                return unclear(judgeDegrees, judgeScore, effective, uncertain, effLambda, effMaxPeriod,
                        "分段回溯异常（起点未收敛）");
            }
            cursor = start;
        }

        // Step 3：每段取各相位众数，生成 predict 与页级置信度
        int[] predict = new int[n];
        double[] pageConfidence = new double[n];
        for (int[] segment : segments) {
            int start = segment[0];
            int end = segment[1];
            int period = segment[2];
            int[][] counts = new int[period][DIRECTION_COUNT];
            int[] phaseCounts = new int[period];
            for (int k = start; k < end; k++) {
                if (judgeScore[k] >= lowConf) {
                    int phase = (k - start) % period;
                    counts[phase][judgeDegrees[k] / DEGREE_STEP]++;
                    phaseCounts[phase]++;
                }
            }
            int[] modes = new int[period];
            double[] supports = new double[period];
            for (int phase = 0; phase < period; phase++) {
                int bestDir = 0;
                for (int dir = 1; dir < DIRECTION_COUNT; dir++) {
                    if (counts[phase][dir] > counts[phase][bestDir]) {
                        bestDir = dir;
                    }
                }
                modes[phase] = bestDir * DEGREE_STEP;
                supports[phase] = phaseCounts[phase] == 0
                        ? 0D : (double) counts[phase][bestDir] / phaseCounts[phase];
            }
            for (int k = start; k < end; k++) {
                int phase = (k - start) % period;
                predict[k] = modes[phase];
                pageConfidence[k] = supports[phase] * judgeScore[k];
            }
        }

        // Step 4：两道门槛（一致率、偏离上限）
        int matched = 0;
        for (int i = 0; i < n; i++) {
            if (judgeScore[i] >= lowConf && judgeDegrees[i] == predict[i]) {
                matched++;
            }
        }
        int outliers = effective - matched;
        int minMatched = Math.max(MIN_MATCHED_FLOOR, (int) Math.ceil(MIN_MATCHED_RATIO * effective));
        int maxOutliers = Math.max(MAX_OUTLIER_FLOOR, (int) Math.round(MAX_OUTLIER_RATIO * effective));
        if (matched < minMatched || outliers > maxOutliers) {
            return unclear(judgeDegrees, judgeScore, effective, uncertain, effLambda, effMaxPeriod,
                    "未发现稳定规律（" + matched + "/" + effective + " 页符合最优共识）");
        }

        // Step 5：生成 kind / label / source
        String kind = segments.size() == 1
                ? (segments.get(0)[2] == 1 ? "unimodal" : "periodic")
                : "segmented";
        List<PageDecision> pages = new ArrayList<>(n);
        for (int i = 0; i < n; i++) {
            String source;
            if (judgeDegrees[i] == predict[i]) {
                source = "unchanged";
            } else if ("unimodal".equals(kind)) {
                source = "vote";
            } else if ("periodic".equals(kind)) {
                source = "period";
            } else {
                source = "segment";
            }
            pages.add(new PageDecision(judgeDegrees[i], predict[i], pageConfidence[i], source));
        }
        double confidence = effective == 0 ? 0D : (double) matched / effective;
        return new ConsensusResult(kind, pages, matched, effective, uncertain, outliers, confidence,
                buildLabel(n, segments, predict), effLambda, effMaxPeriod, segments.size());
    }

    /**
     * 无法推断规律时的结果：建议角度等于原判定，一页都不改。
     */
    private static ConsensusResult unclear(int[] judgeDegrees, double[] judgeScore, int effective,
                                          int uncertain, double lambda, int maxPeriod, String label) {
        List<PageDecision> pages = new ArrayList<>(judgeDegrees.length);
        for (int i = 0; i < judgeDegrees.length; i++) {
            pages.add(new PageDecision(judgeDegrees[i], judgeDegrees[i], judgeScore[i], "unclear"));
        }
        return new ConsensusResult("unclear", pages, 0, effective, uncertain, 0, 0D, label,
                lambda, maxPeriod, 0);
    }

    private static String buildLabel(int pageCount, List<int[]> segments, int[] predict) {
        if (segments.size() > LABEL_SEGMENT_LIMIT) {
            return pageCount + " 段分段规律（各段周期独立）";
        }
        if (segments.size() == 1) {
            int period = segments.get(0)[2];
            if (period == 1) {
                return "全部同向（" + predict[0] + "°）";
            }
            StringBuilder builder = new StringBuilder("周期 ").append(period).append(" 循环（");
            for (int phase = 0; phase < period; phase++) {
                if (phase > 0) {
                    builder.append('/');
                }
                builder.append(predict[phase]).append('°');
            }
            return builder.append('）').toString();
        }
        StringBuilder builder = new StringBuilder(segments.size()).append(" 段：");
        for (int index = 0; index < segments.size(); index++) {
            int[] segment = segments.get(index);
            int start = segment[0];
            int end = segment[1];
            int period = segment[2];
            if (index > 0) {
                builder.append(" / ");
            }
            builder.append(start + 1).append('~').append(end).append(" 页 ");
            if (period == 1) {
                builder.append(predict[start]).append('°');
            } else {
                builder.append("周期 ").append(period).append('：');
                for (int phase = 0; phase < period; phase++) {
                    if (phase > 0) {
                        builder.append('/');
                    }
                    builder.append(predict[start + phase]).append('°');
                }
            }
        }
        return builder.toString();
    }

    private static void validate(int[] judgeDegrees, double[] judgeScore) {
        if (judgeDegrees == null || judgeScore == null || judgeDegrees.length != judgeScore.length) {
            throw new IllegalArgumentException("judgeDegrees 与 judgeScore 必须等长且非空");
        }
        for (int degree : judgeDegrees) {
            if (degree % DEGREE_STEP != 0 || degree < 0 || degree >= 360) {
                throw new IllegalArgumentException("方向角度必须是 0/90/180/270，实际=" + degree);
            }
        }
    }

    /**
     * 单页方向决策。
     *
     * @param originalDeg   模型判定角度
     * @param suggestedDeg  规律给出的建议角度（unclear 时等于原判定）
     * @param confidence    该页所在相位支持率 × 判定置信度
     * @param source        取值来源：vote / period / segment / unchanged / fill / unclear
     */
    public record PageDecision(int originalDeg, int suggestedDeg, double confidence, String source) {
    }

    /**
     * 整批共识结果。
     *
     * @param kind       unimodal（全同向）/ periodic（周期循环）/ segmented（多段）/ unclear（不采用）
     * @param pages      长度等于输入页数
     * @param matched    有效页中与规律一致的页数
     * @param effective  有效页数（置信度 >= lowConf）
     * @param uncertain  低置信页数
     * @param outliers   有效页中与规律不一致的页数
     * @param confidence matched / effective
     * @param label      中文描述
     * @param lambda     实际使用的复杂度惩罚
     * @param maxPeriod  实际使用的周期上限
     * @param segments   段数（unclear 时为 0）
     */
    public record ConsensusResult(String kind, List<PageDecision> pages, int matched, int effective,
                                  int uncertain, int outliers, double confidence, String label,
                                  double lambda, int maxPeriod, int segments) {

        /** 是否未发现稳定规律（此时不应修改任何页） */
        public boolean unclear() {
            return "unclear".equals(kind);
        }
    }
}
