package com.grader.paper;

import com.alibaba.fastjson2.JSONArray;
import com.alibaba.fastjson2.JSONObject;
import org.apache.commons.lang3.StringUtils;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;

/**
 * 题目树的结构性处理：叶子收集、id 兜底、派生题号 qid、第二步提示词用的精简 JSON。
 */
public final class PaperTreeUtils {

    private static final int MAX_DEPTH = 20;

    private static final Logger log = LoggerFactory.getLogger(PaperTreeUtils.class);

    private PaperTreeUtils() {
    }

    public static List<PaperQuestionNode> collectLeaves(List<PaperQuestionNode> nodes) {
        List<PaperQuestionNode> leaves = new ArrayList<>();
        collect(nodes, leaves, 0);
        return leaves;
    }

    private static void collect(List<PaperQuestionNode> nodes, List<PaperQuestionNode> out, int depth) {
        if (nodes == null || depth > MAX_DEPTH) {
            return;
        }
        for (PaperQuestionNode node : nodes) {
            if (node == null) {
                continue;
            }
            if (node.leaf()) {
                out.add(node);
            } else {
                collect(node.getChildren(), out, depth + 1);
            }
        }
    }

    /** 归一化 id（空 id 按路径补全，重复 id 追加 #2/#3 去重）与 customQuestionType */
    public static void normalize(List<PaperQuestionNode> nodes) {
        assignIds(nodes, "", new HashSet<>(), 0);
    }

    /** 为叶子节点派生题号 qid（如 11.3.1） */
    public static void assignQids(List<PaperQuestionNode> nodes) {
        assignQids(nodes, new ArrayList<>(), false, new int[]{0}, new int[]{0}, 0);
    }

    private static void assignQids(List<PaperQuestionNode> nodes, List<String> path, boolean parentIsQuestion,
                                   int[] metaSeq, int[] siblingSeq, int depth) {
        if (nodes == null || depth > MAX_DEPTH) {
            return;
        }
        for (PaperQuestionNode node : nodes) {
            if (node == null) {
                continue;
            }
            boolean section = "section".equalsIgnoreCase(StringUtils.trimToEmpty(node.getNodeType()));
            List<String> nodePath = path;
            if (!section) {
                String seq = parentIsQuestion
                        ? String.valueOf(++siblingSeq[0])
                        : String.valueOf(++metaSeq[0]);
                nodePath = new ArrayList<>(path);
                nodePath.add(seq);
            }
            if (node.leaf()) {
                String qid = String.join(".", nodePath);
                if (StringUtils.isBlank(qid)) {
                    qid = StringUtils.trimToEmpty(node.getQuestionNo());
                }
                if (StringUtils.isBlank(qid)) {
                    qid = String.valueOf(++metaSeq[0]);
                }
                node.setQid(qid);
                continue;
            }
            assignQids(node.getChildren(), nodePath, section ? parentIsQuestion : true,
                    metaSeq, section ? siblingSeq : new int[]{0}, depth + 1);
        }
    }

    private static void assignIds(List<PaperQuestionNode> nodes, String prefix, Set<String> used, int depth) {
        if (nodes == null) {
            return;
        }
        for (int i = 0; i < nodes.size(); i++) {
            PaperQuestionNode node = nodes.get(i);
            if (node == null) {
                continue;
            }
            String candidate = StringUtils.isBlank(node.getId())
                    ? prefix + (i + 1)
                    : node.getId().trim();
            String unique = candidate;
            int seq = 2;
            while (!used.add(unique)) {
                unique = candidate + "#" + seq++;
            }
            node.setId(unique);
            normalizeCustomType(node);
            if (node.getChildren() == null) {
                node.setChildren(new ArrayList<>());
            }
            if (depth >= MAX_DEPTH && !node.getChildren().isEmpty()) {
                log.warn("[试卷分析] 题目树层级超过 {} 层，已截断更深节点（节点 id={}）", MAX_DEPTH, unique);
                node.setChildren(new ArrayList<>());
                continue;
            }
            assignIds(node.getChildren(), unique + "-", used, depth + 1);
        }
    }

    private static void normalizeCustomType(PaperQuestionNode node) {
        String raw = StringUtils.trimToEmpty(node.getCustomQuestionType());
        if (raw.isEmpty() || "null".equalsIgnoreCase(raw)) {
            node.setCustomQuestionType(null);
            return;
        }
        String lower = raw.toLowerCase(Locale.ROOT);
        String normalized;
        if (raw.contains("选择") || raw.contains("判断") || lower.contains("choice")) {
            normalized = "choice";
        } else if (raw.contains("填空") || raw.contains("填写") || lower.contains("fill")) {
            normalized = "fill";
        } else if (raw.contains("解答") || raw.contains("计算") || raw.contains("证明")
                || raw.contains("简答") || raw.contains("论述") || raw.contains("作文")
                || raw.contains("作图") || lower.contains("essay")) {
            normalized = "essay";
        } else {
            log.warn("[试卷分析] 节点 {} 的 customQuestionType 无法识别：{}", node.getId(), raw);
            node.setCustomQuestionType(null);
            return;
        }
        node.setCustomQuestionType(normalized);
    }

    /** 构造第二步提示词用的题目树 JSON（只保留结构与题干，排除答案回填字段） */
    public static String toPromptJson(PaperAnalysisResult result) {
        JSONObject paper = new JSONObject();
        paper.put("title", StringUtils.trimToEmpty(result.getPaperTitle()));
        paper.put("subject", StringUtils.trimToEmpty(result.getSubject()));
        paper.put("grade", StringUtils.trimToEmpty(result.getGrade()));
        paper.put("totalScore", StringUtils.trimToEmpty(result.getTotalScore()));
        paper.put("pageCount", result.getPageCount());

        JSONArray tree = new JSONArray();
        appendNodes(result.getTree(), tree);

        JSONObject root = new JSONObject();
        root.put("paper", paper);
        root.put("tree", tree);
        return root.toJSONString();
    }

    private static void appendNodes(List<PaperQuestionNode> nodes, JSONArray out) {
        if (nodes == null) {
            return;
        }
        for (PaperQuestionNode node : nodes) {
            if (node == null) {
                continue;
            }
            JSONObject item = new JSONObject();
            item.put("id", node.getId());
            item.put("nodeType", node.getNodeType());
            item.put("questionNo", node.getQuestionNo());
            item.put("title", node.getTitle());
            item.put("stem", node.getStem());
            item.put("pageNo", node.getPageNo());
            item.put("score", node.getScore());
            item.put("customQuestionType", node.getCustomQuestionType());
            JSONArray children = new JSONArray();
            appendNodes(node.getChildren(), children);
            item.put("children", children);
            out.add(item);
        }
    }
}
