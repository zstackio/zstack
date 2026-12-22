package org.zstack.network.service.virtualrouter;

import org.springframework.beans.factory.annotation.Autowired;
import org.zstack.core.asyncbatch.While;
import org.zstack.appliancevm.ApplianceVmStatus;
import org.zstack.core.cloudbus.CloudBus;
import org.zstack.core.cloudbus.EventSubscriberReceipt;
import org.zstack.core.db.Q;
import org.zstack.header.Component;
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
import java.util.Comparator;
import java.util.List;
import java.util.HashMap;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;

public class RouterConnectHookAdapter implements VirtualRouterPostCreateFlowExtensionPoint,
        VirtualRouterPostStartFlowExtensionPoint, VirtualRouterPostRebootFlowExtensionPoint,
        VirtualRouterPostReconnectFlowExtensionPoint, VyosPostCreateFlowExtensionPoint,
        VyosPostStartFlowExtensionPoint, VyosPostRebootFlowExtensionPoint,
        VyosPostReconnectFlowExtensionPoint, VirtualRouterTrackerExtensionPoint, Component, FeaturePluginAgentExtensionPoint {
    private static final CLogger logger = Utils.getLogger(RouterConnectHookAdapter.class);

    public static final long HOOK_BOUND_SECONDS = 30;
    private long boundSeconds = HOOK_BOUND_SECONDS;

    @Autowired
    private PluginRegistry pluginRgty;
    @Autowired
    private ThreadFacade thdf;

    @Autowired(required = false)
    private RouterPluginDeployment deployment;
    @Autowired(required = false)
    private RouterPluginDirectory directory;

    FeaturePluginHookCalls calls = new FeaturePluginHookCalls("RouterConnectHook");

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
                                            RouterConnectContext.Scenario scenario) {
        String id = FeaturePlugins.pluginIdOf(hook.getClass());
        if (channels == null || id == null) {
            return new RouterConnectContext(routerUuid, scenario);
        }
        RouterPluginChannel installed = channels.forInstalledPlugin(routerUuid, id);
        if (installed == null) {
            return new RouterConnectContext(routerUuid, scenario);
        }
        // a command from a hook ends within the hook's own bound, with room for the answer
        RouterPluginChannel channel = installed.withTimeout(Math.max(1000, TimeUnit.SECONDS.toMillis(boundSeconds) - 10_000));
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
                if ((event instanceof APIInstallFeaturePluginEvent || event instanceof APIUninstallFeaturePluginEvent)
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
                // pinged like a router, but it takes no router plugins and must not be listed as waiting for them
                .notEq(VirtualRouterVmVO_.applianceVmType, "SLB")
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
        try {
            thdf.syncSubmit(new SyncTask<Void>() {
                @Override public String getName() { return "poll router plugins " + uuid; }
                @Override public String getSyncSignature() { return "poll-router-plugins"; }
                @Override public int getSyncLevel() { return 2; }

                @Override
                public Void call() {
                    boolean dispatched = false;
                    try {
                        Long lastSeen;
                        synchronized (pending) {
                            lastSeen = pending.get(uuid);
                        }
                        if (!stopped && source == subscription && lastSeen != null
                                && (inventory || System.nanoTime() - lastSeen < TimeUnit.SECONDS.toNanos(boundSeconds))
                                && online(uuid)) {
                            RouterPluginChannel.Provider channels = deployment.poll(uuid);
                            if (channels != null) {
                                invokeHooks(uuid, RouterConnectContext.Scenario.POLL, null, channels);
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

    private void invokeHooks(String uuid, RouterConnectContext.Scenario scenario, FlowTrigger trigger,
                             RouterPluginChannel.Provider channels) {
        List<RouterConnectHook> hooks = new ArrayList<>(pluginRgty.getExtensionList(RouterConnectHook.class));
        hooks.sort(Comparator.comparing(h -> h.getClass().getName()));
        String forWhat = String.format("for router[uuid:%s] after %s", uuid, scenario);
        Event event = undelivered.get(uuid);
        new While<>(hooks).each((hook, completion) ->
                calls.call(thdf, pluginIdOf(hook), keyOf(hook), forWhat,
                        () -> pluginRgty.getExtensionList(RouterConnectHook.class).stream()
                                .anyMatch(current -> current == hook),
                        TimeUnit.SECONDS.toMillis(boundSeconds),
                        c -> {
                            boolean missed = event != null && !event.reached.contains(keyOf(hook));
                            RouterConnectContext.Scenario now = missed ? event.scenario : scenario;
                            RouterConnectContext context = contextFor(channels, hook, uuid, now);
                            if (missed && context.hasPluginChannel()) {
                                event.reached.add(keyOf(hook));
                            }
                            if (trigger == null && !context.hasPluginChannel()) {
                                c.success();
                            } else if (now == RouterConnectContext.Scenario.POLL) {
                                hook.onPoll(context, c);
                            } else {
                                hook.onConnected(context, c);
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
                        })).run(new WhileDoneCompletion(trigger) {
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
                if (deployment == null) {
                    invokeHooks(router.getUuid(), scenario, trigger, null);
                    return;
                }
                String uuid = router.getUuid();
                Event event = new Event(scenario);
                undelivered.put(uuid, event);
                java.util.concurrent.atomic.AtomicReference<RouterPluginChannel.Provider> ready =
                        new java.util.concurrent.atomic.AtomicReference<>();
                calls.call(thdf, "router-runtime", "router-plugin-sync-" + uuid, "for router " + uuid,
                        () -> true, TimeUnit.SECONDS.toMillis(boundSeconds), completion -> {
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
                                invokeHooks(router.getUuid(), scenario, trigger, ready.get());
                            }

                            @Override
                            public void fail(ErrorCode errorCode) {
                                invokeHooks(router.getUuid(), scenario, trigger, null);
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
