package com.grader.orientation;

import com.grader.config.GraderProperties;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;

import java.util.ArrayList;
import java.util.List;
import java.util.function.BooleanSupplier;

/**
 * 拆页后的整批方向纠正：doc_ori 小模型逐页判定 + 整批“找规律”纠偏。
 *
 * <p>处理步骤：
 * 逐页用本地 {@code doc_ori} 小模型判定方向（label 表示图片已顺时针旋转的角度），换算为
 * 顺时针回正角度 {@code (360 - label) % 360} 后，交给 {@link DirectionConsensus} 以
 * 「分段 × 周期」动态规划恢复整批规律并修正漏判/误判页；规律不明确时只采信高置信单页判定。</p>
 *
 * <p>失败不阻断：单页判定失败记 null 不参与规律；全部失败时返回全 0 角度，页面保持原图继续后续流程。</p>
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class OrientationService {

    private final OrientationClassifier classifier;
    private final GraderProperties properties;

    /**
     * 计算整批页面每页需要顺时针回正的旋转角度。
     *
     * @param pageImages 按页序排列的页面图片字节（已由拆页流程排好序）
     * @return 与输入等长的顺时针旋转角度数组（0 表示无需旋转）；失败或功能关闭时全为 0
     */
    public int[] decideRotations(List<byte[]> pageImages) {
        return decideRotations(pageImages, () -> false);
    }

    /**
     * 计算整批页面每页需要顺时针回正的旋转角度；cancelled 返回 true 时立即停止判定，
     * 未完成判定的页面全部保持原方向（返回全 0）。
     */
    public int[] decideRotations(List<byte[]> pageImages, BooleanSupplier cancelled) {
        int count = pageImages == null ? 0 : pageImages.size();
        int[] rotations = new int[count];
        if (count == 0) {
            return rotations;
        }
        GraderProperties.Orientation config = properties.getOrientation();
        if (config == null || !config.isEnabled()) {
            return rotations;
        }

        // 1) 逐页判定：labelDegrees 为「图片已顺时针旋转的角度」，换算为「顺时针回正角度」
        Integer[] corrections = new Integer[count];
        double[] scores = new double[count];
        int[] labels = new int[count];
        int judgedCount = 0;
        for (int i = 0; i < count; i++) {
            if (cancelled != null && cancelled.getAsBoolean()) {
                log.info("[方向纠正] 用户终止方向调整，剩余页面保持原方向（已处理 {}/{} 页）", i, count);
                return rotations;
            }
            labels[i] = -1;
            byte[] image = pageImages.get(i);
            if (image == null || image.length == 0) {
                continue;
            }
            try {
                OrientationClassifier.Result result = classifier.classify(image);
                if (result == null) {
                    continue;
                }
                int label = ((result.labelDegrees() % 360) + 360) % 360;
                if (label % 90 != 0) {
                    log.warn("[方向纠正] 第{}页方向判定角度不是 90 的倍数（{}），跳过该页", i + 1, result.labelDegrees());
                    continue;
                }
                int correction = (360 - label) % 360;
                corrections[i] = correction;
                scores[i] = Math.min(1D, Math.max(0D, result.score()));
                labels[i] = label;
                judgedCount++;
            } catch (Exception e) {
                log.warn("[方向纠正] 第{}页方向判定失败，跳过该页：{}", i + 1, e.getMessage());
            }
        }
        if (cancelled != null && cancelled.getAsBoolean()) {
            log.info("[方向纠正] 用户终止方向调整，页面保持原方向（共 {} 页）", count);
            return rotations;
        }
        if (judgedCount == 0) {
            log.warn("[方向纠正] 无页面完成方向判定，保持原图（共 {} 页）", count);
            return rotations;
        }
        log.info("[方向纠正] 逐页方向判定：共{}页，有效{}页，doc_ori labels={}", count, judgedCount, formatLabels(labels));

        // 2) 只把判定成功的页送入规律共识（保持页序）
        List<Integer> judgedIndexes = new ArrayList<>(judgedCount);
        for (int i = 0; i < count; i++) {
            if (corrections[i] != null) {
                judgedIndexes.add(i);
            }
        }
        int[] judgeDegrees = new int[judgedIndexes.size()];
        double[] judgeScores = new double[judgedIndexes.size()];
        for (int i = 0; i < judgedIndexes.size(); i++) {
            int pageIndex = judgedIndexes.get(i);
            judgeDegrees[i] = corrections[pageIndex];
            judgeScores[i] = scores[pageIndex];
        }

        // 3) 规律共识
        DirectionConsensus.ConsensusResult consensus = DirectionConsensus.solve(judgeDegrees, judgeScores,
                config.effectiveLowConf(), config.effectiveLambda(), config.effectiveMaxPeriod());
        log.info("[方向纠正] 整批方向共识：kind={}, label={}, matched={}/{}, outliers={}, uncertain={}, 段数={}, 总页数={}",
                consensus.kind(), consensus.label(), consensus.matched(), consensus.effective(),
                consensus.outliers(), consensus.uncertain(), consensus.segments(), count);

        // 4) 决策每页旋转角度：规律明确按规律（含低置信页按规律填充）；不明确只采信高置信单页判定
        double lowConf = config.effectiveLowConf();
        int rotated = 0;
        for (int i = 0; i < judgedIndexes.size(); i++) {
            int pageIndex = judgedIndexes.get(i);
            Integer targetDegrees = resolveTargetDegrees(consensus, i, judgeDegrees, judgeScores, lowConf);
            if (targetDegrees == null || targetDegrees == 0) {
                continue;
            }
            rotations[pageIndex] = targetDegrees;
            rotated++;
            if (!consensus.unclear()) {
                DirectionConsensus.PageDecision decision = consensus.pages().get(i);
                if (decision.suggestedDeg() != decision.originalDeg()) {
                    log.info("[方向纠正] 方向规律修正：第{}页 判定={}° → 建议={}°（source={}, 置信度={}）",
                            pageIndex + 1, decision.originalDeg(), decision.suggestedDeg(),
                            decision.source(), decision.confidence());
                }
            }
        }
        log.info("[方向纠正] 决策完成：共{}页，需旋转{}页", count, rotated);
        return rotations;
    }

    private static Integer resolveTargetDegrees(DirectionConsensus.ConsensusResult consensus, int index,
                                                int[] judgeDegrees, double[] judgeScores, double lowConf) {
        if (!consensus.unclear()) {
            return consensus.pages().get(index).suggestedDeg();
        }
        return judgeScores[index] >= lowConf ? judgeDegrees[index] : null;
    }

    private static String formatLabels(int[] labels) {
        StringBuilder builder = new StringBuilder("[");
        for (int i = 0; i < labels.length; i++) {
            if (i > 0) {
                builder.append(',');
            }
            if (labels[i] < 0) {
                builder.append('-');
            } else {
                builder.append(labels[i]);
            }
        }
        return builder.append(']').toString();
    }
}
