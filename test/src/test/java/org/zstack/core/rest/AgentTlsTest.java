package org.zstack.core.rest;

import com.sun.net.httpserver.HttpServer;
import com.sun.net.httpserver.HttpsConfigurator;
import com.sun.net.httpserver.HttpsServer;
import org.apache.http.ssl.SSLContexts;
import org.bouncycastle.asn1.x509.KeyPurposeId;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;
import org.zstack.core.Platform;

import javax.net.ssl.HttpsURLConnection;
import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLHandshakeException;
import javax.net.ssl.SSLParameters;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.KeyStore;
import java.security.cert.X509Certificate;
import java.util.Arrays;
import java.util.Comparator;

import static org.junit.Assert.*;
import static org.mockito.Mockito.*;

public class AgentTlsTest {
    private Path root;
    private HttpsServer server;
    private HttpServer plaintext;

    @Before
    public void certificates() throws Exception {
        root = Files.createTempDirectory("agent-tls-test-");
        run("openssl", "req", "-x509", "-newkey", "rsa:2048", "-nodes",
                "-keyout", "ca.key", "-out", "ca.crt", "-days", "2", "-subj", "/CN=test-ca");
        identity("mn", "mn", "localhost");
        identity("host", "host", "localhost");
        identity("wrong-role", "mn", "localhost");
        identity("wrong-host", "host", "other.example");
        identity("no-san", "host", null);
    }

    private void identity(String name, String role, String hostname) throws Exception {
        Path dir = Files.createDirectory(root.resolve(name));
        run("openssl", "req", "-newkey", "rsa:2048", "-nodes",
                "-keyout", name + "/" + role + ".key", "-out", name + "/request.csr",
                "-subj", "/CN=" + name + "/OU=" + role);
        java.util.List<String> extensions = new java.util.ArrayList<>(Arrays.asList(
                "basicConstraints=CA:FALSE", "keyUsage=digitalSignature,keyEncipherment",
                "extendedKeyUsage=serverAuth,clientAuth"));
        if (hostname != null) extensions.add("subjectAltName=" +
                ("127.0.0.1".equals(hostname) ? "IP:" : "DNS:") + hostname);
        Files.write(dir.resolve("extensions"), extensions, StandardCharsets.UTF_8);
        run("openssl", "x509", "-req", "-in", name + "/request.csr",
                "-CA", "ca.crt", "-CAkey", "ca.key", "-CAcreateserial",
                "-days", "1", "-extfile", name + "/extensions", "-out", name + "/" + role + ".crt");
        Files.copy(root.resolve("ca.crt"), dir.resolve("ca.crt"));
    }

    private void run(String... command) throws Exception {
        Path output = root.resolve("openssl.log");
        Process process = new ProcessBuilder(command).directory(root.toFile())
                .redirectErrorStream(true).redirectOutput(ProcessBuilder.Redirect.appendTo(output.toFile())).start();
        int exit = process.waitFor();
        assertEquals(new String(Files.readAllBytes(output), StandardCharsets.UTF_8), 0, exit);
    }

    // Keep the peer trust anchor independent of the certificate it presents.
    private SSLContext caOnlyContext(String identity, String role, String trustedCa) throws Exception {
        String key = identity + "/" + role;
        run("openssl", "pkcs12", "-export", "-inkey", key + ".key", "-in", key + ".crt",
                "-out", key + ".p12", "-passout", "pass:test");
        KeyStore anchors = KeyStore.getInstance(KeyStore.getDefaultType());
        anchors.load(null, null);
        anchors.setCertificateEntry("ca", AgentTls.readCertificate(root.resolve(trustedCa)));
        char[] password = "test".toCharArray();
        return SSLContexts.custom().setKeyStoreType("PKCS12")
                .loadKeyMaterial(root.resolve(key + ".p12").toFile(), password, password)
                .loadTrustMaterial(anchors, null).build();
    }

    private String start(String identity, String role, String... protocols) throws Exception {
        return start(AgentTls.load(root.resolve(identity), role).getContext(), protocols);
    }

