package com.grader.grading;

import com.alibaba.fastjson2.JSONArray;
import com.alibaba.fastjson2.JSONObject;
import com.grader.llm.JsonSupport;
import com.grader.model.Statuses;
import org.apache.commons.lang3.StringUtils;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 批改结果解析：兼容逐题数组格式（有原卷）与单轮合并树形格式（无原卷）。
 */
public final class GradingResultParser {

    private static final Logger log = LoggerFactory.getLogger(GradingResultParser.class);

    private static final Pattern NUMBER_PATTERN = Pattern.compile("-?\\d+(?:\\.\\d+)?");

    private static final int QUESTION_TEXT_MAX = 1500;

    private GradingResultParser() {
    }

    /**
     * 解析模型输出的批改结果。
     *
     * @param raw        模型原始输出
     * @param paperBased 是否基于试卷原卷分析（true 时期望 questions 数组；false 时兼容单轮树形）
     */
    public static java.util.List<GradeItem> parse(String raw, boolean paperBased) {
        JSONObject root = JsonSupport.parseObject(raw, "批改结果");
        JSONArray array = firstArray(root, "questions", "results", "items");
        if (array != null) {
            return parseQuestionArray(array);
        }
        // 单轮合并树形输出：根节点为 paper 或含 children
        JSONArray children = root.getJSONArray("children");
        if (children == null && root.get("tree") instanceof JSONArray treeArray) {
            children = treeArray;
        }
        if (children != null) {
            return parseTree(children, paperBased);
        }
        throw new RuntimeException("批改结果：模型输出既不是 questions 数组，也不是题目树 JSON");
    }

    // ------------------------------------------------------------------ 逐题数组

    private static java.util.List<GradeItem> parseQuestionArray(JSONArray array) {
        java.util.List<GradeItem> items = new ArrayList<>();
        Set<String> usedIds = new HashSet<>();
        int seq = 0;
        for (int i = 0; i < array.size(); i++) {
            JSONObject obj = array.getJSONObject(i);
            if (obj == null) {
                continue;
            }
            seq++;
            GradeItem item = new GradeItem();
            String qid = firstText(obj, "question_id", "questionId", "leafId", "id");
            if (StringUtils.isBlank(qid)) {
                qid = "q" + seq;
            }
            String unique = qid;
            int suffix = 2;
            while (!usedIds.add(unique)) {
                unique = qid + "#" + suffix++;
            }
            item.setQuestionId(unique);
            item.setQuestionNo(firstText(obj, "question_no", "questionNo", "question_no"));
            item.setQuestionText(truncate(firstText(obj, "question_text", "questionText", "stem"), QUESTION_TEXT_MAX));
            item.setQuestionType(firstText(obj, "question_type", "questionType", "answerType", "customQuestionType"));
            item.setStandardAnswer(firstText(obj, "standard_answer", "standardAnswer"));
            item.setSolution(firstText(obj, "solution", "student_answer_analysis"));
            item.setGradingSuggestion(firstText(obj, "grading_suggestion", "gradingSuggestion"));
            item.setStudentAnswer(firstText(obj, "student_answer", "studentAnswer", "submissionAnswer", "submission_answer"));
            item.setQuestionScore(parseNumber(firstObj(obj, "question_score", "questionScore", "score")));
            item.setAnswerScore(parseNumber(firstObj(obj, "student_score", "studentScore", "answer_score", "answerScore")));
            item.setAnswerAnalysis(firstText(obj, "answer_analysis", "answerAnalysis", "answerCorrect"));
            item.setErrorAnalysis(firstText(obj, "error_analysis", "errorAnalysis", "errorReason", "error_reason"));
            item.setPageNumber(parsePositiveInt(firstObj(obj, "page_number", "pageNumber", "pageNo", "page_no")));
            item.setQBbox(normalizeBbox(firstObj(obj, "q_bbox", "qBbox")));
            item.setABbox(normalizeBbox(firstObj(obj, "a_bbox", "aBbox")));
            finishVerdictAndScore(item, firstText(obj, "is_correct", "isCorrect"));
            items.add(item);
        }
        return items;
    }

    // ------------------------------------------------------------------ 单轮树形

