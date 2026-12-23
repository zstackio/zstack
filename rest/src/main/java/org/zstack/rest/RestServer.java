package org.zstack.rest;

import org.zstack.core.plugin.FeaturePluginGate;
import org.zstack.core.plugin.FeaturePlugins;
import org.zstack.core.plugin.FeaturePluginRuntimeExtensionPoint;
import org.zstack.core.plugin.LoadedFeaturePlugin;
import io.opentelemetry.api.trace.Span;
import io.opentelemetry.api.trace.SpanKind;
import io.opentelemetry.api.trace.StatusCode;
import io.opentelemetry.context.Context;
import io.opentelemetry.context.Scope;
import okhttp3.HttpUrl;
import okhttp3.MediaType;
import okhttp3.OkHttpClient;
import okhttp3.Request;
import okhttp3.RequestBody;
import okhttp3.Response;
import org.apache.commons.beanutils.PropertyUtils;
import org.apache.commons.io.FileUtils;
import org.apache.commons.io.IOUtils;
import org.apache.commons.lang.StringUtils;
import org.apache.logging.log4j.ThreadContext;
import org.reflections.Reflections;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.util.AntPathMatcher;
import org.springframework.web.util.UriComponentsBuilder;
import org.springframework.web.util.UriUtils;
import org.zstack.core.CoreGlobalProperty;
import org.zstack.core.Platform;
import org.zstack.core.cloudbus.CloudBus;
import org.zstack.core.cloudbus.CloudBusEventListener;
import org.zstack.core.cloudbus.CloudBusGson;
import org.zstack.core.componentloader.PluginRegistry;
import org.zstack.core.errorcode.GlobalErrorCodeI18nService;
import org.zstack.core.errorcode.LocaleUtils;
import org.zstack.core.db.Q;
import org.zstack.core.log.LogSafeGson;
import org.zstack.core.log.LogUtils;
import org.zstack.core.retry.Retry;
import org.zstack.core.retry.RetryCondition;
import org.zstack.core.telemetry.MessageTracingHelper;
import org.zstack.core.telemetry.TelemetryFacade;
import org.zstack.core.telemetry.TelemetryGlobalProperty;
import org.zstack.core.timeout.ApiTimeoutManager;
import org.zstack.header.Component;
import org.zstack.header.Constants;
import org.zstack.header.MapField;
import org.zstack.header.apimediator.ApiMediatorConstant;
import org.zstack.header.exception.CloudRuntimeException;
import org.zstack.header.identity.IdentityByPassCheck;
import org.zstack.header.identity.AccountConstant;
import org.zstack.header.identity.APIValidateSessionMsg;
import org.zstack.header.identity.APIValidateSessionReply;
import org.zstack.header.identity.SessionInventory;
import org.zstack.header.identity.SuppressCredentialCheck;
import org.zstack.header.log.MaskSensitiveInfo;
import org.zstack.header.message.*;
import org.zstack.header.message.APIEvent;
import org.zstack.header.message.APIMessage;
import org.zstack.header.message.APISyncCallMessage;
import org.zstack.header.message.Event;
import org.zstack.header.message.JsonSchemaBuilder;
import org.zstack.header.message.MessageReply;
import org.zstack.header.query.APIQueryMessage;
import org.zstack.header.query.APIQueryReply;
import org.zstack.header.query.QueryCondition;
import org.zstack.header.query.QueryOp;
import org.zstack.header.rest.APINoSee;
import org.zstack.header.rest.DefaultSSLVerifier;
import org.zstack.header.rest.RESTConstant;
import org.zstack.header.rest.RESTFacade;
import org.zstack.header.rest.RestAPIExtensionPoint;
import org.zstack.header.rest.RestAuthenticationBackend;
import org.zstack.header.rest.RestAuthenticationParams;
import org.zstack.header.rest.RestAuthenticationType;
import org.zstack.header.rest.RestException;
import org.zstack.header.rest.RestRequest;
import org.zstack.header.rest.RestResponse;
import org.zstack.header.rest.RestResponseWrapper;
import org.zstack.rest.sdk.DocumentGenerator;
import org.zstack.rest.sdk.SdkFile;
import org.zstack.rest.sdk.SdkTemplate;
import org.zstack.utils.DebugUtils;
import org.zstack.utils.FieldUtils;
import org.zstack.utils.GroovyUtils;
import org.zstack.utils.HttpServletRequestUtils;
import org.zstack.utils.TypeUtils;
import org.zstack.utils.Utils;
import org.zstack.utils.gson.JSONObjectUtil;
import org.zstack.utils.logging.CLogger;
import org.zstack.utils.path.PathUtil;

import javax.net.ssl.SSLSocketFactory;
import javax.net.ssl.X509TrustManager;
import javax.servlet.http.HttpServletRequest;
import javax.servlet.http.HttpServletResponse;
import javax.servlet.http.HttpSession;
import java.io.File;
import java.io.IOException;
import java.lang.annotation.Annotation;
import java.lang.reflect.Field;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Modifier;
import java.time.Duration;
import java.time.ZonedDateTime;
import java.time.format.DateTimeFormatter;
import java.time.format.DateTimeFormatterBuilder;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.Collections;
import java.util.Comparator;
import java.util.Enumeration;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

import static java.util.Arrays.asList;

/**
 * Created by xing5 on 2016/12/7.
 */
public class RestServer implements Component, CloudBusEventListener, FeaturePluginRuntimeExtensionPoint {
    private static final CLogger logger = Utils.getLogger(RestServer.class);
    private static final CLogger requestLogger = Utils.getSafeLogger("api.request");
    private static ThreadLocal<RequestInfo> requestInfo = new ThreadLocal<>();
    private List<RestAPIExtensionPoint> extensions = new ArrayList<>();

    private static final OkHttpClient http;
    private static final MediaType JSON = MediaType.parse("application/json; charset=utf-8");
    private static final DateTimeFormatter formatter;
    private static final Set<String> maskSensitiveInfoClassNames = Platform.getReflections()
            .getTypesAnnotatedWith(MaskSensitiveInfo.class).stream()
            .map(Class::getSimpleName).collect(Collectors.toSet());

    @Autowired
    private CloudBus bus;
    @Autowired
    private AsyncRestApiStore asyncStore;
    @Autowired
    protected ApiTimeoutManager timeoutMgr;
    @Autowired
    private RESTFacade restf;
    @Autowired
    private PluginRegistry pluginRgty;
    @Autowired
    private GlobalErrorCodeI18nService i18nService;

    RateLimiter rateLimiter = new RateLimiter(RestGlobalProperty.REST_RATE_LIMITS);

    private Map<RestAuthenticationType, RestAuthenticationBackend> restAuthBackends = new HashMap<RestAuthenticationType, RestAuthenticationBackend>();

    private List<RestServletRequestInterceptor> interceptors = new ArrayList<>();

    private TelemetryFacade telemetryFacade;

    private TelemetryFacade getTelemetryFacade() {
        if (telemetryFacade == null && TelemetryGlobalProperty.ENABLED) {
            telemetryFacade = Platform.getComponentLoader().getComponentNoExceptionWhenNotExisting(TelemetryFacade.class);
        }
        return telemetryFacade;
    }

    private boolean isTelemetryEnabled() {
        return TelemetryGlobalProperty.ENABLED && getTelemetryFacade() != null && getTelemetryFacade().isEnabled();
    }

    public void registerRestServletRequestInterceptor(RestServletRequestInterceptor interceptor) {
        interceptors.add(interceptor);
    }

    static {
        SSLSocketFactory factory = DefaultSSLVerifier.getSSLFactory(DefaultSSLVerifier.trustAllCerts);
        if (factory == null) {
            http = new OkHttpClient();
        } else {
            http = new OkHttpClient().newBuilder()
                    .sslSocketFactory(factory, (X509TrustManager) DefaultSSLVerifier.trustAllCerts[0])
                    .hostnameVerifier(DefaultSSLVerifier::verify)
                    .build();
        }

        formatter = new DateTimeFormatterBuilder()
                .parseCaseInsensitive() // Allows parsing of month names and day periods (e.g., "Jan" or "JAN", "AM" or "am") in a case-insensitive manner.

                // Common RFC 1123-like format with two-digit day and time zone name (e.g., "Thu, 26 Oct 2023 10:30:00 GMT").
                // Note: The 'z' pattern has limited support for time zone names (e.g., typically parses "GMT" but not full IDs like "Asia/Shanghai").
                .appendOptional(DateTimeFormatter.ofPattern("EEE, dd MMM yyyy HH:mm:ss z", Locale.ENGLISH))

                // Standard RFC 1123 date-time formatter, commonly used in HTTP headers.
                // It handles single-digit days (e.g., '5 Jun') and formats time zones as offsets (e.g., '+0800') or 'GMT'.
                // Example: "Thu, 5 Jun 2025 15:47:29 +0800".
                .appendOptional(DateTimeFormatter.RFC_1123_DATE_TIME)

                // ISO 8601 (International Organization for Standardization standard)
                // Appends the ISO-8601 date-time formatter with an offset from UTC. Example: "2023-10-26T10:30:00+08:00".
                .appendOptional(DateTimeFormatter.ISO_OFFSET_DATE_TIME)

                // Appends a custom formatter for date-time with milliseconds and a two-character ISO-8601 offset. Example: "2023-10-26T10:30:00.123+08".
                .appendOptional(DateTimeFormatter.ofPattern("yyyy-MM-dd'T'HH:mm:ss.SSSxx", Locale.ENGLISH))

                // Appends a custom formatter for date-time with milliseconds and a four-digit offset (e.g., "+0800"). Example: "2023-10-26T10:30:00.123+0800".
                .appendOptional(DateTimeFormatter.ofPattern("yyyy-MM-dd'T'HH:mm:ss.SSSZ", Locale.ENGLISH))

                // Appends a custom formatter for date-time with a colon-separated ISO-8601 extended offset. Example: "2023-10-26T10:30:00+08:00".
                .appendOptional(DateTimeFormatter.ofPattern("yyyy-MM-dd'T'HH:mm:ssXXX", Locale.ENGLISH))

                // Appends a custom formatter for date-time (no milliseconds) with a two-character ISO-8601 offset. Example: "2023-10-26T10:30:00+08".
                .appendOptional(DateTimeFormatter.ofPattern("yyyy-MM-dd'T'HH:mm:ssxx", Locale.ENGLISH))

                // Appends a custom formatter for date-time (no milliseconds) with a four-digit offset. Example: "2023-10-26T10:30:00+0800".
                .appendOptional(DateTimeFormatter.ofPattern("yyyy-MM-dd'T'HH:mm:ssZ", Locale.ENGLISH))

                // Completes the builder and creates the final DateTimeFormatter, ensuring that English locale rules are used for parsing (e.g., for month names).
                .toFormatter(Locale.ENGLISH);
    }

