package com.grader.answercard;

import com.alibaba.fastjson2.JSONArray;
import com.alibaba.fastjson2.JSONObject;

import lombok.extern.slf4j.Slf4j;

import java.awt.image.BufferedImage;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.Deque;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 涂卡区本地 CV 题号定位（{@code 答题卡题号定位Demo/app.py} 的纯 Java 移植）。
 *
 * <p>算法链路：版面结构（模型给出块/行数/列数）→ 二值图水平投影取行带 → 每个行带内垂直投影取题组列
 * → 单元内连通域区分「选项气泡 / 题号数字」→ 题号包围盒。全部为确定性计算，不调用模型。</p>
 *
 * <p>与 Python 版本的差异（均已做等价简化，接口不变）：</p>
 * <ul>
 *   <li>投影带数量多于期望时合并最小间隙；<b>少于期望时不补齐</b>——均分最宽的带会造出一条
 *       物理上不存在的假行，让该块之后整列题号下移一格，此时一律按实际带数定位（宁可少定位）；</li>
 *   <li>连通域用 8 邻域栈式标记替代 {@code cv2.connectedComponentsWithStats}；</li>
 *   <li>气泡/数字的面积阈值按行带高度换算，避免依赖固定 scale 常量。</li>
 * </ul>
 *
 * @author system
 * @since 2026-10-27
 */
@Slf4j
final class CardGridLocator {

    /**
     * 块区域外扩像素（避免模型给出的区域边缘裁掉笔画）
     */
    private static final int REGION_PADDING = 4;

    /**
     * 噪声带判定比例：带高低于同组中位带高的该比例时视为噪声（表格线、虚线、边框残迹）。
     *
     * <p>实测 样例：块#2 顶部多出一条 4px 行带（正常行带 35px），
     * 若按最小间隙合并，算法会并掉两条正常行、留下噪声带，导致该行题号无有效坐标。</p>
     */
    private static final double NOISE_BAND_RATIO = 0.3;

    /**
     * 行带高度异常判定比例：拟合后最小带高低于中位带高的该比例时，视为结构可疑，触发重做版面分析。
     */
    private static final double ABNORMAL_BAND_RATIO = 0.5;

    /**
     * 题号数字框的最小可信宽度比例：宽度低于行高的该比例说明题号数字没有被单独提取出来
     * （被判成气泡或与表格线残墨粘连），必须改走宽度估计回退。
     *
     * <p>实测正常题号框宽约为行高的 0.5 倍（行带 37px 时宽 20px），
     * 失败时只剩列带左边界上的 1px 残片（样例 第 28/38 题）。</p>
     */
    private static final double MIN_DIGIT_WIDTH_RATIO = 0.3;

    /**
     * 超高带判定比例：带高达到「最小带高」的该倍数时，说明两条相邻行（或列）的墨迹在投影上粘连成了一条。
     *
     * <p>实测 样例 块#2：第 3、4 行并成 {@code [477,555)}（78px），
     * 正常行带 35px，比值 2.2。</p>
     *
     * <p>参照取最小带高而非中位带高：粘连带本身会抬高样本中位数，
     * 块内只有 2 条带（1 正常 + 1 粘连）时中位数会直接等于粘连带高度而失去判别力。</p>
     */
    private static final double OVERSIZE_BAND_RATIO = 1.6;

    /**
     * 切分低谷的判定比例：带内投影低于带内峰值的该比例才认为是真正的行间空白。
     * 找不到这样的低谷就宁可不切（避免把「一行大格子」劈成两行导致整块错位）。
     */
    private static final double SPLIT_VALLEY_RATIO = 0.5;

    private CardGridLocator() {
    }

    /**
     * 定位结果 + 结构诊断，供上层判断是否需要重做版面结构分析。
     */
    static final class LocateOutcome {
        /** 题号 → 坐标 */
        private final Map<String, BboxPair> boxes;
        /** 结构可疑原因；空表示通过 */
        private final List<String> issues;

        LocateOutcome(Map<String, BboxPair> boxes, List<String> issues) {
            this.boxes = boxes;
            this.issues = issues;
        }

        Map<String, BboxPair> getBoxes() {
            return boxes;
        }

        List<String> getIssues() {
            return issues;
        }
    }

    /**
     * 定位涂卡区内全部选择题题号。
     *
     * @param card        涂卡区处理结果（含二值放大图与坐标复位信息）
     * @param blocks      模型返回的版面结构 {@code blocks}
     * @param questionIds 按阅读顺序排列的题号列表
     * @return 题号 → BboxPair（id_bbox=题号框、area_bbox=题组行框、ans_bbox=题号框）
     */
    static Map<String, BboxPair> locate(AnswerCardImage card, JSONArray blocks, List<String> questionIds) {
        return locateWithDiagnosis(card, blocks, questionIds).getBoxes();
    }