    private String start(SSLContext context, String... protocols) throws Exception {
        server = HttpsServer.create(new java.net.InetSocketAddress("localhost", 0), 0);
        server.setHttpsConfigurator(new HttpsConfigurator(context) {
            @Override
            public void configure(com.sun.net.httpserver.HttpsParameters parameters) {
                SSLParameters ssl = getSSLContext().getDefaultSSLParameters();
                if (protocols.length != 0) ssl.setProtocols(protocols);
                ssl.setNeedClientAuth(true);
                parameters.setSSLParameters(ssl);
            }
        });
        server.createContext("/test", exchange -> {
            exchange.getResponseHeaders().add("X-Test-TLS-Version",
                    ((com.sun.net.httpserver.HttpsExchange) exchange).getSSLSession().getProtocol());
            exchange.sendResponseHeaders(200, 2);
            exchange.getResponseBody().write("ok".getBytes(StandardCharsets.UTF_8));
            exchange.close();
        });
        server.start();
        return "https://localhost:" + server.getAddress().getPort() + "/test";
    }

    private int request(String url, String identity, String role) throws Exception {
        return request(url, AgentTls.load(root.resolve(identity), role).getContext());
    }

    private int request(String url, SSLContext context) throws Exception {
        HttpsURLConnection connection = (HttpsURLConnection) new java.net.URL(url).openConnection();
        connection.setSSLSocketFactory(context.getSocketFactory());
        connection.setHostnameVerifier((hostname, session) -> true);
        connection.setConnectTimeout(2000);
        connection.setReadTimeout(2000);
        try {
            return connection.getResponseCode();
        } finally {
            connection.disconnect();
        }
    }

    @Test
    public void trustedMnCanCallHost() throws Exception {
        assertEquals(200, request(start("host", "host"), "mn", "mn"));
    }

    @Test
    public void identitiesWithoutCommonNamesCanCommunicate() throws Exception {
        for (String role : Arrays.asList("mn", "host")) {
            run("openssl", "req", "-new", "-key", role + "/" + role + ".key",
                    "-out", role + "/request.csr", "-subj", "/OU=" + role);
            run("openssl", "x509", "-req", "-in", role + "/request.csr",
                    "-CA", "ca.crt", "-CAkey", "ca.key", "-CAcreateserial",
                    "-days", "1", "-extfile", role + "/extensions", "-out", role + "/" + role + ".crt");
        }
        assertEquals(200, request(start("host", "host"), "mn", "mn"));
    }

