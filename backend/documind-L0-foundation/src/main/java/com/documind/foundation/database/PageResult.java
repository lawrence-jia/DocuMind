package com.documind.foundation.database;

import lombok.Getter;

import java.util.List;
import java.util.function.Function;

/**
 * 统一分页响应模型，保持与原 MyBatis-Plus {@code IPage} 一致的 JSON 字段结构。
 */
@Getter
public class PageResult<T> {
    private final List<T> records;
    private final long total;
    private final long size;
    private final long current;
    private final long pages;

    private PageResult(List<T> records, long total, long current, long size) {
        this.records = records == null ? List.of() : List.copyOf(records);
        this.total = Math.max(0L, total);
        this.size = Math.max(1L, size);
        this.current = Math.max(1L, current);
        this.pages = this.total == 0L ? 0L : (this.total + this.size - 1L) / this.size;
    }

    public static <T> PageResult<T> of(List<T> records, long total, long current, long size) {
        return new PageResult<>(records, total, current, size);
    }

    public static <T> PageResult<T> empty(long current, long size) {
        return new PageResult<>(List.of(), 0L, current, size);
    }

    public <R> PageResult<R> map(Function<? super T, ? extends R> mapper) {
        List<R> mapped = records.stream().<R>map(mapper).toList();
        return new PageResult<>(mapped, total, current, size);
    }
}
