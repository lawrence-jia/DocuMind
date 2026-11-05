package com.documind.identity.service.impl;
import com.mzt.logapi.starter.annotation.LogRecord;
import com.documind.foundation.constants.BizChangeLogContext;


import cn.dev33.satoken.stp.StpUtil;
import cn.hutool.core.lang.Assert;
import cn.hutool.core.util.StrUtil;
import com.baomidou.mybatisplus.core.metadata.IPage;
import com.baomidou.mybatisplus.core.toolkit.Wrappers;
import com.baomidou.mybatisplus.extension.plugins.pagination.Page;
import com.documind.identity.controller.dto.ChangePasswordDTO;
import com.documind.identity.controller.dto.UserCreateDTO;
import com.documind.identity.controller.dto.UserPageDTO;
import com.documind.identity.controller.dto.UserUpdateDTO;
import com.documind.identity.controller.vo.UserVO;
import com.documind.identity.dao.entity.UserDO;
import com.documind.identity.dao.mapper.UserMapper;
import com.documind.identity.enums.UserRole;
import com.documind.identity.service.UserService;
import com.documind.foundation.constants.CommonConstants;
import com.documind.foundation.context.LoginUser;
import com.documind.foundation.context.UserContext;
import com.documind.foundation.exceptions.ClientException;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;

/**
 * 用户管理服务实现
 *
 * <p>承载管理端与个人中心两套用户操作：
 * <ul>
 *   <li>管理端：用户分页查询 {@link #pageQuery}、创建 {@link #create}、修改 {@link #update}、删除 {@link #delete}，
 *       均需管理员权限（由 Controller 层 {@code StpUtil.checkRole("admin")} 把关）。</li>
 *   <li>个人中心：修改当前登录用户密码 {@link #changePassword}。</li>
 * </ul>
 *
 * <p>统一的保护规则：
 * <ul>
 *   <li><b>逻辑删除</b>：删除用户只把 {@code deleted} 置 1，不物理删除行，便于审计与数据保留。</li>
 *   <li><b>默认管理员保护</b>：内置账号 {@code admin} 不允许被修改或删除，避免系统失去超级管理员。</li>
 *   <li><b>用户名唯一</b>：创建 / 改名时通过 {@link #ensureUsernameAvailable} 检查唯一性。</li>
 * </ul>
 *
 * <p>关键依赖：
 * <ul>
 *   <li>{@link UserMapper}：MyBatis-Plus 数据访问，继承 {@code BaseMapper} 内置 CRUD。</li>
 *   <li>{@link UserContext}：读取当前登录用户上下文（由 {@code UserContextInterceptor} 写入）。</li>
 *   <li>{@link StpUtil}：sa-token 门面，删除用户时用于注销其会话。</li>
 * </ul>
 *
 * <p>关键注解：
 * <ul>
 *   <li>{@link Service @Service}：注册为 Spring 业务 Bean。</li>
 *   <li>{@link RequiredArgsConstructor}（Lombok）：为 {@code final} 字段生成构造方法，Spring 自动注入。</li>
 * </ul>
 */
@Service
@RequiredArgsConstructor
public class UserServiceImpl implements UserService {
    @org.springframework.beans.factory.annotation.Autowired
    private BizChangeLogContext audit = new BizChangeLogContext(new com.fasterxml.jackson.databind.ObjectMapper().findAndRegisterModules());

    /**
     * 用户数据访问对象，由 Spring 注入
     */
    private final UserMapper userMapper;

    /**
     * 分页查询用户列表
     *
     * <p>支持按关键字模糊搜索（用户名或角色），返回结果按更新时间倒序（最近修改的在前）。
     * 只查询未被逻辑删除的用户（{@code deleted = 0}）。
     *
     * @param requestParam 分页参数（{@code current}/{@code size}）与可选关键字 {@code keyword}
     * @return 用户视图对象分页结果
     */
    @Override
    @LogRecord(type="USER", subType="UPDATE", bizNo=BizChangeLogContext.BIZ_ID_EXPRESSION, success="更新个人资料", fail="更新个人资料失败", extra=BizChangeLogContext.SNAPSHOT_EXPRESSION)
    public void updateProfile(com.documind.identity.controller.dto.ProfileUpdateDTO request) {
        if (request == null) throw new ClientException("资料不能为空");
        String id = UserContext.requireUser().getUserId();
        UserDO record = loadById(id);
        var before = cn.hutool.core.bean.BeanUtil.copyProperties(record, UserDO.class);
        String username = StrUtil.trimToNull(request.username());
        if (username == null || username.length() > 64) throw new ClientException("用户名须为 1～64 个字符");
        if (!username.equals(record.getUsername())) {
            ensureNotDefaultAdmin(record);
            if (CommonConstants.DEFAULT_ADMIN_USERNAME.equalsIgnoreCase(username)) throw new ClientException("默认管理员用户名不可用");
            ensureUsernameAvailable(username, record.getId());
        }
        String avatar = StrUtil.trimToNull(request.avatar());
        if (avatar != null && (avatar.length() > 512 || !avatar.matches("https?://[^\\s]+"))) throw new ClientException("头像须为不超过 512 字符的 HTTP(S) 地址");
        record.setUsername(username);
        userMapper.update(null, Wrappers.lambdaUpdate(UserDO.class).eq(UserDO::getId,id)
            .set(UserDO::getUsername,username).set(UserDO::getAvatar,avatar));
        record.setAvatar(avatar);
        audit.put(id, before, record);
    }

