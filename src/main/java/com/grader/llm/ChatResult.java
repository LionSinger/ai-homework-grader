package com.grader.llm;

import com.alibaba.fastjson2.JSONObject;
import lombok.Data;

/**
 * 一次多模态模型调用结果。
 */
@Data
public class ChatResult {

    /** 模型正文（已去掉 Markdown 代码块标记） */
    private String content;

    /** 原始 usage 节点（token 统计），可能为空 */
    private JSONObject usage;

    private long elapsedMs;

    /** 模型名（便于日志与排障） */
    private String model;
}
