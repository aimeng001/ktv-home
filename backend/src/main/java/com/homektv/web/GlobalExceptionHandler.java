package com.homektv.web;
import com.homektv.common.ApiException;

import com.homektv.ai.OpenAiCompatibleClient;
import com.homektv.diagnostics.DiagnosticsMetricsRecorder;
import com.homektv.musicsource.ProviderHttpException;
import com.homektv.musicsource.ProviderRateLimitedException;
import com.homektv.musicsource.ProviderRateStateUnavailableException;
import jakarta.servlet.http.HttpServletResponse;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;

import java.io.IOException;
import java.util.HashMap;
import java.util.Map;

/**
 * 统一错误响应 {code, message}（详设§11.2）。
 *
 * Unified error response {code, message} (see detailed design §11.2).
 */
@RestControllerAdvice
public class GlobalExceptionHandler {
    private static final Logger log = LoggerFactory.getLogger(GlobalExceptionHandler.class);

    @Autowired(required = false)
    private DiagnosticsMetricsRecorder metricsRecorder;

    /**
     * 处理 ApiException 异常，返回统一的 {code, message} 错误响应。
     * SONG_IN_QUEUE / SONG_NOT_READY 属可重试的业务冲突，用 409；TV_OFFLINE
     * 保留 200 语义；其余统一 400 + code 区分。
     *
     * Handles ApiException and returns a unified {code, message} error response.
     * SONG_IN_QUEUE / SONG_NOT_READY are retryable business conflicts and use
     * 409; TV_OFFLINE keeps its 200 semantics; others default to 400.
     *
     * @param e 业务异常 / the business exception
     * @return 包含 code 和 message 的 ResponseEntity / a ResponseEntity containing code and message
     */
    @ExceptionHandler(ApiException.class)
    public ResponseEntity<Map<String, Object>> handleApi(ApiException e) {
        Map<String, Object> body = new HashMap<>();
        body.put("code", e.getCode());
        body.put("message", e.getMessage());
        if (e.getData() != null) body.put("data", e.getData());
        // Ordering/probe races are retryable business conflicts; TV_OFFLINE is
        // kept as a successful control response for existing clients.
        HttpStatus status = "TV_OFFLINE".equals(e.getCode())
                ? HttpStatus.OK
                : "ADMIN_AUTH_RATE_LIMITED".equals(e.getCode())
                        ? HttpStatus.TOO_MANY_REQUESTS
                        : "SONG_IN_QUEUE".equals(e.getCode()) || "SONG_NOT_READY".equals(e.getCode())
                                ? HttpStatus.CONFLICT
                        : HttpStatus.BAD_REQUEST;
        return ResponseEntity.status(status).body(body);
    }

    /**
     * 处理 IllegalArgumentException 异常，返回 INVALID_ARGUMENT 错误响应。
     *
     * Handles IllegalArgumentException and returns an INVALID_ARGUMENT error response.
     *
     * @param e 非法参数异常 / the illegal argument exception
     * @return 包含 INVALID_ARGUMENT 错误码的 ResponseEntity / a ResponseEntity with the INVALID_ARGUMENT error code
     */
    @ExceptionHandler(IllegalArgumentException.class)
    public ResponseEntity<Map<String, Object>> handleIllegal(IllegalArgumentException e) {
        return ResponseEntity.badRequest().body(Map.of(
                "code", "INVALID_ARGUMENT",
                "message", e.getMessage() == null ? "参数错误" : e.getMessage()));
    }

    @ExceptionHandler(OpenAiCompatibleClient.AiProviderException.class)
    public ResponseEntity<Map<String, Object>> handleAi(OpenAiCompatibleClient.AiProviderException e) {
        return ResponseEntity.badRequest().body(Map.of("code", e.getCode(), "message", e.getMessage()));
    }

    @ExceptionHandler(ProviderRateLimitedException.class)
    public ResponseEntity<Map<String, Object>> handleProviderRateLimited(ProviderRateLimitedException e) {
        if (metricsRecorder != null) metricsRecorder.recordProviderRateLimited();
        return ResponseEntity.status(HttpStatus.TOO_MANY_REQUESTS).body(Map.of(
                "code", "MUSIC_PROVIDER_RATE_LIMITED",
                "message", e.getMessage(),
                "retryAt", e.retryAt().toString()));
    }

    @ExceptionHandler(ProviderRateStateUnavailableException.class)
    public ResponseEntity<Map<String, Object>> handleProviderRateStateUnavailable(
            ProviderRateStateUnavailableException e) {
        return ResponseEntity.status(HttpStatus.SERVICE_UNAVAILABLE).body(Map.of(
                "code", "MUSIC_PROVIDER_RATE_STATE_UNAVAILABLE",
                "message", e.getMessage()));
    }

    @ExceptionHandler(ProviderHttpException.class)
    public ResponseEntity<Map<String, Object>> handleProviderHttp(ProviderHttpException e) {
        if (metricsRecorder != null) metricsRecorder.recordProviderHttpError();
        HttpStatus status = e.statusCode() == 429 ? HttpStatus.TOO_MANY_REQUESTS : HttpStatus.BAD_GATEWAY;
        return ResponseEntity.status(status).body(Map.of(
                "code", "MUSIC_PROVIDER_HTTP_ERROR",
                "message", e.getMessage(),
                "status", e.statusCode()));
    }

    @ExceptionHandler(IOException.class)
    public void handleIoException(IOException e, HttpServletResponse response) throws IOException {
        if (response != null && response.isCommitted()) {
            // Committed media streams (e.g. video/mp4) cannot serialize a JSON error body.
            log.debug("Ignoring IOException after response committed: {}", e.getMessage());
            return;
        }
        String contentType = response == null ? null : response.getContentType();
        if (contentType != null && (contentType.startsWith("video/") || contentType.startsWith("audio/"))) {
            response.setContentType(null);
            response.setStatus(HttpStatus.BAD_GATEWAY.value());
            log.debug("Media stream failed before response commit: {}", e.getMessage());
            return;
        }
        throw e;
    }
}
