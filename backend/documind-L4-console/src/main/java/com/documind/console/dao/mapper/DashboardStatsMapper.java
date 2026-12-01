package com.documind.console.dao.mapper;

import org.apache.ibatis.annotations.Param;

import java.sql.Timestamp;
import java.util.List;

public interface DashboardStatsMapper {
    CountPair countUsers(Window window);

    CountPair countActiveUsers(Window window);

    CountPair countSessions(Window window);

    CountPair countPeriodSessions(Window window);

    CountPair countMessages(Window window);

    CountPair countPeriodMessages(Window window);

    CountPair countKnowledgeBases(Window window);

    CountPair countDocuments(Window window);

    TaskStats selectTaskStats(Window window);

    List<SessionBucket> selectSessionBuckets(@Param("window") Window window, @Param("bucketSeconds") long bucketSeconds);

    List<MessageBucket> selectMessageBuckets(@Param("window") Window window, @Param("bucketSeconds") long bucketSeconds);

    List<TaskBucket> selectTaskBuckets(@Param("window") Window window, @Param("bucketSeconds") long bucketSeconds);

    FeedbackCounts countFeedback();

    List<FeedbackRow> selectFeedback(@Param("offset") long offset, @Param("size") long size);

    record FeedbackCounts(long likes, long dislikes) { }

    record FeedbackRow(String id, String messageId, int vote, Timestamp votedAt) { }

    record Window(Timestamp previous, Timestamp start, Timestamp end) { }

    record CountPair(long currentCount, long previousCount) { }

    record TaskStats(long total, long successes, long failures, Double avgMs, Double p95Ms, long slow) { }

    record SessionBucket(int bucket, long sessions) { }

    record MessageBucket(int bucket, long messages, long activeUsers) { }

    record TaskBucket(int bucket, long total, long failures, Double avgMs, long slow) { }
}
