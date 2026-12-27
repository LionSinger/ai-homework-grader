package com.grader.llm;

import com.alibaba.fastjson2.JSON;
import com.alibaba.fastjson2.JSONArray;
import com.alibaba.fastjson2.JSONObject;
import org.apache.commons.lang3.StringUtils;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * 模型输出 JSON 的清洗、修复与解析。
 *
 * <p>模型常见不规范输出：```json 代码块包裹、非法转义（LaTeX 反斜杠）、字符串内裸换行、
 * 括号未闭合、省略对象包装直接输出数组。这里按保真度从高到低依次尝试解析。</p>
 */
public final class JsonSupport {

    private static final Logger log = LoggerFactory.getLogger(JsonSupport.class);

    /** 模型直接输出数组时的统一包装键 */
    public static final String UNNAMED_ARRAY_KEY = "items";

    private JsonSupport() {
    }

    /** 去掉 Markdown 代码块标记 */
    public static String cleanCodeBlock(String raw) {
        if (raw == null) {
            return "";
        }
        String text = raw.trim();
        if (text.startsWith("```")) {
            int firstLineEnd = text.indexOf('\n');
            if (firstLineEnd > 0) {
                text = text.substring(firstLineEnd + 1);
            }
            int end = text.lastIndexOf("```");
            if (end >= 0) {
                text = text.substring(0, end);
            }
        }
        return text.trim();
    }

    /**
     * 解析模型输出为 JSON 对象；顶层是数组时自动包装为 {@code {"items":[...]}}。
     */
    public static JSONObject parseObject(String raw, String stepName) {
        if (StringUtils.isBlank(raw)) {
            throw new RuntimeException(stepName + "：模型输出为空");
        }
        String text = cleanCodeBlock(raw);
        if (text.startsWith("[")) {
            JSONArray array = parseArrayText(text);
            if (array != null) {
                JSONObject wrapped = new JSONObject();
                wrapped.put(UNNAMED_ARRAY_KEY, array);
                return wrapped;
            }
        }
        JSONObject parsed = tryParseObject(repairModelJson(text));
        if (parsed != null) {
            return parsed;
        }
        parsed = tryParseObject(text);
        if (parsed != null) {
            return parsed;
        }
        String balanced = balanceBrackets(text);
        parsed = tryParseObject(repairModelJson(balanced));
        if (parsed != null) {
            log.warn("[模型输出] {} 括号未闭合，已补齐后解析", stepName);
            return parsed;
        }
        int start = text.indexOf('{');
        int end = text.lastIndexOf('}');
        if (start >= 0 && end > start) {
            parsed = tryParseObject(repairModelJson(text.substring(start, end + 1)));
            if (parsed != null) {
                log.warn("[模型输出] {} 含前后缀文字，已截取 JSON 主体解析", stepName);
                return parsed;
            }
        }
        throw new RuntimeException(stepName + "：模型输出不是合法 JSON，开头：" + abbreviate(text, 200));
    }

    /**
     * 解析模型输出为 JSON 数组；模型返回对象时尝试读取常见数组字段或包装键。
     */
    public static JSONArray parseArray(String raw, String stepName) {
        if (StringUtils.isBlank(raw)) {
            throw new RuntimeException(stepName + "：模型输出为空");
        }
        String text = cleanCodeBlock(raw);
        JSONArray direct = tryParseArray(repairModelJson(text));
        if (direct != null) {
            return direct;
        }
        direct = tryParseArray(text);
        if (direct != null) {
            return direct;
        }
        int start = text.indexOf('[');
        int end = text.lastIndexOf(']');
        if (start >= 0 && end > start) {
            direct = tryParseArray(repairModelJson(text.substring(start, end + 1)));
            if (direct != null) {
                return direct;
            }
        }
        // 对象包装：{"questions":[...]} / {"items":[...]} / {"results":[...]} / {"bboxes":[...]}
        try {
            JSONObject obj = parseObject(raw, stepName);
            for (String key : new String[]{"questions", "results", "items", "locations", "bboxes", "data"}) {
                JSONArray arr = obj.getJSONArray(key);
                if (arr != null) {
                    return arr;
                }
            }
        } catch (Exception ignored) {
            // 交由下面统一抛出
        }
        throw new RuntimeException(stepName + "：模型输出不是合法 JSON 数组，开头：" + abbreviate(text, 200));
    }

    private static JSONObject tryParseObject(String text) {
        try {
            return JSON.parseObject(text);
        } catch (Exception e) {
            return null;
        }
    }

    private static JSONArray tryParseArray(String text) {
        try {
            return JSON.parseArray(text);
        } catch (Exception e) {
            return null;
        }
    }

    private static JSONArray parseArrayText(String text) {
        JSONArray arr = tryParseArray(repairModelJson(text));
        if (arr != null) {
            return arr;
        }
        return tryParseArray(text);
    }

    /**
     * 修复两类常见非法 JSON：字符串内非法转义的反斜杠、字符串内裸换行/制表符。
     */
    static String repairModelJson(String text) {
        if (text == null) {
            return null;
        }
        StringBuilder out = new StringBuilder(text.length() + 32);
        boolean inString = false;
        for (int i = 0; i < text.length(); i++) {
            char ch = text.charAt(i);
            if (!inString) {
                if (ch == '"') {
                    inString = true;
                }
                out.append(ch);
                continue;
            }
            if (ch == '\\') {
                // 合法转义包括引号、反斜杠、斜杠、b/f/n/r/t 与 Unicode 转义；其余反斜杠补成 \\
                if (i + 1 >= text.length()) {
                    out.append('\\');
                    continue;
                }
                char next = text.charAt(i + 1);
                if (next == '"' || next == '\\' || next == '/' || next == 'b' || next == 'f'
                        || next == 'n' || next == 'r' || next == 't') {
                    out.append(ch).append(next);
                    i++;
                } else if (next == 'u' && i + 5 < text.length() && isHex4(text, i + 2)) {
                    out.append(ch).append(next);
                    i++;
                } else {
                    out.append("\\\\");
                }
                continue;
            }
            if (ch == '"') {
                inString = false;
                out.append(ch);
                continue;
            }
            if (ch == '\n') {
                out.append("\\n");
                continue;
            }
            if (ch == '\r') {
                continue;
            }
            if (ch == '\t') {
                out.append("\\t");
                continue;
            }
            out.append(ch);
        }
        return out.toString();
    }

    private static boolean isHex4(String text, int from) {
        for (int i = from; i < from + 4 && i < text.length(); i++) {
            if (Character.digit(text.charAt(i), 16) < 0) {
                return false;
            }
        }
        return true;
    }

    /** 补齐未闭合的字符串与括号（仅用于解析兜底） */
    static String balanceBrackets(String text) {
        int braces = 0;
        int brackets = 0;
        boolean inString = false;
        for (int i = 0; i < text.length(); i++) {
            char ch = text.charAt(i);
            if (ch == '\\' && inString) {
                i++;
                continue;
            }
            if (ch == '"') {
                inString = !inString;
                continue;
            }
            if (inString) {
                continue;
            }
            if (ch == '{') {
                braces++;
            } else if (ch == '}') {
                braces--;
            } else if (ch == '[') {
                brackets++;
            } else if (ch == ']') {
                brackets--;
            }
        }
        StringBuilder sb = new StringBuilder(text);
        if (inString) {
            sb.append('"');
        }
        while (brackets-- > 0) {
            sb.append(']');
        }
        while (braces-- > 0) {
            sb.append('}');
        }
        return sb.toString();
    }

    public static String abbreviate(String text, int maxLen) {
        if (text == null) {
            return "";
        }
        return text.length() <= maxLen ? text : text.substring(0, maxLen) + "…";
    }
}