    static class RequestInfo {
        // don't save session to database as JSON
        // it's not JSON-dumpable
        transient HttpSession session;
        String remoteHost;
        String requestUrl;
        final String method;
        final String clientIp;
        final String requestDestinationAddress;
        final String clientBrowser;
        HttpHeaders headers = new HttpHeaders();

        public RequestInfo(HttpServletRequest req) {
            session = req.getSession();
            remoteHost = req.getRemoteHost();
            requestDestinationAddress = isForwardedRequest(req) ? null : req.getLocalAddr();
            clientBrowser = HttpServletRequestUtils.getClientBrowser(req);
            String ipFromRequest = HttpServletRequestUtils.getClientIP(req);
            if (ipFromRequest == null) {
                clientIp = "Unknown";
            } else {
                clientIp = ipFromRequest;
            }

            for (Enumeration e = req.getHeaderNames(); e.hasMoreElements() ;) {
                String name = e.nextElement().toString();
                headers.add(name, req.getHeader(name));
            }

            try {
                requestUrl = UriUtils.decode(req.getRequestURI(), "UTF-8");
                method = req.getMethod();
            } catch (Exception e) {
                throw new CloudRuntimeException(e);
            }
        }

        private static boolean isForwardedRequest(HttpServletRequest req) {
            return StringUtils.isNotBlank(req.getHeader("Forwarded"))
                    || StringUtils.isNotBlank(req.getHeader("X-Forwarded-For"))
                    || StringUtils.isNotBlank(req.getHeader("X-Forwarded-Host"))
                    || StringUtils.isNotBlank(req.getHeader("X-Forwarded-Proto"));
        }
    }

    private static final String ASYNC_JOB_PATH_PATTERN = String.format("%s/%s/{uuid}", RestConstants.API_VERSION, RestConstants.ASYNC_JOB_PATH);

    public static void generateDocTemplate(String path, DocumentGenerator.DocMode mode) {
        DocumentGenerator rg =  GroovyUtils.newInstance("scripts/RestDocumentationGenerator.groovy");
        rg.generateDocTemplates(path, mode);
    }

    public static void generateErrorCodeDoc(String path) {
        DocumentGenerator rg =  GroovyUtils.newInstance("scripts/RestDocumentationGenerator.groovy");
        rg.generateErrorCodeDoc(path, PathUtil.join(System.getProperty("user.home"), "zstack-errorcodes"));
    }

    public static void generateMarkdownDoc(String path) {
        System.setProperty(Constants.UUID_FOR_EXAMPLE, "true");
        DocumentGenerator rg =  GroovyUtils.newInstance("scripts/RestDocumentationGenerator.groovy");
        try {
            rg.generateMarkDown(path, PathUtil.join(System.getProperty("user.home"), "zstack-markdown"));
        } catch (Exception e) {
            logger.warn(e.getMessage(), e);
        }
    }

    public static void generateGlobalConfigMarkDown(String resultDir, DocumentGenerator.DocMode mode) {
        DocumentGenerator rg =  GroovyUtils.newInstance("scripts/RestDocumentationGenerator.groovy");
        rg.generateGlobalConfigMarkDown(resultDir, mode);
    }

    public static void generateGoSDK(String resultDir) {
        Class clz = GroovyUtils.getClass("scripts/GoApiTemplate.groovy", RestServer.class.getClassLoader());
        Set<Class<?>> apiClasses = Platform.getReflections().getTypesAnnotatedWith(RestRequest.class)
                .stream().filter(it -> it.isAnnotationPresent(RestRequest.class)).collect(Collectors.toSet());
        List<SdkFile> allFiles = new ArrayList<>();
        SdkTemplate instance = GroovyUtils.newInstance("scripts/GoInventory.groovy", RestServer.class.getClassLoader());
        try {
            for (Class apiClz : apiClasses) {
                if (Modifier.isAbstract(apiClz.getModifiers())) {
                    continue;
                }
                SdkTemplate tmp = (SdkTemplate) clz.getConstructor(Class.class, SdkTemplate.class).newInstance(apiClz,instance);
                allFiles.addAll(tmp.generate());
            }

            allFiles.addAll(instance.generate());

            for (SdkFile f : allFiles) {
                String fpath = PathUtil.join(resultDir, f.getSubPath() == null ? "" : f.getSubPath(), f.getFileName());
                FileUtils.writeStringToFile(new File(fpath), f.getContent());
            }

        } catch (Exception e) {
            logger.warn(e.getMessage(), e);
            throw new CloudRuntimeException(e);
        }
    }


    public static void generateJavaSdk() {
        String path = PathUtil.join(System.getProperty("user.home"), "zstack-sdk/java");
        File folder = new File(path);
        if (!folder.exists()) {
            folder.mkdirs();
        }

        try {
            Class clz = GroovyUtils.getClass("scripts/SdkApiTemplate.groovy", RestServer.class.getClassLoader());
            Set<Class<?>> apiClasses = Platform.getReflections().getTypesAnnotatedWith(RestRequest.class)
                    .stream().filter(it -> it.isAnnotationPresent(RestRequest.class)).collect(Collectors.toSet());

            List<SdkFile> allFiles = new ArrayList<>();
            for (Class apiClz : apiClasses) {
                if (Modifier.isAbstract(apiClz.getModifiers())) {
                    continue;
                }

                SdkTemplate tmp = (SdkTemplate) clz.getConstructor(Class.class).newInstance(apiClz);
                allFiles.addAll(tmp.generate());
            }

            SdkTemplate tmp = GroovyUtils.newInstance("scripts/SdkDataStructureGenerator.groovy", RestServer.class.getClassLoader());
            allFiles.addAll(tmp.generate());

            for (SdkFile f : allFiles) {
                //logger.debug(String.format("\n%s", f.getContent()));
                String fpath = PathUtil.join(path, f.getSubPath() == null ? "" : f.getSubPath(), f.getFileName());
                File dir = new File(fpath).getParentFile();
                if (!dir.exists()) {
                    dir.mkdirs();
                }
                FileUtils.writeStringToFile(new File(fpath), f.getContent());
            }
        } catch (Exception e) {
            logger.warn(e.getMessage(), e);
            throw new CloudRuntimeException(e);
        }
    }

    @Override
    public boolean handleEvent(Event e) {
        if (e instanceof APIEvent) {
            String pluginId = pluginJobs.remove(((APIEvent) e).getApiId());
            if (pluginId != null) {
                endPluginRequest(pluginId);
            }

            RequestData d = asyncStore.complete((APIEvent) e);

            if (d != null && d.webHook != null) {
                try {
                    callWebHook(d);
                } catch (Throwable t) {
                    throw new CloudRuntimeException(t);
                }
            }
        }

        return false;
    }

    static class WebHookRetryException extends RuntimeException {
        public WebHookRetryException() {
        }

        public WebHookRetryException(String message) {
            super(message);
        }

        public WebHookRetryException(String message, Throwable cause) {
            super(message, cause);
        }

        public WebHookRetryException(Throwable cause) {
            super(cause);
        }

        public WebHookRetryException(String message, Throwable cause, boolean enableSuppression, boolean writableStackTrace) {
            super(message, cause, enableSuppression, writableStackTrace);
        }
    }

    private void callWebHook(RequestData d) throws IllegalAccessException, NoSuchMethodException, InvocationTargetException {
        requestInfo.set(d.requestInfo);

        AsyncRestQueryResult ret = asyncStore.query(d.apiMessage.getId());

        ApiResponse response = new ApiResponse();
        // task is done
        APIEvent evt = ret.getResult();
        if (evt.isSuccess()) {
            RestResponseWrapper w = responseAnnotationByClass.get(evt.getClass());
            if (w == null) {
                throw new CloudRuntimeException(String.format("cannot find RestResponseWrapper for the class[%s]", evt.getClass()));
            }

            writeResponse(response, w, ret.getResult());
        } else {
            String locale = resolveLocale();
            if (isDetailsLocalizationRequested()) {
                response.setError(i18nService.localizeErrorCodeDetails(evt.getError(), locale));
            } else {
                if (!LocaleUtils.DEFAULT_LOCALE.equals(locale)) {
                    i18nService.localizeErrorCode(evt.getError(), locale);
                }
                response.setError(evt.getError());
            }
        }

        String body = CloudBusGson.toJsonForHttpResponse(response);
        HttpUrl url = HttpUrl.parse(d.webHook);
        Request.Builder rb = new Request.Builder().url(url)
                .post(RequestBody.create(JSON, body))
                .addHeader(RestConstants.HEADER_JOB_UUID, d.apiMessage.getId())
                .addHeader(RestConstants.HEADER_JOB_SUCCESS, String.valueOf(evt.isSuccess()));

        if (d.apiMessage instanceof APIBatchRequest) {
            if (evt.isSuccess()) {
                try {
                    APIBatchRequest.Result batchResult = ((APIBatchRequest) d.apiMessage).collectResult(d.apiMessage, evt);

                    DebugUtils.Assert(batchResult != null, "APIBatchRequest.collectResult should not return null");
                    RestConstants.Batch result;
                    if (batchResult.getSuccessCount() == 0) {
                        result = RestConstants.Batch.FAIL;
                    } else if (batchResult.getSuccessCount() == batchResult.getTotalCount()) {
                        result = RestConstants.Batch.SUCCESS;
                    } else {
                        result = RestConstants.Batch.PARTIAL;
                    }

                    rb.addHeader(RestConstants.HEADER_JOB_BATCH, result.toString());
                } catch (Exception e) {
                    logger.error(String.format("failed to collect batch result for %s", d.apiMessage.getId()), e);
                    rb.addHeader(RestConstants.HEADER_JOB_BATCH, RestConstants.Batch.FAIL.toString());
                }
            } else {
                rb.addHeader(RestConstants.HEADER_JOB_BATCH, RestConstants.Batch.FAIL.toString());
            }
        }

        Request request = rb.build();

        new Retry<Void>() {
            String __name__ = String.format("call-webhook-%s", d.webHook);

            @Override
            @RetryCondition(onExceptions = {WebHookRetryException.class}, times = 15, interval = 2)
            protected Void call() {
                try {
                    if (requestLogger.isTraceEnabled()) {
                        StringBuilder sb = new StringBuilder(String.format("Call Web-Hook[%s] (to %s%s)", d.webHook, d.requestInfo.remoteHost, d.requestInfo.requestUrl));

                        String headers = CloudBusGson.toJson(request.headers());
                        sb.append(String.format(" Headers: %s,", headers));

                        String body = CloudBusGson.toJson(response);
                        sb.append(String.format(" Body: %s", body));

                        requestLogger.trace(sb.toString());
                    }

                    try (Response r = http.newCall(request).execute()) {
                        if (r.code() < 200 || r.code() >= 300) {
                            throw new WebHookRetryException(String.format("failed to post to the webhook[%s], %s",
                                    d.webHook, r.toString()));
                        }
                    }

                } catch (IOException e) {
                    throw new WebHookRetryException(e);
                }

                return null;
            }
        }.run();
    }

