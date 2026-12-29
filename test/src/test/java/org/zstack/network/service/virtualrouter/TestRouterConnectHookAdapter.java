package org.zstack.network.service.virtualrouter;

import featureplugin.KeptStatics;
import org.junit.After;
import org.junit.Before;
import org.junit.ClassRule;
import org.junit.Test;
import org.zstack.appliancevm.ApplianceVmHaStatus;
import org.zstack.appliancevm.ApplianceVmStatus;
import org.zstack.core.cloudbus.ResourceDestinationMaker;
import org.zstack.core.componentloader.PluginRegistry;
import org.zstack.core.db.DatabaseFacade;
import org.zstack.core.plugin.FeaturePluginHookCalls;
import org.zstack.core.plugin.FeaturePlugins;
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
import org.zstack.network.service.virtualrouter.dns.VirtualRouterCentralizedDnsBackend;
import org.zstack.network.service.virtualrouter.lb.VirtualRouterLoadBalancerBackend;
import org.zstack.network.service.virtualrouter.vyos.VyosKeepalivedCommands;

import java.lang.reflect.Field;
import java.lang.reflect.Modifier;
import java.lang.reflect.Proxy;
import java.sql.Timestamp;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.concurrent.Callable;
import java.util.concurrent.TimeUnit;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertSame;

public class TestRouterConnectHookAdapter {
    @ClassRule
    public static final KeptStatics STATICS = new KeptStatics(FeaturePluginHookCalls.class, FeaturePlugins.class);

    private final List<RouterConnectHook> hooks = new ArrayList<>();
    private final RouterConnectHookAdapter adapter = new RouterConnectHookAdapter() {
        @Override
        boolean online(String uuid) {
            return connected; // no database
        }

        @Override
        long now() {
            return clock;
        }
    };
    private boolean connected = true;
    private String kind = "vpcvrouter";
    // the time of the adapter's own timers, and when each of them ends
    private long clock;
    private final Map<Runnable, Long> timers = new LinkedHashMap<>();

    // what ends the wait for the last call, and how long each call had
    private Runnable bound;
    private final List<Long> bounds = new ArrayList<>();
    // the time limits of the commands the hooks sent
    private final List<Long> commands = new ArrayList<>();
    // the plugins an alarm went out for
    private final List<String> alarms = new ArrayList<>();

