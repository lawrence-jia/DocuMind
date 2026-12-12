package com.documind.identity.controller;


import cn.dev33.satoken.stp.StpUtil;
import com.documind.foundation.database.PageResult;
import com.documind.identity.controller.dto.ChangePasswordDTO;
import com.documind.identity.controller.dto.UserCreateDTO;
import com.documind.identity.controller.dto.UserPageDTO;
import com.documind.identity.controller.dto.UserUpdateDTO;
import com.documind.identity.controller.vo.CurrentUserVO;
import com.documind.identity.controller.vo.UserVO;
import com.documind.identity.service.UserService;
import com.documind.foundation.context.LoginUser;
import com.documind.foundation.context.UserContext;
import com.documind.foundation.dto.Result;
import com.documind.foundation.dto.Results;
import lombok.RequiredArgsConstructor;
import org.springframework.web.bind.annotation.*;

/**
 * 用户管理 HTTP 接口
 *
 * <p>对外暴露两类接口，统一返回 {@link Result} 响应结构：
 * <ul>
 *   <li><b>个人中心</b>：查询当前登录用户 {@code GET /user/me}、修改密码 {@code PUT /user/password}，
 *       任意登录用户可访问，身份取自请求上下文。</li>
 *   <li><b>管理端</b>：用户分页查询 / 创建 / 修改 / 删除，均通过 {@link StpUtil#checkRole(String)}
 *       校验「admin」角色，非管理员访问返回「权限不足」。</li>
 * </ul>
 *
 * <p>关键注解说明：
 * <ul>
 *   <li>{@link RestController}：组合 {@code @Controller + @ResponseBody}，返回值直接序列化为 JSON。</li>
 *   <li>{@link RequiredArgsConstructor}（Lombok）：为 {@code final} 字段生成构造方法，Spring 自动注入。</li>
 *   <li>{@link RequestMapping} 系列（{@code @GetMapping} 等）：把 HTTP 请求映射到具体方法，路径相对
 *       application.yml 中配置的 context-path（{@code /api/documind}）。</li>
 *   <li>{@link PathVariable @PathVariable}：绑定 URL 路径模板变量（如 {@code /users/{id}}）。</li>
 *   <li>{@link RequestBody @RequestBody}：把请求体 JSON 反序列化为方法参数对象。</li>
 * </ul>
 *
 * <p>注意：路径参数依赖编译器开启 {@code -parameters}（或注解显式写名），否则 Spring 无法解析参数名。
 */
@RestController
@RequiredArgsConstructor
public class UserController {

    /**
     * 用户管理服务，由 Spring 注入
     */
    private final UserService userService;

    /**
     * 查询当前登录用户信息
     *
     * <p>不接收任何参数，直接读取请求上下文中的登录用户（由 {@link UserContextInterceptor} 在
     * 请求入口写入），前端可用它渲染个人信息 / 头像 / 角色菜单。
     *
     * @return 当前登录用户基本信息
     */
    @PutMapping("/user/preferences")
    public Result<CurrentUserVO> preferences(@RequestBody com.documind.identity.controller.dto.UserPreferences request) {
        UserContext.requireUser();userService.updatePreferences(request);
        return Results.success(userService.currentProfile());
    }

    @PutMapping("/user/me")
    public Result<Void> updateProfile(@RequestBody com.documind.identity.controller.dto.ProfileUpdateDTO request) {
        UserContext.requireUser();
        userService.updateProfile(request);
        return Results.success();
    }

    @GetMapping("/user/me")
    public Result<CurrentUserVO> currentUser() {
        return Results.success(userService.currentProfile());
    }

    /**
     * 分页查询用户列表（管理员）
     *
     * <p>查询参数直接绑定到 {@link UserPageDTO}（继承 MyBatis-Plus {@code Page}），
     * 前端通过 query string 传 {@code current} / {@code size} / {@code keyword}。
     *
     * @param requestParam 分页与关键字参数
     * @return 用户分页结果
     */
    @GetMapping("/users")
    public Result<PageResult<UserVO>> pageQuery(UserPageDTO requestParam) {
        StpUtil.checkRole("admin");
        return Results.success(userService.pageQuery(requestParam));
    }

    /**
     * 更新用户信息（管理员）
     *
     * @param id           用户 ID（路径参数）
     * @param requestParam 待更新字段（局部更新，非空字段才生效）
     * @return 统一成功响应
     */
    @PutMapping("/users/{id}")
    public Result<Void> update(@PathVariable String id, @RequestBody UserUpdateDTO requestParam) {
        StpUtil.checkRole("admin");
        userService.update(id, requestParam);
        return Results.success();
    }

    /**
     * 删除用户（管理员）
     *
     * <p>逻辑删除该用户，并注销其全部会话（见 {@link UserService#delete}）。
     *
     * @param id 用户 ID
     * @return 统一成功响应
     */
    @DeleteMapping("/users/{id}")
    public Result<Void> delete(@PathVariable String id) {
        StpUtil.checkRole("admin");
        userService.delete(id);
        return Results.success();
    }

    /**
     * 修改当前登录用户密码
     *
     * <p>任意登录用户可调用，需校验旧密码正确（见 {@link UserService#changePassword}）。
     *
     * @param requestParam 旧密码与新密码
     * @return 统一成功响应
     */
    @PutMapping("/user/password")
    public Result<Void> changePassword(@RequestBody ChangePasswordDTO requestParam) {
        userService.changePassword(requestParam);
        return Results.success();
    }

    /**
     * 创建用户（管理员）
     *
     * @param requestParam 用户名、密码、角色、头像
     * @return 新用户 ID
     */
    @PostMapping("/users")
    public Result<String> create(@RequestBody UserCreateDTO requestParam) {
        StpUtil.checkRole("admin");
        return Results.success(userService.create(requestParam));
    }


}
