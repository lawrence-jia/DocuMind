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
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.Duration;

@Slf4j
@Service
public class AuthServiceImpl implements AuthService {
    private static final String LOGIN_FAIL_KEY_PREFIX = "auth:login:fail:";
    private static final int MAX_LOGIN_FAILURES = 10;
    private static final Duration LOGIN_FAIL_WINDOW = Duration.ofMinutes(5);

    private final UserMapper userMapper;
    private final PasswordService passwords;
    private final StringRedisTemplate redis;
    private final TransactionTemplate txTemplate;

    public AuthServiceImpl(UserMapper userMapper, PasswordService passwords) {
        this(userMapper, passwords, null, null);
    }

    @Autowired
    public AuthServiceImpl(
            UserMapper userMapper,
            PasswordService passwords,
            ObjectProvider<StringRedisTemplate> redisProvider,
            ObjectProvider<PlatformTransactionManager> txManagerProvider) {
        this.userMapper = userMapper;
        this.passwords = passwords;
        this.redis = redisProvider != null ? redisProvider.getIfAvailable() : null;
        PlatformTransactionManager txManager = txManagerProvider != null ? txManagerProvider.getIfAvailable() : null;
        this.txTemplate = txManager != null ? new TransactionTemplate(txManager) : null;
    }

    /** 先在无锁下完成 BCrypt 校验与限流检查，仅在需要升级旧明文密码时开启事务加行锁。 */
    @Override
    public LoginVO login(LoginDTO request) {
        if (request == null) throw new ClientException("请输入用户名和密码");

        String username = StrUtil.trimToNull(request.getUsername());
        String raw = request.getPassword();

        if (username == null || username.length() > 64 || raw == null || raw.isBlank() || raw.length() > 1024)
            throw new ClientException("用户名或密码不正确");

        if (isRateLimited(username)) {
            throw new ClientException("登录失败次数过多，请稍后再试");
        }

        UserDO user = userMapper.selectOne(Wrappers.lambdaQuery(UserDO.class)
                .eq(UserDO::getUsername, username).eq(UserDO::getDeleted, 0));

        if (user == null || !passwords.matches(raw, user.getPassword())) {
            recordLoginFailure(username);
            throw new ClientException("用户名或密码不正确");
        }
        clearLoginFailures(username);

        if (!passwords.isEncoded(user.getPassword())) {
            upgradeLegacyPassword(user, raw);
        }
        if (user.getId() == null) throw new ClientException("用户状态异常");

        StpUtil.login(user.getId());
        String avatar = StrUtil.isBlank(user.getAvatar()) ? CommonConstants.DEFAULT_AVATAR_URL : user.getAvatar();
        return new LoginVO(user.getId(), user.getRole(), StpUtil.getTokenValue(), avatar,com.documind.identity.controller.dto.UserPreferences.fromStored(user.getPreferences()));
    }

    private void upgradeLegacyPassword(UserDO initialUser, String raw) {
        Runnable action = () -> {
            UserDO locked = userMapper.selectOne(Wrappers.lambdaQuery(UserDO.class)
                    .eq(UserDO::getId, initialUser.getId())
                    .eq(UserDO::getDeleted, 0)
                    .last("FOR UPDATE"));
            if (locked == null) {
                throw new ClientException("账号信息已变化，请重新登录");
            }
            if (passwords.isEncoded(locked.getPassword())) {
                if (!passwords.matches(raw, locked.getPassword())) {
                    throw new ClientException("账号信息已变化，请重新登录");
                }
                return;
            }
            if (userMapper.upgradePassword(locked.getId(), locked.getPassword(), passwords.encodeLegacy(raw)) != 1) {
                UserDO latest = userMapper.selectById(locked.getId());
                if (latest == null || !passwords.matches(raw, latest.getPassword())) {
                    throw new ClientException("账号信息已变化，请重新登录");
                }
            }
        };
        if (txTemplate != null) {
            txTemplate.executeWithoutResult(status -> action.run());
        } else {
            action.run();
        }
    }

    private boolean isRateLimited(String username) {
        if (redis == null) return false;
        try {
            String count = redis.opsForValue().get(LOGIN_FAIL_KEY_PREFIX + username);
            return count != null && Long.parseLong(count) >= MAX_LOGIN_FAILURES;
        } catch (Exception ignored) {
            return false;
        }
    }

    private void recordLoginFailure(String username) {
        if (redis == null) return;
        try {
            String key = LOGIN_FAIL_KEY_PREFIX + username;
            Long failures = redis.opsForValue().increment(key);
            if (failures != null && failures == 1L) {
                redis.expire(key, LOGIN_FAIL_WINDOW);
            }
        } catch (Exception e) {
            log.debug("Failed to record login failure counter: {}", e.getMessage());
        }
    }

    private void clearLoginFailures(String username) {
        if (redis == null) return;
        try {
            redis.delete(LOGIN_FAIL_KEY_PREFIX + username);
        } catch (Exception ignored) {
            // 清理失败不影响登录主流程
        }
    }

    @Override public void logout() { StpUtil.logout(); }
}
