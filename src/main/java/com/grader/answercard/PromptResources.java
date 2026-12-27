package com.grader.answercard;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;

/**
 * 读取内置提示词资源。
 */
public final class PromptResources {

    public static final String ANSWER_CARD_DETECT = load("answer_card_detect.txt");
    public static final String ANSWER_CARD_CHOICE_EXTRACT = load("answer_card_choice_extract.txt");
    public static final String ANSWER_CARD_STRUCTURE = load("answer_card_structure.txt");

    private PromptResources() {
    }

    private static String load(String name) {
        String path = "/prompts/" + name;
        try (InputStream in = PromptResources.class.getResourceAsStream(path)) {
            if (in == null) {
                throw new IllegalStateException("缺少内置提示词资源: " + path);
            }
            return new String(in.readAllBytes(), StandardCharsets.UTF_8).trim();
        } catch (IOException e) {
            throw new IllegalStateException("读取提示词资源失败: " + path, e);
        }
    }
}
