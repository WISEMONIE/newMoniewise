package com.moniewise.moniewise_backend.exception;

import com.moniewise.moniewise_backend.dto.response.ApiErrorResponse;
import com.moniewise.moniewise_backend.utils.ExceptionClassifier;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.dao.DataAccessResourceFailureException;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.http.converter.HttpMessageNotReadableException;
import org.springframework.transaction.CannotCreateTransactionException;
import org.springframework.web.HttpMediaTypeNotSupportedException;
import org.springframework.web.HttpRequestMethodNotSupportedException;
import org.springframework.web.bind.MethodArgumentNotValidException;
import org.springframework.web.bind.ServletRequestBindingException;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;
import org.springframework.web.context.request.WebRequest;
import org.springframework.web.method.annotation.MethodArgumentTypeMismatchException;
import org.springframework.web.multipart.support.MissingServletRequestPartException;

import java.time.LocalDateTime;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.UUID;

@RestControllerAdvice
public class GlobalExceptionHandler {

    private static final Logger logger = LoggerFactory.getLogger(GlobalExceptionHandler.class);

    @ExceptionHandler(TncAcceptanceRequiredException.class)
    public ResponseEntity<?> handleTncAcceptance(TncAcceptanceRequiredException ex) {
        return ResponseEntity.status(403).body(Map.of("error", ex.getMessage(), "tnc", ex.getTncContent(), "version", ex.getTncVersion()));
    }

    @ExceptionHandler(MethodArgumentNotValidException.class)
    public ResponseEntity<Map<String, Object>> handleValidation(MethodArgumentNotValidException ex) {
        String message = ex.getBindingResult().getFieldErrors().stream()
                .map(fe -> fe.getDefaultMessage())
                .findFirst()
                .orElse("Validation failed");
        return ResponseEntity.badRequest().body(Map.of(
                "status", HttpStatus.BAD_REQUEST.value(),
                "error", message,
                "message", message
        ));
    }

    @ExceptionHandler(IllegalArgumentException.class)
    public ResponseEntity<?> handleBadRequest(IllegalArgumentException ex) {
        return ResponseEntity.badRequest().body(Map.of(
                "status", HttpStatus.BAD_REQUEST.value(),
                "error", ex.getMessage(),
                "message", ex.getMessage()
        ));
    }

    /** Neither BVN provider could answer. The customer sees a calm retry message, not the provider's words. */
    @ExceptionHandler(BvnProviderUnavailableException.class)
    public ResponseEntity<Map<String, Object>> handleBvnProviderUnavailable(BvnProviderUnavailableException ex) {
        logger.warn("BVN check unavailable: {}", ex.getMessage());
        return ResponseEntity.status(HttpStatus.SERVICE_UNAVAILABLE).body(Map.of(
                "status", HttpStatus.SERVICE_UNAVAILABLE.value(),
                "code", BvnProviderUnavailableException.CODE,
                "willTell", ex.isWillTell(),
                "error", BvnProviderUnavailableException.CLIENT_MESSAGE,
                "message", BvnProviderUnavailableException.CLIENT_MESSAGE,
                "timestamp", LocalDateTime.now().toString()
        ));
    }

    @ExceptionHandler(BvnConfirmationException.class)
    public ResponseEntity<Map<String, Object>> handleBvnConfirmationGone(BvnConfirmationException ex) {
        return ResponseEntity.status(HttpStatus.CONFLICT).body(Map.of(
                "status", HttpStatus.CONFLICT.value(),
                "code", BvnConfirmationException.CODE,
                "error", ex.getMessage(),
                "message", ex.getMessage(),
                "timestamp", LocalDateTime.now().toString()
        ));
    }

    @ExceptionHandler(BvnFallbackIdentityRequiredException.class)
    public ResponseEntity<Map<String, Object>> handleBvnFallbackIdentity(
            BvnFallbackIdentityRequiredException ex) {
        return ResponseEntity.status(HttpStatus.CONFLICT).body(Map.of(
                "status", HttpStatus.CONFLICT.value(),
                "code", BvnFallbackIdentityRequiredException.CODE,
                "error", ex.getMessage(),
                "message", ex.getMessage(),
                "timestamp", LocalDateTime.now().toString()
        ));
    }

    @ExceptionHandler(OtpVerificationException.class)
    public ResponseEntity<Map<String, Object>> handleOtpVerificationException(OtpVerificationException ex) {
        return ResponseEntity.status(HttpStatus.BAD_REQUEST).body(Map.of(
                "status", HttpStatus.BAD_REQUEST.value(),
                "error", ex.getMessage(),
                "message", ex.getMessage()
        ));
    }

