package org.zstack.core.plugin;

import org.junit.Before;
import org.junit.Test;
import org.springframework.context.support.GenericApplicationContext;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.support.TransactionSynchronizationUtils;
import org.zstack.core.db.EntityEvent;
import org.zstack.header.cluster.ClusterVO;
import org.zstack.header.plugin.contract.ResourceChangeHook;
import org.zstack.core.cloudbus.CloudBus;
import org.zstack.core.thread.ChainTask;
import org.zstack.core.thread.SyncTaskChain;
import org.zstack.core.thread.ThreadFacade;
import org.zstack.core.thread.ThreadFacadeImpl;
import org.zstack.header.apimediator.ApiMediatorConstant;
import org.zstack.header.configuration.APIUpdateInstanceOfferingEvent;
import org.zstack.header.configuration.APIUpdateInstanceOfferingMsg;
import org.zstack.header.exception.CloudRuntimeException;
import org.zstack.header.message.APIEvent;
import org.zstack.header.message.APIMessage;
import org.zstack.header.message.BeforeDeliveryMessageInterceptor;
import org.zstack.header.message.BeforePublishEventInterceptor;
import org.zstack.header.message.Event;
import org.zstack.header.message.Message;
import org.zstack.header.managementnode.APIGetVersionMsg;
import org.zstack.header.managementnode.ManagementNodeInventory;
import org.zstack.header.plugin.contract.ManagementNodeChangeHook;
import org.zstack.header.plugin.contract.MessageDoneHook;

import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertSame;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

/**
 * MessageDoneNotifier with the plugins' hooks added and removed as the loader does, and a ThreadFacade that runs the
 * queued calls inline, or keeps them for the test to run.
 */
public class TestMessageDoneNotifier {
    private final List<String> warnings = new ArrayList<>();
    private final MessageDoneNotifier notifier = new MessageDoneNotifier() {
        @Override
        void warn(String text) {
            warnings.add(text);
        }
    };
    // the calls queued, in the order they were queued
    private final List<ChainTask> queued = new ArrayList<>();
    private final List<Runnable> watchdogs = new ArrayList<>();
    private boolean inline = true;

    private static final SyncTaskChain CHAIN = new SyncTaskChain() {
        @Override
        public void next() {
        }
    };

    @Before
    public void setUp() throws Exception {
        Field f = FeaturePluginNotifier.class.getDeclaredField("thdf");
        f.setAccessible(true);
        f.set(notifier, Proxy.newProxyInstance(getClass().getClassLoader(), new Class[]{ThreadFacade.class},
                (proxy, method, args) -> {
                    if (method.getName().equals("chainSubmit")) {
                        queued.add((ChainTask) args[0]);
                        if (inline) {
                            ((ChainTask) args[0]).run(CHAIN);
                        }
                    } else if (method.getName().equals("submitTimeoutTask")) {
                        watchdogs.add((Runnable) args[0]);
                        return (ThreadFacadeImpl.TimeoutTaskReceipt) () -> true;
                    }
                    return null;
                }));
    }

    static class Recorder implements MessageDoneHook {
        final List<Object[]> calls = new ArrayList<>();

        @Override
        public List<Class<? extends APIMessage>> messages() {
            return Collections.singletonList(APIUpdateInstanceOfferingMsg.class);
        }

        @Override
        public void done(APIMessage msg, APIEvent evt) {
            calls.add(new Object[]{msg, evt});
        }
    }

    private static APIUpdateInstanceOfferingMsg msg(String id) {
        APIUpdateInstanceOfferingMsg msg = new APIUpdateInstanceOfferingMsg();
        msg.setId(id);
        msg.setServiceId("mn1:::instanceOffering");
        return msg;
    }

    private static Object invoke(ChainTask task, String name) throws Exception {
        Method m = task.getClass().getDeclaredMethod(name);
        m.setAccessible(true);
        return m.invoke(task);
    }

