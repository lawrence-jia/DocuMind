package com.documind.foundation.dto;

import com.documind.foundation.constants.CommonConstants;
import lombok.Data;
import lombok.experimental.Accessors;

import java.io.Serial;
import java.io.Serializable;

/**
 * 统一响应结果封装类
 *
 * <p>所有接口返回的统一数据结构，配合 {@link Results} 工厂方法使用。
 * 响应格式约定：
 * <pre>
 * {
 *   "code": "0",        // 业务状态码，0 表示成功，非 0 表示失败
 *   "message": "success",
 *   "data": {...},      // 业务数据
 *   "requestId": "..."  // 请求追踪 ID（可选）
 * }
 * </pre>
 *
 * @param <T> 业务数据类型
 */
@Data
@Accessors(chain = true)
public class Result<T> implements Serializable {

    @Serial
    private static final long serialVersionUID = 1L;

    /**
     * 业务状态码，{@link CommonConstants#SUCCESS_CODE} 表示成功
     */
    private String code;

    /**
     * 提示信息，成功时为 "success"，失败时为错误描述
     */
    private String message;

    /**
     * 业务数据，失败时通常为 null
     */
    private T data;

    /**
     * 请求追踪 ID，用于关联日志与排查问题（可选）
     */
    private String requestId;

    /**
     * 判断本次请求是否成功
     *
     * @return 状态码等于成功码时返回 true
     */
    public boolean isSuccess() {
        return CommonConstants.SUCCESS_CODE.equals(code);
    }
}
