package com.documind.identity.interceptor;

import cn.dev33.satoken.stp.StpUtil;
import cn.hutool.core.util.StrUtil;
import com.documind.identity.dao.entity.UserDO;
import com.documind.identity.dao.mapper.UserMapper;
import com.documind.foundation.constants.CommonConstants;
import com.documind.foundation.context.LoginUser;
import com.documind.foundation.context.UserContext;
import com.documind.foundation.exceptions.ClientException;
import jakarta.servlet.DispatcherType;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import lombok.NonNull;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;
import org.springframework.web.servlet.HandlerInterceptor;

/**
 * 登录用户上下文拦截器
 *
 * <p>在请求进入 Controller 前，根据 sa-token 已校验通过的登录态，从数据库加载完整用户信息，
 * 写入 {@link UserContext}（线程本地），供业务层通过 {@code UserContext.getUserId()}
 * 等方法获取当前操作者，而无需在业务代码里反复调 sa-token API。
 *
 * <p>请求结束（{@link #afterCompletion}）时清除上下文，防止线程复用时数据串号。
 *
 * <p>执行顺序说明：本拦截器与 sa-token 登录拦截器（{@code SaInterceptor}）成对注册，
 * sa-token 在前负责 {@code checkLogin()}，未登录直接抛异常不会走到这里；
 * 因此本拦截器内的 {@code getLoginIdAsString()} 一定已处于登录态。
 *
 * <p>放行逻辑与 sa-token 拦截器保持一致：
 * <ul>
 *   <li>异步分发（ASYNC）：SSE 等异步流程会二次进入拦截器，直接跳过，避免重复查库。</li>
 *   <li>CORS 预检（OPTIONS）：预检请求无登录态，直接放行。</li>
 * </ul>
 */
@Component
@RequiredArgsConstructor
public class UserContextInterceptor implements HandlerInterceptor {

    /**
     * 用户数据访问对象，由 Spring 注入
     */
    private final UserMapper userMapper;

    /**
     * 请求预处理：加载当前登录用户并写入上下文
     *
     * @param request  当前请求
     * @param response 当前响应
     * @param handler  目标处理器
     * @return 恒为 true（不做拦截，只做上下文填充）
     */
    public boolean preHandle(@NonNull HttpServletRequest request, @NonNull HttpServletResponse response, @NonNull Object handler) {
        // 异步调度请求直接跳过
        if (request.getDispatcherType() == DispatcherType.ASYNC) {
            return true;
        }
        // 跨域预检放行
        if ("OPTIONS".equals(request.getMethod())) {
            return true;
        }
        String loginId = StpUtil.getLoginIdAsString();
        UserDO user = userMapper.selectById(loginId);

        // 兜底：token 有效但用户查不到（被逻辑/物理删除、或数据异常）。
        // 先注销当前无效会话，再抛干净的业务异常，避免对 null 调方法导致 NPE 泄漏成 500。
        if (user == null) {
            StpUtil.logout();  // 注销当前会话
            throw new com.documind.foundation.exceptions.UnauthenticatedException();
        }
        UserContext.set(
                LoginUser.builder()
                        .userId(user.getId().toString())
                        .username(user.getUsername())
                        .role(user.getRole())
                        .avatar(StrUtil.isBlank(user.getAvatar()) ? CommonConstants.DEFAULT_AVATAR_URL : user.getAvatar())
                        .build()
        );
        return true;
    }

    /**
     * 请求结束清理上下文
     *
     * <p>无论处理成功或异常都会执行，移除线程本地变量，避免复用线程时读到上一个请求的用户。
     *
     * @param request  当前请求
     * @param response 当前响应
     * @param handler  目标处理器
     * @param ex       处理过程中抛出的异常（无异常为 null）
     */
    public void afterCompletion(@NonNull HttpServletRequest request, @NonNull HttpServletResponse response, @NonNull Object handler, Exception ex) {
        UserContext.clear();
    }
}
