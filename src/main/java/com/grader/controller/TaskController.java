package com.grader.controller;

import com.grader.common.ApiResult;
import com.grader.common.BizException;
import com.grader.export.ExportService;
import com.grader.file.FileStorageService;
import com.grader.file.PageIngestService;
import com.grader.grading.GradingService;
import com.grader.model.Statuses;
import com.grader.model.dto.CreateTaskRequest;
import com.grader.model.entity.GradingTask;
import com.grader.model.entity.TaskPage;
import com.grader.paper.PaperAnalysisService;
import com.grader.repository.TaskPageRepository;
import com.grader.service.TaskService;
import lombok.RequiredArgsConstructor;
import org.springframework.core.io.FileSystemResource;
import org.springframework.core.io.Resource;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.multipart.MultipartFile;

import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 任务接口：创建、上传原卷/答卷、开始批改、导出下载。
 */
@RestController
@RequestMapping("/api/tasks")
@RequiredArgsConstructor
public class TaskController {

    private final TaskService taskService;
    private final GradingService gradingService;
    private final PageIngestService pageIngestService;
    private final PaperAnalysisService paperAnalysisService;
    private final ExportService exportService;
    private final TaskPageRepository pageRepository;
    private final FileStorageService storage;

    @PostMapping
    public ApiResult<Map<String, Object>> create(@RequestBody CreateTaskRequest request) {
        return ApiResult.ok(taskService.create(request.getName(), request.getPerPaperPages()));
    }

    @GetMapping
    public ApiResult<List<Map<String, Object>>> list(@RequestParam(required = false) String keyword) {
        return ApiResult.ok(gradingService.listTasks(keyword));
    }

    @GetMapping("/{id}")
    public ApiResult<Map<String, Object>> detail(@PathVariable Long id) {
        return ApiResult.ok(gradingService.taskDetail(id));
    }

    @PutMapping("/{id}")
    public ApiResult<Map<String, Object>> update(@PathVariable Long id, @RequestBody CreateTaskRequest request) {
        GradingTask task = taskService.update(id, request.getName(), request.getPerPaperPages());
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("id", task.getId());
        out.put("name", task.getName());
        out.put("perPaperPages", task.getPerPaperPages());
        return ApiResult.ok(out);
    }

    @DeleteMapping("/{id}")
    public ApiResult<Void> delete(@PathVariable Long id) {
        taskService.delete(id);
        return ApiResult.ok();
    }

    /**
     * 上传试卷原卷（可选，图片/zip/PDF），上传后自动触发异步原卷分析。
     */
    @PostMapping("/{id}/paper")
    public ApiResult<Map<String, Object>> uploadPaper(@PathVariable Long id,
                                                      @RequestParam("files") List<MultipartFile> files) {
        int pageCount = pageIngestService.ingestPaper(id, files);
        paperAnalysisService.triggerAnalysis(id);
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("paperPageCount", pageCount);
        out.put("paperStatus", Statuses.PAPER_ANALYZING);
        return ApiResult.ok(out);
    }

    @GetMapping("/{id}/paper")
    public ApiResult<Map<String, Object>> paperStatus(@PathVariable Long id) {
        Map<String, Object> summary = paperAnalysisService.summary(id);
        List<Map<String, Object>> pages = new ArrayList<>();
        for (TaskPage p : pageRepository.findByTaskIdAndRoleOrderByPageNoAsc(id, Statuses.ROLE_PAPER)) {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("pageNo", p.getPageNo());
            m.put("imageUrl", GradingService.fileUrl(p.getStoragePath()));
            pages.add(m);
        }
        summary.put("pages", pages);
        return ApiResult.ok(summary);
    }

    @PostMapping("/{id}/paper/retry")
    public ApiResult<Void> retryPaperAnalysis(@PathVariable Long id) {
        paperAnalysisService.triggerAnalysis(id);
        return ApiResult.ok();
    }

