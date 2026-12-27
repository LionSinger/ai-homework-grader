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
 * 逐题批改结果（含坐标与人工复核字段）。
 */
@Data
@Entity
@Table(name = "question_result")
public class QuestionResult {

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    private Long groupId;

    private Long taskId;

    /** 组内展示顺序 */
    private int seqNo;

    /** 题目唯一标识（模型 leafId / 试卷题号） */
    private String questionId;

    /** 落库题号（试卷分析派生 qid，可为空） */
    @Column(length = 100)
    private String persistQid;

    /** 试卷印刷题号 */
    private String questionNo;

    @Lob
    private String questionText;

    /** 题型：choice / fill / essay，或模型给出的题型名称 */
    private String questionType;

    @Lob
    private String standardAnswer;

    @Lob
    private String studentAnswer;

    @Lob
    private String solution;

    @Lob
    private String gradingSuggestion;

    /** 判定：正确/部分正确/错误/未作答 */
    private String verdict;

    /** 1 正确 / 2 半对 / 0 错误（未作答计 0） */
    private int isCorrect;

    /** 本题满分（可为空） */
    private Double questionScore;

    /** 实际得分 */
    private Double answerScore;

    @Lob
    private String answerAnalysis;

    @Column(length = 2000)
    private String errorAnalysis;

    /** 作答所在页码（组内页码，从 1 开始） */
    private Integer pageNo;

    /** 题目/题号区域坐标 [x1,y1,x2,y2]，归一化 0~1000 */
    private String qBbox;

    /** 学生作答区域坐标 [x1,y1,x2,y2]，归一化 0~1000 */
    private String aBbox;

    /** 人工是否修改过 */
    private boolean edited;

    private LocalDateTime createdAt;

    private LocalDateTime updatedAt;

    /** 显式指定 JSON 属性名，避免 qBbox/aBbox 被序列化为 qbbox/abbox */
    @com.fasterxml.jackson.annotation.JsonProperty("qBbox")
    public String getQBbox() {
        return qBbox;
    }

    @com.fasterxml.jackson.annotation.JsonProperty("aBbox")
    public String getABbox() {
        return aBbox;
    }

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