    @ExceptionHandler(TooManyRequestsException.class)
    public ResponseEntity<Map<String, Object>> handleTooManyRequests(TooManyRequestsException ex) {
        HttpHeaders headers = new HttpHeaders();
        headers.set("Retry-After", String.valueOf(ex.getRetryAfterSeconds()));
        return ResponseEntity
                .status(HttpStatus.TOO_MANY_REQUESTS)
                .headers(headers)
                .body(Map.of(
                        "error", ex.getMessage(),
                        "retryAfterSeconds", ex.getRetryAfterSeconds(),
                        "timestamp", LocalDateTime.now()
                ));
    }

    /**
     * A signed-in user without the right role (for example a customer calling
     * an admin-only endpoint). Without this the catch-all below turned it into
     * a 500.
     */
    @ExceptionHandler(org.springframework.security.access.AccessDeniedException.class)
    public ResponseEntity<Map<String, Object>> handleAccessDenied(
            org.springframework.security.access.AccessDeniedException ex) {
        return ResponseEntity.status(HttpStatus.FORBIDDEN).body(Map.of(
                "status", HttpStatus.FORBIDDEN.value(),
                "error", "You are not allowed to do this."
        ));
    }

    @ExceptionHandler(SecurityException.class)
    public ResponseEntity<ApiErrorResponse> handleSecurity(SecurityException ex, WebRequest request) {
        ApiErrorResponse response = new ApiErrorResponse(HttpStatus.FORBIDDEN.value(), HttpStatus.FORBIDDEN.getReasonPhrase(), "You are not allowed to perform this action.", request.getDescription(false).replace("uri=", ""), LocalDateTime.now());
        return new ResponseEntity<>(response, HttpStatus.FORBIDDEN);
    }

    @ExceptionHandler(EntityNotFoundException.class)
    public ResponseEntity<ApiErrorResponse> handleEntityNotFound(EntityNotFoundException ex, WebRequest request) {
        ApiErrorResponse response = new ApiErrorResponse(HttpStatus.NOT_FOUND.value(), HttpStatus.NOT_FOUND.getReasonPhrase(), ex.getMessage(), request.getDescription(false).replace("uri=", ""), LocalDateTime.now());
        return new ResponseEntity<>(response, HttpStatus.NOT_FOUND);
    }

    @ExceptionHandler(IllegalStateException.class)
    public ResponseEntity<ApiErrorResponse> handleIllegalState(IllegalStateException ex, WebRequest request) {
        ApiErrorResponse response = new ApiErrorResponse(HttpStatus.BAD_REQUEST.value(), HttpStatus.BAD_REQUEST.getReasonPhrase(), ex.getMessage(), request.getDescription(false).replace("uri=", ""), LocalDateTime.now());
        return new ResponseEntity<>(response, HttpStatus.BAD_REQUEST);
    }

    @ExceptionHandler(BadRequestException.class)
    public ResponseEntity<ApiErrorResponse> handleBadRequest(BadRequestException ex, WebRequest request) {
        ApiErrorResponse errorResponse = new ApiErrorResponse(HttpStatus.BAD_REQUEST.value(), HttpStatus.BAD_REQUEST.getReasonPhrase(), ex.getMessage(), request.getDescription(false).replace("uri=", ""), LocalDateTime.now());
        return new ResponseEntity<>(errorResponse, HttpStatus.BAD_REQUEST);
    }

