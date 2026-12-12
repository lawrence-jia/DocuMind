package com.documind.identity.service.impl;

import cn.dev33.satoken.stp.StpUtil;
import cn.hutool.core.bean.BeanUtil;
import cn.hutool.core.util.StrUtil;
import com.documind.foundation.constants.*;
import com.documind.foundation.context.UserContext;
import com.documind.foundation.database.PageResult;
import com.documind.foundation.exceptions.ClientException;
import com.documind.identity.controller.dto.*;
import com.documind.identity.controller.vo.UserVO;
import com.documind.identity.dao.entity.UserDO;
import com.documind.identity.dao.mapper.UserMapper;
import com.documind.identity.enums.UserRole;
import com.documind.identity.service.PasswordService;
import com.documind.identity.service.UserService;
import com.mzt.logapi.starter.annotation.LogRecord;
import lombok.RequiredArgsConstructor;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import java.net.URI;
import java.util.Map;
import java.util.Objects;

@Service
@RequiredArgsConstructor
public class UserServiceImpl implements UserService {
    private final UserMapper userMapper;
    private final PasswordService passwords;
    private final BizChangeLogContext audit;
    private static final com.fasterxml.jackson.databind.ObjectMapper PREFERENCES_JSON = new com.fasterxml.jackson.databind.ObjectMapper();

    @Override
    public com.documind.identity.controller.vo.CurrentUserVO currentProfile() {
        var user=userMapper.selectById(UserContext.requireUser().getUserId());
        if(user==null) throw new com.documind.foundation.exceptions.UnauthenticatedException();
        UserPreferences preferences=UserPreferences.fromStored(user.getPreferences());
        String image=StrUtil.isBlank(user.getAvatar())?CommonConstants.DEFAULT_AVATAR_URL:user.getAvatar();
        return new com.documind.identity.controller.vo.CurrentUserVO(user.getId(),user.getUsername(),user.getRole(),image,preferences);
    }

    @Override
    @Transactional(rollbackFor = Exception.class)
    @LogRecord(type="USER", subType="UPDATE", bizNo=BizChangeLogContext.BIZ_ID_EXPRESSION, success="更新个人偏好", fail="更新偏好失败", extra=BizChangeLogContext.SNAPSHOT_EXPRESSION)
    public void updatePreferences(UserPreferences preferences) {
        if(preferences==null) throw new ClientException("偏好不能为空");
        preferences.validated(); String id=UserContext.requireUser().getUserId();var before=lockUser(id);
        try {
            String value=PREFERENCES_JSON.writeValueAsString(preferences);
            requireUpdated(userMapper.updatePreferences(id, value));
            audit.put(id,UserPreferences.fromStored(before.getPreferences()),preferences);
        } catch(com.fasterxml.jackson.core.JsonProcessingException impossible) {throw new IllegalStateException("偏好序列化失败");}
    }

    @Override
    @Transactional(rollbackFor = Exception.class)
    @LogRecord(type="USER", subType="UPDATE", bizNo=BizChangeLogContext.BIZ_ID_EXPRESSION, success="更新个人头像", fail="更新头像失败", extra=BizChangeLogContext.SNAPSHOT_EXPRESSION)
    public void replaceAvatar(String publicUrl,String objectKey) {
        String id=UserContext.requireUser().getUserId();var user=lockUser(id);var before=BeanUtil.copyProperties(user,UserDO.class);
        if(objectKey!=null && !objectKey.matches("avatars/"+id+"/[a-f0-9-]{36}\\.png")) throw new ClientException("头像资源归属无效");
        if((publicUrl==null)!=(objectKey==null)) throw new ClientException("头像资源不完整");
        String image=avatar(publicUrl);
        requireUpdated(userMapper.updateAvatar(id, image, objectKey));
        user.setAvatar(image);user.setAvatarKey(objectKey);audit.put(id,before,user);
    }

    @Override
    @Transactional(rollbackFor = Exception.class)
    @LogRecord(type="USER", subType="CREATE", bizNo=BizChangeLogContext.BIZ_ID_EXPRESSION, success="初始化管理员", fail="初始化管理员失败", extra=BizChangeLogContext.SNAPSHOT_EXPRESSION)
    public void initializeAdminIfEmpty(String password) {
        userMapper.lockBootstrap();
        if(userMapper.countAllAccounts()!=0) return;
        if(password==null || password.isBlank()) throw new ClientException("首次部署必须设置 APP_ADMIN_PASSWORD（8～64 字符，UTF-8 最多 72 字节）");
        var user=UserDO.builder().username(CommonConstants.DEFAULT_ADMIN_USERNAME).password(passwords.encodeNew(password))
                .role(UserRole.ADMIN.getCode()).deleted(0).build();
        userMapper.insert(user);audit.put(user.getId(),null,user);
    }

