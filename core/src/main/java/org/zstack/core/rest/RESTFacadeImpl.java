package org.zstack.core.rest;

import io.opentelemetry.api.trace.Span;
import io.opentelemetry.api.trace.SpanKind;
import io.opentelemetry.api.trace.StatusCode;
import io.opentelemetry.context.Context;
import io.opentelemetry.context.Scope;
import org.apache.http.HttpStatus;
import org.apache.http.conn.ConnectionKeepAliveStrategy;
import org.apache.http.impl.client.DefaultConnectionKeepAliveStrategy;
import org.apache.http.impl.nio.client.CloseableHttpAsyncClient;
import org.apache.http.impl.nio.client.HttpAsyncClients;
import org.apache.http.impl.nio.conn.PoolingNHttpClientConnectionManager;
import org.apache.http.impl.nio.reactor.DefaultConnectingIOReactor;
import org.apache.http.impl.nio.reactor.IOReactorConfig;
import org.apache.http.nio.reactor.IOReactorException;
import org.apache.logging.log4j.ThreadContext;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.*;
import org.springframework.http.client.HttpComponentsAsyncClientHttpRequestFactory;
import org.springframework.util.concurrent.ListenableFuture;
import org.springframework.web.client.*;
import org.springframework.web.util.UriComponentsBuilder;
import org.zstack.core.CoreGlobalProperty;
import org.zstack.core.ManagedComponentEndpoint;
import org.zstack.core.MessageCommandRecorder;
import org.zstack.core.Platform;
import org.zstack.core.debug.DebugManager;
import org.zstack.core.log.LogSafeGson;
import org.zstack.core.retry.Retry;
import org.zstack.core.retry.RetryCondition;
import org.zstack.core.telemetry.MessageTracingHelper;
import org.zstack.core.telemetry.TelemetryFacade;
import org.zstack.core.telemetry.TelemetryGlobalProperty;
import org.zstack.core.thread.AsyncThread;
import org.zstack.core.thread.CancelablePeriodicTask;
import org.zstack.core.thread.Task;
import org.zstack.core.thread.ThreadFacade;
import org.zstack.core.thread.ThreadFacadeImpl.TimeoutTaskReceipt;
import org.zstack.core.timeout.ApiTimeoutManager;
import org.zstack.core.validation.ValidationFacade;
import org.zstack.header.Constants;
import org.zstack.header.core.Completion;
import org.zstack.header.core.ReturnValueCompletion;
import org.zstack.header.errorcode.ErrorCode;
import org.zstack.header.errorcode.ErrorableValue;
import org.zstack.header.errorcode.OperationFailureException;
import org.zstack.header.errorcode.SysErrors;
import org.zstack.header.exception.CloudRuntimeException;
import org.zstack.header.rest.*;
import org.zstack.utils.ExceptionDSL;
import org.zstack.utils.IptablesUtils;
import org.zstack.utils.Utils;
import org.zstack.utils.gson.JSONObjectUtil;
import org.zstack.utils.logging.CLogger;
import org.zstack.utils.network.IPv6NetworkUtils;
import org.zstack.utils.network.NetworkUtils;

import javax.servlet.http.HttpServletRequest;
import javax.servlet.http.HttpServletResponse;
import java.io.BufferedReader;
import java.io.IOException;
import java.net.URI;
import java.net.URISyntaxException;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Consumer;

import static org.zstack.core.Platform.*;
import static org.zstack.utils.clouderrorcode.CloudOperationsErrorCode.*;

public class RESTFacadeImpl implements RESTFacade {
    private static final CLogger logger = Utils.getSafeLogger(RESTFacadeImpl.class);
    private static final String HTTPS_SCHEME = "https";
    
    @Autowired
    private ThreadFacade thdf;
    @Autowired
    private ApiTimeoutManager timeoutMgr;
    @Autowired
    private ValidationFacade vf;

    private TelemetryFacade telemetryFacade;

    private String hostname;
    private int port = 8080;
    private String path;
    private String callbackUrl;
    private TimeoutRestTemplate template;
    private AsyncRestTemplate asyncRestTemplate;
    private String baseUrl;
    private String sendCommandUrl;
    private String callbackHostName;
    private final AgentTransport agentTransport = new AgentTransport();

    private final int notifiedFailureHttpTasksSize = 128;

    final private Map<String, HttpCallStatistic> statistics = new ConcurrentHashMap<String, HttpCallStatistic>();
    final private Map<String, HttpCallHandlerWrapper> httpCallhandlers = new ConcurrentHashMap<String, HttpCallHandlerWrapper>();
    private final List<BeforeAsyncJsonPostInterceptor> interceptors = new ArrayList<BeforeAsyncJsonPostInterceptor>();

    private interface AsyncHttpWrapper {
        void fail(ErrorCode err);

        void success(HttpEntity<String> responseEntity);

        String getResourceUuid();

        long getSentAtMillis();

        /** Returns the dispatched endpoint for callback authentication, or {@code null} for ordinary REST calls. */
        AgentTransport.Endpoint getAgentEndpoint();
    }

    private interface HttpCallHandlerWrapper {
        String handle(HttpEntity<String> entity);

        default void handle(HttpEntity<String> entity, HttpServletResponse response) {
            String body = handle(entity);
            response.setStatus(HttpStatus.SC_OK);
            if (body != null) {
                response.setContentType(RESTConstant.APP_JSON_UTF8);
                try {
                    response.getWriter().write(body);
                } catch (IOException e) {
                    throw new CloudRuntimeException(e);
                }
            }
        }

        HttpCallHandler getHandler();
    }

    final private Map<String, AsyncHttpWrapper> wrappers = new ConcurrentHashMap<String, AsyncHttpWrapper>();
    final private Map<String, String> notifiedFailureHttpTasks = Collections.synchronizedMap(new LinkedHashMap<String, String>(notifiedFailureHttpTasksSize, 0.9f, true) {
        @Override
        protected boolean removeEldestEntry(Map.Entry eldest) {
            return this.size() > notifiedFailureHttpTasksSize;
        }
    });

    private TelemetryFacade getTelemetryFacade() {
        if (telemetryFacade == null && TelemetryGlobalProperty.ENABLED) {
            telemetryFacade = Platform.getComponentLoader().getComponentNoExceptionWhenNotExisting(TelemetryFacade.class);
        }
        return telemetryFacade;
    }

    private boolean isTelemetryEnabled() {
        return TelemetryGlobalProperty.ENABLED && getTelemetryFacade() != null && getTelemetryFacade().isEnabled();
    }

    private void injectTraceHeaders(HttpHeaders headers) {
        if (!isTelemetryEnabled()) {
            return;
        }

        String traceparent = ThreadContext.get(Constants.THREAD_CONTEXT_TRACEPARENT);
        if (traceparent != null && !traceparent.isEmpty()) {
            headers.set(Constants.HTTP_HEADER_TRACEPARENT, traceparent);
        }
        String tracestate = ThreadContext.get(Constants.THREAD_CONTEXT_TRACESTATE);
        if (tracestate != null && !tracestate.isEmpty()) {
            headers.set(Constants.HTTP_HEADER_TRACESTATE, tracestate);
        }
    }

    private void endSpanAndScope(Span span, Scope scope) {
        if (span != null) {
            try {
                span.end();
            } catch (Exception e) {
                logger.trace("Failed to end HTTP span", e);
            }
        }
        // Scope has already been closed in the creating thread, only handle span here
        // If scope is not null (theoretically should not happen), still try to close it to avoid resource leaks
        if (scope != null) {
            try {
                scope.close();
            } catch (Exception e) {
                logger.trace("Failed to close HTTP scope", e);
            }
        }
    }

