package com.documind.console.profile;

import com.documind.foundation.dto.*;
import com.documind.identity.controller.vo.CurrentUserVO;
import com.documind.identity.service.UserService;
import lombok.RequiredArgsConstructor;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.multipart.MultipartFile;

@RestController
@RequiredArgsConstructor
public class AvatarController {
    private final AvatarService avatars;
    private final UserService users;
    @PostMapping(value="/user/avatar",consumes="multipart/form-data")
    public Result<CurrentUserVO> upload(@RequestPart("file") MultipartFile file) {
        avatars.upload(file);return Results.success(users.currentProfile());
    }
    @DeleteMapping("/user/avatar")
    public Result<CurrentUserVO> reset() {avatars.reset();return Results.success(users.currentProfile());}
}
