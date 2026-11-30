package com.documind.foundation.dto;

import com.documind.foundation.errorcode.BaseErrorCode;
import com.documind.foundation.constants.CommonConstants;
import com.documind.foundation.exceptions.AbstractException;

import java.util.Optional;

/**
 * 响应结果工厂类
 *
 * <p>提供静态方法统一构造 {@link Result} 响应，Controller 只需调用
 * {@code Results.success(data)} 或 {@code Results.failure(...)} 即可，
 * 无需手工 set 每个字段。配合 {@link Result} 的链式 setter 使用。
 */
public class Results {

    /**
     * 构造成功响应
     */
    public static Result<Void> success() {
        return new Result<Void>()
                .setCode(CommonConstants.SUCCESS_CODE);
    }

    /**
     * 构造带返回数据的成功响应
     */
    public static <T> Result<T> success(T data) {
        return new Result<T>()
                .setCode(CommonConstants.SUCCESS_CODE)
                .setData(data);
    }

    /**
     * 构建服务端失败响应
     */
    public static Result<Void> failure() {
        return new Result<Void>()
                .setCode(BaseErrorCode.SERVICE_ERROR.code())
                .setMessage(BaseErrorCode.SERVICE_ERROR.message());
    }

    /**
     * 通过 errorCode、errorMessage 构建失败响应
     */
     public static Result<Void> failure(String errorCode, String errorMessage) {
        return new Result<Void>()
                .setCode(errorCode)
                .setMessage(errorMessage);
    }

    /**
     * 根据业务异常构建失败响应
     *
     * <p>从 {@link AbstractException} 中提取错误码与错误消息，
     * 任一为空时回退到通用系统错误（{@link BaseErrorCode#SERVICE_ERROR}），保证响应字段非空。
     *
     * @param abstractException 业务异常
     * @return 统一失败响应
     */
    public static Result<Void> failure(AbstractException abstractException) {
        String errorCode = Optional.ofNullable(abstractException.getErrorCode())
                .orElse(BaseErrorCode.SERVICE_ERROR.code());
        String errorMessage = Optional.ofNullable(abstractException.getErrorMessage())
                .orElse(BaseErrorCode.SERVICE_ERROR.message());
        return new Result<Void>()
                .setCode(errorCode)
                .setMessage(errorMessage);
    }

}
