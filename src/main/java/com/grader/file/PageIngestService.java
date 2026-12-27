package com.grader.file;

import com.grader.common.BizException;
import com.grader.config.GraderProperties;
import com.grader.model.Statuses;
import com.grader.model.entity.GradingTask;
import com.grader.model.entity.TaskFile;
import com.grader.model.entity.TaskPage;
import com.grader.orientation.OrientationService;
import com.grader.repository.ExportPackageRepository;
import com.grader.repository.GradingTaskRepository;
import com.grader.repository.HomeworkGroupRepository;
import com.grader.repository.QuestionResultRepository;
import com.grader.repository.TaskFileRepository;
import com.grader.repository.TaskPageRepository;
import com.grader.service.FlowCancelService;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.apache.commons.compress.archivers.zip.ZipArchiveEntry;
import org.apache.commons.compress.archivers.zip.ZipFile;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.multipart.MultipartFile;

import javax.imageio.ImageIO;
import java.awt.image.BufferedImage;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.Enumeration;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * 上传文件拆页：多图 / zip 包 / PDF → 统一有序页记录。
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class PageIngestService {

    private static final Set<String> IMAGE_EXTS = Set.of("jpg", "jpeg", "png", "bmp", "gif", "webp");

    /** 单任务答卷总页数保护上限 */
    private static final int MAX_TOTAL_ANSWER_PAGES = 1000;

    private static final float PDF_RENDER_DPI = 200f;

    private final FileStorageService storage;
    private final TaskFileRepository fileRepository;
    private final TaskPageRepository pageRepository;
    private final HomeworkGroupRepository groupRepository;
    private final QuestionResultRepository questionResultRepository;
    private final ExportPackageRepository exportPackageRepository;
    private final GradingTaskRepository taskRepository;
    private final GraderProperties properties;
    private final OrientationService orientationService;
    private final FlowCancelService flowCancelService;

    private final PdfPageSplitter pdfPageSplitter = new PdfPageSplitter();

    /**
     * 上传试卷原卷（图片/zip/PDF，可选）。会替换已有原卷页并清空之前的原卷分析结果。
     *
     * @return 原卷页数
     */
    @Transactional
    public int ingestPaper(Long taskId, List<MultipartFile> files) {
        GradingTask task = requireTask(taskId);
        if (files == null || files.isEmpty()) {
            throw new BizException("请选择要上传的试卷原卷文件");
        }
        if (Statuses.TASK_GRADING.equals(task.getStatus())) {
            throw new BizException("任务正在批改中，暂不允许替换试卷原卷");
        }
        FlowCancelService.CancelToken cancelToken = flowCancelService.register(
                FlowCancelService.FlowType.ORIENTATION, taskId, "paper-" + System.nanoTime());
        try {
            clearRole(taskId, Statuses.ROLE_PAPER);
            // 原卷变化后旧批改结果基于旧原卷，统一清空并回到待批改状态
            clearGroups(taskId);
            int maxPages = properties.getPaper().getMaxPages();
            int pageNo = 0;
            for (MultipartFile file : files) {
                if (pageNo >= maxPages) {
                    log.warn("[原卷上传] 超过 {} 页上限，忽略后续文件: {}", maxPages, file.getOriginalFilename());
                    break;
                }
                pageNo = ingestOne(taskId, Statuses.ROLE_PAPER, file, pageNo, maxPages - pageNo, cancelToken);
            }
            task.setPaperStatus(Statuses.PAPER_NONE);
            task.setPaperAnalysisJson(null);
            task.setPaperError(null);
            task.setStatus(Statuses.TASK_CREATED);
            taskRepository.save(task);
            log.info("[原卷上传] taskId={}, 页数={}", taskId, pageNo);
            return pageNo;
        } finally {
            flowCancelService.unregister(cancelToken);
        }
    }

    /**
     * 上传答卷（多图/zip/PDF）。默认替换已有答卷页，并按新页重新分组（需重新开始批改）。
     *
     * @param append     true 表示追加到已有页之后；false 表示替换已有答卷页
     * @param answerType 作答类型：1 原卷（非答题卡模式）/ 2 答题卡（答题卡模式）；为空时保留任务当前值
     * @return 上传后的答卷总页数
     */
    @Transactional
    public int ingestAnswers(Long taskId, List<MultipartFile> files, boolean append, Integer answerType) {
        GradingTask task = requireTask(taskId);
        if (files == null || files.isEmpty()) {
            throw new BizException("请选择要上传的答卷文件");
        }
        if (Statuses.TASK_GRADING.equals(task.getStatus())) {
            throw new BizException("任务正在批改中，暂不允许上传答卷");
        }
        if (answerType != null && answerType != Statuses.ANSWER_TYPE_SAME_PAPER
                && answerType != Statuses.ANSWER_TYPE_ANSWER_SHEET) {
            throw new BizException("作答类型不合法：" + answerType + "（原卷=1，答题卡=2）");
        }
        if (answerType != null) {
            task.setAnswerType(answerType);
        } else if (task.getAnswerType() == null) {
            task.setAnswerType(Statuses.ANSWER_TYPE_SAME_PAPER);
        }
        // 答卷变化后原分组结果失效
        FlowCancelService.CancelToken cancelToken = flowCancelService.register(
                FlowCancelService.FlowType.ORIENTATION, taskId, "answer-" + System.nanoTime());
        try {
            clearGroups(taskId);
            int pageNo;
            if (append) {
                pageNo = (int) pageRepository.countByTaskIdAndRole(taskId, Statuses.ROLE_ANSWER);
            } else {
                clearRole(taskId, Statuses.ROLE_ANSWER);
                pageNo = 0;
            }
            int maxPagesPerFile = properties.getUpload().getMaxPdfPages();
            for (MultipartFile file : files) {
                int remaining = Math.min(maxPagesPerFile, MAX_TOTAL_ANSWER_PAGES - pageNo);
                if (remaining <= 0) {
                    throw new BizException("答卷总页数超过上限（" + MAX_TOTAL_ANSWER_PAGES + " 页）");
                }
                pageNo = ingestOne(taskId, Statuses.ROLE_ANSWER, file, pageNo, remaining, cancelToken);
            }
            task.setStatus(Statuses.TASK_CREATED);
            taskRepository.save(task);
            log.info("[答卷上传] taskId={}, 页数={}, append={}", taskId, pageNo, append);
            return pageNo;
        } finally {
            flowCancelService.unregister(cancelToken);
        }
    }

    /**
     * 终止正在进行的拆页后方向调整：剩余未判定页面保持原方向继续完成上传。
     *
     * @return cancelled=是否命中正在运行的流程，count=被标记的运行实例数
     */
    public Map<String, Object> cancelOrientation(Long taskId) {
        requireTask(taskId);
        int count = flowCancelService.cancel(FlowCancelService.FlowType.ORIENTATION, taskId, false);
        log.info("[方向纠正] 用户终止方向调整：taskId={}, 命中运行实例={}", taskId, count);
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("cancelled", count > 0);
        out.put("count", count);
        return out;
    }

    // ------------------------------------------------------------------ 内部实现

    private int ingestOne(Long taskId, String role, MultipartFile file, int startPageNo, int maxPages,
                          FlowCancelService.CancelToken cancelToken) {
        if (file == null || file.isEmpty()) {
            return startPageNo;
        }
        String originalName = FileStorageService.sanitizeFileName(file.getOriginalFilename());
        String ext = FileStorageService.extension(originalName);
        Path savedRaw;
        try {
            savedRaw = storage.saveUpload(taskId, role, originalName, file);
        } catch (BizException e) {
            throw e;
        }
        String fileType;
        if (IMAGE_EXTS.contains(ext)) {
            fileType = Statuses.FILE_IMAGE;
        } else if ("zip".equals(ext)) {
            fileType = Statuses.FILE_ZIP;
        } else if ("pdf".equals(ext)) {
            fileType = Statuses.FILE_PDF;
        } else {
            throw new BizException("不支持的文件类型：" + originalName
                    + "（支持 jpg/jpeg/png/bmp/gif/webp、zip、pdf）");
        }
        TaskFile taskFile = new TaskFile();
        taskFile.setTaskId(taskId);
        taskFile.setRole(role);
        taskFile.setOriginalName(originalName);
        taskFile.setFileType(fileType);
        taskFile.setStoragePath(storage.toRelative(savedRaw));
        taskFile.setSizeBytes(file.getSize());
        fileRepository.save(taskFile);

        List<ExtractedPage> pages = extractPages(savedRaw, fileType, originalName, maxPages);
        if (pages.isEmpty()) {
            throw new BizException("文件中未找到可用的图片页：" + originalName);
        }
        if (Statuses.FILE_ZIP.equals(fileType) || Statuses.FILE_PDF.equals(fileType)) {
            pages = correctOrientation(pages, originalName, cancelToken);
        }
        int pageNo = startPageNo;
        for (ExtractedPage page : pages) {
            pageNo++;
            Path target = storage.pageFile(taskId, role, pageNo, page.extension());
            try {
                Files.write(target, page.bytes());
            } catch (IOException e) {
                throw new BizException("保存拆页文件失败：" + originalName, e);
            }
            TaskPage taskPage = new TaskPage();
            taskPage.setTaskId(taskId);
            taskPage.setRole(role);
            taskPage.setPageNo(pageNo);
            taskPage.setStoragePath(storage.toRelative(target));
            taskPage.setOriginalName(page.originalName());
            taskPage.setWidth(page.width());
            taskPage.setHeight(page.height());
            pageRepository.save(taskPage);
        }
        return pageNo;
    }

    private List<ExtractedPage> extractPages(Path rawFile, String fileType, String originalName, int maxPages) {
        switch (fileType) {
            case Statuses.FILE_IMAGE -> {
                byte[] bytes = readAllBytes(rawFile);
                return List.of(normalizeImage(bytes, originalName));
            }
            case Statuses.FILE_ZIP -> {
                return extractZipPages(rawFile, maxPages);
            }
            case Statuses.FILE_PDF -> {
                return extractPdfPages(rawFile, originalName, maxPages);
            }
            default -> throw new BizException("不支持的文件类型：" + originalName);
        }
    }

    /**
     * 拆页后的整批方向纠正：逐页模型判定 + 整批“找规律”纠偏，按决策角度旋转页面像素。
     *
     * <p>仅对 zip 包与 PDF 拆出的页生效；失败不阻断，异常页面保持原图。</p>
     */
    private List<ExtractedPage> correctOrientation(List<ExtractedPage> pages, String originalName,
                                                   FlowCancelService.CancelToken cancelToken) {
        try {
            List<byte[]> images = new ArrayList<>(pages.size());
            for (ExtractedPage page : pages) {
                images.add(page.bytes());
            }
            int[] rotations = orientationService.decideRotations(images,
                    () -> flowCancelService.isCancelled(cancelToken));
            if (flowCancelService.isCancelled(cancelToken)) {
                log.info("[方向纠正] {}：用户终止方向调整，页面保持原方向（共 {} 页）",
                        originalName, pages.size());
                return pages;
            }
            List<ExtractedPage> out = new ArrayList<>(pages.size());
            int rotatedCount = 0;
            for (int i = 0; i < pages.size(); i++) {
                if (flowCancelService.isCancelled(cancelToken)) {
                    log.info("[方向纠正] {}：旋转阶段被终止，已处理 {}/{} 页，剩余页面保持原方向",
                            originalName, i, pages.size());
                    out.addAll(pages.subList(i, pages.size()));
                    break;
                }
                ExtractedPage page = pages.get(i);
                int angle = i < rotations.length ? rotations[i] : 0;
                if (angle == 0) {
                    out.add(page);
                    continue;
                }
                try {
                    ImageNormalizeUtil.NormalizedImage rotated = ImageNormalizeUtil.rotateClockwise(page.bytes(), angle);
                    out.add(new ExtractedPage(rotated.bytes(), rotated.extension(), page.originalName(),
                            rotated.width(), rotated.height()));
                    rotatedCount++;
                } catch (Exception e) {
                    log.warn("[方向纠正] 页面旋转失败，保持原图：{} 第{}页 角度={}°，原因={}",
                            originalName, i + 1, angle, e.getMessage());
                    out.add(page);
                }
            }
            if (rotatedCount > 0) {
                log.info("[方向纠正] {}：拆页 {} 页，已旋转纠正 {} 页", originalName, pages.size(), rotatedCount);
            }
            return out;
        } catch (Exception e) {
            log.warn("[方向纠正] 整批方向纠正失败，保持原图：{}，原因={}", originalName, e.getMessage());
            return pages;
        }
    }

    private ExtractedPage normalizeImage(byte[] bytes, String name) {
        try {
            ImageNormalizeUtil.NormalizedImage image = ImageNormalizeUtil.normalize(bytes, true);
            return new ExtractedPage(image.bytes(), image.extension(), name, image.width(), image.height());
        } catch (IllegalArgumentException e) {
            throw new BizException("图片处理失败（" + name + "）：" + e.getMessage(), e);
        }
    }

    private List<ExtractedPage> extractPdfPages(Path pdfFile, String originalName, int maxPages) {
        byte[] pdfBytes = readAllBytes(pdfFile);
        List<ExtractedPage> pages = new ArrayList<>();
        try {
            pdfPageSplitter.split(pdfBytes, PDF_RENDER_DPI, maxPages, (pageNo, pngBytes) -> {
                BufferedImage img = ImageIO.read(new ByteArrayInputStream(pngBytes));
                int w = img == null ? 0 : img.getWidth();
                int h = img == null ? 0 : img.getHeight();
                pages.add(new ExtractedPage(pngBytes, "png", originalName + "#第" + pageNo + "页", w, h));
            });
        } catch (IOException e) {
            throw new BizException("PDF 处理失败（" + originalName + "）：" + e.getMessage(), e);
        }
        return pages;
    }

    private List<ExtractedPage> extractZipPages(Path zipFile, int maxPages) {
        List<ZipEntryData> entries;
        try {
            entries = readZipEntries(zipFile, "UTF-8");
        } catch (Exception utf8Error) {
            try {
                entries = readZipEntries(zipFile, "GBK");
            } catch (Exception gbkError) {
                throw new BizException("压缩包解析失败：" + gbkError.getMessage(), gbkError);
            }
        }
        entries.sort(Comparator.comparing(ZipEntryData::name, NaturalOrderComparator.INSTANCE));
        List<ExtractedPage> pages = new ArrayList<>();
        for (ZipEntryData entry : entries) {
            if (pages.size() >= maxPages) {
                log.warn("[zip 拆页] 超过页数上限 {}，已截断", maxPages);
                break;
            }
            try {
                pages.add(normalizeImage(entry.bytes(), entry.name()));
            } catch (BizException e) {
                log.warn("[zip 拆页] 跳过无法处理的图片 {}: {}", entry.name(), e.getMessage());
            }
        }
        return pages;
    }

    private List<ZipEntryData> readZipEntries(Path zipPath, String charset) throws IOException {
        List<ZipEntryData> result = new ArrayList<>();
        try (ZipFile zipFile = new ZipFile(zipPath.toFile(), charset)) {
            Enumeration<ZipArchiveEntry> entries = zipFile.getEntries();
            while (entries.hasMoreElements()) {
                ZipArchiveEntry entry = entries.nextElement();
                if (entry.isDirectory()) {
                    continue;
                }
                String name = entry.getName();
                if (name == null || name.contains("\uFFFD")) {
                    throw new IOException("压缩包文件名编码不匹配");
                }
                if (name.startsWith("__MACOSX/") || name.contains("/__MACOSX/")) {
                    continue;
                }
                String baseName = name.substring(name.lastIndexOf('/') + 1);
                if (baseName.startsWith(".")) {
                    continue;
                }
                String ext = FileStorageService.extension(baseName);
                if (!IMAGE_EXTS.contains(ext)) {
                    continue;
                }
                byte[] bytes;
                try (InputStream is = zipFile.getInputStream(entry)) {
                    bytes = is.readAllBytes();
                }
                result.add(new ZipEntryData(name, bytes));
            }
        }
        return result;
    }

    private byte[] readAllBytes(Path path) {
        try {
            return Files.readAllBytes(path);
        } catch (IOException e) {
            throw new BizException("读取文件失败：" + path.getFileName(), e);
        }
    }

    private void clearRole(Long taskId, String role) {
        pageRepository.deleteByTaskIdAndRole(taskId, role);
        fileRepository.deleteByTaskIdAndRole(taskId, role);
        storage.deleteTaskRoleDir(taskId, role);
    }

    /** 清空任务已有的作业组、批改结果与导出包（答卷/原卷变化后由用户重新开始） */
    public void clearGroups(Long taskId) {
        questionResultRepository.deleteByTaskId(taskId);
        groupRepository.deleteByTaskId(taskId);
        exportPackageRepository.deleteByTaskId(taskId);
        storage.deleteRecursively(storage.taskDir(taskId).resolve("groups"));
        storage.deleteRecursively(storage.taskDir(taskId).resolve("exports"));
    }

    private GradingTask requireTask(Long taskId) {
        return taskRepository.findById(taskId)
                .orElseThrow(() -> new BizException("任务不存在：" + taskId));
    }

    private record ExtractedPage(byte[] bytes, String extension, String originalName, int width, int height) {
    }

    private record ZipEntryData(String name, byte[] bytes) {
    }
}
