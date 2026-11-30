package com.documind.foundation.context;

import com.alibaba.ttl.TransmittableThreadLocal;
import com.documind.foundation.exceptions.ClientException;

// 使用 final 修饰词修饰的类防止进行继承
// 所有方法隐式的成为 final
public final class UserContext {

    // TTL用来解决跨线程传递时 ThreadLocal 丢失的问题，线程本地变量在任务提交给新线程的时候也能跟住传过去
    private static final TransmittableThreadLocal<LoginUser> CONTEXT  = new TransmittableThreadLocal<>();

    public static void set(LoginUser user){
        CONTEXT.set(user);
    }

    public static LoginUser get(){
        return CONTEXT.get();
    }

    public static LoginUser requireUser(){
        LoginUser user = CONTEXT.get();
        if(user == null){
            throw new ClientException("未获取到当前用户");
        }
        return user;
    }

    /**
     * 获取当前用户 ID（未登录返回 null）
     */
    public static String getUserId() {
        LoginUser user = CONTEXT.get();
        return user == null ? null : user.getUserId();
    }

    /**
     * 获取当前用户名（未登录返回 null）
     */
    public static String getUsername() {
        LoginUser user = CONTEXT.get();
        return user == null ? null : user.getUsername();
    }

    /**
     * 获取当前角色（未登录返回 null）
     */
    public static String getRole() {
        LoginUser user = CONTEXT.get();
        return user == null ? null : user.getRole();
    }

    /**
     * 获取当前头像（未登录返回 null）
     */
    public static String getAvatar() {
        LoginUser user = CONTEXT.get();
        return user == null ? null : user.getAvatar();
    }

    public static void clear(){
        CONTEXT.remove();
    }

    public static boolean hasUser(){
        return CONTEXT.get() != null;
    }


}
