package com.documind.identity.service.impl;

import cn.dev33.satoken.stp.StpUtil;
import cn.hutool.core.util.StrUtil;
import com.baomidou.mybatisplus.core.toolkit.Wrappers;
import com.documind.identity.controller.dto.LoginDTO;
import com.documind.identity.controller.vo.LoginVO;
import com.documind.identity.dao.entity.UserDO;
import com.documind.identity.dao.mapper.UserMapper;
import com.documind.identity.service.AuthService;
import com.documind.identity.service.PasswordService;
import com.documind.foundation.constants.CommonConstants;
import com.documind.foundation.exceptions.ClientException;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Service
@RequiredArgsConstructor
public class AuthServiceImpl implements AuthService {
    private final UserMapper userMapper;
    private final PasswordService passwords;

    /** 与账号重置共用用户行锁；旧明文仅在成功验证后条件升级。 */
    @Override
    @Transactional(rollbackFor = Exception.class)
    public LoginVO login(LoginDTO request) {
        if (request == null) throw new ClientException("请输入用户名和密码");

        String username = StrUtil.trimToNull(request.getUsername());
        String raw = request.getPassword();

        if (username == null || username.length() > 64 || raw == null || raw.isBlank() || raw.length() > 1024)
            throw new ClientException("用户名或密码不正确");

        UserDO user = userMapper.selectOne(Wrappers.lambdaQuery(UserDO.class)
                .eq(UserDO::getUsername, username).eq(UserDO::getDeleted, 0).last("FOR UPDATE"));

        if (user == null || !passwords.matches(raw, user.getPassword())) throw new ClientException("用户名或密码不正确");
        if (!passwords.isEncoded(user.getPassword())) {
            if (userMapper.upgradePassword(user.getId(), user.getPassword(), passwords.encodeLegacy(raw)) != 1) {
                user = userMapper.selectById(user.getId());
                if (user == null || !passwords.matches(raw, user.getPassword())) throw new ClientException("账号信息已变化，请重新登录");
            }
        }
        if (user.getId() == null) throw new ClientException("用户状态异常");

        StpUtil.login(user.getId());
        String avatar = StrUtil.isBlank(user.getAvatar()) ? CommonConstants.DEFAULT_AVATAR_URL : user.getAvatar();
        return new LoginVO(user.getId(), user.getRole(), StpUtil.getTokenValue(), avatar,com.documind.identity.controller.dto.UserPreferences.fromStored(user.getPreferences()));
    }

    @Override public void logout() { StpUtil.logout(); }
}
