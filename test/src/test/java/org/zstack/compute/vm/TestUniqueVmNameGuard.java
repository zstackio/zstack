package org.zstack.compute.vm;

import org.junit.After;
import org.junit.Test;
import org.zstack.header.apimediator.ApiMessageInterceptionException;
import org.zstack.header.errorcode.ErrorCode;
import org.zstack.header.errorcode.OperationFailureException;
import org.zstack.header.exception.CloudRuntimeException;
import org.zstack.header.identity.SessionInventory;
import org.zstack.header.vm.APICreateVmInstanceMsg;
import org.zstack.header.vm.VmInstanceState;
import org.zstack.header.vm.VmInstanceVO;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertSame;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;
import static org.zstack.utils.clouderrorcode.CloudOperationsErrorCode.ORG_ZSTACK_COMPUTE_VM_10201;
import static org.zstack.utils.clouderrorcode.CloudOperationsErrorCode.ORG_ZSTACK_COMPUTE_VM_10375;

/**
 * UniqueVmNameGuard with a fake database: a map of the vms' names and one lock, both shared by the management nodes.
 */
public class TestUniqueVmNameGuard {
    private static final String WRITTEN = "written";

    private final Map<String, String> names = new ConcurrentHashMap<>();
    private final Semaphore databaseLock = new Semaphore(1);
    private final AtomicInteger lookups = new AtomicInteger();
    private final AtomicInteger locks = new AtomicInteger();
    private final ExecutorService requests = Executors.newCachedThreadPool();
    // the first lookup answers when a second one was made too, or after a while: two requests which nothing keeps apart
    // have then both looked before either writes
    private final CountDownLatch bothLooked = new CountDownLatch(2);
    private boolean settingOn = true;
    private boolean releaseFails;

    private class Node extends UniqueVmNameGuard {
        Node() {
            super(1);
        }

        @Override
        boolean isEnabled() {
            return settingOn;
        }

        @Override
        boolean isTaken(String name, String exceptVmUuid) {
            lookups.incrementAndGet();
            boolean taken = names.entrySet().stream()
                    .anyMatch(vm -> !vm.getKey().equals(exceptVmUuid) && vm.getValue().equals(name));
            bothLooked.countDown();
            try {
                bothLooked.await(300, TimeUnit.MILLISECONDS);
            } catch (InterruptedException e) {
                throw new CloudRuntimeException(e);
            }
            return taken;
        }

        @Override
        Runnable lockDatabase(long seconds) {
            locks.incrementAndGet();
            try {
                if (!databaseLock.tryAcquire(seconds, TimeUnit.SECONDS)) {
                    // as GLock
                    throw new CloudRuntimeException(String.format("lock failed, timeout after %s seconds", seconds));
                }
            } catch (InterruptedException e) {
                throw new CloudRuntimeException(e);
            }
            return () -> {
                databaseLock.release();
                if (releaseFails) {
                    throw new CloudRuntimeException("cannot release");
                }
            };
        }

        @Override
        ErrorCode error(String globalErrorCode, String fmt, Object... args) {
            return coded(globalErrorCode, String.format(fmt, args));
        }

        @Override
        VmInstanceVO findHolder(String name, String exceptVmUuid) {
            return names.entrySet().stream()
                    .filter(vm -> !vm.getKey().equals(exceptVmUuid) && vm.getValue().equals(name))
                    .findFirst()
                    .map(entry -> {
                        VmInstanceVO vo = new VmInstanceVO();
                        vo.setUuid(entry.getKey());
                        vo.setName(entry.getValue());
                        vo.setState(VmInstanceState.Running);
                        return vo;
                    })
                    .orElse(null);
        }
    }

    private final Node node = new Node();

    @After
    public void tearDown() {
        requests.shutdownNow();
    }

    private static ErrorCode coded(String globalErrorCode, String details) {
        ErrorCode error = new ErrorCode("SYS.1006", "operation error", details);
        error.setGlobalErrorCode(globalErrorCode);
        return error;
    }

