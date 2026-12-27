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
 * 导出 zip 包记录。
 */
@Data
@Entity
@Table(name = "export_package")
public class ExportPackage {

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    private Long taskId;

    /** 相对数据根目录的 zip 路径 */
    private String zipPath;

    /** 展示文件名 */
    private String fileName;

    private long sizeBytes;

    /** GENERATING/DONE/FAILED */
    private String status;

    private String error;

    private LocalDateTime createdAt;

    @PrePersist
    public void onCreate() {
        if (createdAt == null) {
            createdAt = LocalDateTime.now();
        }
    }
}
