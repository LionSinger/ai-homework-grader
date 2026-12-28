package com.grader.answercard;

import com.grader.file.FileStorageService;
import com.grader.model.entity.TaskPage;
import com.grader.paper.PaperQuestionIndex;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.apache.commons.lang3.StringUtils;
import org.springframework.stereotype.Service;

import javax.imageio.ImageIO;
import java.awt.image.BufferedImage;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 答题卡前置处理（涂卡链路）：
 * 1）对作业首页做答题卡版面检测并裁切涂卡区；
 * 2）提取涂卡区选择题填涂答案；
 * 3）把印刷题号映射到原卷题目 qid（leafId），并标记哪些题目是选择题。
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class AnswerCardProcessor {

    private final AnswerCardImageService imageService;
    private final ChoiceAnswerExtractor choiceAnswerExtractor;
    private final ChoiceQuestionLocator choiceQuestionLocator;
    private final AnswerCardRegionCountService regionCountService;
    private final FileStorageService storage;

    public AnswerCardContext prepare(List<TaskPage> groupPages, PaperQuestionIndex paperIndex) {
        AnswerCardContext context = new AnswerCardContext();
        context.setAnswerCardMode(true);
        if (groupPages == null || groupPages.isEmpty() || paperIndex == null) {
            return context;
        }
        Map<String, String> printedNoMap = buildPrintedQuestionNoMap(paperIndex);
        for (PaperQuestionIndex.Item item : paperIndex.items()) {
            if (isChoiceType(item.getQuestionType())) {
                context.getChoiceQuestionIds().add(item.getQuestionId());
            }
        }
        // 每份作业取首页做版面检测（组内页码从 1 开始）
        TaskPage firstPage = groupPages.get(0);
        context.setPageNumber(1);
        AnswerCardLayout layout;
        try {
            Path pagePath = storage.resolve(firstPage.getStoragePath());
            BufferedImage pageImage = ImageIO.read(pagePath.toFile());
            if (pageImage == null) {
                log.warn("[答题卡] 首页图片无法读取：{}", pagePath);
                return context;
            }
            layout = imageService.detectLayout(pageImage);
        } catch (Exception e) {
            log.warn("[答题卡] 版面检测失败，退化为普通定位（不影响批改）：{}", e.getMessage());
            return context;
        }
        if (layout == null || layout.isEmpty()) {
            log.info("[答题卡] 首页未检出可用版面，退化为普通定位");
            return context;
        }
        context.getLayoutsByPage().put(1, layout);

        Map<String, String> rawAnswers = Map.of();
        Map<String, String> mapped = Map.of();
        if (layout.hasCard()) {
            rawAnswers = choiceAnswerExtractor.extract(layout.getCard());
            mapped = mapChoiceAnswersToLeafIds(rawAnswers, paperIndex);
            context.getChoiceAnswers().putAll(mapped);
            for (String qid : mapped.keySet()) {
                context.getChoiceQuestionIds().add(qid);
            }
            // 用于结构分析提示词的印刷题号：qid -> question_no（缺省回退 qid）
            Map<String, String> pagePrinted = new LinkedHashMap<>();
            for (PaperQuestionIndex.Item item : paperIndex.items()) {
                if (context.isChoiceQuestion(item.getQuestionId())) {
                    String printed = printedNoMap.getOrDefault(item.getQuestionId(), item.getQuestionNo());
                    if (StringUtils.isBlank(printed)) {
                        printed = item.getQuestionId();
                    }
                    pagePrinted.put(item.getQuestionId(), printed.trim());
                }
            }
            context.getPrintedNoByPage().put(1, pagePrinted);
        } else if (!layout.hasCrop()) {
            log.info("[答题卡] 首页无涂卡区且无裁切块，退化为普通定位");
            return context;
        }

        // 区块题数：用于按「前 N 道选择题、随后 M 道填空题、其余为解答题」切分题目并分路批改
        Integer choiceCount = null;
        Integer blankCount = null;
        if (layout.hasCard()) {
            List<String> filledIds = new ArrayList<>(rawAnswers.keySet());
            Integer cardCells = choiceQuestionLocator.countCardCells(layout.getCard(), filledIds);
            boolean cardCellsUsable = isCardCellsUsable(cardCells, filledIds);
            log.info("[答题卡] 选择题数候选：涂卡区结构格子数={}, 填涂题号数={}, 结构格子数可用={}",
                    cardCells, filledIds.size(), cardCellsUsable);
            if (cardCellsUsable) {
                choiceCount = cardCells;
            } else {
                Integer regionChoice = regionCountService.count(layout.getChoice(), "选择题");
                log.info("[答题卡] 结构格子数不可用，回退选择题区计数={}", regionChoice);
                if (regionChoice != null && regionChoice > 0) {
                    choiceCount = regionChoice;
                } else if (!filledIds.isEmpty()) {
                    choiceCount = filledIds.size();
                } else if (cardCells != null) {
                    choiceCount = cardCells;
                }
            }
        } else if (layout.hasCrop()) {
            Integer regionChoice = regionCountService.count(layout.getChoice(), "选择题");
            if (regionChoice != null && regionChoice > 0) {
                choiceCount = regionChoice;
            }
        }
        if (layout.getBlank() != null) {
            Integer regionBlank = regionCountService.count(layout.getBlank(), "填空题");
            if (regionBlank != null && regionBlank > 0) {
                blankCount = regionBlank;
            }
        }
        context.setChoiceCount(choiceCount);
        context.setBlankCount(blankCount);
        log.info("[答题卡] 首页版面处理完成 page=1, hasCard={}, 选择题={}, 填涂={}, 区块题数 choice={}, blank={}",
                layout.hasCard(), context.getChoiceQuestionIds().size(), mapped.size(), choiceCount, blankCount);
        return context;
    }

    /**
     * 涂卡区结构格子数能否直接当选择题数量：覆盖全部填涂题号，且多出部分不超过漏涂尾部容差。
     */
    static boolean isCardCellsUsable(Integer cells, List<String> filledIds) {
        if (cells == null || cells <= 0 || filledIds == null || filledIds.isEmpty()) {
            return false;
        }
        int maxQid = 0;
        for (String id : filledIds) {
            if (StringUtils.isBlank(id)) {
                continue;
            }
            String trimmed = id.trim();
            if (trimmed.matches("\\d+")) {
                maxQid = Math.max(maxQid, Integer.parseInt(trimmed));
            }
        }
        return cells >= maxQid && cells - maxQid <= 5;
    }

    /**
     * 印刷题号 → 试卷题目 qid 映射规则：
     * 优先按 leafId 直接命中，其次按题号 / 去掉大题前缀后的题号 / 题号中的数字匹配。
     */
    static Map<String, String> mapChoiceAnswersToLeafIds(Map<String, String> rawAnswers,
                                                         PaperQuestionIndex paperIndex) {
        Map<String, String> mapped = new LinkedHashMap<>();
        if (rawAnswers == null || rawAnswers.isEmpty() || paperIndex == null) {
            return mapped;
        }
        List<PaperQuestionIndex.Item> items = paperIndex.items();
        for (Map.Entry<String, String> entry : rawAnswers.entrySet()) {
            String cardNo = normalizeCardQuestionNo(entry.getKey());
            if (cardNo.isEmpty() || StringUtils.isBlank(entry.getValue())) {
                continue;
            }
            PaperQuestionIndex.Item matched = matchLeaf(cardNo, entry.getKey().trim(), items);
            if (matched != null) {
                mapped.put(matched.getQuestionId(), entry.getValue().trim().toUpperCase());
            }
        }
        return mapped;
    }

    private static PaperQuestionIndex.Item matchLeaf(String cardNo, String rawNo, List<PaperQuestionIndex.Item> items) {
        // 1) leafId 直接命中
        for (PaperQuestionIndex.Item item : items) {
            if (rawNo.equals(item.getQuestionId()) || rawNo.equals(item.getNodeId())) {
                return item;
            }
        }
        // 2) 题号精确匹配
        for (PaperQuestionIndex.Item item : items) {
            if (cardNo.equals(normalizeCardQuestionNo(item.getQuestionNo()))
                    || cardNo.equals(normalizeCardQuestionNo(item.getQuestionId()))
                    || cardNo.equals(normalizeCardQuestionNo(item.getTitle()))) {
                return item;
            }
        }
        // 3) 去掉大题前缀（如「一-12」→「12」）或取数字部分匹配
        Integer cardNum = parsePositiveInt(cardNo);
        if (cardNum != null) {
            for (PaperQuestionIndex.Item item : items) {
                if (cardNum.equals(parsePositiveInt(tailNumber(item.getQuestionNo())))
                        || cardNum.equals(parsePositiveInt(tailNumber(item.getQuestionId())))) {
                    return item;
                }
            }
            // 4) 题号按 1..N 顺序编号时的兜底：仅当序号落在选择题范围内才采用
            if (cardNum >= 1 && cardNum <= items.size()) {
                PaperQuestionIndex.Item bySeq = items.get(cardNum - 1);
                if (isChoiceType(bySeq.getQuestionType())) {
                    return bySeq;
                }
            }
        }
        return null;
    }

    private static String normalizeCardQuestionNo(String raw) {
        if (raw == null) return "";
        String value = raw.trim().replaceAll("[\\s.．、:：]", "");
        return value;
    }

    private static String tailNumber(String raw) {
        if (raw == null) return "";
        MatcherHolder holder = new MatcherHolder(raw);
        return holder.lastNumber();
    }

    private static Integer parsePositiveInt(String raw) {
        if (StringUtils.isBlank(raw)) return null;
        try {
            int value = Integer.parseInt(raw.trim());
            return value > 0 ? value : null;
        } catch (NumberFormatException e) {
            return null;
        }
    }

    static boolean isChoiceType(String type) {
        if (StringUtils.isBlank(type)) return false;
        String t = type.trim().toLowerCase();
        return t.contains("选择") || t.contains("choice") || t.contains("单选")
                || t.contains("多选") || t.equals("single") || t.equals("multiple") || t.equals("multi");
    }

    static Map<String, String> buildPrintedQuestionNoMap(PaperQuestionIndex paperIndex) {
        Map<String, String> map = new LinkedHashMap<>();
        if (paperIndex == null) return map;
        for (PaperQuestionIndex.Item item : paperIndex.items()) {
            if (StringUtils.isNotBlank(item.getQuestionId()) && StringUtils.isNotBlank(item.getQuestionNo())) {
                map.putIfAbsent(item.getQuestionId(), item.getQuestionNo().trim());
            }
        }
        return map;
    }

    private static final class MatcherHolder {
        private final String raw;

        MatcherHolder(String raw) {
            this.raw = raw;
        }

        String lastNumber() {
            String[] parts = raw.split("[^0-9]+");
            for (int i = parts.length - 1; i >= 0; i--) {
                if (StringUtils.isNotBlank(parts[i])) {
                    return parts[i];
                }
            }
            return "";
        }
    }
}
