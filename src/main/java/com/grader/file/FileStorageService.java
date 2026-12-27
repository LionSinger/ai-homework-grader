package com.grader.file;

import com.grader.common.BizException;
import com.grader.config.GraderProperties;
import lombok.extern.slf4j.Slf4j;
import org.apache.commons.lang3.StringUtils;
import org.springframework.stereotype.Service;
import org.springframework.web.multipart.MultipartFile;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.Comparator;
import java.util.UUID;
import java.util.stream.Stream;

/**
 * 本地文件存储：所有文件放在 {@code grader.data-dir} 下，数据库只存相对路径。
 */
@Slf4j
@Service
public class FileStorageService {

    private final Path dataRoot;

    public FileStorageService(GraderProperties properties) {
        this.dataRoot = Paths.get(properties.getDataDir()).toAbsolutePath().normalize();
        try {
            Files.createDirectories(dataRoot);
        } catch (IOException e) {
            throw new IllegalStateException("无法创建数据目录: " + dataRoot, e);
        }
        log.info("[文件存储] 数据根目录: {}", dataRoot);
    }

    public Path dataRoot() {
        return dataRoot;
    }

    /** 把相对路径解析为数据根目录下的绝对路径，并防止路径穿越 */
    public Path resolve(String relativePath) {
        if (StringUtils.isBlank(relativePath)) {
            throw new IllegalArgumentException("路径不能为空");
        }
        Path resolved = dataRoot.resolve(relativePath.replace('\\', '/')).normalize();
        if (!resolved.startsWith(dataRoot)) {
            throw new IllegalArgumentException("非法路径");
        }
        return resolved;
    }

    public String toRelative(Path absolute) {
        return dataRoot.relativize(absolute.toAbsolutePath().normalize()).toString().replace('\\', '/');
    }

    public Path taskDir(Long taskId) {
        return ensureDir(dataRoot.resolve("tasks").resolve(String.valueOf(taskId)));
    }

    public Path saveUpload(Long taskId, String role, String originalName, MultipartFile file) {
        String dirName = "PAPER".equals(role) ? "paper" : "answers";
        Path dir = ensureDir(taskDir(taskId).resolve(dirName).resolve("raw"));
        String safeName = sanitizeFileName(originalName);
        Path target = dir.resolve(UUID.randomUUID().toString().substring(0, 8) + "_" + safeName);
        try {
            file.transferTo(target.toFile());
        } catch (IOException e) {
            throw new BizException("保存上传文件失败: " + originalName, e);
        }
        return target;
    }

    public Path pageFile(Long taskId, String role, int pageNo, String ext) {
        String dirName = "PAPER".equals(role) ? "paper-pages" : "answer-pages";
        Path dir = ensureDir(taskDir(taskId).resolve(dirName));
        return dir.resolve(String.format("page-%04d.%s", pageNo, ext));
    }

    public Path groupDir(Long taskId, int seqNo) {
        return ensureDir(taskDir(taskId).resolve("groups").resolve("group-" + seqNo));
    }

    public Path annotatedFile(Long taskId, int seqNo, int pageNo) {
        return groupDir(taskId, seqNo).resolve(String.format("annotated-%04d.jpg", pageNo));
    }

    public Path exportDir(Long taskId) {
        return ensureDir(taskDir(taskId).resolve("exports"));
    }

    public Path ensureDir(Path dir) {
        try {
            Files.createDirectories(dir);
        } catch (IOException e) {
            throw new IllegalStateException("创建目录失败: " + dir, e);
        }
        return dir;
    }

    /** 删除目录（递归） */
    public void deleteRecursively(Path dir) {
        if (dir == null || !Files.exists(dir)) {
            return;
        }
        try (Stream<Path> walk = Files.walk(dir)) {
            walk.sorted(Comparator.reverseOrder()).forEach(p -> {
                try {
                    Files.deleteIfExists(p);
                } catch (IOException e) {
                    log.warn("[文件存储] 删除失败: {}, 原因: {}", p, e.getMessage());
                }
            });
        } catch (IOException e) {
            log.warn("[文件存储] 遍历删除失败: {}, 原因: {}", dir, e.getMessage());
        }
    }

    public void deleteTaskFiles(Long taskId) {
        deleteRecursively(dataRoot.resolve("tasks").resolve(String.valueOf(taskId)));
    }

    public void deleteTaskRoleDir(Long taskId, String role) {
        String dirName = "PAPER".equals(role) ? "paper-pages" : "answer-pages";
        deleteRecursively(taskDir(taskId).resolve(dirName));
        deleteRecursively(taskDir(taskId).resolve("PAPER".equals(role) ? "paper" : "answers"));
    }

    public static String sanitizeFileName(String name) {
        String base = StringUtils.trimToEmpty(name).replace('\\', '/');
        int slash = base.lastIndexOf('/');
        if (slash >= 0) {
            base = base.substring(slash + 1);
        }
        base = base.replaceAll("[\\\\/:*?\"<>|\\r\\n]", "_");
        if (base.isEmpty()) {
            base = "file";
        }
        if (base.length() > 120) {
            base = base.substring(base.length() - 120);
        }
        return base;
    }

    public static String extension(String name) {
        String base = sanitizeFileName(name);
        int idx = base.lastIndexOf('.');
        if (idx <= 0 || idx >= base.length() - 1) {
            return "";
        }
        return base.substring(idx + 1).toLowerCase();
    }

    public static String timestampForName() {
        return DateTimeFormatter.ofPattern("yyyyMMddHHmmss").format(LocalDateTime.now());
    }
}