    void init() {
        DebugManager.registerDebugSignalHandler("DumpRestStats", () -> {
            StringBuilder sb = new StringBuilder();
            sb.append("\n================ BEGIN: REST CALL Statistics ===================\n");
            if (!CoreGlobalProperty.PROFILER_HTTP_CALL) {
                sb.append("# rest call profiler is off\n");
            } else {
                List<HttpCallStatistic> hstats = new ArrayList<HttpCallStatistic>(getStatistics().values());
                hstats.sort((o1, o2) -> (int) (o2.getTotalTime() - o1.getTotalTime()));
                for (HttpCallStatistic stat : hstats) {
                    sb.append(stat.toString());
                    sb.append("\n");
                }
            }
            sb.append("================ END: REST CALL Statistics =====================\n");
            logger.debug(sb.toString());
        });

        DebugManager.registerDebugSignalHandler("DumpFailedRestTasks", () -> {
            StringBuilder sb = new StringBuilder();
            sb.append("\n================ BEGIN: FAILED REST CALL TASKS ===================\n");
            synchronized (notifiedFailureHttpTasks) {
                notifiedFailureHttpTasks.forEach((k, v) -> sb.append(String.format("task[%s] failed because no 'callback found for taskUuid'. request body: %s\n", k, v)));
            }
            sb.append("================ END: FAILED REST CALL TASKS =====================\n");
            logger.debug(sb.toString());
        });

        port = Platform.getManagementNodeServicePort();

        boolean ipv6Enabled = Platform.getManagementServerIp6() != null;
        for (int restPort : new int[]{port, Platform.getAgentMtlsPort()}) {
            installRestPortFirewallRules(restPort, ipv6Enabled,
                    IptablesUtils::insertRuleToFilterTable, IptablesUtils::insertRuleToFilterTableV6);
        }

        if ("AUTO".equals(hostname)) {
            callbackHostName = Platform.getManagementServerIp();
        } else {
            callbackHostName = hostname.trim();
        }

        String url = buildBaseUrl(callbackHostName, port, path);
        callbackUrl = buildCallbackUrl(callbackHostName, port, path);
        baseUrl = url;
        sendCommandUrl = buildSendCommandUrl(callbackHostName, port, path);

        logger.debug(String.format("RESTFacade built callback url: %s", callbackUrl));
        template = RESTFacade.createRestTemplate(CoreGlobalProperty.REST_FACADE_READ_TIMEOUT, CoreGlobalProperty.REST_FACADE_CONNECT_TIMEOUT);
        asyncRestTemplate = createAsyncRestTemplate(
                CoreGlobalProperty.REST_FACADE_READ_TIMEOUT,
                CoreGlobalProperty.REST_FACADE_CONNECT_TIMEOUT,
                CoreGlobalProperty.REST_FACADE_MAX_PER_ROUTE,
                CoreGlobalProperty.REST_FACADE_MAX_TOTAL);
    }

    @Override
    public AgentRequest agentUrl(String url) {
        return AgentRequest.fromHttpUrl(url);
    }

    @Override
    public String agentSendCommandUrl() {
        return agentSendCommandUrl(getHostName());
    }

    @Override
    public String agentSendCommandUrl(String managementHost) {
        return UriComponentsBuilder.fromHttpUrl(buildSendCommandUrl(managementHost, Platform.getAgentMtlsPort(), path))
                .scheme("https").build().toUriString();
    }

    public AgentTransport getAgentTransport() { return agentTransport; }

    private TimeoutRestTemplate requestTemplate(AgentTransport.Endpoint endpoint) {
        return endpoint == null || endpoint.legacy ? template : agentTransport.template();
    }

    public static String buildBaseUrl(String hostName, int port, String path) {
        String url = IPv6NetworkUtils.buildHttpUrl(hostName, port);
        if (path != null && !path.isEmpty()) {
            url = String.format("%s/%s", url, path);
        }
        return UriComponentsBuilder.fromHttpUrl(url).build().toUriString();
    }

    static void installRestPortFirewallRules(int port, boolean ipv6Enabled,
                                             Consumer<String> ipv4RuleInstaller,
                                             Consumer<String> ipv6RuleInstaller) {
        String rule = String.format("-A INPUT -p tcp -m state --state NEW -m tcp --dport %s -j ACCEPT", port);
        ipv4RuleInstaller.accept(rule);
        if (ipv6Enabled) {
            ipv6RuleInstaller.accept(rule);
        }
    }

    public static String buildCallbackUrl(String hostName, int port, String path) {
        UriComponentsBuilder ub = UriComponentsBuilder.fromHttpUrl(buildBaseUrl(hostName, port, path));
        ub.path(RESTConstant.CALLBACK_PATH);
        return ub.build().toUriString();
    }

    public static ErrorableValue<String> selectCallbackUrl(String requestUrl, Map<String, String> headers, String defaultCallbackUrl, int port, String path) {
        if (hasCallbackUrlHeader(headers) || CoreGlobalProperty.UNIT_TEST_ON) {
            return ErrorableValue.of(defaultCallbackUrl);
        }

        String host = extractRequestHost(requestUrl);
        if (host == null) {
            return ErrorableValue.of(defaultCallbackUrl);
        }

        ErrorableValue<ManagedComponentEndpoint> endpoint = resolveRequestEndpoint(host);
        if (!endpoint.isSuccess()) {
            return ErrorableValue.ofErrorCode(endpoint.error);
        }
        return ErrorableValue.of(buildCallbackUrl(endpoint.result.getCurrentManagementNodeAddress(), port, path));
    }

    private static boolean hasCallbackUrlHeader(Map<String, String> headers) {
        return headers != null && headers.keySet().stream().anyMatch(RESTConstant.CALLBACK_URL::equalsIgnoreCase);
    }

    private static ErrorableValue<ManagedComponentEndpoint> resolveRequestEndpoint(String host) {
        ErrorableValue<List<ManagedComponentEndpoint>> endpoints = Platform.resolveManagedComponentEndpointCandidates(host);
        if (!endpoints.isSuccess()) {
            return ErrorableValue.ofErrorCode(endpoints.error);
        }
        return ErrorableValue.of(endpoints.result.get(0));
    }

    private static boolean isHttpsHostname(String requestUrl, String host) {
        try {
            return HTTPS_SCHEME.equalsIgnoreCase(new URI(requestUrl).getScheme()) && !NetworkUtils.isIpAddress(host);
        } catch (URISyntaxException e) {
            return false;
        }
    }

    private static String replaceRequestHost(String requestUrl, String connectIp) {
        try {
            URI uri = new URI(requestUrl);
            StringBuilder replaced = new StringBuilder(uri.getScheme()).append("://");
            if (uri.getRawUserInfo() != null) {
                replaced.append(uri.getRawUserInfo()).append('@');
            }
            replaced.append(IPv6NetworkUtils.formatHostForUrl(connectIp));
            if (uri.getPort() != -1) {
                replaced.append(':').append(uri.getPort());
            }
            if (uri.getRawPath() != null) {
                replaced.append(uri.getRawPath());
            }
            if (uri.getRawQuery() != null) {
                replaced.append('?').append(uri.getRawQuery());
            }
            if (uri.getRawFragment() != null) {
                replaced.append('#').append(uri.getRawFragment());
            }
            return replaced.toString();
        } catch (URISyntaxException e) {
            throw new CloudRuntimeException(String.format("cannot replace request host in url[%s]", requestUrl), e);
        }
    }

    private static String buildRequestHostHeader(String requestUrl) {
        try {
            URI uri = new URI(requestUrl);
            String host = uri.getHost();
            if (host == null) {
                return null;
            }
            String authority = IPv6NetworkUtils.formatHostForUrl(host);
            return uri.getPort() == -1 ? authority : authority + ":" + uri.getPort();
        } catch (URISyntaxException e) {
            return null;
        }
    }

    private static String extractRequestHost(String requestUrl) {
        try {
            return IPv6NetworkUtils.stripHostUrlBrackets(new URI(requestUrl).getHost());
        } catch (URISyntaxException | IllegalArgumentException e) {
            return null;
        }
    }

    public static String buildSendCommandUrl(String hostName, int port, String path) {
        UriComponentsBuilder ub = UriComponentsBuilder.fromHttpUrl(buildBaseUrl(hostName, port, path));
        ub.path(RESTConstant.COMMAND_CHANNEL_PATH);
        return ub.build().toUriString();
    }

    // cap the agent-advertised keep-alive to keepAliveMs; also cap when the agent sends none (duration < 0)
    static long cappedKeepAlive(long serverDuration, long capMs) {
        return (serverDuration < 0 || serverDuration > capMs) ? capMs : serverDuration;
    }

