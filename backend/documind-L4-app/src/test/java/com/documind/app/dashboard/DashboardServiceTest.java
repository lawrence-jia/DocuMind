package com.documind.app.dashboard;

import cn.dev33.satoken.stp.StpUtil;
import com.documind.app.dashboard.controller.DashboardController;
import com.documind.app.dashboard.dao.mapper.DashboardStatsMapper;
import com.documind.app.dashboard.service.DashboardService;
import com.documind.foundation.exceptions.ClientException;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.mockito.MockedStatic;
import org.redisson.api.RBucket;
import org.redisson.api.RedissonClient;
import org.redisson.client.codec.StringCodec;

import java.util.Map;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class DashboardServiceTest {
    @Test void everyEndpointChecksAdminBeforeAccess() {
        DashboardService service = mock(DashboardService.class);
        DashboardController controller = new DashboardController(service);
        try (MockedStatic<StpUtil> auth = mockStatic(StpUtil.class)) {
            auth.when(() -> StpUtil.checkRole("admin")).thenThrow(new IllegalStateException("not admin"));
            assertThrows(IllegalStateException.class, () -> controller.overview("24h"));
            assertThrows(IllegalStateException.class, () -> controller.performance("24h"));
            assertThrows(IllegalStateException.class, () -> controller.trends("sessions", "24h", "hour"));
            auth.verify(() -> StpUtil.checkRole("admin"), times(3));
            verifyNoInteractions(service);
        }
    }

    @Test void rejectsUntrustedInputsBeforeCacheOrSql() {
        DashboardStatsMapper stats = mock(DashboardStatsMapper.class);
        RedissonClient redis = mock(RedissonClient.class);
        DashboardService service = new DashboardService(stats, redis, new ObjectMapper());
        assertThrows(ClientException.class, () -> service.overview("24h'; DROP TABLE t_user;--"));
        assertThrows(ClientException.class, () -> service.trends("sessions;--", "24h", "hour"));
        assertThrows(ClientException.class, () -> service.trends("sessions", "24h", "day;--"));
        verifyNoInteractions(stats, redis);
    }

    @Test void databaseFailureNeverCachesIncompleteSnapshot() {
        DashboardStatsMapper stats = mock(DashboardStatsMapper.class);
        RedissonClient redis = mock(RedissonClient.class);
        @SuppressWarnings("unchecked") RBucket<String> bucket = mock(RBucket.class);
        when(redis.<String>getBucket(anyString(), eq(StringCodec.INSTANCE))).thenReturn(bucket);
        when(stats.countUsers(any()))
                .thenThrow(new IllegalStateException("database unavailable"));
        DashboardService service = new DashboardService(stats, redis, new ObjectMapper());
        assertThrows(IllegalStateException.class, () -> service.overview("24h"));
        verify(bucket, never()).set(anyString(), anyLong(), any(TimeUnit.class));
    }

    @Test void cacheHitKeepsGenerationTimeAndAvoidsDatabase() throws Exception {
        DashboardStatsMapper stats = mock(DashboardStatsMapper.class);
        RedissonClient redis = mock(RedissonClient.class);
        @SuppressWarnings("unchecked") RBucket<String> bucket = mock(RBucket.class);
        ObjectMapper mapper = new ObjectMapper();
        var overview = new DashboardService.Overview("24h", "24h", 123L, Map.of());
        var performance = new DashboardService.Performance("24h", null, null, null, null, null, null, 123L);
        var snapshot = new DashboardService.Snapshot(overview, performance, Map.of());
        when(redis.<String>getBucket(anyString(), eq(StringCodec.INSTANCE))).thenReturn(bucket);
        when(bucket.get()).thenReturn(mapper.writeValueAsString(snapshot));
        DashboardService service = new DashboardService(stats, redis, mapper);
        assertEquals(123L, service.overview("24h").updatedAt());
        assertEquals(123L, service.performance("24h").updatedAt());
        verifyNoInteractions(stats);
        verify(bucket, never()).set(anyString(), anyLong(), any(TimeUnit.class));
    }
}