    @Before
    public void setUp() throws Exception {
        adapter.deliveries = adapter.calls = new FeaturePluginHookCalls("RouterConnectHook") {
            @Override
            protected ErrorCode error(String fmt, Object... args) {
                return new ErrorCode("ORG_ZSTACK_PLUGIN_SDK_10002", "operation error",
                        String.format(fmt, args));
            }

            @Override
            protected void fire(String pluginId) {
                alarms.add(pluginId);
            }
        };
        set("pluginRgty", Proxy.newProxyInstance(getClass().getClassLoader(), new Class[]{PluginRegistry.class},
                (proxy, method, args) -> method.getName().equals("getExtensionList") ? hooks : null));
        set("thdf", Proxy.newProxyInstance(getClass().getClassLoader(), new Class[]{ThreadFacade.class},
                (proxy, method, args) -> {
                    if (method.getName().equals("syncSubmit") || method.getName().equals("submit")) {
                        return ((Callable<?>) args[0]).call();
                    }
                    if (method.getName().equals("submitTimeoutTask")) {
                        long delay = ((TimeUnit) args[1]).toNanos((Long) args[2]);
                        if (delay < TimeUnit.SECONDS.toNanos(10)) {
                            timers.put((Runnable) args[0], clock + delay);
                        } else {
                            bound = (Runnable) args[0];
                            bounds.add(TimeUnit.NANOSECONDS.toSeconds(delay));
                        }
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
        router.setApplianceVmType(kind);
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

    @Test
    public void aPluginReachesAnInstanceOnlyWhenItsPackageGoesThere() throws Exception {
        VirtualRouterVmVO router = router();
        RouterPluginDirectory directory = directory(router);
        set(directory, "deployment", new RouterPluginDeployment(null, null, null) {
            @Override
            boolean takes(String routerUuid, String pluginId) {
                assertEquals("only an instance is asked for", "SLB", router.getApplianceVmType());
                return "on-instances".equals(pluginId);
            }
        });
        status(router, VmInstanceState.Running, ApplianceVmStatus.Connected);
        assertEquals("192.0.2.1", directory.managementIp("router-1", "only-on-routers"));
        router.setApplianceVmType("SLB");
        assertEquals("192.0.2.1", directory.managementIp("router-1", "on-instances"));
        assertNull(directory.managementIp("router-1", "only-on-routers"));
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

    /** The hook of a plugin. With a list for its completion, its first poll does not end by itself. */
    public static class PluginHook implements RouterConnectHook {
        private final List<String> calls;
        private final List<Completion> hanging;

        public PluginHook(List<String> calls, List<Completion> hanging) {
            this.calls = calls;
            this.hanging = hanging;
        }

        @Override
        public void onConnected(RouterConnectContext context, Completion completion) {
            calls.add(context.scenario() + " " + context.hasPluginChannel());
            if (context.hasPluginChannel()) {
                context.post("lines", "{}");
            }
            completion.success();
        }

        @Override
        public void onPoll(RouterConnectContext context, Completion completion) {
            calls.add("poll");
            context.post("lines", "{}");
            if (hanging != null && hanging.isEmpty()) {
                hanging.add(completion);
                return;
            }
            completion.success();
        }

        @Override
        public void onConfigured(RouterConnectContext context, String part, Completion completion) {
            calls.add(context.routerUuid() + " " + part + " " + context.hasPluginChannel());
            completion.success();
        }
    }

    private final Map<String, ClassLoader> loaders = new HashMap<>();
    // what becomes of the next delivery: null for a good one, "none" when the router gets no plugins, or what is wrong
    private String delivery;

    @After
    public void tearDown() throws Exception {
        TestRouterPluginServices.loaded(Collections.emptyMap());
    }

    private RouterConnectHook hookOf(String plugin, List<String> calls, List<Completion> hanging) throws Exception {
        ClassLoader loader = new TestRouterPluginServices.PluginLoader(PluginHook.class);
        loaders.put(plugin, loader);
        TestRouterPluginServices.loaded(loaders);
        return (RouterConnectHook) loader.loadClass(PluginHook.class.getName()).getConstructor(List.class, List.class)
                .newInstance(calls, hanging);
    }

    private void deliverTo(String... plugins) throws Exception {
        set("deployment", new RouterPluginDeployment(null, null, null) {
            @Override
            RouterPluginChannel.Provider synchronize(String router) {
                boolean expired = "expired".equals(delivery);
                if ("none".equals(delivery)) {
                    return null;
                } else if ("late".equals(delivery)) {
                    bound.run();
                } else if (delivery != null && !expired) {
                    throw new IllegalStateException(delivery);
                }
                return new RouterPluginChannel.Provider() {
                    @Override
                    public RouterPluginChannel forInstalledPlugin(String r, String id) {
                        return expired || !includes(id) ? null
                                : new RouterPluginChannel(r, id, (path, body, logBody, timeout) -> {
                                    commands.add(timeout);
                                    return "{\"success\": true}";
                                });
                    }

                    @Override
                    public boolean includes(String id) {
                        return Arrays.asList(plugins).contains(id);
                    }
                };
            }

            @Override
            RouterPluginChannel.Provider poll(String router) {
                return synchronize(router);
            }
        });
    }

    // the routes, IPsec and the firewall rules of a connecting router wait for its plugins, nothing waits for a poll
    @Test
    public void aConnectingRouterWaitsTenSecondsForTheDeliveryAndForAHook() throws Exception {
        deliverTo("router-probe");
        hooks.add(hookOf("router-probe", new ArrayList<>(), null));
        run(adapter.vyosPostReconnectFlow(), new ArrayList<>());
        assertEquals(Arrays.asList(10L, 10L), bounds);
        assertEquals(Collections.singletonList(7000L), commands);
        ping("router-1");
        assertEquals(Arrays.asList(10L, 10L, 30L), bounds);
        assertEquals(Arrays.asList(7000L, 20000L), commands);
    }

    private void ping(String router) {
        PingVirtualRouterVmReply reply = new PingVirtualRouterVmReply(router);
        reply.setConnected(true);
        adapter.handleTracerReply(router, reply);
    }

    // While another plugin is being installed nothing can be delivered, and the plugins get the event without a channel.
    // The same happens when a delivery is not current any more at a hook's turn. A plugin that sends its data at the
    // event, and at a poll only what changed since, must get the event again.
    @Test
    public void anEventWithoutADeliveryIsRepeatedWithTheNextOne() throws Exception {
        deliverTo("router-probe");
        for (String failure : new String[]{"another operation is running", "late", "expired"}) {
            List<String> calls = new ArrayList<>();
            hooks.clear();
            hooks.add(hookOf("router-probe", calls, null));
            delivery = failure;
            run(adapter.vyosPostReconnectFlow(), new ArrayList<>());
            assertEquals(Collections.singletonList("RECONNECT false"), calls);
            delivery = "expired";
            ping("router-1");
            assertEquals(Collections.singletonList("RECONNECT false"), calls);
            delivery = null;
            ping("router-1");
            ping("router-1");
            assertEquals(Arrays.asList("RECONNECT false", "RECONNECT true", "poll"), calls);

            delivery = failure;
            run(adapter.vyosPostRebootFlow(), new ArrayList<>());
            delivery = null;
            run(adapter.vyosPostReconnectFlow(), new ArrayList<>());
            ping("router-1");
            assertEquals("a later event with a channel is enough",
                    Arrays.asList("REBOOT false", "RECONNECT true", "poll"), calls.subList(3, calls.size()));

            delivery = "none";
            run(adapter.vyosPostReconnectFlow(), new ArrayList<>());
            delivery = null;
            ping("router-1");
            assertEquals("no plugin missed the event of a router without plugins",
                    Arrays.asList("RECONNECT false", "poll"), calls.subList(6, calls.size()));
        }
    }

    @Test
    public void anInstanceOfALoadBalancerCallsOnlyThePluginsThatAreOnIt() throws Exception {
        List<String> on = new ArrayList<>(), elsewhere = new ArrayList<>(), outcomes = new ArrayList<>();
        hooks.add(hookOf("on-instances", on, null));
        hooks.add(hookOf("only-on-routers", elsewhere, null));
        deliverTo("on-instances");
        kind = "SLB";
        run(adapter.vyosPostCreateFlow(), outcomes);
        ping("router-1");
        for (String failure : new String[]{"another operation is running", "late", "none"}) {
            delivery = failure;
            run(adapter.vyosPostReconnectFlow(), outcomes);
            delivery = null;
            ping("router-1");
        }
        assertEquals(Collections.nCopies(4, "next"), outcomes);
        assertEquals("only with its part, and none after the last: the instance gets no plugins",
                Arrays.asList("CREATE true", "poll", "RECONNECT true", "RECONNECT true", "poll"), on);
        assertEquals(Collections.emptyList(), elsewhere);
    }

    // A hook that is past its bound for another router is not called for this one until it ends.
    @Test
    public void onlyThePluginThatMissedAnEventGetsItAgain() throws Exception {
        List<String> stuck = new ArrayList<>(), other = new ArrayList<>(), elsewhere = new ArrayList<>();
        List<Completion> hanging = new ArrayList<>();
        hooks.add(hookOf("stuck", stuck, hanging));
        hooks.add(hookOf("other", other, null));
        hooks.add(hookOf("not-on-routers", elsewhere, null));
        deliverTo("stuck", "other");
        ping("router-2");
        assertEquals(Collections.emptyList(), alarms);
        bound.run();
        assertEquals("no answer in time", Collections.singletonList("stuck"), alarms);
        delivery = "another operation is running";
        run(adapter.vyosPostReconnectFlow(), new ArrayList<>());
        delivery = null;
        ping("router-1");
        ping("router-1");
        assertEquals(Collections.singletonList("poll"), stuck);
        assertEquals(Arrays.asList("poll", "RECONNECT false", "RECONNECT true", "poll"), other);
        hanging.get(0).success();
        ping("router-1");
        ping("router-1");
        assertEquals(Arrays.asList("poll", "RECONNECT true", "poll"), stuck);
        assertEquals(Collections.singletonList("RECONNECT false"), elsewhere);

        List<String> upgraded = new ArrayList<>();
        hooks.set(1, hookOf("other", upgraded, null));
        ping("router-1");
        assertEquals("the event is over", Collections.singletonList("poll"), upgraded);
    }

    private void pass(long millis) {
        long end = clock + TimeUnit.MILLISECONDS.toNanos(millis);
        while (true) {
            Runnable next = timers.keySet().stream().filter(t -> timers.get(t) <= end).min(Comparator.comparing(timers::get)).orElse(null);
            if (next == null) {
                clock = end;
                return;
            }
            clock = timers.remove(next);
            next.run();
        }
    }

    private void command(String router, String path) {
        adapter.commandDone(router, path, Collections.singletonMap("success", true));
    }

    @Test
    public void aHookHearsOfAChangedPartWhenItHasBeenQuietForASecond() throws Exception {
        List<String> calls = new ArrayList<>(), elsewhere = new ArrayList<>();
        hooks.add(hookOf("router-probe", calls, null));
        hooks.add(hookOf("not-on-routers", elsewhere, null));
        deliverTo("router-probe");
        command("router-1", "/certificate/create");
        pass(700);
        command("router-1", "/lb/refresh");
        command("router-2", "/lb/refresh");
        pass(100);
        command("router-1", "/fw/apply/ruleSet/changes");
        pass(850);
        assertEquals("no second of quiet yet", Collections.emptyList(), calls);
        pass(100);
        Collections.sort(calls); // both at the same moment
        assertEquals(Arrays.asList("router-1 loadBalancer true", "router-2 loadBalancer true"), calls);
        pass(100);
        assertEquals(Collections.singletonList("router-1 firewall true"), calls.subList(2, calls.size()));
        pass(60_000);
        assertEquals(3, calls.size());
        assertEquals("a plugin that is not on the router", Collections.emptyList(), elsewhere);
        assertEquals("no timer is left", Collections.emptyMap(), timers);
    }

    @Test
    public void aStreamOfCommandsPutsTheCallOffForFiveSecondsAtMost() throws Exception {
        List<String> calls = new ArrayList<>();
        hooks.add(hookOf("router-probe", calls, null));
        deliverTo("router-probe");
        List<Integer> seen = new ArrayList<>();
        for (int i = 0; i < 24; i++) { // every half second for 12 seconds
            command("router-1", "/createeip");
            pass(500);
            seen.add(calls.size());
        }
        assertEquals("after 4.5, 5, 9.5, 10 and 12 s", Arrays.asList(0, 1, 1, 2, 2),
                Arrays.asList(seen.get(8), seen.get(9), seen.get(18), seen.get(20), seen.get(23)));
        pass(1000);
        assertEquals(Collections.nCopies(3, "router-1 eip true"), calls);
    }

    @Test
    public void anAnswerWithoutTheWordSuccessIsNoRefusal() throws Exception {
        List<String> calls = new ArrayList<>();
        hooks.add(hookOf("router-probe", calls, null));
        deliverTo("router-probe");
        // the answer of a router whose source NAT was switched off
        adapter.commandDone("router-1", "/setsnatservicestate", Collections.singletonMap("serviceStatus", "disable"));
        pass(1000);
        assertEquals(Collections.singletonList("router-1 snat true"), calls);
    }

    @Test
    public void onlyACommandThatChangedAConnectedRouterIsReported() throws Exception {
        List<String> calls = new ArrayList<>();
        hooks.add(hookOf("router-probe", calls, null));
        deliverTo("router-probe");
        adapter.commandDone("router-1", "/lb/refresh", Collections.singletonMap("success", false));
        command("router-1", "/fw/getConfig");
        command("router-1", "/vyos/getipseclog");
        command("router-1", "/a/command/of/a/later/version");
        assertEquals(Collections.emptyMap(), timers);

        connected = false; // a create, start, reboot or reconnect, which ends with onConnected
        command("router-1", "/vyos/syncipsecconnection");
        pass(3000);
        connected = true;
        pass(3000);
        assertEquals(Collections.emptyList(), calls);
        command("router-1", "/vyos/syncipsecconnection");
        run(adapter.vyosPostReconnectFlow(), new ArrayList<>());
        pass(3000);
        assertEquals(Collections.singletonList("RECONNECT true"), calls);
        assertEquals(Collections.emptyMap(), timers);

        hooks.clear();
        command("router-1", "/lb/refresh");
        assertEquals("no plugin asks for it", Collections.emptyMap(), timers);
    }

    @Test
    public void aPollAndTheCallForAPartNeverRunAtTheSameTimeForARouter() throws Exception {
        List<String> calls = new ArrayList<>();
        List<Completion> hanging = new ArrayList<>();
        hooks.add(hookOf("router-probe", calls, hanging));
        deliverTo("router-probe");
        command("router-1", "/lb/refresh");
        ping("router-1");
        pass(3000);
        assertEquals("the poll has not ended", Collections.singletonList("poll"), calls);
        hanging.get(0).success();
        pass(200);
        assertEquals(Arrays.asList("poll", "router-1 loadBalancer true"), calls);
    }

    // a plugin that asks for contract 1.8 may rely on it: onConnected comes before every other call
    @Test
    public void aHookThatMissedAnEventGetsItBeforeTheCallForAPart() throws Exception {
        List<String> calls = new ArrayList<>();
        hooks.add(hookOf("router-probe", calls, null));
        deliverTo("router-probe");
        delivery = "another operation is running";
        run(adapter.vyosPostReconnectFlow(), new ArrayList<>());
        delivery = null;
        command("router-1", "/lb/refresh");
        command("router-1", "/setdns");
        pass(1000);
        assertEquals(Arrays.asList("RECONNECT false", "RECONNECT true", "router-1 loadBalancer true"), calls);
    }

    // a command added later belongs into the table of RouterConnectHookAdapter, or here when it changes nothing
    @Test
    public void everyRouterCommandHasAPartOrIsKnownToChangeNothing() throws Exception {
        Set<String> without = new TreeSet<>(), known = new TreeSet<>(Arrays.asList("/echo", "/init", "/ping", "/type",
                "/configurentp", "/promtail/config", "/virtualrouter/createbootstrapiso", "/virtualrouter/deletebootstrapiso"));
        for (Class<?> commands : new Class<?>[]{VirtualRouterConstant.class, VirtualRouterLoadBalancerBackend.class,
                VirtualRouterCentralizedDnsBackend.class, VyosKeepalivedCommands.class}) {
            for (Field f : commands.getDeclaredFields()) {
                if (f.getType() == String.class && Modifier.isStatic(f.getModifiers())) {
                    f.setAccessible(true);
                    String path = (String) f.get(null);
                    if (path != null && path.startsWith("/") && RouterConnectHookAdapter.partOf(path) == null) {
                        without.add(path);
                    }
                }
            }
        }
        assertEquals(known, without);
        assertEquals("firewall", RouterConnectHookAdapter.partOf("/fw/create/rule"));
        assertEquals("ipsec", RouterConnectHookAdapter.partOf("/vyos/createipsecconnection"));
        assertEquals("route", RouterConnectHookAdapter.partOf("/syncroutes"));
    }

    @Test
    public void emptyHookListLeavesNativeOperationUnchanged() {
        List<String> outcomes = new ArrayList<>();
        run(adapter.virtualRouterPostReconnectFlow(), outcomes);
        assertEquals(Collections.singletonList("next"), outcomes);
    }
}
