package com.conductor;

public record ApiResult<T>(String code, String message, T data, boolean success) {
    public static <T> ApiResult<T> ok(T data) {
        return new ApiResult<>("0", "ok", data, true);
    }

    public static <T> ApiResult<T> fail(String code, String message) {
        return new ApiResult<>(code, message, null, false);
    }
}
