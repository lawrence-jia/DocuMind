package com.documind.foundation.exceptions;

import com.documind.foundation.errorcode.IErrorCode;
import lombok.Getter;
import org.springframework.util.StringUtils;

import java.util.Optional;

/**
 * 异常体系基类
 *
 * <p>所有业务异常（{@link ClientException}、{@link ServiceException}、{@link RemoteException}）
 * 都继承此类。它把「错误码 + 错误消息 + 原始异常」统一封装，供全局异常处理器
 * （{@link GlobalExceptionHandler}）识别并转换为统一响应结构。
 *
 * <p>字段用 {@code public final} 声明并配合 {@link Getter @Getter}（Lombok）生成 getter，
 * 构造后即不可变，保证错误码/消息一旦确定就不会被篡改。
 *
 * <p>{@code errorMessage} 采用「自定义消息优先，缺省回退错误码默认提示」的策略，
 * 确保它永远非空，前端拿到的一定是可展示的文案。
 */
@Getter
public class AbstractException extends RuntimeException {

    /**
     * 错误码，来源于 {@link IErrorCode#code()}，如 {@code "A000111"}
     */
    public final String errorCode;

    /**
     * 错误消息：优先使用构造时传入的 message，为空时回退到错误码默认提示
     */
    public final String errorMessage;

    /**
     * 构造异常
     *
     * @param message   自定义错误消息，可为 null（为空时回退到 errorCode 自带提示）
     * @param throwable 原始异常（cause），可为 null
     * @param errorCode 错误码枚举，实现 {@link IErrorCode} 接口
     */
    public AbstractException(String message, Throwable throwable, IErrorCode errorCode) {
        super(message, throwable);
        this.errorCode = errorCode.code();
        // 传入 message 为空时回退到错误码自带提示，保证 errorMessage 永远非空
        this.errorMessage = Optional.ofNullable(StringUtils.hasLength(message) ? message : null)
                .orElse(errorCode.message());
    }
}