    /**
     * 终止正在进行的试卷原卷分析。
     */
    @PostMapping("/{id}/paper/cancel")
    public ApiResult<Void> cancelPaperAnalysis(@PathVariable Long id) {
        paperAnalysisService.cancelAnalysis(id);
        return ApiResult.ok();
    }

    /**
     * 终止正在进行的拆页后方向调整（剩余页面保持原方向并继续完成上传）。
     */
    @PostMapping("/{id}/orientation/cancel")
    public ApiResult<Map<String, Object>> cancelOrientation(@PathVariable Long id) {
        return ApiResult.ok(pageIngestService.cancelOrientation(id));
    }

    /**
     * 上传答卷（多图 / zip / PDF）；append=false 时替换已有答卷并清空旧分组结果。
     *
     * @param answerType 作答类型：1 原卷（非答题卡模式）/ 2 答题卡（答题卡模式）；为空时保留任务当前值
     */
    @PostMapping("/{id}/answers")
    public ApiResult<Map<String, Object>> uploadAnswers(@PathVariable Long id,
                                                        @RequestParam("files") List<MultipartFile> files,
                                                        @RequestParam(value = "append", defaultValue = "false") boolean append,
                                                        @RequestParam(value = "answerType", required = false) Integer answerType) {
        int pageCount = pageIngestService.ingestAnswers(id, files, append, answerType);
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("answerPageCount", pageCount);
        return ApiResult.ok(out);
    }

    @GetMapping("/{id}/pages")
    public ApiResult<List<Map<String, Object>>> answerPages(@PathVariable Long id) {
        List<Map<String, Object>> out = new ArrayList<>();
        for (TaskPage p : pageRepository.findByTaskIdAndRoleOrderByPageNoAsc(id, Statuses.ROLE_ANSWER)) {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("pageNo", p.getPageNo());
            m.put("width", p.getWidth());
            m.put("height", p.getHeight());
            m.put("originalName", p.getOriginalName());
            m.put("imageUrl", GradingService.fileUrl(p.getStoragePath()));
            out.add(m);
        }
        return ApiResult.ok(out);
    }

    /**
     * 开始分组并批改。
     */
    @PostMapping("/{id}/start")
    public ApiResult<Map<String, Object>> start(@PathVariable Long id) {
        return ApiResult.ok(gradingService.startGrading(id));
    }

    /**
     * 终止正在进行的批改（未开始/进行中的作业组置为已终止，已完成结果保留）。
     */
    @PostMapping("/{id}/grading/cancel")
    public ApiResult<Void> cancelGrading(@PathVariable Long id) {
        gradingService.cancelGrading(id);
        return ApiResult.ok();
    }

    @GetMapping("/{id}/groups")
    public ApiResult<List<Map<String, Object>>> groups(@PathVariable Long id) {
        return ApiResult.ok(gradingService.listGroups(id));
    }

    /**
     * 打包导出 zip（原图 + 标注图 + 批改明细 JSON/Excel）。
     */
    @PostMapping("/{id}/export")
    public ApiResult<Map<String, Object>> export(@PathVariable Long id) {
        return ApiResult.ok(exportService.export(id));
    }

    /**
     * 下载最近一次导出 zip。
     */
    @GetMapping("/{id}/export/download")
    public ResponseEntity<Resource> downloadExport(@PathVariable Long id) {
        var pkg = exportService.latestExport(id);
        if (pkg == null || !Statuses.EXPORT_DONE.equals(pkg.getStatus())) {
            throw new BizException("尚未生成导出包，请先点击导出");
        }
        Path zipPath = storage.resolve(pkg.getZipPath());
        if (!Files.exists(zipPath)) {
            throw new BizException("导出包文件已丢失，请重新导出");
        }
        String encoded = URLEncoder.encode(pkg.getFileName(), StandardCharsets.UTF_8).replace("+", "%20");
        return ResponseEntity.ok()
                .contentType(MediaType.APPLICATION_OCTET_STREAM)
                .header(HttpHeaders.CONTENT_DISPOSITION, "attachment; filename*=UTF-8''" + encoded)
                .body(new FileSystemResource(zipPath));
    }
}
