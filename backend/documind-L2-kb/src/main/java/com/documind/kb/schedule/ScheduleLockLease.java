package com.documind.kb.schedule;

/**
 * 调度锁租约记录对象（严格对齐 Ragent ScheduleLockLease）
 */
public record ScheduleLockLease(String scheduleId, String lockToken) {
}
