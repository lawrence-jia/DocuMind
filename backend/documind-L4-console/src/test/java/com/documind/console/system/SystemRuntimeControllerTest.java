package com.documind.console.system;

import cn.dev33.satoken.stp.StpUtil;
import cn.dev33.satoken.exception.NotRoleException;
import com.documind.foundation.http.SafeEndpoint;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class SystemRuntimeControllerTest {
    @Test void runtimeDetailsRequireAdminButLivenessContainsNoConfiguration() {
        var service=mock(SystemRuntimeService.class);var controller=new SystemRuntimeController(service);
        try(var auth=mockStatic(StpUtil.class)) {
            auth.when(()->StpUtil.checkRole("admin")).thenThrow(mock(NotRoleException.class));
            assertThrows(NotRoleException.class,controller::overview);assertThrows(NotRoleException.class,controller::health);
            verifyNoInteractions(service);assertEquals(java.util.Map.of("status","UP"),controller.live());
        }
    }
    @Test void endpointDisplayStripsCredentialsPathsAndQueries() {
        assertEquals("https://example.test:9000",SafeEndpoint.origin("https://user:secret@example.test:9000/private?api_key=secret"));
        assertEquals("postgresql://db.test:5432",SafeEndpoint.origin("jdbc:postgresql://db.test:5432/documind?password=secret"));
        assertNull(SafeEndpoint.origin("not a service address"));
    }
}