    class Api {
        Class apiClass;
        Class apiResponseClass;
        RestRequest requestAnnotation;
        RestResponse responseAnnotation;
        // taken with the route, so that a request routed before a feature plugin unloads is still answered
        RestResponseWrapper responseWrapper;
        Map<String, String> requestMappingFields;
        String path;
        List<String> optionalPaths = new ArrayList<>();
        String actionName;

        Map<String, Field> allApiClassFields = new HashMap<>();

        @Override
        public String toString() {
            return String.format("%s-%s", requestAnnotation.method(), "null".equals(requestAnnotation.path()) ? apiClass.getName() : path);
        }

        Api(Class clz, RestRequest at) {
            apiClass = clz;
            requestAnnotation = at;
            apiResponseClass = at.responseClass();
            path = String.format("%s%s", RestConstants.API_VERSION, at.path());

            if (at.mappingFields().length > 0) {
                requestMappingFields = new HashMap<>();

                for (String mf : at.mappingFields()) {
                    String[] kv = mf.split("=");
                    if (kv.length != 2) {
                        throw new CloudRuntimeException(String.format("bad requestMappingField[%s] of %s", mf, apiClass));
                    }

                    requestMappingFields.put(kv[0].trim(), kv[1].trim());
                }
            }

            responseAnnotation = (RestResponse) apiResponseClass.getAnnotation(RestResponse.class);
            DebugUtils.Assert(responseAnnotation != null, String.format("%s must be annotated with @RestResponse", apiResponseClass));
            Collections.addAll(optionalPaths, at.optionalPaths());
            optionalPaths = optionalPaths.stream().map( p -> String.format("%s%s", RestConstants.API_VERSION, p)).collect(Collectors.toList());

            if (at.isAction()) {
                actionName = StringUtils.removeStart(apiClass.getSimpleName(), "API");
                actionName = StringUtils.removeEnd(actionName, "Msg");
                actionName = StringUtils.uncapitalize(actionName);
            }

            if (!at.isAction() && requestAnnotation.parameterName().isEmpty() && requestAnnotation.method() == HttpMethod.PUT) {
                throw new CloudRuntimeException(String.format("Invalid @RestRequest of %s, either isAction must be set to true or" +
                        " parameterName is set to a non-empty string", apiClass.getName()));
            }

            List<Field> fs = FieldUtils.getAllFields(apiClass);
            fs = fs.stream().filter(f -> !f.isAnnotationPresent(APINoSee.class) && !Modifier.isStatic(f.getModifiers())).collect(Collectors.toList());
            for (Field f : fs) {
                allApiClassFields.put(f.getName(), f);

                if (requestAnnotation.method() == HttpMethod.GET) {
                    if (APIQueryMessage.class.isAssignableFrom(apiClass)) {
                        // query messages are specially handled
                        continue;
                    }

                    if (Collection.class.isAssignableFrom(f.getType())) {
                        Class gtype = FieldUtils.getGenericType(f);

                        if (gtype == null) {
                            throw new CloudRuntimeException(String.format("%s.%s is of collection type but doesn't not have" +
                                    " a generic type", apiClass, f.getName()));
                        }

                        if (!gtype.getName().startsWith("java.")) {
                            throw new CloudRuntimeException(String.format("%s.%s is of collection type with a generic type" +
                                    "[%s] not belonging to JDK", apiClass, f.getName(), gtype));
                        }
                    } else if (Map.class.isAssignableFrom(f.getType())) {
                        throw new CloudRuntimeException(String.format("%s.%s is of map type, however, the GET method doesn't" +
                                " support query parameters of map type", apiClass, f.getName()));
                    }
                }
            }
        }

        String getMappingField(String key) {
            if (requestMappingFields == null) {
                return null;
            }

            return requestMappingFields.get(key);
        }

        private void mapQueryParameterToApiFieldValue(String name, String[] vals, Map<String, Object> params) throws RestException {
            String[] pairs = name.split("\\.");
            String fname = pairs[0];
            String key = pairs[1];

            Field f = allApiClassFields.get(fname);
            if (f == null) {
                logger.warn(String.format("unknown map query parameter[%s], ignore", name));
                return;
            }

            MapField at = f.getAnnotation(MapField.class);
            DebugUtils.Assert(at!=null, String.format("%s::%s must be annotated by @MapField", apiClass, fname));

            Map m = (Map) params.get(fname);
            if (m == null) {
                m = new HashMap();
                params.put(fname, m);
            }

            if (m.containsKey(key)) {
                throw new RestException(HttpStatus.BAD_REQUEST.value(),
                        String.format("duplicate map query parameter[%s], there has been a parameter with the same map key", name));
            }

            if (Collection.class.isAssignableFrom(at.valueType())) {
                m.put(key, asList(vals));
            } else {
                if (vals.length > 1) {
                    throw new RestException(HttpStatus.BAD_REQUEST.value(),
                            String.format("Invalid query parameter[%s], only one value is allowed for the parameter but" +
                                    " multiple values found", name));
                }

                m.put(key, vals[0]);
            }
        }

        Object queryParameterToApiFieldValue(String name, String[] vals) throws RestException {
            Field f = allApiClassFields.get(name);
            if (f == null) {
                return null;
            }

            if (Collection.class.isAssignableFrom(f.getType())) {
                Class gtype = FieldUtils.getGenericType(f);
                List lst = new ArrayList();
                for (String v : vals) {
                    lst.add(TypeUtils.stringToValue(v, gtype));
                }

                return lst;
            } else {
                if (vals.length > 1) {
                    throw new RestException(HttpStatus.BAD_REQUEST.value(),
                            String.format("Invalid query parameter[%s], only one value is allowed for the parameter but" +
                                    " multiple values found", name));
                }

                return TypeUtils.stringToValue(vals[0], f.getType());
            }
        }
    }

    void init() throws IllegalAccessException, InstantiationException {
        bus.subscribeEvent(this, new APIEvent());
    }

    private AntPathMatcher matcher = new AntPathMatcher();

    // feature plugins loaded at runtime add and drop their APIs while requests are served
    private Map<String, Object> apis = new java.util.concurrent.ConcurrentHashMap<>();
    private Set<String> sensitiveRestPaths = java.util.concurrent.ConcurrentHashMap.newKeySet();
    private Map<Class, RestResponseWrapper> responseAnnotationByClass = new java.util.concurrent.ConcurrentHashMap<>();
    // requests to the APIs of feature plugins being handled, by plugin id: a request until it is answered, an async
    // API until its event; an unloading plugin waits for them before its API dispatch and services go
    private final Map<String, AtomicInteger> pluginRequests = new java.util.concurrent.ConcurrentHashMap<>();
    // apiId -> plugin id of the async APIs of feature plugins whose event has not come
    private final Map<String, String> pluginJobs = new java.util.concurrent.ConcurrentHashMap<>();
    private static final long PLUGIN_REQUEST_DRAIN_MILLIS = TimeUnit.SECONDS.toMillis(5);

    private HttpEntity<String> toHttpEntity(HttpServletRequest req) {
        try {
            String body = IOUtils.toString(req.getReader());
            req.getReader().close();

            HttpHeaders header = new HttpHeaders();
            for (Enumeration e = req.getHeaderNames(); e.hasMoreElements() ;) {
                String name = e.nextElement().toString();
                header.add(name, req.getHeader(name));
            }

            return new HttpEntity<>(body, header);
        } catch (Exception e) {
            logger.warn(e.getMessage(), e);
            throw new CloudRuntimeException(e);
        }
    }

    private void sendResponse(int statusCode, String body, HttpServletResponse rsp) throws IOException {
        RequestInfo info = requestInfo.get();
        if (requestLogger.isTraceEnabled() && needLog(info)) {
            StringBuilder sb = new StringBuilder(String.format("[ID: %s] Response to %s (%s),", info.session.getId(),
                    info.remoteHost, info.requestUrl));
            sb.append(String.format(" Status Code: %s,", statusCode));
            sb.append(String.format(" Body: %s", body == null || body.isEmpty() ? null : body));

            requestLogger.trace(sb.toString());
        }
        extensions.forEach(ext -> ext.beforeRestResponse(info.method, statusCode));

        rsp.setStatus(statusCode);
        rsp.getWriter().write(body == null ? "" : body);
    }

    private String getDecodedUrl(HttpServletRequest req) {
        try {
            if (req.getContextPath() == null) {
                return UriUtils.decode(req.getRequestURI(), "UTF-8");
            } else {
                return UriUtils.decode(StringUtils.removeStart(req.getRequestURI(), req.getContextPath()), "UTF-8");
            }
        } catch (Exception e) {
            throw new CloudRuntimeException(e);
        }
    }

    private String getFormatBody(String method, String path, String body) {
        String matchPath = getMatchPath(path);
        if (matchPath != null && sensitiveRestPaths.contains(matchPath)) {
            return "*****";
        }

        // the body read as the message of the path's API, masked by its message maskers (the tags marked sensitive
        // of every API among them)
        try {
            Api api = matchPath == null ? null : apiOfRequest(apis.get(matchPath), method, body);
            if (api == null) {
                return LogSafeGson.maskRequestBody(APIMessage.class, null, Collections.emptyMap(), body);
            }

            Map<String, String> pathFields = new HashMap<>();
            matcher.extractUriTemplateVariables(api.path, path).forEach((k, v) -> {
                String mappingKey = api.getMappingField(k);
                pathFields.put(mappingKey == null ? k : mappingKey, v);
            });
            return LogSafeGson.maskRequestBody(api.apiClass, api.requestAnnotation.isAction() ? api.actionName
                    : api.requestAnnotation.parameterName(), pathFields, body);
        } catch (Exception e) {
            logger.warn(String.format("cannot mask the body of a request to %s, it is logged as given: %s",
                    matchPath, e.getClass().getName()));
            return body;
        }
    }