    private static java.util.List<GradeItem> parseTree(JSONArray children, boolean paperBased) {
        java.util.List<GradeItem> items = new ArrayList<>();
        Set<String> usedIds = new HashSet<>();
        walkTree(children, new ArrayList<>(), items, usedIds, 0);
        if (items.isEmpty()) {
            throw new RuntimeException("批改结果：题目树中没有叶子题目");
        }
        return items;
    }

    private static void walkTree(JSONArray nodes, java.util.List<String> materials, java.util.List<GradeItem> out,
                                 Set<String> usedIds, int depth) {
        if (nodes == null || depth > 20) {
            return;
        }
        for (int i = 0; i < nodes.size(); i++) {
            JSONObject node = nodes.getJSONObject(i);
            if (node == null) {
                continue;
            }
            JSONArray children = node.getJSONArray("children");
            boolean section = "section".equalsIgnoreCase(StringUtils.trimToEmpty(node.getString("nodeType")));
            if (children != null && !children.isEmpty()) {
                String stem = StringUtils.trimToNull(node.getString("stem"));
                java.util.List<String> nextMaterials = materials;
                if (!section && stem != null) {
                    nextMaterials = new ArrayList<>(materials);
                    nextMaterials.add(stem);
                }
                walkTree(children, nextMaterials, out, usedIds, depth + 1);
                continue;
            }
            if (section) {
                continue;
            }
            GradeItem item = new GradeItem();
            String qid = firstText(node, "qid", "question_id", "questionId", "leafId", "id");
            if (StringUtils.isBlank(qid)) {
                qid = "q" + (out.size() + 1);
            }
            String unique = qid;
            int suffix = 2;
            while (!usedIds.add(unique)) {
                unique = qid + "#" + suffix++;
            }
            item.setQuestionId(unique);
            item.setQuestionNo(firstText(node, "questionNo", "question_no"));
            item.setQuestionText(truncate(composeStem(materials, node), QUESTION_TEXT_MAX));
            item.setQuestionType(resolveType(node));
            item.setStandardAnswer(firstText(node, "standardAnswer", "standard_answer"));
            item.setSolution(firstText(node, "solution"));
            item.setGradingSuggestion(firstText(node, "gradingSuggestion", "grading_suggestion"));
            item.setStudentAnswer(firstText(node, "studentAnswer", "student_answer", "submissionAnswer", "submission_answer"));
            item.setQuestionScore(parseNumber(firstObj(node, "score", "questionScore", "question_score")));
            item.setAnswerScore(parseNumber(firstObj(node, "studentScore", "student_score", "answerScore", "answer_score")));
            // 单轮合并输出没有独立 answerAnalysis，用解题思路 solution 作为分析内容
            item.setAnswerAnalysis(firstText(node, "answerAnalysis", "answer_analysis", "solution"));
            item.setErrorAnalysis(firstText(node, "errorReason", "error_reason", "errorAnalysis", "error_analysis"));
            item.setPageNumber(parsePositiveInt(firstObj(node, "pageNo", "page_number", "pageNumber")));
            item.setQBbox(normalizeBbox(firstObj(node, "q_bbox", "qBbox")));
            item.setABbox(normalizeBbox(firstObj(node, "a_bbox", "aBbox")));
            finishVerdictAndScore(item, firstText(node, "isCorrect", "is_correct"));
            out.add(item);
        }
    }

    private static String resolveType(JSONObject node) {
        Object typeObj = node.get("questionType");
        if (typeObj == null) {
            typeObj = node.get("question_type");
        }
        if (typeObj instanceof JSONObject o) {
            String category = StringUtils.trimToNull(o.getString("category"));
            if (category != null) {
                return category;
            }
            String label = StringUtils.trimToNull(o.getString("label"));
            if (label != null) {
                return label;
            }
        } else if (typeObj != null && StringUtils.isNotBlank(typeObj.toString())) {
            return typeObj.toString().trim();
        }
        return firstText(node, "customQuestionType", "answerType");
    }

    private static String composeStem(java.util.List<String> materials, JSONObject node) {
        LinkedHashSet<String> parts = new LinkedHashSet<>(materials);
        String own = StringUtils.trimToNull(node.getString("stem"));
        if (own == null) {
            own = StringUtils.trimToNull(node.getString("title"));
        }
        if (own != null) {
            parts.add(own);
        }
        return String.join("\n", parts);
    }

    // ------------------------------------------------------------------ 字段归一化