    @ExceptionHandler(InsufficientFundsException.class)
    public ResponseEntity<Map<String, Object>> handleInsufficientFunds(InsufficientFundsException ex) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("error", "Insufficient Funds");
        body.put("code", "INSUFFICIENT_BUDGET_CREATION_FUNDS");
        body.put("message", ex.getMessage());
        body.put("timestamp", LocalDateTime.now());
        body.putAll(ex.getDetails());
        return ResponseEntity.status(HttpStatus.BAD_REQUEST).body(body);
    }

    @ExceptionHandler(com.moniewise.moniewise_backend.aml.OutflowBlockedException.class)
    public ResponseEntity<Map<String, Object>> handleOutflowBlocked(
            com.moniewise.moniewise_backend.aml.OutflowBlockedException ex) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("status", ex.getStatus().value());
        body.put("code", ex.getCode());
        body.put("error", ex.getMessage());
        body.put("message", ex.getMessage());
        if (ex.getRemaining() != null) {
            body.put("remaining", ex.getRemaining());
        }
        body.put("timestamp", LocalDateTime.now());
        return ResponseEntity.status(ex.getStatus()).body(body);
    }

    /** The same transfer asked for twice. The app reads transferStatus; older versions show the message. */
    @ExceptionHandler(AlreadySentException.class)
    public ResponseEntity<Map<String, Object>> handleAlreadySent(AlreadySentException ex) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("status", ex.getStatus().value());
        body.put("code", ex.getCode());
        body.put("transferStatus", ex.getState().name());
        body.put("reference", ex.getReference());
        body.put("error", ex.getMessage());
        body.put("message", ex.getMessage());
        body.put("timestamp", LocalDateTime.now());
        return ResponseEntity.status(ex.getStatus()).body(body);
    }

    /** The bank was away or said no, and the money is back. The app then asks /transfers/{code}/close. */
    @ExceptionHandler(TransferNotSentException.class)
    public ResponseEntity<Map<String, Object>> handleTransferNotSent(TransferNotSentException ex, WebRequest request) {
        logger.warn("Transfer not sent on {}: {}", request.getDescription(false), ex.getMessage());
        return answer(HttpStatus.SERVICE_UNAVAILABLE, TransferNotSentException.CODE, ex.getUserMessage());
    }

    @ExceptionHandler({ResourceNotFoundException.class, javax.persistence.EntityNotFoundException.class})
    public ResponseEntity<Map<String, Object>> handleNotFound(RuntimeException ex) {
        return answer(HttpStatus.NOT_FOUND, "NOT_FOUND", ex.getMessage() != null ? ex.getMessage() : "We could not find that.");
    }

    /** An address this version of the server does not have, for example when the app is newer. */
    @ExceptionHandler(HttpRequestMethodNotSupportedException.class)
    public ResponseEntity<Map<String, Object>> handleNotSupported(HttpRequestMethodNotSupportedException ex, WebRequest request) {
        logger.warn("{} on {}", ex.getMessage(), request.getDescription(false));
        return answer(HttpStatus.METHOD_NOT_ALLOWED, "NOT_AVAILABLE", "This is not available right now. Please try again later.");
    }

    /** A request we cannot read: something is missing, or is not the kind of value we asked for. */
    @ExceptionHandler({ServletRequestBindingException.class, MissingServletRequestPartException.class,
            HttpMessageNotReadableException.class, MethodArgumentTypeMismatchException.class,
            HttpMediaTypeNotSupportedException.class,
            org.springframework.web.multipart.MultipartException.class})
    public ResponseEntity<Map<String, Object>> handleUnreadable(Exception ex, WebRequest request) {
        logger.warn("Unreadable request on {}: {}", request.getDescription(false), ex.getClass().getSimpleName());
        return answer(HttpStatus.BAD_REQUEST, "BAD_REQUEST", "Something in this request is missing or not right. Please check it and try again.");
    }

    private static ResponseEntity<Map<String, Object>> answer(HttpStatus status, String code, String message) {
        return ResponseEntity.status(status).body(Map.of(
                "status", status.value(), "code", code, "error", message, "message", message,
                "timestamp", LocalDateTime.now()));
    }

    @ExceptionHandler(WalletProvisioningException.class)
    public ResponseEntity<Map<String, Object>> handleWalletProvisioning(WalletProvisioningException ex) {
        return ResponseEntity.status(ex.getStatus()).body(Map.of(
                "status", ex.getStatus().value(),
                "code", ex.getCode(),
                "error", ex.getUserMessage(),
                "message", ex.getUserMessage(),
                "timestamp", LocalDateTime.now()
        ));
    }

    @ExceptionHandler({DataAccessResourceFailureException.class, CannotCreateTransactionException.class})
    public ResponseEntity<Map<String, Object>> handleDatabaseTemporarilyUnavailable(Exception ex, WebRequest request) {
        String correlationId = UUID.randomUUID().toString();
        logger.warn("Database temporarily unavailable [{}] on {}: {}",
                correlationId, request.getDescription(false), ExceptionClassifier.rootCauseMessage(ex));
        HttpHeaders headers = new HttpHeaders();
        headers.set("Retry-After", "5");
        return ResponseEntity.status(HttpStatus.SERVICE_UNAVAILABLE)
                .headers(headers)
                .body(Map.of(
                        "status", HttpStatus.SERVICE_UNAVAILABLE.value(),
                        "code", "DATABASE_TEMPORARILY_UNAVAILABLE",
                        "error", "Service is temporarily busy. Please try again.",
                        "message", "Service is temporarily busy. Please try again.",
                        "correlationId", correlationId,
                        "timestamp", LocalDateTime.now()
                ));
    }

    @ExceptionHandler(Exception.class)
    public ResponseEntity<Map<String, Object>> handleGeneric(Exception ex, WebRequest request) {
        if (ExceptionClassifier.isClientGone(ex)) {
            logger.info("The app left before our answer on {}", request.getDescription(false));
            return null; // nobody is there to read an answer
        }
        if (ExceptionClassifier.isTransientConnectionError(ex)) {
            return handleDatabaseTemporarilyUnavailable(ex, request);
        }
        String correlationId = UUID.randomUUID().toString();
        logger.error("Unhandled exception [{}] on {}", correlationId, request.getDescription(false), ex);
        return ResponseEntity.status(HttpStatus.INTERNAL_SERVER_ERROR).body(Map.of("error", "An unexpected error occurred. Please try again.", "correlationId", correlationId, "timestamp", LocalDateTime.now()));
    }
}
