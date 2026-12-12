package com.documind.identity.service;

import com.documind.foundation.database.PageResult;
import com.documind.identity.controller.dto.ChangePasswordDTO;
import com.documind.identity.controller.dto.UserCreateDTO;
import com.documind.identity.controller.dto.UserPageDTO;
import com.documind.identity.controller.dto.UserUpdateDTO;
import com.documind.identity.controller.vo.UserVO;

/**
 * 用户管理服务接口
 *
 * <p>定义用户管理域的对外业务能力，Controller 通过该接口调用而非直接依赖实现类，
 * 便于后续替换实现（如接入 Redis 缓存、引入操作日志等）。
 *
 * <p>角色边界：管理端操作（分页 / 创建 / 修改 / 删除）需管理员权限，由 Controller 层
 * 调用 {@code StpUtil.checkRole("admin")} 把关；修改密码作用于当前登录用户，无需管理员权限。
 */
public interface UserService {
    com.documind.identity.controller.vo.CurrentUserVO currentProfile();
    void updatePreferences(com.documind.identity.controller.dto.UserPreferences preferences);
    void replaceAvatar(String publicUrl,String objectKey);
    void initializeAdminIfEmpty(String password);
    void updateProfile(com.documind.identity.controller.dto.ProfileUpdateDTO request);

    /**
     * 分页查询用户列表
     *
     * @param requestParam 分页参数与可选关键字
     * @return 用户视图对象分页结果
     */
    PageResult<UserVO> pageQuery(UserPageDTO requestParam);

    /**
     * 更新用户信息（局部更新，非空字段生效）
     *
     * @param id           用户 ID
     * @param requestParam 待更新字段
     */
    void update(String id, UserUpdateDTO requestParam);

    /**
     * 删除用户（逻辑删除并注销其会话）
     *
     * @param id 用户 ID
     */
    void delete(String id);

    /**
     * 修改当前登录用户密码
     *
     * @param requestParam 旧密码与新密码
     */
    void changePassword(ChangePasswordDTO requestParam);

    /**
     * 创建用户
     *
     * @param requestParam 用户名、密码、角色、头像
     * @return 新用户 ID
     */
    String create(UserCreateDTO requestParam);
}
