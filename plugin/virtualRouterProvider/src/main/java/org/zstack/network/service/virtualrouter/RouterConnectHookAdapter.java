package org.zstack.network.service.virtualrouter;

import org.springframework.beans.factory.annotation.Autowired;
import org.zstack.core.asyncbatch.While;
import org.zstack.appliancevm.ApplianceVmConstant;
import org.zstack.appliancevm.ApplianceVmStatus;
import org.zstack.core.cloudbus.CloudBus;
import org.zstack.core.cloudbus.EventSubscriberReceipt;
import org.zstack.core.db.Q;
import org.zstack.header.Component;
import org.zstack.header.core.external.plugin.APIChangeFeaturePluginStateEvent;
import org.zstack.header.core.external.plugin.APIInstallFeaturePluginEvent;
import org.zstack.header.core.external.plugin.APIUninstallFeaturePluginEvent;
import org.zstack.header.message.APIEvent;
import org.zstack.core.thread.SyncTask;
import org.zstack.header.vm.VmInstanceState;
import org.zstack.header.message.MessageReply;
import org.zstack.core.componentloader.PluginRegistry;
import org.zstack.core.plugin.FeaturePluginAgentExtensionPoint;
import org.zstack.core.plugin.FeaturePluginHookCalls;
import org.zstack.core.plugin.FeaturePlugins;
import org.zstack.core.thread.ThreadFacade;
import org.zstack.header.core.Completion;
import org.zstack.header.core.WhileDoneCompletion;
import org.zstack.header.core.workflow.Flow;
import org.zstack.header.core.workflow.FlowTrigger;
import org.zstack.header.core.workflow.NoRollbackFlow;
import org.zstack.header.errorcode.ErrorCode;
import org.zstack.header.errorcode.ErrorCodeList;
import org.zstack.header.plugin.sdk.RouterConnectContext;
import org.zstack.header.plugin.sdk.RouterConnectHook;
import org.zstack.network.service.virtualrouter.vyos.VyosPostCreateFlowExtensionPoint;
import org.zstack.network.service.virtualrouter.vyos.VyosPostReconnectFlowExtensionPoint;
import org.zstack.network.service.virtualrouter.vyos.VyosPostRebootFlowExtensionPoint;
import org.zstack.network.service.virtualrouter.vyos.VyosPostStartFlowExtensionPoint;
import org.zstack.utils.Utils;
import org.zstack.utils.logging.CLogger;

import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.Comparator;
import java.util.List;
import java.util.HashMap;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import java.util.function.BooleanSupplier;

