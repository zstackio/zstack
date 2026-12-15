package org.zstack.core.rest;

import org.junit.Before;
import org.junit.After;
import org.junit.Test;
import org.zstack.core.CoreGlobalProperty;
import org.zstack.core.Platform;
import org.mockito.ArgumentCaptor;
import org.springframework.util.concurrent.SettableListenableFuture;
import org.springframework.web.client.AsyncRestTemplate;
import org.zstack.core.thread.ThreadFacade;
import org.zstack.header.core.Completion;
import org.zstack.core.thread.CancelablePeriodicTask;
import org.zstack.header.rest.AsyncRESTCallback;
import org.zstack.header.rest.RESTConstant;
import java.util.Collections;
import java.util.concurrent.TimeUnit;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpMethod;
import org.springframework.http.ResponseEntity;
import org.zstack.header.rest.AgentRequest;
import org.zstack.header.rest.TimeoutRestTemplate;

import java.lang.reflect.Field;
import java.net.URI;

import static org.junit.Assert.*;
import static org.mockito.Mockito.*;
import static org.mockito.ArgumentMatchers.*;

public class AgentRequestDispatchTest {
    private RESTFacadeImpl rest;
    private AgentTransport transport;
    private TimeoutRestTemplate secure;
    private TimeoutRestTemplate ordinary;
    private AgentRequest request;
    private boolean unitTest;
    private static final String HTTPS = "https://192.0.2.10:8001/test";

    @Before public void setup() throws Exception {
        Platform.getUuid();
        unitTest = CoreGlobalProperty.UNIT_TEST_ON;
        CoreGlobalProperty.UNIT_TEST_ON = false;
        rest = new RESTFacadeImpl();
        transport = mock(AgentTransport.class);
        secure = mock(TimeoutRestTemplate.class);
        ordinary = mock(TimeoutRestTemplate.class);
        set("agentTransport", transport);
        set("template", ordinary);
        request = rest.agentUrl("http://192.0.2.10:8001/test");
        when(transport.prepareEndpoint(eq(request), anyString())).thenReturn(
                new AgentTransport.Endpoint(URI.create(HTTPS), false));
        when(transport.template()).thenReturn(secure);
        when(secure.exchange(eq(HTTPS), any(HttpMethod.class), any(HttpEntity.class), eq(String.class)))
                .thenReturn(ResponseEntity.ok("{}"));
    }

    @After public void restore() {
        CoreGlobalProperty.UNIT_TEST_ON = unitTest;
    }

    @Test public void synchronousRequestUsesItsTargetOnceAndSelectsSecurePort() {
        String body = "{ \"sendCommandUrl\": \"https://report.example:9443/zstack/asyncrest/sendcommand\" }";
        rest.syncJsonPost(request, body, Void.class);
        verify(transport, times(1)).prepareEndpoint(request, "POST");
        ArgumentCaptor<HttpEntity> entity = ArgumentCaptor.forClass(HttpEntity.class);
        verify(secure).exchange(eq(HTTPS), eq(HttpMethod.POST), entity.capture(), eq(String.class));
        assertEquals(body, entity.getValue().getBody());
        verifyNoInteractions(ordinary);
    }

    @Test public void restHttpCarriesTargetWithoutUsingBusinessUuidHeaders() {
        rest.http(Void.class).withPath(request).withHeader("resourceUuid", "business-volume")
                .withBody("{}").withoutTimeout().withoutRetry().post();
        verify(transport, times(1)).prepareEndpoint(request, "POST");
        ArgumentCaptor<HttpEntity> entity = ArgumentCaptor.forClass(HttpEntity.class);
        verify(secure).exchange(eq(HTTPS), eq(HttpMethod.POST), entity.capture(), eq(String.class));
        assertEquals("{}", entity.getValue().getBody());
        assertEquals("business-volume", entity.getValue().getHeaders().getFirst("resourceUuid"));
        verifyNoInteractions(ordinary);
    }

    @Test public void headUsesTheSameExplicitTarget() {
        rest.syncHead(request);
        verify(transport, times(1)).prepareEndpoint(request, "HEAD");
        verify(secure).headForHeaders(URI.create(HTTPS));
        verifyNoInteractions(ordinary);
    }