    @Override
    public PageResult<UserVO> pageQuery(UserPageDTO request) {
        if (request == null || request.getCurrent() < 1 || request.getSize() < 1 || request.getSize() > 100
                || (request.getCurrent() - 1) > Integer.MAX_VALUE / request.getSize()) throw new ClientException("分页参数无效");
        String keyword = StrUtil.trimToNull(request.getKeyword());
        if (keyword != null && keyword.length() > 128) throw new ClientException("搜索词最多 128 个字符");
        return userMapper.findPage(request.getCurrent(), request.getSize(), keyword).map(this::toVO);
    }

    @Override
    @Transactional(rollbackFor = Exception.class)
    @LogRecord(type="USER", subType="CREATE", bizNo=BizChangeLogContext.BIZ_ID_EXPRESSION, success="创建用户", fail="创建用户失败", extra=BizChangeLogContext.SNAPSHOT_EXPRESSION)
    public String create(UserCreateDTO request) {
        if (request == null) throw new ClientException("用户信息不能为空");
        String name = username(request.getUsername());
        rejectReservedName(name);
        ensureUsernameAvailable(name, null);
        var user = UserDO.builder().username(name).password(passwords.encodeNew(request.getPassword()))
                .role(role(request.getRole())).avatar(avatar(request.getAvatar())).build();
        try { userMapper.insert(user); }
        catch (DuplicateKeyException conflict) { throw new ClientException("用户名已存在或被历史账号保留"); }
        audit.put(user.getId(), null, user);
        return user.getId();
    }

    @Override
    @Transactional(rollbackFor = Exception.class)
    @LogRecord(type="USER", subType="UPDATE", bizNo="{{#id}}", success="修改用户资料", fail="修改用户失败", extra=BizChangeLogContext.SNAPSHOT_EXPRESSION)
    public void update(String id, UserUpdateDTO request) {
        if (request == null) throw new ClientException("用户信息不能为空");
        var user = lockUser(id);
        ensureNotDefaultAdmin(user);
        var before = BeanUtil.copyProperties(user, UserDO.class);
        String nextUsername = null, nextRole = null, encodedPassword = null, nextAvatar = null;
        boolean changed = false, revoke = false, updateAvatar = false, clearAvatarKey = false;
        if (request.getUsername() != null) {
            nextUsername = username(request.getUsername()); rejectReservedName(nextUsername); ensureUsernameAvailable(nextUsername, id);
            user.setUsername(nextUsername); changed = true;
        }
        if (request.getRole() != null) {
            nextRole = role(request.getRole()); revoke = !Objects.equals(nextRole, user.getRole());
            user.setRole(nextRole); changed = true;
        }
        if (request.getPassword() != null) {
            encodedPassword = passwords.encodeNew(request.getPassword());
            user.setPassword(encodedPassword); changed = true; revoke = true;
        }
        if (request.getAvatar() != null) {
            nextAvatar = avatar(request.getAvatar());
            clearAvatarKey = !Objects.equals(nextAvatar, user.getAvatar());
            if (clearAvatarKey) {
                user.setAvatarKey(null);
            }
            user.setAvatar(nextAvatar); updateAvatar = true; changed = true;
        }
        if (!changed) throw new ClientException("请提供需要修改的资料");
        try {
            requireUpdated(userMapper.updateAdminFields(
                    id, nextUsername, nextRole, encodedPassword, updateAvatar, nextAvatar, clearAvatarKey));
        } catch (DuplicateKeyException conflict) {
            throw new ClientException("用户名已存在或被历史账号保留");
        }
        audit.put(id, before, user);
        if (revoke) invalidateAfterCommit(id);
    }

    @Override
    @Transactional(rollbackFor = Exception.class)
    @LogRecord(type="USER", subType="UPDATE", bizNo=BizChangeLogContext.BIZ_ID_EXPRESSION, success="更新个人资料", fail="更新个人资料失败", extra=BizChangeLogContext.SNAPSHOT_EXPRESSION)
    public void updateProfile(ProfileUpdateDTO request) {
        if (request == null) throw new ClientException("资料不能为空");
        String id = UserContext.requireUser().getUserId();
        var user = lockUser(id); var before = BeanUtil.copyProperties(user,UserDO.class);
        String name = username(request.username());
        if (!name.equals(user.getUsername())) { ensureNotDefaultAdmin(user); rejectReservedName(name); ensureUsernameAvailable(name,id); }
        String image = avatar(request.avatar());
        boolean clearAvatarKey = !Objects.equals(image, user.getAvatar());
        if (clearAvatarKey) {
            user.setAvatarKey(null);
        }
        try { requireUpdated(userMapper.updateProfile(id, name, image, clearAvatarKey)); }
        catch (DuplicateKeyException conflict) { throw new ClientException("用户名已存在或被历史账号保留"); }
        user.setUsername(name); user.setAvatar(image); audit.put(id,before,user);
    }