    @Test
    public void aHookIsCalledWithTheMessageAndItsEvent() {
        Recorder hook = new Recorder();
        notifier.add("p1", Collections.singletonList(hook));
        APIUpdateInstanceOfferingMsg msg = msg("m1");
        msg.setSystemTags(Collections.singletonList("trial::tag"));
        notifier.delivered(msg);
        APIUpdateInstanceOfferingEvent evt = new APIUpdateInstanceOfferingEvent("m1");
        notifier.published(evt);

        assertEquals(1, hook.calls.size());
        assertSame(msg, hook.calls.get(0)[0]);
        assertSame(evt, hook.calls.get(0)[1]);
        assertEquals(Collections.singletonList("trial::tag"), ((APIMessage) hook.calls.get(0)[0]).getSystemTags());
        // called once
        notifier.published(evt);
        assertEquals(1, hook.calls.size());
    }

    @Test
    public void aMessageNoHookListsIsNotKept() {
        notifier.add("p1", Collections.singletonList(new Recorder() {
            @Override
            public List<Class<? extends APIMessage>> messages() {
                return Collections.emptyList();
            }
        }));
        notifier.delivered(msg("m1"));
        assertTrue(notifier.pending.isEmpty());
    }

    @Test
    public void aMessageToTheApiServiceIsNotKept() {
        Recorder hook = new Recorder();
        notifier.add("p1", Collections.singletonList(hook));
        // the node that received the call hands it to its API service first
        APIUpdateInstanceOfferingMsg msg = msg("m1");
        msg.setServiceId(ApiMediatorConstant.SERVICE_ID);
        notifier.delivered(msg);
        assertTrue(notifier.pending.isEmpty());
        // then the API service routes it to its own service
        msg.setServiceId("mn1:::instanceOffering");
        notifier.delivered(msg);
        assertTrue(notifier.pending.containsKey("m1"));
        notifier.published(new APIUpdateInstanceOfferingEvent("m1"));
        assertEquals(1, hook.calls.size());
    }

    @Test
    public void anEventWithoutItsMessageCallsNothing() {
        Recorder hook = new Recorder();
        notifier.add("p1", Collections.singletonList(hook));
        notifier.delivered(msg("m1"));
        notifier.published(new APIUpdateInstanceOfferingEvent("m2"));
        assertTrue(hook.calls.isEmpty());
        assertTrue(notifier.pending.containsKey("m1"));
    }

    @Test
    public void aHookThatThrowsDoesNotStopTheOthersNorThePublish() {
        Recorder hook = new Recorder();
        notifier.add("p1", Arrays.asList(new Recorder() {
            @Override
            public void done(APIMessage msg, APIEvent evt) {
                throw new IllegalStateException("broken hook");
            }
        }, hook));
        notifier.delivered(msg("m1"));
        notifier.published(new APIUpdateInstanceOfferingEvent("m1"));
        assertEquals(1, hook.calls.size());
    }

    @Test
    public void aHookAddedAfterDeliveryIsCalled() {
        Recorder first = new Recorder();
        notifier.add("p1", Collections.singletonList(first));
        notifier.delivered(msg("m1"));
        Recorder added = new Recorder();
        notifier.add("p2", Collections.singletonList(added));
        notifier.published(new APIUpdateInstanceOfferingEvent("m1"));
        assertEquals(1, first.calls.size());
        assertEquals(1, added.calls.size());
    }

    @Test
    public void aHookRemovedBeforePublishIsNotCalled() {
        Recorder removed = new Recorder();
        Recorder kept = new Recorder();
        notifier.add("p1", Collections.singletonList(removed));
        notifier.add("p2", Collections.singletonList(kept));
        notifier.delivered(msg("m1"));
        notifier.remove("p1");
        notifier.published(new APIUpdateInstanceOfferingEvent("m1"));
        assertTrue(removed.calls.isEmpty());
        assertEquals(1, kept.calls.size());
    }