    // timeout are in milliseconds
    private static AsyncRestTemplate createAsyncRestTemplate(int readTimeout, int connectTimeout, int maxPerRoute, int maxTotal) {
        PoolingNHttpClientConnectionManager connectionManager;
        try {
            connectionManager = new PoolingNHttpClientConnectionManager(new DefaultConnectingIOReactor(IOReactorConfig.DEFAULT));
        } catch (IOReactorException ex) {
            throw new CloudRuntimeException(ex);
        }

        connectionManager.setDefaultMaxPerRoute(maxPerRoute);
        connectionManager.setMaxTotal(maxTotal);

        // cap client keep-alive below agent socket_timeout so we never reuse a connection the agent already closed
        final long keepAliveMs = CoreGlobalProperty.REST_FACADE_KEEPALIVE_TIME;
        ConnectionKeepAliveStrategy keepAliveStrategy = (response, context) ->
                cappedKeepAlive(DefaultConnectionKeepAliveStrategy.INSTANCE.getKeepAliveDuration(response, context), keepAliveMs);

        CloseableHttpAsyncClient httpAsyncClient = HttpAsyncClients.custom()
                .setConnectionManager(connectionManager)
                .setKeepAliveStrategy(keepAliveStrategy)
                .build();

        HttpComponentsAsyncClientHttpRequestFactory cf = new HttpComponentsAsyncClientHttpRequestFactory(httpAsyncClient);
        cf.setConnectTimeout(connectTimeout);
        cf.setReadTimeout(readTimeout);
        cf.setConnectionRequestTimeout(connectTimeout * 2);

        AsyncRestTemplate asyncRestTemplate = new AsyncRestTemplate(cf);
        RESTFacade.setMessageConverter(asyncRestTemplate.getMessageConverters());

        return asyncRestTemplate;
    }

    void notifyCallback(HttpServletRequest req, HttpServletResponse rsp) {
        String taskUuid = req.getHeader(RESTConstant.TASK_UUID);
        try {
            HttpEntity<String> entity = this.httpServletRequestToHttpEntity(req);
            if (taskUuid == null) {
                rsp.sendError(HttpStatus.SC_BAD_REQUEST, "No 'taskUuid' found in the header");
                logger.warn(String.format("Received a callback request, but no 'taskUuid' found in headers. request body: %s", entity.getBody()));
                return;
            }

            AsyncHttpWrapper wrapper = wrappers.get(taskUuid);
            if (wrapper == null) {
                rsp.sendError(HttpStatus.SC_NOT_FOUND, String.format("No callback found for taskUuid[%s]", taskUuid));
                logger.warn(String.format("Received a callback request, but no 'callback found for taskUuid[%s]. request body: %s", taskUuid, entity.getBody()));
                notifiedFailureHttpTasks.put(taskUuid, entity.getBody());
                return;
            }

            try {
                agentTransport.verifyCallback(wrapper.getAgentEndpoint(), req);
            } catch (Exception e) {
                logger.warn(String.format("Agent callback rejected: path=%s taskUuid=%s remote=%s reason=%s",
                        req.getRequestURI(), taskUuid, req.getRemoteAddr(), authenticationFailureReason(e)));
                rsp.sendError(HttpStatus.SC_FORBIDDEN, "Agent callback authentication failed");
                return;
            }
            rsp.setStatus(HttpStatus.SC_OK);
            wrapper.success(entity);
        } catch (IOException e) {
            logger.warn(e.getMessage(), e);
        } catch (Throwable t) {
            try {
                rsp.sendError(HttpStatus.SC_INTERNAL_SERVER_ERROR, t.getMessage());
            } catch (IOException e) {
                logger.warn(e.getMessage(), e);
            }
        }
    }

    private static String authenticationFailureReason(Exception error) {
        return error.getClass() == SecurityException.class ? error.getMessage() : error.getClass().getSimpleName();
    }

    void sendCommand(HttpServletRequest req, HttpServletResponse rsp) {
        String commandPath = req.getHeader(RESTConstant.COMMAND_PATH);
        try {
            HttpEntity<String> entity = this.httpServletRequestToHttpEntity(req);
            if (commandPath == null) {
                rsp.sendError(HttpStatus.SC_BAD_REQUEST, "No 'commandPath' found in the header");
                logger.warn(String.format("Received a command, but no 'taskUuid' found in headers. request body: %s", entity.getBody()));
                return;
            }

            HttpCallHandlerWrapper handler = httpCallhandlers.get(commandPath);
            if (handler == null) {
                rsp.sendError(HttpStatus.SC_NOT_FOUND, String.format("no handler found for the command path[%s]", commandPath));
                logger.warn(String.format("Received a command, but no handler found for the path[%s]. request body: %s", commandPath, entity.getBody()));
                return;
            }

            try {
                if (!CoreGlobalProperty.UNIT_TEST_ON && req.isSecure()) {
                    agentTransport.verifyMtlsCallback(req);
                }
            } catch (Exception e) {
                logger.warn(String.format("Agent report rejected: path=%s taskUuid=%s remote=%s reason=%s",
                        commandPath, req.getHeader(RESTConstant.TASK_UUID), req.getRemoteAddr(), authenticationFailureReason(e)));
                rsp.sendError(HttpStatus.SC_FORBIDDEN, "Agent report authentication failed");
                return;
            }
            handler.handle(entity, rsp);
        } catch (IOException e) {
            logger.warn(e.getMessage(), e);
        } catch (Throwable t) {
            logger.warn(t.getMessage(), t);
            try {
                rsp.sendError(HttpStatus.SC_INTERNAL_SERVER_ERROR, t.getMessage());
            } catch (IOException e) {
                logger.warn(e.getMessage(), e);
            }
        }
    }


    public void setHostname(String hostname) {
        this.hostname = hostname;
    }

    public void setPort(int port) {
        this.port = port;
    }

    public void setPath(String path) {
        this.path = path;
    }

    @Override
    public void asyncJsonPost(String url, Object body, Map<String, String> headers, AsyncRESTCallback callback, TimeUnit unit, long timeout) {
        // for unit test finding invocation chain
        if (CoreGlobalProperty.UNIT_TEST_ON) {
            MessageCommandRecorder.record(body.getClass());
        }
        String bodyStr = JSONObjectUtil.toJsonString(body);
        asyncJsonPost(url, bodyStr, headers, callback, unit, timeout);
    }

    @Override
    public void asyncJsonPostWithSafeLogging(String url, Object body, AsyncRESTCallback callback, TimeUnit unit, long timeout) {
        if (CoreGlobalProperty.UNIT_TEST_ON) {
            MessageCommandRecorder.record(body.getClass());
        }
        String wireBody = JSONObjectUtil.toJsonString(body);
        String logBody;
        try {
            logBody = LogSafeGson.toJson(body);
        } catch (RuntimeException error) {
            logger.warn("Cannot render protected REST request body: " + error.getClass().getName());
            logBody = "[protected request body omitted: safe serialization failed]";
        }
        asyncJson(url, wireBody, null, HttpMethod.POST, callback, unit, timeout, logBody, true);
    }

    @Override
    public void asyncJsonPost(String url, Object body, AsyncRESTCallback callback, TimeUnit unit, long timeout) {
        asyncJsonPost(url, body, null, callback, unit, timeout);
    }

    @Override
    public void asyncJsonPost(final String url, final String body, final AsyncRESTCallback callback, final TimeUnit unit, final long timeout) {
        asyncJsonPost(url, body, null, callback, unit, timeout);
    }

    @Override
    public void asyncJsonPost(final String url, final String body, Map<String, String> headers, final AsyncRESTCallback callback, final TimeUnit unit, final long timeout) {
        asyncJson(url, body, headers, HttpMethod.POST, callback, unit, timeout);
    }

    @Override
    public void asyncJsonDelete(final String url, final String body, Map<String, String> headers, final AsyncRESTCallback callback, final TimeUnit unit, final long timeout) {
        asyncJson(url, body, headers, HttpMethod.DELETE, callback, unit, timeout);
    }
    @Override
    public void asyncJsonGet(final String url, final String body, Map<String, String> headers, final AsyncRESTCallback callback, final TimeUnit unit, final long timeout) {
        asyncJson(url, body, headers, HttpMethod.GET, callback, unit, timeout);
    }

    @Override
    public void asyncJson(final String url, final String body, Map<String, String> headers, HttpMethod method, final AsyncRESTCallback callback, final TimeUnit unit, final long timeout) {
        asyncJson(url, body, headers, method, callback, unit, timeout, body, false);
    }