    @Test
    public void pooledClientsReuseAuthenticatedConnectionsAndRespectAsyncIdleCap() throws Exception {
        AgentTransport transport = new AgentTransport();
        java.lang.reflect.Field location = AgentTransport.class.getDeclaredField("pkiDirectory");
        location.setAccessible(true);
        location.set(transport, root.resolve("mn").toString());
        String url = start("host", "host").replace("/test", "/pooled");
        server.createContext("/pooled", exchange -> {
            exchange.getResponseHeaders().add("X-Test-Client-Port", String.valueOf(exchange.getRemoteAddress().getPort()));
            if (exchange.getRequestURI().getQuery() != null) {
                exchange.getResponseHeaders().add("Keep-Alive", "timeout=60");
            }
            exchange.sendResponseHeaders(200, 2);
            exchange.getResponseBody().write("ok".getBytes(StandardCharsets.UTF_8));
            exchange.close();
        });
        transport.initialize();
        try {
            assertEquals(5000, org.zstack.core.CoreGlobalProperty.REST_FACADE_KEEPALIVE_TIME);
            for (String target : Arrays.asList(url, url + "?long-keep-alive")) {
                String syncPort = transport.template().getForEntity(target, String.class).getHeaders().getFirst("X-Test-Client-Port");
                String asyncPort = transport.asyncTemplate().getForEntity(target, String.class)
                        .get(5, java.util.concurrent.TimeUnit.SECONDS).getHeaders().getFirst("X-Test-Client-Port");
                assertEquals(syncPort, transport.template().getForEntity(target, String.class).getHeaders().getFirst("X-Test-Client-Port"));
                assertEquals(asyncPort, transport.asyncTemplate().getForEntity(target, String.class)
                        .get(5, java.util.concurrent.TimeUnit.SECONDS).getHeaders().getFirst("X-Test-Client-Port"));
                java.util.List<org.springframework.util.concurrent.ListenableFuture<org.springframework.http.ResponseEntity<String>>> pending =
                        new java.util.ArrayList<>();
                for (int i = 0; i < 32; i++) pending.add(transport.asyncTemplate().getForEntity(target, String.class));
                java.util.Set<String> connections = new java.util.HashSet<>();
                for (org.springframework.util.concurrent.ListenableFuture<org.springframework.http.ResponseEntity<String>> response : pending) {
                    org.springframework.http.ResponseEntity<String> result = response.get(10, java.util.concurrent.TimeUnit.SECONDS);
                    assertEquals(200, result.getStatusCodeValue());
                    connections.add(result.getHeaders().getFirst("X-Test-Client-Port"));
                }
                assertTrue(connections.size() <= org.zstack.core.CoreGlobalProperty.REST_FACADE_MAX_PER_ROUTE);
                Thread.sleep(org.zstack.core.CoreGlobalProperty.REST_FACADE_KEEPALIVE_TIME + 200L);
                assertEquals(syncPort, transport.template().getForEntity(target, String.class).getHeaders().getFirst("X-Test-Client-Port"));
                assertFalse(connections.contains(transport.asyncTemplate().getForEntity(target, String.class)
                        .get(5, java.util.concurrent.TimeUnit.SECONDS).getHeaders().getFirst("X-Test-Client-Port")));
            }
            java.util.concurrent.atomic.AtomicInteger attempts = new java.util.concurrent.atomic.AtomicInteger();
            server.createContext("/retry", exchange -> {
                if (attempts.incrementAndGet() > 1) {
                    exchange.sendResponseHeaders(200, 2);
                    exchange.getResponseBody().write("ok".getBytes(StandardCharsets.UTF_8));
                }
                exchange.close();
            });
            assertEquals("ok", transport.template().getForEntity(url.replace("/pooled", "/retry"), String.class).getBody());
            assertEquals(2, attempts.get());
        } finally {
            ((org.springframework.http.client.HttpComponentsClientHttpRequestFactory)
                    transport.template().getRequestFactory()).destroy();
            ((org.springframework.http.client.HttpComponentsAsyncClientHttpRequestFactory)
                    transport.asyncTemplate().getAsyncRequestFactory()).destroy();
        }
    }

    @Test
    public void pooledClientsDoNotFollowRedirectsToPlaintext() throws Exception {
        AgentTransport transport = new AgentTransport();
        java.lang.reflect.Field location = AgentTransport.class.getDeclaredField("pkiDirectory");
        location.setAccessible(true);
        location.set(transport, root.resolve("mn").toString());
        String url = start("host", "host").replace("/test", "/redirect");
        plaintext = HttpServer.create(new java.net.InetSocketAddress("localhost", 0), 0);
        java.util.concurrent.atomic.AtomicInteger calls = new java.util.concurrent.atomic.AtomicInteger();
        plaintext.createContext("/", exchange -> {
            calls.incrementAndGet();
            exchange.sendResponseHeaders(200, 2);
            exchange.getResponseBody().write("ok".getBytes(StandardCharsets.UTF_8));
            exchange.close();
        });
        plaintext.start();
        server.createContext("/redirect", exchange -> {
            exchange.getResponseHeaders().add("Location", "http://localhost:" + plaintext.getAddress().getPort() + "/");
            exchange.sendResponseHeaders(Integer.parseInt(exchange.getRequestURI().getQuery()), 2);
            exchange.getResponseBody().write("ok".getBytes(StandardCharsets.UTF_8));
            exchange.close();
        });
        transport.initialize();
        try {
            for (int status : Arrays.asList(301, 302, 303, 307, 308)) {
                assertEquals(status, transport.template().getForEntity(url + "?" + status, String.class).getStatusCodeValue());
                assertEquals(status, transport.asyncTemplate().getForEntity(url + "?" + status, String.class)
                        .get(5, java.util.concurrent.TimeUnit.SECONDS).getStatusCodeValue());
            }
            assertEquals(0, calls.get());
        } finally {
            ((org.springframework.http.client.HttpComponentsClientHttpRequestFactory)
                    transport.template().getRequestFactory()).destroy();
            ((org.springframework.http.client.HttpComponentsAsyncClientHttpRequestFactory)
                    transport.asyncTemplate().getAsyncRequestFactory()).destroy();
        }
    }

