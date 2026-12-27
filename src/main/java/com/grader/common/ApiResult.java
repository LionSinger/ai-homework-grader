package com.grader.common;

/**
 * 统一响应体：code=0 成功，非 0 失败。
 */
public record ApiResult<T>(int code, String message, T data) {

    public static <T> ApiResult<T> ok(T data) {
        return new ApiResult<>(0, "ok", data);
    }

    public static <T> ApiResult<T> ok() {
        return new ApiResult<>(0, "ok", null);
    }

    public static <T> ApiResult<T> fail(String message) {
        return new ApiResult<>(1, message, null);
    }
}