    // the API a request to a path is handled by, chosen as handleNonUniqueApi chooses; null when none is
    private Api apiOfRequest(Object api, String method, String body) {
        if (api == null || api instanceof Api) {
            return (Api) api;
        }

        Collection<Api> candidates = (Collection<Api>) api;
        if (!"PUT".equals(method)) {
            return candidates.stream().filter(a -> a.requestAnnotation.method().name().equals(method)).findAny()
                    .orElse(null);
        }

        Map m;
        try {
            m = JSONObjectUtil.toObject(body, LinkedHashMap.class);
        } catch (Exception e) {
            return null;
        }
        return m == null ? null : candidates.stream().filter(a -> m.containsKey(a.actionName)).findAny().orElse(null);
    }

    private String getMatchPath(String path) {
        if (apis.containsKey(path)) {
            return path;
        }

        for (String p : apis.keySet()) {
            if (matcher.match(p, path)) {
                return p;
            }
        }

        return null;
    }

    void handle(HttpServletRequest req, HttpServletResponse rsp) throws IOException, IllegalAccessException, NoSuchMethodException, InvocationTargetException {
        RequestInfo info = new RequestInfo(req);
        requestInfo.set(info);

        if (rateLimiter.isRateLimitExceeded(info.clientIp)) {
            sendRestErrorResponse(HttpStatus.TOO_MANY_REQUESTS.value(), "Rate limit exceeded", rsp);
            return;
        }

        rsp.setCharacterEncoding("utf-8");
        String path = getDecodedUrl(req);
        HttpEntity<String> entity = toHttpEntity(req);
        extensions.forEach(ext -> ext.afterRestRequest(info.method));

        Span apiSpan = null;
        Scope scope = null;
        if (isTelemetryEnabled()) {
            try {
                Context parentContext = extractTraceContextFromRequest(req);
                
                apiSpan = getTelemetryFacade().getTracer()
                        .spanBuilder("API " + req.getMethod() + " " + path)
                        .setSpanKind(SpanKind.SERVER)
                        .setParent(parentContext)
                        .setAttribute("http.request.method", req.getMethod())
                        .setAttribute("http.method", req.getMethod())
                        .setAttribute("http.url", req.getRequestURL().toString())
                        .setAttribute("http.path", path)
                        .setAttribute("http.client_ip", info.clientIp)
                        .setAttribute("net.peer.ip", info.clientIp)
                        .startSpan();
                
                scope = apiSpan.makeCurrent();
                
                java.util.Map<String, String> traceCtx = MessageTracingHelper.extractTraceContext();
                if (traceCtx.containsKey(MessageTracingHelper.TRACEPARENT_KEY)) {
                    ThreadContext.put(Constants.THREAD_CONTEXT_TRACEPARENT, 
                            traceCtx.get(MessageTracingHelper.TRACEPARENT_KEY));
                }
                if (traceCtx.containsKey(MessageTracingHelper.TRACESTATE_KEY)) {
                    ThreadContext.put(Constants.THREAD_CONTEXT_TRACESTATE, 
                            traceCtx.get(MessageTracingHelper.TRACESTATE_KEY));
                }
            } catch (Exception e) {
                logger.trace("Failed to create API span", e);
            }
        }

        final Span finalApiSpan = apiSpan;
        final Scope finalScope = scope;

        try {
            if (requestLogger.isTraceEnabled() && needLog(info)) {
                StringBuilder sb = new StringBuilder(String.format("[ID: %s, Method: %s] Request from %s (to %s), ",
                        req.getSession().getId(), req.getMethod(),
                        req.getRemoteHost(), UriUtils.decode(req.getRequestURI(), "UTF-8")));
                sb.append(String.format(" Headers: %s,", JSONObjectUtil.toJsonString(entity.getHeaders())));
                if (req.getQueryString() != null && !req.getQueryString().isEmpty()) {
                    sb.append(String.format(" Query: %s,", UriUtils.decode(req.getQueryString(), "UTF-8")));
                }
                sb.append(String.format(" Body: %s", entity.getBody() == null || entity.getBody().isEmpty() ? null : getFormatBody(req.getMethod(), path, entity.getBody())));

                requestLogger.trace(sb.toString());
            }

            try {
                for (RestServletRequestInterceptor ic : interceptors) {
                    ic.intercept(req);
                }
            } catch (RestServletRequestInterceptor.RestServletRequestInterceptorException e) {
                if (finalApiSpan != null) {
                    finalApiSpan.setStatus(StatusCode.ERROR, e.error);
                    finalApiSpan.setAttribute("http.status_code", e.statusCode);
                }
                sendRestErrorResponse(e.statusCode, e.error, rsp);
                return;
            }

            if (matcher.match(ASYNC_JOB_PATH_PATTERN, path)) {
                if (finalApiSpan != null) {
                    finalApiSpan.setStatus(StatusCode.OK);
                }
                handleJobQuery(entity, req, rsp);
                return;
            }

            // the gate knows the paths of plugin APIs without the API version
            String switching = FeaturePluginGate.awaitPath(StringUtils.removeStart(path, RestConstants.API_VERSION));
            if (switching != null) {
                if (finalApiSpan != null) {
                    finalApiSpan.setStatus(StatusCode.ERROR, "feature plugin upgrading");
                    finalApiSpan.setAttribute("http.status_code", HttpStatus.SERVICE_UNAVAILABLE.value());
                }
                sendRestErrorResponse(HttpStatus.SERVICE_UNAVAILABLE.value(),
                        String.format("feature plugin %s is being upgraded, try again later", switching), rsp);
                return;
            }

            String matchPath = getMatchPath(path);
            Object api = matchPath == null ? null : apis.get(matchPath);
            String pluginId = api == null ? null : FeaturePlugins.pluginIdOf(api instanceof Api ? ((Api) api).apiClass
                    : ((Collection<Api>) api).iterator().next().apiClass);
            if (pluginId != null) {
                beginPluginRequest(pluginId);
                // the plugin was unloaded since the route was found
                if (apis.get(matchPath) != api) {
                    endPluginRequest(pluginId);
                    api = null;
                }
            }
            if (api == null) {
                if (finalApiSpan != null) {
                    finalApiSpan.setStatus(StatusCode.ERROR, "API not found");
                    finalApiSpan.setAttribute("http.status_code", HttpStatus.NOT_FOUND.value());
                }
                sendRestErrorResponse(HttpStatus.NOT_FOUND.value(), String.format("no api mapping to %s", path), rsp);
                return;
            }

            try {
                if (api instanceof Api) {
                    handleUniqueApi((Api) api, entity, req, rsp);
                } else {
                    handleNonUniqueApi((Collection)api, entity, req, rsp);
                }
                if (finalApiSpan != null) {
                    finalApiSpan.setStatus(StatusCode.OK);
                }
            } catch (RestException e) {
                if (finalApiSpan != null) {
                    finalApiSpan.setStatus(StatusCode.ERROR, e.error);
                    finalApiSpan.setAttribute("http.status_code", e.statusCode);
                }
                sendRestErrorResponse(e.statusCode, e.error, rsp);
            } catch (Throwable e) {
                logger.warn(String.format("failed to handle API to %s", path), e);
                if (finalApiSpan != null) {
                    finalApiSpan.recordException(e);
                    finalApiSpan.setStatus(StatusCode.ERROR, e.getMessage());
                    finalApiSpan.setAttribute("http.status_code", HttpStatus.INTERNAL_SERVER_ERROR.value());
                }
                ApiResponse response = new ApiResponse();
                response.setError(Platform.inerr(org.zstack.utils.clouderrorcode.CloudOperationsErrorCode.ORG_ZSTACK_CORE_REST_10014,
                        "failed to handle REST API: %s", e.getMessage()));
                sendResponse(HttpStatus.INTERNAL_SERVER_ERROR.value(), response, rsp);
            } finally {
                if (pluginId != null) {
                    endPluginRequest(pluginId);
                }
            }
        } finally {
            endSpanAndScope(finalApiSpan, finalScope);
        }
    }

    private Context extractTraceContextFromRequest(HttpServletRequest req) {
        String traceparent = req.getHeader(Constants.HTTP_HEADER_TRACEPARENT);
        if (traceparent == null || traceparent.isEmpty()) {
            return Context.current();
        }
        
        java.util.Map<String, String> traceCtx = new HashMap<>();
        traceCtx.put(MessageTracingHelper.TRACEPARENT_KEY, traceparent);
        String tracestate = req.getHeader(Constants.HTTP_HEADER_TRACESTATE);
        if (tracestate != null && !tracestate.isEmpty()) {
            traceCtx.put(MessageTracingHelper.TRACESTATE_KEY, tracestate);
        }
        return MessageTracingHelper.parseTraceContext(traceCtx);
    }

    private void endSpanAndScope(Span span, Scope scope) {
        if (span != null) {
            try {
                span.end();
            } catch (Exception e) {
                logger.trace("Failed to end API span", e);
            }
        }
        if (scope != null) {
            try {
                scope.close();
            } catch (Exception e) {
                logger.trace("Failed to close API scope", e);
            }
        }
    }

    private boolean needLog(RequestInfo req){
        if (CoreGlobalProperty.UNIT_TEST_ON) {
            return true;
        }

        if (HttpMethod.GET.name().equals(req.method)) {
            return new LogUtils().isLogReadAPI();
        }

        return true;
    }

