package com.grader.model.dto;

import lombok.Data;

/**
 * 创建任务请求。
 */
@Data
public class CreateTaskRequest {

    private String name;

    private Integer perPaperPages;
}
