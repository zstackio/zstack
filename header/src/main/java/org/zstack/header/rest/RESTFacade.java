package org.zstack.header.rest;

import org.apache.http.conn.ssl.NoopHostnameVerifier;
import org.apache.http.impl.client.HttpClients;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.ResponseEntity;
import org.springframework.http.client.HttpComponentsClientHttpRequestFactory;
import org.springframework.http.converter.HttpMessageConverter;
import org.springframework.http.converter.StringHttpMessageConverter;
import org.springframework.web.client.RestTemplate;
import org.zstack.header.core.Completion;
import org.zstack.header.errorcode.ErrorCode;

import javax.net.ssl.SSLContext;
import javax.servlet.http.HttpServletRequest;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;

public interface RESTFacade {
    /**
     * Marks a request for Agent transport. The actual method and path select mTLS
     * unless {@link AllowLegacy} permits HTTP. Async calls retain the dispatched
     * endpoint to authenticate callbacks. Plain String overloads skip this policy.
     */
    AgentRequest agentUrl(String url);

    /** Builds the HTTPS send-command URL for the default MN address. */
    String agentSendCommandUrl();

    /** Builds the HTTPS send-command URL for the specified MN address. */
    String agentSendCommandUrl(String managementHost);

    void asyncJsonPost(String url, Object body, Map<String, String> headers, AsyncRESTCallback callback, TimeUnit unit, long timeout);

    void asyncJsonPost(String url, Object body, AsyncRESTCallback callback, TimeUnit unit, long timeout);

    void asyncJsonPostWithSafeLogging(String url, Object body, AsyncRESTCallback callback, TimeUnit unit, long timeout);

    void asyncJsonPost(String url, String body, AsyncRESTCallback callback, TimeUnit unit, long timeout);

    void asyncJsonPost(String url, String body, Map<String, String> headers, AsyncRESTCallback callback, TimeUnit unit, long timeout);

    void asyncJsonPost(String url, Object body, Map<String, String> headers, AsyncRESTCallback callback);

    void asyncJsonPost(String url, Object body, AsyncRESTCallback callback);

    void asyncJsonPost(String url, String body, AsyncRESTCallback callback);
    void asyncJsonDelete(String url, String body, Map<String, String> headers, AsyncRESTCallback callback, TimeUnit unit, long timeout);
    void asyncJsonGet(String url, String body, Map<String, String> headers, AsyncRESTCallback callback, TimeUnit unit, long timeout);

    void asyncJson(final String url, final String body, Map<String, String> headers, HttpMethod method, final AsyncRESTCallback callback, final TimeUnit unit, final long timeout);

    /** Posts an object asynchronously with headers and a timeout. See {@link #agentUrl(String) Agent policy}. */
    void asyncJsonPost(AgentRequest url, Object body, Map<String, String> headers, AsyncRESTCallback callback, TimeUnit unit, long timeout);

    /** Posts an object asynchronously with a timeout. See {@link #agentUrl(String) Agent policy}. */
    void asyncJsonPost(AgentRequest url, Object body, AsyncRESTCallback callback, TimeUnit unit, long timeout);

    /** Posts asynchronously with protected request logging. See {@link #agentUrl(String) Agent policy}. */
    void asyncJsonPostWithSafeLogging(AgentRequest url, Object body, AsyncRESTCallback callback, TimeUnit unit, long timeout);

    /** Posts serialized JSON asynchronously with a timeout. See {@link #agentUrl(String) Agent policy}. */
    void asyncJsonPost(AgentRequest url, String body, AsyncRESTCallback callback, TimeUnit unit, long timeout);

    /** Posts serialized JSON asynchronously with headers and a timeout. See {@link #agentUrl(String) Agent policy}. */
    void asyncJsonPost(AgentRequest url, String body, Map<String, String> headers, AsyncRESTCallback callback, TimeUnit unit, long timeout);

    /** Posts an object asynchronously with headers. See {@link #agentUrl(String) Agent policy}. */
    void asyncJsonPost(AgentRequest url, Object body, Map<String, String> headers, AsyncRESTCallback callback);

    /** Posts an object asynchronously. See {@link #agentUrl(String) Agent policy}. */
    void asyncJsonPost(AgentRequest url, Object body, AsyncRESTCallback callback);

    /** Posts serialized JSON asynchronously. See {@link #agentUrl(String) Agent policy}. */
    void asyncJsonPost(AgentRequest url, String body, AsyncRESTCallback callback);

    /** Sends JSON asynchronously using the specified HTTP method. See {@link #agentUrl(String) Agent policy}. */
    void asyncJson(final AgentRequest url, final String body, Map<String, String> headers, HttpMethod method, final AsyncRESTCallback callback, final TimeUnit unit, final long timeout);

    /** Posts an object and decodes the response. See {@link #agentUrl(String) Agent policy}. */
    <T> T syncJsonPost(AgentRequest url, Object body, Class<T> returnClass);

    /** Posts an object with a timeout and decodes the response. See {@link #agentUrl(String) Agent policy}. */
    <T> T syncJsonPost(AgentRequest url, Object body, Class<T> returnClass, TimeUnit unit, long timeout);

    /** Posts serialized JSON and decodes the response. See {@link #agentUrl(String) Agent policy}. */
    <T> T syncJsonPost(AgentRequest url, String body, Class<T> returnClass);

    /** Posts serialized JSON with headers. See {@link #agentUrl(String) Agent policy}. */
    <T> T syncJsonPost(AgentRequest url, String body, Map<String, String> headers, Class<T> returnClass);