public class RouterConnectHookAdapter implements VirtualRouterPostCreateFlowExtensionPoint,
        VirtualRouterPostStartFlowExtensionPoint, VirtualRouterPostRebootFlowExtensionPoint,
        VirtualRouterPostReconnectFlowExtensionPoint, VyosPostCreateFlowExtensionPoint,
        VyosPostStartFlowExtensionPoint, VyosPostRebootFlowExtensionPoint,
        VyosPostReconnectFlowExtensionPoint, VirtualRouterTrackerExtensionPoint, Component, FeaturePluginAgentExtensionPoint {
    private static final CLogger logger = Utils.getLogger(RouterConnectHookAdapter.class);

    public static final long HOOK_BOUND_SECONDS = 30;
    // for the delivery and for a hook while the router connects: its routes, IPsec and firewall rules wait for them
    static final long CONNECT_BOUND_SECONDS = 10;
    private long boundSeconds = HOOK_BOUND_SECONDS;

    @Autowired
    private PluginRegistry pluginRgty;
    @Autowired
    private ThreadFacade thdf;

    @Autowired(required = false)
    private RouterPluginDeployment deployment;
    @Autowired(required = false)
    private RouterPluginDirectory directory;

    FeaturePluginHookCalls calls = new FeaturePluginHookCalls("RouterConnectHook", FeaturePluginHookCalls.CONCURRENT_CALLS);
    // one that hangs concerns its router only
    FeaturePluginHookCalls deliveries = new FeaturePluginHookCalls("RouterConnectHook");

    // package-private: the tests shorten the bound
    void setBoundSeconds(long boundSeconds) {
        this.boundSeconds = boundSeconds;
    }

    private static String pluginIdOf(Object hook) {
        String id = FeaturePlugins.pluginIdOf(hook.getClass());
        return id == null ? hook.getClass().getSimpleName() : id;
    }

    private static String keyOf(Object hook) {
        return String.format("%s-%s-%s", pluginIdOf(hook), hook.getClass().getName(),
                Integer.toHexString(System.identityHashCode(hook)));
    }

    private RouterConnectContext contextFor(RouterPluginChannel.Provider channels, RouterConnectHook hook, String routerUuid,
                                            RouterConnectContext.Scenario scenario, long bound) {
        String id = FeaturePlugins.pluginIdOf(hook.getClass());
        if (channels == null || id == null) {
            return new RouterConnectContext(routerUuid, scenario);
        }
        RouterPluginChannel installed = channels.forInstalledPlugin(routerUuid, id);
        if (installed == null) {
            return new RouterConnectContext(routerUuid, scenario);
        }
        // a command from a hook ends within the hook's own bound, with a third of it left for the answer
        RouterPluginChannel channel = installed.withTimeout(TimeUnit.SECONDS.toMillis(bound - bound / 3));
        return new RouterConnectContext(routerUuid, scenario, (operation, json) -> {
            if (!id.equals(FeaturePlugins.pluginIdOf(hook.getClass()))
                    || channels.forInstalledPlugin(routerUuid, id) == null) {
                throw new IllegalStateException("Router plugin binding expired");
            }
            return channel.apply(operation, json);
        });
    }

    @Autowired
    private CloudBus bus;
    private volatile EventSubscriberReceipt subscription;
    private volatile boolean stopped;
    @Override
    public void agentPartsChanged() {
        // Host archive changes are independent. Router updates use the completed API events and pings.
    }

    @Override
    public Map<String, List<Map<String, String>>> deployingRouters(
            Map<String, Map<String, Map<String, Map<String, String>>>> problemsByNode) {
        return deployment == null ? java.util.Collections.emptyMap() : deployment.deployingRouters(problemsByNode);
    }

    @Override
    public List<Map<String, String>> routersNotRunning(String pluginId, Collection<String> routerUuids,
            Map<String, Map<String, Map<String, Map<String, String>>>> problemsByNode) {
        return deployment == null ? null : deployment.notRunning(pluginId, routerUuids, problemsByNode);
    }

    @Override
    public Map<String, Map<String, Map<String, String>>> routerProblems() {
        return deployment == null ? java.util.Collections.emptyMap() : deployment.routerProblems();
    }

    /** A create, start, reboot or reconnect of a router, and the hooks that got it with a channel. */
    private static class Event {
        final RouterConnectContext.Scenario scenario;
        final Set<String> reached = ConcurrentHashMap.newKeySet();

        Event(RouterConnectContext.Scenario scenario) {
            this.scenario = scenario;
        }
    }

    // The last event of a router as long as a hook misses it: the delivery failed, took too long or was not current any
    // more at the hook's turn, or an earlier call of the hook had not finished. That hook gets it again at a later poll.
    private final Map<String, Event> undelivered = new ConcurrentHashMap<>();

    /** One call of a hook: for a changed part of the router, or with null for a poll or an event. */
    private static class Call {
        final RouterConnectHook hook;
        final String part;

        Call(RouterConnectHook hook, String part) {
            this.hook = hook;
            this.part = part;
        }
    }

    // The part of a router each native command changes, as RouterConnectHook.onConfigured names it.
    private static final Map<String, String> PARTS = new HashMap<>();

    private static void part(String name, String... paths) {
        for (String path : paths) {
            PARTS.put(path, name);
        }
    }

    static {
        part("loadBalancer", "/lb/refresh", "/lb/delete", "/lb/log/level", "/certificate/create", "/certificate/delete",
                "/certificates/create");
        part("firewall", "/configurenicdefaultaction");
        part("nic", "/configurenic", "/removenic");
        part("snat", "/setsnat", "/syncsnat", "/removesnat", "/setsnatservicestate", "/snat/log/config");
        part("eip", "/createeip", "/removeeip", "/synceip");
        part("portForwarding", "/createportforwarding", "/revokeportforwarding", "/syncportforwarding");
        part("vip", "/createvip", "/removevip", "/setvipqos", "/deletevipqos", "/deletevipallqos", "/flushvipqos");
        part("dns", "/setdns", "/removedns", "/setvpcdns", "/dns/forward/set", "/dns/forward/remove");
        part("dhcp", "/adddhcp", "/removedhcp", "/refreshDhcpServer", "/startDhcpServer", "/stopDhcpServer");
        part("route", "/syncroutes", "/changeDefaultNic", "/policyroute/sync", "/zsn/dr");
        part("ospf", "/routerprotocol/ospf/refresh");
        part("multicast", "/pimd/enable", "/pimd/disable");
        part("ha", "/enableVyosha", "/syncVpcRouterHa", "/restartKeepalived", "/keepalived/demote");
        part("flowMeter", "/flowmeter/refresh");
    }

    /** Null for a command that only reads or sets up a service of the platform. */
    static String partOf(String path) {
        if (path.startsWith("/fw/")) {
            return "/fw/getConfig".equals(path) ? null : "firewall";
        }
        if (path.startsWith("/vyos/") && path.contains("ipsec")) {
            return "/vyos/getipseclog".equals(path) ? null : "ipsec";
        }
        return PARTS.get(path);
    }

    // Several commands for a part make one call: a second after the last one, at the latest five after the first.
    private static final long QUIET = TimeUnit.SECONDS.toNanos(1);
    private static final long LONGEST = TimeUnit.SECONDS.toNanos(5);
    private static final long BUSY = TimeUnit.MILLISECONDS.toNanos(200);
    // Guarded by pending: router uuid to changed part to the times of its first and last command. A router is in it as
    // long as a timer runs for it.
    private final Map<String, Map<String, long[]>> configured = new HashMap<>();

    private static final int MAX_PENDING = 128;
    private final Map<String, Long> pending = new HashMap<>();
    // Guarded by pending. Keep a cursor, not an unbounded backlog of router ids.
    private boolean inventoryQueued;
    private boolean refreshRequested;
    private String afterUuid;

    @Override
    public boolean start() {
        stopped = false;
        if (deployment != null && subscription == null) {
            subscription = bus.subscribeEvent(event -> {
                if ((event instanceof APIInstallFeaturePluginEvent || event instanceof APIUninstallFeaturePluginEvent
                        || event instanceof APIChangeFeaturePluginStateEvent)
                        && ((APIEvent) event).isSuccess()) {
                    synchronized (pending) {
                        refreshRequested = true;
                    }
                    scheduleInventory();
                }
                return false;
            }, new APIEvent());
        }
        return true;
    }

    @Override
    public boolean stop() {
        stopped = true;
        EventSubscriberReceipt previous = subscription;
        synchronized (pending) {
            subscription = null;
            inventoryQueued = false;
            refreshRequested = false;
            afterUuid = null;
        }
        if (previous != null) {
            previous.unsubscribeAll();
        }
        return true;
    }

    List<String> connectedRouters(String after, int limit) {
        Q query = Q.New(VirtualRouterVmVO.class)
                .select(VirtualRouterVmVO_.uuid)
                .eq(VirtualRouterVmVO_.state, VmInstanceState.Running)
                .eq(VirtualRouterVmVO_.status, ApplianceVmStatus.Connected);
        if (after != null) {
            query.gt(VirtualRouterVmVO_.uuid, after);
        }
        return query.orderByAsc(VirtualRouterVmVO_.uuid).limit(limit).listValues();
    }

    // Events and ping overflow request a complete pass. Drain one page before
    // admitting the next, so repeated pings for the first page cannot starve the tail.
    private void scheduleInventory() {
        final EventSubscriberReceipt source;
        final String after;
        synchronized (pending) {
            source = subscription;
            if (source == null || stopped || inventoryQueued || !pending.isEmpty()
                    || (afterUuid == null && !refreshRequested)) {
                return;
            }
            inventoryQueued = true;
            after = afterUuid;
        }
        try {
            thdf.syncSubmit(new SyncTask<Void>() {
                @Override public String getName() { return "refresh online router plugins"; }
                @Override public String getSyncSignature() { return "refresh-online-router-plugins"; }
                @Override public int getSyncLevel() { return 1; }

                @Override
                public Void call() {
                    synchronized (pending) {
                        if (source != subscription) {
                            return null;
                        }
                        if (after == null) {
                            refreshRequested = false;
                        }
                    }
                    String next = null;
                    try {
                        deployment.awaitOperation();
                        if (source != subscription) {
                            return null;
                        }
                        List<String> page = connectedRouters(after, MAX_PENDING);
                        for (String uuid : page) {
                            if (source != subscription) {
                                break;
                            }
                            try {
                                if (deployment.managedLocally(uuid)) {
                                    schedulePoll(uuid, source, true);
                                }
                            } catch (RuntimeException unavailable) {
                                logger.warn(String.format("Router plugin refresh deferred for %s", uuid));
                            }
                        }
                        if (page.size() == MAX_PENDING) {
                            next = page.get(page.size() - 1);
                        }
                    } catch (RuntimeException unavailable) {
                        logger.warn("Router plugin refresh deferred to the next online check");
                    } finally {
                        synchronized (pending) {
                            if (source == subscription) {
                                afterUuid = next;
                                inventoryQueued = false;
                            }
                        }
                        scheduleInventory();
                    }
                    return null;
                }
            });
        } catch (RuntimeException rejected) {
            synchronized (pending) {
                if (source == subscription) {
                    inventoryQueued = false;
                    afterUuid = null;
                    refreshRequested = false;
                }
            }
            logger.warn("Could not schedule router plugin refresh");
        }
    }

    boolean online(String uuid) {
        return Q.New(VirtualRouterVmVO.class)
                .eq(VirtualRouterVmVO_.uuid, uuid)
                .eq(VirtualRouterVmVO_.state, VmInstanceState.Running)
                .eq(VirtualRouterVmVO_.status, ApplianceVmStatus.Connected).isExists();
    }

    private void finished(String uuid) {
        synchronized (pending) {
            pending.remove(uuid);
        }
        scheduleInventory();
    }

    // A ping is only a scheduling hint. Never trust it for identity or run delivery on the tracker thread.
    @Override
    public void handleTracerReply(String uuid, MessageReply message) {
        if (deployment == null || uuid == null || !(message instanceof PingVirtualRouterVmReply)
                || !message.isSuccess()) {
            return;
        }
        PingVirtualRouterVmReply reply = (PingVirtualRouterVmReply) message;
        if (!reply.isConnected() || !uuid.equals(reply.getVrUuid())) {
            return;
        }
        schedulePoll(uuid, subscription, false);
    }

    long now() {
        return System.nanoTime();
    }

    /** A router has answered a native command; the reply is already on its way. */
    void commandDone(String uuid, String path, Map<?, ?> answer) {
        String part = partOf(path);
        // a router that refuses a command answers success: false; not every answer has the field, see AgentResponse
        if (part == null || deployment == null || answer == null || Boolean.FALSE.equals(answer.get("success"))
                || pluginRgty.getExtensionList(RouterConnectHook.class).isEmpty()) {
            return;
        }
        synchronized (pending) {
            long now = now();
            Map<String, long[]> parts = configured.get(uuid);
            if (parts != null) {
                parts.computeIfAbsent(part, p -> new long[]{now, now})[1] = now;
                return;
            }
            parts = new TreeMap<>();
            parts.put(part, new long[]{now, now});
            configured.put(uuid, parts);
        }
        callLater(uuid, QUIET);
    }

    private void callLater(String uuid, long nanos) {
        try {
            thdf.submitTimeoutTask(() -> callDue(uuid), TimeUnit.NANOSECONDS, nanos);
        } catch (RuntimeException rejected) {
            synchronized (pending) {
                configured.remove(uuid);
            }
            logger.warn("Could not schedule the calls for the changed parts of router " + uuid);
        }
    }

    // The parts that are not due yet wait for the next timer, and all of them while a poll of the router runs.
    private void callDue(String uuid) {
        List<String> due = new ArrayList<>();
        long wait = BUSY;
        EventSubscriberReceipt source;
        synchronized (pending) {
            source = subscription;
            Map<String, long[]> parts = configured.get(uuid);
            if (stopped) {
                parts.clear();
            } else if (!pending.containsKey(uuid) && pending.size() < MAX_PENDING) {
                long now = now();
                wait = LONGEST;
                for (Map.Entry<String, long[]> part : parts.entrySet()) {
                    long left = Math.min(part.getValue()[0] + LONGEST, part.getValue()[1] + QUIET) - now;
                    if (left <= 0) {
                        due.add(part.getKey());
                    } else {
                        wait = Math.min(wait, left);
                    }
                }
                parts.keySet().removeAll(due);
                if (!due.isEmpty()) {
                    pending.put(uuid, System.nanoTime());
                }
            }
            if (parts.isEmpty()) {
                configured.remove(uuid);
                wait = 0;
            }
        }
        if (wait > 0) {
            callLater(uuid, wait);
        }
        if (!due.isEmpty()) {
            submit(uuid, () -> source == subscription, due);
        }
    }

    private void schedulePoll(String uuid, EventSubscriberReceipt source, boolean inventory) {
        synchronized (pending) {
            if (stopped || source != subscription) {
                return;
            }
            if (pending.replace(uuid, System.nanoTime()) != null) {
                return;
            }
            if (!inventory && source != null && (refreshRequested || inventoryQueued || afterUuid != null)) {
                return;
            }
            if (pending.size() >= MAX_PENDING) {
                refreshRequested = source != null;
                return;
            }
            pending.put(uuid, System.nanoTime());
        }
        submit(uuid, () -> {
            Long lastSeen;
            synchronized (pending) {
                lastSeen = pending.get(uuid);
            }
            return source == subscription && lastSeen != null
                    && (inventory || System.nanoTime() - lastSeen < TimeUnit.SECONDS.toNanos(boundSeconds));
        }, Collections.singletonList(null));
    }

    // One task per router at a time, which its entry in pending stands for: a poll, or the calls for changed parts.
    private void submit(String uuid, BooleanSupplier current, List<String> parts) {
        try {
            thdf.syncSubmit(new SyncTask<Void>() {
                @Override public String getName() { return "poll router plugins " + uuid; }
                @Override public String getSyncSignature() { return "poll-router-plugins"; }
                @Override public int getSyncLevel() { return 2; }

                @Override
                public Void call() {
                    boolean dispatched = false;
                    try {
                        if (!stopped && current.getAsBoolean() && online(uuid)) {
                            RouterPluginChannel.Provider channels = deployment.poll(uuid);
                            if (channels != null) {
                                invokeHooks(uuid, RouterConnectContext.Scenario.POLL, null, channels, parts, true);
                                dispatched = true;
                            }
                        }
                    } catch (Exception e) {
                        logger.warn(String.format("Router plugin poll unavailable for %s (%s)", uuid,
                                e.getClass().getSimpleName()));
                    } finally {
                        if (!dispatched) {
                            finished(uuid);
                        }
                    }
                    return null;
                }
            });
        } catch (RuntimeException rejected) {
            finished(uuid);
            logger.warn("Could not schedule router plugin poll for " + uuid);
        }
    }

    /** @param installedOnly call no hook whose part is not on the router now */
    private void invokeHooks(String uuid, RouterConnectContext.Scenario scenario, FlowTrigger trigger,
                             RouterPluginChannel.Provider channels, List<String> parts, boolean installedOnly) {
        List<RouterConnectHook> hooks = new ArrayList<>(pluginRgty.getExtensionList(RouterConnectHook.class));
        hooks.sort(Comparator.comparing(h -> h.getClass().getName()));
        List<Call> all = new ArrayList<>();
        parts.forEach(part -> hooks.forEach(hook -> all.add(new Call(hook, part))));
        Event event = undelivered.get(uuid);
        long bound = trigger == null ? boundSeconds : CONNECT_BOUND_SECONDS;
        new While<>(all).each((call, completion) -> {
                RouterConnectHook hook = call.hook;
                String forWhat = String.format("for router[uuid:%s] after %s", uuid,
                        call.part == null ? scenario : "a change of " + call.part);
                calls.callOrPass(thdf, pluginIdOf(hook), keyOf(hook), forWhat,
                        () -> pluginRgty.getExtensionList(RouterConnectHook.class).stream()
                                .anyMatch(current -> current == hook),
                        TimeUnit.SECONDS.toMillis(bound),
                        c -> {
                            boolean missed = event != null && !event.reached.contains(keyOf(hook));
                            RouterConnectContext.Scenario now = missed ? event.scenario : scenario;
                            RouterConnectContext context = contextFor(channels, hook, uuid, now, bound);
                            if (missed && context.hasPluginChannel()) {
                                event.reached.add(keyOf(hook));
                            }
                            if (installedOnly && !context.hasPluginChannel()) {
                                c.success();
                            } else if (now != RouterConnectContext.Scenario.POLL) {
                                hook.onConnected(context, c);
                            } else if (call.part == null) {
                                hook.onPoll(context, c);
                            } else {
                                hook.onConfigured(context, call.part, c);
                            }
                        },
                        new Completion(completion) {
                            @Override
                            public void success() {
                                completion.done();
                            }

                            @Override
                            public void fail(ErrorCode errorCode) {
                                logger.warn(String.format(
                                        "RouterConnectHook of feature plugin[%s] for router[uuid:%s] failed; "
                                                + "native router operation continues: %s",
                                        pluginIdOf(hook), uuid,
                                        errorCode == null ? "no error details" : errorCode.getDetails()));
                                completion.done();
                            }
                        });
        }).run(new WhileDoneCompletion(trigger) {
            @Override
            public void done(ErrorCodeList errorCodeList) {
                if (event != null && channels != null && hooks.stream().allMatch(hook ->
                        event.reached.contains(keyOf(hook)) || !channels.includes(pluginIdOf(hook)))) {
                    undelivered.remove(uuid, event);
                }
                if (trigger == null) {
                    finished(uuid);
                } else {
                    if (directory != null) {
                        directory.pluginStepEnds(uuid);
                    }
                    trigger.next();
                }
            }
        });
    }

    private Flow invoke(RouterConnectContext.Scenario scenario) {
        return new NoRollbackFlow() {
            String __name__ = "call-feature-plugin-router-connect-hooks";

            @Override
            public void run(FlowTrigger trigger, Map data) {
                VirtualRouterVmInventory router =
                        (VirtualRouterVmInventory) data.get(VirtualRouterConstant.Param.VR.toString());
                if (router == null || router.getUuid() == null) {
                    trigger.next();
                    return;
                }

                if (directory != null) {
                    directory.pluginStepBegins(router.getUuid());
                }
                boolean instance = ApplianceVmConstant.APPLIANCE_VM_TYPE_SLB.equals(router.getApplianceVmType());
                if (deployment == null) {
                    invokeHooks(router.getUuid(), scenario, trigger, null, Collections.singletonList(null), instance);
                    return;
                }
                String uuid = router.getUuid();
                Event event = new Event(scenario);
                undelivered.put(uuid, event);
                synchronized (pending) {
                    configured.getOrDefault(uuid, new HashMap<>()).clear(); // the hooks get the event instead
                }
                java.util.concurrent.atomic.AtomicReference<RouterPluginChannel.Provider> ready =
                        new java.util.concurrent.atomic.AtomicReference<>();
                deliveries.call(thdf, "router-runtime", "router-plugin-sync-" + uuid, "for router " + uuid,
                        () -> true, TimeUnit.SECONDS.toMillis(CONNECT_BOUND_SECONDS), completion -> {
                            try {
                                ready.set(deployment.synchronize(uuid));
                                if (ready.get() == null) {
                                    undelivered.remove(uuid, event); // the router gets no plugins
                                }
                            } catch (Exception failure) {
                                logger.warn(String.format("Router plugin sync unavailable for %s (%s)", uuid,
                                        failure.getClass().getSimpleName()));
                            }
                            completion.success();
                        }, new Completion(trigger) {
                            @Override
                            public void success() {
                                invokeHooks(router.getUuid(), scenario, trigger, ready.get(), Collections.singletonList(null), instance);
                            }

                            @Override
                            public void fail(ErrorCode errorCode) {
                                invokeHooks(router.getUuid(), scenario, trigger, null, Collections.singletonList(null), instance);
                            }
                        });
            }

        };
    }

    @Override
    public Flow virtualRouterPostCreateFlow() {
        return invoke(RouterConnectContext.Scenario.CREATE);
    }

    @Override
    public Flow virtualRouterPostStartFlow() {
        return invoke(RouterConnectContext.Scenario.START);
    }

    @Override
    public Flow virtualRouterPostRebootFlow() {
        return invoke(RouterConnectContext.Scenario.REBOOT);
    }

    @Override
    public Flow virtualRouterPostReconnectFlow() {
        return invoke(RouterConnectContext.Scenario.RECONNECT);
    }

    @Override
    public Flow vyosPostCreateFlow() {
        return invoke(RouterConnectContext.Scenario.CREATE);
    }

    @Override
    public Flow vyosPostStartFlow() {
        return invoke(RouterConnectContext.Scenario.START);
    }

    @Override
    public Flow vyosPostRebootFlow() {
        return invoke(RouterConnectContext.Scenario.REBOOT);
    }

    @Override
    public Flow vyosPostReconnectFlow() {
        return invoke(RouterConnectContext.Scenario.RECONNECT);
    }
}
