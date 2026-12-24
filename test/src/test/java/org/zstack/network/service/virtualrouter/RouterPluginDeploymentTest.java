package org.zstack.network.service.virtualrouter;

import com.google.common.collect.ImmutableMap;
import org.junit.Test;
import org.zstack.core.plugin.RouterPluginSnapshot;

import java.io.IOException;
import java.lang.reflect.Field;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;

import static org.junit.Assert.assertEquals;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

public class RouterPluginDeploymentTest {
    // Only a lifecycle delivery starts a failed program again. A reconnect that comes while a poll delivers waits for
    // it, and when its own delivery fails, the next one must still be a lifecycle delivery.
    @Test(timeout = 60000)
    public void aPollDoesNotAnswerForTheReconnectThatWaitsForIt() throws Exception {
        RouterPluginSnapshot snapshots = mock(RouterPluginSnapshot.class);
        when(snapshots.prepare(any())).thenReturn(mock(RouterPluginSnapshot.Snapshot.class));
        when(snapshots.current(any())).thenReturn(true);
        when(snapshots.canReuse(any(), any())).thenReturn(true);
        when(snapshots.finish(any(), any())).thenReturn(true);
        List<Boolean> lifecycle = Collections.synchronizedList(new ArrayList<>());
        CountDownLatch polling = new CountDownLatch(1), reconnecting = new CountDownLatch(1);
        RouterPluginDeployment.Binding binding = new RouterPluginDeployment.Binding(new RouterPluginDeployment.Sender() {
            @Override
            public Map<String, Map<String, String>> reconcile(String router, RouterPluginChannel.RouterSet set, boolean l)
                    throws IOException {
                lifecycle.add(l);
                if (lifecycle.size() == 1) {
                    polling.countDown();
                    try {
                        reconnecting.await();
                    } catch (InterruptedException e) {
                        throw new IOException(e);
                    }
                } else if (lifecycle.size() == 2) {
                    throw new IOException("the router does not answer");
                }
                return Collections.emptyMap();
            }

            @Override
            public Map<String, Map<String, String>> status(String router) {
                return Collections.emptyMap();
            }
        }, null);
        RouterPluginDeployment deployment = new RouterPluginDeployment(snapshots, router -> binding, router -> {
        });

        Thread poll = new Thread(() -> deliver(deployment, true));
        poll.start();
        polling.await();
        Thread reconnect = new Thread(() -> deliver(deployment, false));
        reconnect.start();
        while (reconnect.getState() != Thread.State.BLOCKED) {
            Thread.sleep(10);
        }
        reconnecting.countDown();
        poll.join();
        reconnect.join();
        deliver(deployment, true);
        deliver(deployment, true);
        assertEquals(Arrays.asList(false, true, true, false), lifecycle);
    }

    // The answer of a router whose system never takes plugins stays the same. It is asked again only when its set
    // changes or it starts or reconnects, not every 15 seconds.
    @Test
    public void aRouterWhoseSystemNeverTakesPluginsIsAskedOnce() throws Exception {
        RouterPluginSnapshot snapshots = mock(RouterPluginSnapshot.class);
        RouterPluginSnapshot.Receipt refused = mock(RouterPluginSnapshot.Receipt.class);
        RouterPluginSnapshot.Snapshot first = snapshot(refused), later = snapshot(mock(RouterPluginSnapshot.Receipt.class));
        when(snapshots.prepare(any())).thenReturn(first, later);
        when(snapshots.current(any())).thenReturn(true);
        when(snapshots.finish(any(), any())).thenReturn(true);
        List<Boolean> asked = new ArrayList<>();
        RouterPluginDeployment deployment = refusing(snapshots, asked, true);

        deliver(deployment, false);
        deliver(deployment, true);
        deliver(deployment, true);
        assertEquals("a poll asked again", Collections.singletonList(true), asked);

        when(snapshots.current(refused)).thenReturn(false);
        deliver(deployment, true);
        deliver(deployment, true);
        assertEquals("another set is offered once", Arrays.asList(true, false), asked);

        deliver(deployment, false);
        deliver(deployment, true);
        assertEquals("a reconnect asks again, once", Arrays.asList(true, false, true), asked);
    }