    /** Posts serialized JSON with headers and a timeout. See {@link #agentUrl(String) Agent policy}. */
    <T> T syncJsonPost(AgentRequest url, String body, Map<String, String> headers, Class<T> returnClass, TimeUnit unit, long timeout);

    /** Sends a GET with headers and a timeout. See {@link #agentUrl(String) Agent policy}. */
    <T> T syncJsonGet(AgentRequest url, String body, Map<String, String> headers, Class<T> returnClass, TimeUnit unit, long timeout);

    /** Returns the headers from a HEAD request. See {@link #agentUrl(String) Agent policy}. */
    HttpHeaders syncHead(AgentRequest url);

    /** Checks reachability by POST with the default interval and timeout. See {@link #agentUrl(String) Agent policy}. */
    void echo(AgentRequest url, Completion callback);

    /** Checks reachability by POST with the supplied interval and timeout. See {@link #agentUrl(String) Agent policy}. */
    void echo(AgentRequest url, Completion callback, long inverval, long timeout);

    int failPendingCallsForResourceBefore(String resourceUuid, long cutoffMillis, ErrorCode err);

    <T> T syncJsonPost(String url, Object body, Class<T> returnClass);

    <T> T syncJsonPost(String url, Object body, Class<T> returnClass, TimeUnit unit, long timeout);

    <T> T syncJsonPost(String url, String body, Class<T> returnClass);

    <T> T syncJsonPost(String url, String body, Map<String, String> headers, Class<T> returnClass);

    <T> T syncJsonPost(String url, String body, Map<String, String> headers, Class<T> returnClass, TimeUnit unit, long timeout);

    /**
     * ZStack's agents only use sync/async post method
     * delete and get methods used for outsides plugins
     */
    <T> T syncJsonDelete(String url, String body, Map<String, String> headers, Class<T> returnClass);

    <T> T syncJsonDelete(String url, String body, Map<String, String> headers, Class<T> returnClass, TimeUnit unit, long timeout);

    <T> T syncJsonGet(String url, String body, Map<String, String> headers, Class<T> returnClass);

    <T> T syncJsonGet(String url, String body, Map<String, String> headers, Class<T> returnClass, TimeUnit unit, long timeout);

    <T> T syncJsonPut(String url, String body, Map<String, String> headers, Class<T> returnClass);

    <T> T syncJsonPut(String url, String body, Map<String, String> headers, Class<T> returnClass, TimeUnit unit, long timeout);

    <T> RestHttp<T> http(Class<T> returnClass);

    ResponseEntity<String> syncRawJson(String url, HttpEntity<String> req, HttpMethod method, TimeUnit unit, long timeout);

    HttpHeaders syncHead(String url);

    HttpEntity<String> httpServletRequestToHttpEntity(HttpServletRequest req);

    RestTemplate getRESTTemplate();

    void echo(String url, Completion callback);

    void echo(String url, Completion callback, long inverval, long timeout);

    Map<String, HttpCallStatistic> getStatistics();

    <T> void registerSyncHttpCallHandler(String path, Class<T> objectType, SyncHttpCallHandler<T> handler);

    <T> void registerSyncHttpStatusBodyCallHandler(String path, Class<T> objectType,
                                                   SyncHttpStatusBodyCallHandler<T> handler);

    String getBaseUrl();

    /**
     * Builds the management REST base URL for the specified host.
     *
     * @param hostName management host name or IP address
     * @return base URL using the configured management port and path
     */
    String buildBaseUrl(String hostName);

    String getSendCommandUrl();

    /**
     * Builds the management command-channel URL for the specified host.
     *
     * @param hostName management host name or IP address
     * @return command-channel URL using the configured management port and path
     */
    String buildSendCommandUrl(String hostName);

    String getCallbackUrl();

    /**
     * Builds an async REST callback URL using the specified callback host name or IP address.
     *
     * @param hostName callback host name or IP address
     * @return callback URL reachable by agents
     */
    String buildCallbackUrl(String hostName);

    String getHostName();

    int getPort();

    String makeUrl(String path);

    Runnable installBeforeAsyncJsonPostInterceptor(BeforeAsyncJsonPostInterceptor interceptor);

    static void setMessageConverter(List<HttpMessageConverter<?>> converters) {
        StringHttpMessageConverter stringHttpMessageConverter = new StringHttpMessageConverter(StandardCharsets.UTF_8);
        stringHttpMessageConverter.setWriteAcceptCharset(true);

        for (int i = 0; i < converters.size(); i++) {
            if (converters.get(i) instanceof StringHttpMessageConverter) {
                converters.remove(i);
                converters.add(i, stringHttpMessageConverter);
                break;
            }
        }
    }

    // timeout are in milliseconds
    static TimeoutRestTemplate createRestTemplate(int readTimeout, int connectTimeout) {
        HttpComponentsClientHttpRequestFactory factory = new TimeoutHttpComponentsClientHttpRequestFactory();
        factory.setReadTimeout(readTimeout);
        factory.setConnectTimeout(connectTimeout);
        factory.setConnectionRequestTimeout(connectTimeout * 2);

        SSLContext sslContext = DefaultSSLVerifier.getSSLContext(DefaultSSLVerifier.trustAllCerts);

        if (sslContext != null) {
            factory.setHttpClient(HttpClients.custom()
                    .setSSLHostnameVerifier(new NoopHostnameVerifier())
                    .setSSLContext(sslContext)
                    .build());
        }

        TimeoutRestTemplate template = new TimeoutRestTemplate(factory);
        setMessageConverter(template.getMessageConverters());

        return template;
    }
}
