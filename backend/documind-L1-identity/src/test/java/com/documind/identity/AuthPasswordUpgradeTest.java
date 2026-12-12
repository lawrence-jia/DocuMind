package com.documind.identity;

import cn.dev33.satoken.stp.StpUtil;
import com.documind.identity.controller.dto.LoginDTO;
import com.documind.identity.dao.entity.UserDO;
import com.documind.identity.dao.mapper.UserMapper;
import com.documind.identity.service.PasswordService;
import com.documind.identity.service.impl.AuthServiceImpl;
import com.documind.foundation.exceptions.ClientException;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class AuthPasswordUpgradeTest {
    private LoginDTO login(String raw) { var dto=new LoginDTO(); dto.setUsername(" admin "); dto.setPassword(raw); return dto; }
    private UserDO user(String password) { return UserDO.builder().id("42").username("admin").password(password).role("admin").deleted(0).build(); }
    @Test void upgradesOnlyAfterCorrectLegacyPassword() {
        var mapper=mock(UserMapper.class); var passwords=new PasswordService();
        when(mapper.findByUsername("admin")).thenReturn(user("admin"));
        when(mapper.lockById("42")).thenReturn(user("admin"));
        when(mapper.upgradePassword(eq("42"),eq("admin"),anyString())).thenReturn(1);
        try (var token=mockStatic(StpUtil.class)) {
            token.when(StpUtil::getTokenValue).thenReturn("test-token");
            var result=new AuthServiceImpl(mapper,passwords).login(login("admin"));
            assertEquals("42",result.getUserId());
            verify(mapper).upgradePassword(eq("42"),eq("admin"),argThat(hash->passwords.isEncoded(hash) && passwords.matches("admin",hash)));
            token.verify(()->StpUtil.login("42"));
        }
    }
    @Test void wrongPasswordCannotTriggerUpgradeOrLogin() {
        var mapper=mock(UserMapper.class); when(mapper.findByUsername("admin")).thenReturn(user("admin"));
        try (var token=mockStatic(StpUtil.class)) {
            assertThrows(ClientException.class,()->new AuthServiceImpl(mapper,new PasswordService()).login(login("wrong")));
            verify(mapper,never()).upgradePassword(any(),any(),any()); token.verifyNoInteractions();
        }
    }
    @Test void concurrentResetCannotBeOverwrittenByUpgrade() {
        var mapper=mock(UserMapper.class); var passwords=new PasswordService();
        when(mapper.findByUsername("admin")).thenReturn(user("admin"));
        when(mapper.lockById("42")).thenReturn(user("admin"));
        when(mapper.upgradePassword(any(),any(),any())).thenReturn(0);
        when(mapper.selectById("42")).thenReturn(user(passwords.encodeNew("reset-password")));
        try (var token=mockStatic(StpUtil.class)) {
            assertThrows(ClientException.class,()->new AuthServiceImpl(mapper,passwords).login(login("admin")));
            token.verifyNoInteractions();
        }
    }
    @Test void hashedPasswordDoesNotWriteAgain() {
        var mapper=mock(UserMapper.class); var passwords=new PasswordService();
        when(mapper.findByUsername("admin")).thenReturn(user(passwords.encodeNew("password")));
        try (var token=mockStatic(StpUtil.class)) {
            new AuthServiceImpl(mapper,passwords).login(login("password"));
            verify(mapper,never()).upgradePassword(any(),any(),any());
        }
    }
}
