package org.zstack.core.rest;

import org.junit.After;
import org.junit.Before;
import org.junit.Test;
import org.zstack.core.CoreGlobalProperty;
import org.zstack.core.Platform;
import org.zstack.header.rest.RESTConstant;

import javax.servlet.http.HttpServletRequest;
import javax.servlet.http.HttpServletResponse;
import java.io.BufferedReader;
import java.io.PrintWriter;
import java.io.StringReader;
import java.io.StringWriter;
import java.lang.reflect.Field;
import java.util.Collections;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.Assert.*;
import static org.mockito.Mockito.*;
import static org.mockito.ArgumentMatchers.*;

public class AgentProgressAuthenticationTest {
    private static final String PATH = "/progress/report";
    private RESTFacadeImpl rest;
    private AgentTransport transport;
    private boolean unitTest;
    private final AtomicReference<String> processedApi = new AtomicReference<>();

    public static class Progress {
        public String apiId;
    }

    @Before public void setup() throws Exception {
        Platform.getUuid();
        unitTest = CoreGlobalProperty.UNIT_TEST_ON;
        CoreGlobalProperty.UNIT_TEST_ON = false;
        rest = new RESTFacadeImpl();
        transport = mock(AgentTransport.class);
        Field field = RESTFacadeImpl.class.getDeclaredField("agentTransport");
        field.setAccessible(true);
        field.set(rest, transport);
        rest.registerSyncHttpCallHandler(PATH, Progress.class, progress -> {
            processedApi.set(progress.apiId);
            return "ok";
        });
    }

    @After public void restore() {
        CoreGlobalProperty.UNIT_TEST_ON = unitTest;
    }

    @Test public void authenticatedProgressDoesNotRequireAnActiveHttpTask() throws Exception {
        HttpServletRequest request = request(true);
        rest.sendCommand(request, response());
        verify(transport).verifyMtlsCallback(request);
        assertEquals("completed-http-task-api", processedApi.get());
    }

    @Test public void invalidMtlsProgressDoesNotEnterLegacyOrBusinessHandling() throws Exception {
        HttpServletRequest request = request(true);
        doThrow(new SecurityException("wrong role")).when(transport).verifyMtlsCallback(request);
        HttpServletResponse response = response();
        rest.sendCommand(request, response);
        verify(response).sendError(403, "Agent report authentication failed");
        assertNull(processedApi.get());
    }

    @Test public void httpProgressDoesNotRequireSourceRegistrationOrTaskOwnership() throws Exception {
        HttpServletRequest request = request(false);
        HttpServletResponse response = response();
        rest.sendCommand(request, response);
        assertEquals("completed-http-task-api", processedApi.get());
        verifyNoInteractions(transport);
        verify(request, never()).getRemoteAddr();
        verify(response, never()).sendError(anyInt(), anyString());
    }

    @Test public void sharedQgaReportsUseProtocolWithoutComponentOrResourceRegistration() throws Exception {
        String path = "/vm/qgastate/report";
        rest.registerSyncHttpCallHandler(path, Progress.class, progress -> {
            processedApi.set(progress.apiId);
            return "ok";
        });
        for (boolean secure : new boolean[]{false, true}) {
            processedApi.set(null);
            HttpServletRequest request = request(secure);
            when(request.getHeader(RESTConstant.COMMAND_PATH)).thenReturn(path);
            rest.sendCommand(request, response());
            assertEquals("completed-http-task-api", processedApi.get());
            if (secure) {
                verify(transport).verifyMtlsCallback(request);
            } else {
                verifyNoInteractions(transport);
                verify(request, never()).getRemoteAddr();
            }
        }
    }

    @Test public void invalidHttpsReportDoesNotEnterSharedHttpBusinessHandling() throws Exception {
        String path = "/vm/qgastate/report";
        rest.registerSyncHttpCallHandler(path, Progress.class, progress -> {
            processedApi.set(progress.apiId);
            return "ok";
        });
        HttpServletRequest request = request(true);
        when(request.getHeader(RESTConstant.COMMAND_PATH)).thenReturn(path);
        doThrow(new SecurityException("wrong certificate")).when(transport).verifyMtlsCallback(request);
        HttpServletResponse response = response();
        rest.sendCommand(request, response);
        verify(transport).verifyMtlsCallback(request);
        verify(response).sendError(403, "Agent report authentication failed");
        assertNull(processedApi.get());
    }

    @Test public void reportProtocolDoesNotBypassBusinessChecks() throws Exception {
        String path = "/host/report";
        rest.registerSyncHttpCallHandler(path, Progress.class, progress -> {
            throw new IllegalArgumentException("business check rejected the report");
        });
        for (boolean secure : new boolean[]{false, true}) {
            HttpServletRequest request = request(secure);
            when(request.getHeader(RESTConstant.COMMAND_PATH)).thenReturn(path);
            HttpServletResponse response = response();
            rest.sendCommand(request, response);
            verify(response).sendError(500, "business check rejected the report");
        }
    }

    private HttpServletRequest request(boolean secure) throws Exception {
        HttpServletRequest request = mock(HttpServletRequest.class);
        when(request.isSecure()).thenReturn(secure);
        when(request.getHeader(RESTConstant.COMMAND_PATH)).thenReturn(PATH);
        when(request.getHeaderNames()).thenReturn(Collections.enumeration(Collections.singleton(RESTConstant.COMMAND_PATH)));
        when(request.getReader()).thenReturn(new BufferedReader(new StringReader("{\"apiId\":\"completed-http-task-api\"}")));
        return request;
    }

    private HttpServletResponse response() throws Exception {
        HttpServletResponse response = mock(HttpServletResponse.class);
        when(response.getWriter()).thenReturn(new PrintWriter(new StringWriter()));
        return response;
    }
}