    // one request: WRITTEN or the code and text of its error
    private String write(UniqueVmNameGuard node, String vmUuid, String name) {
        try {
            return node.write(vmUuid, name, () -> coded("TAKEN", name + " already exists"), () -> {
                names.put(vmUuid, name);
                return WRITTEN;
            });
        } catch (OperationFailureException e) {
            return e.getErrorCode().getGlobalErrorCode() + ": " + e.getErrorCode().getDetails();
        }
    }

    // the outcomes of two requests at the same moment, sorted
    private List<String> together(UniqueVmNameGuard node1, String name1, UniqueVmNameGuard node2, String name2) throws Exception {
        Future<String> vm1 = requests.submit(() -> write(node1, "vm1", name1));
        Future<String> vm2 = requests.submit(() -> write(node2, "vm2", name2));
        List<String> outcomes = new ArrayList<>(Arrays.asList(vm1.get(10, TimeUnit.SECONDS), vm2.get(10, TimeUnit.SECONDS)));
        Collections.sort(outcomes);
        return outcomes;
    }

    @Test
    public void oneOfTwoRequestsAtTheSameMomentGetsTheName() throws Exception {
        assertEquals(Arrays.asList("TAKEN: web already exists", WRITTEN), together(node, "web", node, "web"));
        assertEquals(1, names.size());
    }

    @Test
    public void oneOfTwoRequestsOnTwoManagementNodesGetsTheName() throws Exception {
        assertEquals(Arrays.asList("TAKEN: web already exists", WRITTEN), together(node, "web", new Node(), "web"));
        assertEquals(1, names.size());
    }

    @Test
    public void differentNamesAtTheSameMomentAreBothWritten() throws Exception {
        assertEquals(Arrays.asList(WRITTEN, WRITTEN), together(node, "web", new Node(), "db"));
    }

    @Test
    public void settingOffWritesWithoutLockAndLookup() throws Exception {
        settingOn = false;
        assertEquals(Arrays.asList(WRITTEN, WRITTEN), together(node, "web", node, "web"));
        assertEquals(2, names.size());
        assertEquals(0, locks.get());
        assertEquals(0, lookups.get());
    }

    @Test
    public void writeWithoutANameToCheckTakesNoLockAndNoLookup() {
        assertEquals(WRITTEN, node.write("vm1", null, () -> coded("TAKEN", ""), () -> WRITTEN));
        assertEquals(0, locks.get());
        assertEquals(0, lookups.get());
    }

    @Test
    public void aVmKeepsItsOwnName() {
        names.put("vm1", "web");
        assertEquals(WRITTEN, write(node, "vm1", "web"));
        assertEquals("TAKEN: web already exists", write(node, "vm2", "web"));
    }

    @Test
    public void aFailedWriteReleasesTheLockAndKeepsItsError() {
        IllegalStateException failure = new IllegalStateException("insert failed");
        try {
            node.write("vm1", "web", () -> coded("TAKEN", ""), () -> {
                throw failure;
            });
            fail("the failure of the write is lost");
        } catch (IllegalStateException e) {
            assertSame(failure, e);
        }
        assertEquals(1, databaseLock.availablePermits());
        assertEquals(WRITTEN, write(node, "vm2", "web"));
        assertEquals(WRITTEN, write(new Node(), "vm3", "db"));
    }

    @Test
    public void aLockHeldOnAnotherNodeGivesAClearErrorInTime() throws Exception {
        databaseLock.acquire();
        assertBusy(write(node, "vm1", "web"));
        assertTrue(names.isEmpty());

        databaseLock.release();
        assertEquals(WRITTEN, write(node, "vm1", "web"));
    }

