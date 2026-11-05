package com.documind.identity.controller.dto;

/** 自助资料只允许更新用户名和头像，不接受角色、密码和用户 ID。 */
public record ProfileUpdateDTO(String username, String avatar) { }
