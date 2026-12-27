package com.grader.common;

/**
 * 流程被用户主动终止（非异常失败）。
 */
public class FlowCancelledException extends RuntimeException {

    public FlowCancelledException(String message) {
        super(message);
    }
}
