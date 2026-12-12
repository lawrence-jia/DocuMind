package com.documind.app.migration;

import org.flywaydb.core.Flyway;
import org.flywaydb.core.api.MigrationVersion;
import java.sql.*;
import java.util.*;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;

/** Explicit adoption only: a nonempty unversioned database is never blindly baselined. */
public final class DatabaseMigrations {
    private DatabaseMigrations() { }
    public static Flyway configure(String url,String user,String password) {
        return Flyway.configure().dataSource(url,user,password).defaultSchema("public")
                .locations("classpath:db/migration").baselineVersion(MigrationVersion.fromVersion("1")).baselineOnMigrate(false).cleanDisabled(true)
                .validateMigrationNaming(true).ignoreMigrationPatterns(new String[0]).load();
    }
    public static void migrate(Flyway flyway,boolean adopt) throws Exception {
        try(var connection=flyway.getConfiguration().getDataSource().getConnection()) {
            if (!exists(connection,"flyway_schema_history") && tables(connection)>0) {
                if (!adopt) throw new AdoptionException("现有数据库尚未接管，请先备份并显式使用 --adopt-existing");
                verifyBaseline(connection);
                flyway.baseline();
            }
        }
        flyway.migrate();
    }
    private static boolean exists(Connection c,String table) throws SQLException {
        try(var p=c.prepareStatement("SELECT count(*) FROM information_schema.tables WHERE table_schema='public' AND table_name=?")) {
            p.setString(1,table); try(var r=p.executeQuery()) {r.next();return r.getInt(1)>0;}
        }
    }
    private static int tables(Connection c) throws SQLException {
        try(var p=c.prepareStatement("SELECT count(*) FROM information_schema.tables WHERE table_schema='public' AND table_type='BASE TABLE'" );var r=p.executeQuery()) {r.next();return r.getInt(1);}
    }
    public static void verifyBaseline(Connection c) throws Exception {
        Properties contract=new Properties();
        try(var stream=DatabaseMigrations.class.getResourceAsStream("/db/baseline-columns.properties")) {
            if(stream==null) throw new IllegalStateException("Missing packaged baseline contract");
            contract.load(new InputStreamReader(stream,StandardCharsets.UTF_8));
        }
        var missing=new ArrayList<String>();
        for(String table:new TreeSet<>(contract.stringPropertyNames())) {
            var columns=new HashSet<String>();
            try(var p=c.prepareStatement("SELECT column_name FROM information_schema.columns WHERE table_schema='public' AND table_name=?")) {
                p.setString(1,table);try(var r=p.executeQuery()){while(r.next()) columns.add(r.getString(1));}
            }
            for(String column:contract.getProperty(table).split(",")) if(!columns.contains(column)) missing.add(table+"."+column);
        }
        for(String index:List.of("uk_user_username","uk_msg_user","uk_chat_task_running","uk_intent_code_active")) {
            try(var p=c.prepareStatement("SELECT count(*) FROM pg_indexes WHERE schemaname='public' AND indexname=?")) {
                p.setString(1,index);try(var r=p.executeQuery()){r.next();if(r.getInt(1)==0) missing.add("index:"+index);}
            }
        }
        try(var p=c.prepareStatement("SELECT format_type(a.atttypid,a.atttypmod) FROM pg_attribute a JOIN pg_class t ON t.oid=a.attrelid JOIN pg_namespace n ON n.oid=t.relnamespace WHERE n.nspname='public' AND t.relname='t_knowledge_vector' AND a.attname='embedding'" );var r=p.executeQuery()) {
            if(!r.next() || !"vector(768)".equals(r.getString(1))) missing.add("t_knowledge_vector.embedding must be vector(768)");
        }
        if(!missing.isEmpty()) throw new AdoptionException("基线不兼容，未接管。先处理："+String.join(", ",missing));
    }
    public static String current(Flyway flyway) {
        var current=flyway.info().current();return current==null?"unversioned":String.valueOf(current.getVersion());
    }
    public static class AdoptionException extends IllegalStateException { public AdoptionException(String message){super(message);} }
}
