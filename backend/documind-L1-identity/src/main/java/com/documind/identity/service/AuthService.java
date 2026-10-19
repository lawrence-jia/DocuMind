package com.documind.identity.service;

import com.documind.identity.controller.dto.LoginDTO;
import com.documind.identity.controller.vo.LoginVO;

/**
 * 认证服务接口
 *
 * <p>定义登录、登出两类核心业务方法，Controller 通过该接口调用而非直接依赖实现类，
 * 便于后续替换实现（如增加缓存层、多端登录策略等）。
 */
public interface AuthService {

    /**
     * 用户登录
     *
     * @param requestParam 登录请求参数
     * @return 登录成功后的用户信息与令牌
     * @throws com.documind.foundation.exceptions.ClientException 当用户名/密码为空、用户不存在、
     *                                                       密码错误或用户状态异常时抛出
     */
    LoginVO login(LoginDTO requestParam);

    /**
     * 用户登出
     *
     * <p>注销当前会话，清除 sa-token 服务端存储的登录态。
     */
    void logout();
}