    private void asyncJson(final String url, final String body, Map<String, String> headers, HttpMethod method,
                           final AsyncRESTCallback callback, final TimeUnit unit, final long timeout, String logBody, boolean safeLogging) {
        asyncJson(url, body, headers, method, callback, unit, timeout, logBody, safeLogging, null);
    }

    private void asyncJson(AgentRequest request, String body, Map<String, String> headers, HttpMethod method,
                           AsyncRESTCallback callback, TimeUnit unit, long timeout, String logBody, boolean safeLogging) {
        final AgentTransport.Endpoint endpoint;
        try {
            endpoint = agentTransport.prepareEndpoint(request, method.name());
        } catch (RuntimeException e) {
            callback.fail(inerr(ORG_ZSTACK_CORE_REST_10002, "%s", e.getMessage()));
            return;
        }
        asyncJson(endpoint == null ? request.getUrl() : endpoint.address.toString(), body, headers, method,
                callback, unit, timeout, logBody, safeLogging, endpoint);
    }

    private void asyncJson(final String url, final String body, Map<String, String> headers, HttpMethod method,
                           final AsyncRESTCallback callback, final TimeUnit unit, final long timeout, String logBody,
                           boolean safeLogging, AgentTransport.Endpoint agentEndpoint) {
        if (!hasCallbackUrlHeader(headers) && !CoreGlobalProperty.UNIT_TEST_ON) {
            String host = extractRequestHost(url);
            if (host != null) {
                if (NetworkUtils.isIpAddress(host)) {
                    resolveEndpointAndDispatch(url, body, headers, method, callback, unit, timeout, host, logBody, safeLogging, agentEndpoint);
                    return;
                }
                Map<String, String> requestHeaders = headers == null ? null : new HashMap<>(headers);
                thdf.submit(new Task<Void>() {
                    @Override
                    public Void call() {
                        resolveEndpointAndDispatch(url, body, requestHeaders, method, callback, unit, timeout, host, logBody, safeLogging, agentEndpoint);
                        return null;
                    }

                    @Override
                    public String getName() {
                        return String.format("resolve endpoint and dispatch async HTTP request to %s", host);
                    }
                });
                return;
            }
        }

        dispatchAsyncJsonRequest(url, url, body, headers, method, callback, unit, timeout,
                callbackUrl, null, logBody, safeLogging, agentEndpoint);
    }

    private void resolveEndpointAndDispatch(String url, String body, Map<String, String> headers,
                                            HttpMethod method, AsyncRESTCallback callback,
                                            TimeUnit unit, long timeout, String host, String logBody, boolean safeLogging, AgentTransport.Endpoint agentEndpoint) {
        String selectedCallbackUrl = callbackUrl;
        String targetUrl = url;
        String originalHostHeader = null;
        ErrorableValue<ManagedComponentEndpoint> endpoint = resolveRequestEndpoint(host);
        if (!endpoint.isSuccess()) {
            callback.fail(endpoint.error);
            return;
        }
        selectedCallbackUrl = buildCallbackUrl(
                endpoint.result.getCurrentManagementNodeAddress(), port, path);
        if (!isHttpsHostname(url, host)) {
            targetUrl = replaceRequestHost(url, endpoint.result.getRemoteAddress());
            originalHostHeader = buildRequestHostHeader(url);
        }

        dispatchAsyncJsonRequest(url, targetUrl, body, headers, method, callback, unit, timeout,
                selectedCallbackUrl, originalHostHeader, logBody, safeLogging, agentEndpoint);
    }