    @Test public void actualMethodSelectsTheRequestAddressAndClientOnce() {
        when(transport.prepareEndpoint(eq(request), anyString())).thenCallRealMethod();
        when(transport.allowsLegacy("POST", "/test")).thenReturn(true);
        when(ordinary.exchange(eq(request.getUrl()), eq(HttpMethod.POST), any(HttpEntity.class), eq(String.class)))
                .thenReturn(ResponseEntity.ok("{}"));
        when(secure.exchange(eq(HTTPS), eq(HttpMethod.GET), any(HttpEntity.class), eq(String.class)))
                .thenReturn(ResponseEntity.ok("{}"));

        rest.syncJsonPost(request, "", Void.class);
        rest.syncJsonGet(request, "", Collections.emptyMap(), Void.class, null, -1);
        rest.syncHead(request);

        verify(ordinary).exchange(eq(request.getUrl()), eq(HttpMethod.POST), any(HttpEntity.class), eq(String.class));
        verify(secure).exchange(eq(HTTPS), eq(HttpMethod.GET), any(HttpEntity.class), eq(String.class));
        verify(secure).headForHeaders(URI.create(HTTPS));
        for (String method : new String[]{"POST", "GET", "HEAD"}) {
            verify(transport, times(1)).prepareEndpoint(request, method);
            verify(transport, times(1)).allowsLegacy(method, "/test");
        }
    }

    @Test public void asynchronousRequestKeepsTargetAndAuthenticatedCallback() throws Exception {
        set("thdf", mock(ThreadFacade.class, RETURNS_DEEP_STUBS));
        set("callbackUrl", "http://127.0.0.1:8080/zstack/asyncrest/callback");
        String selected = "http://192.0.2.20:8080/zstack/asyncrest/callback";
        String authenticated = "https://192.0.2.20:9443/zstack/asyncrest/callback";
        when(transport.callback(selected)).thenReturn(authenticated);
        AsyncRestTemplate asynchronous = mock(AsyncRestTemplate.class);
        when(transport.asyncTemplate()).thenReturn(asynchronous);
        when(asynchronous.exchange(anyString(), eq(HttpMethod.POST), any(HttpEntity.class), eq(String.class)))
                .thenReturn(new SettableListenableFuture<ResponseEntity<String>>());
        String body = "{ \"sendCommandUrl\": \"https://report.example:9443/zstack/asyncrest/sendcommand\" }";
        rest.asyncJsonPost(request, body, Collections.singletonMap(RESTConstant.CALLBACK_URL,
                selected), mock(AsyncRESTCallback.class), TimeUnit.SECONDS, 10);
        verify(transport, times(1)).prepareEndpoint(request, "POST");
        verify(transport).callback(selected);
        ArgumentCaptor<HttpEntity> entity = ArgumentCaptor.forClass(HttpEntity.class);
        verify(asynchronous).exchange(eq(HTTPS), eq(HttpMethod.POST), entity.capture(), eq(String.class));
        assertEquals(authenticated, entity.getValue().getHeaders().getFirst(RESTConstant.CALLBACK_URL));
        assertEquals(body, entity.getValue().getBody());
        assertEquals(body.getBytes(java.nio.charset.StandardCharsets.UTF_8).length,
                entity.getValue().getHeaders().getContentLength());
        verifyNoInteractions(ordinary);
    }

    @Test public void echoKeepsItsTargetThroughThePeriodicCall() throws Exception {
        ThreadFacade threads = mock(ThreadFacade.class);
        set("thdf", threads);
        when(secure.exchange(eq(HTTPS), eq(HttpMethod.POST), any(HttpEntity.class), eq(String.class),
                anyString(), anyLong(), anyLong())).thenReturn(ResponseEntity.ok(""));
        Completion completion = mock(Completion.class);
        rest.echo(request, completion, 1000, 10000);
        ArgumentCaptor<CancelablePeriodicTask> task = ArgumentCaptor.forClass(CancelablePeriodicTask.class);
        verify(threads).submitCancelablePeriodicTask(task.capture());
        assertTrue(task.getValue().run());
        verify(transport, times(1)).prepareEndpoint(request, "POST");
        verify(completion).success();
        verifyNoInteractions(ordinary);
    }

    @Test public void appBuildSystemKeepsHttpRequestAndCallback() throws Exception {
        String url = "http://192.0.2.10:7079/appcenter/rawapp/unzip";
        AgentRequest legacy = rest.agentUrl(url);
        when(transport.prepareEndpoint(legacy, "POST")).thenReturn(new AgentTransport.Endpoint(URI.create(url), true));
        set("thdf", mock(ThreadFacade.class, RETURNS_DEEP_STUBS));
        String callback = "http://127.0.0.1:8080/zstack/asyncrest/callback";
        set("callbackUrl", "http://127.0.0.2:8080/zstack/asyncrest/callback");
        set("path", "zstack");
        AsyncRestTemplate asynchronous = mock(AsyncRestTemplate.class);
        set("asyncRestTemplate", asynchronous);
        when(asynchronous.exchange(anyString(), eq(HttpMethod.POST), any(HttpEntity.class), eq(String.class)))
                .thenReturn(new SettableListenableFuture<ResponseEntity<String>>());
        rest.asyncJsonPost(legacy, "{}", Collections.singletonMap(RESTConstant.CALLBACK_URL, callback),
                mock(AsyncRESTCallback.class), TimeUnit.SECONDS, 10);
        verify(transport).prepareEndpoint(legacy, "POST");
        ArgumentCaptor<HttpEntity> entity = ArgumentCaptor.forClass(HttpEntity.class);
        verify(asynchronous).exchange(eq(url), eq(HttpMethod.POST), entity.capture(), eq(String.class));
        assertEquals(callback, entity.getValue().getHeaders().getFirst(RESTConstant.CALLBACK_URL));
        assertEquals("{}", entity.getValue().getBody());
        verify(transport, never()).callback(anyString());
        verify(transport, never()).asyncTemplate();
    }

