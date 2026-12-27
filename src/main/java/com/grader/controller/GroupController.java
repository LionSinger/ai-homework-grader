package com.grader.controller;

import com.grader.common.ApiResult;
import com.grader.grading.GradingService;
import com.grader.model.dto.ReviewRequest;
import com.grader.service.ReviewService;
import lombok.RequiredArgsConstructor;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.Map;

/**
 * 作业组接口：详情、人工复核、重试。
 */
@RestController
@RequestMapping("/api/groups")
@RequiredArgsConstructor
public class GroupController {

    private final GradingService gradingService;
    private final ReviewService reviewService;

    @GetMapping("/{id}")
    public ApiResult<Map<String, Object>> detail(@PathVariable Long id) {
        return ApiResult.ok(gradingService.groupDetail(id));
    }

    /**
     * 人工复核：修改学生答案、判定、得分、错因等，修改后自动重绘标注图。
     */
    @PostMapping("/{id}/review")
    public ApiResult<Map<String, Object>> review(@PathVariable Long id, @RequestBody ReviewRequest request) {
        return ApiResult.ok(reviewService.review(id, request));
    }

    @PostMapping("/{id}/retry")
    public ApiResult<Map<String, Object>> retry(@PathVariable Long id) {
        return ApiResult.ok(gradingService.retryGroup(id));
    }
}
