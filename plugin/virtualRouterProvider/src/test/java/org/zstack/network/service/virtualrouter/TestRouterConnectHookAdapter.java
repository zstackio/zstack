package org.zstack.network.service.virtualrouter;

import org.junit.Before;
import org.junit.Test;
import org.zstack.appliancevm.ApplianceVmHaStatus;
import org.zstack.appliancevm.ApplianceVmStatus;
import org.zstack.core.cloudbus.ResourceDestinationMaker;
import org.zstack.core.componentloader.PluginRegistry;
import org.zstack.core.db.DatabaseFacade;
import org.zstack.core.plugin.FeaturePluginHookCalls;
import org.zstack.core.plugin.RouterPluginSnapshot;
import org.zstack.core.thread.ThreadFacade;
import org.zstack.core.thread.ThreadFacadeImpl;
import org.zstack.header.core.Completion;
import org.zstack.header.core.workflow.Flow;
import org.zstack.header.core.workflow.FlowTrigger;
import org.zstack.header.errorcode.ErrorCode;
import org.zstack.header.plugin.sdk.RouterConnectContext;
import org.zstack.header.plugin.sdk.RouterConnectHook;
import org.zstack.header.vm.VmInstanceState;
import org.zstack.header.vm.VmNicVO;

import java.lang.reflect.Field;
import java.lang.reflect.Proxy;
import java.sql.Timestamp;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Callable;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertSame;

public class TestRouterConnectHookAdapter {
    private final List<RouterConnectHook> hooks = new ArrayList<>();
    private final RouterConnectHookAdapter adapter = new RouterConnectHookAdapter() {
        @Override
        boolean online(String uuid) {
            return true; // no database
        }
    };

    // what ends the wait for the last call
    private Runnable bound;

    @Before
    public void setUp() throws Exception {
        adapter.calls = new FeaturePluginHookCalls("RouterConnectHook") {
            @Override
            protected ErrorCode error(String fmt, Object... args) {
                return new ErrorCode("ORG_ZSTACK_PLUGIN_SDK_10002", "operation error",
                        String.format(fmt, args));
            }
        };
        set("pluginRgty", Proxy.newProxyInstance(getClass().getClassLoader(), new Class[]{PluginRegistry.class},
                (proxy, method, args) -> method.getName().equals("getExtensionList") ? hooks : null));
        set("thdf", Proxy.newProxyInstance(getClass().getClassLoader(), new Class[]{ThreadFacade.class},
                (proxy, method, args) -> {
                    if (method.getName().equals("syncSubmit")) {
                        return ((Callable<?>) args[0]).call();
                    }
                    if (method.getName().equals("submitTimeoutTask")) {
                        bound = (Runnable) args[0];
                        return (ThreadFacadeImpl.TimeoutTaskReceipt) () -> true;
                    }
                    return null;
                }));
    }

    private void set(String field, Object value) throws Exception {
        set(RouterConnectHookAdapter.class, adapter, field, value);
    }

    private static void set(Object target, String field, Object value) throws Exception {
        set(target.getClass(), target, field, value);
    }

    private static void set(Class<?> type, Object target, String field, Object value) throws Exception {
        Field f = type.getDeclaredField(field);
        f.setAccessible(true);
        f.set(target, value);
    }

    private FlowTrigger trigger(List<String> outcomes) {
        return new FlowTrigger() {
            @Override
            public void fail(ErrorCode errorCode) {
                outcomes.add("fail");
            }

            @Override
            public void next() {
                outcomes.add("next");
            }

            @Override
            public void setError(ErrorCode error) {
            }
        };
    }

    private void run(Flow flow, List<String> outcomes) {
        VirtualRouterVmInventory router = new VirtualRouterVmInventory();
        router.setUuid("router-1");
        Map<String, Object> data = new HashMap<>();
        data.put(VirtualRouterConstant.Param.VR.toString(), router);
        flow.run(trigger(outcomes), data);
    }

    @Test
    public void pluginFailureDoesNotFailNativeRouterOperationAndScenarioIsReported() {
        List<String> seen = new ArrayList<>();
        hooks.add((context, completion) -> {
            seen.add(context.routerUuid() + ":" + context.scenario());
            ErrorCode error = new ErrorCode();
            error.setDetails("plugin replay failed");
            completion.fail(error);
        });
        hooks.add((context, completion) -> {
            seen.add(context.routerUuid() + ":" + context.scenario());
            completion.success();
        });

        List<String> outcomes = new ArrayList<>();
        run(adapter.virtualRouterPostRebootFlow(), outcomes);

        assertEquals(Collections.singletonList("next"), outcomes);
        assertEquals(2, seen.size());
        assertEquals("router-1:REBOOT", seen.get(0));
        assertEquals("router-1:REBOOT", seen.get(1));
    }