    @Test
    public void aSlowWriteOnThisNodeGivesTheNextRequestAClearErrorInTime() throws Exception {
        CountDownLatch writing = new CountDownLatch(1);
        CountDownLatch finish = new CountDownLatch(1);
        Future<String> slow = requests.submit(() -> node.write("vm1", "web", () -> coded("TAKEN", ""), () -> {
            writing.countDown();
            try {
                finish.await(10, TimeUnit.SECONDS);
            } catch (InterruptedException e) {
                throw new CloudRuntimeException(e);
            }
            return WRITTEN;
        }));
        assertTrue(writing.await(5, TimeUnit.SECONDS));

        // it waits without a database connection: only the slow request has asked the database for the lock
        assertBusy(write(node, "vm2", "db"));
        assertEquals(1, locks.get());
        assertFalse(slow.isDone());

        finish.countDown();
        assertEquals(WRITTEN, slow.get(5, TimeUnit.SECONDS));
        assertEquals(WRITTEN, write(node, "vm2", "db"));
    }

    private static void assertBusy(String outcome) {
        assertTrue(outcome, outcome.startsWith(ORG_ZSTACK_COMPUTE_VM_10375 + ": "));
        assertTrue(outcome, outcome.contains("within 1 seconds"));
    }

    @Test
    public void aFailedReleaseDoesNotFailAWrittenName() {
        releaseFails = true;
        assertEquals(WRITTEN, write(node, "vm1", "web"));
        assertEquals("TAKEN: web already exists", write(node, "vm2", "web"));
    }

    @Test
    public void theMarkOfACheckedRequestReachesTheCreateMessage() {
        APICreateVmInstanceMsg api = new APICreateVmInstanceMsg();
        api.setSession(new SessionInventory());
        api.setCpuNum(1);
        api.setMemorySize(1L);
        assertFalse(UniqueVmNameGuard.isNameChecked(NewVmInstanceMsgBuilder.fromAPINewVmInstanceMsg(api)));

        UniqueVmNameGuard.markNameChecked(api);
        assertTrue(UniqueVmNameGuard.isNameChecked(NewVmInstanceMsgBuilder.fromAPINewVmInstanceMsg(api)));
    }

    // whoever asks (the guard does not know) may not be allowed to see the vm that holds the name
    @Test
    public void theRefusalNamesNoOtherVm() {
        names.put("vm-abc", "web");
        String refusal = "could not create vm, a vm with the name [web] already exists";
        try {
            node.doCheckName("web");
            fail("a taken name was not refused");
        } catch (ApiMessageInterceptionException e) {
            assertEquals(ORG_ZSTACK_COMPUTE_VM_10201, e.getError().getGlobalErrorCode());
            assertEquals(refusal, e.getError().getDetails());
        }
        ErrorCode atTheWrite = node.nameTaken("web", "vm-new");
        assertEquals(ORG_ZSTACK_COMPUTE_VM_10201, atTheWrite.getGlobalErrorCode());
        assertEquals(refusal, atTheWrite.getDetails());
    }

    @Test
    public void anUpdateThatKeepsTheNameIsNoRename() {
        names.put("vm1", "web");
        names.put("vm2", "web");
        assertNull(UniqueVmNameGuard.newName("web", "web"));
        assertNull(UniqueVmNameGuard.newName("web", null));
        assertEquals(WRITTEN, node.write("vm1", UniqueVmNameGuard.newName("web", "web"), () -> coded("TAKEN", ""), () -> WRITTEN));

        assertEquals("db", UniqueVmNameGuard.newName("web", "db"));
        assertEquals("WEB", UniqueVmNameGuard.newName("web", "WEB"));
        assertEquals("web", UniqueVmNameGuard.newName(null, "web"));
    }

    @Test
    public void checkPassesAFreeName() {
        node.doCheckName("web");
    }

    @Test
    public void checkDoesNothingWhileTheSettingIsOff() {
        settingOn = false;
        names.put("vm-abc", "web");
        node.doCheckName("web");
    }

    @Test
    public void checkIgnoresNoName() {
        names.put("vm-abc", "web");
        node.doCheckName(null);
    }
}