    private void dispatchAsyncJsonRequest(String url, String targetUrl, String body,
                                          Map<String, String> headers, HttpMethod method,
                                          AsyncRESTCallback callback, TimeUnit unit, long timeout,
                                          String selectedCallbackUrl, String originalHostHeader, String logBody,
                                          boolean safeLogging, AgentTransport.Endpoint agentEndpoint) {
        final String actualTargetUrl = targetUrl;
        final AgentTransport.Endpoint callbackEndpoint = agentEndpoint == null || agentEndpoint.address.toString().equals(targetUrl)
                ? agentEndpoint : new AgentTransport.Endpoint(URI.create(targetUrl), agentEndpoint.legacy);
        if (agentEndpoint != null) {
            if (headers != null) {
                selectedCallbackUrl = headers.entrySet().stream()
                        .filter(entry -> RESTConstant.CALLBACK_URL.equalsIgnoreCase(entry.getKey()))
                        .map(Map.Entry::getValue).findFirst().orElse(selectedCallbackUrl);
            }
            if (!agentEndpoint.legacy) selectedCallbackUrl = agentTransport.callback(selectedCallbackUrl);
        }

        synchronized (interceptors) {
            for (BeforeAsyncJsonPostInterceptor ic : interceptors) {
                ic.beforeAsyncJsonPost(url, body, unit, timeout);
            }
        }

        if (unit.toMillis(timeout) <= 1) {
            callback.fail(touterr(ORG_ZSTACK_CORE_REST_10000, "url: %s, current timeout: %s, api message timeout, skip post async call",
                    url, unit.toMillis(timeout)));
            return;
        }

        long stime = 0;
        if (CoreGlobalProperty.PROFILER_HTTP_CALL) {
            stime = System.currentTimeMillis();
            HttpCallStatistic stat = statistics.get(url);
            if (stat == null) {
                stat = new HttpCallStatistic();
                stat.setUrl(url);
                statistics.put(url, stat);
            }
        }

        final String taskUuid = Platform.getUuid();
        final long finalStime = stime;

        HttpHeaders requestHeaders = new HttpHeaders();
        requestHeaders.setContentLength(body.getBytes(java.nio.charset.StandardCharsets.UTF_8).length);
        requestHeaders.set(RESTConstant.TASK_UUID, taskUuid);
        requestHeaders.set(RESTConstant.CALLBACK_URL, selectedCallbackUrl);
        MediaType JSON = MediaType.parseMediaType("application/json; charset=utf-8");
        requestHeaders.setContentType(JSON);
        if (headers != null) {
            for (Map.Entry<String, String> e : headers.entrySet()) {
                requestHeaders.set(e.getKey(), e.getValue());
            }
        }
        if (agentEndpoint != null) requestHeaders.set(RESTConstant.CALLBACK_URL, selectedCallbackUrl);
        if (originalHostHeader != null && !requestHeaders.containsKey("Host")) {
            requestHeaders.set("Host", originalHostHeader);
        }

        Span httpSpan = null;
        Scope scope = null;
        if (isTelemetryEnabled()) {
            try {
                URI uri = URI.create(url);
                int defaultPort = HTTPS_SCHEME.equalsIgnoreCase(uri.getScheme()) ? 443 : 80;
                httpSpan = getTelemetryFacade().getTracer()
                        .spanBuilder("HTTP " + method.toString())
                        .setSpanKind(SpanKind.CLIENT)
                        .setAttribute("http.method", method.toString())
                        .setAttribute("http.url", url)
                        .setAttribute("http.host", uri.getHost())
                        .setAttribute("http.path", uri.getPath())
                        .setAttribute("net.peer.name", uri.getHost())
                        .setAttribute("net.peer.port", uri.getPort() > 0 ? uri.getPort() : defaultPort)
                        .startSpan();

                scope = httpSpan.makeCurrent();

                Map<String, String> traceCtx = MessageTracingHelper.extractTraceContext();
                if (traceCtx.containsKey(MessageTracingHelper.TRACEPARENT_KEY)) {
                    requestHeaders.set(Constants.HTTP_HEADER_TRACEPARENT, 
                            traceCtx.get(MessageTracingHelper.TRACEPARENT_KEY));
                }
                if (traceCtx.containsKey(MessageTracingHelper.TRACESTATE_KEY)) {
                    requestHeaders.set(Constants.HTTP_HEADER_TRACESTATE, 
                            traceCtx.get(MessageTracingHelper.TRACESTATE_KEY));
                }
                
                // Close scope immediately after header injection in current thread to avoid context pollution from cross-thread closure
                if (scope != null) {
                    try {
                        scope.close();
                    } catch (Exception e) {
                        logger.trace("Failed to close HTTP scope in current thread", e);
                    }
                    scope = null;
                }
            } catch (Exception e) {
                logger.trace("Failed to create HTTP client span", e);
            }
        }

        final Span finalHttpSpan = httpSpan;
        final Scope finalScope = scope;

        HttpEntity<String> req = new HttpEntity<String>(body, requestHeaders);

        final long sentAtMillis = System.currentTimeMillis();
        final String resourceUuid = (headers == null) ? null : headers.get(Constants.AGENT_HTTP_HEADER_RESOURCE_UUID);

        AsyncHttpWrapper wrapper = new AsyncHttpWrapper() {
            final AtomicBoolean called = new AtomicBoolean(false);

            final AsyncHttpWrapper self = this;
            final TimeoutTaskReceipt timeoutTaskReceipt = thdf.submitTimeoutTask(new Runnable() {
                @Override
                public void run() {
                    self.fail(touterr(
                    ORG_ZSTACK_CORE_REST_10001,         "[Async Http Timeout] url: %s, timeout after %s[%s], command: %s",
                            url, timeout, unit.toString(), logBody
                    ));
                }
            }, unit, timeout);

            private void cancelTimeout() {
                timeoutTaskReceipt.cancel();
            }

            final ReturnValueCompletion<HttpEntity<String>> completion = new ReturnValueCompletion<HttpEntity<String>>(callback) {
                @Override
                @AsyncThread
                public void success(HttpEntity<String> responseEntity) {
                    if (!called.compareAndSet(false, true)) {
                        logger.warn(String.format("Success callback many times, taskId=%s, currentTimeMillis=%s", taskUuid, System.currentTimeMillis()));
                        return;
                    }

                    try {
                        if (CoreGlobalProperty.PROFILER_HTTP_CALL) {
                            HttpCallStatistic stat = statistics.get(url);
                            stat.addStatistic(System.currentTimeMillis() - finalStime);
                        }

                        wrappers.remove(taskUuid);
                        cancelTimeout();

                        if (logger.isTraceEnabled()) {
                            List<String> hs = responseEntity.getHeaders().get(RESTConstant.TASK_UUID);
                            String taskUuid = hs == null || hs.isEmpty() ? null : hs.get(0);

                            if (taskUuid == null) {
                                logger.trace(String.format("[http response(url: %s)] %s", url, responseEntity.getBody()));
                            } else {
                                logger.trace(String.format("[http response(url: %s, taskUuid: %s)] %s",
                                        url, taskUuid, responseEntity.getBody()));
                            }
                        }

                        if (callback instanceof JsonAsyncRESTCallback) {
                            JsonAsyncRESTCallback<Object> jcallback = (JsonAsyncRESTCallback)callback;
                            try {
                                Object obj = JSONObjectUtil.toObject(responseEntity.getBody(), jcallback.getReturnClass());
                                ErrorCode err = vf.validateErrorByErrorCode(obj);
                                if (err != null) {
                                    logger.warn(String.format("error response that causes validation failure: %s", responseEntity.getBody()));
                                    if (finalHttpSpan != null) {
                                        finalHttpSpan.setStatus(StatusCode.ERROR, err.getDetails());
                                    }
                                    jcallback.fail(err);
                                } else {
                                    if (finalHttpSpan != null) {
                                        finalHttpSpan.setStatus(StatusCode.OK);
                                    }
                                    jcallback.success(obj);
                                }
                            } catch (Throwable t) {
                                logger.warn(t.getMessage(), t);
                                if (finalHttpSpan != null) {
                                    finalHttpSpan.recordException(t);
                                    finalHttpSpan.setStatus(StatusCode.ERROR, t.getMessage());
                                }
                                callback.fail(inerr(ORG_ZSTACK_CORE_REST_10002, t.getMessage()));
                            }
                        } else {
                            if (finalHttpSpan != null) {
                                finalHttpSpan.setStatus(StatusCode.OK);
                            }
                            callback.success(responseEntity);
                        }
                    } finally {
                        endSpanAndScope(finalHttpSpan, finalScope);
                    }
                }

                @Override
                @AsyncThread
                public void fail(ErrorCode err) {
                    if (!called.compareAndSet(false, true)) {
                        logger.warn(String.format("Failed callback many times, taskId=%s, currentTimeMillis=%s", taskUuid, System.currentTimeMillis()));
                        return;
                    }

                    try {
                        wrappers.remove(taskUuid);
                        if (!SysErrors.TIMEOUT.toString().equals(err.getCode())) {
                            cancelTimeout();
                        }

                        if (finalHttpSpan != null) {
                            finalHttpSpan.setStatus(StatusCode.ERROR, err.getDetails());
                        }

                        logger.warn(String.format("Unable to post to %s: %s", url, err.getDetails()));
                        callback.fail(err);
                    } finally {
                        endSpanAndScope(finalHttpSpan, finalScope);
                    }
                }
            };

            @Override
            public void fail(ErrorCode err) {
                completion.fail(err);
            }

            @Override
            public void success(HttpEntity<String> responseEntity) {
                completion.success(responseEntity);
            }

            @Override
            public String getResourceUuid() {
                return resourceUuid;
            }

            @Override
            public long getSentAtMillis() {
                return sentAtMillis;
            }

            @Override
            public AgentTransport.Endpoint getAgentEndpoint() { return callbackEndpoint; }
        };

        try {
            wrappers.put(taskUuid, wrapper);

            if (logger.isTraceEnabled()) {
                logger.trace(String.format("json %s [%s], %s", method.toString(), url,
                        new HttpEntity<String>(logBody, requestHeaders)));
            }

            ListenableFuture<ResponseEntity<String>> f = (agentEndpoint == null || agentEndpoint.legacy ?
                    asyncRestTemplate : agentTransport.asyncTemplate()).exchange(actualTargetUrl, method, req, String.class);
            f.addCallback(rsp -> {}, e -> {
                wrapper.fail(err(ORG_ZSTACK_CORE_REST_10003, SysErrors.HTTP_ERROR,
                        safeLogging ? protectedRequestFailure(e) : e.getLocalizedMessage()));
            });
        } catch (RestClientException e) {
            String errorMessage = safeLogging ? protectedRequestFailure(e) : e.getMessage();
            logger.warn(String.format("Unable to %s to %s: %s", method.toString(), url, errorMessage));
            wrapper.fail(ExceptionDSL.isCausedBy(e, ResourceAccessException.class) ? err(ORG_ZSTACK_CORE_REST_10004, SysErrors.IO_ERROR, errorMessage) : inerr(ORG_ZSTACK_CORE_REST_10005, errorMessage));
        }
    }

    private static String protectedRequestFailure(Throwable error) {
        String message = "protected HTTP request failed: " + error.getClass().getName();
        if (error instanceof RestClientResponseException) {
            message += "; HTTP status=" + ((RestClientResponseException) error).getRawStatusCode();
        }
        return message;
    }

    @Override
    public void asyncJsonPost(String url, Object body, Map<String, String> headers, AsyncRESTCallback callback) {
        Long timeout = timeoutMgr.getTimeout();
        asyncJsonPost(url, body, headers, callback, TimeUnit.MILLISECONDS, timeout);
    }

    @Override
    public void asyncJsonPost(String url, Object body, AsyncRESTCallback callback) {
        Long timeout = timeoutMgr.getTimeout();
        asyncJsonPost(url, body, callback, TimeUnit.MILLISECONDS, timeout);
    }

    @Override
    public void asyncJsonPost(String url, String body, AsyncRESTCallback callback) {
        Long timeout = timeoutMgr.getTimeout();
        asyncJsonPost(url, body, callback, TimeUnit.MILLISECONDS, timeout);
    }

    @Override
    public void asyncJsonPost(AgentRequest url, Object body, Map<String, String> headers, AsyncRESTCallback callback, TimeUnit unit, long timeout) {
        // for unit test finding invocation chain
        if (CoreGlobalProperty.UNIT_TEST_ON) {
            MessageCommandRecorder.record(body.getClass());
        }
        String bodyStr = JSONObjectUtil.toJsonString(body);
        asyncJsonPost(url, bodyStr, headers, callback, unit, timeout);
    }