    @Test
    public void aHookWhoseMessagesThrowsFailsTheLoad() {
        try {
            notifier.add("p1", Collections.singletonList(new Recorder() {
                @Override
                public List<Class<? extends APIMessage>> messages() {
                    throw new IllegalStateException("no list");
                }
            }));
            fail("the load goes on");
        } catch (CloudRuntimeException e) {
            assertTrue(e.getMessage(), e.getMessage().contains("feature plugin p1"));
            assertTrue(e.getMessage(), e.getMessage().contains(TestMessageDoneNotifier.class.getName() + "$"));
            assertTrue(e.getMessage(), e.getMessage().contains("no list"));
        }
        assertTrue(notifier.hooksFor(APIUpdateInstanceOfferingMsg.class).isEmpty());
    }

    @Test
    public void callsOfOneHookRunInPublishOrderOneAtATime() throws Exception {
        inline = false;
        Recorder hook = new Recorder();
        Recorder other = new Recorder();
        notifier.add("p1", Collections.singletonList(hook));
        notifier.add("p2", Collections.singletonList(other));
        for (String id : Arrays.asList("m1", "m2")) {
            notifier.delivered(msg(id));
        }
        notifier.published(new APIUpdateInstanceOfferingEvent("m2"));
        notifier.published(new APIUpdateInstanceOfferingEvent("m1"));

        // one queue per hook, one call of it at a time
        assertEquals(4, queued.size());
        String sig = queued.get(0).getSyncSignature();
        assertEquals(sig, queued.get(2).getSyncSignature());
        assertEquals(queued.get(1).getSyncSignature(), queued.get(3).getSyncSignature());
        assertFalse(sig.equals(queued.get(1).getSyncSignature()));
        assertTrue(sig, sig.contains("p1") && sig.contains(Recorder.class.getName()));
        for (ChainTask t : queued) {
            assertEquals(1, invoke(t, "getSyncLevel"));
        }
        queued.forEach(t -> t.run(CHAIN));
        assertEquals("m2", ((APIMessage) hook.calls.get(0)[0]).getId());
        assertEquals("m1", ((APIMessage) hook.calls.get(1)[0]).getId());
    }

    @Test
    public void aWaitingCallOfAnUnloadedHookIsSkipped() {
        inline = false;
        Recorder hook = new Recorder();
        notifier.add("p1", Collections.singletonList(hook));
        notifier.delivered(msg("m1"));
        notifier.published(new APIUpdateInstanceOfferingEvent("m1"));
        // unloaded, then loaded again with a new bean, before the call's turn
        notifier.remove("p1");
        Recorder upgraded = new Recorder();
        notifier.add("p1", Collections.singletonList(upgraded));
        queued.get(0).run(CHAIN);
        assertTrue(hook.calls.isEmpty());
        assertTrue(upgraded.calls.isEmpty());
        assertTrue(watchdogs.isEmpty());
    }

    @Test
    public void aCallStillRunningAfterTheTimeoutIsLogged() {
        Recorder hook = new Recorder() {
            @Override
            public void done(APIMessage msg, APIEvent evt) {
                // the watchdog fires while the call runs
                watchdogs.get(0).run();
                super.done(msg, evt);
            }
        };
        notifier.add("p1", Collections.singletonList(hook));
        notifier.delivered(msg("m1"));
        notifier.published(new APIUpdateInstanceOfferingEvent("m1"));
        assertEquals(1, hook.calls.size());
        assertEquals(1, warnings.size());
        assertTrue(warnings.get(0), warnings.get(0).contains("feature plugin p1")
                && warnings.get(0).contains("APIUpdateInstanceOfferingMsg[m1]")
                && warnings.get(0).contains("later notifications of this hook wait for it"));
        // a call that returned in time is not logged
        notifier.delivered(msg("m2"));
        notifier.published(new APIUpdateInstanceOfferingEvent("m2"));
        watchdogs.get(1).run();
        assertEquals(1, warnings.size());
    }

