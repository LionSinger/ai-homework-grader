package com.grader.model.dto;

import lombok.Data;

import java.util.List;

/**
 * 人工复核请求：按题修改批改结果。
 */
@Data
public class ReviewRequest {

    private List<ReviewItem> questions;

    @Data
    public static class ReviewItem {

        private Long id;

        private String studentAnswer;

        /** 正确 / 部分正确 / 错误 / 未作答 */
        private String verdict;

        private Double answerScore;

        private String errorAnalysis;

        private String answerAnalysis;

        private String standardAnswer;
    }
}
