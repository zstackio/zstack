package org.zstack.kvm;

import org.junit.After;
import org.junit.Before;
import org.junit.Test;
import org.zstack.core.componentloader.PluginRegistry;
import org.zstack.core.plugin.FeaturePlugins;
import org.zstack.core.thread.ThreadFacade;
import org.zstack.core.thread.ThreadFacadeImpl;
import org.zstack.header.core.Completion;
import org.zstack.header.core.workflow.FlowTrigger;
import org.zstack.header.errorcode.ErrorCode;
import org.zstack.header.plugin.sdk.HostConnectContext;
import org.zstack.header.plugin.sdk.HostConnectHook;

import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

/**
 * KvmHostConnectHookAdapter's connect flow with a registry holding the test's hooks, a ThreadFacade whose timeout
 * tasks run on a real timer, the hooks' classes taken as feature plugin p1's, and errors made without the platform's
 * error facade.
 */
public class TestKvmHostConnectHookAdapter {
    private final ScheduledExecutorService timer = Executors.newSingleThreadScheduledExecutor();
    private final List<HostConnectHook> hooks = new ArrayList<>();
    private final KvmHostConnectHookAdapter adapter = new KvmHostConnectHookAdapter() {
        @Override
        ErrorCode error(String fmt, Object... args) {
            return new ErrorCode("ORG_ZSTACK_PLUGIN_SDK_10001", "operation error", String.format(fmt, args));
        }
    };
    private final CountDownLatch decided = new CountDownLatch(1);
    private final List<Object> outcomes = Collections.synchronizedList(new ArrayList<>());

    private static void setClassLoaders(Map<String, ClassLoader> loaders) throws Exception {
        Method m = FeaturePlugins.class.getDeclaredMethod("setClassLoaders", Map.class);
        m.setAccessible(true);
        m.invoke(null, loaders);
    }

    @Before
    public void setUp() throws Exception {
        set("pluginRgty", Proxy.newProxyInstance(getClass().getClassLoader(), new Class[]{PluginRegistry.class},
                (proxy, method, args) -> method.getName().equals("getExtensionList") ? hooks : null));
        set("thdf", Proxy.newProxyInstance(getClass().getClassLoader(), new Class[]{ThreadFacade.class},
                (proxy, method, args) -> {
                    if (!method.getName().equals("submitTimeoutTask")) {
                        return null;
                    }
                    ScheduledFuture<?> f = timer.schedule((Runnable) args[0], (Long) args[2], (TimeUnit) args[1]);
                    return (ThreadFacadeImpl.TimeoutTaskReceipt) () -> f.cancel(false);
                }));
        Map<String, ClassLoader> loaders = new HashMap<>();
        loaders.put("p1", getClass().getClassLoader());
        setClassLoaders(loaders);
    }

    @After
    public void tearDown() throws Exception {
        setClassLoaders(Collections.emptyMap());
        timer.shutdownNow();
    }

    private void set(String field, Object value) throws Exception {
        Field f = KvmHostConnectHookAdapter.class.getDeclaredField(field);
        f.setAccessible(true);
        f.set(adapter, value);
    }

    private void connect() {
        KVMHostConnectedContext context = new KVMHostConnectedContext();
        KVMHostInventory inv = new KVMHostInventory();
        inv.setUuid("host1");
        context.setInventory(inv);
        adapter.createKvmHostConnectingFlow(context).run(new FlowTrigger() {
            @Override
            public void fail(ErrorCode errorCode) {
                outcomes.add(errorCode);
                decided.countDown();
            }

            @Override
            public void next() {
                outcomes.add("next");
                decided.countDown();
            }

            @Override
            public void setError(ErrorCode error) {
            }
        }, new HashMap());
    }

    private static String text(Object outcome) {
        StringBuilder b = new StringBuilder();
        for (ErrorCode e = (ErrorCode) outcome; e != null; e = e.getCause()) {
            b.append(e.getDetails()).append("; ");
        }
        return b.toString();
    }

    static class Silent implements HostConnectHook {
        Completion completion;

        @Override
        public void onConnecting(HostConnectContext ctx, Completion completion) {
            this.completion = completion;
        }
    }

    @Test
    public void aHookThatNeverAnswersFailsTheConnectWithinTheBound() throws Exception {
        adapter.setBoundSeconds(1);
        hooks.add(new Silent());
        long start = System.currentTimeMillis();
        connect();
        assertTrue(decided.await(3, TimeUnit.SECONDS));
        long took = System.currentTimeMillis() - start;
        assertTrue(String.valueOf(took), took >= 900 && took < 2000);
        String text = text(outcomes.get(0));
        assertTrue(text, text.contains("feature plugin[p1] failed in HostConnectHook"));
        assertTrue(text, text.contains("did not finish in 1 s"));
    }

    static class ZAnswers extends Silent {
        final List<String> calls;

        ZAnswers(List<String> calls) {
            this.calls = calls;
        }

        @Override
        public void onConnecting(HostConnectContext ctx, Completion completion) {
            calls.add("called");
            completion.success();
        }
    }

    @Test
    public void aLateAnswerAfterTheBoundIsIgnored() throws Exception {
        adapter.setBoundSeconds(1);
        Silent silent = new Silent();
        List<String> after = new ArrayList<>();
        hooks.add(silent);
        // sorts after Silent
        hooks.add(new ZAnswers(after));
        connect();
        assertTrue(decided.await(3, TimeUnit.SECONDS));
        silent.completion.success();
        silent.completion.fail(new ErrorCode("X", "late", "late"));
        assertEquals(1, outcomes.size());
        assertTrue(outcomes.get(0) instanceof ErrorCode);
        // the connect stopped at the hook that timed out
        assertTrue(after.isEmpty());
    }

    @Test
    public void aHookThatThrowsFailsTheConnectNamingThePlugin() throws Exception {
        // a proxy, as a plugin's class is not woven: the platform's async safe aspect would take the throw of a woven one
        hooks.add((HostConnectHook) Proxy.newProxyInstance(getClass().getClassLoader(),
                new Class[]{HostConnectHook.class}, (proxy, method, args) -> {
                    throw new IllegalStateException("no baseline");
                }));
        connect();
        assertTrue(decided.await(3, TimeUnit.SECONDS));
        String text = text(outcomes.get(0));
        assertTrue(text, text.contains("feature plugin[p1] failed in HostConnectHook"));
        assertTrue(text, text.contains("no baseline"));
    }

    static class B extends Silent {
        @Override
        public void onConnecting(HostConnectContext ctx, Completion completion) {
            ORDER.add("B");
            completion.success();
        }
    }

    static class A extends Silent {
        @Override
        public void onConnecting(HostConnectContext ctx, Completion completion) {
            ORDER.add("A");
            completion.success();
        }
    }

    static final List<String> ORDER = Collections.synchronizedList(new ArrayList<>());

    @Test
    public void hooksRunInClassNameOrder() throws Exception {
        ORDER.clear();
        hooks.addAll(Arrays.asList(new B(), new A()));
        connect();
        assertTrue(decided.await(3, TimeUnit.SECONDS));
        assertEquals(Arrays.asList("A", "B"), ORDER);
        assertEquals("next", outcomes.get(0));
    }
}