    @Override
    public void asyncJsonPostWithSafeLogging(AgentRequest url, Object body, AsyncRESTCallback callback, TimeUnit unit, long timeout) {
        if (CoreGlobalProperty.UNIT_TEST_ON) {
            MessageCommandRecorder.record(body.getClass());
        }
        String wireBody = JSONObjectUtil.toJsonString(body);
        String logBody;
        try {
            logBody = LogSafeGson.toJson(body);
        } catch (RuntimeException error) {
            logger.warn("Cannot render protected REST request body: " + error.getClass().getName());
            logBody = "[protected request body omitted: safe serialization failed]";
        }
        asyncJson(url, wireBody, null, HttpMethod.POST, callback, unit, timeout, logBody, true);
    }

    @Override
    public void asyncJsonPost(AgentRequest url, Object body, AsyncRESTCallback callback, TimeUnit unit, long timeout) {
        asyncJsonPost(url, body, null, callback, unit, timeout);
    }

    @Override
    public void asyncJsonPost(final AgentRequest url, final String body, final AsyncRESTCallback callback, final TimeUnit unit, final long timeout) {
        asyncJsonPost(url, body, null, callback, unit, timeout);
    }

    @Override
    public void asyncJsonPost(final AgentRequest url, final String body, Map<String, String> headers, final AsyncRESTCallback callback, final TimeUnit unit, final long timeout) {
        asyncJson(url, body, headers, HttpMethod.POST, callback, unit, timeout);
    }

    @Override
    public void asyncJson(final AgentRequest url, final String body, Map<String, String> headers, HttpMethod method, final AsyncRESTCallback callback, final TimeUnit unit, final long timeout) {
        asyncJson(url, body, headers, method, callback, unit, timeout, body, false);
    }

    @Override
    public void asyncJsonPost(AgentRequest url, Object body, Map<String, String> headers, AsyncRESTCallback callback) {
        Long timeout = timeoutMgr.getTimeout();
        asyncJsonPost(url, body, headers, callback, TimeUnit.MILLISECONDS, timeout);
    }

    @Override
    public void asyncJsonPost(AgentRequest url, Object body, AsyncRESTCallback callback) {
        Long timeout = timeoutMgr.getTimeout();
        asyncJsonPost(url, body, callback, TimeUnit.MILLISECONDS, timeout);
    }

    @Override
    public void asyncJsonPost(AgentRequest url, String body, AsyncRESTCallback callback) {
        Long timeout = timeoutMgr.getTimeout();
        asyncJsonPost(url, body, callback, TimeUnit.MILLISECONDS, timeout);
    }

    @Override
    public <T> T syncJsonPost(AgentRequest url, Object body, Class<T> returnClass) {
        // for unit test finding invocation chain
        if (CoreGlobalProperty.UNIT_TEST_ON && body != null) {
            MessageCommandRecorder.record(body.getClass());
        }

        return syncJsonPost(url, body == null ? null : JSONObjectUtil.toJsonString(body), returnClass);
    }

    @Override
    public <T> T syncJsonPost(AgentRequest url, Object body, Class<T> returnClass, TimeUnit unit, long timeout) {
        // for unit test finding invocation chain
        if (CoreGlobalProperty.UNIT_TEST_ON && body != null) {
            MessageCommandRecorder.record(body.getClass());
        }

        return syncJsonPost(url, body == null ? null : JSONObjectUtil.toJsonString(body),null, returnClass, unit, timeout);
    }

    @Override
    public <T> T syncJsonPost(AgentRequest url, String body, Class<T> returnClass) {
        return syncJsonPost(url, body, null, returnClass, null, -1);
    }

    @Override
    public <T> T syncJsonPost(AgentRequest url, String body, Map<String, String> headers, Class<T> returnClass) {
        return syncJsonPost(url, body, headers, returnClass, null, -1);
    }

    @Override
    public <T> T syncJsonPost(AgentRequest url, String body, Map<String, String> headers, Class<T> returnClass, TimeUnit unit, long timeout) {
        return syncJson(url, body, headers, HttpMethod.POST, returnClass, unit, timeout);
    }

    @Override
    public <T> T syncJsonGet(AgentRequest url, String body, Map<String, String> headers, Class<T> returnClass, TimeUnit unit, long timeout) {
        return syncJson(url, body, headers, HttpMethod.GET, returnClass, unit, timeout);
    }

    @Override
    public int failPendingCallsForResourceBefore(String resourceUuid, long cutoffMillis, ErrorCode err) {
        if (resourceUuid == null) {
            return 0;
        }
        int drained = 0;
        for (AsyncHttpWrapper w : wrappers.values()) {
            if (!resourceUuid.equals(w.getResourceUuid())) {
                continue;
            }
            if (w.getSentAtMillis() >= cutoffMillis) {
                continue;
            }
            try {
                w.fail(err);
                drained++;
            } catch (Throwable t) {
                logger.warn(String.format("fail injection threw for resource[uuid:%s]: %s", resourceUuid, t.getMessage()), t);
            }
        }
        return drained;
    }

    @Override
    public HttpEntity<String> httpServletRequestToHttpEntity(HttpServletRequest req) {
        try {
            StringBuilder sb = new StringBuilder();
            try (BufferedReader reader = req.getReader()) {
                String line;
                while ((line = reader.readLine()) != null) {
                    sb.append(line);
                }
            }

            HttpHeaders header = new HttpHeaders();
            for (Enumeration<?> e = req.getHeaderNames() ; e.hasMoreElements() ;) {
                String name = e.nextElement().toString();
                header.add(name, req.getHeader(name));
            }

            return new HttpEntity<String>(sb.toString(), header);
        } catch (Exception e) {
            logger.warn(e.getMessage(), e);
            throw new CloudRuntimeException(e);
        }
    }

    @Override
    public RestTemplate getRESTTemplate() {
        return template;
    }

    @Override
    public <T> T syncJsonPost(String url, Object body, Class<T> returnClass) {
        // for unit test finding invocation chain
        if (CoreGlobalProperty.UNIT_TEST_ON && body != null) {
            MessageCommandRecorder.record(body.getClass());
        }

        return syncJsonPost(url, body == null ? null : JSONObjectUtil.toJsonString(body), returnClass);
    }

    @Override
    public <T> T syncJsonPost(String url, Object body, Class<T> returnClass, TimeUnit unit, long timeout) {
        // for unit test finding invocation chain
        if (CoreGlobalProperty.UNIT_TEST_ON && body != null) {
            MessageCommandRecorder.record(body.getClass());
        }

        return syncJsonPost(url, body == null ? null : JSONObjectUtil.toJsonString(body),null, returnClass, unit, timeout);
    }

    public <T> RestHttp<T> http(Class<T> returnClass) {
        RestHttp<T> http = new RestHttp<>(returnClass)
                .withHeader("Content-Type", MediaType.APPLICATION_JSON_VALUE);

        if (CoreGlobalProperty.UNIT_TEST_ON) {
            http.retryIfException(ResourceAccessException.class);
        } else {
            http.retryIfException(ResourceAccessException.class, HttpStatusCodeException.class);
        }

        return http
                .withHandler(this::syncJson)
                .withErrorCodeBuilder((Exception e, RestHttp<T>http2) -> {
                    if (e instanceof HttpStatusCodeException) {
                        final HttpStatusCodeException exception = (HttpStatusCodeException) e;
                        return operr(ORG_ZSTACK_CORE_REST_10006, "failed to %s to %s, status code: %s, response body: %s",
                                http2.getMethod().toString().toLowerCase(),
                                http2.getPath(),
                                exception.getStatusCode(), exception.getResponseBodyAsString());
                    } else if (e instanceof ResourceAccessException) {
                        return operr(ORG_ZSTACK_CORE_REST_10007, "failed to %s to %s, IO Error: %s",
                                http2.getMethod().toString().toLowerCase(),
                                http2.getPath(),
                                e.getMessage());
                    }
                    return null;
                });
    }

    protected <T> ResponseEntity<String> syncJson(RestHttp<T> http) {
        String body = http.getBody() == null ? "" : http.getBody();

        HttpHeaders requestHeaders = new HttpHeaders();
        requestHeaders.setAll(http.getHeaders());
        requestHeaders.setContentLength(body.getBytes(java.nio.charset.StandardCharsets.UTF_8).length);
        HttpEntity<String> req = new HttpEntity<>(body, requestHeaders);
        ResponseEntity<String> rsp = syncRawJson(req, http);

        if (logger.isTraceEnabled()) {
            logger.trace(String.format("[http response(url: %s)] %s", http.getPath(), rsp.getBody()));
        }
        return rsp;
    }