    /**
     * 定位涂卡区内全部选择题题号，并返回结构诊断。
     *
     * <p>诊断用于上层判断「这次版面结构是否可信」：块边界吃进表格线、行带数不符等异常
     * 都会让题号整体错位，此时应重做一次版面结构分析，而不是带着错误结构落库。</p>
     *
     * @return 定位结果 + 结构可疑原因（issues 为空表示通过）
     */
    static LocateOutcome locateWithDiagnosis(AnswerCardImage card, JSONArray blocks, List<String> questionIds) {
        Map<String, BboxPair> result = new LinkedHashMap<>();
        List<String> issues = new ArrayList<>();
        if (blocks == null || blocks.isEmpty() || questionIds == null || questionIds.isEmpty()) {
            log.info("【答题卡/题号定位】⏭ 跳过：blocks={}, questionIds={}",
                    blocks == null ? 0 : blocks.size(),
                    questionIds == null ? 0 : questionIds.size());
            return new LocateOutcome(result, issues);
        }
        long startAt = System.currentTimeMillis();
        BufferedImage binary = card.getBinaryCard();
        int width = binary.getWidth();
        int height = binary.getHeight();
        boolean[][] ink = toInk(binary);
        log.info("【答题卡/题号定位】▶ 开始：binary={}x{}, card={}x{}, crop=({},{}), page={}x{}, blocks={}, questionIds={} [{}~{}]",
                width, height, card.getCardPixelWidth(), card.getCardPixelHeight(),
                card.getCropX(), card.getCropY(), card.getPageWidth(), card.getPageHeight(),
                blocks.size(), questionIds.size(),
                questionIds.get(0), questionIds.get(questionIds.size() - 1));
        log.info("【答题卡/题号定位】墨迹像素={}，占比={}%",
                countInk(ink), String.format("%.2f", countInk(ink) * 100.0 / (width * height)));

        List<JSONObject> sortedBlocks = new ArrayList<>();
        for (int i = 0; i < blocks.size(); i++) {
            JSONObject block = blocks.getJSONObject(i);
            if (block != null && block.getJSONArray("region") != null) {
                sortedBlocks.add(block);
            }
        }
        sortedBlocks.sort(Comparator
                .comparingDouble((JSONObject b) -> b.getJSONArray("region").getDoubleValue(1))
                .thenComparingDouble(b -> b.getJSONArray("region").getDoubleValue(0)));
        log.info("【答题卡/题号定位】块排序后={}", describeBlocks(sortedBlocks));

        int expectedCells = countCells(blocks);
        if (expectedCells != questionIds.size()) {
            log.warn("【答题卡/题号定位】⚠ 结构格子数({})与题号数({})不一致，按实际墨迹带数定位（不做补齐）",
                    expectedCells, questionIds.size());
        }

        int cursor = 0;
        int blockIndex = 0;
        for (JSONObject block : sortedBlocks) {
            blockIndex++;
            if (cursor >= questionIds.size()) {
                log.warn("【答题卡/题号定位】⚠ 题号已分配完，块#{} 及后续块被忽略", blockIndex);
                break;
            }
            JSONArray region = block.getJSONArray("region");
            // 块区域相对「涂卡区裁切图」归一化（模型看到的就是该图）；轻微外扩避免边缘裁掉笔画
            int bx1 = clamp((int) Math.round(region.getDoubleValue(0) / 1000 * width) - REGION_PADDING, 0, width - 1);
            int by1 = clamp((int) Math.round(region.getDoubleValue(1) / 1000 * height) - REGION_PADDING, 0, height - 1);
            int bx2 = clamp((int) Math.round(region.getDoubleValue(2) / 1000 * width) + REGION_PADDING, bx1 + 1, width);
            int by2 = clamp((int) Math.round(region.getDoubleValue(3) / 1000 * height) + REGION_PADDING, by1 + 1, height);
            int rows = readGridCount(block, "rows");
            int columns = readGridCount(block, "columns");
            log.info("【答题卡/题号定位】块#{} region={} → px=({},{}),({},{}), rows={}, columns={}, 期望格子={}, 剩余题号={}",
                    blockIndex, region, bx1, by1, bx2, by2, rows, columns, rows * columns,
                    questionIds.size() - cursor);

            int[] rowProfile = rowInkProfile(ink, bx1, bx2, by1, by2);
            List<int[]> rawRowBands = extractBands(rowProfile, by1);
            // 先剔噪再拟合：块边界截断末行时，噪声残片不能顶替缺行，而按行距外推补足（需墨迹支撑）
            List<int[]> rowBands = fitRowBands(rawRowBands, rows, rowProfile, ink, bx1, bx2, height);
            // 墨迹带数少于模型给出的行数时，说明相邻两行粘连成一条带，按投影低谷补足行带；
            // 否则题号会落在跨两行的带里（框高翻倍）、并且该块之后整列错位、末尾题号无坐标
            rowBands = splitOversizedBands(rowBands, rows, rowProfile, by1);
            List<int[]> rawColumnBands = extractBands(columnInkProfile(ink, bx1, bx2, by1, by2), bx1);
            List<int[]> columnBands = fitBands(rawColumnBands, columns);
            log.info("【答题卡/题号定位】块#{} 行带 raw={} → fitted={}", blockIndex,
                    describeBands(rawRowBands), describeBands(rowBands));
            log.info("【答题卡/题号定位】块#{} 列带 raw={} → fitted={}", blockIndex,
                    describeBands(rawColumnBands), describeBands(columnBands));
            if (rowBands.size() != rows || columnBands.size() != columns) {
                log.warn("【答题卡/题号定位】⚠ 块#{} 实际带数 {}(行)×{}(列) 与期望 {}×{} 不一致",
                        blockIndex, rowBands.size(), columnBands.size(), rows, columns);
                issues.add(String.format("块#%d 带数 %d行×%d列 与期望 %d×%d 不一致",
                        blockIndex, rowBands.size(), columnBands.size(), rows, columns));
            }
            // 结构自检：剔噪前后带数变化说明块边界吃进了表格线/虚线；拟合后仍存在异常矮带说明行结构不可靠
            int droppedRows = rawRowBands.size() - dropNoiseBands(rawRowBands).size();
            int droppedColumns = rawColumnBands.size() - dropNoiseBands(rawColumnBands).size();
            if (droppedRows > 0 || droppedColumns > 0) {
                log.warn("【答题卡/题号定位】⚠ 块#{} 边界含噪声带 行={}条, 列={}条（块边界可能吃到表格线）",
                        blockIndex, droppedRows, droppedColumns);
                issues.add(String.format("块#%d 边界含噪声带 行=%d 列=%d", blockIndex, droppedRows, droppedColumns));
            }
            if (isBandHeightAbnormal(rowBands) || isBandHeightAbnormal(columnBands)) {
                log.warn("【答题卡/题号定位】⚠ 块#{} 带高异常 行带={} 列带={}",
                        blockIndex, describeBands(rowBands), describeBands(columnBands));
                issues.add(String.format("块#%d 带高异常", blockIndex));
            }

            // 题号按「列优先」填充：每列从上到下，再进入下一列（与答题卡实际阅读顺序一致）
            for (int ci = 0; ci < columnBands.size(); ci++) {
                int[] columnBand = columnBands.get(ci);
                for (int ri = 0; ri < rowBands.size(); ri++) {
                    if (cursor >= questionIds.size()) {
                        log.warn("【答题卡/题号定位】⚠ 块#{} 第{}列第{}行起无题号可分配", blockIndex, ci + 1, ri + 1);
                        break;
                    }
                    int[] rowBand = rowBands.get(ri);
                    String questionId = questionIds.get(cursor++);
                    int[] digitBox = locateDigitBox(ink, columnBand[0], columnBand[1], rowBand[0], rowBand[1]);
                    BboxPair pair = new BboxPair();
                    com.alibaba.fastjson2.JSONArray idBox = card.toPageBox(digitBox[0], digitBox[1], digitBox[2], digitBox[3]);
                    pair.setIdBbox(idBox);
                    // 选择题作答就在题号右侧同一行，a_bbox 沿用题号框（产品口径：不做额外扩散）
                    pair.setAnsBbox(idBox);
                    com.alibaba.fastjson2.JSONArray areaBox = card.toPageBox(columnBand[0], rowBand[0], columnBand[1], rowBand[1]);
                    pair.setAreaBbox(areaBox);
                    // 退化框（如 1×1、1×6）是数字框定位失败或行带错位的产物：画不出勾叉也定位不到题号，
                    // 置空后由落表侧回退到 area_bbox（正常行框），避免标注把勾叉画到错误位置
                    if (pair.isIdBboxDegenerate()) {
                        log.warn("【答题卡/题号定位】⚠ 块#{} cell[列{},行{}] 题号={} 题号框退化 digitBox={} → id_bbox={} 已置空",
                                blockIndex, ci + 1, ri + 1, questionId,
                                java.util.Arrays.toString(digitBox), idBox);
                        issues.add(String.format("题号%s 题号框退化", questionId));
                        pair.setIdBbox(null);
                        // 作答框跟着题号框退化为作答行框，不能一起置空：置空后落表侧 a_bbox 无来源，
                        // 会出现「只有 q_bbox 没有 a_bbox」（实测 样例 第 28/38/4 题）
                        pair.setAnsBbox(areaBox);
                        if (pair.isAnsBboxDegenerate()) {
                            pair.setAnsBbox(null);
                        }
                    }
                    result.put(questionId, pair);
                    log.info("【答题卡/题号定位】块#{} cell[列{},行{}] 题号={} 列带={} 行带={} digitBox={} → cardPx=({},{}, {},{}), id_bbox={}, area_bbox={}",
                            blockIndex, ci + 1, ri + 1, questionId,
                            describeBand(columnBand), describeBand(rowBand),
                            java.util.Arrays.toString(digitBox),
                            card.toCardPixelX(digitBox[0]), card.toCardPixelY(digitBox[1]),
                            card.toCardPixelX(digitBox[2]), card.toCardPixelY(digitBox[3]),
                            pair.getIdBbox(), areaBox);
                }
            }
        }

        if (result.size() < questionIds.size()) {
            List<String> missing = new ArrayList<>();
            for (String questionId : questionIds) {
                if (!result.containsKey(questionId)) {
                    missing.add(questionId);
                }
            }
            log.warn("【答题卡/题号定位】⚠ 未定位题号 {} 个：{}", missing.size(), missing);
        }
        log.info("【答题卡/题号定位】✓ 完成：产出={}/{}, 结构可疑项={}, 耗时={}ms",
                result.size(), questionIds.size(), issues.size(), System.currentTimeMillis() - startAt);
        return new LocateOutcome(result, issues);
    }

