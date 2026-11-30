package com.documind.rag.trace;

import java.util.List;

/** 与前端 {@code PageResult<T>} 对齐的分页结构。 */
public record PageResult<T>(List<T> records, long total, int size, int current, int pages) { }
