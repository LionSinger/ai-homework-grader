package com.grader.answercard;

import com.alibaba.fastjson2.JSONArray;
import com.alibaba.fastjson2.JSONObject;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;

import java.awt.color.ColorSpace;
import java.awt.image.BufferedImage;
import java.awt.image.ColorConvertOp;
import java.util.ArrayList;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 答题卡版面检测与裁切。
 * 一次检测调用得到是否存在涂卡区与选择题区/填空题区包围盒，并按区域裁切；
 * 涂卡区裁切后做本地气泡阵列自检，并生成二值放大图供本地 CV 定位题号。
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class AnswerCardImageService {

    private static final Pattern SCORE_PATTERN = Pattern.compile("\\d+(?:\\.\\d+)?");
    private static final int MIN_CROP_SIDE = 20;
    private static final double BUBBLE_MIN_SIDE_RATIO = 0.004;
    private static final double BUBBLE_MAX_SIDE_RATIO = 0.035;
    private static final int BUBBLE_MIN_MARKS = 12;
    private static final int BUBBLE_ROW_MIN_COUNT = 4;
    private static final int BUBBLE_COLUMN_MIN_COUNT = 3;
    private static final int BUBBLE_MIN_ROWS = 3;
    private static final int BUBBLE_MIN_COLUMNS = 3;

    /** 以下常量与 HomeworkAnswerCardProperties 默认值保持一致 */
    private static final int BINARY_TARGET_LONG_EDGE = 1600;
    private static final int BINARY_THRESHOLD = 128;
    private static final int MAX_CARD_LONG_EDGE = 2000;
    private static final int MODEL_TARGET_LONG_EDGE = 1600;
    private static final int REGION_CROP_EXPAND_PX = 5;

    private final VisionJsonClient visionJsonClient;

    public AnswerCardLayout detectLayout(BufferedImage page) {
        return layoutFrom(page, detectParsed(page));
    }

    public AnswerCardLayout layoutFrom(BufferedImage page, AnswerCardDetect detect) {
        if (detect == null) {
            detect = AnswerCardDetect.empty();
        }
        AnswerCardImage card = detect.getCardRegion() == null ? null : cropCard(page, detect.getCardRegion());
        AnswerCardCrop choice = cropRegion(page, detect.getChoiceRegion(), "选择题区");
        AnswerCardCrop blank = cropRegion(page, detect.getBlankRegion(), "填空题区");
        if (choice != null || blank != null) {
            log.info("[答题卡/版面] 裁切块就绪 hasCard={}, choiceRegion={}, blankRegion={}, choiceScore={}, blankScore={}",
                    card != null, detect.getChoiceRegion(), detect.getBlankRegion(),
                    detect.getChoiceScore(), detect.getBlankScore());
        }
        return new AnswerCardLayout(card, choice, blank, detect.getChoiceScore(), detect.getBlankScore());
    }

    public AnswerCardDetect detectParsed(BufferedImage page) {
        String imageDataUri = ImageToolbox.toJpegDataUri(page);
        JSONObject response = visionJsonClient.invoke(PromptResources.ANSWER_CARD_DETECT, imageDataUri,
                AnswerCardImageService::hasAnyRegion);
        if (response == null) {
            log.warn("[答题卡/涂卡区] 检测调用失败，按无涂卡区处理");
            return AnswerCardDetect.empty();
        }
        AnswerCardDetect detect = parseDetect(response);
        log.info("[答题卡/涂卡区] 检测响应 hasCard={}, cardRegion={}, choiceRegions={}, blankRegions={}",
                detect.isHasCard(), detect.getCardRegion(), detect.getChoiceRegion(), detect.getBlankRegion());
        return detect;
    }

    private AnswerCardImage cropCard(BufferedImage page, JSONArray region) {
        BufferedImage colorCard = ImageToolbox.crop(page,
                region.getDoubleValue(0) / 1000, region.getDoubleValue(1) / 1000,
                (region.getDoubleValue(2) - region.getDoubleValue(0)) / 1000,
                (region.getDoubleValue(3) - region.getDoubleValue(1)) / 1000);
        if (colorCard.getWidth() < MIN_CROP_SIDE || colorCard.getHeight() < MIN_CROP_SIDE) {
            log.warn("[答题卡/涂卡区] 裁切区域过小 region={}, size={}x{}",
                    region, colorCard.getWidth(), colorCard.getHeight());
            return null;
        }
        int cropX = (int) Math.round(region.getDoubleValue(0) / 1000 * page.getWidth());
        int cropY = (int) Math.round(region.getDoubleValue(1) / 1000 * page.getHeight());
        BufferedImage modelCard = buildModelImage(colorCard);
        BufferedImage binary = buildBinaryImage(colorCard);
        if (!looksLikeBubbleGrid(binary)) {
            log.warn("[答题卡/涂卡区] 本地自检未发现规律气泡阵列，按无涂卡区处理 region={}, cardSize={}x{}",
                    region, colorCard.getWidth(), colorCard.getHeight());
            return null;
        }
        log.info("[答题卡/涂卡区] 裁切完成 region={}, cardSize={}x{}, modelSize={}x{}, binarySize={}x{}",
                region, colorCard.getWidth(), colorCard.getHeight(),
                modelCard.getWidth(), modelCard.getHeight(), binary.getWidth(), binary.getHeight());
        return new AnswerCardImage(modelCard, binary,
                colorCard.getWidth(), colorCard.getHeight(),
                cropX, cropY, page.getWidth(), page.getHeight());
    }

    private AnswerCardCrop cropRegion(BufferedImage page, JSONArray region, String label) {
        if (region == null || region.size() < 4) {
            return null;
        }
        double x1 = region.getDoubleValue(0);
        double y1 = region.getDoubleValue(1);
        double x2 = region.getDoubleValue(2);
        double y2 = region.getDoubleValue(3);
        if (x2 <= x1 || y2 <= y1) {
            return null;
        }
        double expandX = REGION_CROP_EXPAND_PX == 0 ? 0 : REGION_CROP_EXPAND_PX * 1000.0 / page.getWidth();
        double expandY = REGION_CROP_EXPAND_PX == 0 ? 0 : REGION_CROP_EXPAND_PX * 1000.0 / page.getHeight();
        double cx1 = Math.max(0, x1 - expandX);
        double cy1 = Math.max(0, y1 - expandY);
        double cx2 = Math.min(1000, x2 + expandX);
        double cy2 = Math.min(1000, y2 + expandY);
        BufferedImage colorCrop = ImageToolbox.crop(page,
                cx1 / 1000, cy1 / 1000, (cx2 - cx1) / 1000, (cy2 - cy1) / 1000);
        if (colorCrop.getWidth() < MIN_CROP_SIDE || colorCrop.getHeight() < MIN_CROP_SIDE) {
            log.warn("[答题卡/版面] {} 裁切过小 region={}, size={}x{}",
                    label, region, colorCrop.getWidth(), colorCrop.getHeight());
            return null;
        }
        BufferedImage modelImage = buildModelImage(colorCrop);
        int cropX = (int) Math.round(cx1 / 1000 * page.getWidth());
        int cropY = (int) Math.round(cy1 / 1000 * page.getHeight());
        JSONArray pageRegion = new JSONArray();
        pageRegion.add((int) Math.round(cx1));
        pageRegion.add((int) Math.round(cy1));
        pageRegion.add((int) Math.round(cx2));
        pageRegion.add((int) Math.round(cy2));
        log.info("[答题卡/版面] {} 裁切完成 region={}, cropOrigin=({},{}), cropSize={}x{}",
                label, region, cropX, cropY, colorCrop.getWidth(), colorCrop.getHeight());
        return new AnswerCardCrop(modelImage, pageRegion, cropX, cropY,
                colorCrop.getWidth(), colorCrop.getHeight(), page.getWidth(), page.getHeight());
    }

    static boolean hasAnyRegion(JSONObject response) {
        AnswerCardDetect detect = parseDetect(response);
        return detect.isHasCard() || detect.getChoiceRegion() != null || detect.getBlankRegion() != null;
    }

    static AnswerCardDetect parseDetect(JSONObject response) {
        if (response == null) {
            return AnswerCardDetect.empty();
        }
        JSONArray choiceRegion = parseSingleRegion(response.getJSONArray("choiceRegions"));
        JSONArray blankRegion = parseSingleRegion(response.getJSONArray("blankRegions"));
        JSONArray cardRegion = resolveCardRegion(response, choiceRegion);
        Double choiceScore = parseScoreValue(response.get("choiceScore"));
        Double blankScore = parseScoreValue(response.get("blankScore"));
        return new AnswerCardDetect(cardRegion != null, cardRegion, choiceRegion, blankRegion,
                choiceScore, blankScore);
    }

    static Double parseScoreValue(Object raw) {
        if (raw == null) {
            return null;
        }
        if (raw instanceof Number number) {
            double value = number.doubleValue();
            return value > 0 ? value : null;
        }
        Matcher matcher = SCORE_PATTERN.matcher(raw.toString());
        if (!matcher.find()) {
            return null;
        }
        try {
            double value = Double.parseDouble(matcher.group());
            return value > 0 ? value : null;
        } catch (NumberFormatException e) {
            return null;
        }
    }

    private static JSONArray resolveCardRegion(JSONObject response, JSONArray choiceRegion) {
        Boolean hasCard = response.getBoolean("hasCard");
        if (hasCard == null) {
            hasCard = response.getBoolean("has_card");
        }
        if (Boolean.FALSE.equals(hasCard)) {
            return null;
        }
        if (Boolean.TRUE.equals(hasCard)) {
            return choiceRegion != null ? choiceRegion : parseRegion(response);
        }
        JSONArray legacy = parseRegion(response);
        return legacy != null ? legacy : choiceRegion;
    }

    static JSONArray parseSingleRegion(JSONArray regions) {
        if (regions == null || regions.isEmpty()) {
            return null;
        }
        if (regions.get(0) instanceof Number) {
            return validRegion(regions);
        }
        JSONArray merged = null;
        for (Object item : regions) {
            if (!(item instanceof JSONArray box)) {
                continue;
            }
            JSONArray valid = validRegion(box);
            if (valid == null) {
                continue;
            }
            merged = merged == null ? valid : unionRegion(merged, valid);
        }
        return merged;
    }

    private static JSONArray validRegion(JSONArray region) {
        if (region == null || region.size() < 4) {
            return null;
        }
        double x1 = Math.max(0, Math.min(1000, region.getDoubleValue(0)));
        double y1 = Math.max(0, Math.min(1000, region.getDoubleValue(1)));
        double x2 = Math.max(0, Math.min(1000, region.getDoubleValue(2)));
        double y2 = Math.max(0, Math.min(1000, region.getDoubleValue(3)));
        if (x2 <= x1 || y2 <= y1) {
            return null;
        }
        JSONArray normalized = new JSONArray();
        normalized.add((int) Math.round(x1));
        normalized.add((int) Math.round(y1));
        normalized.add((int) Math.round(x2));
        normalized.add((int) Math.round(y2));
        return normalized;
    }

    private static JSONArray unionRegion(JSONArray first, JSONArray second) {
        JSONArray union = new JSONArray();
        union.add(Math.min(first.getIntValue(0), second.getIntValue(0)));
        union.add(Math.min(first.getIntValue(1), second.getIntValue(1)));
        union.add(Math.max(first.getIntValue(2), second.getIntValue(2)));
        union.add(Math.max(first.getIntValue(3), second.getIntValue(3)));
        return union;
    }

    static JSONArray parseRegion(JSONObject response) {
        if (response == null) {
            return null;
        }
        JSONArray region = resolveRegion(response);
        if (region == null || region.size() < 4) {
            return null;
        }
        double x1 = region.getDoubleValue(0);
        double y1 = region.getDoubleValue(1);
        double x2 = region.getDoubleValue(2);
        double y2 = region.getDoubleValue(3);
        if (x2 <= x1 || y2 <= y1 || x1 < 0 || y1 < 0 || x2 > 1000 || y2 > 1000) {
            return null;
        }
        JSONArray normalized = new JSONArray();
        normalized.add((int) Math.round(x1));
        normalized.add((int) Math.round(y1));
        normalized.add((int) Math.round(x2));
        normalized.add((int) Math.round(y2));
        return normalized;
    }

    private static JSONArray resolveRegion(JSONObject response) {
        Boolean hasCard = response.getBoolean("hasCard");
        if (hasCard == null) {
            hasCard = response.getBoolean("has_card");
        }
        if (Boolean.FALSE.equals(hasCard)) {
            return null;
        }
        if (Boolean.TRUE.equals(hasCard)) {
            return response.getJSONArray("region");
        }
        JSONArray items = response.getJSONArray(VisionJsonClient.UNNAMED_ARRAY_KEY);
        if (items == null) {
            return null;
        }
        JSONArray firstBbox = null;
        for (Object item : items) {
            if (!(item instanceof JSONObject itemObject)) {
                continue;
            }
            JSONArray bbox = pickBbox(itemObject);
            if (bbox == null) {
                continue;
            }
            String label = itemObject.getString("text_content");
            if (label != null && label.contains("涂卡")) {
                return bbox;
            }
            if (firstBbox == null) {
                firstBbox = bbox;
            }
        }
        return firstBbox;
    }

    private static JSONArray pickBbox(JSONObject item) {
        for (String key : new String[]{"bbox_2d", "bbox", "region"}) {
            JSONArray bbox = item.getJSONArray(key);
            if (bbox != null && bbox.size() >= 4) {
                return bbox;
            }
        }
        return null;
    }

    static BufferedImage buildModelImage(BufferedImage colorCard) {
        BufferedImage scaled = ImageToolbox.scaleToLongEdge(colorCard, MODEL_TARGET_LONG_EDGE, MAX_CARD_LONG_EDGE);
        return ImageToolbox.sharpen(scaled);
    }

    static BufferedImage buildBinaryImage(BufferedImage colorCard) {
        BufferedImage scaled = ImageToolbox.scaleToLongEdge(colorCard, BINARY_TARGET_LONG_EDGE, MAX_CARD_LONG_EDGE);
        BufferedImage gray = toGray(scaled);
        return toBinary(gray, BINARY_THRESHOLD);
    }

    static boolean looksLikeBubbleGrid(BufferedImage binary) {
        int width = binary.getWidth();
        int height = binary.getHeight();
        if (width < 40 || height < 40) {
            return false;
        }
        int minSide = Math.max(3, (int) Math.round(width * BUBBLE_MIN_SIDE_RATIO));
        int maxSide = Math.max(18, (int) Math.round(width * BUBBLE_MAX_SIDE_RATIO));
        List<int[]> marks = collectBubbleMarks(binary, minSide, maxSide);
        if (marks.size() < BUBBLE_MIN_MARKS) {
            return false;
        }
        int medianSide = medianSide(marks);
        int tolerance = Math.max(2, medianSide / 2);
        int rowClusters = countAlignedClusters(marks, true, tolerance, BUBBLE_ROW_MIN_COUNT);
        int columnClusters = countAlignedClusters(marks, false, tolerance, BUBBLE_COLUMN_MIN_COUNT);
        boolean bubbleGrid = rowClusters >= BUBBLE_MIN_ROWS && columnClusters >= BUBBLE_MIN_COLUMNS;
        log.info("[答题卡/涂卡区] 自检：疑似气泡块={}, 中位边长={}, 对齐行数={}, 对齐列数={}, 判定={}",
                marks.size(), medianSide, rowClusters, columnClusters, bubbleGrid ? "气泡阵列" : "非气泡阵列");
        return bubbleGrid;
    }

    private static List<int[]> collectBubbleMarks(BufferedImage binary, int minSide, int maxSide) {
        int width = binary.getWidth();
        int height = binary.getHeight();
        boolean[] visited = new boolean[width * height];
        int[] queue = new int[width * height];
        List<int[]> marks = new ArrayList<>();
        for (int y = 0; y < height; y++) {
            for (int x = 0; x < width; x++) {
                int index = y * width + x;
                if (visited[index] || !isInk(binary, x, y)) {
                    continue;
                }
                int head = 0;
                int tail = 0;
                queue[tail++] = index;
                visited[index] = true;
                int minX = x, maxX = x, minY = y, maxY = y, inkCount = 0;
                while (head < tail) {
                    int current = queue[head++];
                    int cx = current % width;
                    int cy = current / width;
                    inkCount++;
                    if (cx < minX) minX = cx;
                    if (cx > maxX) maxX = cx;
                    if (cy < minY) minY = cy;
                    if (cy > maxY) maxY = cy;
                    for (int dy = -1; dy <= 1; dy++) {
                        for (int dx = -1; dx <= 1; dx++) {
                            if (dx == 0 && dy == 0) continue;
                            int nx = cx + dx;
                            int ny = cy + dy;
                            if (nx < 0 || ny < 0 || nx >= width || ny >= height) continue;
                            int neighbor = ny * width + nx;
                            if (visited[neighbor] || !isInk(binary, nx, ny)) continue;
                            visited[neighbor] = true;
                            queue[tail++] = neighbor;
                        }
                    }
                }
                int markWidth = maxX - minX + 1;
                int markHeight = maxY - minY + 1;
                if (markWidth < minSide || markHeight < minSide || markWidth > maxSide || markHeight > maxSide) {
                    continue;
                }
                double aspect = (double) markWidth / markHeight;
                if (aspect < 0.55 || aspect > 1.8) continue;
                double fill = (double) inkCount / (markWidth * markHeight);
                if (fill < 0.12 || fill > 0.95) continue;
                marks.add(new int[]{(minX + maxX) / 2, (minY + maxY) / 2, markWidth, markHeight});
            }
        }
        return marks;
    }

    private static boolean isInk(BufferedImage binary, int x, int y) {
        return binary.getRaster().getSample(x, y, 0) == 0;
    }

    private static int medianSide(List<int[]> marks) {
        int[] sides = new int[marks.size()];
        for (int i = 0; i < marks.size(); i++) {
            sides[i] = (marks.get(i)[2] + marks.get(i)[3]) / 2;
        }
        java.util.Arrays.sort(sides);
        return sides[sides.length / 2];
    }

    private static int countAlignedClusters(List<int[]> marks, boolean byRow, int tolerance, int minCount) {
        int[] coords = new int[marks.size()];
        for (int i = 0; i < marks.size(); i++) {
            coords[i] = byRow ? marks.get(i)[1] : marks.get(i)[0];
        }
        java.util.Arrays.sort(coords);
        int clusters = 0;
        int index = 0;
        while (index < coords.length) {
            int end = coords[index];
            int count = 0;
            while (index < coords.length && coords[index] - end <= tolerance) {
                end = coords[index];
                count++;
                index++;
            }
            if (count >= minCount) {
                clusters++;
            }
        }
        return clusters;
    }

    private static BufferedImage toGray(BufferedImage source) {
        BufferedImage rgb = new BufferedImage(source.getWidth(), source.getHeight(), BufferedImage.TYPE_INT_RGB);
        var g = rgb.createGraphics();
        try {
            g.setColor(java.awt.Color.WHITE);
            g.fillRect(0, 0, source.getWidth(), source.getHeight());
            g.drawImage(source, 0, 0, null);
        } finally {
            g.dispose();
        }
        ColorConvertOp op = new ColorConvertOp(ColorSpace.getInstance(ColorSpace.CS_GRAY), null);
        return op.filter(rgb, null);
    }

    private static BufferedImage toBinary(BufferedImage image, int threshold) {
        int width = image.getWidth();
        int height = image.getHeight();
        BufferedImage binary = new BufferedImage(width, height, BufferedImage.TYPE_BYTE_BINARY);
        for (int y = 0; y < height; y++) {
            for (int x = 0; x < width; x++) {
                int rgb = image.getRGB(x, y);
                int r = (rgb >> 16) & 0xFF;
                int g = (rgb >> 8) & 0xFF;
                int b = rgb & 0xFF;
                int luminance = (r * 299 + g * 587 + b * 114) / 1000;
                binary.getRaster().setSample(x, y, 0, luminance < threshold ? 0 : 1);
            }
        }
        return binary;
    }
}
