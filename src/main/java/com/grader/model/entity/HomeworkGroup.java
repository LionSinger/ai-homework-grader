package com.grader.model.entity;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.GeneratedValue;
import jakarta.persistence.GenerationType;
import jakarta.persistence.Id;
import jakarta.persistence.Lob;
import jakarta.persistence.PrePersist;
import jakarta.persistence.PreUpdate;
import jakarta.persistence.Table;
import lombok.Data;

import java.time.LocalDateTime;

/**
 * 作业组：按“每份页数”把连续答卷页分组后的一份作业（作业1、作业2…）。
 */
@Data
@Entity
@Table(name = "homework_group")
public class HomeworkGroup {

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    private Long taskId;

    /** 作业序号：从 1 开始，展示为“作业1” */
    private int seqNo;

    /** 本组起始答卷页号（全局页序，从 1 开始） */
    private int startPageNo;

    /** 本组结束答卷页号（含） */
    private int endPageNo;

    private int pageCount;

    /** PENDING/GRADING/GRADED/FAILED */
    private String status = "PENDING";

    @Column(length = 2000)
    private String errorMessage;

    private int attempts;

    private Double totalScore;

    private Double maxScore;

    private int correctCount;

    private int partialCount;

    private int wrongCount;

    private int unansweredCount;

    /** 标注图路径列表（JSON 数组，按页顺序） */
    @Lob
    private String annotatedImages;

    /** 本份作业批改耗时（毫秒，含模型调用与重试） */
    private Long elapsedMs;

    /** 本份作业模型调用输入 token 合计 */
    private Long inputTokens;

    /** 本份作业模型调用输出 token 合计 */
    private Long outputTokens;

    /** 本份作业模型调用 token 合计 */
    private Long totalTokens;

    /** 本份作业模型调用估算费用（元） */
    private Double tokenCost;

    /** 本份作业模型调用次数 */
    private Integer modelCallCount;

    private LocalDateTime gradedAt;

    private LocalDateTime createdAt;

    private LocalDateTime updatedAt;

    @PrePersist
    public void onCreate() {
        LocalDateTime now = LocalDateTime.now();
        if (createdAt == null) {
            createdAt = now;
        }
        updatedAt = now;
    }

    @PreUpdate
    public void onUpdate() {
        updatedAt = LocalDateTime.now();
    }
}
