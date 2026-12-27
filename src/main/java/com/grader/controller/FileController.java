package com.grader.controller;

import com.grader.common.BizException;
import com.grader.file.FileStorageService;
import lombok.RequiredArgsConstructor;
import org.springframework.core.io.FileSystemResource;
import org.springframework.core.io.Resource;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;

/**
 * 本地文件读取：仅允许读取数据目录下 tasks/ 内的文件（原卷页、答卷页、标注图）。
 */
@RestController
@RequestMapping("/api/files")
@RequiredArgsConstructor
public class FileController {

    private static final Map<String, String> CONTENT_TYPES = Map.of(
            "jpg", "image/jpeg",
            "jpeg", "image/jpeg",
            "png", "image/png",
            "gif", "image/gif",
            "webp", "image/webp",
            "bmp", "image/bmp",
            "pdf", "application/pdf"
    );

    private final FileStorageService storage;

    @GetMapping
    public ResponseEntity<Resource> get(@RequestParam("path") String path) {
        Path file = storage.resolve(path);
        String relative = storage.toRelative(file);
        if (!relative.startsWith("tasks/")) {
            throw new BizException("非法文件路径");
        }
        if (!Files.exists(file) || Files.isDirectory(file)) {
            throw new BizException("文件不存在");
        }
        String ext = FileStorageService.extension(file.getFileName().toString());
        MediaType mediaType;
        try {
            mediaType = MediaType.parseMediaType(CONTENT_TYPES.getOrDefault(ext, MediaType.APPLICATION_OCTET_STREAM_VALUE));
        } catch (Exception e) {
            mediaType = MediaType.APPLICATION_OCTET_STREAM;
        }
        return ResponseEntity.ok()
                .contentType(mediaType)
                .header(HttpHeaders.CACHE_CONTROL, "no-store")
                .body(new FileSystemResource(file));
    }
}
