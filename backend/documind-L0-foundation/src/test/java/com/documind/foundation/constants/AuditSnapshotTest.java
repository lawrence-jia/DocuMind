package com.documind.foundation.constants;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.mzt.logapi.context.LogRecordContext;
import org.junit.jupiter.api.Test;
import java.util.Map;
import static org.junit.jupiter.api.Assertions.*;

class AuditSnapshotTest {
    @Test void redactsNestedCredentialsBeforeBuildingDiff() {
        var context = new BizChangeLogContext(new ObjectMapper());
        context.put("1",Map.of("password","old-credential","name","before"),
            Map.of("password","new-credential","name","after","nested",Map.of("apiKey","credential","fileUrl","https://host/?signature=private")));
        String payload=String.valueOf(LogRecordContext.getVariable("bizChangeSnapshot"));
        assertFalse(payload.contains("old-credential")); assertFalse(payload.contains("new-credential"));
        assertFalse(payload.contains("signature=private")); assertTrue(payload.contains("REDACTED"));
        assertTrue(payload.contains("/name"));
        LogRecordContext.clear();
    }
}