    @Test
    public void lifecycleEntryPointsReportTheirScenarioOnce() {
        List<String> scenarios = new ArrayList<>();
        hooks.add((context, completion) -> {
            scenarios.add(context.scenario().name());
            completion.success();
        });
        List<String> outcomes = new ArrayList<>();
        run(adapter.virtualRouterPostCreateFlow(), outcomes);
        run(adapter.virtualRouterPostStartFlow(), outcomes);
        run(adapter.virtualRouterPostRebootFlow(), outcomes);
        run(adapter.virtualRouterPostReconnectFlow(), outcomes);

        assertEquals(java.util.Arrays.asList("CREATE", "START", "REBOOT", "RECONNECT"), scenarios);
        assertEquals(java.util.Arrays.asList("next", "next", "next", "next"), outcomes);
    }

    private static VirtualRouterVmVO router() {
        VirtualRouterVmVO router = new VirtualRouterVmVO();
        router.setUuid("router-1");
        router.setApplianceVmType("vpcvrouter");
        router.setManagementNetworkUuid("mgmt");
        router.setHaStatus(ApplianceVmHaStatus.NoHa);
        router.setInternalId(1L);
        VmNicVO nic = new VmNicVO();
        nic.setL3NetworkUuid("mgmt");
        nic.setIp("192.0.2.1");
        router.setVmNics(Collections.singleton(nic));
        return router;
    }

    private RouterPluginDirectory directory(VirtualRouterVmVO router) throws Exception {
        RouterPluginDirectory directory = new RouterPluginDirectory();
        set(directory, "dbf", Proxy.newProxyInstance(getClass().getClassLoader(), new Class[]{DatabaseFacade.class},
                (proxy, method, args) -> method.getName().equals("findByUuid") ? router : null));
        set(directory, "destMaker", Proxy.newProxyInstance(getClass().getClassLoader(), new Class[]{ResourceDestinationMaker.class},
                (proxy, method, args) -> method.getName().equals("isManagedByUs") ? (Object) true : "node-1"));
        set("directory", directory);
        return directory;
    }

    private static void status(VirtualRouterVmVO router, VmInstanceState state, ApplianceVmStatus status) {
        router.setState(state);
        router.setStatus(status);
        router.setLastOpDate(new Timestamp(router.getLastOpDate() == null ? 0 : router.getLastOpDate().getTime() + 1000));
    }

    // the database says Running and Connected only after the whole create, start, reboot or reconnect
    @Test
    public void pluginsReachARouterAtThePluginStepOfItsLifecycle() throws Exception {
        VirtualRouterVmVO router = router();
        RouterPluginDirectory directory = directory(router);
        List<String> seen = new ArrayList<>();
        hooks.add((context, completion) -> {
            seen.add(context.scenario() + " " + directory.managementIp(context.routerUuid()));
            completion.success();
        });

        status(router, VmInstanceState.Starting, ApplianceVmStatus.Connecting);
        run(adapter.vyosPostCreateFlow(), new ArrayList<>());
        run(adapter.vyosPostStartFlow(), new ArrayList<>());
        status(router, VmInstanceState.Rebooting, ApplianceVmStatus.Disconnected);
        run(adapter.vyosPostRebootFlow(), new ArrayList<>());
        status(router, VmInstanceState.Running, ApplianceVmStatus.Connecting);
        run(adapter.vyosPostReconnectFlow(), new ArrayList<>());
        assertEquals(java.util.Arrays.asList("CREATE 192.0.2.1", "START 192.0.2.1", "REBOOT 192.0.2.1", "RECONNECT 192.0.2.1"), seen);

        assertNull("the step is over and the router not connected yet", directory.managementIp("router-1"));
        assertNull(directory.apply("router-1"));
        status(router, VmInstanceState.Running, ApplianceVmStatus.Connected);
        assertEquals("192.0.2.1", directory.managementIp("router-1"));
    }

