package com.documind.auth.service.impl;

import cn.dev33.satoken.stp.StpUtil;
import cn.hutool.core.util.StrUtil;
import com.baomidou.mybatisplus.core.toolkit.Wrappers;
import com.documind.auth.controller.dto.LoginDTO;
import com.documind.auth.controller.vo.LoginVO;
import com.documind.auth.dao.entity.UserDO;
import com.documind.auth.dao.mapper.UserMapper;
import com.documind.auth.service.AuthService;
import com.documind.common.constants.CommonConstants;
import com.documind.common.exceptions.ClientException;
import lombok.RequiredArgsConstructor;
import org.apache.catalina.User;
import org.springframework.stereotype.Service;

/**
 * 认证服务实现
 *
 * <p>登录流程：参数非空校验 → 查询用户 → 密码校验 → 用户状态校验 → 写入 sa-token 登录态 → 返回 VO。
 * 登出流程：直接调用 {@link StpUtil#logout()} 注销当前会话。
 *
 * <p>关键注解：
 * <ul>
 *   <li>{@link Service @Service}：标注为 Spring 服务层 Bean，由 {@code @ComponentScan} 扫描注册。</li>
 *   <li>{@link RequiredArgsConstructor}（Lombok）：为 {@code final} 字段生成构造方法，
 *       Spring 自动注入（如 {@code UserMapper}）。</li>
 * </ul>
 *
 * <p>关键依赖：
 * <ul>
 *   <li>{@link StpUtil}：sa-token 提供的门面类，封装登录态读写（{@code login/logout/getTokenValue}）。</li>
 *   <li>{@link StrUtil}：Hutool 字符串工具，用于空值判断。</li>
 *   <li>{@link ClientException}：本项目自定义客户端异常，校验失败时抛出，由全局异常处理器统一转为响应。</li>
 * </ul>
 */
@Service
@RequiredArgsConstructor
public class AuthServiceImpl implements AuthService {

    /**
     * 用户数据访问对象（待补齐），由 Spring 注入
     */
    private final UserMapper userMapper;

    /**
     * 用户登录
     *
     * @param requestParam 登录请求参数
     * @return 登录成功后的用户信息与令牌
     * @throws ClientException 用户名/密码为空、用户不存在、密码错误或用户状态异常时抛出
     */
    @Override
    public LoginVO login(LoginDTO requestParam) {
        String username = requestParam.getUsername();
        String password = requestParam.getPassword();
        // 1. 入参非空校验
        if (StrUtil.isBlank(username) || StrUtil.isBlank(password)) {
            throw new ClientException("用户名或者密码不能为空");
        }
        // 2. 查询用户
        UserDO user = userMapper.selectOne(
                Wrappers.lambdaQuery(UserDO.class)
                        .eq(UserDO::getUsername, username)
                        .eq(UserDO::getDeleted, 0)
        );
        // 3. 用户存在性与密码校验
        if (user == null || !passwordMatchs(password, user.getPassword())) {
            throw new ClientException("用户名或者密码错误");
        }
        // 4. 用户状态校验（ID 不能为空）
        if (user.getId() == null) {
            throw new ClientException("用户状态异常");
        }
        // 5. 建立 sa-token 登录态，loginId 使用用户 ID 的字符串形式
        String loginId = user.getId().toString();
        StpUtil.login(loginId);
        // 6. 头像兜底：用户未设置头像时使用默认头像 URL
        String avatar = StrUtil.isBlank(user.getAvatar()) ? CommonConstants.DEFAULT_AVATAR_URL : user.getAvatar();
        return new LoginVO(loginId, user.getRole(), StpUtil.getTokenValue(), avatar);
    }

    /**
     * 用户登出
     *
     * <p>直接注销当前登录态，token 失效；后续请求需重新登录。
     */
    @Override
    public void logout() {
        StpUtil.logout();
    }

    /**
     * 明文密码匹配（占位实现）
     *
     * <p>当前为等值比较，仅用于演示登录链路。生产环境必须改为：
     * <ul>
     *   <li>数据库存储 BCrypt/Argon2 等单向哈希值</li>
     *   <li>此处用相同算法哈希输入密码再比较</li>
     *   <li>考虑引入「慢哈希 + salt」抗暴力破解</li>
     * </ul>
     *
     * @param input  用户输入的明文密码
     * @param stored 数据库存储的密码（当前为明文，待改为哈希值）
     * @return 输入与存储一致返回 true
     */
    private boolean passwordMatchs(String input, String stored) {
        if (stored == null) {
            return input == null;
        }
        return stored.equals(input);
    }
}

