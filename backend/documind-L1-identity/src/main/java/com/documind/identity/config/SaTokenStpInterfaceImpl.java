package com.documind.identity.config;


import cn.dev33.satoken.stp.StpInterface;
import cn.hutool.core.util.StrUtil;
import com.documind.identity.dao.entity.UserDO;
import com.documind.identity.dao.mapper.UserMapper;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;

import java.util.Collections;
import java.util.List;

/**
 * sa-token 权限数据提供者
 *
 * <p>实现 {@link StpInterface}，向 sa-token 提供「权限码 / 角色」的查询能力，
 * 使 {@code StpUtil.checkRole("admin")} 等接口能拿到当前登录用户的角色进行鉴权。
 *
 * <p>设计说明：
 * <ul>
 *   <li><b>角色实时查库</b>：每次鉴权都通过 {@link UserMapper} 查询最新角色，保证角色变更即时生效
 *       （未开启 sa-token 的角色缓存）。</li>
 *   <li><b>权限码暂为空</b>：本项目当前按「角色」粒度控制访问（admin / user），
 *       暂不涉及细粒度权限码，故 {@link #getPermissionList} 返回空集合。</li>
 *   <li><b>入参防御</b>：loginId 为空 / 非数字、用户不存在或角色为空时，一律视为无角色，返回空集合。</li>
 * </ul>
 *
 * <p>关键注解：
 * <ul>
 *   <li>{@link Component @Component}：注册为 Spring Bean，sa-token 启动时自动发现。</li>
 *   <li>{@link RequiredArgsConstructor}（Lombok）：为 {@code final} 字段生成构造方法，Spring 自动注入。</li>
 * </ul>
 */
@Component
@RequiredArgsConstructor
public class SaTokenStpInterfaceImpl implements StpInterface {

    /**
     * 用户数据访问对象，由 Spring 注入
     */
    private final UserMapper userMapper;

    /**
     * 查询指定账号的权限码列表
     *
     * <p>当前按角色控制访问，暂不启用细粒度权限码，统一返回空集合。
     *
     * @param loginId   登录账号 ID
     * @param loginType 登录类型（多端登录区分用，本项目仅一种）
     * @return 权限码列表（当前恒为空）
     */
    @Override
    public List<String> getPermissionList(Object loginId, String loginType) {
        return Collections.emptyList();
    }

    /**
     * 查询指定账号的角色列表
     *
     * <p>按 loginId（即用户 ID）查库，返回该用户的角色（如 {@code admin} / {@code user}）。
     * 任何一步不满足（loginId 为空、非数字、用户不存在、角色为空）都返回空集合，
     * 使该账号无法通过任何 {@code checkRole} 校验。
     *
     * @param loginId   登录账号 ID（登录时写入的是用户 ID 的字符串形式）
     * @param loginType 登录类型
     * @return 角色列表，至多一个元素
     */
    @Override
    public List<String> getRoleList(Object loginId, String loginType) {
        if (loginId == null) {
            return Collections.emptyList();
        }
        String loginIdStr = loginId.toString();
        // 本项目 loginId 为雪花算法生成的数字 ID，非数字说明不是合法用户标识
        if (!StrUtil.isNumeric(loginIdStr)) {
            return Collections.emptyList();
        }
        // selectById 在 @TableLogic 作用下会过滤 deleted=0，被删除用户查不到，角色自然为空
        UserDO user = userMapper.selectById(loginIdStr);
        if (user == null || StrUtil.isBlank(user.getRole())) {
            return Collections.emptyList();
        }
        return List.of(user.getRole());
    }
}
