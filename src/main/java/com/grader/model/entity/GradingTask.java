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
 * 批改任务：一次“上传试卷原卷（可选）+ 上传答卷 + 按每份页数分组批改”的操作单元。
 */
@Data
@Entity
@Table(name = "grading_task")
public class GradingTask {

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    private String name;

    /** 每份作业页数 N */
    private int perPaperPages;

    /**
     * 作答类型：1 原卷（学生在原试卷上作答，走非答题卡模式）/ 2 答题卡（走答题卡模式）。
     * 历史数据为空时按 1 处理。
     */
    private Integer answerType = 1;

    /** 任务状态：CREATED/GRADING/GRADED/PARTIAL_SUCCESS/FAILED */
    private String status = "CREATED";

    /** 原卷分析状态：NONE/ANALYZING/DONE/FAILED */
    private String paperStatus = "NONE";

    /** 原卷分析失败原因（仅展示，不阻塞批改） */
    @Column(length = 2000)
    private String paperError;

    /** 试卷结构化分析结果（题目树 + 标准答案 + 批改建议） */
    @Lob
    private String paperAnalysisJson;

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
