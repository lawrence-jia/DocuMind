package com.documind.rag;

import com.documind.rag.dao.RagIds;
import java.util.concurrent.atomic.AtomicLong;
import static org.mockito.Mockito.*;

public final class TestIds {
    private TestIds() {}

    public static RagIds create() {
        var ids = mock(RagIds.class);
        var sequence = new AtomicLong();
        when(ids.nextId()).thenAnswer(call -> Long.toString(sequence.incrementAndGet()));
        return ids;
    }
}