    @Override
    public IPage<UserVO> pageQuery(UserPageDTO requestParam) {
        // 关键字可选：为空时去除空白，避免拼出无意义的 LIKE 条件
        String keyword = StrUtil.trimToNull(requestParam.getKeyword());
        // 组装分页对象：current 页码（从 1 开始）、size 每页条数
        Page<UserDO> page = new Page<>(requestParam.getCurrent(), requestParam.getSize());
        IPage<UserDO> result = userMapper.selectPage(
                page,
                Wrappers.lambdaQuery(UserDO.class)
                        // 只查未删除用户
                        .eq(UserDO::getDeleted, 0)
                        // 有关键字时才追加模糊匹配（用户名 OR 角色）
                        .and(StrUtil.isNotBlank(keyword), wrapper -> wrapper
                                .like(UserDO::getUsername, keyword)
                                .or()
                                .like(UserDO::getRole, keyword))
                        // 最近修改的排在前面
                        .orderByDesc(UserDO::getUpdateTime)
        );
        // 把数据库实体转成对外 VO（不含密码等敏感字段）
        return result.convert(this::toVO);
    }

    /**
     * 更新用户信息
     *
     * <p>支持局部更新：请求 DTO 中哪个字段非空就更新哪个字段。更新内容包含用户名、角色、密码、头像。
     *
     * @param id           用户 ID（路径参数）
     * @param requestParam 待更新字段
     * @throws ClientException 请求为空、用户不存在、默认管理员、用户名非法 / 已占用、角色非法或新密码为空时抛出
     */
    @Override
    @LogRecord(type="USER", subType="UPDATE", bizNo="{{#id}}", success="UPDATE USER", fail="业务操作失败", extra=BizChangeLogContext.SNAPSHOT_EXPRESSION)
    public void update(String id, UserUpdateDTO requestParam) {
        Assert.notNull(requestParam, () -> new ClientException("请求不能为空"));
        UserDO record = loadById(id);
        var auditBefore = cn.hutool.core.bean.BeanUtil.copyProperties(record, UserDO.class);
        audit.put(id, record, null);
        // 内置管理员不允许被修改
        ensureNotDefaultAdmin(record);

        // 更新用户名（可选）
        if (requestParam.getUsername() != null) {
            String username = StrUtil.trimToNull(requestParam.getUsername());
            Assert.notBlank(username, () -> new ClientException("用户名不能为空"));
            // 只有名字真正改变时才做占用校验，避免「改自己的名字但不改」时误报重复
            if (!username.equals(record.getUsername())) {
                // 内置管理员名不可占用
                if (CommonConstants.DEFAULT_ADMIN_USERNAME.equalsIgnoreCase(username)) {
                    throw new ClientException("默认管理员用户名不可用");
                }
                // 排除自身后校验唯一性
                ensureUsernameAvailable(username, record.getId());
            }
            record.setUsername(username);
        }

        // 更新角色（可选），非法值抛异常
        if (requestParam.getRole() != null) {
            record.setRole(normalizeRole(requestParam.getRole()));
        }

        // 更新密码（可选）
        if (requestParam.getPassword() != null) {
            String password = StrUtil.trimToNull(requestParam.getPassword());
            Assert.notBlank(password, () -> new ClientException("新密码不能为空"));
            record.setPassword(password);
        }

        // 更新头像（可选）
        if (requestParam.getAvatar() != null) {
            record.setAvatar(StrUtil.trimToNull(requestParam.getAvatar()));
        }

        // 整行更新：实体上所有非空字段都会被写回数据库
        userMapper.updateById(record);
        audit.put(String.valueOf(record.getId()), auditBefore, record);
    }


