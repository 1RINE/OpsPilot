package com.opspilot.common;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.http.converter.HttpMessageNotReadableException;
import org.springframework.web.bind.MethodArgumentNotValidException;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;
import org.springframework.web.context.request.async.AsyncRequestTimeoutException;

@RestControllerAdvice
public class ApiAdvice {
  private static final Logger LOG = LoggerFactory.getLogger(ApiAdvice.class);

  @ExceptionHandler(Api.Problem.class)
  ResponseEntity<Api.Failure> problem(Api.Problem error) {
    return ResponseEntity.status(error.status())
        .body(new Api.Failure(error.code(), error.getMessage()));
  }

  @ExceptionHandler(MethodArgumentNotValidException.class)
  ResponseEntity<Api.Failure> validation(MethodArgumentNotValidException error) {
    var field = error.getBindingResult().getFieldError();
    return problem(Api.badInput(field == null ? "请检查输入" : "请检查字段 " + field.getField()));
  }

  @ExceptionHandler(HttpMessageNotReadableException.class)
  ResponseEntity<Api.Failure> invalidJson() {
    return problem(Api.badInput("请求格式无效"));
  }

  @ExceptionHandler(AsyncRequestTimeoutException.class)
  ResponseEntity<Api.Failure> timeout() {
    return problem(new Api.Problem(HttpStatus.GATEWAY_TIMEOUT, "TIMEOUT", "远程请求超时"));
  }

  @ExceptionHandler(Exception.class)
  ResponseEntity<Api.Failure> unexpected(Exception error) {
    LOG.error("Request failed: {}", error.getClass().getSimpleName());
    return problem(
        new Api.Problem(HttpStatus.INTERNAL_SERVER_ERROR, "INTERNAL_ERROR", "服务器暂时无法处理请求"));
  }
}
