package com.documind.app.migration;

import java.nio.file.*;
import java.nio.charset.StandardCharsets;
import java.util.*;

/** Standalone migration command: no web server, MQ consumer or storage initializer is started. */
public final class DatabaseMigrateMain {
    public static void main(String[] args) {
        try { run(args); }
        catch(DatabaseMigrations.AdoptionException e) { System.err.println(e.getMessage());System.exit(2); }
        catch(Exception e) { System.err.println("数据库迁移失败（"+e.getClass().getSimpleName()+"）；请检查连接和迁移兼容性。未输出凭据。");System.exit(1); }
    }
    static void run(String[] args) throws Exception {
        var values=new HashMap<String,String>();boolean adopt=false,check=false;
        for(int i=0;i<args.length;i++) {
            switch(args[i]) {
                case "--help" -> {System.out.println("DatabaseMigrateMain [--env-file PATH] [--adopt-existing] [--check]\nNonempty legacy databases require backup and explicit adoption. clean is disabled.");return;}
                case "--adopt-existing" -> adopt=true;
                case "--check" -> check=true;
                case "--env-file" -> {
                    if(++i==args.length) throw new IllegalArgumentException();
                    for(String line:Files.readAllLines(Path.of(args[i]),StandardCharsets.UTF_8)) {
                        String text=line.strip();if(text.isEmpty() || text.startsWith("#")) continue;
                        if(text.startsWith("export ")) text=text.substring(7);
                        int equals=text.indexOf('=');if(equals<1) throw new IllegalArgumentException("Invalid env format");
                        String key=text.substring(0,equals).trim(),value=text.substring(equals+1).trim();
                        if(!key.matches("[A-Za-z_][A-Za-z0-9_]*")) throw new IllegalArgumentException();
                        if(value.length()>=2 && ((value.startsWith("\"")&&value.endsWith("\"")) || (value.startsWith("'")&&value.endsWith("'")))) value=value.substring(1,value.length()-1);
                        values.put(key,value);
                    }
                }
                default -> throw new IllegalArgumentException("Unknown migration argument");
            }
        }
        values.putAll(System.getenv());
        String host=values.getOrDefault("DB_HOST","localhost"),port=values.getOrDefault("DB_PORT","5432"),database=values.getOrDefault("DB_NAME","documind");
        if(!database.matches("[A-Za-z_][A-Za-z0-9_]*") || !host.matches("[A-Za-z0-9_.:\\[\\]-]+") || !port.matches("[0-9]{1,5}")) throw new IllegalArgumentException();
        String url=values.getOrDefault("DB_JDBC_URL","jdbc:postgresql://"+host+":"+port+"/"+database);
        if(!url.startsWith("jdbc:postgresql://") || url.matches("(?i).*[?&;](password|user|access_token)=.*") || java.net.URI.create(url.substring(5)).getUserInfo()!=null) throw new IllegalArgumentException("Credentials must be separate from URL");
        var flyway=DatabaseMigrations.configure(url,values.getOrDefault("DB_USERNAME","postgres"),values.getOrDefault("DB_PASSWORD",""));
        if(check) {
            var info=flyway.info();System.out.println("数据库迁移版本："+DatabaseMigrations.current(flyway)+"；待执行："+info.pending().length);
        } else {
            DatabaseMigrations.migrate(flyway,adopt);System.out.println("数据库迁移完成，版本："+DatabaseMigrations.current(flyway));
        }
    }
}