    private static int countInk(boolean[][] ink) {
        int count = 0;
        for (boolean[] row : ink) {
            for (boolean value : row) {
                if (value) count++;
            }
        }
        return count;
    }

    private static String describeBlock(JSONObject block) {
        JSONArray region = block.getJSONArray("region");
        return String.format("{region=%s, rows=%s, columns=%s}",
                region, block.get("rows"), block.get("columns"));
    }

    private static String describeBlocks(List<JSONObject> blocks) {
        StringBuilder builder = new StringBuilder("[").append(blocks.size()).append("]");
        for (JSONObject block : blocks) {
            builder.append(describeBlock(block));
        }
        return builder.toString();
    }

    private static String describeBands(List<int[]> bands) {
        StringBuilder builder = new StringBuilder("[").append(bands.size()).append("]");
        for (int[] band : bands) {
            builder.append(describeBand(band));
        }
        return builder.toString();
    }

    private static String describeBand(int[] band) {
        return String.format("[%d,%d)", band[0], band[1]);
    }

    private static boolean[][] toInk(BufferedImage binary) {
        int width = binary.getWidth();
        int height = binary.getHeight();
        boolean[][] ink = new boolean[height][width];
        for (int y = 0; y < height; y++) {
            for (int x = 0; x < width; x++) {
                ink[y][x] = binary.getRaster().getSample(x, y, 0) == 0;
            }
        }
        return ink;
    }

