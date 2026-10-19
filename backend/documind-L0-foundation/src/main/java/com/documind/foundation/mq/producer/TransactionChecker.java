package com.documind.foundation.mq.producer;

import com.documind.foundation.mq.MessageWrapper;

public interface TransactionChecker {
    boolean check(MessageWrapper<?> message);
}
