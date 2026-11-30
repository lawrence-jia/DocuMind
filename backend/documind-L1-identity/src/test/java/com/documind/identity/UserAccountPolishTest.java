package com.documind.identity;

import cn.dev33.satoken.stp.StpUtil;
import com.baomidou.mybatisplus.core.MybatisConfiguration;
import com.baomidou.mybatisplus.core.metadata.TableInfoHelper;
import com.baomidou.mybatisplus.core.conditions.update.LambdaUpdateWrapper;
import org.apache.ibatis.builder.MapperBuilderAssistant;
import com.documind.foundation.constants.BizChangeLogContext;
import com.documind.foundation.context.*;
import com.documind.foundation.exceptions.ClientException;
import com.documind.identity.controller.dto.*;
import com.documind.identity.dao.entity.UserDO;
import com.documind.identity.dao.mapper.UserMapper;
import com.documind.identity.service.PasswordService;
import com.documind.identity.service.impl.UserServiceImpl;
import org.junit.jupiter.api.*;
import org.mockito.ArgumentCaptor;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class UserAccountPolishTest {
    private final UserMapper mapper=mock(UserMapper.class);
    private final PasswordService passwords=new PasswordService();
    private final UserServiceImpl service=new UserServiceImpl(mapper,passwords,mock(BizChangeLogContext.class));
    @BeforeEach void setup() {
        TableInfoHelper.initTableInfo(new MapperBuilderAssistant(new MybatisConfiguration(),""),UserDO.class);
        when(mapper.selectOne(any())).thenReturn(UserDO.builder().id("42").username("member").role("user").password("old-password").avatar("https://example.test/avatar.png").build());
        when(mapper.update(isNull(),any())).thenReturn(1);
        UserContext.set(LoginUser.builder().userId("42").username("member").role("user").build());
    }
    @AfterEach void clear() {
        UserContext.clear();
        if (TransactionSynchronizationManager.isSynchronizationActive()) TransactionSynchronizationManager.clearSynchronization();
    }
    @Test void avatarEditDoesNotWriteOldPasswordOrRevokeLogin() {
        var request=new UserUpdateDTO(); request.setAvatar("");
        try(var token=mockStatic(StpUtil.class)) {
            service.update("42",request);
            var captor=ArgumentCaptor.forClass(LambdaUpdateWrapper.class);
            verify(mapper).update(isNull(),captor.capture());
            String sql=captor.getValue().getSqlSet();
            assertFalse(sql.contains("password")); assertTrue(sql.contains("avatar")); token.verifyNoInteractions();
        }
    }
    @Test void resetStoresHashAndRevokesOnlyAfterCommit() {
        var request=new UserUpdateDTO(); request.setPassword("new-password");
        TransactionSynchronizationManager.initSynchronization();
        try(var token=mockStatic(StpUtil.class)) {
            service.update("42",request); token.verifyNoInteractions();
            var captor=ArgumentCaptor.forClass(LambdaUpdateWrapper.class); verify(mapper).update(isNull(),captor.capture());
            assertTrue(captor.getValue().getParamNameValuePairs().values().stream().anyMatch(value->value instanceof String s && passwords.isEncoded(s)));
            for(var callback:TransactionSynchronizationManager.getSynchronizations()) callback.afterCommit();
            token.verify(()->StpUtil.logout("42"));
        }
    }
    @Test void roleChangeRevokesLogin() {
        var request=new UserUpdateDTO(); request.setRole("admin");
        try(var token=mockStatic(StpUtil.class)) { service.update("42",request); token.verify(()->StpUtil.logout("42")); }
    }
    @Test void blankResetIsRejectedInsteadOfErasingPassword() {
        var request=new UserUpdateDTO(); request.setPassword("");
        assertThrows(ClientException.class,()->service.update("42",request)); verify(mapper,never()).update(isNull(),any());
    }
    @Test void reservedDeletedUsernameGetsFriendlyError() {
        when(mapper.countReservedUsername("member",null)).thenReturn(1L);
        var request=new UserCreateDTO(); request.setUsername("member"); request.setPassword("password");
        assertThrows(ClientException.class,()->service.create(request)); verify(mapper,never()).insert(any(UserDO.class));
    }
    @Test void profileCannotAcceptCredentialBearingAvatar() {
        assertThrows(ClientException.class,()->service.updateProfile(new ProfileUpdateDTO("member","https://secret:password@example.test/avatar.png")));
        verify(mapper,never()).update(isNull(),any());
    }
}