    @Test
    public void identityChecksKeepRoleLeafAndUsageRequirementsWithoutCommonName() throws Exception {
        String serverAuth = KeyPurposeId.id_kp_serverAuth.getId();
        String clientAuth = KeyPurposeId.id_kp_clientAuth.getId();
        String[] bothUsages = {serverAuth, clientAuth};
        Object[][] cases = {
                {"OU=host", -1, bothUsages, null},
                {"CN=,OU=host", -1, bothUsages, null},
                {"CN=test", -1, bothUsages, "Agent certificate must contain exactly one OU role"},
                {"OU=host,OU=host", -1, bothUsages, "Agent certificate must contain exactly one OU role"},
                {"OU=mn", -1, bothUsages, "Agent certificate OU role must be host"},
                {"OU=host", 0, bothUsages, "Agent identity certificate must not be a CA"},
                {"OU=host", -1, null, "Agent certificate requires serverAuth and clientAuth usages"},
                {"OU=host", -1, new String[]{serverAuth}, "Agent certificate requires serverAuth and clientAuth usages"},
                {"OU=host", -1, new String[]{clientAuth}, "Agent certificate requires serverAuth and clientAuth usages"}
        };
        java.lang.reflect.Method check = AgentTls.class.getDeclaredMethod("checkIdentity", X509Certificate.class, String.class);
        check.setAccessible(true);
        for (Object[] test : cases) {
            X509Certificate certificate = mock(X509Certificate.class);
            when(certificate.getSubjectX500Principal()).thenReturn(new javax.security.auth.x500.X500Principal((String) test[0]));
            when(certificate.getBasicConstraints()).thenReturn((Integer) test[1]);
            when(certificate.getExtendedKeyUsage()).thenReturn(test[2] == null ? null : Arrays.asList((String[]) test[2]));
            try {
                check.invoke(null, certificate, AgentTls.HOST_ROLE);
                assertNull("Invalid identity accepted: " + test[0], test[3]);
            } catch (java.lang.reflect.InvocationTargetException error) {
                assertTrue(error.getCause() instanceof java.security.cert.CertificateException);
                assertNotNull("Valid identity rejected: " + test[0], test[3]);
                assertEquals(test[3], error.getCause().getMessage());
            }
            verify(certificate).checkValidity();
            verify(certificate, atMost(1)).getExtendedKeyUsage();
        }
    }

    @Test
    public void tlsNegotiatesTheHighestEnabledVersionAndStillSupportsTls12() throws Exception {
        AgentTransport transport = new AgentTransport();
        java.lang.reflect.Field location = AgentTransport.class.getDeclaredField("pkiDirectory");
        location.setAccessible(true);
        location.set(transport, root.resolve("mn").toString());
        String preferred = Arrays.asList(javax.net.ssl.SSLContext.getDefault()
                .getDefaultSSLParameters().getProtocols()).contains("TLSv1.3") ? "TLSv1.3" : "TLSv1.2";
        try {
            for (String expected : Arrays.asList("TLSv1.2", preferred)) {
                String url = start("host", AgentTls.HOST_ROLE,
                        "TLSv1.2".equals(expected) ? new String[]{"TLSv1.2"} : new String[0]);
                try {
                    for (org.springframework.http.ResponseEntity<String> response : Arrays.asList(
                            transport.template().getForEntity(url, String.class),
                            transport.asyncTemplate().getForEntity(url, String.class)
                                    .get(5, java.util.concurrent.TimeUnit.SECONDS))) {
                        assertEquals("ok", response.getBody());
                        assertEquals(expected, response.getHeaders().getFirst("X-Test-TLS-Version"));
                    }
                    System.out.println("Sync and async Agent mTLS negotiated " + expected);
                } finally {
                    server.stop(0);
                }
            }
        } finally {
            ((org.springframework.http.client.HttpComponentsClientHttpRequestFactory)
                    transport.template().getRequestFactory()).destroy();
            ((org.springframework.http.client.HttpComponentsAsyncClientHttpRequestFactory)
                    transport.asyncTemplate().getAsyncRequestFactory()).destroy();
        }
    }

