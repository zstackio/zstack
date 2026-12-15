package org.zstack.core.rest;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import org.apache.http.conn.ConnectionKeepAliveStrategy;
import org.apache.http.impl.client.DefaultConnectionKeepAliveStrategy;
import org.apache.http.impl.client.DefaultRedirectStrategy;
import org.apache.http.impl.client.HttpClients;
import org.apache.http.impl.nio.client.HttpAsyncClients;
import org.springframework.http.client.HttpComponentsAsyncClientHttpRequestFactory;
import org.springframework.web.client.AsyncRestTemplate;
import org.zstack.core.CoreGlobalProperty;
import org.zstack.core.Platform;
import org.zstack.header.rest.AllowLegacy;
import org.zstack.header.rest.AgentRequest;
import org.zstack.header.rest.RESTFacade;
import org.zstack.header.rest.TimeoutHttpComponentsClientHttpRequestFactory;
import org.zstack.header.rest.TimeoutRestTemplate;
import org.zstack.utils.BeanUtils;

import javax.servlet.http.HttpServletRequest;
import java.lang.reflect.Field;
import java.lang.reflect.Modifier;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.security.cert.X509Certificate;
import java.util.*;
import java.util.regex.Pattern;

/** Agent identities and policy are kept separate from the public REST client. */
public final class AgentTransport {
    private final Map<String, List<Pattern>> legacyPaths = new HashMap<>();
    private AgentTls tls;
    private TimeoutRestTemplate template;
    private AsyncRestTemplate asyncTemplate;
    private String pkiDirectory = "/etc/zstack/agent-pki";

    public static final class Endpoint {
        final URI address;
        final boolean legacy;
        Endpoint(URI address, boolean legacy) {
            this.address = address;
            this.legacy = legacy;
        }
    }

    public AgentTransport() {
        for (Field field : BeanUtils.reflections.getFieldsAnnotatedWith(AllowLegacy.class)) {
            if (field.getType() != String.class || !Modifier.isStatic(field.getModifiers())) {
                throw new IllegalArgumentException("@AllowLegacy requires a static String path: " + field);
            }
            AllowLegacy annotation = field.getAnnotation(AllowLegacy.class);
            try {
                field.setAccessible(true);
                String path = (String) field.get(null);
                String expression = Arrays.stream(path.split("/", -1))
                        .map(s -> s.equals(".*") || s.matches("\\{[A-Za-z][A-Za-z0-9_]*}") ? "[^/]+" : Pattern.quote(s))
                        .collect(java.util.stream.Collectors.joining("/"));
                for (String method : annotation.methods()) {
                    legacyPaths.computeIfAbsent(method.toUpperCase(Locale.ROOT),
                            key -> new ArrayList<>()).add(Pattern.compile(expression));
                }
            } catch (IllegalAccessException e) {
                throw new IllegalStateException("Cannot register legacy Agent path", e);
            }
        }
    }

    public synchronized void initialize() {
        if (tls != null) return;
        try {
            String directory = getPkiDirectory();
            AgentTls loaded = AgentTls.load(Paths.get(directory), AgentTls.MN_ROLE);
            final long keepAliveMs = CoreGlobalProperty.REST_FACADE_KEEPALIVE_TIME;
            ConnectionKeepAliveStrategy keepAliveStrategy = (response, context) ->
                    RESTFacadeImpl.cappedKeepAlive(DefaultConnectionKeepAliveStrategy.INSTANCE.getKeepAliveDuration(response, context), keepAliveMs);
            // Both clients use one MN identity, independent of the per-request HTTP context.
            TimeoutHttpComponentsClientHttpRequestFactory factory = new TimeoutHttpComponentsClientHttpRequestFactory();
            factory.setHttpClient(HttpClients.custom().setSSLSocketFactory(socketFactory(loaded))
                    .disableConnectionState().disableRedirectHandling().build());
            factory.setReadTimeout(CoreGlobalProperty.REST_FACADE_READ_TIMEOUT);
            factory.setConnectTimeout(CoreGlobalProperty.REST_FACADE_CONNECT_TIMEOUT);
            factory.setConnectionRequestTimeout(CoreGlobalProperty.REST_FACADE_CONNECT_TIMEOUT * 2);
            TimeoutRestTemplate synchronousTemplate = new TimeoutRestTemplate(factory);
            RESTFacade.setMessageConverter(synchronousTemplate.getMessageConverters());
            HttpComponentsAsyncClientHttpRequestFactory asynchronous = new HttpComponentsAsyncClientHttpRequestFactory(
                    HttpAsyncClients.custom().setSSLStrategy(sessionStrategy(loaded))
                            .setKeepAliveStrategy(keepAliveStrategy).disableConnectionState()
                            .setRedirectStrategy(new DefaultRedirectStrategy() {
                                @Override public boolean isRedirected(org.apache.http.HttpRequest request,
                                        org.apache.http.HttpResponse response, org.apache.http.protocol.HttpContext context) {
                                    return false;
                                }
                            })
                            .setMaxConnPerRoute(CoreGlobalProperty.REST_FACADE_MAX_PER_ROUTE)
                            .setMaxConnTotal(CoreGlobalProperty.REST_FACADE_MAX_TOTAL).build());
            asynchronous.setReadTimeout(CoreGlobalProperty.REST_FACADE_READ_TIMEOUT);
            asynchronous.setConnectTimeout(CoreGlobalProperty.REST_FACADE_CONNECT_TIMEOUT);
            asynchronous.setConnectionRequestTimeout(CoreGlobalProperty.REST_FACADE_CONNECT_TIMEOUT * 2);
            AsyncRestTemplate asynchronousTemplate = new AsyncRestTemplate(asynchronous);
            RESTFacade.setMessageConverter(asynchronousTemplate.getMessageConverters());
            template = synchronousTemplate;
            asyncTemplate = asynchronousTemplate;
            tls = loaded;
        } catch (Exception e) {
            throw new IllegalStateException("MN Agent mTLS configuration is unavailable", e);
        }
    }

