package com.documind.kb.web;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.*;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.redisson.Redisson;
import org.redisson.api.*;
import org.redisson.config.Config;
import org.springframework.mock.web.*;
import java.util.UUID;
import java.util.concurrent.*;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;
import static org.mockito.ArgumentMatchers.*;

@EnabledIfEnvironmentVariable(named="DOCUMIND_TEST_REDIS_URL",matches=".+")
class KnowledgeUploadRedisTest {
    RedissonClient redis;
    RPermitExpirableSemaphore permits;
    @BeforeEach void setup() {
        var config=new Config(); config.setThreads(2); config.setNettyThreads(2);
        var server=config.useSingleServer().setAddress(System.getenv("DOCUMIND_TEST_REDIS_URL")).setConnectionMinimumIdleSize(1).setConnectionPoolSize(2);
        String password=System.getenv("DOCUMIND_TEST_REDIS_PASSWORD"); if(password!=null&&!password.isBlank()) server.setPassword(password);
        redis=Redisson.create(config); permits=redis.getPermitExpirableSemaphore("test:kb22:"+UUID.randomUUID());
    }
    @AfterEach void close(){if(permits!=null) permits.delete();if(redis!=null) redis.shutdown();}
    KnowledgeUploadFilter filter() {
        var bean=mock(RedissonClient.class); when(bean.getPermitExpirableSemaphore(anyString())).thenReturn(permits);
        var props=new KnowledgeUploadProperties(); props.setMaxConcurrent(1); return new KnowledgeUploadFilter(bean,props,new ObjectMapper());
    }
    MockHttpServletRequest request(){return new MockHttpServletRequest("POST","/knowledge-base/kb/docs/upload");}
    @Test void twoFilterInstancesShareTheSameLimitAndReleaseAfterCompletion() throws Exception {
        var first=filter();var second=filter();var entered=new CountDownLatch(1);var release=new CountDownLatch(1);var pool=Executors.newSingleThreadExecutor();
        try {
            var running=pool.submit(()->{first.doFilter(request(),new MockHttpServletResponse(),(req,res)->{entered.countDown();try {if(!release.await(5,TimeUnit.SECONDS)) throw new java.io.IOException("timeout");}catch(InterruptedException e){throw new java.io.IOException(e);}});return null;});
            assertTrue(entered.await(5,TimeUnit.SECONDS));var rejected=new MockHttpServletResponse();second.doFilter(request(),rejected,(req,res)->fail());assertEquals(429,rejected.getStatus());
            release.countDown();running.get(5,TimeUnit.SECONDS);var allowed=new MockHttpServletResponse();second.doFilter(request(),allowed,(req,res)->{});assertEquals(200,allowed.getStatus());assertEquals(1,permits.availablePermits());
        } finally {release.countDown();pool.shutdownNow();first.shutdown();second.shutdown();}
    }
    @Test void abandonedPermitExpiresAfterCrashedOwnerStopsRenewing() throws Exception {
        permits.trySetPermits(1);String lease=permits.tryAcquire(0,1,TimeUnit.SECONDS);assertNotNull(lease);assertNull(permits.tryAcquire());
        String recovered=permits.tryAcquire(3,1,TimeUnit.SECONDS);assertNotNull(recovered);permits.tryRelease(recovered);
    }
}
