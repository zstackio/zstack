package org.zstack.network.service.virtualrouter;

import org.junit.Test;
import org.zstack.core.plugin.RouterPluginSnapshot;

import java.io.IOException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;

import static org.junit.Assert.assertEquals;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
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
