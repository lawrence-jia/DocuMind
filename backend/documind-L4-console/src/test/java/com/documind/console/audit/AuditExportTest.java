package com.documind.console.audit;

import com.documind.console.audit.controller.BizChangeLogController;
import com.documind.console.audit.controller.request.BizChangeLogPageRequest;
import com.documind.console.audit.service.*;
import cn.dev33.satoken.stp.StpUtil;
import cn.dev33.satoken.exception.NotRoleException;
import org.junit.jupiter.api.Test;
import java.nio.charset.StandardCharsets;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class AuditExportTest {
    @Test void quotesNewlinesAndNeutralizesSpreadsheetFormulas() {
        var csv=new AuditCsv();csv.row("=1+1","  @formula","a\"b","a\nb",null);
        String result=new String(csv.bytes(),StandardCharsets.UTF_8);
        assertTrue(result.startsWith("﻿"));assertTrue(result.contains("\"'=1+1\""));assertTrue(result.contains("\"'  @formula\""));
        assertTrue(result.contains("\"a\"\"b\""));assertTrue(result.contains("\"a\nb\""));assertTrue(result.endsWith("\r\n"));
    }
    @Test void exportAndPolicyAuthorizeBeforeAccessingData() {
        var service=mock(BizChangeLogService.class);var retention=mock(AuditRetentionJob.class);var controller=new BizChangeLogController(service,retention);
        try(var auth=mockStatic(StpUtil.class)) {
            auth.when(()->StpUtil.checkRole("admin")).thenThrow(mock(NotRoleException.class));
            assertThrows(NotRoleException.class,()->controller.export(new BizChangeLogPageRequest()));
            assertThrows(NotRoleException.class,controller::policy);verifyNoInteractions(service,retention);
        }
    }
}
