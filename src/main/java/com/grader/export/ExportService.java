package com.grader.export;

import com.alibaba.fastjson2.JSON;
import com.grader.common.BizException;
import com.grader.file.FileStorageService;
import com.grader.model.Statuses;
import com.grader.model.entity.ExportPackage;
import com.grader.model.entity.GradingTask;
import com.grader.model.entity.HomeworkGroup;
import com.grader.model.entity.QuestionResult;
import com.grader.model.entity.TaskPage;
import com.grader.repository.ExportPackageRepository;
import com.grader.repository.GradingTaskRepository;
import com.grader.repository.HomeworkGroupRepository;
import com.grader.repository.QuestionResultRepository;
import com.grader.repository.TaskPageRepository;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.apache.commons.lang3.StringUtils;
import org.apache.poi.ss.usermodel.Row;
import org.apache.poi.ss.usermodel.Sheet;
import org.apache.poi.xssf.usermodel.XSSFWorkbook;
import org.springframework.stereotype.Service;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

/**
 * 导出 zip：按「作业N」分目录，包含原图、标注图、批改明细（JSON + Excel）。
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class ExportService {

    private final GradingTaskRepository taskRepository;
    private final HomeworkGroupRepository groupRepository;
    private final QuestionResultRepository questionResultRepository;
    private final TaskPageRepository pageRepository;
    private final ExportPackageRepository exportPackageRepository;
    private final FileStorageService storage;

    private static final String[] EXCEL_HEADERS = {
            "序号", "题号", "题干", "题型", "标准答案", "学生答案", "判定", "满分", "得分",
            "作答分析", "错因分析", "页码", "是否人工修改"
    };

    /**
     * 生成导出 zip 包（同步生成，完成后返回下载信息）。
     */
    public Map<String, Object> export(Long taskId) {
        GradingTask task = taskRepository.findById(taskId)
                .orElseThrow(() -> new BizException("任务不存在：" + taskId));
        List<HomeworkGroup> groups = groupRepository.findByTaskIdOrderBySeqNoAsc(taskId);
        if (groups.isEmpty()) {
            throw new BizException("请先开始批改后再导出");
        }
        Map<HomeworkGroup, List<QuestionResult>> resultsByGroup = new LinkedHashMap<>();
        for (HomeworkGroup g : groups) {
            List<QuestionResult> questions = questionResultRepository.findByGroupIdOrderBySeqNoAsc(g.getId());
            if (!questions.isEmpty()) {
                resultsByGroup.put(g, questions);
            }
        }
        if (resultsByGroup.isEmpty()) {
            throw new BizException("还没有可导出的批改结果");
        }

        ExportPackage pkg = new ExportPackage();
        pkg.setTaskId(taskId);
        pkg.setStatus(Statuses.EXPORT_GENERATING);
        exportPackageRepository.save(pkg);

        // 清理旧导出文件
        Path exportDir = storage.exportDir(taskId);
        storage.deleteRecursively(exportDir);
        storage.ensureDir(exportDir);

        String safeName = FileStorageService.sanitizeFileName(StringUtils.defaultIfBlank(task.getName(), "批改结果"));
        String fileName = safeName + "-" + FileStorageService.timestampForName() + ".zip";
        Path zipPath = exportDir.resolve(fileName);
        try {
            List<TaskPage> allAnswerPages = pageRepository
                    .findByTaskIdAndRoleOrderByPageNoAsc(taskId, Statuses.ROLE_ANSWER);
            try (ZipOutputStream zos = new ZipOutputStream(Files.newOutputStream(zipPath), StandardCharsets.UTF_8)) {
                for (Map.Entry<HomeworkGroup, List<QuestionResult>> entry : resultsByGroup.entrySet()) {
                    writeGroup(zos, entry.getKey(), entry.getValue(), allAnswerPages);
                }
            }
            ExportPackage done = exportPackageRepository.findById(pkg.getId()).orElse(pkg);
            done.setZipPath(storage.toRelative(zipPath));
            done.setFileName(fileName);
            done.setSizeBytes(Files.size(zipPath));
            done.setStatus(Statuses.EXPORT_DONE);
            done.setError(null);
            exportPackageRepository.save(done);
            log.info("[导出] 完成：taskId={}, 文件={}, 大小={}B, 作业数={}",
                    taskId, fileName, done.getSizeBytes(), resultsByGroup.size());
            return packageInfo(done);
        } catch (Exception e) {
            log.error("[导出] 失败：taskId={}, 原因={}", taskId, e.getMessage(), e);
            ExportPackage failed = exportPackageRepository.findById(pkg.getId()).orElse(pkg);
            failed.setStatus(Statuses.EXPORT_FAILED);
            failed.setError(StringUtils.left(e.getMessage(), 1500));
            exportPackageRepository.save(failed);
            throw new BizException("导出失败：" + e.getMessage(), e);
        }
    }

    private void writeGroup(ZipOutputStream zos, HomeworkGroup group, List<QuestionResult> questions,
                            List<TaskPage> allAnswerPages) throws IOException {
        String base = "作业" + group.getSeqNo() + "/";
        List<TaskPage> groupPages = allAnswerPages.stream()
                .filter(p -> p.getPageNo() >= group.getStartPageNo() && p.getPageNo() <= group.getEndPageNo())
                .sorted(Comparator.comparingInt(TaskPage::getPageNo))
                .toList();
        List<String> annotatedPaths = new ArrayList<>();
        if (StringUtils.isNotBlank(group.getAnnotatedImages())) {
            try {
                annotatedPaths = JSON.parseArray(group.getAnnotatedImages(), String.class);
            } catch (Exception ignored) {
                // 忽略解析失败，按无标注图导出
            }
        }
        for (int i = 0; i < groupPages.size(); i++) {
            TaskPage page = groupPages.get(i);
            Path pagePath = storage.resolve(page.getStoragePath());
            String ext = FileStorageService.extension(pagePath.getFileName().toString());
            addFileEntry(zos, base + "原图/第" + (i + 1) + "页." + ext, pagePath);
            if (i < annotatedPaths.size()) {
                Path annotatedPath = storage.resolve(annotatedPaths.get(i));
                if (Files.exists(annotatedPath)) {
                    addFileEntry(zos, base + "标注图/第" + (i + 1) + "页_标注.jpg", annotatedPath);
                }
            }
        }
        // 批改明细 JSON
        byte[] jsonBytes = buildDetailJson(group, questions).getBytes(StandardCharsets.UTF_8);
        addBytesEntry(zos, base + "批改明细.json", jsonBytes);
        // 批改明细 Excel
        byte[] excelBytes = buildExcel(group, questions);
        addBytesEntry(zos, base + "批改明细.xlsx", excelBytes);
    }

    private String buildDetailJson(HomeworkGroup group, List<QuestionResult> questions) {
        Map<String, Object> root = new LinkedHashMap<>();
        Map<String, Object> groupMeta = new LinkedHashMap<>();
        groupMeta.put("name", "作业" + group.getSeqNo());
        groupMeta.put("seqNo", group.getSeqNo());
        groupMeta.put("pageCount", group.getPageCount());
        groupMeta.put("totalScore", group.getTotalScore());
        groupMeta.put("maxScore", group.getMaxScore());
        groupMeta.put("correctCount", group.getCorrectCount());
        groupMeta.put("partialCount", group.getPartialCount());
        groupMeta.put("wrongCount", group.getWrongCount());
        groupMeta.put("unansweredCount", group.getUnansweredCount());
        groupMeta.put("elapsedMs", group.getElapsedMs());
        groupMeta.put("inputTokens", group.getInputTokens());
        groupMeta.put("outputTokens", group.getOutputTokens());
        groupMeta.put("totalTokens", group.getTotalTokens());
        groupMeta.put("tokenCost", group.getTokenCost());
        groupMeta.put("modelCallCount", group.getModelCallCount());
        root.put("group", groupMeta);
        List<Map<String, Object>> list = new ArrayList<>();
        for (QuestionResult q : questions) {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("seqNo", q.getSeqNo());
            m.put("questionId", q.getQuestionId());
            m.put("questionNo", q.getQuestionNo());
            m.put("questionText", q.getQuestionText());
            m.put("questionType", q.getQuestionType());
            m.put("standardAnswer", q.getStandardAnswer());
            m.put("studentAnswer", q.getStudentAnswer());
            m.put("verdict", q.getVerdict());
            m.put("isCorrect", q.getIsCorrect());
            m.put("questionScore", q.getQuestionScore());
            m.put("answerScore", q.getAnswerScore());
            m.put("answerAnalysis", q.getAnswerAnalysis());
            m.put("errorAnalysis", q.getErrorAnalysis());
            m.put("pageNo", q.getPageNo());
            m.put("qBbox", q.getQBbox());
            m.put("aBbox", q.getABbox());
            m.put("edited", q.isEdited());
            list.add(m);
        }
        root.put("questions", list);
        return JSON.toJSONString(root);
    }

    private byte[] buildExcel(HomeworkGroup group, List<QuestionResult> questions) throws IOException {
        try (XSSFWorkbook workbook = new XSSFWorkbook();
             ByteArrayOutputStream out = new ByteArrayOutputStream()) {
            Sheet sheet = workbook.createSheet("批改明细");
            Row header = sheet.createRow(0);
            for (int i = 0; i < EXCEL_HEADERS.length; i++) {
                header.createCell(i).setCellValue(EXCEL_HEADERS[i]);
            }
            int rowIndex = 1;
            for (QuestionResult q : questions) {
                Row row = sheet.createRow(rowIndex++);
                int c = 0;
                row.createCell(c++).setCellValue(q.getSeqNo());
                row.createCell(c++).setCellValue(StringUtils.defaultString(q.getQuestionNo()));
                row.createCell(c++).setCellValue(StringUtils.defaultString(q.getQuestionText()));
                row.createCell(c++).setCellValue(StringUtils.defaultString(q.getQuestionType()));
                row.createCell(c++).setCellValue(StringUtils.defaultString(q.getStandardAnswer()));
                row.createCell(c++).setCellValue(StringUtils.defaultString(q.getStudentAnswer()));
                row.createCell(c++).setCellValue(StringUtils.defaultString(q.getVerdict()));
                if (q.getQuestionScore() != null) {
                    row.createCell(c++).setCellValue(q.getQuestionScore());
                } else {
                    row.createCell(c++).setCellValue("");
                }
                if (q.getAnswerScore() != null) {
                    row.createCell(c++).setCellValue(q.getAnswerScore());
                } else {
                    row.createCell(c++).setCellValue("");
                }
                row.createCell(c++).setCellValue(StringUtils.defaultString(q.getAnswerAnalysis()));
                row.createCell(c++).setCellValue(StringUtils.defaultString(q.getErrorAnalysis()));
                row.createCell(c++).setCellValue(q.getPageNo() == null ? "" : String.valueOf(q.getPageNo()));
                row.createCell(c).setCellValue(q.isEdited() ? "是" : "否");
            }
            for (int i = 0; i < EXCEL_HEADERS.length; i++) {
                sheet.setColumnWidth(i, 18 * 256);
            }
            workbook.write(out);
            return out.toByteArray();
        }
    }

    private void addFileEntry(ZipOutputStream zos, String entryName, Path file) throws IOException {
        zos.putNextEntry(new ZipEntry(entryName));
        Files.copy(file, zos);
        zos.closeEntry();
    }

    private void addBytesEntry(ZipOutputStream zos, String entryName, byte[] bytes) throws IOException {
        zos.putNextEntry(new ZipEntry(entryName));
        zos.write(bytes);
        zos.closeEntry();
    }

    /** 最近一次导出包信息；无则返回 null */
    public Map<String, Object> latestExportInfo(Long taskId) {
        return exportPackageRepository.findFirstByTaskIdOrderByIdDesc(taskId)
                .map(this::packageInfo)
                .orElse(null);
    }

    /** 最近一次导出包（最新记录） */
    public ExportPackage latestExport(Long taskId) {
        return exportPackageRepository.findFirstByTaskIdOrderByIdDesc(taskId).orElse(null);
    }

    private Map<String, Object> packageInfo(ExportPackage pkg) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("id", pkg.getId());
        m.put("taskId", pkg.getTaskId());
        m.put("fileName", pkg.getFileName());
        m.put("sizeBytes", pkg.getSizeBytes());
        m.put("status", pkg.getStatus());
        m.put("error", pkg.getError());
        m.put("createdAt", pkg.getCreatedAt());
        return m;
    }
}
