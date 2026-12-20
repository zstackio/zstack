package org.zstack.network.service.virtualrouter;

import org.junit.Before;
import org.junit.Test;
import org.zstack.core.componentloader.PluginRegistry;
import org.zstack.core.plugin.FeaturePluginHookCalls;
import org.zstack.core.thread.ThreadFacade;
import org.zstack.core.thread.ThreadFacadeImpl;
import org.zstack.header.core.workflow.Flow;
import org.zstack.header.core.workflow.FlowTrigger;
import org.zstack.header.errorcode.ErrorCode;
import org.zstack.header.plugin.sdk.RouterConnectHook;

import java.lang.reflect.Field;
import java.lang.reflect.Proxy;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Callable;

import static org.junit.Assert.assertEquals;

public class TestRouterConnectHookAdapter {
    private final List<RouterConnectHook> hooks = new ArrayList<>();
    private final RouterConnectHookAdapter adapter = new RouterConnectHookAdapter();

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
                        return (ThreadFacadeImpl.TimeoutTaskReceipt) () -> true;
                    }
                    return null;
                }));
    }

    private void set(String field, Object value) throws Exception {
        Field f = RouterConnectHookAdapter.class.getDeclaredField(field);
        f.setAccessible(true);
        f.set(adapter, value);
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

    @Test
    public void emptyHookListLeavesNativeOperationUnchanged() {
        List<String> outcomes = new ArrayList<>();
        run(adapter.virtualRouterPostReconnectFlow(), outcomes);
        assertEquals(Collections.singletonList("next"), outcomes);
    }
}
