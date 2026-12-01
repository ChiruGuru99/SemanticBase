package com.semanticbase.api;

import com.semanticbase.protection.RateLimitExceededException;
import com.semanticbase.protection.RateLimitUnavailableException;
import com.semanticbase.provider.ProviderCallException;
import com.semanticbase.ingestion.pipeline.StagedCapacityExceededException;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import jakarta.validation.ConstraintViolationException;
import org.springframework.core.task.TaskRejectedException;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.web.bind.MethodArgumentNotValidException;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;
import org.springframework.web.multipart.MaxUploadSizeExceededException;
import org.springframework.web.multipart.MultipartException;
import org.springframework.web.server.ResponseStatusException;

import java.time.Instant;

@RestControllerAdvice
public class ApiExceptionHandler {
    private static final Logger log = LoggerFactory.getLogger(ApiExceptionHandler.class);

    @ExceptionHandler(RateLimitExceededException.class)
    ResponseEntity<ApiError> rateLimited(RateLimitExceededException error) {
        return ResponseEntity.status(HttpStatus.TOO_MANY_REQUESTS)
                .header("Retry-After", Long.toString(error.retryAfterSeconds()))
                .body(error(HttpStatus.TOO_MANY_REQUESTS, "rate_limited",
                        "Request rate limit exceeded; retry after " + error.retryAfterSeconds() + " seconds"));
    }

    @ExceptionHandler(RateLimitUnavailableException.class)
    ResponseEntity<ApiError> rateLimitUnavailable(RateLimitUnavailableException error) {
        return ResponseEntity.status(HttpStatus.SERVICE_UNAVAILABLE)
                .header("Retry-After", "5")
                .body(error(HttpStatus.SERVICE_UNAVAILABLE, "rate_limiter_unavailable",
                        "Request protection is temporarily unavailable; retry later"));
    }

    @ExceptionHandler(ProviderCallException.class)
    ResponseEntity<ApiError> provider(ProviderCallException error) {
        HttpStatus status = error.timeout() ? HttpStatus.GATEWAY_TIMEOUT
                : HttpStatus.SERVICE_UNAVAILABLE;
        return ResponseEntity.status(status)
                .header("Retry-After", "5")
                .body(error(status, error.timeout() ? "provider_timeout" : "provider_unavailable",
                        "A required model provider is temporarily unavailable; retry later"));
    }

    @ExceptionHandler(AccessDeniedException.class)
    ResponseEntity<ApiError> accessDenied(AccessDeniedException error) {
        return ResponseEntity.status(HttpStatus.FORBIDDEN)
                .body(error(HttpStatus.FORBIDDEN, "forbidden",
                        "The authenticated identity is not authorized for this request"));
    }

    @ExceptionHandler(StagedCapacityExceededException.class)
    ResponseEntity<ApiError> stagedCapacity(StagedCapacityExceededException error) {
        return ResponseEntity.status(HttpStatus.INSUFFICIENT_STORAGE)
                .header("Retry-After", "60")
                .body(error(HttpStatus.INSUFFICIENT_STORAGE, "ingestion_capacity_exhausted",
                        "The tenant has reached its pending-ingestion storage limit; retry later"));
    }

    @ExceptionHandler(TaskRejectedException.class)
    ResponseEntity<ApiError> capacity(TaskRejectedException error) {
        return ResponseEntity.status(HttpStatus.SERVICE_UNAVAILABLE)
                .header("Retry-After", "5")
                .body(error(HttpStatus.SERVICE_UNAVAILABLE, "capacity_exhausted",
                        "Processing capacity is exhausted; retry later"));
    }

    @ExceptionHandler(MaxUploadSizeExceededException.class)
    ResponseEntity<ApiError> uploadTooLarge(MaxUploadSizeExceededException error) {
        return ResponseEntity.status(HttpStatus.PAYLOAD_TOO_LARGE)
                .body(error(HttpStatus.PAYLOAD_TOO_LARGE, "upload_too_large",
                        "Upload exceeds the configured request size limit"));
    }

    @ExceptionHandler(MethodArgumentNotValidException.class)
    ResponseEntity<ApiError> validation(MethodArgumentNotValidException error) {
        String message = error.getBindingResult().getFieldErrors().stream().findFirst()
                .map(field -> field.getField() + ": " + field.getDefaultMessage())
                .orElse("Request validation failed");
        return ResponseEntity.badRequest()
                .body(error(HttpStatus.BAD_REQUEST, "validation_failed", message));
    }

    @ExceptionHandler(ConstraintViolationException.class)
    ResponseEntity<ApiError> constraintViolation(ConstraintViolationException error) {
        return ResponseEntity.badRequest()
                .body(error(HttpStatus.BAD_REQUEST, "validation_failed", "Request validation failed"));
    }

    @ExceptionHandler(ResponseStatusException.class)
    ResponseEntity<ApiError> responseStatus(ResponseStatusException error) {
        HttpStatus status = HttpStatus.valueOf(error.getStatusCode().value());
        return ResponseEntity.status(status).body(error(status,
                "request_rejected", error.getReason() == null ? status.getReasonPhrase() : error.getReason()));
    }

    @ExceptionHandler(MultipartException.class)
    ResponseEntity<ApiError> malformedMultipart(MultipartException error) {
        return ResponseEntity.badRequest()
                .body(error(HttpStatus.BAD_REQUEST, "invalid_multipart",
                        "The multipart upload could not be processed"));
    }

    @ExceptionHandler(Exception.class)
    ResponseEntity<ApiError> unexpected(Exception error) {
        log.error("Unhandled API request failure", error);
        return ResponseEntity.status(HttpStatus.INTERNAL_SERVER_ERROR)
                .body(error(HttpStatus.INTERNAL_SERVER_ERROR, "internal_error",
                        "Request failed unexpectedly; the error was recorded"));
    }

    private static ApiError error(HttpStatus status, String code, String message) {
        return new ApiError(status.value(), code, message, Instant.now());
    }

    public record ApiError(int status, String code, String message, Instant timestamp) {}
}
