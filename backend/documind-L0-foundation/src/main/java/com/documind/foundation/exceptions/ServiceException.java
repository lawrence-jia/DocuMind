package com.documind.foundation.exceptions;

import com.documind.foundation.errorcode.BaseErrorCode;
import com.documind.foundation.errorcode.IErrorCode;

/**
 * 服务端异常（B 类错误）
 *
 * <p>用于表达「系统执行错误」：请求运行过程中出现的不符合业务预期的服务端异常，
 * 如内部逻辑错误、状态异常等。默认错误码为 {@link BaseErrorCode#SERVICE_ERROR}。
 *
 * <p>业务代码用法示例：
 * <pre>
 * throw new ServiceException("订单状态异常");
 * throw new ServiceException(BaseErrorCode.SERVICE_TIMEOUT_ERROR);
 * </pre>
 */
public class ServiceException extends AbstractException {

    /**
     * 仅指定自定义消息，错误码使用默认的 {@link BaseErrorCode#SERVICE_ERROR}
     *
     * @param message 自定义错误消息
     */
    public ServiceException(String message) {
        this(message, null, BaseErrorCode.SERVICE_ERROR);
    }

    /**
     * 仅指定错误码，消息使用错误码默认提示
     *
     * @param errorCode 错误码
     */
    public ServiceException(IErrorCode errorCode) {
        this(null, errorCode);
    }

    /**
     * 指定自定义消息与错误码
     *
     * @param message   自定义错误消息
     * @param errorCode 错误码
     */
    public ServiceException(String message, IErrorCode errorCode) {
        this(message, null, errorCode);
    }

    /**
     * 完整构造：自定义消息 + 原始异常 + 错误码
     *
     * @param message   自定义错误消息
     * @param throwable 原始异常（cause）
     * @param errorCode 错误码
     */
    public ServiceException(String message, Throwable throwable, IErrorCode errorCode) {
        super(message, throwable, errorCode);
    }

    /**
     * 便于日志输出的可读描述
     *
     * @return 异常描述字符串
     */
    @Override
    public String toString() {
        return "ServiceException{" +
                "code='" + errorCode + "'," +
                "message='" + errorMessage + "'" +
                '}';
    }
}
