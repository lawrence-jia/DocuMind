package com.documind.foundation.exceptions;

/** 身份曾存在但已失效，例如账号已被删除。与普通表单错误区分。 */
public class UnauthenticatedException extends RuntimeException {
    public UnauthenticatedException() { super("登录已失效，请重新登录"); }
}
