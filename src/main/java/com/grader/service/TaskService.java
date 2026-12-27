package com.grader.service;

import com.grader.common.BizException;
import com.grader.file.FileStorageService;
import com.grader.model.Statuses;
import com.grader.model.entity.GradingTask;
import com.grader.repository.ExportPackageRepository;
import com.grader.repository.GradingTaskRepository;
import com.grader.repository.HomeworkGroupRepository;
import com.grader.repository.QuestionResultRepository;
import com.grader.repository.TaskFileRepository;
import com.grader.repository.TaskPageRepository;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.apache.commons.lang3.StringUtils;
import org.springframework.stereotype.Service;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * 任务生命周期管理：创建、删除。
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class TaskService {

    private static final int MAX_PER_PAPER_PAGES = 50;

    private final GradingTaskRepository taskRepository;
    private final TaskFileRepository fileRepository;
    private final TaskPageRepository pageRepository;
    private final HomeworkGroupRepository groupRepository;
    private final QuestionResultRepository questionResultRepository;
    private final ExportPackageRepository exportPackageRepository;
    private final FileStorageService storage;

    public Map<String, Object> create(String name, Integer perPaperPages) {
        if (perPaperPages == null || perPaperPages < 1) {
            throw new BizException("请设置正确的每份页数（正整数）");
        }
        if (perPaperPages > MAX_PER_PAPER_PAGES) {
            throw new BizException("每份页数不能超过 " + MAX_PER_PAPER_PAGES);
        }
        GradingTask task = new GradingTask();
        task.setName(StringUtils.isBlank(name) ? "未命名批改任务" : name.trim());
        task.setPerPaperPages(perPaperPages);
        task.setAnswerType(Statuses.ANSWER_TYPE_SAME_PAPER);
        task.setStatus(Statuses.TASK_CREATED);
        task.setPaperStatus(Statuses.PAPER_NONE);
        taskRepository.save(task);
        log.info("[任务] 创建：id={}, name={}, perPaperPages={}", task.getId(), task.getName(), perPaperPages);
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("id", task.getId());
        out.put("name", task.getName());
        out.put("perPaperPages", task.getPerPaperPages());
        out.put("status", task.getStatus());
        return out;
    }

    @org.springframework.transaction.annotation.Transactional
    public void delete(Long taskId) {
        GradingTask task = taskRepository.findById(taskId)
                .orElseThrow(() -> new BizException("任务不存在：" + taskId));
        if (Statuses.TASK_GRADING.equals(task.getStatus())) {
            throw new BizException("任务正在批改中，暂不能删除");
        }
        questionResultRepository.deleteByTaskId(taskId);
        groupRepository.deleteByTaskId(taskId);
        exportPackageRepository.deleteByTaskId(taskId);
        pageRepository.deleteByTaskId(taskId);
        fileRepository.deleteByTaskId(taskId);
        taskRepository.deleteById(taskId);
        storage.deleteTaskFiles(taskId);
        log.info("[任务] 删除：id={}", taskId);
    }

    /** 修改任务基本信息（名称、每份页数；仅在未开始批改时允许改每份页数） */
    public GradingTask update(Long taskId, String name, Integer perPaperPages) {
        GradingTask task = taskRepository.findById(taskId)
                .orElseThrow(() -> new BizException("任务不存在：" + taskId));
        if (Statuses.TASK_GRADING.equals(task.getStatus())) {
            throw new BizException("任务正在批改中，暂不能修改");
        }
        if (StringUtils.isNotBlank(name)) {
            task.setName(name.trim());
        }
        if (perPaperPages != null) {
            if (perPaperPages < 1 || perPaperPages > MAX_PER_PAPER_PAGES) {
                throw new BizException("每份页数取值范围 1～" + MAX_PER_PAPER_PAGES);
            }
            task.setPerPaperPages(perPaperPages);
        }
        return taskRepository.save(task);
    }
}