    @Test
    public void apacheSocketPathsVerifyOnceIncludingResumedSessions() throws Exception {
        // This test compares TLS 1.2 session IDs; TLS 1.3 uses session tickets.
        java.net.URI address = java.net.URI.create(start("host", "host", "TLSv1.2"));
        java.lang.reflect.Method method = AgentTransport.class.getDeclaredMethod("socketFactory", AgentTls.class);
        method.setAccessible(true);
        for (String path : Arrays.asList("plain", "layered", "ssl")) {
            AgentTls identity = spy(AgentTls.load(root.resolve("mn"), "mn"));
            org.apache.http.conn.ssl.SSLConnectionSocketFactory factory =
                    (org.apache.http.conn.ssl.SSLConnectionSocketFactory) method.invoke(null, identity);
            byte[] session = apacheRequest(factory, identity, address, path);
            assertTrue(path + " has no resumable session ID", session.length > 0);
            verify(identity, times(1)).verifyPeer(any(X509Certificate[].class));
            clearInvocations(identity);
            assertArrayEquals(path + " did not resume its TLS session", session,
                    apacheRequest(factory, identity, address, path));
            verify(identity, times(1)).verifyPeer(any(X509Certificate[].class));
            clearInvocations(identity);
            doThrow(new java.security.cert.CertificateException("test session rejected"))
                    .when(identity).verifyPeer(any(X509Certificate[].class));
            try {
                apacheRequest(factory, identity, address, path);
                fail(path + " accepted a session after its identity check failed");
            } catch (javax.net.ssl.SSLException expected) {
                assertEquals("Agent session identity is no longer valid", expected.getMessage());
            }
            verify(identity, times(1)).verifyPeer(any(X509Certificate[].class));
        }
    }

    private byte[] apacheRequest(org.apache.http.conn.ssl.SSLConnectionSocketFactory factory,
                                 AgentTls identity, java.net.URI address, String path) throws Exception {
        java.net.InetSocketAddress remote = new java.net.InetSocketAddress(address.getHost(), address.getPort());
        try (java.net.Socket socket = "ssl".equals(path)
                ? identity.getContext().getSocketFactory().createSocket() : new java.net.Socket()) {
            socket.setSoTimeout(2000);
            if ("layered".equals(path)) socket.connect(remote, 2000);
            try (javax.net.ssl.SSLSocket connected = (javax.net.ssl.SSLSocket) ("layered".equals(path)
                    ? factory.createLayeredSocket(socket, address.getHost(), address.getPort(), null)
                    : factory.connectSocket(2000, socket, new org.apache.http.HttpHost(address.getHost(), address.getPort(), "https"),
                            remote, null, null))) {
                connected.getOutputStream().write("GET /test HTTP/1.1\r\nHost: localhost\r\n\r\n".getBytes(StandardCharsets.US_ASCII));
                java.io.BufferedReader response = new java.io.BufferedReader(new java.io.InputStreamReader(
                        connected.getInputStream(), StandardCharsets.US_ASCII));
                assertTrue(response.readLine().contains("200"));
                while (!response.readLine().isEmpty()) { }
                assertEquals('o', response.read());
                assertEquals('k', response.read());
                return connected.getSession().getId();
            }
        }
    }

