package org.zstack.core.rest;

import org.junit.After;
import org.junit.Before;
import org.junit.Test;
import org.reflections.Reflections;
import org.reflections.scanners.Scanners;
import org.reflections.util.ClasspathHelper;
import org.reflections.util.ConfigurationBuilder;
import org.reflections.util.FilterBuilder;
import org.zstack.core.CoreGlobalProperty;
import org.zstack.header.rest.AllowLegacy;
import org.zstack.header.rest.AgentRequest;
import org.zstack.storage.ceph.CephAgentUrl;
import org.zstack.utils.BeanUtils;
import javax.servlet.http.HttpServletRequest;
import java.lang.reflect.Field;

import static org.junit.Assert.*;
import static org.mockito.Mockito.*;

public class AgentLegacyPolicyTest {
    private Reflections previousReflections;

    @Before public void scanTestRoutes() {
        previousReflections = BeanUtils.reflections;
        BeanUtils.reflections = new Reflections(new ConfigurationBuilder()
                .setUrls(ClasspathHelper.forClass(AgentLegacyPolicyTest.class))
                .setScanners(Scanners.FieldsAnnotated)
                .filterInputsBy(new FilterBuilder().includePackage("org.zstack.core.rest")));
    }

    @After public void restoreRouteScanner() {
        BeanUtils.reflections = previousReflections;
    }

    @AllowLegacy(methods = {"POST", "DELETE"})
    public static final String OVN_ROUTE = "/__legacy-policy-test__/ovn";

    @AllowLegacy(methods = {"GET"})
    public static final String NODE_ROUTE = "/__legacy-policy-test__/nodes/{node}/data";

    @AllowLegacy
    public static final String INSTANCE_ROUTE = "/baremetal_instance_agent/v2/.*/ping";

    @AllowLegacy
    public static final String ANNOTATED_ROUTE = "/__legacy-policy-test__/annotated";

    @Test public void reportUrlsUseExplicitHttpsOrLegacyHttp() throws Exception {
        RESTFacadeImpl rest = new RESTFacadeImpl();
        Field path = RESTFacadeImpl.class.getDeclaredField("path");
        path.setAccessible(true);
        path.set(rest, "zstack");
        Field port = RESTFacadeImpl.class.getDeclaredField("port");
        port.setAccessible(true);
        port.set(rest, 18080);
        Field host = RESTFacadeImpl.class.getDeclaredField("callbackHostName");
        host.setAccessible(true);
        host.set(rest, "default-mn.example.com");
        boolean previous = CoreGlobalProperty.UNIT_TEST_ON;
        String previousPort = System.clearProperty("RESTFacade.agentMtlsPort");
        try {
            for (boolean unitTest : new boolean[]{false, true}) {
                CoreGlobalProperty.UNIT_TEST_ON = unitTest;
                for (String[] address : new String[][]{
                        {"192.0.2.20", "192.0.2.20"},
                        {"2001:db8::20", "[2001:db8::20]"},
                        {"mn.example.com", "mn.example.com"}}) {
                    assertEquals("https://" + address[1] + ":9443/zstack/asyncrest/sendcommand",
                            rest.agentSendCommandUrl(address[0]));
                    assertEquals("https://default-mn.example.com:9443/zstack/asyncrest/sendcommand",
                            rest.agentSendCommandUrl());
                    assertEquals("http://" + address[1] + ":18080/zstack/asyncrest/sendcommand",
                            rest.buildSendCommandUrl(address[0]));
                }
            }
        } finally {
            CoreGlobalProperty.UNIT_TEST_ON = previous;
            if (previousPort != null) System.setProperty("RESTFacade.agentMtlsPort", previousPort);
        }
    }

    @Test public void sameHostKeepsRouteModesWithoutRegistration() throws Exception {
        RESTFacadeImpl rest = new RESTFacadeImpl();
        AgentTransport transport = rest.getAgentTransport();
        Field tls = AgentTransport.class.getDeclaredField("tls");
        tls.setAccessible(true);
        tls.set(transport, mock(AgentTls.class));
        boolean previous = CoreGlobalProperty.UNIT_TEST_ON;
        CoreGlobalProperty.UNIT_TEST_ON = false;
        try {
            AgentRequest request = rest.agentUrl("http://192.0.2.10/test");
            AgentTransport.Endpoint secure = transport.prepareEndpoint(request, "POST");
            assertFalse(secure.legacy);
            assertEquals("https", secure.address.getScheme());
            try {
                transport.prepareEndpoint(new AgentRequest("http://192.0.2.10/test"), "POST");
                fail("Plaintext Agent request accepted without a matching annotation");
            } catch (SecurityException expected) {
                assertTrue(expected.getMessage().contains("mTLS requires HTTPS"));
            }
            AgentTransport.Endpoint legacy = transport.prepareEndpoint(new AgentRequest("http://192.0.2.10" + OVN_ROUTE), "POST");
            assertTrue(legacy.legacy);
            assertEquals("http", legacy.address.getScheme());
        } finally {
            CoreGlobalProperty.UNIT_TEST_ON = previous;
        }
    }

    @Test public void agentAndCephUrlsPreserveIpv6PortPathAndQuery() {
        String url = "http://[2001:db8::20]:7761/agent/check?mode=full&limit=2";
        for (AgentRequest request : new AgentRequest[]{
                new RESTFacadeImpl().agentUrl(url), CephAgentUrl.secure(url)}) {
            assertEquals(url, request.getUrl());
            assertEquals("https://[2001:db8::20]:7761/agent/check?mode=full&limit=2", request.getSecureUrl());
        }
    }