    private static org.apache.http.conn.ssl.SSLConnectionSocketFactory socketFactory(AgentTls identity) {
        return new org.apache.http.conn.ssl.SSLConnectionSocketFactory(identity.getContext(), (host, session) -> true) {
            @Override public java.net.Socket connectSocket(int timeout, java.net.Socket socket, org.apache.http.HttpHost host,
                    java.net.InetSocketAddress remote, java.net.InetSocketAddress local, org.apache.http.protocol.HttpContext context)
                    throws java.io.IOException {
                java.net.Socket connected = super.connectSocket(timeout, socket, host, remote, local, context);
                if (socket instanceof javax.net.ssl.SSLSocket) {
                    verifySession(identity, ((javax.net.ssl.SSLSocket) connected).getSession());
                }
                return connected;
            }
            @Override public java.net.Socket createLayeredSocket(java.net.Socket socket, String host, int port,
                    org.apache.http.protocol.HttpContext context) throws java.io.IOException {
                java.net.Socket connected = super.createLayeredSocket(socket, host, port, context);
                verifySession(identity, ((javax.net.ssl.SSLSocket) connected).getSession());
                return connected;
            }
        };
    }

    private static org.apache.http.nio.conn.ssl.SSLIOSessionStrategy sessionStrategy(AgentTls identity) {
        return new org.apache.http.nio.conn.ssl.SSLIOSessionStrategy(identity.getContext(), (host, session) -> true) {
            @Override protected void verifySession(org.apache.http.HttpHost host,
                    org.apache.http.nio.reactor.IOSession session, javax.net.ssl.SSLSession ssl) throws javax.net.ssl.SSLException {
                super.verifySession(host, session, ssl);
                AgentTransport.verifySession(identity, ssl);
            }
        };
    }

    private static void verifySession(AgentTls identity, javax.net.ssl.SSLSession session) throws javax.net.ssl.SSLException {
        try {
            java.security.cert.Certificate[] peer = session.getPeerCertificates();
            X509Certificate[] certificates = Arrays.copyOf(peer, peer.length, X509Certificate[].class);
            identity.verifyPeer(certificates);
        } catch (java.security.cert.CertificateException e) {
            throw new javax.net.ssl.SSLException("Agent session identity is no longer valid", e);
        }
    }

    public Endpoint prepareEndpoint(AgentRequest request, String method) {
        if (request == null || CoreGlobalProperty.UNIT_TEST_ON) return null;
        URI address = URI.create(request.getUrl());
        boolean legacy = allowsLegacy(method, address.getPath());
        if (!legacy) address = URI.create(request.getSecureUrl());
        if (!legacy && !"https".equals(address.getScheme())) throw new SecurityException("Agent mTLS requires HTTPS");
        if (!legacy) initialize();
        return new Endpoint(address, legacy);
    }

    boolean allowsLegacy(String method, String path) {
        return legacyPaths.getOrDefault(method.toUpperCase(Locale.ROOT), Collections.emptyList())
                .stream().anyMatch(pattern -> pattern.matcher(path).matches());
    }

    public void verifyCallback(Endpoint endpoint, HttpServletRequest request) throws Exception {
        if (endpoint == null) return;
        if (!endpoint.legacy) initialize();
        verifyCallback(tls, endpoint, request);
    }

    static void verifyCallback(AgentTls identity, Endpoint endpoint, HttpServletRequest request) throws Exception {
        if (endpoint.legacy) {
            if (request.isSecure() || !java.net.InetAddress.getByName(endpoint.address.getHost())
                    .getHostAddress().equals(java.net.InetAddress.getByName(request.getRemoteAddr()).getHostAddress())) {
                throw new SecurityException("Legacy Agent callback does not match the selected task peer/mode");
            }
            return;
        }
        verifyMtlsCallback(identity, request);
    }

    private static void verifyMtlsCallback(AgentTls identity, HttpServletRequest request) throws Exception {
        if (!request.isSecure() || request.getLocalPort() != Platform.getAgentMtlsPort()) {
            throw new SecurityException("Agent callback requires the dedicated mTLS connector");
        }
        X509Certificate[] chain = (X509Certificate[]) request.getAttribute("javax.servlet.request.X509Certificate");
        if (chain == null || chain.length == 0) throw new SecurityException("Missing Agent client certificate");
        identity.verifyPeer(chain);
    }

    public TimeoutRestTemplate template() { initialize(); return template; }
    public AsyncRestTemplate asyncTemplate() { initialize(); return asyncTemplate; }
    public String getPkiDirectory() {
        try {
            Path profilePath = Paths.get(pkiDirectory, "services", "mn.json");
            JsonObject profile = new JsonParser().parse(new String(Files.readAllBytes(profilePath), StandardCharsets.UTF_8)).getAsJsonObject();
            return profile.has("pki_dir") ? profile.get("pki_dir").getAsString() : pkiDirectory;
        } catch (java.nio.file.NoSuchFileException e) {
            return pkiDirectory;
        } catch (java.io.IOException e) {
            throw new IllegalStateException("Cannot read MN Agent certificate directory", e);
        }
    }

    public String callback(String url) {
        initialize();
        URI address = URI.create(url);
        return org.springframework.web.util.UriComponentsBuilder.fromUri(address).scheme("https")
                .port(Platform.getAgentMtlsPort()).build().toUriString();
    }

    public void verifyMtlsCallback(HttpServletRequest request) throws Exception {
        initialize();
        verifyMtlsCallback(tls, request);
    }

}
