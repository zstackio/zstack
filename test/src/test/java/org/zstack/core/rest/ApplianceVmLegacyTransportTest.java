package org.zstack.core.rest;

import org.junit.After;
import org.junit.Before;
import org.junit.Test;
import org.reflections.Reflections;
import org.reflections.scanners.Scanners;
import org.reflections.util.ClasspathHelper;
import org.reflections.util.ConfigurationBuilder;
import org.reflections.util.FilterBuilder;
import org.zstack.appliancevm.ApplianceVmConstant;
import org.zstack.core.CoreGlobalProperty;
import org.zstack.header.rest.AgentRequest;
import org.zstack.utils.BeanUtils;

import javax.servlet.http.HttpServletRequest;
import java.lang.reflect.Field;
import java.util.Arrays;

import static org.junit.Assert.*;
import static org.mockito.Mockito.*;

public class ApplianceVmLegacyTransportTest {
    private Reflections reflections;
    private boolean unitTest;
    private RESTFacadeImpl rest;
    private AgentTransport transport;

    @Before public void setUp() {
        reflections = BeanUtils.reflections;
        unitTest = CoreGlobalProperty.UNIT_TEST_ON;
        CoreGlobalProperty.UNIT_TEST_ON = false;
        BeanUtils.reflections = new Reflections(new ConfigurationBuilder()
                .setUrls(ClasspathHelper.forClass(ApplianceVmConstant.class))
                .setScanners(Scanners.FieldsAnnotated)
                .filterInputsBy(new FilterBuilder().includePackage("org.zstack.appliancevm")));
        rest = new RESTFacadeImpl();
        transport = rest.getAgentTransport();
    }

    @After public void restore() {
        BeanUtils.reflections = reflections;
        CoreGlobalProperty.UNIT_TEST_ON = unitTest;
    }

    @Test public void echoInitAndFirewallKeepHttpAndSelectedVm() throws Exception {
        for (String path : Arrays.asList(ApplianceVmConstant.ECHO_PATH, ApplianceVmConstant.INIT_PATH,
                ApplianceVmConstant.REFRESH_FIREWALL_PATH)) {
            AgentRequest request = rest.agentUrl("http://192.0.2.10:7759" + path);
            assertEquals("http://192.0.2.10:7759" + path, request.getUrl());
            AgentTransport.Endpoint endpoint = transport.prepareEndpoint(request, "POST");
            assertTrue(endpoint.legacy);
            HttpServletRequest callback = mock(HttpServletRequest.class);
            when(callback.getRemoteAddr()).thenReturn("192.0.2.10");
            AgentTransport.verifyCallback(null, endpoint, callback);
            when(callback.getRemoteAddr()).thenReturn("192.0.2.11");
            try {
                AgentTransport.verifyCallback(null, endpoint, callback);
                fail("Accepted a callback from another peer");
            } catch (SecurityException expected) { assertNotNull(expected); }
        }
    }

    @Test public void unannotatedPathUsesTls() throws Exception {
        Field tls = AgentTransport.class.getDeclaredField("tls");
        tls.setAccessible(true);
        tls.set(transport, mock(AgentTls.class));
        AgentRequest request = rest.agentUrl("http://192.0.2.10:7759/not-permitted");
        AgentTransport.Endpoint endpoint = transport.prepareEndpoint(request, "POST");
        assertFalse(endpoint.legacy);
        assertEquals("https", endpoint.address.getScheme());
        assertEquals(7759, endpoint.address.getPort());
    }

    @Test public void otherPathsKeepTlsEvenAtTheSameAddress() throws Exception {
        Field tls = AgentTransport.class.getDeclaredField("tls");
        tls.setAccessible(true);
        tls.set(transport, mock(AgentTls.class));
        for (String path : Arrays.asList("/host/ping", "/ceph/primarystorage/echo",
                "/ceph/backupstorage/echo", "/zstack/imagestore/echo")) {
            assertFalse(transport.prepareEndpoint(rest.agentUrl("http://192.0.2.10:7759" + path), "POST").legacy);
        }
    }

}