    // a poll sends the whole set again when the binding is a new one
    @Test
    public void theSetDeliveredAtThePluginStepStaysDeliveredWhenTheRouterIsConnected() throws Exception {
        VirtualRouterVmVO router = router();
        RouterPluginDirectory directory = directory(router);
        List<Object> bindings = new ArrayList<>();
        hooks.add((context, completion) -> {
            bindings.add(directory.apply(context.routerUuid()));
            completion.success();
        });
        status(router, VmInstanceState.Running, ApplianceVmStatus.Connecting);
        run(adapter.vyosPostReconnectFlow(), new ArrayList<>());
        status(router, VmInstanceState.Running, ApplianceVmStatus.Connected);
        assertNotNull(bindings.get(0));
        assertSame(bindings.get(0), directory.apply("router-1"));
    }

    @Test
    public void aFailedDeliveryAtThePluginStepDoesNotFailTheReconnect() throws Exception {
        VirtualRouterVmVO router = router();
        RouterPluginDirectory directory = directory(router);
        // no database: every step of the delivery throws
        set("deployment", new RouterPluginDeployment(new RouterPluginSnapshot(null, null, null, null, null), directory, uuid -> {}));
        List<String> scenarios = new ArrayList<>();
        hooks.add((context, completion) -> {
            scenarios.add(context.scenario() + " " + context.hasPluginChannel());
            completion.success();
        });
        status(router, VmInstanceState.Running, ApplianceVmStatus.Connecting);
        List<String> outcomes = new ArrayList<>();
        run(adapter.vyosPostReconnectFlow(), outcomes);
        assertEquals(Collections.singletonList("next"), outcomes);
        assertEquals(Collections.singletonList("RECONNECT false"), scenarios);
    }

    /** The hook of a plugin on the routers. */
    public static class PluginHook implements RouterConnectHook {
        private final List<String> calls;

        public PluginHook(List<String> calls) {
            this.calls = calls;
        }

        @Override
        public void onConnected(RouterConnectContext context, Completion completion) {
            calls.add(context.scenario() + " " + context.hasPluginChannel());
            completion.success();
        }

        @Override
        public void onPoll(RouterConnectContext context, Completion completion) {
            calls.add("poll");
            completion.success();
        }
    }

    private void ping() {
        PingVirtualRouterVmReply reply = new PingVirtualRouterVmReply("router-1");
        reply.setConnected(true);
        adapter.handleTracerReply("router-1", reply);
    }

    // While another plugin is being installed nothing can be delivered, and the plugins get the event without a channel.
    // A plugin that sends its data at the event, and at a poll only what changed since, must get the event again.
    @Test
    public void anEventWithoutADeliveryIsRepeatedWithTheNextOne() throws Exception {
        ClassLoader loader = new TestRouterPluginServices.PluginLoader(PluginHook.class);
        TestRouterPluginServices.loaded(Collections.singletonMap("router-probe", loader));
        try {
            for (String failure : new String[]{"another operation is running", "late"}) {
                List<String> calls = new ArrayList<>();
                hooks.clear();
                hooks.add((RouterConnectHook) loader.loadClass(PluginHook.class.getName()).getConstructor(List.class).newInstance(calls));
                String[] state = {failure};
                set("deployment", new RouterPluginDeployment(null, null, null) {
                    @Override
                    RouterPluginChannel.Provider synchronize(String router) {
                        if ("late".equals(state[0])) {
                            bound.run();
                        } else if (state[0] != null) {
                            throw new IllegalStateException(state[0]);
                        }
                        return (r, id) -> new RouterPluginChannel(r, id, (path, body, logBody, timeout) -> "{}");
                    }

                    @Override
                    RouterPluginChannel.Provider poll(String router) {
                        return synchronize(router);
                    }
                });
                run(adapter.vyosPostReconnectFlow(), new ArrayList<>());
                assertEquals(Collections.singletonList("RECONNECT false"), calls);
                state[0] = null;
                ping();
                ping();
                assertEquals(java.util.Arrays.asList("RECONNECT false", "RECONNECT true", "poll"), calls);

                state[0] = failure;
                run(adapter.vyosPostRebootFlow(), new ArrayList<>());
                state[0] = null;
                run(adapter.vyosPostReconnectFlow(), new ArrayList<>());
                ping();
                assertEquals("a later event with a channel is enough",
                        java.util.Arrays.asList("REBOOT false", "RECONNECT true", "poll"), calls.subList(3, calls.size()));
            }
        } finally {
            TestRouterPluginServices.loaded(Collections.emptyMap());
        }
    }

    @Test
    public void emptyHookListLeavesNativeOperationUnchanged() {
        List<String> outcomes = new ArrayList<>();
        run(adapter.virtualRouterPostReconnectFlow(), outcomes);
        assertEquals(Collections.singletonList("next"), outcomes);
    }
}