    /**
     * 删除用户
     *
     * <p>执行逻辑删除（{@code deleted} 置 1），同时注销该用户全部 sa-token 会话，
     * 使其已签发的 token 立即失效，避免「用户已删除但旧 token 仍可访问」的安全漏洞。
     *
     * @param id 用户 ID
     * @throws ClientException 用户不存在或为默认管理员时抛出
     */
    @Override
    @LogRecord(type="USER", subType="DELETE", bizNo="{{#id}}", success="DELETE USER", fail="业务操作失败", extra=BizChangeLogContext.SNAPSHOT_EXPRESSION)
    public void delete(String id) {
        UserDO record = loadById(id);
        audit.put(id, record, null);
        // 内置管理员不允许被删除
        ensureNotDefaultAdmin(record);
        // 逻辑删除：MyBatis-Plus 在 @TableLogic 作用下生成 UPDATE deleted=1
        userMapper.deleteById(record.getId());
        // 注销该账号全部会话，让旧 token 立即失效（loginId 与登录时保持一致）
        StpUtil.logout(record.getId());
    }

    /**
     * 修改当前登录用户密码
     *
     * <p>需先校验旧密码正确，再写入新密码。用户身份从 {@link UserContext} 中读取，
     * 因此本方法只作用于「当前登录者」，无需管理员权限。
     *
     * @param requestParam 旧密码与新密码
     * @throws ClientException 请求为空、当前密码 / 新密码为空、用户不存在或当前密码不正确时抛出
     */
    @Override
    @LogRecord(type="USER", subType="PASSWORD", bizNo="{{#bizChangeBizId}}", success="PASSWORD USER", fail="业务操作失败", extra=BizChangeLogContext.SNAPSHOT_EXPRESSION)
    public void changePassword(ChangePasswordDTO requestParam) {
        Assert.notNull(requestParam, () -> new ClientException("请求不能为空"));
        String current = StrUtil.trimToNull(requestParam.getCurrentPassword());
        String next = StrUtil.trimToNull(requestParam.getNewPassword());
        Assert.notBlank(current, () -> new ClientException("当前密码不能为空"));
        Assert.notBlank(next, () -> new ClientException("新密码不能为空"));

        // 从请求上下文中拿到当前登录用户（由 UserContextInterceptor 在请求入口写入）
        LoginUser loginUser = UserContext.requireUser();
        UserDO record = userMapper.selectOne(
                Wrappers.lambdaQuery(UserDO.class)
                        .eq(UserDO::getId, loginUser.getUserId())
                        .eq(UserDO::getDeleted, 0)
        );
        Assert.notNull(record, () -> new ClientException("用户不存在"));
        // 旧密码校验不通过直接拒绝
        if (!passwordMatches(current, record.getPassword())) {
            throw new ClientException("当前密码不正确");
        }
        record.setPassword(next);
        userMapper.updateById(record);
        audit.put(String.valueOf(record.getId()), null, java.util.Map.of("passwordChanged", true));
        StpUtil.logout(record.getId());
    }

    /**
     * 创建用户（管理员操作）
     *
     * <p>入参校验 → 内置管理员名拦截 → 角色规范化 → 用户名唯一性校验 → 插入数据库。
     * 主键由 MyBatis-Plus {@code ASSIGN_ID} 雪花算法在插入时生成并回填到实体。
     *
     * @param requestParam 用户名、密码、角色、头像
     * @return 新用户 ID
     * @throws ClientException 请求为空、用户名 / 密码为空、占用内置管理员名、角色非法或用户名已存在时抛出
     */
    @Override
    @LogRecord(type="USER", subType="CREATE", bizNo="{{#_ret}}", success="CREATE USER", fail="业务操作失败", extra=BizChangeLogContext.SNAPSHOT_EXPRESSION)
    public String create(UserCreateDTO requestParam) {
        Assert.notNull(requestParam, () -> new ClientException("请求不能为空"));
        String username = StrUtil.trimToNull(requestParam.getUsername());
        String password = StrUtil.trimToNull(requestParam.getPassword());
        String role = StrUtil.trimToNull(requestParam.getRole());
        Assert.notBlank(username, () -> new ClientException("用户名不能为空"));
        Assert.notBlank(password, () -> new ClientException("密码不能为空"));

        // 内置管理员名不可被注册
        if (CommonConstants.DEFAULT_ADMIN_USERNAME.equalsIgnoreCase(username)) {
            throw new ClientException("默认管理员用户名不可用");
        }
        // 角色归一化：不传默认 user，传非法值抛异常
        role = normalizeRole(role);
        ensureUsernameAvailable(username, null);

        UserDO record = UserDO.builder()
                .username(username)
                .password(password)
                .role(role)
                .avatar(StrUtil.trimToNull(requestParam.getAvatar()))
                .build();
        userMapper.insert(record);
        audit.put(String.valueOf(record.getId()), null, record);
        // 插入后雪花主键已回填到实体，转字符串返回给前端
        return String.valueOf(record.getId());
    }