    @Test
    public void theQueueOfAHookIsBounded() {
        // the first call does not return: none of the queued calls runs
        inline = false;
        notifier.add("p1", Collections.singletonList(new Recorder()));
        FeaturePluginNotifier<MessageDoneHook>.Hook hook = notifier.hooksFor(APIUpdateInstanceOfferingMsg.class).get(0);
        for (int i = 0; i <= MessageDoneNotifier.MAX_QUEUED_CALLS; i++) {
            notifier.delivered(msg("m" + i));
            notifier.published(new APIUpdateInstanceOfferingEvent("m" + i));
        }
        assertEquals(MessageDoneNotifier.MAX_QUEUED_CALLS, queued.size());
        assertEquals(MessageDoneNotifier.MAX_QUEUED_CALLS, hook.calls.get());
        assertEquals(1, warnings.size());
        String dropped = "APIUpdateInstanceOfferingMsg[m" + MessageDoneNotifier.MAX_QUEUED_CALLS + "]";
        assertTrue(warnings.get(0), warnings.get(0).contains("feature plugin p1") && warnings.get(0).contains(dropped)
                && warnings.get(0).contains("further calls are dropped until the queue shortens"));
        // a further drop is not logged again
        notifier.delivered(msg("x1"));
        notifier.published(new APIUpdateInstanceOfferingEvent("x1"));
        assertEquals(1, warnings.size());
        // one call ends, the count falls below the bound: the next call is queued, the one after crosses it again
        queued.get(0).run(CHAIN);
        for (String id : Arrays.asList("x2", "x3")) {
            notifier.delivered(msg(id));
            notifier.published(new APIUpdateInstanceOfferingEvent(id));
        }
        assertEquals(MessageDoneNotifier.MAX_QUEUED_CALLS + 1, queued.size());
        assertEquals(2, warnings.size());
        assertTrue(warnings.get(1), warnings.get(1).contains("APIUpdateInstanceOfferingMsg[x3]"));
        // the calls end, the last one skipped as its plugin was unloaded meanwhile
        queued.subList(1, queued.size() - 1).forEach(t -> t.run(CHAIN));
        assertEquals(1, hook.calls.get());
        notifier.remove("p1");
        queued.get(queued.size() - 1).run(CHAIN);
        assertEquals(0, hook.calls.get());
    }

    @Test
    public void aStuckCallDoesNotHoldTheHookOfTheNextLoad() {
        inline = false;
        notifier.add("p1", Collections.singletonList(new Recorder()));
        notifier.delivered(msg("m1"));
        notifier.published(new APIUpdateInstanceOfferingEvent("m1"));
        // the call of m1 never returns; the plugin is unloaded and loaded again with the same hook class
        notifier.remove("p1");
        notifier.add("p1", Collections.singletonList(new Recorder()));
        notifier.delivered(msg("m2"));
        notifier.published(new APIUpdateInstanceOfferingEvent("m2"));
        assertEquals(2, queued.size());
        assertFalse(queued.get(0).getSyncSignature().equals(queued.get(1).getSyncSignature()));
    }

    @Test
    public void aHookListingASyncCallMessageFailsTheLoad() {
        try {
            notifier.add("p1", Collections.singletonList(new Recorder() {
                @Override
                public List<Class<? extends APIMessage>> messages() {
                    return Arrays.asList(APIUpdateInstanceOfferingMsg.class, APIGetVersionMsg.class);
                }
            }));
            fail("the load goes on");
        } catch (CloudRuntimeException e) {
            assertTrue(e.getMessage(), e.getMessage().contains("feature plugin p1"));
            assertTrue(e.getMessage(), e.getMessage().contains(TestMessageDoneNotifier.class.getName() + "$"));
            assertTrue(e.getMessage(), e.getMessage().contains(APIGetVersionMsg.class.getName()));
        }
        assertTrue(notifier.hooksFor(APIUpdateInstanceOfferingMsg.class).isEmpty());
    }

