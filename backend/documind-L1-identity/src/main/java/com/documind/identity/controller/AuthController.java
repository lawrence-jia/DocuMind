package com.documind.identity.controller;

import com.documind.identity.controller.dto.LoginDTO;
import com.documind.identity.controller.vo.LoginVO;
import com.documind.identity.service.AuthService;
import com.documind.foundation.dto.Result;
import com.documind.foundation.dto.Results;
import lombok.RequiredArgsConstructor;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RestController;

/**
 * 认证模块 HTTP 接口
 *
 * <p>对外暴露登录、登出两个 REST 端点，统一返回 {@link Result} 响应结构。
 * 业务逻辑委托给 {@link AuthService}，Controller 只做参数接收与结果封装。
 *
 * <p>关键注解说明：
 * <ul>
 *   <li>{@link RestController}：组合 {@code @Controller + @ResponseBody}，
 *       方法返回值直接序列化为 JSON 响应体。</li>
 *   <li>{@link RequiredArgsConstructor}（Lombok）：为 {@code final} 字段生成构造方法，
 *       Spring 会自动注入，无需手写 {@code @Autowired}。</li>
 *   <li>{@link PostMapping @PostMapping("/path")}：把 HTTP POST 映射到具体方法，
 *       路径是相对路径（相对 application.yml 中配置的 context-path）。</li>
 *   <li>{@link RequestBody @RequestBody}：把 HTTP 请求体 JSON 反序列化为方法参数对象。</li>
 * </ul>
 */
@RestController
@RequiredArgsConstructor
public class AuthController {

    /**
     * 业务服务，由 Spring 注入
     */
    private final AuthService authService;

    /**
     * 用户登录
     *
     * <p>接收 {@link LoginDTO}，校验通过后返回 {@link LoginVO}（含 token 等信息）。
     * 路径相对 application.yml 的 context-path（{@code /api/documind}），
     * 完整路径为 {@code POST /api/documind/auth/login}。
     *
     * @param requestParam 登录请求参数（用户名、密码）
     * @return 登录成功后的用户信息与令牌
     */
    @PostMapping("/auth/login")
    public Result<LoginVO> login(@RequestBody LoginDTO requestParam) {
        return Results.success(authService.login(requestParam));
    }

    /**
     * 用户登出
     *
     * <p>调用 sa-token 注销当前会话，清除 token 关联的登录态。
     * 完整路径为 {@code POST /api/documind/auth/logout}。
     *
     * @return 统一成功响应
     */
    @PostMapping("/auth/logout")
    public Result<Void> logout() {
        authService.logout();
        return Results.success();
    }
}

