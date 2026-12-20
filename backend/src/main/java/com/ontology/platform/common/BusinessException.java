package com.ontology.platform.common;

/**
 * 业务异常类。
 *
 * <p>职责：在业务处理过程中抛出，携带业务错误码与期望的 HTTP 状态码，
 * 由 {@link GlobalExceptionHandler} 统一捕获并转换为标准 {@link ApiResponse} 错误响应。</p>
 *
 * <p>继承自 {@link RuntimeException}，属于非受检异常，调用方无需强制声明。</p>
 */
public class BusinessException extends RuntimeException {
    /** 业务错误码，会作为响应体中的 code 返回给调用方。 */
    private final int code;
    /** 期望返回的 HTTP 状态码，默认 400。 */
    private final int httpStatus;

    /**
     * 使用默认 HTTP 状态码 400 构造业务异常。
     *
     * @param code    业务错误码
     * @param message 错误描述
     */
    public BusinessException(int code, String message) {
        this(code, message, 400);
    }

    /**
     * 构造业务异常。
     *
     * @param code       业务错误码
     * @param message    错误描述
     * @param httpStatus 期望返回的 HTTP 状态码（如 400、502）
     */
    public BusinessException(int code, String message, int httpStatus) {
        super(message);
        this.code = code;
        this.httpStatus = httpStatus;
    }

    /**
     * 获取业务错误码。
     *
     * @return 业务错误码
     */
    public int getCode() {
        return code;
    }

    /**
     * 获取期望的 HTTP 状态码。
     *
     * @return HTTP 状态码
     */
    public int getHttpStatus() {
        return httpStatus;
    }
}
