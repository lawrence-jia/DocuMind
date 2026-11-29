package com.documind.app;

import com.documind.identity.service.UserService;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.ApplicationRunner;
import org.springframework.stereotype.Component;

@Component
public class InitialAdminRunner implements ApplicationRunner {
    private final UserService users;
    private final String initialPassword;
    public InitialAdminRunner(UserService users,@Value("${documind.bootstrap.admin-password:${APP_ADMIN_PASSWORD:}}") String password) {
        this.users=users;this.initialPassword=password;
    }
    @Override public void run(ApplicationArguments args) { users.initializeAdminIfEmpty(initialPassword); }
}