    @Test
    public void theInterceptorsNeverLetAnExceptionReachTheBus() throws Exception {
        MessageDoneNotifier broken = new MessageDoneNotifier() {
            @Override
            void delivered(Message msg) {
                throw new IllegalStateException("delivered");
            }

            @Override
            void published(Event evt) {
                throw new IllegalStateException("published");
            }
        };
        List<Object> interceptors = new ArrayList<>();
        Field f = MessageDoneNotifier.class.getDeclaredField("bus");
        f.setAccessible(true);
        f.set(broken, Proxy.newProxyInstance(getClass().getClassLoader(), new Class[]{CloudBus.class},
                (proxy, method, args) -> {
                    if (method.getName().startsWith("installBefore")) {
                        interceptors.add(args[0]);
                    }
                    return method.getName().equals("makeLocalServiceId") ? "mn1:::" + args[0] : null;
                }));
        assertTrue(broken.start());
        assertEquals(2, interceptors.size());
        ((BeforeDeliveryMessageInterceptor) interceptors.get(0)).beforeDeliveryMessage(msg("m1"));
        ((BeforePublishEventInterceptor) interceptors.get(1))
                .beforePublishEvent(new APIUpdateInstanceOfferingEvent("m1"));
    }

    @Test
    public void resourceNotificationsFollowTheTransactionAndOriginalSubscription() throws Exception {
        ResourceChangeNotifier resources = new ResourceChangeNotifier() {
            @Override
            List<Class<?>> topics(Hook hook) {
                return Collections.singletonList(ClusterVO.class);
            }
        };
        Field field = FeaturePluginNotifier.class.getDeclaredField("thdf");
        field.setAccessible(true);
        field.set(resources, field.get(notifier));
        List<String> changes = new ArrayList<>();
        ResourceChangeHook listener = new ResourceChangeHook() {
            @Override
            public List<String> resourceTypes() {
                return Collections.singletonList("ClusterVO");
            }

            @Override
            public void changed(String type, String uuid, Change change) {
                changes.add(type + " " + uuid + " " + change);
            }
        };
        resources.add("p", Collections.singletonList(listener));
        ClusterVO row = new ClusterVO();
        row.setUuid("new");
        resources.entityLifeCycleEvent(EntityEvent.POST_PERSIST, row);
        assertTrue(queued.isEmpty());
        TransactionSynchronizationManager.setActualTransactionActive(true);
        try {
            TransactionSynchronizationManager.initSynchronization();
            resources.entityLifeCycleEvent(EntityEvent.POST_PERSIST, row);
            resources.entityLifeCycleEvent(EntityEvent.POST_UPDATE, row);
            row.setUuid("gone");
            resources.postHardDelete(Collections.singletonList("gone"), ClusterVO.class);
            resources.entityLifeCycleEvent(EntityEvent.POST_REMOVE, row);
            row.setUuid("temporary");
            resources.entityLifeCycleEvent(EntityEvent.POST_PERSIST, row);
            resources.postHardDelete(Collections.singletonList("temporary"), ClusterVO.class);
            resources.entityLifeCycleEvent(EntityEvent.POST_REMOVE, row);
            resources.postSoftDelete(Arrays.asList("a", "b"), ClusterVO.class);
            resources.bulkEntityLifeCycleEvent(EntityEvent.POST_UPDATE, ClusterVO.class,
                    Arrays.asList(new Object[]{"b"}, new Object[]{"updated"}));
            assertTrue(queued.isEmpty());
            TransactionSynchronizationUtils.triggerAfterCommit();
            assertEquals(Arrays.asList("ClusterVO new CREATE", "ClusterVO gone DELETE",
                    "ClusterVO a DELETE", "ClusterVO b DELETE", "ClusterVO updated UPDATE"), changes);
            TransactionSynchronizationManager.clearSynchronization();
            TransactionSynchronizationManager.initSynchronization();
            resources.entityLifeCycleEvent(EntityEvent.POST_UPDATE, row);
            resources.remove("p");
            resources.add("p", Collections.singletonList(listener));
            TransactionSynchronizationUtils.triggerAfterCommit();
            assertEquals(5, changes.size());
        } finally {
            TransactionSynchronizationManager.clear();
        }
    }

