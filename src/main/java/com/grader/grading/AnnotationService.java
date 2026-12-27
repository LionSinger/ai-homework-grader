package com.grader.grading;

import com.grader.file.FileStorageService;
import com.grader.model.Statuses;
import com.grader.model.entity.QuestionResult;
import com.grader.model.entity.TaskPage;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.apache.commons.lang3.StringUtils;
import org.springframework.stereotype.Service;

import javax.imageio.ImageIO;
import java.awt.Color;
import java.awt.Font;
import java.awt.FontMetrics;
import java.awt.Graphics2D;
import java.awt.RenderingHints;
import java.awt.image.BufferedImage;
import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * 整卷标注图渲染：
 * - 使用素材图标水印（correct.png / half_correct.png / Incorrect.png），不再绘制高亮框与圆底文字；
 * - 学生未作答（无作答文本/未作答结论）的题目不绘制任何标注；
 * - 解答题水印居中，其他题型水印位于定位框右上角；答题卡模式选择题按定位框高度自适应水印大小；
 * - 答题卡模式仅解答题在图标下方绘制错因（固定 28px 红字、不截断、按宽度换行）；
 * - 同卷模式非解答题错因绘制在图标上方，字号取整卷非解答题 a_bbox 高度均值的 1/2。
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class AnnotationService {

    private static final float ESSAY_ERROR_ANALYSIS_FONT_SIZE = 28f;
    private static final float MIN_ERROR_ANALYSIS_FONT_SIZE = 18f;
    private static final int DEFAULT_MARK_SIZE = 56;
    private static final int MIN_MARK_SIZE = 18;
    private static final int MAX_MARK_SIZE = 80;

    private final FileStorageService storage;

    private static final Map<String, BufferedImage> ICON_CACHE = new ConcurrentHashMap<>();

    /** 兼容旧调用（默认非答题卡模式） */
    public List<String> annotate(Long taskId, int seqNo, List<TaskPage> groupPages, List<QuestionResult> questions) {
        return annotate(taskId, seqNo, groupPages, questions, false, null);
    }

    /**
     * 为作业组的所有页生成标注图。
     */
    public List<String> annotate(Long taskId, int seqNo, List<TaskPage> groupPages, List<QuestionResult> questions,
                                 boolean answerSheetMode, Integer answerType) {
        List<String> result = new ArrayList<>();
        if (groupPages == null || groupPages.isEmpty()) {
            return result;
        }
        int pageCount = groupPages.size();
        Map<Integer, List<QuestionResult>> byPage = new LinkedHashMap<>();
        for (int i = 1; i <= pageCount; i++) {
            byPage.put(i, new ArrayList<>());
        }
        for (QuestionResult q : questions) {
            int pageNo = q.getPageNo() == null ? 1 : q.getPageNo();
            pageNo = Math.max(1, Math.min(pageCount, pageNo));
            byPage.get(pageNo).add(q);
        }
        double meanABboxHeightRatio = meanNonEssayABboxHeightRatio(questions);
        for (int pageNo = 1; pageNo <= pageCount; pageNo++) {
            TaskPage taskPage = groupPages.get(pageNo - 1);
            try {
                List<String> single = annotatePage(taskId, seqNo, pageNo,
                        storage.resolve(taskPage.getStoragePath()), byPage.get(pageNo),
                        answerSheetMode, meanABboxHeightRatio);
                result.addAll(single);
            } catch (Exception e) {
                log.warn("[标注图] 渲染失败：taskId={}, 作业={}, 第{}页, 原因={}",
                        taskId, seqNo, pageNo, e.getMessage());
            }
        }
        return result;
    }

    /** 整卷非解答题 a_bbox 高度均值（归一化坐标基数 1000），用于同卷错因字号 */
    static double meanNonEssayABboxHeightRatio(List<QuestionResult> questions) {
        double sum = 0;
        int count = 0;
        if (questions == null) {
            return 0;
        }
        for (QuestionResult q : questions) {
            if (isEssay(q.getQuestionType()) || isChoice(q.getQuestionType())) {
                continue;
            }
            int[] box = BboxUtil.parse(q.getABbox());
            if (box == null) {
                continue;
            }
            int height = box[3] - box[1];
            if (height > 0) {
                sum += height;
                count++;
            }
        }
        return count == 0 ? 0 : sum / count;
    }

    private List<String> annotatePage(Long taskId, int seqNo, int pageNo, Path pagePath,
                                      List<QuestionResult> questions, boolean answerSheetMode,
                                      double meanABboxHeightRatio) throws IOException {
        BufferedImage source = ImageIO.read(pagePath.toFile());
        if (source == null) {
            log.warn("[标注图] 无法读取页图：{}", pagePath);
            return List.of();
        }
        BufferedImage canvas = new BufferedImage(source.getWidth(), source.getHeight(), BufferedImage.TYPE_INT_RGB);
        Graphics2D g = canvas.createGraphics();
        try {
            g.setColor(Color.WHITE);
            g.fillRect(0, 0, canvas.getWidth(), canvas.getHeight());
            g.drawImage(source, 0, 0, null);
            g.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON);
            g.setRenderingHint(RenderingHints.KEY_TEXT_ANTIALIASING, RenderingHints.VALUE_TEXT_ANTIALIAS_ON);
            float errorFontSize = resolveErrorAnalysisFontSize(meanABboxHeightRatio, canvas.getHeight());
            for (QuestionResult q : questions) {
                drawQuestion(g, canvas.getWidth(), canvas.getHeight(), q, answerSheetMode, errorFontSize);
            }
        } finally {
            g.dispose();
        }
        Path out = storage.annotatedFile(taskId, seqNo, pageNo);
        ImageIO.write(canvas, "jpg", out.toFile());
        return List.of(storage.toRelative(out));
    }

    /**
     * 绘制单题留痕。
     */
    void drawQuestion(Graphics2D g, int width, int height, QuestionResult q,
                      boolean answerSheetMode, float nonEssayErrorFontSize) {
        if (!shouldAnnotate(q)) {
            return;
        }
        int[] aBox = BboxUtil.toPixels(q.getABbox(), width, height);
        int[] qBox = BboxUtil.toPixels(q.getQBbox(), width, height);
        if (aBox == null && qBox == null) {
            return;
        }
        boolean fallbackToQBox = aBox == null;
        int[] useBox = aBox != null ? aBox : qBox;
        BufferedImage icon = statusIcon(q.getVerdict());
        if (icon == null) {
            return;
        }
        boolean choice = isChoice(q.getQuestionType());
        boolean essay = isEssay(q.getQuestionType());

        int boxHeightPx = useBox[3] - useBox[1];
        int drawH = resolveMarkDrawHeight(boxHeightPx, answerSheetMode, choice);
        int drawW = resolveMarkDrawWidth(drawH, icon, answerSheetMode && choice);

        int iconX;
        int iconY;
        if (fallbackToQBox) {
            iconX = useBox[2] - drawW;
            iconY = useBox[1];
        } else if (essay) {
            int centerX = (useBox[0] + useBox[2]) / 2;
            int centerY = (useBox[1] + useBox[3]) / 2;
            iconX = centerX - drawW / 2;
            iconY = centerY - drawH / 2;
        } else {
            iconX = useBox[2] - drawW;
            iconY = useBox[1];
        }
        iconX = Math.max(0, Math.min(width - drawW, iconX));
        iconY = Math.max(0, Math.min(height - drawH, iconY));
        g.drawImage(icon, iconX, iconY, drawW, drawH, null);

        // 错因分析：解答题（图标下方，固定 28px）；同卷非解答题（图标上方，按 a_bbox 均值字号）；
        // 答题卡非解答题不标注；正确题不标注；回退到 q_bbox 的题不标注。
        String error = StringUtils.trimToEmpty(q.getErrorAnalysis());
        boolean notCorrect = !Statuses.VERDICT_CORRECT.equals(StringUtils.defaultIfBlank(q.getVerdict(), ""));
        if (StringUtils.isNotBlank(error) && notCorrect && !fallbackToQBox) {
            if (essay) {
                drawErrorAnalysis(g, error, width, height, ESSAY_ERROR_ANALYSIS_FONT_SIZE,
                        iconX, iconY, drawW, drawH, true);
            } else if (!answerSheetMode) {
                drawErrorAnalysis(g, error, width, height, nonEssayErrorFontSize,
                        iconX, iconY, drawW, drawH, false);
            }
        }
    }

    /**
     * 判断是否需要标注：
     * 无学生作答（studentAnswer 空白）或结论为未作答的题目不绘制任何标注。
     */
    static boolean shouldAnnotate(QuestionResult q) {
        if (q == null) {
            return false;
        }
        if (Statuses.VERDICT_UNANSWERED.equals(StringUtils.defaultIfBlank(q.getVerdict(), ""))) {
            return false;
        }
        return StringUtils.isNotBlank(q.getStudentAnswer());
    }

    private static BufferedImage statusIcon(String verdict) {
        String v = StringUtils.defaultIfBlank(verdict, "");
        if (Statuses.VERDICT_CORRECT.equals(v)) {
            return loadIcon("correct.png");
        }
        if (Statuses.VERDICT_PARTIAL.equals(v)) {
            return loadIcon("half_correct.png");
        }
        if (Statuses.VERDICT_WRONG.equals(v)) {
            return loadIcon("Incorrect.png");
        }
        return null;
    }

    private static BufferedImage loadIcon(String name) {
        return ICON_CACHE.computeIfAbsent(name, key -> {
            try (InputStream in = AnnotationService.class.getResourceAsStream("/icon/" + key)) {
                if (in == null) {
                    log.warn("[标注图] 缺少图标资源 /icon/{}", key);
                    return null;
                }
                return ImageIO.read(in);
            } catch (IOException e) {
                log.warn("[标注图] 加载图标失败 /icon/{}：{}", key, e.getMessage());
                return null;
            }
        });
    }

    private static int resolveMarkDrawHeight(int bboxHeight, boolean answerSheetMode, boolean choice) {
        if (!answerSheetMode || !choice) {
            return DEFAULT_MARK_SIZE;
        }
        return Math.min(MAX_MARK_SIZE, Math.max(MIN_MARK_SIZE, bboxHeight));
    }

    private static int resolveMarkDrawWidth(int drawHeight, BufferedImage icon, boolean keepAspect) {
        if (keepAspect && icon != null && icon.getHeight() > 0) {
            return Math.max(1, Math.round(drawHeight * (float) icon.getWidth() / icon.getHeight()));
        }
        return drawHeight;
    }

    static float resolveErrorAnalysisFontSize(double meanABboxHeightRatio, int paperHeight) {
        if (meanABboxHeightRatio <= 0 || paperHeight <= 0) {
            return MIN_ERROR_ANALYSIS_FONT_SIZE;
        }
        float meanBoxHeightPx = (float) (meanABboxHeightRatio * paperHeight / 1000.0);
        return Math.max(MIN_ERROR_ANALYSIS_FONT_SIZE, meanBoxHeightPx * 0.5f);
    }

    /**
     * 以图标中心为水平中心绘制错因文本：below=true 在图标下方，否则在图标上方；不截断，超宽按字符换行。
     */
    static void drawErrorAnalysis(Graphics2D g, String text, int paperWidth, int paperHeight, float fontSize,
                                  int markX, int markY, int markWidth, int markHeight, boolean below) {
        if (StringUtils.isBlank(text) || paperWidth <= 0 || paperHeight <= 0) {
            return;
        }
        String normalized = text.replaceAll("\\s+", " ").trim();
        int centerX = markX + Math.max(0, markWidth) / 2;
        int halfWidth = Math.max(1, Math.min(centerX, paperWidth - centerX));
        int wrapWidth = Math.max(60, halfWidth * 2);
        Font oldFont = g.getFont();
        Color oldColor = g.getColor();
        try {
            Font font = new Font(AnnotationService.pickFontFamily(), Font.PLAIN, Math.max(10, Math.round(fontSize)));
            g.setFont(font);
            FontMetrics fm = g.getFontMetrics(font);
            List<String> lines = wrapToWidth(normalized, fm, wrapWidth);
            int lineHeight = fm.getHeight();
            int blockHeight = lines.size() * lineHeight;
            int startY;
            if (below) {
                startY = markY + markHeight + Math.max(2, Math.round(fontSize * 0.2f));
                if (startY + blockHeight > paperHeight - 4) {
                    startY = Math.max(4, paperHeight - blockHeight - 4);
                }
            } else {
                startY = markY - Math.max(2, Math.round(fontSize * 0.2f)) - blockHeight;
                if (startY < 4) {
                    startY = Math.min(Math.max(4, paperHeight - blockHeight - 4), markY + markHeight + 4);
                }
            }
            g.setColor(Color.RED);
            int y = startY + fm.getAscent();
            for (String line : lines) {
                int textWidth = fm.stringWidth(line);
                int x = Math.max(4, Math.min(paperWidth - textWidth - 4, centerX - textWidth / 2));
                g.drawString(line, x, y);
                y += lineHeight;
            }
        } finally {
            g.setFont(oldFont);
            g.setColor(oldColor);
        }
    }

    private static List<String> wrapToWidth(String text, FontMetrics fm, int maxWidth) {
        List<String> lines = new ArrayList<>();
        if (StringUtils.isEmpty(text)) {
            return lines;
        }
        StringBuilder current = new StringBuilder();
        for (int i = 0; i < text.length(); i++) {
            char c = text.charAt(i);
            String candidate = current.toString() + c;
            if (fm.stringWidth(candidate) > maxWidth && current.length() > 0) {
                lines.add(current.toString());
                current = new StringBuilder();
            }
            current.append(c);
        }
        if (current.length() > 0) {
            lines.add(current.toString());
        }
        return lines;
    }

    static boolean isChoice(String questionType) {
        if (StringUtils.isBlank(questionType)) return false;
        String t = questionType.trim().toLowerCase();
        return t.contains("选择") || t.contains("choice") || t.contains("单选")
                || t.contains("多选") || t.equals("single") || t.equals("multi") || t.equals("multiple");
    }

    static boolean isEssay(String questionType) {
        if (StringUtils.isBlank(questionType)) return false;
        String t = questionType.trim().toLowerCase();
        return t.contains("解答") || t.contains("作文") || t.contains("essay")
                || t.contains("计算") || t.contains("application") || t.contains("writing");
    }

    static String pickFontFamily() {
        return "Microsoft YaHei";
    }
}