    private void handleJobQuery(HttpEntity<String> entity, HttpServletRequest req, HttpServletResponse rsp) throws IOException, IllegalAccessException, NoSuchMethodException, InvocationTargetException {
        if (!req.getMethod().equals(HttpMethod.GET.name())) {
            sendRestErrorResponse(HttpStatus.METHOD_NOT_ALLOWED.value(), "only GET method is allowed for querying job status", rsp);
            return;
        }

        SessionInventory caller;
        try {
            caller = authenticate(entity, req);
            if (caller == null || StringUtils.isBlank(caller.getAccountUuid())
                    || StringUtils.isBlank(caller.getUserUuid()) || StringUtils.isBlank(caller.getUuid())) {
                throw new RestException(HttpStatus.UNAUTHORIZED.value(), "a valid authentication is required for querying job status");
            }
            if (!caller.isNoSessionEvaluation()) {
                APIValidateSessionMsg check = new APIValidateSessionMsg();
                check.setSessionUuid(caller.getUuid());
                bus.makeLocalServiceId(check, AccountConstant.SERVICE_ID);
                MessageReply reply = bus.call(check);
                if (!(reply instanceof APIValidateSessionReply) || !reply.isSuccess()
                        || !((APIValidateSessionReply) reply).isValidSession()) {
                    throw new RestException(HttpStatus.UNAUTHORIZED.value(), "the session is invalid or expired");
                }
            }
        } catch (RestException e) {
            int status = e.statusCode == HttpStatus.BAD_REQUEST.value() ? HttpStatus.UNAUTHORIZED.value() : e.statusCode;
            sendRestErrorResponse(status, e.error, rsp);
            return;
        }

        Map<String, String> vars = matcher.extractUriTemplateVariables(ASYNC_JOB_PATH_PATTERN, getDecodedUrl(req));
        String uuid = vars.get("uuid");
        AsyncRestQueryResult ret = asyncStore.query(uuid);

        if (ret.getState() == AsyncRestState.expired) {
            sendRestErrorResponse(HttpStatus.NOT_FOUND.value(), "the job has been expired", rsp);
            return;
        }

        if (!caller.getAccountUuid().equals(ret.getOwnerAccountUuid())
                || !caller.getUserUuid().equals(ret.getOwnerUserUuid())) {
            sendRestErrorResponse(HttpStatus.FORBIDDEN.value(), "the job belongs to another principal or has no verifiable owner", rsp);
            return;
        }

        ApiResponse response = new ApiResponse();

        if (ret.getState() == AsyncRestState.processing) {
            sendResponse(HttpStatus.ACCEPTED.value(), response, rsp);
            return;
        }

        // task is done
        APIEvent evt = ret.getResult();
        if (evt.isSuccess()) {
            RestResponseWrapper w = responseAnnotationByClass.get(evt.getClass());
            if (w == null) {
                // the API of a feature plugin that was unloaded while the job ran
                sendRestErrorResponse(HttpStatus.NOT_FOUND.value(), String.format("the API of the job is gone: %s", evt.getClass().getName()), rsp);
                return;
            }
            writeResponse(response, w, ret.getResult());
            sendResponse(HttpStatus.OK.value(), response, rsp);
        } else {
            response.setError(evt.getError());
            sendResponse(HttpStatus.SERVICE_UNAVAILABLE.value(), response, rsp, firstNonBlank(evt.getApiId(), uuid));
        }
    }

    private void sendResponse(int statusCode, ApiResponse response, HttpServletResponse rsp) throws IOException {
        sendResponse(statusCode, response, rsp, null);
    }

    private void sendResponse(int statusCode, ApiResponse response, HttpServletResponse rsp, String apiId) throws IOException {
        sendResponse(statusCode, response, rsp, apiId, false);
    }

    private void sendResponse(int statusCode, ApiResponse response, HttpServletResponse rsp, String apiId,
                              boolean maskLogBody) throws IOException {
        prepareApiResponse(response, rsp, apiId);

        RequestInfo info = requestInfo.get();
        if (requestLogger.isTraceEnabled() && needLog(info)) {
            String body = maskLogBody ? "*****" : CloudBusGson.toJson(response);
            StringBuilder sb = new StringBuilder(String.format("[ID: %s] Response to %s (%s),", info.session.getId(),
                    info.remoteHost, info.requestUrl));
            sb.append(String.format(" Status Code: %s,", statusCode));
            sb.append(String.format(" Body: %s", body == null || body.isEmpty() ? null : body));

            requestLogger.trace(sb.toString());
        }

        String body = CloudBusGson.toJsonForHttpResponse(response);
        rsp.setStatus(statusCode);
        rsp.getWriter().write(body == null ? "" : body);
    }

    private void sendJsonObjectResponse(int statusCode, ApiResponse response, HttpServletResponse rsp, String apiId) throws IOException {
        prepareApiResponse(response, rsp, apiId);
        sendResponse(statusCode, JSONObjectUtil.toJsonString(response), rsp);
    }

    private void sendRestErrorResponse(int statusCode, String message, HttpServletResponse rsp) throws IOException {
        ApiResponse response = new ApiResponse();
        response.setError(Platform.err(org.zstack.utils.clouderrorcode.CloudOperationsErrorCode.ORG_ZSTACK_CORE_REST_10015,
                sysErrorForStatus(statusCode), "%s", message));
        sendResponse(statusCode, response, rsp);
    }

    private org.zstack.header.errorcode.SysErrors sysErrorForStatus(int statusCode) {
        if (statusCode == HttpStatus.NOT_FOUND.value()) {
            return org.zstack.header.errorcode.SysErrors.RESOURCE_NOT_FOUND;
        }
        if (statusCode == HttpStatus.BAD_REQUEST.value() || statusCode == HttpStatus.METHOD_NOT_ALLOWED.value()) {
            return org.zstack.header.errorcode.SysErrors.INVALID_ARGUMENT_ERROR;
        }
        if (statusCode >= HttpStatus.INTERNAL_SERVER_ERROR.value()) {
            return org.zstack.header.errorcode.SysErrors.INTERNAL;
        }
        return org.zstack.header.errorcode.SysErrors.OPERATION_ERROR;
    }

    private void prepareApiResponse(ApiResponse response, HttpServletResponse rsp, String apiId) {
        String locale = resolveLocale();
        rsp.setHeader("Content-Language", toLanguageTag(locale));
        if (response.getError() != null) {
            if (isDetailsLocalizationRequested()) {
                response.setError(i18nService.localizeErrorCodeDetails(response.getError(), locale));
            } else {
                i18nService.localizeErrorCode(response.getError(), locale);
            }
            response.completeFailure(apiId, locale);
        }
    }

    private String toLanguageTag(String locale) {
        if (locale == null) {
            return LocaleUtils.DEFAULT_LOCALE.replace('_', '-');
        }
        return locale.replace('_', '-');
    }

    private String firstNonBlank(String... values) {
        if (values == null) {
            return null;
        }

        for (String value : values) {
            if (StringUtils.isNotBlank(value)) {
                return value;
            }
        }
        return null;
    }

    private void handleNonUniqueApi(Collection<Api> apis, HttpEntity<String> entity, HttpServletRequest req, HttpServletResponse rsp) throws RestException, InvocationTargetException, NoSuchMethodException, InstantiationException, IllegalAccessException, IOException {
        Map m = JSONObjectUtil.toObject(entity.getBody(), LinkedHashMap.class);
        Api api;

        String parameterName = null;
        if ("POST".equals(req.getMethod())) {
            // create API
            Optional<Api> o = apis.stream().filter(a -> a.requestAnnotation.method().name().equals("POST")).findAny();
            if (!o.isPresent()) {
                throw new RestException(HttpStatus.INTERNAL_SERVER_ERROR.value(), String.format("No creational API found" +
                        " for the path[%s]", req.getRequestURI()));
            }

            api = o.get();
        } else if ("PUT".equals(req.getMethod())) {
            // action API
            Optional<Api> o = apis.stream().filter(a -> m.containsKey(a.actionName)).findAny();

            if (!o.isPresent()) {
                throw new RestException(HttpStatus.BAD_REQUEST.value(), String.format("the body doesn't contain action mapping" +
                        " to the URL[%s]", getDecodedUrl(req)));
            }

            api = o.get();
            parameterName = api.actionName;
        } else if ("GET".equals(req.getMethod())) {
            // query API
            Optional<Api> o = apis.stream().filter(a -> a.requestAnnotation.method().name().equals("GET")).findAny();
            if (!o.isPresent()) {
                throw new RestException(HttpStatus.INTERNAL_SERVER_ERROR.value(), String.format("No query API found" +
                        " for the path[%s]", req.getRequestURI()));
            }

            api = o.get();
        } else if ("DELETE".equals(req.getMethod())) {
            // DELETE API
            Optional<Api> o = apis.stream().filter(a -> a.requestAnnotation.method().name().equals("DELETE")).findAny();
            if (!o.isPresent()) {
                throw new RestException(HttpStatus.INTERNAL_SERVER_ERROR.value(), String.format("No delete API found" +
                        " for the path[%s]", req.getRequestURI()));
            }

            api = o.get();
        } else {
            throw new RestException(HttpStatus.METHOD_NOT_ALLOWED.value(), String.format("The method[%s] is not allowed for" +
                    " the path[%s]", req.getMethod(), req.getRequestURI()));
        }

        parameterName = parameterName == null ? api.requestAnnotation.parameterName() : parameterName;
        handleApi(api, m, parameterName, entity, req, rsp);
    }

    private void normalizeCollectionParameters(Map<String, String[]> queryParameters) {
        class OrderValue {
            int index;
            String value;

            public OrderValue(int index, String value) {
                this.index = index;
                this.value = value;
            }
        }
        Map<String, List<OrderValue>> lstParameters = new HashMap<>();

        Iterator<Map.Entry<String, String[]>> it = queryParameters.entrySet().iterator();
        while (it.hasNext()) {
            Map.Entry<String, String[]> ie = it.next();
            String k = ie.getKey();
            String[] vals = ie.getValue();

            if (!k.contains(".")) {
                // not a list parameter
                continue;
            }

            String[] pairs = k.split("\\.");
            String fname = pairs[0];
            String key = pairs[1];
            try {
                int index = Integer.parseInt(key);
                List<OrderValue> values = lstParameters.computeIfAbsent(fname, x->new ArrayList<>());
                values.add(new OrderValue(index, vals[0]));
                it.remove();
            } catch (NumberFormatException e) {
                // not a number
            }
        }

        lstParameters.forEach((k, v) -> {
            String[] vals = new String[v.size()];

            v.sort(Comparator.comparingInt(o -> o.index));

            for (int i=0; i<v.size(); i++) {
                vals[i] = v.get(i).value;
            }

            queryParameters.put(k, vals);
        });
    }

    private SessionInventory authenticate(HttpEntity<String> entity, HttpServletRequest req) throws RestException {
        String auth = entity.getHeaders().getFirst("Authorization");
        if (auth == null) {
            throw new RestException(HttpStatus.BAD_REQUEST.value(), "missing header 'Authorization'");
        }

        auth = auth.trim();
        RestAuthenticationType authType = null;
        RestAuthenticationParams params = new RestAuthenticationParams();
        if (auth.startsWith(RestConstants.HEADER_OAUTH)) {
            authType =  RestAuthenticationType.valueOf(RestConstants.ACCOUNT_REST_AUTH);
            params.authKey = auth.replaceFirst(RestConstants.HEADER_OAUTH, "").trim();
        } else if (auth.startsWith(RestConstants.HEADER_ACCESSKEY)) {
            authType =  RestAuthenticationType.valueOf(RestConstants.ACCOUNT_REST_ACCESSKEY);
            String dateStr = entity.getHeaders().getFirst(RestConstants.HEADER_DATE);
            params.date = dateStr;
            checkTime(dateStr, RestGlobalConfig.CHECK_TIME_ZONE.value(Boolean.class));

            String str = auth.replaceFirst(RestConstants.HEADER_ACCESSKEY, "").trim();
            String[] res = str.split(":");
            if (res.length != 2) {
                throw new RestException(HttpStatus.BAD_REQUEST.value(), "accessKey format is 'ZStack AccessKeyId:Signature'");
            }
            params.authKey = str;
            params.method = req.getMethod();
            params.contentMd5 = entity.getHeaders().getFirst(RestConstants.HEADER_CONTENT_MD5);
            params.contentType = entity.getHeaders().getFirst(RestConstants.HEADER_CONTENT_TYPE);
            params.uri = getDecodedUrl(req);
        } else {
            throw new RestException(HttpStatus.BAD_REQUEST.value(), String.format("Authorization type must be '%s'", RestConstants.HEADER_OAUTH));
        }

        RestAuthenticationBackend bkd = restAuthBackends.get(authType);
        if (bkd == null) {
            throw new RestException(HttpStatus.BAD_REQUEST.value(), String.format("unable to find RestAuthenticationBackend[provider type: %s]", authType));
        }
        return bkd.doAuth(params);
    }

