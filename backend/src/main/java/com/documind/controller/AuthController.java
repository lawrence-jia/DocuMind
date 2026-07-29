package com.documind.controller;

import com.documind.common.dto.Response;
import com.documind.common.dto.LoginRequest;
import com.documind.common.dto.LoginResponse;
import com.documind.service.AuthService;
import jakarta.validation.Valid;
import org.springframework.web.bind.annotation.*;

@RestController
@RequestMapping("/auth")
public class AuthController {

    private final AuthService authService;

    public AuthController(AuthService authService) {
        this.authService = authService;
    }

    @PostMapping("/login")
    public Response<LoginResponse> login(@Valid @RequestBody LoginRequest request) {
        return Response.success(authService.login(request));
    }

    @PostMapping("/logout")
    public Response<Void> logout() {
        authService.logout();
        return Response.success("登出成功", null);
    }

    @GetMapping("/me")
    public Response<LoginResponse> me() {
        return Response.success(authService.getCurrentUser());
    }
}