    @Test
    public void peerChangesUseSnapshotsAndSkipUnloadedListeners() throws Exception {
        ManagementNodeChangeNotifier nodes = new ManagementNodeChangeNotifier();
        Field field = FeaturePluginNotifier.class.getDeclaredField("thdf");
        field.setAccessible(true);
        field.set(nodes, field.get(notifier));
        inline = false;
        List<String> events = new ArrayList<>();
        ManagementNodeInventory peer = new ManagementNodeInventory();
        peer.setUuid("first");
        nodes.nodeJoin(peer);
        try (GenericApplicationContext ctx = new GenericApplicationContext()) {
            ctx.getBeanFactory().registerSingleton("listener", new ManagementNodeChangeHook() {
                @Override
                public void nodeJoin(String uuid) {
                    events.add("join " + uuid);
                }

                @Override
                public void nodeLeft(String uuid) {
                    events.add("left " + uuid);
                }
            });
            ctx.refresh();
            LoadedFeaturePlugin plugin = new LoadedFeaturePlugin("probe", getClass().getClassLoader(),
                    Collections.emptyList(), Collections.emptyMap(), Collections.emptyList(), ctx);
            nodes.featurePluginLoaded(plugin);
            nodes.iJoin(peer);
            nodes.iAmDead(peer);
            nodes.nodeJoin(peer);
            peer.setUuid("second");
            nodes.nodeLeft(peer);
            assertTrue(events.isEmpty());
            assertEquals(2, queued.size());
            assertEquals(queued.get(0).getSyncSignature(), queued.get(1).getSyncSignature());
            queued.forEach(t -> t.run(CHAIN));
            nodes.nodeLeft(peer);
            nodes.featurePluginUnloading(plugin);
            nodes.nodeLeft(peer);
            nodes.featurePluginLoaded(plugin);
            queued.get(2).run(CHAIN);
            nodes.nodeJoin(peer);
            assertEquals(4, queued.size());
            queued.get(3).run(CHAIN);
            assertEquals(Arrays.asList("join first", "left second", "join second"), events);
            nodes.featurePluginUnloading(plugin);
        }
    }

    @Test
    public void aPluginsHooksAreTheBeansOfItsOwnContext() {
        GenericApplicationContext platform = new GenericApplicationContext();
        platform.getBeanFactory().registerSingleton("platformHook", new Recorder());
        platform.refresh();
        GenericApplicationContext plugin = new GenericApplicationContext(platform);
        Recorder own = new Recorder();
        plugin.getBeanFactory().registerSingleton("pluginHook", own);
        plugin.refresh();
        notifier.featurePluginLoaded(new LoadedFeaturePlugin("p1", getClass().getClassLoader(), Collections.emptyList(),
                Collections.emptyMap(), Collections.emptyList(), plugin));
        List<FeaturePluginNotifier<MessageDoneHook>.Hook> hooks = notifier.hooksFor(APIUpdateInstanceOfferingMsg.class);
        assertEquals(1, hooks.size());
        assertSame(own, hooks.get(0).hook);
    }

    @Test
    public void pendingEntriesAreBounded() {
        notifier.add("p1", Collections.singletonList(new Recorder()));
        for (int i = 0; i <= MessageDoneNotifier.MAX_PENDING; i++) {
            notifier.delivered(msg("m" + i));
        }
        assertEquals(MessageDoneNotifier.MAX_PENDING, notifier.pending.size());
        assertFalse(notifier.pending.containsKey("m0"));
        assertTrue(notifier.pending.containsKey("m" + MessageDoneNotifier.MAX_PENDING));
    }
}
