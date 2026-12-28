package com.grader.answercard;

import com.alibaba.fastjson2.JSON;
import com.alibaba.fastjson2.JSONArray;
import com.alibaba.fastjson2.JSONObject;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;

import java.util.List;
import java.util.Map;

/**
 * 涂卡区选择题题号定位：
 * 模型分析版面结构（块/行/列）→ CardGridLocator 本地 CV 定位题号框 → 复位为整页归一化坐标。
 * 独立服务为单任务批改，不含跨线程阶段选举/题数选举，各作业自算自用。
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class ChoiceQuestionLocator {

    private final VisionJsonClient visionJsonClient;

    public Map<String, BboxPair> locate(AnswerCardImage card, List<String> questionIds,
                                        List<String> promptQuestionIds) {
        if (card == null || questionIds == null || questionIds.isEmpty()) {
            return Map.of();
        }
        List<String> promptIds = promptQuestionIds == null || promptQuestionIds.isEmpty()
                ? questionIds : promptQuestionIds;
        try {
            JSONArray blocks = analyzeStructure(card, promptIds, "题号定位");
            if (blocks == null || blocks.isEmpty()) {
                log.warn("[答题卡/题号定位] 版面结构为空，跳过选择题题号定位");
                return Map.of();
            }
            CardGridLocator.LocateOutcome outcome = CardGridLocator.locateWithDiagnosis(card, blocks, questionIds);
            if (!needsReanalyze(blocks, questionIds, outcome)) {
                return outcome.getBoxes();
            }
            JSONArray retried = analyzeStructure(card, promptIds, "题号定位-重分析");
            if (retried == null || retried.isEmpty()) {
                return outcome.getBoxes();
            }
            CardGridLocator.LocateOutcome retriedOutcome =
                    CardGridLocator.locateWithDiagnosis(card, retried, questionIds);
            if (retriedOutcome.getIssues().size() < outcome.getIssues().size()
                    || (retriedOutcome.getIssues().size() == outcome.getIssues().size()
                    && retriedOutcome.getBoxes().size() > outcome.getBoxes().size())) {
                log.info("[答题卡/题号定位] 重做后结构更优（问题项 {} → {}，坐标 {} → {}）",
                        outcome.getIssues().size(), retriedOutcome.getIssues().size(),
                        outcome.getBoxes().size(), retriedOutcome.getBoxes().size());
                return retriedOutcome.getBoxes();
            }
            return outcome.getBoxes();
        } catch (Exception e) {
            log.warn("[答题卡/题号定位] 定位失败，跳过（不影响批改）: {}", e.getMessage());
            return Map.of();
        }
    }

    /**
     * 从涂卡区版面结构得出结构格子数，作为选择题数量切分边界。
     *
     * <p>独立服务为单任务批改，不做跨线程选举：直接采用本作业一次结构分析的格子数；
     * 结构分析失败或结果为空返回 {@code null}，调用方回退「数选择题区 / 填涂条数」。</p>
     *
     * @param card    涂卡区图像
     * @param seedIds 涂卡区已提取的填涂题号（按阅读顺序），为空时无法分析
     * @return 结构格子数；无法分析时返回 {@code null}
     */
    public Integer countCardCells(AnswerCardImage card, List<String> seedIds) {
        if (card == null || seedIds == null || seedIds.isEmpty()) {
            return null;
        }
        try {
            JSONArray blocks = analyzeStructure(card, seedIds, "题数统计");
            if (blocks == null || blocks.isEmpty()) {
                log.warn("[答题卡/题号定位] 涂卡区结构为空，无法得出题数");
                return null;
            }
            int cells = CardGridLocator.countCells(blocks);
            log.info("[答题卡/题号定位] 涂卡区结构格子数={}, 填涂题号数={}", cells, seedIds.size());
            return cells > 0 ? cells : null;
        } catch (Exception e) {
            log.warn("[答题卡/题号定位] 涂卡区结构格子数分析失败: {}", e.getMessage());
            return null;
        }
    }

    private boolean needsReanalyze(JSONArray blocks, List<String> questionIds, CardGridLocator.LocateOutcome outcome) {
        int cells = CardGridLocator.countCells(blocks);
        if (cells != questionIds.size()) {
            log.warn("[答题卡/题号定位] 结构格子数({})与题号数({})不一致，重新分析版面结构（仅一次）",
                    cells, questionIds.size());
            return true;
        }
        if (!outcome.getIssues().isEmpty()) {
            log.warn("[答题卡/题号定位] 网格结构可疑 {}，重新分析版面结构（仅一次）", outcome.getIssues());
            return true;
        }
        return false;
    }

    private JSONArray analyzeStructure(AnswerCardImage card, List<String> questionIds, String scene) {
        String qfirst = questionIds.isEmpty() ? "" : questionIds.get(0);
        String qlast = questionIds.isEmpty() ? "" : questionIds.get(questionIds.size() - 1);
        String prompt = PromptResources.ANSWER_CARD_STRUCTURE
                .replace("{qcount}", String.valueOf(questionIds.size()))
                .replace("{qfirst}", qfirst)
                .replace("{qlast}", qlast);
        log.info("[答题卡/版面结构] 开始分析：场景={}, qcount={}, qfirst={}, qlast={}, card={}x{}, cropOrigin=({},{}), 页面={}x{}",
                scene, questionIds.size(), qfirst, qlast,
                card.getCardPixelWidth(), card.getCardPixelHeight(),
                card.getCropX(), card.getCropY(), card.getPageWidth(), card.getPageHeight());
        JSONObject response = visionJsonClient.invoke(prompt, ImageToolbox.toJpegDataUri(card.getColorCard()),
                obj -> {
                    JSONArray blocks = obj.getJSONArray("blocks");
                    return blocks != null && !blocks.isEmpty();
                });
        if (response == null) {
            log.warn("[答题卡/版面结构] 模型未返回可用结构：场景={}, qcount={}, qfirst={}, qlast={}",
                    scene, questionIds.size(), qfirst, qlast);
            return null;
        }
        JSONArray blocks = response.getJSONArray("blocks");
        if (blocks == null) {
            blocks = response.getJSONArray(VisionJsonClient.UNNAMED_ARRAY_KEY);
        }
        log.info("[答题卡/版面结构] 模型原始响应：场景={}, response={}", scene, JSON.toJSONString(response));
        log.info("[答题卡/版面结构] 分析完成：场景={}, 块数={}, 声明总格数={}, blocks={}",
                scene, blocks == null ? 0 : blocks.size(),
                CardGridLocator.countCells(blocks), JSON.toJSONString(blocks));
        return blocks;
    }
}
