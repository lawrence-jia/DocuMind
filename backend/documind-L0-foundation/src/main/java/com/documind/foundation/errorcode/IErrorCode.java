package com.documind.foundation.errorcode;

/**
 * 错误码接口
 *
 * <p>所有错误码枚举（如 {@link BaseErrorCode}）都实现该接口，异常体系
 * （{@link com.documind.foundation.exceptions.AbstractException}）中统一按接口类型传递错误码，
 * 从而不依赖某个具体枚举。业务模块可自定义自己的错误码枚举并实现本接口即可接入统一异常机制。
 *
 * <p>注意：方法名为 {@code code()}/{@code message()}（非 JavaBean 的 getXxx()），
 * 因此返回的是普通方法调用，不受序列化框架的 getter 约定约束。
 */
public interface IErrorCode {

    /**
     * 获取错误码
     *
     * @return 错误码字符串，如 {@code "A000111"}
     */
    String code();

    /**
     * 获取错误码对应的默认提示信息
     *
     * @return 默认错误消息
     */
    String message();
}