    private static int[] rowInkProfile(boolean[][] ink, int x1, int x2, int y1, int y2) {
        int[] profile = new int[Math.max(1, y2 - y1)];
        for (int y = y1; y < y2; y++) {
            int count = 0;
            for (int x = x1; x < x2; x++) {
                if (ink[y][x]) count++;
            }
            profile[y - y1] = count;
        }
        return profile;
    }

    private static int[] columnInkProfile(boolean[][] ink, int x1, int x2, int y1, int y2) {
        int[] profile = new int[Math.max(1, x2 - x1)];
        for (int x = x1; x < x2; x++) {
            int count = 0;
            for (int y = y1; y < y2; y++) {
                if (ink[y][x]) count++;
            }
            profile[x - x1] = count;
        }
        return profile;
    }

    /**
     * 由投影取连续墨迹带，返回相对 {@code offset} 的 {@code [start, end)} 像素区间。
     */
    private static List<int[]> extractBands(int[] profile, int offset) {
        int max = 0;
        for (int value : profile) max = Math.max(max, value);
        int threshold = Math.max(1, (int) Math.round(max * 0.15));
        List<int[]> bands = new ArrayList<>();
        int start = -1;
        for (int i = 0; i <= profile.length; i++) {
            boolean inkHere = i < profile.length && profile[i] > threshold;
            if (inkHere && start < 0) {
                start = i;
            } else if (!inkHere && start >= 0) {
                bands.add(new int[]{offset + start, offset + i});
                start = -1;
            }
        }
        return bands;
    }

    /**
     * 把检测到的带数量自适应到期望数量，<b>只处理「多了」的情况</b>。
     *
     * <p>处理顺序：<b>先剔噪，再合并</b>。</p>
     * <ul>
     *   <li>剔噪（{@link #dropNoiseBands(List)}）：模型给出的块边界偶尔会把表格线/虚线残迹圈进来，
     *       形成远矮于正常行带的条带。实测 样例 的块#2 顶部因此多出
     *       一条 4px 行带（正常行带 35px）。剔噪后带数恰好回到期望值，无需合并；</li>
     *   <li>合并：剔噪后仍多于期望时才合并，且<b>优先吞掉更矮的带</b>（间隙只作次要因素）。
     *       旧实现只看最小间隙，会把两条正常行并成一个超高档，同时留下噪声带——结果是
     *       「一行题号没有有效坐标、另一行框高得离谱」两种坏坐标同时出现。</li>
     * </ul>
     *
     * <p>「少了」不补齐：均分最宽的带会产出一条物理上不存在的假行，题号按列优先填充时该块
     * 之后整列下移一格（实测 样例 把 5 行的块报成 6 行，劈带后 29 题
     * 起全部错位：30 落在 29 左下方、31 落在 30 位置、46–49 从第 3 块跑到第 2 块）。
     * 带数不足时一律按实际带数分配，缺的题由上层兜底。</p>
     */
    static List<int[]> fitBands(List<int[]> bands, int expected) {
        if (bands == null || bands.isEmpty()) {
            return new ArrayList<>();
        }
        List<int[]> denoised = dropNoiseBands(bands);
        // 剔噪后带数不足以填满期望时，说明被剔除的可能是被切碎的真实列/行，
        // 此时回退到未剔噪的原始带，交给合并逻辑处理，避免整列丢失
        List<int[]> current = new ArrayList<>(denoised.size() >= expected ? denoised : bands);
        while (current.size() > expected) {
            int medianHeight = medianBandHeight(current);
            int mergeIndex = 0;
            double minCost = Double.MAX_VALUE;
            for (int i = 0; i < current.size() - 1; i++) {
                int firstHeight = current.get(i)[1] - current.get(i)[0];
                int secondHeight = current.get(i + 1)[1] - current.get(i + 1)[0];
                int gap = Math.max(0, current.get(i + 1)[0] - current.get(i)[1]);
                // 代价 = 更矮一侧的相对高度（越小越该被并掉）+ 间隙的次要惩罚
                double cost = (double) Math.min(firstHeight, secondHeight) / medianHeight
                        + (double) gap / (medianHeight * 5.0);
                if (cost < minCost) {
                    minCost = cost;
                    mergeIndex = i;
                }
            }
            int[] merged = {current.get(mergeIndex)[0], current.get(mergeIndex + 1)[1]};
            current.set(mergeIndex, merged);
            current.remove(mergeIndex + 1);
        }
        // 注意：不能再做「合并小间隙」后处理，否则会把刚拟合好的带再次并掉
        // （行带间隙通常小于带高度的 35%，后处理会导致整个块被并成 1 个带）
        return current;
    }

