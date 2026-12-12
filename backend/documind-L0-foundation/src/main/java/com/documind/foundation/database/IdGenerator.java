package com.documind.foundation.database;

import cn.hutool.core.util.IdUtil;

/**
 * 分布式雪花 ID 生成器（替代 MyBatis-Plus {@code ASSIGN_ID}）。
 */
public final class IdGenerator {
    private IdGenerator() {}

    public static long nextId() {
        return IdUtil.getSnowflakeNextId();
    }

    public static String nextIdStr() {
        return IdUtil.getSnowflakeNextIdStr();
    }
}
