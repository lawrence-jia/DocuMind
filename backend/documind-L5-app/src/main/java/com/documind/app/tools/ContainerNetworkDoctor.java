package com.documind.app.tools;

import org.apache.rocketmq.tools.admin.DefaultMQAdminExt;
import java.util.UUID;

/** Read-only container network check before starting consumers or serving traffic. */
public final class ContainerNetworkDoctor {
    public static void main(String[] args) {
        var admin=new DefaultMQAdminExt(2500);
        admin.setNamesrvAddr(System.getenv().getOrDefault("ROCKETMQ_NAME_SERVER","documind-rmq-namesrv:9876"));
        admin.setInstanceName("documind-doctor-"+UUID.randomUUID());
        try {
            admin.start();var brokers=admin.examineBrokerClusterInfo().getBrokerAddrTable();
            if(brokers.isEmpty()) throw new IllegalStateException();
            for(var broker:brokers.values()) {
                String address=broker.selectBrokerAddr();
                if(address.startsWith("127.") || address.startsWith("localhost:") || address.startsWith("[::1]")) {
                    System.err.println("Broker 广播了容器回环地址。容器部署请设置 ROCKETMQ_BROKER_IP=documind-rmq-broker 并由操作者重建 Broker；宿主机模式保留原值。");
                    System.exit(2);
                }
                admin.fetchBrokerRuntimeStats(address);
            }
            System.out.println("NameServer 与已注册地址的 Broker 均可读，容器网络检查通过。");
        } catch(Exception failure) {System.err.println("RocketMQ 容器网络检查失败（"+failure.getClass().getSimpleName()+"），未启动后端。");System.exit(1);}
        finally {admin.shutdown();}
    }
}
