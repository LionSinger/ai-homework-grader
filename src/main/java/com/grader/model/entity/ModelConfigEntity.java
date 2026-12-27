package com.grader.model.entity;

import jakarta.persistence.Entity;
import jakarta.persistence.Id;
import jakarta.persistence.PrePersist;
import jakarta.persistence.PreUpdate;
import jakarta.persistence.Table;
import lombok.Data;

import java.time.LocalDateTime;

/**
 * 模型配置（页面可改，持久化到本地 H2，覆盖 application.yml 默认值）。
 * 固定单行记录，id=1。
 */
@Data
@Entity
@Table(name = "model_config")
public class ModelConfigEntity {

    @Id
    private Long id = 1L;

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

    private LocalDateTime updatedAt;

    @PrePersist
    @PreUpdate
    public void touch() {
        updatedAt = LocalDateTime.now();
    }
}
