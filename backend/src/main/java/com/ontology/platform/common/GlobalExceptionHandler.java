package com.ontology.platform.common;

import jakarta.servlet.http.HttpServletRequest;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.MethodArgumentNotValidException;
import org.springframework.web.bind.MissingServletRequestParameterException;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;
import org.springframework.web.multipart.MaxUploadSizeExceededException;

/**
 * 全局异常处理器。
 *
 * <p>职责：通过 {@link RestControllerAdvice} 拦截 Controller 层抛出的异常，
 * 统一转换为带 HTTP 状态码的 {@link ApiResponse} 错误响应，避免异常堆栈直接暴露给前端。</p>
 *
 * <p>处理的异常类型：</p>
 * <ul>
 *   <li>{@link BusinessException}：业务异常，按其携带的错误码与 HTTP 状态码返回。</li>
 *   <li>参数缺失/校验失败/非法参数：返回 400 与错误码 40000。</li>
 *   <li>上传文件超限：返回 413 与错误码 40001。</li>
 *   <li>其它未捕获异常：记录错误日志并返回 500 与错误码 50000。</li>
 * </ul>
 */
@RestControllerAdvice
public class GlobalExceptionHandler {

    /** 日志记录器，用于输出业务告警与未处理异常堆栈。 */
    private static final Logger log = LoggerFactory.getLogger(GlobalExceptionHandler.class);

    /**
     * 处理业务异常 {@link BusinessException}。
     *
     * <p>将异常中的业务错误码作为响应 code，HTTP 状态码优先使用异常携带的 httpStatus；
     * 若该状态码无法解析则回退为 400。记录 warn 级别日志（包含错误码、请求路径与消息）。</p>
     *
     * @param ex      业务异常
     * @param request 当前 HTTP 请求，用于记录请求路径
     * @return HTTP 状态码与业务错误体
     */
    @ExceptionHandler(BusinessException.class)
    public ResponseEntity<ApiResponse<Void>> handleBusiness(BusinessException ex, HttpServletRequest request) {
        log.warn("business error code={} path={} msg={}", ex.getCode(), request.getRequestURI(), ex.getMessage());
        // 解析异常中携带的 HTTP 状态码，非法时回退为 400
        HttpStatus status = HttpStatus.resolve(ex.getHttpStatus());
        if (status == null) {
            status = HttpStatus.BAD_REQUEST;
        }
        return ResponseEntity.status(status).body(ApiResponse.error(ex.getCode(), ex.getMessage()));
    }

    /**
     * 处理请求参数类错误。
     *
     * <p>覆盖：缺少必填请求参数、请求体参数校验失败、非法参数异常，
     * 统一返回 HTTP 400 与业务错误码 40000，并在消息中拼接异常信息。</p>
     *
     * @param ex 参数相关异常
     * @return HTTP 400 的参数错误响应
     */
    @ExceptionHandler({MissingServletRequestParameterException.class, MethodArgumentNotValidException.class, IllegalArgumentException.class})
    public ResponseEntity<ApiResponse<Void>> handleBadRequest(Exception ex) {
        return ResponseEntity.badRequest().body(ApiResponse.error(40000, "参数错误：" + ex.getMessage()));
    }

    /**
     * 处理上传文件超过大小限制的异常。
     *
     * <p>返回 HTTP 413（PAYLOAD_TOO_LARGE）与业务错误码 40001，提示最大 50MB。</p>
     *
     * @param ex 上传大小超限异常
     * @return HTTP 413 的错误响应
     */
    @ExceptionHandler(MaxUploadSizeExceededException.class)
    public ResponseEntity<ApiResponse<Void>> handleUploadSize(MaxUploadSizeExceededException ex) {
        return ResponseEntity.status(HttpStatus.PAYLOAD_TOO_LARGE).body(ApiResponse.error(40001, "文件大小超出限制（最大 50MB）"));
    }

    /**
     * 兜底处理所有未被其它处理器捕获的异常。
     *
     * <p>记录 error 级别日志及完整堆栈，返回 HTTP 500 与业务错误码 50000，
     * 消息中附带异常信息。</p>
     *
     * @param ex      未处理的异常
     * @param request 当前 HTTP 请求，用于记录请求路径
     * @return HTTP 500 的系统错误响应
     */
    @ExceptionHandler(Exception.class)
    public ResponseEntity<ApiResponse<Void>> handleGeneric(Exception ex, HttpServletRequest request) {
        log.error("unhandled error path={}", request.getRequestURI(), ex);
        return ResponseEntity.status(HttpStatus.INTERNAL_SERVER_ERROR)
                .body(ApiResponse.error(50000, "系统内部错误：" + ex.getMessage()));
    }
}