    @Test
    public void directoryLookupDoesNotInitializeTlsBeforeManagementNodeReady() throws Exception {
        Path configuration = Files.createDirectory(root.resolve("configuration"));
        AgentTransport transport = new AgentTransport();
        java.lang.reflect.Field location = AgentTransport.class.getDeclaredField("pkiDirectory");
        location.setAccessible(true);
        location.set(transport, configuration.toString());
        assertEquals(configuration.toString(), transport.getPkiDirectory());
        Files.createDirectory(configuration.resolve("services"));
        Path profile = configuration.resolve("services/mn.json");
        Files.write(profile, ("{\"pki_dir\":\"" + root.resolve("unprepared") + "\"}").getBytes(StandardCharsets.UTF_8));
        assertEquals(root.resolve("unprepared").toString(), transport.getPkiDirectory());
        for (String name : Arrays.asList("tls", "template", "asyncTemplate")) {
            java.lang.reflect.Field field = AgentTransport.class.getDeclaredField(name);
            field.setAccessible(true);
            assertNull(name, field.get(transport));
        }

        Files.write(profile, ("{\"pki_dir\":\"" + root.resolve("mn") + "\"}").getBytes(StandardCharsets.UTF_8));
        RESTFacadeImpl rest = mock(RESTFacadeImpl.class);
        when(rest.getAgentTransport()).thenReturn(transport);
        AgentTransportInitializer initializer = new AgentTransportInitializer();
        java.lang.reflect.Field facade = AgentTransportInitializer.class.getDeclaredField("restf");
        facade.setAccessible(true);
        facade.set(initializer, rest);
        boolean unitTest = org.zstack.core.CoreGlobalProperty.UNIT_TEST_ON;
        try {
            org.zstack.core.CoreGlobalProperty.UNIT_TEST_ON = false;
            initializer.managementNodeReady();
            java.lang.reflect.Field tls = AgentTransport.class.getDeclaredField("tls");
            tls.setAccessible(true);
            assertNotNull(tls.get(transport));
            assertEquals(root.resolve("mn").toString(), transport.getPkiDirectory());
        } finally {
            org.zstack.core.CoreGlobalProperty.UNIT_TEST_ON = unitTest;
            ((org.springframework.http.client.HttpComponentsClientHttpRequestFactory)
                    transport.template().getRequestFactory()).destroy();
            ((org.springframework.http.client.HttpComponentsAsyncClientHttpRequestFactory)
                    transport.asyncTemplate().getAsyncRequestFactory()).destroy();
        }
    }

    @Test
    public void failedClientInitializationDoesNotPublishPartialState() throws Exception {
        Path directory = root.resolve("mn");
        Files.createDirectory(directory.resolve("services"));
        Files.write(directory.resolve("services/mn.json"), "{}".getBytes(StandardCharsets.UTF_8));
        AgentTransport transport = new AgentTransport();
        java.lang.reflect.Field location = AgentTransport.class.getDeclaredField("pkiDirectory");
        location.setAccessible(true);
        location.set(transport, directory.toString());
        int timeout = org.zstack.core.CoreGlobalProperty.REST_FACADE_READ_TIMEOUT;
        try {
            org.zstack.core.CoreGlobalProperty.REST_FACADE_READ_TIMEOUT = -2;
            try {
                transport.initialize();
                fail("Invalid client configuration accepted");
            } catch (IllegalStateException expected) {
                for (String name : Arrays.asList("tls", "template", "asyncTemplate")) {
                    java.lang.reflect.Field field = AgentTransport.class.getDeclaredField(name);
                    field.setAccessible(true);
                    assertNull(name, field.get(transport));
                }
            }
        } finally {
            org.zstack.core.CoreGlobalProperty.REST_FACADE_READ_TIMEOUT = timeout;
        }
        transport.initialize();
        assertNotNull(transport.template());
        assertNotNull(transport.asyncTemplate());
        ((org.springframework.http.client.HttpComponentsClientHttpRequestFactory)
                transport.template().getRequestFactory()).destroy();
        ((org.springframework.http.client.HttpComponentsAsyncClientHttpRequestFactory)
                transport.asyncTemplate().getAsyncRequestFactory()).destroy();
    }

