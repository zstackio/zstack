package org.zstack.core.rest;

import org.junit.Before;
import org.junit.After;
import org.junit.Test;
import org.zstack.core.CoreGlobalProperty;
import org.zstack.core.Platform;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpMethod;
import org.springframework.http.ResponseEntity;
import org.springframework.util.concurrent.SettableListenableFuture;
import org.springframework.web.client.AsyncRestTemplate;
import org.zstack.core.thread.ThreadFacade;
import org.zstack.core.thread.Task;
import org.zstack.header.errorcode.ErrorCode;
import org.zstack.header.rest.AsyncRESTCallback;
import org.zstack.header.rest.RESTConstant;

import javax.servlet.http.HttpServletRequest;
import javax.servlet.http.HttpServletResponse;
import java.io.BufferedReader;
import java.io.StringReader;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.net.URI;
import java.util.Collections;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.CompletableFuture;

import static org.junit.Assert.*;
import static org.mockito.Mockito.*;
import static org.mockito.ArgumentMatchers.*;

public class AgentRequestCompletionTest {
    private RESTFacadeImpl rest;
    private AgentTransport transport;
    private AgentTransport.Endpoint endpoint;
    private AsyncRESTCallback callback;
    private Map<?, ?> wrappers;
    private String taskUuid;
    private boolean unitTest;
    private Object threadAspect;
    private Field aspectThread;
    private Object originalThread;

    @Before
    public void dispatch() throws Exception {
        Platform.getUuid();
        unitTest = CoreGlobalProperty.UNIT_TEST_ON;
        CoreGlobalProperty.UNIT_TEST_ON = false;
        rest = new RESTFacadeImpl();
        transport = mock(AgentTransport.class);
        String url = "https://127.0.0.1:7070/host/ping";
        endpoint = new AgentTransport.Endpoint(URI.create(url), false);
        when(transport.callback(anyString())).thenReturn("https://127.0.0.1:9443/zstack/asyncrest/callback");
        AsyncRestTemplate template = mock(AsyncRestTemplate.class);
        when(transport.asyncTemplate()).thenReturn(template);
        when(template.exchange(anyString(), eq(HttpMethod.POST), any(HttpEntity.class), eq(String.class)))
                .thenReturn(new SettableListenableFuture<ResponseEntity<String>>());
        set(rest, "agentTransport", transport);
        ThreadFacade threads = mock(ThreadFacade.class, RETURNS_DEEP_STUBS);
        when(threads.submit(any())).thenAnswer(invocation ->
                CompletableFuture.completedFuture(((Task<?>) invocation.getArgument(0)).call()));
        set(rest, "thdf", threads);
        Class<?> aspectClass = Class.forName("org.zstack.core.aspect.ThreadAspect");
        threadAspect = aspectClass.getMethod("aspectOf").invoke(null);
        aspectThread = aspectClass.getDeclaredField("thread");
        aspectThread.setAccessible(true);
        originalThread = aspectThread.get(threadAspect);
        aspectThread.set(threadAspect, threads);
        callback = mock(AsyncRESTCallback.class);
        Method dispatch = RESTFacadeImpl.class.getDeclaredMethod("dispatchAsyncJsonRequest", String.class, String.class,
                String.class, Map.class, HttpMethod.class, AsyncRESTCallback.class, TimeUnit.class, long.class,
                String.class, String.class, String.class, boolean.class, AgentTransport.Endpoint.class);
        dispatch.setAccessible(true);
        dispatch.invoke(rest, url, url, "{}", null, HttpMethod.POST, callback, TimeUnit.SECONDS, 10L,
                "https://127.0.0.1:9443/zstack/asyncrest/callback", null, "{}", false, endpoint);
        Field field = RESTFacadeImpl.class.getDeclaredField("wrappers");
        field.setAccessible(true);
        wrappers = (Map<?, ?>) field.get(rest);
        assertEquals(1, wrappers.size());
        taskUuid = (String) wrappers.keySet().iterator().next();
    }

    @After public void restore() throws Exception {
        CoreGlobalProperty.UNIT_TEST_ON = unitTest;
        if (aspectThread != null) aspectThread.set(threadAspect, originalThread);
    }

    @Test
    public void timeoutAndLateCallbackKeepOriginalCompletionSemantics() throws Exception {
        Object wrapper = wrappers.get(taskUuid);
        Method fail = wrapper.getClass().getMethod("fail", ErrorCode.class);
        fail.setAccessible(true);
        fail.invoke(wrapper, new ErrorCode("SYS.1001", "request timeout"));
        HttpServletResponse response = mock(HttpServletResponse.class);
        rest.notifyCallback(request(), response);
        assertTrue(wrappers.isEmpty());
        verify(callback, times(1)).fail(any(ErrorCode.class));
        verify(callback, never()).success(any());
        verify(response).sendError(eq(404), anyString());
    }

    @Test
    public void onlyAuthenticatedCallbackCompletesAnActiveRequest() throws Exception {
        HttpServletRequest invalid = request();
        doThrow(new SecurityException("wrong peer")).when(transport).verifyCallback(endpoint, invalid);
        HttpServletResponse rejected = mock(HttpServletResponse.class);
        rest.notifyCallback(invalid, rejected);
        verify(rejected).sendError(eq(403), anyString());
        verifyNoInteractions(callback);
        assertEquals(1, wrappers.size());

        HttpServletRequest valid = request();
        HttpServletResponse accepted = mock(HttpServletResponse.class);
        rest.notifyCallback(valid, accepted);
        verify(transport).verifyCallback(endpoint, valid);
        verify(accepted).setStatus(200);
        verify(callback, times(1)).success(any(HttpEntity.class));
        assertTrue(wrappers.isEmpty());
    }

    private HttpServletRequest request() throws Exception {
        HttpServletRequest request = mock(HttpServletRequest.class);
        when(request.getHeader(RESTConstant.TASK_UUID)).thenReturn(taskUuid);
        when(request.getHeaderNames()).thenReturn(Collections.enumeration(Collections.singletonList(RESTConstant.TASK_UUID)));
        when(request.getReader()).thenReturn(new BufferedReader(new StringReader("{\"success\":true}")));
        return request;
    }

    private static void set(Object target, String name, Object value) throws Exception {
        Field field = target.getClass().getDeclaredField(name);
        field.setAccessible(true);
        field.set(target, value);
    }
}
