package com.documind.service;

import com.documind.common.dto.LoginRequest;
import com.documind.common.dto.LoginResponse;
import org.springframework.stereotype.Service;

@Service
public class AuthService {

    public LoginResponse login(LoginRequest request) {
        // TODO: 实现登录逻辑
        return new LoginResponse("1", request.getUsername(), "user", "mock-jwt-token");
    }

    public void logout() {
        // TODO: 实现登出逻辑
    }

    public LoginResponse getCurrentUser() {
        // TODO: 实现获取当前用户逻辑
        return new LoginResponse("1", "admin", "admin", "mock-jwt-token");
    }
}
