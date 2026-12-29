package org.zstack.kvm;

import org.junit.After;
import org.junit.Test;
import org.zstack.core.plugin.FeaturePluginHookCalls;
import org.zstack.core.thread.ThreadFacade;
import org.zstack.header.errorcode.ErrorCode;
import org.zstack.header.errorcode.OperationFailureException;
import org.zstack.header.plugin.contract.AgentCommandPayload;

import java.lang.reflect.Field;
import java.lang.reflect.Proxy;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

/**
 * KvmAgentCommandPayloadAdapter with the plugins' hooks added and removed as the loader does, a ThreadFacade that runs
 * a submitted task on a thread of its own, and errors made without the platform's error facade.
 */
public class TestKvmAgentCommandPayloadAdapter {
    private static final String START = "http://127.0.0.1:7070" + KVMConstant.KVM_START_VM_PATH;
    private final ExecutorService pool = Executors.newCachedThreadPool();

    private KvmAgentCommandPayloadAdapter adapter(long boundMillis) throws Exception {
        KvmAgentCommandPayloadAdapter adapter = new KvmAgentCommandPayloadAdapter(boundMillis);
        adapter.calls = calls("AgentCommandPayload");
        Field f = KvmAgentCommandPayloadAdapter.class.getDeclaredField("thdf");
        f.setAccessible(true);
        f.set(adapter, Proxy.newProxyInstance(getClass().getClassLoader(), new Class[]{ThreadFacade.class},
                (proxy, method, args) -> method.getName().equals("syncSubmit") ? pool.submit((Callable<?>) args[0]) : null));
        return adapter;
    }

    // the calls of a hook kind, with errors made without the platform's error facade
    static FeaturePluginHookCalls calls(String hookInterface) {
        return new FeaturePluginHookCalls(hookInterface, FeaturePluginHookCalls.CONCURRENT_CALLS) {
            @Override
            protected ErrorCode error(String fmt, Object... args) {
                return new ErrorCode("ORG_ZSTACK_PLUGIN_SDK_10002", "operation error", String.format(fmt, args));
            }

            @Override
            protected ErrorCode codedError(String globalErrorCode, String fmt, Object... args) {
                // as Platform.operr makes it
                ErrorCode error = new ErrorCode("SYS.1006", "operation error", String.format(fmt, args));
                error.setGlobalErrorCode(globalErrorCode);
                error.setFormatArgs(Arrays.stream(args).map(String::valueOf).toArray(String[]::new));
                return error;
            }
        };
    }

    @After
    public void tearDown() {
        pool.shutdownNow();
    }

    static class Hook implements AgentCommandPayload {
        final List<String> paths;
        final Map<String, Object> data;
        Object[] call;

        Hook(String path, Map<String, Object> data) {
            this.paths = Collections.singletonList(path);
            this.data = data;
        }

        @Override
        public List<String> paths() {
            return paths;
        }

        @Override
        public Map<String, Object> payload(String path, String hostUuid, Map<String, Object> command) {
            call = new Object[]{path, hostUuid, command};
            return data;
        }
    }

    private static LinkedHashMap command() {
        LinkedHashMap cmd = new LinkedHashMap();
        cmd.put("vmInstanceUuid", "vm1");
        return cmd;
    }

    private static Map header() {
        Map<String, String> header = new HashMap<>();
        header.put(KVMConstant.PLUGIN_HOOK_HOST_UUID, "host1");
        return header;
    }

    private static String text(ErrorCode err) {
        StringBuilder b = new StringBuilder();
        for (ErrorCode e = err; e != null; e = e.getCause()) {
            b.append(e.getDetails()).append("; ");
        }
        return b.toString();
    }

    @Test
    public void aPayloadIsPlacedUnderItsPluginId() throws Exception {
        KvmAgentCommandPayloadAdapter adapter = adapter(5000);
        Hook hook = new Hook(KVMConstant.KVM_START_VM_PATH, Collections.singletonMap("cpu", "baseline"));
        adapter.add("p1", Collections.singletonList(hook));
        LinkedHashMap addons = adapter.kvmBeforeAsyncJsonPostExtensionPoint(START, command(), header());
        assertEquals(Collections.singletonMap("plugins", Collections.singletonMap("p1",
                Collections.singletonMap("cpu", "baseline"))), addons);
        assertEquals(KVMConstant.KVM_START_VM_PATH, hook.call[0]);
        assertEquals("host1", hook.call[1]);
    }

