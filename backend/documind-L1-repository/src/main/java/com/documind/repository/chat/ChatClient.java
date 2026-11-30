package com.documind.repository.chat;

/** L1 模型调用协议，不参与会话持久化或 SSE。 */
public interface ChatClient {
    Call newCall(ChatRequest request);

    interface Call {
        /** 阻塞读取真实增量；L3 必须在有界工作线程执行，不能占数据库事务。正常返回表示模型流结束。 */
        void execute(DeltaListener listener);
        /** 允许从其他线程取消；实现须幂等，并关闭底层连接。 */
        void cancel();
    }

    @FunctionalInterface
    interface DeltaListener {
        /** 这里只输出正文增量，不返回 SseEmitter 或操作数据库。错误由 execute 抛出，不自动重跑。 */
        void onDelta(String text);
    }
}