    /**
     * 行带拟合（含按行距外推补行）：先剔噪；剔噪后带数不足模型给出的行数时，不再回退到含噪声的原始带。
     *
     * <p>旧逻辑剔噪后不足期望就回退未剔噪原始带，会让块边界截断的末行被 3px 噪声残片顶替：
     * 该行题号框退化为 1px 被置空，落表时 q_bbox/a_bbox 均无来源（2026-12-16
     * 样例 第 5/10/15 题无留痕）。</p>
     *
     * <p>改为按相邻行的行距外推缺失行，且外推区间内确有墨迹才接受；外推失败仍按
     * {@link #fitBands(List, int)} 原逻辑回退，避免模型把行数报多时凭空造出假行。</p>
     */
    static List<int[]> fitRowBands(List<int[]> rawBands, int expected, int[] rowProfile,
                                   boolean[][] ink, int x1, int x2, int maxHeight) {
        if (rawBands == null || rawBands.isEmpty()) {
            return new ArrayList<>();
        }
        List<int[]> denoised = dropNoiseBands(rawBands);
        if (denoised.size() < expected && denoised.size() >= 2) {
            List<int[]> extrapolated = extrapolateMissingBands(denoised, expected, rowProfile, ink, x1, x2, maxHeight);
            if (extrapolated != null) {
                log.warn("【答题卡/题号定位】⚠ 行带剔噪后不足期望 {} 条（{} 条），按行距外推补齐：{} → {}",
                        expected, denoised.size(), describeBands(denoised), describeBands(extrapolated));
                return extrapolated;
            }
        }
        return fitBands(rawBands, expected);
    }

    /**
     * 剔除噪声带后行带不足期望时，按已识别行的行距在尾部或头部外推缺失行带。
     *
     * <p>外推行带必须落在图像范围内，且该区间确有墨迹（行墨迹计数高于投影阈值）才接受，
     * 避免模型把行数报多时造出物理上不存在的假行。</p>
     *
     * @return 补齐后的行带；行距不可信或外推区间无墨迹时返回 {@code null}（由调用方回退原逻辑）
     */
    static List<int[]> extrapolateMissingBands(List<int[]> bands, int expected, int[] rowProfile,
                                               boolean[][] ink, int x1, int x2, int maxHeight) {
        if (bands == null || bands.size() < 2 || bands.size() >= expected) {
            return null;
        }
        int bandHeight = averageBandHeight(bands);
        int step = averageStep(bands);
        if (step < bandHeight) {
            return null;
        }
        int threshold = inkThreshold(rowProfile);
        List<int[]> current = new ArrayList<>(bands);
        while (current.size() < expected) {
            int[] last = current.get(current.size() - 1);
            int nextStart = last[0] + step;
            int nextEnd = nextStart + bandHeight;
            if (nextEnd <= maxHeight && hasInkInBand(ink, x1, x2, nextStart, nextEnd, threshold)) {
                current.add(new int[]{nextStart, nextEnd});
                continue;
            }
            int[] first = current.get(0);
            int prevStart = first[0] - step;
            int prevEnd = prevStart + bandHeight;
            if (prevStart >= 0 && hasInkInBand(ink, x1, x2, prevStart, prevEnd, threshold)) {
                current.add(0, new int[]{prevStart, prevEnd});
                continue;
            }
            return null;
        }
        return current;
    }

    /** 带高的平均值（向下取整）；无带时返回 1 */
    private static int averageBandHeight(List<int[]> bands) {
        if (bands == null || bands.isEmpty()) {
            return 1;
        }
        int sum = 0;
        for (int[] band : bands) {
            sum += band[1] - band[0];
        }
        return Math.max(1, sum / bands.size());
    }

    /** 相邻带起点差的平均值（行距，向下取整）；不足 2 条带时返回 0 */
    private static int averageStep(List<int[]> bands) {
        if (bands == null || bands.size() < 2) {
            return 0;
        }
        int sum = 0;
        for (int i = 1; i < bands.size(); i++) {
            sum += bands.get(i)[0] - bands.get(i - 1)[0];
        }
        return Math.max(1, sum / (bands.size() - 1));
    }

