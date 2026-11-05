package com.documind.foundation.exceptions;

import jakarta.servlet.http.HttpServletRequest;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.servlet.resource.NoResourceFoundException;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class GlobalExceptionHandlerTest {
    @Test void missingEndpointReturns404InsteadOfGeneric200Failure() throws Exception {
        var request = mock(HttpServletRequest.class);
        when(request.getMethod()).thenReturn("GET");
        when(request.getRequestURI()).thenReturn("/api/documind/admin/dashboard/overview");
        var response = new GlobalExceptionHandler().resourceNotFound(request);
        assertEquals(HttpStatus.NOT_FOUND, response.getStatusCode());
        assertNotNull(response.getBody());
        assertEquals("404", response.getBody().getCode());
        assertEquals("接口不存在或尚未实现", response.getBody().getMessage());
        var handler = GlobalExceptionHandler.class.getMethod("resourceNotFound", HttpServletRequest.class);
        assertArrayEquals(new Class<?>[]{NoResourceFoundException.class}, handler.getAnnotation(ExceptionHandler.class).value());
    }
}