    @Override
    @Transactional(rollbackFor = Exception.class)
    @LogRecord(type="USER", subType="PASSWORD", bizNo=BizChangeLogContext.BIZ_ID_EXPRESSION, success="修改个人密码", fail="修改密码失败", extra=BizChangeLogContext.SNAPSHOT_EXPRESSION)
    public void changePassword(ChangePasswordDTO request) {
        if (request == null) throw new ClientException("请输入当前密码和新密码");
        String id=UserContext.requireUser().getUserId(); var user=lockUser(id);
        if (!passwords.matches(request.getCurrentPassword(),user.getPassword())) throw new ClientException("当前密码不正确");
        String encoded=passwords.encodeNew(request.getNewPassword());
        requireUpdated(userMapper.updatePassword(id, encoded));
        audit.put(id,null,Map.of("passwordChanged",true)); invalidateAfterCommit(id);
    }

    @Override
    @Transactional(rollbackFor = Exception.class)
    @LogRecord(type="USER", subType="DELETE", bizNo="{{#id}}", success="删除用户", fail="删除用户失败", extra=BizChangeLogContext.SNAPSHOT_EXPRESSION)
    public void delete(String id) {
        var user=lockUser(id); ensureNotDefaultAdmin(user);
        requireUpdated(userMapper.softDeleteById(id)); audit.put(id,user,null); invalidateAfterCommit(id);
    }

    private UserDO lockUser(String id) {
        var user = userMapper.lockById(id);
        if (user==null) throw new ClientException("用户不存在"); return user;
    }
    private void invalidateAfterCommit(String id) {
        if (TransactionSynchronizationManager.isSynchronizationActive()) {
            TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
                @Override public void afterCommit() { StpUtil.logout(id); }
            });
        } else StpUtil.logout(id);
    }
    private void requireUpdated(int rows) { if (rows!=1) throw new ClientException("用户信息已变化，请刷新后重试"); }
    private String username(String value) {
        String name=StrUtil.trimToNull(value);
        if (name==null || name.length()>64) throw new ClientException("用户名须为 1～64 个字符"); return name;
    }
    private String avatar(String value) {
        String image=StrUtil.trimToNull(value); if (image==null) return null;
        try {
            URI uri=URI.create(image);
            if (image.length()>512 || !("http".equalsIgnoreCase(uri.getScheme()) || "https".equalsIgnoreCase(uri.getScheme()))
                    || uri.getHost()==null || uri.getUserInfo()!=null) throw new IllegalArgumentException();
        } catch (IllegalArgumentException invalid) { throw new ClientException("头像须为不含账号凭据、最多 512 字符的 HTTP(S) 地址"); }
        return image;
    }
    private String role(String value) {
        String role=StrUtil.trimToNull(value);
        if (role==null || UserRole.USER.getCode().equalsIgnoreCase(role)) return UserRole.USER.getCode();
        if (UserRole.ADMIN.getCode().equalsIgnoreCase(role)) return UserRole.ADMIN.getCode();
        throw new ClientException("角色类型不合法");
    }
    private void rejectReservedName(String name) {
        if (CommonConstants.DEFAULT_ADMIN_USERNAME.equalsIgnoreCase(name)) throw new ClientException("默认管理员用户名不可用");
    }
    private void ensureNotDefaultAdmin(UserDO user) {
        if (CommonConstants.DEFAULT_ADMIN_USERNAME.equalsIgnoreCase(user.getUsername())) throw new ClientException("默认管理员不能修改或者删除");
    }
    private void ensureUsernameAvailable(String name,String excludingId) {
        if (userMapper.countReservedUsername(name,excludingId)>0) throw new ClientException("用户名已存在或被历史账号保留");
    }
    private UserVO toVO(UserDO user) {
        return UserVO.builder().id(user.getId()).username(user.getUsername()).role(user.getRole()).avatar(user.getAvatar())
                .createTime(user.getCreateTime()).updateTime(user.getUpdateTime()).build();
    }
}