    /** 行投影的墨迹阈值，与 {@link #extractBands(int[], int)} 的阈值口径一致 */
    private static int inkThreshold(int[] rowProfile) {
        int max = 0;
        if (rowProfile != null) {
            for (int value : rowProfile) {
                max = Math.max(max, value);
            }
        }
        return Math.max(1, (int) Math.round(max * 0.15));
    }

    /** 指定区间内是否存在高于阈值的一行墨迹（用于校验外推行带确有内容） */
    private static boolean hasInkInBand(boolean[][] ink, int x1, int x2, int y1, int y2, int threshold) {
        int top = Math.max(0, y1);
        int bottom = Math.min(ink.length, y2);
        for (int y = top; y < bottom; y++) {
            int count = 0;
            for (int x = x1; x < x2; x++) {
                if (ink[y][x]) {
                    count++;
                }
            }
            if (count > threshold) {
                return true;
            }
        }
        return false;
    }

    /**
     * 剔除高度显著小于同组中位带高的条带（表格线、虚线、边框残迹）。
     *
     * <p>带数少于 3 时中位不可靠，原样返回；剔除后是否采用由 {@link #fitBands(List, int)} 按带数决定。</p>
     *
     * @param bands 原始投影带
     * @return 剔噪后的带（保持原顺序）
     */
    static List<int[]> dropNoiseBands(List<int[]> bands) {
        if (bands == null || bands.size() < 3) {
            return bands == null ? new ArrayList<>() : bands;
        }
        int medianHeight = medianBandHeight(bands);
        int minHeight = Math.max(1, (int) Math.round(medianHeight * NOISE_BAND_RATIO));
        List<int[]> kept = new ArrayList<>(bands.size());
        for (int[] band : bands) {
            if (band[1] - band[0] >= minHeight) {
                kept.add(band);
            }
        }
        return kept;
    }

    /** 带高中位数（至少 1，避免除零） */
    private static int medianBandHeight(List<int[]> bands) {
        int[] heights = new int[bands.size()];
        for (int i = 0; i < bands.size(); i++) {
            heights[i] = bands.get(i)[1] - bands.get(i)[0];
        }
        Arrays.sort(heights);
        return Math.max(1, heights[heights.length / 2]);
    }

    /** 最小带高（至少 1），作为「正常行高」的下界参照；粘连带只会抬高均值/中位，不会抬高最小值 */
    private static int minBandHeight(List<int[]> bands) {
        int min = Integer.MAX_VALUE;
        for (int[] band : bands) {
            min = Math.min(min, band[1] - band[0]);
        }
        return Math.max(1, min == Integer.MAX_VALUE ? 1 : min);
    }

    /**
     * 带高是否异常：最小带高低于中位带高的 {@link #ABNORMAL_BAND_RATIO} 视为结构不可靠。
     *
     * <p>剔噪后仍出现这种情况，说明该块的墨迹结构与模型给出的行列数对不上，
     * 应重做一次版面结构分析，而不是带着错位结构定位。</p>
     */
    static boolean isBandHeightAbnormal(List<int[]> bands) {
        if (bands == null || bands.size() < 2) {
            return false;
        }
        int medianHeight = medianBandHeight(bands);
        int minHeight = Integer.MAX_VALUE;
        for (int[] band : bands) {
            minHeight = Math.min(minHeight, band[1] - band[0]);
        }
        return minHeight < medianHeight * ABNORMAL_BAND_RATIO;
    }

    /**
     * 行带补足：墨迹带数少于模型给出的行数时，把「高度明显超过最小带高」的带按带内投影低谷劈开，
     * 最多补到期望行数。
     *
     * <p>实测 样例 块#2：模型报 5 行，本地投影只出 4 条带
     * （{@code [477,555)} 78px 把第 3、4 行并成一条，正常行带 35px）。按 4 条带分配 20 个题号时，
     * 28 题落在跨两行的合并带上（a_bbox 高翻倍），29 题起整列上移一格，末尾 52–55 题没有坐标。
     * 与 {@link #fitBands(List, int)} 里记录的「5 行报成 6 行、劈带后整体错位」相反，
     * 这里是模型行数正确、本地投影少了一条，必须补。</p>
     *
     * <p>三重约束保证「宁可不切，也不切错」：带数必须不足、带高必须达到最小带高的
     * {@link #OVERSIZE_BAND_RATIO} 倍、带内必须存在低于峰值 {@link #SPLIT_VALLEY_RATIO} 的低谷。</p>
     *
     * @param bands    已拟合的行带
     * @param expected 模型给出的行数
     * @param profile  该块区域的行墨迹投影（索引 = y - offset）
     * @param offset   投影起点 y
     * @return 补足后的行带（可能仍不足期望，由上层兜底）
     */
    static List<int[]> splitOversizedBands(List<int[]> bands, int expected, int[] profile, int offset) {
        if (bands == null || bands.size() < 2 || bands.size() >= expected) {
            return bands == null ? new ArrayList<>() : bands;
        }
        List<int[]> current = new ArrayList<>(bands);
        while (current.size() < expected) {
            int reference = minBandHeight(current);
            int minOversize = Math.max(reference + 1, (int) Math.round(reference * OVERSIZE_BAND_RATIO));
            int targetIndex = -1;
            int targetHeight = 0;
            for (int i = 0; i < current.size(); i++) {
                int height = current.get(i)[1] - current.get(i)[0];
                if (height >= minOversize && height > targetHeight) {
                    targetHeight = height;
                    targetIndex = i;
                }
            }
            if (targetIndex < 0) {
                break;
            }
            int[][] parts = splitBand(current.get(targetIndex), reference, profile, offset);
            if (parts == null) {
                // 该带找不到可信低谷（可能真的是一个大格子），不再继续找其它带，避免连环误切
                break;
            }
            current.set(targetIndex, parts[0]);
            current.add(targetIndex + 1, parts[1]);
        }
        log.debug("【答题卡/题号定位】行带补足：{} 条 → {} 条（期望 {}）",
                bands.size(), current.size(), expected);
        return current;
    }

