package com.documind.identity.controller.dto;

import com.documind.foundation.exceptions.ClientException;
import java.util.Set;

public record UserPreferences(String theme,Integer pageSize) {
    private static final com.fasterxml.jackson.databind.ObjectMapper JSON = new com.fasterxml.jackson.databind.ObjectMapper();
    public static UserPreferences fromStored(String value) {
        if(value==null) return defaults();
        try { return JSON.readValue(value,UserPreferences.class).validated(); }
        catch(Exception invalid) {return defaults();}
    }
    public static UserPreferences defaults() { return new UserPreferences("system",10); }
    public UserPreferences validated() {
        if(theme==null || !Set.of("light","dark","system").contains(theme) || pageSize==null || !Set.of(10,20,50).contains(pageSize))
            throw new ClientException("主题须为浅色、深色或跟随系统，每页条数须为 10、20 或 50");
        return this;
    }
}