    @Test
    public void callbackAndReportUseConfiguredMtlsPortForSendingAndAuthentication() throws Exception {
        Path directory = root.resolve("mn");
        Files.createDirectory(directory.resolve("services"));
        Files.write(directory.resolve("services/mn.json"), "{\"callback_port\":11443}".getBytes(StandardCharsets.UTF_8));
        RESTFacadeImpl rest = new RESTFacadeImpl();
        rest.setPath("zstack");
        rest.setPort(18080);
        AgentTransport transport = rest.getAgentTransport();
        java.lang.reflect.Field location = AgentTransport.class.getDeclaredField("pkiDirectory");
        location.setAccessible(true);
        location.set(transport, directory.toString());
        transport.initialize();
        String previous = System.clearProperty("RESTFacade.agentMtlsPort");
        try {
            assertEquals("https://192.0.2.10:9443/zstack/asyncrest/callback",
                    transport.callback("http://192.0.2.10:8080/zstack/asyncrest/callback"));
            X509Certificate[] host = {AgentTls.readCertificate(root.resolve("host/host.crt"))};
            transport.verifyMtlsCallback(servlet(true, 9443, "127.0.0.1", host));

            System.setProperty("RESTFacade.agentMtlsPort", "10443");
            assertEquals("https://[2001:db8::10]:10443/zstack/asyncrest/callback",
                    transport.callback(rest.buildCallbackUrl("2001:db8::10")));
            assertEquals("https://192.0.2.10:10443/zstack/asyncrest/sendcommand",
                    rest.agentSendCommandUrl("192.0.2.10"));
            assertEquals("http://192.0.2.10:18080/zstack/asyncrest/sendcommand",
                    rest.buildSendCommandUrl("192.0.2.10"));
            transport.verifyMtlsCallback(servlet(true, 10443, "127.0.0.1", host));
            try {
                transport.verifyMtlsCallback(servlet(true, 9443, "127.0.0.1", host));
                fail("Callback accepted on another connector");
            } catch (SecurityException expected) {
                assertTrue(expected.getMessage().contains("dedicated mTLS connector"));
            }
        } finally {
            if (previous == null) {
                System.clearProperty("RESTFacade.agentMtlsPort");
            } else {
                System.setProperty("RESTFacade.agentMtlsPort", previous);
            }
            ((org.springframework.http.client.HttpComponentsClientHttpRequestFactory)
                    transport.template().getRequestFactory()).destroy();
            ((org.springframework.http.client.HttpComponentsAsyncClientHttpRequestFactory)
                    transport.asyncTemplate().getAsyncRequestFactory()).destroy();
        }
    }

    @Test
    public void hostCannotImpersonateMn() throws Exception {
        String url = start("host", "host");
        assertEquals(200, request(url, caOnlyContext("mn", "mn", "ca.crt")));
        SSLContext host = caOnlyContext("host", "host", "ca.crt");
        try {
            request(url, host);
            fail("Host identity must not authorize management commands");
        } catch (IOException expected) {
            assertNotNull(expected);
        }
    }

    @Test
    public void clientRejectsWrongServerRole() throws Exception {
        String url = start(caOnlyContext("wrong-role", "mn", "ca.crt"));
        assertEquals(200, request(url, "host", "host"));
        try {
            request(url, "mn", "mn");
            fail("Unexpected MN peer accepted");
        } catch (IOException expected) {
            assertNotNull(expected);
        }
    }

    @Test
    public void hostIdentityDoesNotBindTheConnectionAddress() throws Exception {
        for (String name : Arrays.asList("wrong-host", "no-san")) {
            try {
                assertEquals(200, request(start(name, "host"), "mn", "mn"));
            } finally {
                server.stop(0);
            }
        }
    }

    @Test
    public void untrustedCaCannotSignAnAgent() throws Exception {
        run("openssl", "req", "-x509", "-newkey", "rsa:2048", "-nodes", "-keyout", "other.key",
                "-out", "other.crt", "-days", "2", "-subj", "/CN=other-ca");
        run("openssl", "x509", "-req", "-in", "host/request.csr", "-CA", "other.crt", "-CAkey", "other.key",
                "-CAcreateserial", "-days", "1", "-extfile", "host/extensions", "-out", "host/host.crt");
        String url = start(caOnlyContext("host", "host", "ca.crt"));
        assertEquals(200, request(url, caOnlyContext("mn", "mn", "other.crt")));
        assertThrows(SSLHandshakeException.class, () -> request(url, "mn", "mn"));
    }