    /**
     * 把一条超高的带劈成两条：切分点取带内投影最低处（真正的行间空白）。
     * 低谷不够深（带宽内有连续墨迹，说明是一条大格子而非两行）或位置贴边时返回 null，不做等分猜测。
     *
     * @return {@code {上带, 下带}}；无法可信切分时返回 null
     */
    private static int[][] splitBand(int[] band, int reference, int[] profile, int offset) {
        int y1 = band[0];
        int y2 = band[1];
        int height = y2 - y1;
        if (height < 2) {
            return null;
        }
        int minSide = Math.max(1, reference / 2);
        if (height < minSide * 2) {
            return null;
        }
        int cut = -1;
        if (profile != null) {
            int bandMax = 0;
            for (int y = y1; y < y2; y++) {
                int index = y - offset;
                if (index >= 0 && index < profile.length) {
                    bandMax = Math.max(bandMax, profile[index]);
                }
            }
            int valleyLimit = (int) Math.round(bandMax * SPLIT_VALLEY_RATIO);
            int lowest = Integer.MAX_VALUE;
            for (int y = y1 + minSide; y <= y2 - minSide; y++) {
                int index = y - offset;
                if (index < 0 || index >= profile.length) {
                    continue;
                }
                if (profile[index] < lowest) {
                    lowest = profile[index];
                    cut = y;
                }
            }
            // 低谷不够深（说明带内是一条连续墨迹，不是两行）时放弃切分
            if (cut < 0 || lowest > valleyLimit) {
                cut = -1;
            }
        }
        if (cut < 0) {
            return null;
        }
        return new int[][]{{y1, cut}, {cut, y2}};
    }

    /**
     * 在「行带 × 题组列」单元内定位题号数字框（局部像素坐标）。
     *
     * <p>包级可见仅为单测可直接构造墨迹矩阵（与 {@link #fitBands} 等一致）。</p>
     */
    static int[] locateDigitBox(boolean[][] ink, int x1, int x2, int y1, int y2) {
        int cellHeight = Math.max(1, y2 - y1);
        List<int[]> components = connectedComponents(ink, x1, x2, y1, y2);
        int bubbleMinWidth = Math.max(3, (int) Math.round(cellHeight * 0.28));
        long bubbleMinArea = (long) bubbleMinWidth * bubbleMinWidth;

        List<int[]> bubbles = new ArrayList<>();
        for (int[] component : components) {
            int componentWidth = component[2] - component[0];
            long area = component[4];
            if (componentWidth >= bubbleMinWidth && area >= bubbleMinArea) {
                bubbles.add(component);
            }
        }

        int firstBubbleX = x2;
        for (int[] bubble : bubbles) {
            firstBubbleX = Math.min(firstBubbleX, bubble[0]);
        }

        List<int[]> digitComponents = new ArrayList<>();
        for (int[] component : components) {
            boolean isBubble = bubbles.contains(component);
            boolean leftOfBubbles = component[2] <= firstBubbleX;
            boolean smallEnough = component[4] <= bubbleMinArea * 2;
            if (!isBubble && leftOfBubbles && smallEnough) {
                digitComponents.add(component);
            }
        }
        if (!digitComponents.isEmpty()) {
            int dx1 = Integer.MAX_VALUE;
            int dy1 = Integer.MAX_VALUE;
            int dx2 = Integer.MIN_VALUE;
            int dy2 = Integer.MIN_VALUE;
            for (int[] digit : digitComponents) {
                dx1 = Math.min(dx1, digit[0]);
                dy1 = Math.min(dy1, digit[1]);
                dx2 = Math.max(dx2, digit[2]);
                dy2 = Math.max(dy2, digit[3]);
            }
            int[] box = new int[]{dx1, dy1, Math.max(dx1 + 1, dx2), Math.max(dy1 + 1, dy2)};
            // 结果自检：题号数字被判成气泡、或与列带左边界残墨粘连时，这里只剩 1px 宽残片，
            // 直接返回会让落表侧拿到退化框（a_bbox 因此丢失），所以改走下面的宽度估计回退
            int minWidth = minDigitWidth(cellHeight);
            if (box[2] - box[0] >= minWidth) {
                return box;
            }
            log.debug("【答题卡/题号定位】题号框宽度不足 {}px < {}px（行高 {}px），改用宽度估计回退",
                    box[2] - box[0], minWidth, cellHeight);
        }
        // 回退：题号与「[」粘连或未单独成域时，按行高估计宽度并右对齐到首个气泡
        int digitWidth = (int) Math.round(cellHeight * 0.55);
        int right = firstBubbleX <= x1 ? Math.min(x2, x1 + digitWidth) : Math.min(firstBubbleX - 1, x2);
        int left = Math.max(x1, right - digitWidth);
        // 题号数字整体被判成气泡时，首个气泡起点可能紧贴列带左边界，right 会被压回 left，
        // 又产出 1px 退化框；此时向右补足估计宽度（该区域内实际就是题号本身）
        if (right - left < minDigitWidth(cellHeight)) {
            right = Math.min(x2, left + digitWidth);
        }
        int top = y1 + (int) Math.round(cellHeight * 0.2);
        int bottom = y1 + (int) Math.round(cellHeight * 0.8);
        return new int[]{left, top, Math.max(left + 1, right), Math.max(top + 1, bottom)};
    }