    private void handleApi(Api api, Map body, String parameterName, HttpEntity<String> entity, HttpServletRequest req, HttpServletResponse rsp) throws RestException, IllegalAccessException, InstantiationException, InvocationTargetException, NoSuchMethodException, IOException {
        // a call marked read is refused before anything of it runs unless its API is a synchronous one
        if (ReadOnlyCall.refusal(requestInfo.get().headers, api.apiClass) != null) {
            ApiResponse response = new ApiResponse();
            response.setError(Platform.err(org.zstack.utils.clouderrorcode.CloudOperationsErrorCode.ORG_ZSTACK_REST_10000,
                    org.zstack.header.errorcode.SysErrors.INVALID_ARGUMENT_ERROR, ReadOnlyCall.REFUSAL,
                    api.apiClass.getSimpleName()));
            sendResponse(HttpStatus.BAD_REQUEST.value(), response, rsp);
            return;
        }

        if (body == null) {
            // for some POST request, the body may be null, for example, attach primary storage to a cluster
            body = new HashMap();
        }

        String undeclared = PluginPlatformCall.undeclared(requestInfo.get().headers, api.apiClass, body.get(parameterName));
        if (undeclared != null) {
            ApiResponse response = new ApiResponse();
            response.setError(Platform.err(org.zstack.utils.clouderrorcode.CloudOperationsErrorCode.ORG_ZSTACK_REST_10001,
                    org.zstack.header.errorcode.SysErrors.INVALID_ARGUMENT_ERROR, PluginPlatformCall.REFUSAL, undeclared));
            sendResponse(HttpStatus.BAD_REQUEST.value(), response, rsp);
            return;
        }

        SessionInventory session = api.apiClass.isAnnotationPresent(SuppressCredentialCheck.class)
                ? null : authenticate(entity, req);

        if (APIQueryMessage.class.isAssignableFrom(api.apiClass)) {
            handleQueryApi(api, session, req, rsp);
            return;
        }

        Object parameter;
        if (req.getMethod().equals(HttpMethod.GET.toString()) || req.getMethod().equals(HttpMethod.DELETE.toString())) {
            // GET uses query string to pass parameters
            Map<String, Object> m = new HashMap<>();

            Map<String, String[]> queryParameters = new HashMap<>(req.getParameterMap());
            normalizeCollectionParameters(queryParameters);

            for (Map.Entry<String,  String[]> e : queryParameters.entrySet()) {
                String k = e.getKey();
                String[] vals = e.getValue();

                if (k.contains(".")) {
                    // this is a map parameter
                    api.mapQueryParameterToApiFieldValue(k, vals, m);
                } else {
                    Object val = api.queryParameterToApiFieldValue(k, vals);
                    if (val == null) {
                        logger.warn(String.format("unknown query parameter[%s], ignored", k));
                        continue;
                    }

                    m.put(k, val);
                }
            }

            parameter = m;
        } else {
            parameter = body.get(parameterName);
        }

        APIMessage msg;
        if (parameter == null) {
            msg = (APIMessage) api.apiClass.newInstance();
        } else {
            for (Field f : api.apiClass.getDeclaredFields()) {
                String fieldName = f.getName();
                Object object = ((Map) parameter).get(fieldName);
                if (object == null) {
                    continue;
                }
                String objectString = object.toString();

                String result = TypeVerifier.verify(f, objectString);
                if (result != null) {
                    throw new RestException(HttpStatus.BAD_REQUEST.value(), result);
                }
            }

            msg = JSONObjectUtil.rehashObject(parameter, (Class<APIMessage>) api.apiClass);
        }

        if (requestInfo.get().headers.containsKey(RestConstants.HEADER_JOB_UUID)) {
            String jobUuid = requestInfo.get().headers.get(RestConstants.HEADER_JOB_UUID).get(0);
            if (jobUuid.length() != 32) {
                throw new RestException(HttpStatus.BAD_REQUEST.value(), String.format("Invalid header[%s], it" +
                        " must be a UUID with '-' stripped", RestConstants.HEADER_JOB_UUID));
            }

            if (Arrays.asList(HttpMethod.POST.toString(), HttpMethod.PUT.toString(), HttpMethod.DELETE.toString()).contains(
                    req.getMethod())) {
                if (Q.New(AsyncRestVO.class).eq(AsyncRestVO_.uuid, jobUuid).isExists()) {
                    throw new RestException(HttpStatus.BAD_REQUEST.value(), String.format("Duplicate job uuid[%s]", jobUuid));
                }
            }

            msg.setId(jobUuid);
        }

        if (requestInfo.get().headers.containsKey(RestConstants.HEADER_API_TIMEOUT)) {
            List<String> apiTimeouts = requestInfo.get().headers.get(RestConstants.HEADER_API_TIMEOUT);
            if (apiTimeouts == null || apiTimeouts.isEmpty()) {
                throw new RestException(HttpStatus.BAD_REQUEST.value(), String.format("Invalid header[%s], timeout" +
                        " is requested", RestConstants.HEADER_API_TIMEOUT));
            }
            String apiTimeout = apiTimeouts.get(0);
            msg.setTimeout(TimeUnit.SECONDS.toMillis(Long.parseLong(apiTimeout)));
        }

        if (session != null) {
            msg.setSession(session);
            if (session.isNoSessionEvaluation()) {
                msg.putHeaderEntry(IdentityByPassCheck.NoSessionEvaluation.toString(), true);
            }
        }

        if (!req.getMethod().equals(HttpMethod.GET.toString()) && !req.getMethod().equals(HttpMethod.DELETE.toString())) {
            Object systemTags = body.get("systemTags");
            if (systemTags != null) {
                msg.setSystemTags((List<String>) systemTags);
            }

            Object userTags = body.get("userTags");
            if (userTags != null) {
                msg.setUserTags((List<String>) userTags);
            }
        }

        String url = getDecodedUrl(req);
        Map<String, String> vars = matcher.extractUriTemplateVariables(api.path, url);
        for (Map.Entry<String, String> e : vars.entrySet()) {
            // set fields parsed from the URL
            String key = e.getKey();
            String mappingKey = api.getMappingField(key);
            PropertyUtils.setProperty(msg, mappingKey == null ? key : mappingKey, e.getValue());
        }

        msg.setClientIp(requestInfo.get().clientIp);
        msg.setClientBrowser(requestInfo.get().clientBrowser);
        msg.setServiceId(ApiMediatorConstant.SERVICE_ID);
        sendMessage(msg, api, rsp);
    }

    private void checkTime(String dateStr, boolean checkTimeZone) throws RestException {
        if (dateStr == null) {
            throw new RestException(HttpStatus.BAD_REQUEST.value(), "'Date' must be incuded in request header");
        }

        ZonedDateTime date;
        try {
            date = ZonedDateTime.parse(dateStr, formatter);
        } catch (RuntimeException e) {
            throw new RestException(HttpStatus.BAD_REQUEST.value(),
                    "Date format error. The 'Date' header must conform to one of the supported RFC 1123 or ISO 8601 formats. " +
                            "Examples include: 'Thu, 5 Jun 2025 15:47:29 +0800', '2025-06-05T16:08:42+08:00', or '2025-06-05T16:08:42.123Z'."
            );
        }

        ZonedDateTime now = ZonedDateTime.now();
        if (!checkTimeSkewing(date, now, checkTimeZone)) {
            throw new RestException(HttpStatus.FORBIDDEN.value(), "requestTimeTooSkewed");
        }
    }

    private boolean checkTimeSkewing(ZonedDateTime date, ZonedDateTime now, boolean checkTimeZone) {
        if (checkTimeZone) {
            return !date.isAfter(now.plus(Duration.ofMinutes(RestConstants.REQUEST_DURATION_MINUTES))) &&
                    !date.isBefore(now.minus(Duration.ofMinutes(RestConstants.REQUEST_DURATION_MINUTES)));
        } else {
            return !date.toLocalDateTime().isAfter(now.toLocalDateTime().plus(Duration.ofMinutes(RestConstants.REQUEST_DURATION_MINUTES))) &&
                    !date.toLocalDateTime().isBefore(now.toLocalDateTime().minus(Duration.ofMinutes(RestConstants.REQUEST_DURATION_MINUTES)));
        }
    }

    private static final LinkedHashMap<String, String> QUERY_OP_MAPPING = new LinkedHashMap();

    static {
        // DO NOT change the order
        // an operator contained by another operator must be placed
        // after the containing operator. For example, "=" is contained
        // by "!=" so it must sit after "!="

        QUERY_OP_MAPPING.put("!=", QueryOp.NOT_EQ.toString());
        QUERY_OP_MAPPING.put(">=", QueryOp.GT_AND_EQ.toString());
        QUERY_OP_MAPPING.put("<=", QueryOp.LT_AND_EQ.toString());
        QUERY_OP_MAPPING.put("!?=", QueryOp.NOT_IN.toString());
        QUERY_OP_MAPPING.put("!~=", QueryOp.NOT_LIKE.toString());
        QUERY_OP_MAPPING.put("~=", QueryOp.LIKE.toString());
        QUERY_OP_MAPPING.put("?=", QueryOp.IN.toString());
        QUERY_OP_MAPPING.put("=", QueryOp.EQ.toString());
        QUERY_OP_MAPPING.put(">", QueryOp.GT.toString());
        QUERY_OP_MAPPING.put("<", QueryOp.LT.toString());
        QUERY_OP_MAPPING.put("is null", QueryOp.IS_NULL.toString());
        QUERY_OP_MAPPING.put("not null", QueryOp.NOT_NULL.toString());
    }