    public <T> ResponseEntity<String> syncRawJson(HttpEntity<String> req, RestHttp<T> http) {
        AgentTransport.Endpoint endpoint = agentTransport.prepareEndpoint(http.getAgentRequest(), http.getMethod().name());
        return doSyncRawJson(req, http, endpoint);
    }

    private <T> ResponseEntity<String> doSyncRawJson(HttpEntity<String> req, RestHttp<T> http, AgentTransport.Endpoint endpoint) {
        if (logger.isTraceEnabled()) {
            logger.trace(String.format("json %s[%s], %s", http.getMethod().toString().toLowerCase(), http.getPath(), req));
        }

        ResponseEntity<String> rsp;
        final String url = endpoint == null ? http.getPath() : endpoint.address.toString();
        final HttpMethod method = http.getMethod();
        final TimeoutRestTemplate template = requestTemplate(endpoint);

        try {
            if (http.isRetry()) {
                rsp = new Retry<ResponseEntity<String>>() {
                    {
                        retryConditions.addAll(http.getRetryIfExceptionMatched());
                        times = http.getRetryTimes();
                        interval = http.getRetryIntervalInSeconds();
                    }

                    @Override
                    protected ResponseEntity<String> call() {
                        if (http.isTimeoutEnabled()) {
                            return template.exchange(url, method, req, String.class);
                        } else {
                            final long millis = http.getTimeoutInMillis();
                            return template.exchange(url, method, req, String.class, Platform.getUuid(), millis, millis);
                        }
                    }
                }.run();
            } else {
                rsp = (http.isTimeoutEnabled()) ?
                        template.exchange(url, method, req, String.class,
                                Platform.getUuid(), http.getTimeoutInMillis(), http.getTimeoutInMillis()) :
                        template.exchange(url, method, req, String.class);
            }
        } catch (Exception e) {
            if (http.getErrorCodeBuilder() != null) {
                ErrorCode errorCode = http.getErrorCodeBuilder().apply(e, http);
                if (errorCode != null) {
                    throw new OperationFailureException(errorCode);
                }
            }
            throw e;
        }

        boolean valid = false;
        if (method == HttpMethod.DELETE && rsp.getStatusCode() == org.springframework.http.HttpStatus.NO_CONTENT) {
            valid = true;
        } else if (method == HttpMethod.POST && rsp.getStatusCode() == org.springframework.http.HttpStatus.CREATED) {
            valid = true;
        } else if (rsp.getStatusCode() == org.springframework.http.HttpStatus.OK || rsp.getStatusCode() == org.springframework.http.HttpStatus.ACCEPTED) {
            valid = true;
        }

        if (!valid) {
            throw new OperationFailureException(operr(ORG_ZSTACK_CORE_REST_10008, "failed to %s to %s, status code: %s, response body: %s", method.toString().toLowerCase(), url, rsp.getStatusCode(), rsp.getBody()));
        }

        return rsp;
    }

    @Override
    public <T> T syncJsonPost(String url, String body, Class<T> returnClass) {
        return syncJsonPost(url, body, null, returnClass, null, -1);
    }

    @Override
    public <T> T syncJsonPost(String url, String body, Map<String, String> headers, Class<T> returnClass) {
        return syncJsonPost(url, body, headers, returnClass, null, -1);
    }

    @Override
    public <T> T syncJsonPost(String url, String body, Map<String, String> headers, Class<T> returnClass, TimeUnit unit, long timeout) {
        return syncJson(url, body, headers, HttpMethod.POST, returnClass, unit, timeout);
    }

    @Override
    public <T> T syncJsonDelete(String url, String body, Map<String, String> headers, Class<T> returnClass) {
        return syncJsonDelete(url, body, headers, returnClass, null, -1);
    }
    @Override
    public <T> T syncJsonDelete(String url, String body, Map<String, String> headers, Class<T> returnClass, TimeUnit unit, long timeout) {
        return syncJson(url, body, headers, HttpMethod.DELETE, returnClass, unit, timeout);
    }

    @Override
    public <T> T syncJsonGet(String url, String body, Map<String, String> headers, Class<T> returnClass) {
        return syncJsonGet(url, body, headers, returnClass, null, -1);
    }
    @Override
    public <T> T syncJsonGet(String url, String body, Map<String, String> headers, Class<T> returnClass, TimeUnit unit, long timeout) {
        return syncJson(url, body, headers, HttpMethod.GET, returnClass, unit, timeout);
    }

    @Override
    public <T> T syncJsonPut(String url, String body, Map<String, String> headers, Class<T> returnClass) {
        return syncJsonPut(url, body, headers, returnClass, null, -1);
    }

    @Override
    public <T> T syncJsonPut(String url, String body, Map<String, String> headers, Class<T> returnClass, TimeUnit unit, long timeout) {
        return syncJson(url, body, headers, HttpMethod.PUT, returnClass, unit, timeout);
    }

    @Override
    public HttpHeaders syncHead(String url) {
        return template.headForHeaders(URI.create(url));
    }

    @Override
    public HttpHeaders syncHead(AgentRequest request) {
        AgentTransport.Endpoint endpoint = agentTransport.prepareEndpoint(request, HttpMethod.HEAD.name());
        String selected = endpoint == null ? request.getUrl() : endpoint.address.toString();
        return requestTemplate(endpoint).headForHeaders(URI.create(selected));
    }

    protected  <T> T syncJson(String url, String body, Map<String, String> headers, HttpMethod method, Class<T> returnClass, TimeUnit unit, long timeout) {
        return syncJson(url, null, body, headers, method, returnClass, unit, timeout);
    }

    protected <T> T syncJson(AgentRequest request, String body, Map<String, String> headers, HttpMethod method,
                             Class<T> returnClass, TimeUnit unit, long timeout) {
        return syncJson(request.getUrl(), request, body, headers, method, returnClass, unit, timeout);
    }

    private <T> T syncJson(String url, AgentRequest request, String body, Map<String, String> headers, HttpMethod method,
                           Class<T> returnClass, TimeUnit unit, long timeout) {
        body = body == null ? "" : body;

        HttpHeaders requestHeaders = new HttpHeaders();
        if (headers != null) {
            requestHeaders.setAll(headers);
        }
        requestHeaders.setContentType(MediaType.APPLICATION_JSON);
        requestHeaders.setContentLength(body.getBytes(java.nio.charset.StandardCharsets.UTF_8).length);
        HttpEntity<String> req = new HttpEntity<String>(body, requestHeaders);
        ResponseEntity<String> rsp = request == null ? syncRawJson(url, req, method, unit, timeout) :
                syncRawJson(request, req, method, unit, timeout);

        if (rsp.getBody() != null && returnClass != Void.class) {
            if (logger.isTraceEnabled()) {
                logger.trace(String.format("[http response(url: %s)] %s", url, rsp.getBody()));
            }

            return JSONObjectUtil.toObject(rsp.getBody(), returnClass);
        } else {
            if (logger.isTraceEnabled()) {
                logger.trace(String.format("[http response(url: %s)] %s", url, rsp.getBody()));
            }
            return null;
        }
    }

    public ResponseEntity<String> syncRawJson(String url, HttpEntity<String> req, HttpMethod method, TimeUnit unit, long timeout) {
        return doSyncRawJson(url, req, method, unit, timeout, null);
    }

    private ResponseEntity<String> syncRawJson(AgentRequest request, HttpEntity<String> req, HttpMethod method, TimeUnit unit, long timeout) {
        AgentTransport.Endpoint endpoint = agentTransport.prepareEndpoint(request, method.name());
        return doSyncRawJson(request.getUrl(), req, method, unit, timeout, endpoint);
    }

