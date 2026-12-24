package org.zstack.test.unittest.core;

import org.junit.Assert;
import org.junit.Test;
import org.zstack.core.cloudbus.ManagementNodeNotFoundException;
import org.zstack.core.cloudbus.ResourceDestinationMaker.NodeInfo;
import org.zstack.core.cloudbus.ResourceDestinationMakerImpl;
import org.zstack.core.db.DatabaseFacade;
import org.zstack.header.managementnode.ManagementNodeInventory;
import org.zstack.header.managementnode.ManagementNodeState;
import org.zstack.header.managementnode.ManagementNodeVO;

import java.lang.reflect.Field;
import java.lang.reflect.Proxy;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

public class ResourceDestinationMakerCase {
    private final CountDownLatch asked = new CountDownLatch(1);
    private final CountDownLatch answer = new CountDownLatch(1);

    private ResourceDestinationMakerImpl ringOverASlowDatabase(ManagementNodeVO record) throws Exception {
        ResourceDestinationMakerImpl ring = new ResourceDestinationMakerImpl();
        Field dbf = ResourceDestinationMakerImpl.class.getDeclaredField("dbf");
        dbf.setAccessible(true);
        dbf.set(ring, Proxy.newProxyInstance(getClass().getClassLoader(), new Class[]{DatabaseFacade.class}, (proxy, method, args) -> {
            asked.countDown();
            answer.await();
            return record;
        }));
        return ring;
    }

    private static ManagementNodeInventory node(String uuid) {
        ManagementNodeInventory inv = new ManagementNodeInventory();
        inv.setUuid(uuid);
        return inv;
    }

    @Test
    public void theRingAnswersWhileTheDatabaseDoesNot() throws Exception {
        ResourceDestinationMakerImpl ring = ringOverASlowDatabase(null);
        ManagementNodeInventory here = node("here");
        ring.nodeJoin(here);

        ExecutorService threads = Executors.newFixedThreadPool(2);
        try {
            Future<?> replyToALostNode = threads.submit(() -> ring.getNodeInfo("lost"));
            Assert.assertTrue(asked.await(10, TimeUnit.SECONDS));

            Assert.assertEquals("here", threads.submit(() -> ring.makeDestination("a resource")).get(10, TimeUnit.SECONDS));
            // the stop of a management node comes through here
            threads.submit(() -> ring.iAmDead(here)).get(10, TimeUnit.SECONDS);

            answer.countDown();
            try {
                replyToALostNode.get(10, TimeUnit.SECONDS);
                Assert.fail("a node without a record is known");
            } catch (ExecutionException e) {
                Assert.assertTrue(e.getCause() instanceof ManagementNodeNotFoundException);
            }
        } finally {
            answer.countDown();
            threads.shutdownNow();
        }
    }

    @Test
    public void aNodeThatLeavesDuringTheQueryStaysOutOfTheRing() throws Exception {
        ManagementNodeVO record = new ManagementNodeVO();
        record.setUuid("lost");
        record.setHostName("10.0.0.2");
        record.setState(ManagementNodeState.RUNNING);
        ResourceDestinationMakerImpl ring = ringOverASlowDatabase(record);

        ExecutorService thread = Executors.newSingleThreadExecutor();
        try {
            Future<NodeInfo> reply = thread.submit(() -> ring.getNodeInfo("lost"));
            Assert.assertTrue(asked.await(10, TimeUnit.SECONDS));
            ring.nodeLeft(node("lost"));
            answer.countDown();

            Assert.assertEquals("10.0.0.2", reply.get(10, TimeUnit.SECONDS).getNodeIP());
            Assert.assertFalse(ring.isNodeInCircle("lost"));
        } finally {
            answer.countDown();
            thread.shutdownNow();
        }

        // nobody has left since this query
        Assert.assertEquals("10.0.0.2", ring.getNodeInfo("lost").getNodeIP());
        Assert.assertTrue(ring.isNodeInCircle("lost"));
    }
}
