package com.documind.common.dto;

import lombok.AllArgsConstructor;
import lombok.Data;

@Data
@AllArgsConstructor
public class Response<T> {
    private String code;
    private String message;
    private T data;

    public static <T> Response<T> success(T data) {
        return new Response<>("0", "success", data);
    }

    public static <T> Response<T> success(String message, T data) {
        return new Response<>("0", message, data);
    }

    public static <T> Response<T> error(String code, String message) {
        return new Response<>(code, message, null);
    }

    public static <T> Response<T> error(String message) {
        return new Response<>("500", message, null);
    }
}
