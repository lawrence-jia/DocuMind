package com.documind.foundation.mq.producer;

/** 回查消息经过网络后是字节载荷，按业务声明的类型还原 body。 */
public interface TransactionChecker<T> {
    Class<T> bodyType();
    boolean check(T body);
}
