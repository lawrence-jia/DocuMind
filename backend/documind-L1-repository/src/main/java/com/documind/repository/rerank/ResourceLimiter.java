package com.documind.repository.rerank;

import com.documind.foundation.exceptions.ClientException;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import java.util.concurrent.CancellationException;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import java.util.function.Supplier;

/** Per-instance limits. The admission semaphore bounds active + waiting callers. */
@Component
public class ResourceLimiter {
    public final Pool database, jev, rerank, chat, embedding;

    public ResourceLimiter(@Value("${rag.limits.database:6}") int db,
                           @Value("${rag.limits.jev:4}") int judge,
                           @Value("${rag.limits.chat:4}") int generation,
                           @Value("${rag.limits.embedding:4}") int embed,
                           @Value("${rag.limits.queue:8}") int queue,
                           @Value("${rag.limits.wait-ms:1500}") long wait,
                           @Value("${rag.limits.shared-model:false}") boolean shared) {
        database = new Pool(db, queue, wait);
        chat = new Pool(generation, queue, wait);
        jev = shared ? chat : new Pool(judge, queue, wait);
        rerank = new Pool(judge, queue, wait);
        embedding = shared ? chat : new Pool(embed, queue, wait);
    }

    public record Pool(int capacity, long waitMillis, Semaphore admission, Semaphore active) {
        Pool(int capacity, int queue, long wait) {
            this(capacity, wait, new Semaphore(capacity + queue), new Semaphore(capacity, true));
        }

        public double pressure() {
            if (admission.availablePermits() == 0) return 1;
            return Math.max(active.hasQueuedThreads() ? .6 : 0, 1 - active.availablePermits() / (double) capacity);
        }

        public <T> T call(Supplier<T> action) {
            return call(waitMillis, action);
        }

        <T> T call(long wait, Supplier<T> action) {
            if (!admission.tryAcquire()) throw new ClientException("服务繁忙，请稍后重试");
            try {
                if (!active.tryAcquire(wait, TimeUnit.MILLISECONDS)) throw new ClientException("服务排队超时");
                try { return action.get(); }
                finally { active.release(); }
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new CancellationException();
            } finally { admission.release(); }
        }
    }
}
