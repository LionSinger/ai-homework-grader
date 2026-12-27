package com.grader.paper;

import lombok.Data;
import org.apache.commons.lang3.StringUtils;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 试卷题目索引：把题目树扁平化为按试卷顺序排列的叶子题目清单，供批改提示词使用。
 */
public class PaperQuestionIndex {

    private static final int QUESTION_TEXT_MAX = 1500;

    private final List<Item> items;

    private final Map<String, Item> byQuestionId;

    private PaperQuestionIndex(List<Item> items, Map<String, Item> byQuestionId) {
        this.items = items;
        this.byQuestionId = byQuestionId;
    }

    public List<Item> items() {
        return items;
    }

    public Item find(String questionId) {
        return questionId == null ? null : byQuestionId.get(questionId.trim());
    }

    public static PaperQuestionIndex from(PaperAnalysisResult result) {
        List<Item> items = new ArrayList<>();
        Map<String, Item> byId = new LinkedHashMap<>();
        if (result != null) {
            walk(result.getTree(), new ArrayList<>(), items, byId, 0);
        }
        return new PaperQuestionIndex(items, byId);
    }

    private static void walk(List<PaperQuestionNode> nodes, List<String> materials,
                             List<Item> items, Map<String, Item> byId, int depth) {
        if (nodes == null || depth > 20) {
            return;
        }
        for (PaperQuestionNode node : nodes) {
            if (node == null) {
                continue;
            }
            boolean section = "section".equalsIgnoreCase(StringUtils.trimToEmpty(node.getNodeType()));
            if (node.leaf()) {
                if (!section) {
                    Item item = toItem(node, materials, items.size() + 1);
                    items.add(item);
                    byId.putIfAbsent(item.getQuestionId(), item);
                }
                continue;
            }
            String stem = StringUtils.trimToNull(node.getStem());
            List<String> nextMaterials = materials;
            if (!section && stem != null) {
                nextMaterials = new ArrayList<>(materials);
                nextMaterials.add(stem);
            }
            walk(node.getChildren(), nextMaterials, items, byId, depth + 1);
        }
    }

    private static Item toItem(PaperQuestionNode leaf, List<String> materials, int seq) {
        String questionId = StringUtils.trimToNull(leaf.getQid());
        if (questionId == null) {
            questionId = StringUtils.trimToNull(leaf.getId());
        }
        if (questionId == null) {
            questionId = String.valueOf(seq);
        }
        String questionText = composeStem(materials, leaf);
        String type = StringUtils.trimToNull(leaf.getCustomQuestionType());
        if (type == null) {
            type = StringUtils.trimToNull(leaf.getAnswerType());
        }
        return new Item(
                seq,
                questionId,
                StringUtils.trimToEmpty(leaf.getId()),
                StringUtils.trimToEmpty(leaf.getQuestionNo()),
                StringUtils.trimToEmpty(leaf.getTitle()),
                questionText,
                StringUtils.defaultString(type),
                StringUtils.trimToNull(leaf.getScore()),
                StringUtils.trimToEmpty(leaf.getStandardAnswer()),
                StringUtils.trimToEmpty(leaf.getSolution()),
                StringUtils.trimToEmpty(leaf.getGradingSuggestion()),
                leaf.getPageNo());
    }

    private static String composeStem(List<String> materials, PaperQuestionNode leaf) {
        java.util.LinkedHashSet<String> parts = new java.util.LinkedHashSet<>(materials);
        String own = StringUtils.trimToNull(leaf.getStem());
        if (own == null) {
            own = StringUtils.trimToNull(leaf.getTitle());
        }
        if (own != null) {
            parts.add(own);
        }
        String joined = String.join("\n", parts);
        if (joined.length() > QUESTION_TEXT_MAX) {
            return joined.substring(0, QUESTION_TEXT_MAX) + "…";
        }
        return joined;
    }

    @Data
    public static class Item {
        private final int seq;
        private final String questionId;
        private final String nodeId;
        private final String questionNo;
        private final String title;
        private final String questionText;
        private final String questionType;
        private final String score;
        private final String standardAnswer;
        private final String solution;
        private final String gradingSuggestion;
        private final Integer pageNo;
    }
}