    private static void finishVerdictAndScore(GradeItem item, String isCorrectRaw) {
        String verdict = normalizeVerdict(isCorrectRaw, item.getStudentAnswer());
        item.setVerdict(verdict);
        item.setIsCorrect(toIsCorrect(verdict));
        if (item.getAnswerScore() == null && item.getQuestionScore() != null) {
            item.setAnswerScore(switch (verdict) {
                case Statuses.VERDICT_CORRECT -> item.getQuestionScore();
                case Statuses.VERDICT_PARTIAL -> round2(item.getQuestionScore() / 2.0);
                default -> 0.0;
            });
        }
    }

    public static String normalizeVerdict(String raw, String studentAnswer) {
        String text = StringUtils.trimToEmpty(raw);
        if (text.contains("部分") || text.contains("半对") || "2".equals(text)) {
            return Statuses.VERDICT_PARTIAL;
        }
        if ("正确".equals(text) || "对".equals(text) || "true".equalsIgnoreCase(text) || "1".equals(text)) {
            return Statuses.VERDICT_CORRECT;
        }
        if (text.contains("未作答") || text.contains("未答") || text.contains("空白")) {
            return Statuses.VERDICT_UNANSWERED;
        }
        if (text.isEmpty()) {
            return StringUtils.isBlank(studentAnswer) ? Statuses.VERDICT_UNANSWERED : Statuses.VERDICT_WRONG;
        }
        return Statuses.VERDICT_WRONG;
    }

    public static int toIsCorrect(String verdict) {
        if (Statuses.VERDICT_CORRECT.equals(verdict)) {
            return 1;
        }
        if (Statuses.VERDICT_PARTIAL.equals(verdict)) {
            return 2;
        }
        return 0;
    }

    private static String normalizeBbox(Object raw) {
        if (raw == null) {
            return null;
        }
        JSONArray arr = null;
        if (raw instanceof JSONArray a) {
            arr = a;
        } else if (raw instanceof String s && StringUtils.isNotBlank(s)) {
            try {
                arr = JSONArray.parse(s);
            } catch (Exception ignored) {
                return null;
            }
        }
        if (arr == null || arr.size() < 4) {
            return null;
        }
        double[] vals = new double[4];
        for (int i = 0; i < 4; i++) {
            Double v = parseNumber(arr.get(i));
            if (v == null) {
                return null;
            }
            vals[i] = v;
        }
        if (vals[0] == 0 && vals[1] == 0 && vals[2] == 0 && vals[3] == 0) {
            return null;
        }
        if (vals[2] <= vals[0] || vals[3] <= vals[1]) {
            return null;
        }
        return "[" + (int) Math.round(vals[0]) + "," + (int) Math.round(vals[1]) + ","
                + (int) Math.round(vals[2]) + "," + (int) Math.round(vals[3]) + "]";
    }

    private static JSONArray firstArray(JSONObject root, String... keys) {
        for (String key : keys) {
            JSONArray arr = root.getJSONArray(key);
            if (arr != null) {
                return arr;
            }
        }
        return null;
    }

    private static String firstText(JSONObject obj, String... keys) {
        for (String key : keys) {
            Object value = obj.get(key);
            if (value != null) {
                String text = String.valueOf(value).trim();
                if (!text.isEmpty() && !"null".equalsIgnoreCase(text)) {
                    return text;
                }
            }
        }
        return "";
    }

    private static Object firstObj(JSONObject obj, String... keys) {
        for (String key : keys) {
            Object value = obj.get(key);
            if (value != null) {
                return value;
            }
        }
        return null;
    }

    static Double parseNumber(Object raw) {
        if (raw == null) {
            return null;
        }
        if (raw instanceof Number number) {
            return number.doubleValue();
        }
        String text = String.valueOf(raw).trim();
        if (text.isEmpty()) {
            return null;
        }
        Matcher matcher = NUMBER_PATTERN.matcher(text);
        if (!matcher.find()) {
            return null;
        }
        try {
            return Double.parseDouble(matcher.group());
        } catch (NumberFormatException e) {
            return null;
        }
    }

    static Integer parsePositiveInt(Object raw) {
        Double value = parseNumber(raw);
        if (value == null || value < 1) {
            return null;
        }
        return value.intValue();
    }

    private static String truncate(String text, int max) {
        if (text == null) {
            return "";
        }
        return text.length() <= max ? text : text.substring(0, max) + "…";
    }

    private static double round2(double value) {
        return Math.round(value * 100.0) / 100.0;
    }
}
