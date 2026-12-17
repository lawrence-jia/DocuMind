package com.documind.app.system;

import com.documind.doc.parser.BuiltinParserEngine;
import com.documind.doc.parser.DocumentParsingProperties;
import com.documind.foundation.http.SafeEndpoint;
import com.documind.repository.storage.config.RagStorageProperties;
import jakarta.annotation.PreDestroy;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.boot.autoconfigure.jdbc.DataSourceProperties;
import org.springframework.boot.autoconfigure.data.redis.RedisProperties;
import org.springframework.boot.info.BuildProperties;
import org.springframework.core.env.Environment;
import org.springframework.data.redis.connection.RedisConnectionFactory;
import org.springframework.stereotype.Service;
import software.amazon.awssdk.services.s3.S3Client;
import software.amazon.awssdk.services.s3.model.HeadBucketRequest;
import org.apache.rocketmq.tools.admin.DefaultMQAdminExt;
import java.lang.management.ManagementFactory;
import java.sql.*;
import java.time.Duration;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicBoolean;

@Service
public class SystemRuntimeService {
    public record Check(String name,String status,long checkedAt,long durationMs,String error,Map<String,Object> details) { }
    public record Health(String status,long checkedAt,boolean cached,List<Check> checks) { }
    private final Environment env;
    private final DataSourceProperties database;
    private final RedisProperties redis;
    private final RedisConnectionFactory redisFactory;
    private final ObjectProvider<S3Client> s3;
    private final RagStorageProperties storage;
    private final ObjectProvider<BuildProperties> builds;
    private final BuiltinParserEngine reader;
    private final DocumentParsingProperties parsing;
    private final ThreadPoolExecutor workers=new ThreadPoolExecutor(5,5,0,TimeUnit.SECONDS,new ArrayBlockingQueue<>(5),r->{var t=new Thread(r,"system-health");t.setDaemon(true);return t;},new ThreadPoolExecutor.AbortPolicy());
    private final AtomicBoolean checking=new AtomicBoolean();
    private volatile Health snapshot;
    public SystemRuntimeService(Environment env,DataSourceProperties database,RedisProperties redis,RedisConnectionFactory redisFactory,
                                ObjectProvider<S3Client> s3,RagStorageProperties storage,ObjectProvider<BuildProperties> builds,
                                BuiltinParserEngine reader, DocumentParsingProperties parsing) {
        this.reader=reader;this.parsing=parsing;
        this.env=env;this.database=database;this.redis=redis;this.redisFactory=redisFactory;this.s3=s3;this.storage=storage;this.builds=builds;
    }
    public Map<String,Object> overview() {
        var build=builds.getIfAvailable();var result=new LinkedHashMap<String,Object>();
        var version=new LinkedHashMap<String,Object>();
        version.put("name",build==null?"DocuMind":build.getName());version.put("version",build==null?null:build.getVersion());
        version.put("buildTime",build==null?null:build.getTime());
        String packagedRevision=build==null?"":Objects.toString(build.get("revision"),"");
        String revision=packagedRevision.matches("[a-fA-F0-9]{7,40}")?packagedRevision:env.getProperty("APP_REVISION","");
        version.put("revision",revision.matches("[a-fA-F0-9]{7,40}")?revision:null);
        version.put("sourceDirty",env.getProperty("APP_SOURCE_DIRTY",build==null?"unknown":Objects.toString(build.get("sourceDirty"),"unknown")));
        version.put("startedAt",ManagementFactory.getRuntimeMXBean().getStartTime());version.put("javaVersion",System.getProperty("java.version"));
        result.put("build",version);result.put("targetSchemaVersion","6");
        result.put("database",nullableMap("type","PostgreSQL","origin",SafeEndpoint.origin(database.getUrl()),"credentialsConfigured",has(database.getUsername())&&has(database.getPassword())));
        result.put("redis",nullableMap("type","Redis","host",redis.getHost(),"port",redis.getPort(),"authenticationConfigured",has(redis.getPassword())));
        result.put("docreader", nullableMap("type", "DocReader", "address", parsing.getAddress()));
        String nameserver=env.getProperty("rocketmq.name-server","");
        result.put("messageQueue",nullableMap("type","RocketMQ","origins",Arrays.stream(nameserver.split(";")).map(String::strip).filter(SystemRuntimeService::has).map(v->SafeEndpoint.origin(v.contains("://")?v:"tcp://"+v)).filter(Objects::nonNull).toList()));
        var source="s3".equalsIgnoreCase(storage.getType())?storage.getS3().getEndpoint():storage.getOss().getEndpoint();
        var publicUrl="s3".equalsIgnoreCase(storage.getType())?storage.getS3().resolvePublicUrl():storage.getOss().getPublicUrl();
        result.put("storage",nullableMap("type",storage.getType(),"origin",SafeEndpoint.origin(source),"publicOrigin",SafeEndpoint.origin(publicUrl),"documentBucket",storage.getKbBucket(),"assetBucket",storage.getAssetBucket(),"region","s3".equalsIgnoreCase(storage.getType())?storage.getS3().getRegion():storage.getOss().getRegion()));
        return result;
    }
    public Health health() {
        var old=snapshot;long now=System.currentTimeMillis();
        if(old!=null && now-old.checkedAt()<10_000) return new Health(old.status(),old.checkedAt(),true,old.checks());
        if(!checking.compareAndSet(false,true)) return old==null?new Health("CHECKING",now,false,List.of()):new Health("CHECKING",old.checkedAt(),true,old.checks());
        try {
            var actions=new LinkedHashMap<String,Callable<Check>>();
            actions.put("database",()->probe("database",this::database));actions.put("redis",()->probe("redis",this::redis));
            actions.put("messageQueue",()->probe("messageQueue",this::messageQueue));actions.put("storage",()->probe("storage",this::storage));
            actions.put("docreader",()->probe("docreader",this::docreader));
            var futures=new LinkedHashMap<String,Future<Check>>();var results=new ArrayList<Check>();
            long start=System.nanoTime(),deadline=start+Duration.ofSeconds(4).toNanos();
            for(var action:actions.entrySet()) {
                try {futures.put(action.getKey(),workers.submit(action.getValue()));}
                catch(RejectedExecutionException busy) {results.add(new Check(action.getKey(),"BUSY",now,0,"PROBE_BUSY",Map.of()));}
            }
            for(var future:futures.entrySet()) {
                try {results.add(future.getValue().get(Math.max(1,deadline-System.nanoTime()),TimeUnit.NANOSECONDS));}
                catch(Exception timeout) {future.getValue().cancel(true);results.add(new Check(future.getKey(),"TIMEOUT",System.currentTimeMillis(),TimeUnit.NANOSECONDS.toMillis(System.nanoTime()-start),"PROBE_TIMEOUT",Map.of()));}
            }
            workers.purge();
            String status=results.stream().allMatch(v->"UP".equals(v.status()))?"UP":"DEGRADED";
            snapshot=new Health(status,System.currentTimeMillis(),false,List.copyOf(results));return snapshot;
        } finally {checking.set(false);}
    }
    private interface ReadCheck {Map<String,Object> run() throws Exception;}
    private Check probe(String name,ReadCheck check) {
        long start=System.nanoTime();
        try {var details=check.run();return new Check(name,"UP",System.currentTimeMillis(),elapsed(start),null,details);}
        catch(NotConfigured e) {return new Check(name,"NOT_CONFIGURED",System.currentTimeMillis(),elapsed(start),e.getMessage(),Map.of());}
        catch(ReaderUnavailable e) {return new Check(name,"DOWN",System.currentTimeMillis(),elapsed(start),e.getMessage(),Map.of());}
        catch(Exception unavailable) {return new Check(name,"DOWN",System.currentTimeMillis(),elapsed(start),unavailable.getClass().getSimpleName(),Map.of());}
    }
    private long elapsed(long start) {return TimeUnit.NANOSECONDS.toMillis(System.nanoTime()-start);}
    private Map<String,Object> database() throws Exception {
        if(!has(database.getUrl())) throw new NotConfigured("DATABASE_NOT_CONFIGURED");
        var props=new Properties();if(database.getUsername()!=null) props.setProperty("user",database.getUsername());if(database.getPassword()!=null) props.setProperty("password",database.getPassword());
        props.setProperty("connectTimeout","2");props.setProperty("socketTimeout","2");props.setProperty("ApplicationName","documind-health");
        try(var connection=DriverManager.getConnection(database.getUrl(),props)) {
            connection.setReadOnly(true);
            try(var query=connection.createStatement()) {query.setQueryTimeout(2);try(var rows=query.executeQuery("SELECT 1")) {if(!rows.next()) throw new SQLException();}}
            boolean history;
            try(var query=connection.prepareStatement("SELECT EXISTS(SELECT 1 FROM information_schema.tables WHERE table_schema='public' AND table_name='flyway_schema_history')");var rows=query.executeQuery()){rows.next();history=rows.getBoolean(1);}
            if(!history) return Map.of("schemaState","UNVERSIONED");
            try(var query=connection.createStatement();var rows=query.executeQuery("SELECT version,success,installed_on FROM flyway_schema_history ORDER BY installed_rank DESC LIMIT 1")) {
                if(!rows.next()) return Map.of("schemaState","UNVERSIONED");
                return nullableMap("schemaState",rows.getBoolean(2)?"APPLIED":"FAILED","schemaVersion",rows.getString(1),"migratedAt",rows.getTimestamp(3).toInstant());
            }
        }
    }
    private Map<String,Object> redis() {
        try(var connection=redisFactory.getConnection()) {
            if(!"PONG".equalsIgnoreCase(connection.ping())) throw new IllegalStateException("REDIS_PING_FAILED");
            return Map.of("check","PING");
        }
    }
    private Map<String,Object> messageQueue() throws Exception {
        String nameserver=env.getProperty("rocketmq.name-server","");if(!has(nameserver)) throw new NotConfigured("MQ_NOT_CONFIGURED");
        var admin=new DefaultMQAdminExt(1800);admin.setNamesrvAddr(nameserver);admin.setInstanceName("documind-health-"+UUID.randomUUID());
        try {
            admin.start();var cluster=admin.examineBrokerClusterInfo();
            if(cluster.getBrokerAddrTable().isEmpty()) throw new IllegalStateException("NO_BROKER_REGISTERED");
            String address=cluster.getBrokerAddrTable().values().iterator().next().selectBrokerAddr();
            admin.fetchBrokerRuntimeStats(address);
            return Map.of("registeredBrokers",cluster.getBrokerAddrTable().size(),"check","NAME_SERVER_AND_BROKER_READ");
        } finally {admin.shutdown();}
    }
    private static class ReaderUnavailable extends RuntimeException {
        ReaderUnavailable(String message) { super(message); }
    }