    @Test
    public void twoPluginsDoNotOverwriteEachOther() throws Exception {
        KvmAgentCommandPayloadAdapter adapter = adapter(5000);
        adapter.add("p1", Collections.singletonList(new Hook(KVMConstant.KVM_START_VM_PATH,
                Collections.singletonMap("k", "one"))));
        adapter.add("p2", Collections.singletonList(new Hook(KVMConstant.KVM_START_VM_PATH,
                Collections.singletonMap("k", "two"))));
        Map plugins = (Map) adapter.kvmBeforeAsyncJsonPostExtensionPoint(START, command(), header()).get("plugins");
        assertEquals(2, plugins.size());
        assertEquals(Collections.singletonMap("k", "one"), plugins.get("p1"));
        assertEquals(Collections.singletonMap("k", "two"), plugins.get("p2"));
    }

    @Test
    public void aPathNoHookListsGetsNothing() throws Exception {
        KvmAgentCommandPayloadAdapter adapter = adapter(5000);
        Hook hook = new Hook(KVMConstant.KVM_START_VM_PATH, Collections.singletonMap("k", "v"));
        adapter.add("p1", Collections.singletonList(hook));
        assertTrue(adapter.kvmBeforeAsyncJsonPostExtensionPoint("http://127.0.0.1:7070" + KVMConstant.KVM_STOP_VM_PATH,
                command(), header()).isEmpty());
        assertEquals(null, hook.call);
    }

    @Test
    public void aPayloadThatThrowsFailsTheCallNamingThePlugin() throws Exception {
        KvmAgentCommandPayloadAdapter adapter = adapter(5000);
        adapter.add("p1", Collections.singletonList(new Hook(KVMConstant.KVM_START_VM_PATH, null) {
            @Override
            public Map<String, Object> payload(String path, String hostUuid, Map<String, Object> command) {
                throw new IllegalStateException("no baseline");
            }
        }));
        try {
            adapter.kvmBeforeAsyncJsonPostExtensionPoint(START, command(), header());
            fail("the call goes on");
        } catch (OperationFailureException e) {
            String text = text(e.getErrorCode());
            assertEquals("feature plugin[p1] failed in AgentCommandPayload: java.lang.IllegalStateException: no baseline; ", text);
        }
    }

    @Test
    public void aPayloadThatSleepsFailsTheCallWithinTheBound() throws Exception {
        KvmAgentCommandPayloadAdapter adapter = adapter(200);
        adapter.add("p1", Collections.singletonList(new Hook(KVMConstant.KVM_START_VM_PATH, null) {
            @Override
            public Map<String, Object> payload(String path, String hostUuid, Map<String, Object> command) {
                try {
                    Thread.sleep(2000);
                } catch (InterruptedException ignored) {
                    // the pool is shut down at the end of the test
                }
                return Collections.singletonMap("k", "late");
            }
        }));
        long start = System.currentTimeMillis();
        try {
            adapter.kvmBeforeAsyncJsonPostExtensionPoint(START, command(), header());
            fail("the call goes on");
        } catch (OperationFailureException e) {
            long took = System.currentTimeMillis() - start;
            assertTrue(String.valueOf(took), took < 1000);
            String text = text(e.getErrorCode());
            assertEquals("feature plugin[p1] failed in AgentCommandPayload: did not finish in 0.2 s; ", text);
        }
    }

    @Test
    public void aHookWithAllItsCallsPastTheBoundFailsItsNextCallAtOnce() throws Exception {
        KvmAgentCommandPayloadAdapter adapter = adapter(200);
        CountDownLatch release = new CountDownLatch(1);
        AtomicInteger calls = new AtomicInteger();
        adapter.add("p1", Collections.singletonList(new Hook(KVMConstant.KVM_START_VM_PATH,
                Collections.singletonMap("k", "v")) {
            @Override
            public Map<String, Object> payload(String path, String hostUuid, Map<String, Object> command) {
                if (calls.incrementAndGet() <= FeaturePluginHookCalls.CONCURRENT_CALLS) {
                    try {
                        release.await();
                    } catch (InterruptedException ignored) {
                        // the pool is shut down at the end of the test
                    }
                }
                return super.payload(path, hostUuid, command);
            }
        }));
        for (int i = 0; i < FeaturePluginHookCalls.CONCURRENT_CALLS; i++) {
            try {
                adapter.kvmBeforeAsyncJsonPostExtensionPoint(START, command(), header());
                fail("the call goes on");
            } catch (OperationFailureException e) {
                assertTrue(text(e.getErrorCode()), text(e.getErrorCode()).contains("did not finish in 0.2 s"));
            }
        }
        // the hook is not called again while all these calls run
        long start = System.currentTimeMillis();
        try {
            adapter.kvmBeforeAsyncJsonPostExtensionPoint(START, command(), header());
            fail("the call goes on");
        } catch (OperationFailureException e) {
            assertTrue(String.valueOf(System.currentTimeMillis() - start), System.currentTimeMillis() - start < 100);
            String text = text(e.getErrorCode());
            assertEquals("feature plugin[p1] failed in AgentCommandPayload: an earlier call has not finished; ", text);
        }
        assertEquals(FeaturePluginHookCalls.CONCURRENT_CALLS, calls.get());
        // once they end, a later call runs
        release.countDown();
        long deadline = System.currentTimeMillis() + 2000;
        while (true) {
            try {
                assertEquals(Collections.singletonMap("plugins", Collections.singletonMap("p1",
                        Collections.singletonMap("k", "v"))),
                        adapter.kvmBeforeAsyncJsonPostExtensionPoint(START, command(), header()));
                break;
            } catch (OperationFailureException e) {
                assertTrue("the hook stays blocked", System.currentTimeMillis() < deadline);
                Thread.sleep(50);
            }
        }
        assertEquals(FeaturePluginHookCalls.CONCURRENT_CALLS + 1, calls.get());
    }

