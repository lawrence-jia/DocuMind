package com.documind.common.dto;

import lombok.AllArgsConstructor;
import lombok.Data;

import java.util.List;

@Data
@AllArgsConstructor
public class PageResult<T> {
    private List<T> records;
    private long total;
    private long size;
    private long current;
    private long pages;

    public static <T> PageResult<T> of(List<T> records, long total, long size, long current) {
        long pages = (total + size - 1) / size;
        return new PageResult<>(records, total, size, current, pages);
    }
}