    private Map<String,Object> docreader() {
        if (!has(parsing.getAddress())) throw new NotConfigured("未配置 DocReader 地址");
        var info = reader.capability();
        if (!Boolean.TRUE.equals(info.get("available"))) throw new ReaderUnavailable("服务不可达或认证失败");
        if (!(info.get("file_types") instanceof Collection<?> types) || !types.containsAll(List.of("pdf","doc","docx")))
            throw new ReaderUnavailable("PDF 或 Word 解析依赖不完整，请检查 LibreOffice");
        return Map.of("formats", types, "ocr", Boolean.TRUE.equals(info.get("ocr")),
                "languages", info.getOrDefault("ocr_languages", List.of()));
    }

    private Map<String,Object> storage() {
        var client=s3.getIfAvailable();if(client==null) throw new NotConfigured("STORAGE_PROBE_UNAVAILABLE");
        for(String bucket:List.of(storage.getKbBucket(),storage.getAssetBucket())) client.headBucket(HeadBucketRequest.builder().bucket(bucket)
                .overrideConfiguration(v->v.apiCallTimeout(Duration.ofSeconds(2)).apiCallAttemptTimeout(Duration.ofSeconds(2))).build());
        return Map.of("check","AUTHENTICATED_HEAD_BUCKET","buckets",2);
    }
    private static boolean has(String text) {return text!=null&&!text.isBlank();}
    private static Map<String,Object> nullableMap(Object... values) {var map=new LinkedHashMap<String,Object>();for(int i=0;i<values.length;i+=2) map.put((String)values[i],values[i+1]);return map;}
    private static class NotConfigured extends RuntimeException {NotConfigured(String code){super(code);}}
    @PreDestroy public void close() {workers.shutdownNow();}
}
