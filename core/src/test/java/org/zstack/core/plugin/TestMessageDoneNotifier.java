package org.zstack.core.plugin;

import org.junit.Test;
import org.zstack.core.componentloader.PluginRegistry;
import org.zstack.core.thread.Task;
import org.zstack.core.thread.ThreadFacade;
import org.zstack.header.configuration.APIUpdateInstanceOfferingEvent;
import org.zstack.header.configuration.APIUpdateInstanceOfferingMsg;
import org.zstack.header.message.APIEvent;
import org.zstack.header.message.APIMessage;
import org.zstack.header.plugin.contract.MessageDoneHook;

import java.lang.reflect.Field;
import java.lang.reflect.Proxy;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertSame;
import static org.junit.Assert.assertTrue;

/**
 * MessageDoneNotifier with the hooks of a list the test changes and the calls run inline.
 */
public class TestMessageDoneNotifier {
    private final List<MessageDoneHook> hooks = new CopyOnWriteArrayList<>();
    private final MessageDoneNotifier notifier = new MessageDoneNotifier(() -> hooks, Runnable::run);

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
        return msg;
    }

    @Test
    public void aHookIsCalledWithTheMessageAndItsEvent() {
        Recorder hook = new Recorder();
        hooks.add(hook);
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
        hooks.add(new Recorder() {
            @Override
            public List<Class<? extends APIMessage>> messages() {
                return Collections.emptyList();
            }
        });
        notifier.delivered(msg("m1"));
        assertTrue(notifier.pending.isEmpty());
    }

    @Test
    public void anEventWithoutItsMessageCallsNothing() {
        Recorder hook = new Recorder();
        hooks.add(hook);
        notifier.delivered(msg("m1"));
        notifier.published(new APIUpdateInstanceOfferingEvent("m2"));
        assertTrue(hook.calls.isEmpty());
        assertTrue(notifier.pending.containsKey("m1"));
    }

    @Test
    public void aHookThatThrowsDoesNotStopTheOthersNorThePublish() {
        hooks.add(new Recorder() {
            @Override
            public void done(APIMessage msg, APIEvent evt) {
                throw new IllegalStateException("broken hook");
            }
        });
        Recorder hook = new Recorder();
        hooks.add(hook);
        notifier.delivered(msg("m1"));
        notifier.published(new APIUpdateInstanceOfferingEvent("m1"));
        assertEquals(1, hook.calls.size());
    }

    @Test
    public void aHookAddedAfterDeliveryIsCalled() {
        Recorder first = new Recorder();
        hooks.add(first);
        notifier.delivered(msg("m1"));
        Recorder added = new Recorder();
        hooks.add(added);
        notifier.published(new APIUpdateInstanceOfferingEvent("m1"));
        assertEquals(1, first.calls.size());
        assertEquals(1, added.calls.size());
    }

    @Test
    public void aHookRemovedBeforePublishIsNotCalled() {
        Recorder removed = new Recorder();
        Recorder kept = new Recorder();
        hooks.add(removed);
        hooks.add(kept);
        notifier.delivered(msg("m1"));
        hooks.remove(removed);
        notifier.published(new APIUpdateInstanceOfferingEvent("m1"));
        assertTrue(removed.calls.isEmpty());
        assertEquals(1, kept.calls.size());
    }

    @Test
    public void pendingEntriesAreBounded() {
        hooks.add(new Recorder());
        for (int i = 0; i <= MessageDoneNotifier.MAX_PENDING; i++) {
            notifier.delivered(msg("m" + i));
        }
        assertEquals(MessageDoneNotifier.MAX_PENDING, notifier.pending.size());
        assertFalse(notifier.pending.containsKey("m0"));
        assertTrue(notifier.pending.containsKey("m" + MessageDoneNotifier.MAX_PENDING));
    }

    @Test
    public void aHookThatRunsTooLongIsInterrupted() throws Exception {
        CountDownLatch started = new CountDownLatch(1);
        CountDownLatch interrupted = new CountDownLatch(1);
        hooks.add(new Recorder() {
            @Override
            public void done(APIMessage msg, APIEvent evt) {
                started.countDown();
                try {
                    Thread.sleep(TimeUnit.MINUTES.toMillis(5));
                } catch (InterruptedException e) {
                    interrupted.countDown();
                }
            }
        });
        ExecutorService pool = Executors.newSingleThreadExecutor();
        try {
            // the platform's pool, whose timeout task runs as soon as the hook has started
            Object thdf = Proxy.newProxyInstance(getClass().getClassLoader(), new Class[]{ThreadFacade.class},
                    (proxy, method, args) -> {
                        if (method.getName().equals("submit")) {
                            return pool.submit(((Task<?>) args[0])::call);
                        }
                        if (method.getName().equals("submitTimeoutTask")) {
                            started.await();
                            ((Runnable) args[0]).run();
                        }
                        return null;
                    });
            MessageDoneNotifier platform = new MessageDoneNotifier();
            set(platform, "thdf", thdf);
            set(platform, "pluginRgty", Proxy.newProxyInstance(getClass().getClassLoader(),
                    new Class[]{PluginRegistry.class}, (proxy, method, args) -> hooks));
            platform.delivered(msg("m1"));
            platform.published(new APIUpdateInstanceOfferingEvent("m1"));
            assertTrue(interrupted.await(10, TimeUnit.SECONDS));
        } finally {
            pool.shutdownNow();
        }
    }

    private static void set(MessageDoneNotifier n, String field, Object value) throws Exception {
        Field f = MessageDoneNotifier.class.getDeclaredField(field);
        f.setAccessible(true);
        f.set(n, value);
    }
}