    @Test
    public void expiredLeafCannotStartAgentTransport() throws Exception {
        Files.write(root.resolve("expired-index"), new byte[0]);
        Files.write(root.resolve("expired-serial"), "01\n".getBytes(StandardCharsets.US_ASCII));
        Files.write(root.resolve("expired.cnf"), Arrays.asList(
                "[ca]", "default_ca=signer", "[signer]", "database=expired-index", "serial=expired-serial",
                "new_certs_dir=.", "certificate=ca.crt", "private_key=ca.key", "default_md=sha256",
                "policy=identity", "[identity]", "commonName=supplied", "organizationalUnitName=supplied",
                "[leaf]", "basicConstraints=CA:FALSE", "keyUsage=digitalSignature,keyEncipherment",
                "extendedKeyUsage=serverAuth,clientAuth", "subjectAltName=DNS:localhost"), StandardCharsets.US_ASCII);
        run("openssl", "ca", "-batch", "-notext", "-config", "expired.cnf", "-extensions", "leaf",
                "-startdate", "20190101000000Z", "-enddate", "20200101000000Z", "-in", "host/request.csr", "-out", "host/host.crt");
        try {
            AgentTls.load(root.resolve("host"), "host");
            fail("Expired leaf accepted");
        } catch (java.security.cert.CertificateExpiredException expected) { assertNotNull(expected); }
    }

    @Test
    public void callbackRequiresSelectedPeerModeAndDedicatedConnector() throws Exception {
        int port = Platform.getAgentMtlsPort();
        int otherPort = port == 9443 ? 10443 : 9443;
        AgentTls identity = AgentTls.load(root.resolve("mn"), "mn");
        X509Certificate[] host = {AgentTls.readCertificate(root.resolve("host/host.crt"))};
        AgentTransport.Endpoint endpoint = new AgentTransport.Endpoint(java.net.URI.create("https://localhost:7070/host/ping"), false);
        AgentTransport.verifyCallback(identity, endpoint, servlet(true, port, "127.0.0.1", host));
        for (javax.servlet.http.HttpServletRequest request : Arrays.asList(
                servlet(false, 8080, "127.0.0.1", host), servlet(true, otherPort, "127.0.0.1", host),
                servlet(true, port, "127.0.0.1", null),
                servlet(true, port, "127.0.0.1", new X509Certificate[]{AgentTls.readCertificate(root.resolve("mn/mn.crt"))}))) {
            try {
                AgentTransport.verifyCallback(identity, endpoint, request);
                fail("Callback crossed its identity or mode boundary");
            } catch (SecurityException | java.security.cert.CertificateException expected) { assertNotNull(expected); }
        }
        AgentTransport.Endpoint other = new AgentTransport.Endpoint(java.net.URI.create("https://other.example:7070/host/ping"), false);
        AgentTransport.verifyCallback(identity, other, servlet(true, port, "127.0.0.1", host));
    }

    @Test
    public void legacyCallbackCannotCompleteAnMtlsTaskOrChangeItsSource() throws Exception {
        AgentTransport.Endpoint legacy = new AgentTransport.Endpoint(java.net.URI.create("http://127.0.0.1:7070/host/ping"), true);
        AgentTransport.verifyCallback(null, legacy, servlet(false, 8080, "127.0.0.1", null));
        for (javax.servlet.http.HttpServletRequest request : Arrays.asList(
                servlet(false, 8080, "127.0.0.2", null), servlet(true, 9443, "127.0.0.1", null))) {
            try {
                AgentTransport.verifyCallback(null, legacy, request);
                fail("Legacy callback changed its source or transport");
            } catch (SecurityException expected) { assertNotNull(expected); }
        }
    }

    private javax.servlet.http.HttpServletRequest servlet(boolean secure, int port, String remote, X509Certificate[] chain) {
        return (javax.servlet.http.HttpServletRequest) java.lang.reflect.Proxy.newProxyInstance(getClass().getClassLoader(),
                new Class[]{javax.servlet.http.HttpServletRequest.class}, (proxy, method, args) -> {
                    switch (method.getName()) {
                        case "isSecure": return secure;
                        case "getLocalPort": return port;
                        case "getRemoteAddr": return remote;
                        case "getAttribute": return "javax.servlet.request.X509Certificate".equals(args[0]) ? chain : null;
                        default: throw new UnsupportedOperationException(method.getName());
                    }
                });
    }

    @After
    public void cleanup() throws Exception {
        if (plaintext != null) plaintext.stop(0);
        if (server != null) server.stop(0);
        if (root != null) {
            try (java.util.stream.Stream<Path> paths = Files.walk(root)) {
                for (Path path : (Iterable<Path>) paths.sorted(Comparator.reverseOrder())::iterator) {
                    Files.delete(path);
                }
            }
        }
    }
}