    private void handleQueryApi(Api api, SessionInventory session, HttpServletRequest req, HttpServletResponse rsp) throws IllegalAccessException, InstantiationException, RestException, IOException, NoSuchMethodException, InvocationTargetException {
        Map<String, String[]> vars = req.getParameterMap();
        APIQueryMessage msg = (APIQueryMessage) api.apiClass.newInstance();

        if (session != null && session.isNoSessionEvaluation()) {
            msg.putHeaderEntry(IdentityByPassCheck.NoSessionEvaluation.toString(), true);
        }
        msg.setSession(session);
        msg.setServiceId(ApiMediatorConstant.SERVICE_ID);

        Map<String, String> urlvars = matcher.extractUriTemplateVariables(api.path, getDecodedUrl(req));
        String uuid = urlvars.get("uuid");
        if (uuid != null) {
            // this is a GET /xxxx/uuid
            // return the resource directly
            QueryCondition qc = new QueryCondition();
            qc.setName("uuid");
            qc.setOp("=");
            qc.setValue(uuid);
            msg.getConditions().add(qc);

            sendMessage(msg, api, rsp);
            return;
        }

        // a query with conditions
        for (Map.Entry<String, String[]> e : vars.entrySet()) {
            String varname = e.getKey().trim();
            String varvalue = e.getValue()[0].trim();

            if ("limit".equals(varname)) {
                try {
                    msg.setLimit(Integer.valueOf(varvalue));
                } catch (NumberFormatException ex) {
                    throw new RestException(HttpStatus.BAD_REQUEST.value(), "Invalid query parameter. 'limit' must be an integer");
                }
            } else if ("start".equals(varname)) {
                try {
                    msg.setStart(Integer.valueOf(varvalue));
                } catch (NumberFormatException ex) {
                    throw new RestException(HttpStatus.BAD_REQUEST.value(), "Invalid query parameter. 'start' must be an integer");
                }
            } else if ("count".equals(varname)) {
                msg.setCount(Boolean.parseBoolean(varvalue));
            } else if ("groupBy".equals(varname)) {
                msg.setGroupBy(varvalue);
            } else if ("replyWithCount".equals(varname)) {
                msg.setReplyWithCount(Boolean.parseBoolean(varvalue));
            } else if ("filterName".equals(varname)) {
                msg.setFilterName(varvalue);
            } else if ("sort".equals(varname)) {
                if (varvalue.startsWith("+")) {
                    msg.setSortDirection("asc");
                    varvalue = StringUtils.stripStart(varvalue, "+");
                } else if (varvalue.startsWith("-")) {
                    msg.setSortDirection("desc");
                    varvalue = StringUtils.stripStart(varvalue, "-");
                } else {
                    msg.setSortDirection("asc");
                }

                msg.setSortBy(varvalue);
            } else if ("q".startsWith(varname)) {
                String[] conds = e.getValue();

                for (String cond : conds) {
                    String OP = null;
                    String delimiter = null;
                    for (String op : QUERY_OP_MAPPING.keySet()) {
                        if (cond.contains(op)) {
                            OP = QUERY_OP_MAPPING.get(op);
                            delimiter = op;
                            break;
                        }
                    }

                    if (OP == null) {
                        throw new RestException(HttpStatus.BAD_REQUEST.value(), String.format("Invalid query parameter." +
                                " The '%s' in the parameter[q] doesn't contain any query operator. Valid query operators are" +
                                " %s", cond, asList(QUERY_OP_MAPPING.keySet())));
                    }

                    QueryCondition qc = new QueryCondition();
                    String[] ks = StringUtils.splitByWholeSeparator(cond, delimiter, 2);
                    if (OP.equals(QueryOp.IS_NULL.toString()) || OP.equals(QueryOp.NOT_NULL.toString())) {
                        String cname = ks[0].trim();
                        qc.setName(cname);
                        qc.setOp(OP);
                    } else {
                        if (ks.length != 2) {
                            throw new RestException(HttpStatus.BAD_REQUEST.value(), String.format("Invalid query parameter." +
                                    " The '%s' in parameter[q] is not a key-value pair split by %s", cond, OP));
                        }

                        String cname = ks[0].trim();
                        String cvalue = ks[1]; // don't trim the value, a space is valid in some conditions
                        qc.setName(cname);
                        qc.setOp(OP);
                        qc.setValue(cvalue);
                    }

                    msg.getConditions().add(qc);
                }
            } else if ("fields".equals(varname)) {
                List<String> fs = new ArrayList<>();
                for (String f : varvalue.split(",")) {
                    fs.add(f.trim());
                }

                if (fs.isEmpty()) {
                    throw new RestException(HttpStatus.BAD_REQUEST.value(), "Invalid query parameter. 'fields'" +
                            " contains zero field");
                }
                msg.setFields(fs);
            }
        }

        if (msg.getConditions() == null) {
            // no condition specified, query all
            msg.setConditions(new ArrayList<>());
        }

        sendMessage(msg, api, rsp);
    }

    private void handleUniqueApi(Api api, HttpEntity<String> entity, HttpServletRequest req, HttpServletResponse rsp) throws RestException, IllegalAccessException, InstantiationException, InvocationTargetException, NoSuchMethodException, IOException {
        if (RestGlobalConfig.CHECK_HTTP_METHOD.value(Boolean.class)
                && !api.requestAnnotation.method().name().equals(req.getMethod())) {
            throw new RestException(HttpStatus.METHOD_NOT_ALLOWED.value(), String.format(
                    "method[%s] is not allowed for path[%s], expected method[%s]",
                    req.getMethod(), getDecodedUrl(req), api.requestAnnotation.method().name()));
        }

        handleApi(api, JSONObjectUtil.toObject(entity.getBody(), LinkedHashMap.class),
               api.requestAnnotation.isAction() ? api.actionName : api.requestAnnotation.parameterName(), entity, req, rsp);
    }

    private void writeResponse(ApiResponse response, RestResponseWrapper w, Message replyOrEvent) throws IllegalAccessException, NoSuchMethodException, InvocationTargetException {
        if (CoreGlobalProperty.MASK_SENSITIVE_INFO || maskSensitiveInfoClassNames.contains(replyOrEvent.getClass().getSimpleName())) {
            replyOrEvent = LogSafeGson.desensitize(replyOrEvent);
        }

        if (!w.annotation.allTo().equals("")) {
            response.put(w.annotation.allTo(),
                    PropertyUtils.getProperty(replyOrEvent, w.annotation.allTo()));
        } else {
            for (Map.Entry<String, String> e : w.responseMappingFields.entrySet()) {
                response.put(e.getKey(),
                        PropertyUtils.getProperty(replyOrEvent, e.getValue()));
            }
        }

        // TODO: fix hard code hack
        if (APIQueryReply.class.isAssignableFrom(w.apiResponseClass)) {
            Object total = PropertyUtils.getProperty(replyOrEvent, "total");
            if (total != null) {
                response.put("total", total);
            }
        }

        // the errors its inventories keep, in the caller's language as the reply's own error
        InventoryErrors.localize(response, i18nService, resolveLocale());

        if (requestInfo.get().headers.containsKey(RestConstants.HEADER_JSON_SCHEMA)
                // set schema anyway if it's a query API
                || APIQueryReply.class.isAssignableFrom(w.apiResponseClass)) {
            response.setSchema(new JsonSchemaBuilder(response).build());
        }
    }

    private String resolveLocale() {
        RequestInfo info = requestInfo.get();
        if (info == null) {
            return LocaleUtils.DEFAULT_LOCALE;
        }
        String acceptLanguage = info.headers.getFirst("Accept-Language");
        return LocaleUtils.resolveLocale(acceptLanguage, i18nService.getAvailableLocales());
    }

    private boolean isDetailsLocalizationRequested() {
        RequestInfo info = requestInfo.get();
        return info != null && StringUtils.isNotBlank(info.headers.getFirst("Accept-Language"));
    }

    private void sendReplyResponse(MessageReply reply, Api api, HttpServletResponse rsp, String apiId) throws IOException, IllegalAccessException, NoSuchMethodException, InvocationTargetException {
        ApiResponse response = new ApiResponse();

        if (!reply.isSuccess()) {
            response.setError(reply.getError());
            // use JSONObjectUtil (which disables HTML escaping) to keep the same
            // serialization behavior as before; CloudBusGson.httpGson escapes '\'' to
            // '\u0027' which breaks SDK-side string assertions (ZSTAC-71075 etc.)
            sendJsonObjectResponse(HttpStatus.SERVICE_UNAVAILABLE.value(), response, rsp, apiId);
            return;
        }

        // the api succeeded

        writeResponse(response, api.responseWrapper, reply);
        boolean maskLogBody = !LogSafeGson.getSensitiveFields(
                reply.getClass()).isEmpty();
        sendResponse(HttpStatus.OK.value(), response, rsp, null, maskLogBody);
    }

    private void sendMessage(APIMessage msg, Api api, HttpServletResponse rsp) throws IOException, IllegalAccessException, NoSuchMethodException, InvocationTargetException {
        if (msg instanceof APISyncCallMessage) {
            MessageReply reply = bus.call(msg);
            sendReplyResponse(reply, api, rsp, msg.getId());
        } else {
            RequestData d = new RequestData();
            d.apiMessage = msg;
            d.requestInfo = requestInfo.get();
            List<String> webHook = requestInfo.get().headers.get(RestConstants.HEADER_WEBHOOK);
            if (webHook != null && !webHook.isEmpty()) {
                d.webHook = webHook.get(0);
            }

            asyncStore.save(d);

            ApiResponse response = new ApiResponse();
            response.setLocation(buildAsyncJobLocation(msg.getId(), d.requestInfo.requestDestinationAddress, restf));
            response.setApiTimeout(timeoutMgr.getMessageTimeout(msg));

            String pluginId = FeaturePlugins.pluginIdOf(msg.getClass());
            if (pluginId != null) {
                beginPluginRequest(pluginId);
                pluginJobs.put(msg.getId(), pluginId);
            }
            bus.send(msg);

            sendResponse(HttpStatus.ACCEPTED.value(), response, rsp);
        }
    }

    static String buildAsyncJobLocation(String jobUuid, String requestDestinationAddress, RESTFacade restf) {
        String baseUrl = StringUtils.isBlank(requestDestinationAddress)
                ? restf.getBaseUrl()
                : restf.buildBaseUrl(requestDestinationAddress);
        UriComponentsBuilder ub = UriComponentsBuilder.fromHttpUrl(baseUrl);
        ub.path(RestConstants.API_VERSION);
        ub.path(RestConstants.ASYNC_JOB_PATH);
        ub.path("/" + jobUuid);
        return ub.build().toUriString();
    }

