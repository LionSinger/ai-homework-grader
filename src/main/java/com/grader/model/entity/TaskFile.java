package com.grader.model.entity;

import jakarta.persistence.Entity;
import jakarta.persistence.GeneratedValue;
import jakarta.persistence.GenerationType;
import jakarta.persistence.Id;
import jakarta.persistence.PrePersist;
import jakarta.persistence.Table;
import lombok.Data;

import java.time.LocalDateTime;

/**
 * 上传的原始文件记录（原卷或答卷）。
 */
@Data
@Entity
@Table(name = "task_file")
public class TaskFile {

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    private Long taskId;

    /** PAPER 原卷 / ANSWER 答卷 */
    private String role;

    private String originalName;

    /** IMAGE / ZIP / PDF */
    private String fileType;

    /** 相对数据根目录的存储路径 */
    private String storagePath;

    private long sizeBytes;

    private LocalDateTime createdAt;

    @PrePersist
    public void onCreate() {
        if (createdAt == null) {
            createdAt = LocalDateTime.now();
        }
    }
}