    // An older agent has no runtime yet: a reconnect replaces it, and until then every poll looks for it.
    @Test
    public void aRouterWithoutTheRuntimeIsAskedAtEveryPoll() throws Exception {
        RouterPluginSnapshot snapshots = mock(RouterPluginSnapshot.class);
        RouterPluginSnapshot.Snapshot snapshot = snapshot(mock(RouterPluginSnapshot.Receipt.class));
        when(snapshots.prepare(any())).thenReturn(snapshot);
        when(snapshots.current(any())).thenReturn(true);
        when(snapshots.finish(any(), any())).thenReturn(true);
        List<Boolean> asked = new ArrayList<>();
        RouterPluginDeployment deployment = refusing(snapshots, asked, false);

        deliver(deployment, false);
        deliver(deployment, true);
        deliver(deployment, true);
        assertEquals(Arrays.asList(true, true, true), asked);
    }

    // The router knows nothing of a plugin that was not sent to it, or runs its version from before.
    @Test
    public void aPluginLeftOutIsShownUntilTheNextDelivery() throws Exception {
        Map<String, String> running = ImmutableMap.of("state", "Running", "sha256", "s"),
                kept = ImmutableMap.of("state", "Running", "sha256", "s", "fillInDigest", "d"),
                refused = ImmutableMap.of("state", "Refused", "reason", "why");
        Map<String, Map<String, String>> sent = ImmutableMap.of("runs", running, "kept", refused, "absent", refused);
        RouterPluginSnapshot snapshots = mock(RouterPluginSnapshot.class);
        RouterPluginSnapshot.Snapshot snapshot = snapshot(mock(RouterPluginSnapshot.Receipt.class));
        when(snapshots.prepare(any())).thenReturn(snapshot);
        when(snapshots.current(any())).thenReturn(true);
        when(snapshots.canReuse(any(), any())).thenReturn(true);
        when(snapshots.finish(any(), any())).thenReturn(true);
        RouterPluginDeployment.Binding binding = new RouterPluginDeployment.Binding(new RouterPluginDeployment.Sender() {
            @Override
            public Map<String, Map<String, String>> reconcile(String router, RouterPluginChannel.RouterSet set, boolean l) {
                return sent;
            }

            @Override
            public Map<String, Map<String, String>> status(String router) {
                return ImmutableMap.of("runs", running, "kept", kept);
            }
        }, null);
        RouterPluginDeployment deployment = new RouterPluginDeployment(snapshots, router -> binding, router -> {
        });

        deliver(deployment, false);
        deliver(deployment, true);
        verify(snapshots).recordRuntime("router-1", sent);
        // with the fill-ins the router reports, or every poll would send them again
        verify(snapshots).recordRuntime("router-1", ImmutableMap.of("runs", running, "kept", ImmutableMap.of("state", "Refused",
                "reason", "why", "runs", "s", "fillInDigest", "d"), "absent", refused));
    }

    private static RouterPluginDeployment refusing(RouterPluginSnapshot snapshots, List<Boolean> asked, boolean permanent) {
        RouterPluginDeployment.Binding binding = new RouterPluginDeployment.Binding(new RouterPluginDeployment.Sender() {
            @Override
            public Map<String, Map<String, String>> reconcile(String router, RouterPluginChannel.RouterSet set, boolean l) {
                asked.add(l);
                throw new RouterPluginSnapshot.Refused(RouterPluginSnapshot.Delivery.IncompatibleTarget, permanent);
            }

            @Override
            public Map<String, Map<String, String>> status(String router) {
                return Collections.emptyMap();
            }
        }, null);
        return new RouterPluginDeployment(snapshots, router -> binding, router -> {
        });
    }

    private static RouterPluginSnapshot.Snapshot snapshot(RouterPluginSnapshot.Receipt receipt) throws Exception {
        RouterPluginSnapshot.Snapshot snapshot = mock(RouterPluginSnapshot.Snapshot.class);
        Field field = RouterPluginSnapshot.Snapshot.class.getField("receipt");
        field.setAccessible(true);
        field.set(snapshot, receipt);
        return snapshot;
    }

    private static void deliver(RouterPluginDeployment deployment, boolean poll) {
        try {
            if (poll) {
                deployment.poll("router-1");
            } else {
                deployment.synchronize("router-1");
            }
        } catch (Exception failed) {
            // as the callers do: the next poll delivers again
        }
    }
}
