package com.conductor;

import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.http.HttpStatus;
import org.springframework.http.converter.HttpMessageNotReadableException;
import org.springframework.web.bind.MissingServletRequestParameterException;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;

import java.io.IOException;
import java.nio.charset.StandardCharsets;

@RestControllerAdvice
public class GlobalErrors {

    public static class UnauthorizedException extends RuntimeException {
        public UnauthorizedException() {
            super("登录已失效，请重新登录");
        }
    }

    public static class ForbiddenException extends RuntimeException {
        public ForbiddenException() {
            super("权限不足");
        }
    }

    public static class BizException extends RuntimeException {
        private final HttpStatus status;
        private final String code;

        public BizException(String message) {
            this(HttpStatus.BAD_REQUEST, "A000400", message);
        }

        public BizException(HttpStatus status, String code, String message) {
            super(message);
            this.status = status;
            this.code = code;
        }

        public HttpStatus status() {
            return status;
        }

        public String code() {
            return code;
        }
    }

    private final ObjectMapper mapper;

    public GlobalErrors(ObjectMapper mapper) {
        this.mapper = mapper;
    }

    @ExceptionHandler(UnauthorizedException.class)
    public void unauthorized(UnauthorizedException ex, HttpServletResponse response) throws IOException {
        writeJson(response, HttpStatus.UNAUTHORIZED.value(), ApiResult.fail("A000401", ex.getMessage()));
    }

    @ExceptionHandler(ForbiddenException.class)
    public void forbidden(ForbiddenException ex, HttpServletResponse response) throws IOException {
        writeJson(response, HttpStatus.FORBIDDEN.value(), ApiResult.fail("A000403", ex.getMessage()));
    }

    @ExceptionHandler(BizException.class)
    public void biz(BizException ex, HttpServletResponse response) throws IOException {
        writeJson(response, ex.status().value(), ApiResult.fail(ex.code(), ex.getMessage()));
    }

    @ExceptionHandler({IllegalArgumentException.class, HttpMessageNotReadableException.class, MissingServletRequestParameterException.class})
    public void badRequest(Exception ex, HttpServletResponse response) throws IOException {
        writeJson(response, HttpStatus.BAD_REQUEST.value(), ApiResult.fail("A000400", "请求参数无效"));
    }

    private void writeJson(HttpServletResponse response, int status, ApiResult<?> body) throws IOException {
        if (response.isCommitted()) return;
        response.setStatus(status);
        response.setContentType("application/json;charset=UTF-8");
        byte[] bytes = mapper.writeValueAsString(body).getBytes(StandardCharsets.UTF_8);
        response.getOutputStream().write(bytes);
        response.getOutputStream().flush();
    }
}