    /**
     * 角色字符串归一化
     *
     * <p>把入参角色值规整为枚举定义的标准值：{@code admin} / {@code user}。
     * 为空时默认普通用户；大小写不敏感；其他值一律视为非法。
     *
     * @param role 原始角色值，可为空
     * @return 标准角色值（{@code admin} / {@code user}）
     * @throws ClientException 角色值不在枚举范围内时抛出
     */
    private String normalizeRole(String role) {
        String value = StrUtil.trimToNull(role);
        if (StrUtil.isBlank(value)) {
            return UserRole.USER.getCode();
        }
        if (UserRole.ADMIN.getCode().equalsIgnoreCase(value)) {
            return UserRole.ADMIN.getCode();
        }
        if (UserRole.USER.getCode().equalsIgnoreCase(value)) {
            return UserRole.USER.getCode();
        }
        throw new ClientException("角色类型不合法");
    }

    /**
     * 校验用户名未被「未删除」用户占用
     *
     * <p>只校验 {@code deleted = 0} 的活跃用户：逻辑删除的记录（{@code deleted = 1}）
     * 不占用名字，允许重新使用。更新场景通过 {@code id} 排除自身，避免「改自己不换名」误判。
     *
     * @param username 待校验用户名
     * @param id       当前用户 ID（创建时为 null；更新时传自身 ID 以排除）
     * @throws ClientException 用户名已被活跃用户占用时抛出
     */
    private void ensureUsernameAvailable(String username, String id) {
        UserDO existing = userMapper.selectOne(
                Wrappers.lambdaQuery(UserDO.class)
                        .eq(UserDO::getUsername, username)
                        .eq(UserDO::getDeleted, 0)
                        // id 非空（更新场景）才追加「排除自身」条件
                        .ne(id != null, UserDO::getId, id)
        );
        if (existing != null) {
            throw new ClientException("用户名已存在");
        }
    }

    /**
     * 校验记录是否为内置管理员，是则拒绝修改 / 删除
     *
     * <p>通过用户名匹配 {@code admin}（大小写不敏感），保证系统永远保留一个可用的超级管理员。
     *
     * @param record 待校验的用户记录
     * @throws ClientException 记录为默认管理员时抛出
     */
    private void ensureNotDefaultAdmin(UserDO record) {
        if (record != null && CommonConstants.DEFAULT_ADMIN_USERNAME.equalsIgnoreCase(record.getUsername())) {
            throw new ClientException("默认管理员不能修改或者删除");
        }
    }

    /**
     * 按 ID 加载未删除用户
     *
     * <p>查询条件显式限定 {@code deleted = 0}，确保操作目标必须是仍可用的用户。
     *
     * @param id 用户 ID
     * @return 未删除的用户记录
     * @throws ClientException 用户不存在（含已被逻辑删除）时抛出
     */
    private UserDO loadById(String id) {
        UserDO user = userMapper.selectOne(
                Wrappers.lambdaQuery(UserDO.class)
                        .eq(UserDO::getId, id)
                        .eq(UserDO::getDeleted, 0)
        );
        Assert.notNull(user, () -> new ClientException("用户不存在"));
        return user;
    }

    /**
     * 密码等值比较
     *
     * <p>当前为明文占位实现，与登录处一致。生产环境必须改为 BCrypt / Argon2 等单向哈希。
     * 空值语义：存储密码为 {@code null} 时，只有输入也为 {@code null} 才算匹配。
     *
     * @param current 用户输入的密码
     * @param right   数据库存储的密码
     * @return 一致返回 true
     */
    private boolean passwordMatches(String current, String right) {
        if (right == null) {
            return current == null;
        }
        return current.equals(right);
    }

    /**
     * 用户实体转视图对象
     *
     * <p>过滤掉 {@code password}、{@code deleted} 等内部字段，只暴露前端需要的安全字段。
     *
     * @param record 数据库实体
     * @return 对外 VO
     */
    private UserVO toVO(UserDO record) {
        return UserVO.builder()
                .id(String.valueOf(record.getId()))
                .username(record.getUsername())
                .role(record.getRole())
                .avatar(record.getAvatar())
                .createTime(record.getCreateTime())
                .updateTime(record.getUpdateTime())
                .build();
    }
}