    @Test
    public void aNewLoadOfThePluginIsNotHeldByTheOldLoadsCall() throws Exception {
        KvmAgentCommandPayloadAdapter adapter = adapter(200);
        CountDownLatch release = new CountDownLatch(1);
        adapter.add("p1", Collections.singletonList(new Hook(KVMConstant.KVM_START_VM_PATH, null) {
            @Override
            public Map<String, Object> payload(String path, String hostUuid, Map<String, Object> command) {
                try {
                    release.await();
                } catch (InterruptedException ignored) {
                    // the pool is shut down at the end of the test
                }
                return null;
            }
        }));
        try {
            adapter.kvmBeforeAsyncJsonPostExtensionPoint(START, command(), header());
            fail("the call goes on");
        } catch (OperationFailureException e) {
            assertTrue(text(e.getErrorCode()), text(e.getErrorCode()).contains("did not finish in 0.2 s"));
        }
        // the plugin is upgraded while the old load's call still runs: the new hook answers
        adapter.remove("p1");
        adapter.add("p1", Collections.singletonList(new Hook(KVMConstant.KVM_START_VM_PATH,
                Collections.singletonMap("k", "new"))));
        assertEquals(Collections.singletonMap("plugins", Collections.singletonMap("p1",
                Collections.singletonMap("k", "new"))),
                adapter.kvmBeforeAsyncJsonPostExtensionPoint(START, command(), header()));
        release.countDown();
    }

    @Test
    public void aNullPayloadAddsNothing() throws Exception {
        KvmAgentCommandPayloadAdapter adapter = adapter(5000);
        Hook hook = new Hook(KVMConstant.KVM_START_VM_PATH, null);
        adapter.add("p1", Collections.singletonList(hook));
        assertTrue(adapter.kvmBeforeAsyncJsonPostExtensionPoint(START, command(), header()).isEmpty());
        assertTrue(hook.call != null);
    }

    @Test
    public void theCommandGivenIsACopy() throws Exception {
        KvmAgentCommandPayloadAdapter adapter = adapter(5000);
        Hook hook = new Hook(KVMConstant.KVM_START_VM_PATH, null) {
            @Override
            public Map<String, Object> payload(String path, String hostUuid, Map<String, Object> command) {
                super.payload(path, hostUuid, command);
                command.put("vmInstanceUuid", "changed");
                return null;
            }
        };
        Hook other = new Hook(KVMConstant.KVM_START_VM_PATH, null);
        adapter.add("p1", Collections.singletonList(hook));
        adapter.add("p2", Collections.singletonList(other));
        LinkedHashMap cmd = command();
        adapter.kvmBeforeAsyncJsonPostExtensionPoint(START, cmd, header());
        assertEquals("vm1", cmd.get("vmInstanceUuid"));
        // each hook gets a copy of its own
        assertEquals("vm1", ((Map) other.call[2]).get("vmInstanceUuid"));
    }

    @Test
    public void unloadRemovesItsHooks() throws Exception {
        KvmAgentCommandPayloadAdapter adapter = adapter(5000);
        Hook hook = new Hook(KVMConstant.KVM_START_VM_PATH, Collections.singletonMap("k", "v"));
        adapter.add("p1", Collections.singletonList(hook));
        adapter.remove("p1");
        assertTrue(adapter.kvmBeforeAsyncJsonPostExtensionPoint(START, command(), header()).isEmpty());
        assertEquals(null, hook.call);
    }
}
