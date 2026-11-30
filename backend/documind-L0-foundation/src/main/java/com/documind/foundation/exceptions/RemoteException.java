package com.documind.foundation.exceptions;

import com.documind.foundation.errorcode.BaseErrorCode;
import com.documind.foundation.errorcode.IErrorCode;

/**
 * 第三方服务异常（C 类错误）
 *
 * <p>用于表达「调用第三方/下游服务出错」：如调用外部 API、消息队列、对象存储等失败时抛出，
 * 默认错误码为 {@link BaseErrorCode#REMOTE_ERROR}。
 *
 * <p>业务代码用法示例：
 * <pre>
 * throw new RemoteException("调用支付服务超时");
 * </pre>
 */
public class RemoteException extends AbstractException {

    /**
     * 仅指定自定义消息，错误码使用默认的 {@link BaseErrorCode#REMOTE_ERROR}
     *
     * @param message 自定义错误消息
     */
    public RemoteException(String message) {
        this(message, null, BaseErrorCode.REMOTE_ERROR);
    }

    /**
     * 指定自定义消息与错误码
     *
     * @param message   自定义错误消息
     * @param errorCode 错误码
     */
    public RemoteException(String message, IErrorCode errorCode) {
        this(message, null, errorCode);
    }

    /**
     * 完整构造：自定义消息 + 原始异常 + 错误码
     *
     * @param message   自定义错误消息
     * @param throwable 原始异常（cause）
     * @param errorCode 错误码
     */
    public RemoteException(String message, Throwable throwable, IErrorCode errorCode) {
        super(message, throwable, errorCode);
    }

    /**
     * 便于日志输出的可读描述
     *
     * @return 异常描述字符串
     */
    @Override
    public String toString() {
        return "RemoteException{" +
                "code='" + errorCode + "'," +
                "message='" + errorMessage + "'" +
                '}';
    }
}
