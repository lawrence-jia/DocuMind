package com.documind.foundation.config;

import com.documind.foundation.mq.producer.DelegatingTransactionListener;
import com.documind.foundation.mq.producer.MessageQueueProducer;
import com.documind.foundation.mq.producer.RocketMQProducerAdapter;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.transaction.PlatformTransactionManager;
import org.apache.rocketmq.spring.core.RocketMQTemplate;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/**
 * RocketMQ 消息自动装配配置
 */
@Configuration
public class RocketMQAutoConfiguration {

    @Bean
    public DelegatingTransactionListener delegatingTransactionListener(PlatformTransactionManager transactionManager,
                                                                       ObjectMapper objectMapper) {
        return new DelegatingTransactionListener(transactionManager, objectMapper);
    }

    @Bean
    public MessageQueueProducer messageQueueProducer(RocketMQTemplate rocketMQTemplate,
    DelegatingTransactionListener transactionListener){
        return new RocketMQProducerAdapter(rocketMQTemplate,transactionListener);
    }
}