    /**
     * 题号数字框的最小可信宽度（像素），口径见 {@link #MIN_DIGIT_WIDTH_RATIO}。
     */
    private static int minDigitWidth(int cellHeight) {
        return Math.max(2, (int) Math.round(cellHeight * MIN_DIGIT_WIDTH_RATIO));
    }

    /**
     * 8 邻域连通域标记，返回 {@code [minX, minY, maxX, maxY, area]}；坐标已加回 {@code offset}。
     */
    private static List<int[]> connectedComponents(boolean[][] ink, int x1, int x2, int y1, int y2) {
        int height = ink.length;
        int width = ink[0].length;
        boolean[][] visited = new boolean[y2 - y1][x2 - x1];
        List<int[]> components = new ArrayList<>();
        Deque<int[]> stack = new ArrayDeque<>();
        for (int y = y1; y < y2; y++) {
            for (int x = x1; x < x2; x++) {
                if (!ink[y][x] || visited[y - y1][x - x1]) continue;
                int minX = x;
                int maxX = x;
                int minY = y;
                int maxY = y;
                int area = 0;
                stack.clear();
                stack.push(new int[]{x, y});
                visited[y - y1][x - x1] = true;
                while (!stack.isEmpty()) {
                    int[] point = stack.pop();
                    int px = point[0];
                    int py = point[1];
                    area++;
                    minX = Math.min(minX, px);
                    maxX = Math.max(maxX, px);
                    minY = Math.min(minY, py);
                    maxY = Math.max(maxY, py);
                    for (int dy = -1; dy <= 1; dy++) {
                        for (int dx = -1; dx <= 1; dx++) {
                            if (dx == 0 && dy == 0) continue;
                            int nx = px + dx;
                            int ny = py + dy;
                            if (nx < x1 || nx >= x2 || ny < y1 || ny >= y2) continue;
                            if (!ink[ny][nx] || visited[ny - y1][nx - x1]) continue;
                            visited[ny - y1][nx - x1] = true;
                            stack.push(new int[]{nx, ny});
                        }
                    }
                }
                components.add(new int[]{minX, minY, maxX + 1, maxY + 1, area});
            }
        }
        return components;
    }

    private static int clamp(int value, int min, int max) {
        return Math.max(min, Math.min(max, value));
    }

    /**
     * 统计版面结构声明的总格子数（各块 {@code rows × columns} 之和）。
     *
     * <p>供 {@link ChoiceQuestionLocator} 在定位前校验结构与题号数是否自洽：两者不等说明模型把
     * 行/列数数错（实测 样例 把 5 行的块报成 6 行），继续定位会让整列题号错位。</p>
     *
     * @param blocks 模型返回的版面结构 {@code blocks}
     * @return 总格子数；{@code blocks} 为空时返回 0
     */
    static int countCells(JSONArray blocks) {
        if (blocks == null) {
            return 0;
        }
        int total = 0;
        for (int i = 0; i < blocks.size(); i++) {
            JSONObject block = blocks.getJSONObject(i);
            if (block == null || block.getJSONArray("region") == null) {
                continue;
            }
            total += readGridCount(block, "rows") * readGridCount(block, "columns");
        }
        return total;
    }

    /**
     * 读取块的行数/列数（必为正整数）。
     *
     * <p>模型偶发把 {@code rows} 输出成「每列行数」数组（如 {@code "rows":[5,5,5,5,5]}），
     * 而 {@code getIntValue} 对数组会抛异常导致整块定位被跳过。此处做兼容：数组内数值
     * 全部相同时取该值（等价于单值语义），不一致时退回元素个数。任何异常均兜底为 1。</p>
     */
    static int readGridCount(JSONObject block, String key) {
        try {
            Object value = block.get(key);
            if (value instanceof JSONArray array) {
                if (array.isEmpty()) {
                    return 1;
                }
                Integer first = array.getInteger(0);
                boolean uniform = first != null;
                for (int i = 1; uniform && i < array.size(); i++) {
                    uniform = first.equals(array.getInteger(i));
                }
                return Math.max(1, uniform ? first : array.size());
            }
            return Math.max(1, block.getIntValue(key));
        } catch (Exception e) {
            log.warn("【答题卡/题号定位】⚠ 块字段 {} 非预期形态({})，按 1 处理", key, block.get(key));
            return 1;
        }
    }
}