    @Test public void ordinaryHttpDoesNotAcquireAnAgentIdentityFromItsUrl() {
        when(ordinary.exchange(eq(HTTPS), eq(HttpMethod.POST), any(HttpEntity.class), eq(String.class)))
                .thenReturn(ResponseEntity.ok("{}"));
        rest.syncJsonPost(HTTPS, "{}", Void.class);
        verifyNoInteractions(transport, secure);
        verify(ordinary).exchange(eq(HTTPS), eq(HttpMethod.POST), any(HttpEntity.class), eq(String.class));
    }

    @Test public void twoRequestsToTheSameAddressArePreparedIndependently() {
        AgentRequest other = rest.agentUrl(HTTPS);
        when(transport.prepareEndpoint(other, "POST")).thenReturn(new AgentTransport.Endpoint(URI.create(HTTPS), false));
        rest.syncJsonPost(request, "", Void.class);
        rest.syncJsonPost(other, "", Void.class);
        verify(transport).prepareEndpoint(request, "POST");
        verify(transport).prepareEndpoint(other, "POST");
        verify(secure, times(2)).exchange(eq(HTTPS), eq(HttpMethod.POST), any(HttpEntity.class), eq(String.class));
    }

    @Test public void resolvedTargetIsUsedForSendingAndLegacyCallbackSource() throws Exception {
        String original = "http://agent.example:7777/test";
        String selected = "http://192.0.2.10:7777/test";
        AgentTransport.Endpoint endpoint = new AgentTransport.Endpoint(URI.create(original), true);
        set("thdf", mock(ThreadFacade.class, RETURNS_DEEP_STUBS));
        AsyncRestTemplate asynchronous = mock(AsyncRestTemplate.class);
        set("asyncRestTemplate", asynchronous);
        when(asynchronous.exchange(anyString(), eq(HttpMethod.POST), any(HttpEntity.class), eq(String.class)))
                .thenReturn(new SettableListenableFuture<ResponseEntity<String>>());
        java.lang.reflect.Method dispatch = RESTFacadeImpl.class.getDeclaredMethod("dispatchAsyncJsonRequest", String.class,
                String.class, String.class, java.util.Map.class, HttpMethod.class, AsyncRESTCallback.class, TimeUnit.class,
                long.class, String.class, String.class, String.class, boolean.class, AgentTransport.Endpoint.class);
        dispatch.setAccessible(true);
        dispatch.invoke(rest, original, selected, "{}", null, HttpMethod.POST, mock(AsyncRESTCallback.class), TimeUnit.SECONDS,
                10L, "http://192.0.2.20:8080/zstack/asyncrest/callback", "agent.example", "{}", false, endpoint);
        verify(asynchronous).exchange(eq(selected), eq(HttpMethod.POST), any(HttpEntity.class), eq(String.class));
        Field field = RESTFacadeImpl.class.getDeclaredField("wrappers");
        field.setAccessible(true);
        Object wrapper = ((java.util.Map<?, ?>) field.get(rest)).values().iterator().next();
        java.lang.reflect.Method peer = wrapper.getClass().getMethod("getAgentEndpoint");
        peer.setAccessible(true);
        assertEquals(URI.create(selected), ((AgentTransport.Endpoint) peer.invoke(wrapper)).address);
    }

    @Test public void localConsolePingDoesNotNeedASendCommandUrl() {
        String url = "https://127.0.0.1:7758/console/ping";
        AgentRequest console = rest.agentUrl(url);
        when(transport.prepareEndpoint(console, "POST")).thenReturn(
                new AgentTransport.Endpoint(URI.create(url), false));
        when(secure.exchange(eq(url), eq(HttpMethod.POST), any(HttpEntity.class), eq(String.class)))
                .thenReturn(ResponseEntity.ok("{}"));

        rest.syncJsonPost(console, "{}", Void.class);

        ArgumentCaptor<HttpEntity> entity = ArgumentCaptor.forClass(HttpEntity.class);
        verify(secure).exchange(eq(url), eq(HttpMethod.POST), entity.capture(), eq(String.class));
        assertEquals("{}", entity.getValue().getBody());
        verify(transport, never()).callback(anyString());
        verifyNoInteractions(ordinary);
    }

    private void set(String name, Object value) throws Exception {
        Field field = RESTFacadeImpl.class.getDeclaredField(name);
        field.setAccessible(true);
        field.set(rest, value);
    }
}
