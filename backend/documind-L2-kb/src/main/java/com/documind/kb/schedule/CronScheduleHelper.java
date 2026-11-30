package com.documind.kb.schedule;

import org.springframework.scheduling.support.CronExpression;
import org.springframework.util.StringUtils;

import java.time.Duration;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.util.Date;

/**
 * Cron 工具类
 * 秒	[0,59]
 * 分	[0,59]
 * 时	[0,23]
 * 日	[1,31]
 * 月	[1,12]（或 JAN~DEC）
 * 周	[0,7]（0 和 7 都是周日）
 * Spring CronExpression 使用上述六个字段，不支持年份字段。
 *
 *
 *
 */
public final class CronScheduleHelper {
    private CronScheduleHelper(){}

    // 计算 from 之后的 cron 下一次的响铃时间
    public static Date nextRunTime(String cron, Date from){
        if (!StringUtils.hasText(cron) || from == null) {
            return null;
        }
        // spring 提供的解析器，把字符串解析成 cron 对象
        CronExpression expression = CronExpression.parse(cron.trim());
        //根据机器的默认时区，把 Date 绝对点换算成LocalDateTime日历
        LocalDateTime fromTime = LocalDateTime.ofInstant(from.toInstant(), ZoneId.systemDefault());
        LocalDateTime next = expression.next(fromTime);
        if(next == null){
            return null;
        }
        // 将 LocalDateTime 转换成 Date 返回
        return Date.from(next.atZone(ZoneId.systemDefault()).toInstant());
    }

    public static Date newRunTime(String cron, Date from){
        return nextRunTime(cron, from);
    }

    // 判断 cron 定时的间隔是否小于 minSeconds
    public static boolean isIntervalLessThan(String cron, Date from, long minSeconds){
        if (!StringUtils.hasText(cron) || from == null) {
            return true;
        }
        CronExpression expression = CronExpression.parse(cron.trim());
        LocalDateTime fromTime = LocalDateTime.ofInstant(from.toInstant(), ZoneId.systemDefault());
        LocalDateTime first = expression.next(fromTime);
        if (first == null) {
            return true;
        }
        // 多检查相邻的几个触发点，避免当前时间刚好跨过短间隔而漏判，例如每小时第 0、1 秒。
        for (int i = 0; i < 3; i++) {
            LocalDateTime second = expression.next(first);
            if (second == null || Duration.between(first, second).getSeconds() < minSeconds) return true;
            first = second;
        }
        return false;
    }
}