    @Test public void endpointPreparationPreservesParsedUrl() throws Exception {
        AgentTransport transport = new AgentTransport();
        Field tls = AgentTransport.class.getDeclaredField("tls");
        tls.setAccessible(true);
        tls.set(transport, mock(AgentTls.class));
        boolean previous = CoreGlobalProperty.UNIT_TEST_ON;
        CoreGlobalProperty.UNIT_TEST_ON = false;
        try {
            for (AgentRequest request : new AgentRequest[]{
                    new AgentRequest("https:/echo"),
                    new AgentRequest("https://user@192.0.2.10/echo#fragment"),
                    new AgentRequest("https://192.0.2.10/echo")}) {
                AgentTransport.Endpoint endpoint = transport.prepareEndpoint(request, "POST");
                assertEquals(request.getUrl(), endpoint.address.toString());
                assertFalse(endpoint.legacy);
            }
            try {
                transport.prepareEndpoint(new AgentRequest("https://["), "POST");
                fail("Malformed URI accepted");
            } catch (IllegalArgumentException expected) {
                assertTrue(expected.getCause() instanceof java.net.URISyntaxException);
            }
        } finally {
            CoreGlobalProperty.UNIT_TEST_ON = previous;
        }
    }

    @Test public void existingInstancePathPatternRemainsOneSegment() {
        AgentTransport transport = new AgentTransport();
        assertTrue(transport.allowsLegacy("POST", "/baremetal_instance_agent/v2/instance-a/ping"));
        assertFalse(transport.allowsLegacy("GET", "/baremetal_instance_agent/v2/instance-a/ping"));
        assertFalse(transport.allowsLegacy("POST", "/baremetal_instance_agent/v2/a/extra/ping"));
    }

    @Test public void annotationAppliesOnlyToItsMethodAndPath() throws Exception {
        RESTFacadeImpl rest = new RESTFacadeImpl();
        AgentTransport transport = rest.getAgentTransport();
        Field tls = AgentTransport.class.getDeclaredField("tls");
        tls.setAccessible(true);
        tls.set(transport, mock(AgentTls.class));
        boolean previous = CoreGlobalProperty.UNIT_TEST_ON;
        CoreGlobalProperty.UNIT_TEST_ON = false;
        try {
            String original = "http://192.0.2.10:7070" + ANNOTATED_ROUTE;
            String secure = "https://192.0.2.10:7070" + ANNOTATED_ROUTE;
            AgentRequest request = rest.agentUrl(original);
            assertEquals(original, request.getUrl());
            assertEquals(secure, request.getSecureUrl());
            AgentTransport.Endpoint legacy = transport.prepareEndpoint(request, "POST");
            assertTrue(legacy.legacy);
            assertEquals(original, legacy.address.toString());
            AgentTransport.Endpoint mtls = transport.prepareEndpoint(request, "GET");
            assertFalse(mtls.legacy);
            assertEquals(secure, mtls.address.toString());
            HttpServletRequest callback = mock(HttpServletRequest.class);
            when(callback.getRemoteAddr()).thenReturn("192.0.2.10");
            AgentTransport.verifyCallback(null, legacy, callback);
            try {
                AgentTransport.verifyCallback(null, mtls, callback);
                fail("HTTP callback accepted for an unannotated request method");
            } catch (SecurityException expected) {
                assertTrue(expected.getMessage().contains("mTLS connector"));
            }
            assertTrue(transport.prepareEndpoint(rest.agentUrl(original), "POST").legacy);
            AgentTransport.Endpoint otherPath = transport.prepareEndpoint(
                    rest.agentUrl(original + "/other"), "POST");
            assertFalse(otherPath.legacy);
            assertEquals("https", otherPath.address.getScheme());
            assertEquals(7070, otherPath.address.getPort());
        } finally {
            CoreGlobalProperty.UNIT_TEST_ON = previous;
        }
    }

    @Test public void legacyPermissionRequiresTheExactMethodAndPath() {
        AgentTransport transport = new AgentTransport();
        assertTrue(transport.allowsLegacy("POST", OVN_ROUTE));
        assertTrue(transport.allowsLegacy("delete", OVN_ROUTE));
        assertFalse(transport.allowsLegacy("GET", OVN_ROUTE));
        assertFalse(transport.allowsLegacy("POST", OVN_ROUTE + "/anything"));
        assertFalse(transport.allowsLegacy("POST", "/prefix" + OVN_ROUTE));
        assertFalse(transport.allowsLegacy("POST", "/unknown"));
    }

    @Test public void dynamicLegacyRoutesOnlyMatchOneRequiredPathSegment() {
        AgentTransport transport = new AgentTransport();
        assertTrue(transport.allowsLegacy("GET", "/__legacy-policy-test__/nodes/node-a/data"));
        assertFalse(transport.allowsLegacy("POST", "/__legacy-policy-test__/nodes/node-a/data"));
        assertFalse(transport.allowsLegacy("GET", "/__legacy-policy-test__/nodes//data"));
        assertFalse(transport.allowsLegacy("GET", "/__legacy-policy-test__/nodes/node-a/extra/data"));
    }
}