    @Override
    public boolean start() {
        build();
        populateExtensions();
        return true;
    }

    private void populateExtensions() {
        for (RestAuthenticationBackend bkd : pluginRgty.getExtensionList(RestAuthenticationBackend.class)) {
            RestAuthenticationBackend old = restAuthBackends.get(bkd.getAuthenticationType());
            if (old != null) {
                throw new CloudRuntimeException(String.format("duplicate RestAuthenticationBackend[%s, %s] for type[%s]",
                        bkd.getClass().getName(), old.getClass().getName(), bkd.getAuthenticationType()));
            }
            restAuthBackends.put(bkd.getAuthenticationType(), bkd);
        }

        extensions.addAll(pluginRgty.getExtensionList(RestAPIExtensionPoint.class));
    }

    private String substituteUrl(String url, Map<String, String> tokens) {
        Pattern pattern = Pattern.compile("\\{(.+?)\\}");
        Matcher matcher = pattern.matcher(url);
        StringBuffer buffer = new StringBuffer();
        while (matcher.find()) {
            String varName = matcher.group(1);
            Object replacement = tokens.get(varName);
            if (replacement == null) {
                throw new CloudRuntimeException(String.format("cannot find value for URL variable[%s]", varName));
            }

            matcher.appendReplacement(buffer, "");
            buffer.append(replacement.toString());
        }

        matcher.appendTail(buffer);
        return buffer.toString();
    }

    private List<String> getVarNamesFromUrl(String url) {
        Pattern pattern = Pattern.compile("\\{(.+?)\\}");
        Matcher matcher = pattern.matcher(url);

        List<String> urlVars = new ArrayList<>();
        while (matcher.find()) {
            urlVars.add(matcher.group(1));
        }

        return urlVars;
    }

    private String normalizePath(String p) {
        // normalize the path,
        // paths for example /backup-storage/{backupStorageUuid}/actions
        // and /backup-storage/{uuid}/actions are treated as equal,
        // and will be normalized to /backup-storage/{0}/actions

        List<String> varNames = getVarNamesFromUrl(p);
        if (varNames.isEmpty()) {
            return p;
        }

        Map<String, String> m = new HashMap<>();
        for (int i=0; i<varNames.size(); i++) {
            m.put(varNames.get(i), String.format("{%s}", i));
        }

        return substituteUrl(p, m);
    }

    private void collectRestRequestErrConfigApi(List<String> errorApiList, Class apiClass, RestRequest apiRestRequest){
        if (apiRestRequest.isAction() && !RESTConstant.DEFAULT_PARAMETER_NAME.equals(apiRestRequest.parameterName())) {
            errorApiList.add(String.format("[%s] RestRequest config error, Setting parameterName is not allowed when isAction set true", apiClass.getName()));
        } else if (apiRestRequest.isAction() && HttpMethod.PUT != apiRestRequest.method()) {
            errorApiList.add(String.format("[%s] RestRequest config error, method can only be set to HttpMethod.PUT when isAction set true", apiClass.getName()));
        }else if (!RESTConstant.DEFAULT_PARAMETER_NAME.equals(apiRestRequest.parameterName()) && (HttpMethod.PUT == apiRestRequest.method() || HttpMethod.DELETE == apiRestRequest.method())){
            errorApiList.add(String.format("[%s] RestRequest config error, method is not allowed to set to HttpMethod.PUT(HttpMethod.DELETE) when parameterName set a value", apiClass.getName()));
        }else if(HttpMethod.GET == apiRestRequest.method() && !RESTConstant.DEFAULT_PARAMETER_NAME.equals(apiRestRequest.parameterName())){
            errorApiList.add(String.format("[%s] RestRequest config error, Setting parameterName is not allowed when method set HttpMethod.GET", apiClass.getName()));
        }
    }

    private synchronized void registerApiClass(Class clz) {
        RestRequest at = (RestRequest) clz.getAnnotation(RestRequest.class);
        Api api = new Api(clz, at);
        RestResponseWrapper wrapper = new RestResponseWrapper(api.responseAnnotation, api.apiResponseClass);

        List<String> paths = new ArrayList<>();
        if (!"null".equals(api.path)) {
            paths.add(api.path);
        }
        paths.addAll(api.optionalPaths);

        for (String path : paths) {
            String normalizedPath = normalizePath(path);

            api = new Api(clz, at);
            api.path = path;
            api.responseWrapper = wrapper;

            if (LogSafeGson.needMaskLog(api.apiClass)) {
                sensitiveRestPaths.add(normalizedPath);
            }

            Object c = apis.get(normalizedPath);
            if (c == null) {
                apis.put(normalizedPath, api);
            } else {
                // a new list rather than a changed one, requests may be reading it
                List lst = new ArrayList();
                if (c instanceof Api) {
                    lst.add(c);
                } else {
                    lst.addAll((List) c);
                }
                lst.add(api);
                apis.put(normalizedPath, lst);
            }
        }

        responseAnnotationByClass.put(api.apiResponseClass, wrapper);
    }

    private synchronized void unregisterApiClass(Class clz) {
        for (Map.Entry<String, Object> e : new ArrayList<>(apis.entrySet())) {
            Object c = e.getValue();
            if (c instanceof Api) {
                if (((Api) c).apiClass == clz) {
                    apis.remove(e.getKey());
                    sensitiveRestPaths.remove(e.getKey());
                }
                continue;
            }

            List lst = new ArrayList((List) c);
            if (lst.removeIf(a -> ((Api) a).apiClass == clz)) {
                if (lst.isEmpty()) {
                    apis.remove(e.getKey());
                    sensitiveRestPaths.remove(e.getKey());
                } else {
                    apis.put(e.getKey(), lst.size() == 1 ? lst.get(0) : lst);
                }
            }
        }
        // a platform event the plugin's API reuses still answers the platform's APIs
        Class responseClass = ((RestRequest) clz.getAnnotation(RestRequest.class)).responseClass();
        if (responseClass.getClassLoader() == clz.getClassLoader()) {
            responseAnnotationByClass.remove(responseClass);
        }
    }

    @Override
    public void featurePluginLoaded(LoadedFeaturePlugin plugin) {
        plugin.getClasses().stream().filter(it -> it.isAnnotationPresent(RestRequest.class)).forEach(this::registerApiClass);
    }

    private void beginPluginRequest(String pluginId) {
        pluginRequests.computeIfAbsent(pluginId, k -> new AtomicInteger()).incrementAndGet();
    }

    private void endPluginRequest(String pluginId) {
        AtomicInteger n = pluginRequests.get(pluginId);
        if (n != null) {
            n.decrementAndGet();
        }
    }

    // new requests find no route any more; the routed ones still reach the plugin's API dispatch and services
    private void awaitPluginRequests(String pluginId) {
        long deadline = System.currentTimeMillis() + PLUGIN_REQUEST_DRAIN_MILLIS;
        AtomicInteger n = pluginRequests.get(pluginId);
        while (n != null && n.get() > 0 && System.currentTimeMillis() < deadline) {
            try {
                TimeUnit.MILLISECONDS.sleep(20);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                break;
            }
        }
        if (n != null && n.get() > 0) {
            logger.warn(String.format("%d requests to feature plugin %s are still in progress after %d ms, it is unloaded anyway",
                    n.get(), pluginId, PLUGIN_REQUEST_DRAIN_MILLIS));
        }
        pluginRequests.remove(pluginId);
        pluginJobs.values().removeIf(pluginId::equals);
    }

    @Override
    public void featurePluginUnloading(LoadedFeaturePlugin plugin) {
        plugin.getClasses().stream().filter(it -> it.isAnnotationPresent(RestRequest.class)).forEach(this::unregisterApiClass);
        awaitPluginRequests(plugin.getId());
        // the property descriptors of the plugin's replies and events, which refer to their classes
        PropertyUtils.clearDescriptors();
        asyncStore.forgetResultsOf(plugin.getClassLoader());
        RequestDataJSONObjectUtil.forgetTypes(plugin.getClassLoader());
    }

    @Override
    public void featurePluginDrained(LoadedFeaturePlugin plugin) {
        // after the drain no answer of the plugin is written any more, so none puts its classes back
        InventoryErrors.forget(plugin.getClassLoader());
    }

    private void build() {
        Reflections reflections = Platform.getReflections();
        Set<Class<?>> classes = reflections.getTypesAnnotatedWith(RestRequest.class).stream()
                .filter(it -> it.isAnnotationPresent(RestRequest.class)).collect(Collectors.toSet());

        List<String> errorApiList = new ArrayList();
        for (Class clz : classes) {
            RestRequest at = (RestRequest) clz.getAnnotation(RestRequest.class);
            collectRestRequestErrConfigApi(errorApiList, clz, at);
            registerApiClass(clz);
        }

        responseAnnotationByClass.put(APIEvent.class, new RestResponseWrapper(new RestResponse(){
            @Override
            public Class<? extends Annotation> annotationType() {
                return null;
            }

            @Override
            public String allTo() {
                return "";
            }

            @Override
            public String[] fieldsTo() {
                return new String[0];
            }

        }, APIEvent.class));

        if (errorApiList.size() > 0){
            logger.error(String.format("Error Api list : %s", errorApiList));
            throw new RuntimeException(String.format("Error Api list : %s", errorApiList));
        }

        // below codes are checking if there
        // are duplicated APIs
        for (Object o : apis.values()) {
            if (!(o instanceof List)) {
                continue;
            }

            List<Api> as = (List<Api>) o;
            List<Api> nonActions = as.stream().filter(a -> !a.requestAnnotation.isAction()).collect(Collectors.toList());

            Map<String, Api> set = new HashMap<>();
            for (Api a : nonActions) {
                Api old = set.get(a.toString());
                if (old != null) {
                    throw new CloudRuntimeException(String.format("duplicate rest API[%s, %s], they both have the same" +
                            " HTTP methods and paths, and both are not actions. %s", a.apiClass, old.apiClass, a.toString()));
                }

                set.put(a.toString(), a);
            }

            List<Api> actions = as.stream().filter(a -> a.requestAnnotation.isAction()).collect(Collectors.toList());
            set = new HashMap<>();
            for (Api a : actions) {
                Api old = set.get(a.actionName);
                if (old != null) {
                    throw new CloudRuntimeException(String.format("duplicate rest API[%s, %s], they are both actions with the" +
                            " same action name[%s]", a.apiClass, old.apiClass, a.actionName));
                }

                set.put(a.actionName, a);
            }
        }
    }

    @Override
    public boolean stop() {
        return true;
    }
}
