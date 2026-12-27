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
 * 统一拆页后的有序页记录（原卷页 / 答卷页）。
 */
@Data
@Entity
@Table(name = "task_page")
public class TaskPage {

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    private Long taskId;

    /** PAPER 原卷页 / ANSWER 答卷页 */
    private String role;

    /** 同角色内顺序号，从 1 开始 */
    private int pageNo;

    /** 相对数据根目录的页图路径 */
    private String storagePath;

    private String originalName;

    private int width;

    private int height;

    private LocalDateTime createdAt;

    @PrePersist
    public void onCreate() {
        if (createdAt == null) {
            createdAt = LocalDateTime.now();
        }
    }
}
