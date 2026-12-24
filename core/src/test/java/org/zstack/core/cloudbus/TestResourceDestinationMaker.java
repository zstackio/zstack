package org.zstack.core.cloudbus;

import org.junit.Assert;
import org.junit.Test;
import org.zstack.core.db.DatabaseFacade;
import org.zstack.header.managementnode.ManagementNodeInventory;

import java.lang.reflect.Field;
import java.lang.reflect.Proxy;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

public class TestResourceDestinationMaker {
    @Test
    public void theRingAnswersWhileTheDatabaseDoesNot() throws Exception {
        CountDownLatch asked = new CountDownLatch(1);
        CountDownLatch answer = new CountDownLatch(1);
        ResourceDestinationMakerImpl ring = new ResourceDestinationMakerImpl();
        Field dbf = ResourceDestinationMakerImpl.class.getDeclaredField("dbf");
        dbf.setAccessible(true);
        dbf.set(ring, Proxy.newProxyInstance(getClass().getClassLoader(), new Class[]{DatabaseFacade.class}, (proxy, method, args) -> {
            asked.countDown();
            answer.await();
            return null;
        }));
        ManagementNodeInventory here = new ManagementNodeInventory();
        here.setUuid("here");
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
}
