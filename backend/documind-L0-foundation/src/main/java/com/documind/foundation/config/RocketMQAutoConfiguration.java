package com.documind.foundation.config;

import com.documind.foundation.mq.producer.DelegatingTransactionListener;
import com.documind.foundation.mq.producer.MessageQueueProducer;
import com.documind.foundation.mq.producer.RocketMQProducerAdapter;
import org.apache.rocketmq.spring.core.RocketMQTemplate;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/**
 * RocketMQ 消息自动装配配置
 */
@Configuration
public class RocketMQAutoConfiguration {

    @Bean
    public DelegatingTransactionListener delegatingTransactionListener(){
        return new DelegatingTransactionListener();
    }

    @Bean
    public MessageQueueProducer messageQueueProducer(RocketMQTemplate rocketMQTemplate,
    DelegatingTransactionListener transactionListener){
        return new RocketMQProducerAdapter(rocketMQTemplate,transactionListener);
    }
}
