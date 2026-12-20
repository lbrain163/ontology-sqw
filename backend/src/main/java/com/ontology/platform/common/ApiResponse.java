package com.ontology.platform.common;

/**
 * 统一 API 响应包装类。
 *
 * <p>职责：所有 REST 接口统一以 {@code {code, message, data}} 结构返回，便于前端统一处理成功与失败。</p>
 *
 * <p>约定：</p>
 * <ul>
 *   <li>{@code code == 0} 表示业务成功，{@code message} 为 {@code "success"}。</li>
 *   <li>{@code code != 0} 表示业务或系统错误，具体错误码由业务异常或全局异常处理器给出。</li>
 * </ul>
 *
 * @param <T> 业务数据类型
 */
public class ApiResponse<T> {
    /** 业务状态码，0 表示成功，非 0 表示错误。 */
    private int code;
    /** 提示信息，成功时为 "success"，失败时为错误描述。 */
    private String message;
    /** 业务数据载荷，失败时通常为 null。 */
    private T data;

    /**
     * 无参构造器（供 JSON 反序列化框架使用）。
     */
    public ApiResponse() {
    }

    /**
     * 全参构造器。
     *
     * @param code    业务状态码
     * @param message 提示信息
     * @param data    业务数据载荷
     */
    public ApiResponse(int code, String message, T data) {
        this.code = code;
        this.message = message;
        this.data = data;
    }

    /**
     * 构造带数据的成功响应。
     *
     * @param data 业务数据
     * @param <T>  数据类型
     * @return code=0、message="success" 的成功响应
     */
    public static <T> ApiResponse<T> ok(T data) {
        return new ApiResponse<>(0, "success", data);
    }

    /**
     * 构造无数据的成功响应。
     *
     * @param <T> 数据类型
     * @return code=0、message="success"、data=null 的成功响应
     */
    public static <T> ApiResponse<T> ok() {
        return new ApiResponse<>(0, "success", null);
    }

    /**
     * 构造错误响应。
     *
     * @param code    业务错误码
     * @param message 错误描述
     * @param <T>     数据类型
     * @return data 为 null 的错误响应
     */
    public static <T> ApiResponse<T> error(int code, String message) {
        return new ApiResponse<>(code, message, null);
    }

    /**
     * 获取业务状态码。
     *
     * @return 业务状态码
     */
    public int getCode() {
        return code;
    }

    /**
     * 设置业务状态码。
     *
     * @param code 业务状态码
     */
    public void setCode(int code) {
        this.code = code;
    }

    /**
     * 获取提示信息。
     *
     * @return 提示信息
     */
    public String getMessage() {
        return message;
    }

    /**
     * 设置提示信息。
     *
     * @param message 提示信息
     */
    public void setMessage(String message) {
        this.message = message;
    }

    /**
     * 获取业务数据载荷。
     *
     * @return 业务数据
     */
    public T getData() {
        return data;
    }

    /**
     * 设置业务数据载荷。
     *
     * @param data 业务数据
     */
    public void setData(T data) {
        this.data = data;
    }
}
