package com.grader.model.dto;

import lombok.Data;

/**
 * 模型配置保存请求（apiKey 留空表示保持原值不变）。
 */
@Data
public class ModelSettingsRequest {

    /** DASHSCOPE 或 OPENAI */
    private String protocol;

    private String baseUrl;

    private String apiKey;

    private String model;

    private String locationModel;

    private Double temperature;

    private Integer maxTokens;

    private Boolean thinking;

    /** 输入 token 单价（元/百万 tokens） */
    private Double inputPricePerMillion;

    /** 输出 token 单价（元/百万 tokens） */
    private Double outputPricePerMillion;
}