    private ResponseEntity<String> doSyncRawJson(String originalUrl, HttpEntity<String> req, HttpMethod method,
                                                TimeUnit unit, long timeout, AgentTransport.Endpoint endpoint) {
        final String url = endpoint == null ? originalUrl : endpoint.address.toString();
        final TimeoutRestTemplate template = requestTemplate(endpoint);
        if (logger.isTraceEnabled()) {
            logger.trace(String.format("json %s[%s], %s", method.toString().toLowerCase(), url, req));
        }

        ResponseEntity<String> rsp;

        try {
            if (CoreGlobalProperty.UNIT_TEST_ON) {
                rsp = new Retry<ResponseEntity<String>>() {
                    @Override
                    @RetryCondition(onExceptions = {ResourceAccessException.class})
                    protected ResponseEntity<String> call() {
                        return template.exchange(url, method, req, String.class);
                    }
                }.run();
            } else {
                rsp = new Retry<ResponseEntity<String>>() {
                    @Override
                    @RetryCondition(onExceptions = {ResourceAccessException.class, HttpStatusCodeException.class})
                    protected ResponseEntity<String> call() {
                        if (unit == null) {
                            return template.exchange(url, method, req, String.class);
                        } else {
                            return template.exchange(url, method, req, String.class, Platform.getUuid(), unit.toMillis(timeout), unit.toMillis(timeout));
                        }
                    }
                }.run();
            }
        } catch (HttpStatusCodeException e) {
            throw new OperationFailureException(operr(ORG_ZSTACK_CORE_REST_10009, "failed to %s to %s, status code: %s, response body: %s", method.toString().toLowerCase(), url, e.getStatusCode(), e.getResponseBodyAsString()));
        } catch (ResourceAccessException e) {
            throw new OperationFailureException(operr(ORG_ZSTACK_CORE_REST_10010, "failed to %s to %s, IO Error: %s", method.toString().toLowerCase(), url, e.getMessage()));
        }

        boolean valid = false;
        if (method == HttpMethod.DELETE && rsp.getStatusCode() == org.springframework.http.HttpStatus.NO_CONTENT) {
            valid = true;
        } else if (method == HttpMethod.POST &&
                (rsp.getStatusCode() == org.springframework.http.HttpStatus.CREATED ||
                        rsp.getStatusCode() == org.springframework.http.HttpStatus.NO_CONTENT)) {
            valid = true;
        } else if (rsp.getStatusCode() == org.springframework.http.HttpStatus.OK || rsp.getStatusCode() == org.springframework.http.HttpStatus.ACCEPTED) {
            valid = true;
        }

        if (!valid) {
            throw new OperationFailureException(operr(ORG_ZSTACK_CORE_REST_10011, "failed to %s to %s, status code: %s, response body: %s", method.toString().toLowerCase(), url, rsp.getStatusCode(), rsp.getBody()));
        }

        return rsp;
    }

    @Override
    public void echo(String url, Completion callback) {
        echo(url, callback, TimeUnit.SECONDS.toMillis(1), TimeUnit.SECONDS.toMillis(CoreGlobalProperty.REST_FACADE_ECHO_TIMEOUT));
    }

    @Override
    public void echo(final String url, final Completion completion, final long interval, long timeout) {
        echo(url, null, completion, interval, timeout);
    }

    @Override
    public void echo(AgentRequest request, Completion callback) {
        echo(request, callback, TimeUnit.SECONDS.toMillis(1), TimeUnit.SECONDS.toMillis(CoreGlobalProperty.REST_FACADE_ECHO_TIMEOUT));
    }

    @Override
    public void echo(AgentRequest request, Completion completion, long interval, long timeout) {
        echo(request.getUrl(), request, completion, interval, timeout);
    }

    private void echo(String url, AgentRequest request, Completion completion, long interval, long timeout) {
        if (CoreGlobalProperty.UNIT_TEST_ON) {
            timeout = 1;
        }

        long expired = System.currentTimeMillis() + timeout;
        long finalTimeout = timeout;
        thdf.submitCancelablePeriodicTask(new CancelablePeriodicTask(completion) {
            @Override
            public boolean run() {
                try {
                    if (request == null) syncJsonPost(url, "", Void.class, TimeUnit.SECONDS, 2);
                    else syncJsonPost(request, "", Void.class, TimeUnit.SECONDS, 2);
                    logger.debug(String.format("successfully echo %s", url));
                    completion.success();
                    return true;
                } catch (Throwable t) {
                    long now = System.currentTimeMillis();

                    String info = String.format("still unable to echo %s, remaining %sms to timeout. %s", url, now - expired, t.getMessage());
                    logger.debug(info);

                    if (now > expired) {
                        completion.fail(operr(ORG_ZSTACK_CORE_REST_10012, "unable to echo %s in %sms", url, finalTimeout));
                        return true;
                    }
                }

                return false;
            }

            @Override
            public TimeUnit getTimeUnit() {
                return TimeUnit.MILLISECONDS;
            }

            @Override
            public long getInterval() {
                return interval;
            }

            @Override
            public String getName() {
                return "RESTFacade echo";
            }
        });
    }

    @Override
    public Map<String, HttpCallStatistic> getStatistics() {
        return statistics;
    }

    @Override
    public <T> void registerSyncHttpCallHandler(String path, final Class<T> objectType, final SyncHttpCallHandler<T> handler) {
        HttpCallHandlerWrapper wrapper = httpCallhandlers.get(path);
        if (wrapper != null) {
            throw new CloudRuntimeException(String.format("duplicate SyncHttpCallHandler[%s, %s] for the command path[%s]", wrapper.getHandler().getClass(),
                    handler.getClass(), path));
        }

        wrapper = new HttpCallHandlerWrapper() {
            @Override
            public String handle(HttpEntity<String> entity) {
                T cmd = JSONObjectUtil.toObject(entity.getBody(), objectType);
                return handler.handleSyncHttpCall(cmd);
            }

            @Override
            public HttpCallHandler getHandler() {
                return handler;
            }
        };

        httpCallhandlers.put(path, wrapper);
    }

    @Override
    public <T> void registerSyncHttpStatusBodyCallHandler(String path, final Class<T> objectType,
                                                           final SyncHttpStatusBodyCallHandler<T> handler) {
        if (httpCallhandlers.containsKey(path)) {
            throw new CloudRuntimeException("duplicate SyncHttpStatusBodyCallHandler for path[" + path + "]");
        }
        httpCallhandlers.put(path, new HttpCallHandlerWrapper() {
            @Override
            public String handle(HttpEntity<String> entity) {
                SyncHttpResponse response = handler.handleSyncHttpCall(JSONObjectUtil.toObject(entity.getBody(), objectType));
                return response == null ? null : response.getBody();
            }

            @Override
            public void handle(HttpEntity<String> entity, HttpServletResponse servletResponse) {
                writeSyncHttpResponse(handler.handleSyncHttpCall(
                        JSONObjectUtil.toObject(entity.getBody(), objectType)), servletResponse);
            }

            @Override
            public HttpCallHandler getHandler() { return handler; }
        });
    }

    static void writeSyncHttpResponse(SyncHttpResponse response,
                                      HttpServletResponse servletResponse) {
        if (response == null) {
            servletResponse.setStatus(HttpStatus.SC_OK);
            return;
        }
        servletResponse.setStatus(response.getStatus());
        if (response.getBody() == null) {
            return;
        }
        servletResponse.setContentType(RESTConstant.APP_JSON_UTF8);
        try {
            servletResponse.getWriter().write(response.getBody());
        } catch (IOException e) {
            throw new CloudRuntimeException(e);
        }
    }

    @Override
    public String getBaseUrl() {
        return baseUrl;
    }

    @Override
    public String buildBaseUrl(String hostName) {
        return buildBaseUrl(hostName, port, path);
    }

    @Override
    public String getSendCommandUrl() {
        return sendCommandUrl;
    }

    @Override
    public String buildSendCommandUrl(String hostName) {
        return buildSendCommandUrl(hostName, port, path);
    }

    @Override
    public String getCallbackUrl() {
        return callbackUrl;
    }

    @Override
    public String buildCallbackUrl(String hostName) {
        return buildCallbackUrl(hostName, port, path);
    }

    @Override
    public String getHostName() {
        return callbackHostName;
    }

    @Override
    public int getPort() {
        return port;
    }

    @Override
    public String makeUrl(String path) {
        UriComponentsBuilder ub = UriComponentsBuilder.fromHttpUrl(baseUrl);
        ub.path(path);
        return ub.build().toUriString();
    }

    @Override
    public Runnable installBeforeAsyncJsonPostInterceptor(BeforeAsyncJsonPostInterceptor interceptor) {
        synchronized (interceptors) {
            interceptors.add(interceptor);
        }

        return () -> {
            synchronized (interceptors) {
                interceptors.remove(interceptor);
            }
        };
    }
}
