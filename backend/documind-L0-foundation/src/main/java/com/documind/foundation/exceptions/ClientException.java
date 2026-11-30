package com.documind.foundation.exceptions;

import com.documind.foundation.errorcode.BaseErrorCode;
import com.documind.foundation.errorcode.IErrorCode;

/**
 * 客户端异常（A 类错误）
 *
 * <p>用于表达「用户端错误」：参数不合法、用户名重复、密码校验失败等由调用方引起的问题。
 * 这类错误在语义上不属于服务端故障，期望以业务码（A 类）返回给前端展示。
 *
 * <p>提供多个便捷构造方法，业务代码可直接使用，例如：
 * <pre>
 * throw new ClientException("用户名已存在");
 * throw new ClientException(BaseErrorCode.USER_NAME_EXIST_ERROR);
 * throw new ClientException("用户名已存在", BaseErrorCode.USER_NAME_EXIST_ERROR);
 * </pre>
 */
public class ClientException extends AbstractException {

    /**
     * 仅指定错误码，消息使用错误码默认提示
     *
     * @param errorCode 错误码
     */
    public ClientException(IErrorCode errorCode) {
        this(null, null, errorCode);
    }

    /**
     * 仅指定自定义消息，错误码使用默认的 {@link BaseErrorCode#CLIENT_ERROR}
     *
     * @param message 自定义错误消息
     */
    public ClientException(String message) {
        this(message, null, BaseErrorCode.CLIENT_ERROR);
    }

    /**
     * 指定自定义消息与错误码
     *
     * @param message   自定义错误消息
     * @param errorCode 错误码
     */
    public ClientException(String message, IErrorCode errorCode) {
        this(message, null, errorCode);
    }

    /**
     * 完整构造：自定义消息 + 原始异常 + 错误码
     *
     * @param message   自定义错误消息
     * @param throwable 原始异常（cause）
     * @param errorCode 错误码
     */
    public ClientException(String message, Throwable throwable, IErrorCode errorCode) {
        super(message, throwable, errorCode);
    }

    /**
     * 便于日志输出的可读描述
     *
     * @return 异常描述字符串
     */
    @Override
    public String toString() {
        return "ClientException{" +
                "code=" + errorCode + "," +
                "message='" + errorMessage + "'" +
                "}";
    }

}
