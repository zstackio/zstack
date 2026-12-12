package org.zstack.kvm;

import org.apache.logging.log4j.Level;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.core.Appender;
import org.apache.logging.log4j.core.LogEvent;
import org.apache.logging.log4j.core.appender.AbstractAppender;
import org.apache.logging.log4j.core.config.Configurator;
import org.apache.logging.log4j.core.config.Property;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;
import org.zstack.core.componentloader.PluginRegistry;
import org.zstack.core.errorcode.ErrorFacade;
import org.zstack.core.errorcode.GlobalErrorCodeI18nServiceImpl;
import org.zstack.core.plugin.LoadedFeaturePlugin;
import org.zstack.core.plugin.FeaturePluginHookCalls;
import org.zstack.core.plugin.FeaturePlugins;
import org.zstack.core.thread.ThreadFacade;
import org.zstack.core.thread.ThreadFacadeImpl;
import org.zstack.header.core.Completion;
import org.zstack.header.core.workflow.FlowTrigger;
import org.zstack.header.errorcode.ErrorCode;
import org.zstack.header.errorcode.OperationFailureException;
import org.zstack.header.plugin.sdk.HostConnectContext;
import org.zstack.header.plugin.sdk.HostConnectHook;

import java.io.File;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertSame;
import static org.junit.Assert.assertTrue;

/**
 * KvmHostConnectHookAdapter's connect flow with a registry holding the test's hooks, a ThreadFacade whose timeout
 * tasks run on a real timer, the hooks' classes taken as feature plugin p1's, and errors made without the platform's
 * error facade.
 */
public class TestKvmHostConnectHookAdapter {
    private final ScheduledExecutorService timer = Executors.newSingleThreadScheduledExecutor();
    private final ExecutorService pool = Executors.newCachedThreadPool();
    private final List<HostConnectHook> hooks = new ArrayList<>();
    private final KvmHostConnectHookAdapter adapter = new KvmHostConnectHookAdapter();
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
                    if (method.getName().equals("syncSubmit")) {
                        return pool.submit((Callable<?>) args[0]);
                    }
                    if (!method.getName().equals("submitTimeoutTask")) {
                        return null;
                    }
                    ScheduledFuture<?> f = timer.schedule((Runnable) args[0], (Long) args[2], (TimeUnit) args[1]);
                    return (ThreadFacadeImpl.TimeoutTaskReceipt) () -> f.cancel(false);
                }));
        adapter.calls = TestKvmAgentCommandPayloadAdapter.calls("HostConnectHook");
        Map<String, ClassLoader> loaders = new HashMap<>();
        loaders.put("p1", getClass().getClassLoader());
        setClassLoaders(loaders);
    }

    @After
    public void tearDown() throws Exception {
        setClassLoaders(Collections.emptyMap());
        timer.shutdownNow();
        pool.shutdownNow();
    }

    private void set(String field, Object value) throws Exception {
        Field f = KvmHostConnectHookAdapter.class.getDeclaredField(field);
        f.setAccessible(true);
        f.set(adapter, value);
    }

    private void connect() {
        connect(decided, outcomes);
    }

    // one connect with its own outcome, waited for
    private Object connectAndWait() throws InterruptedException {
        CountDownLatch done = new CountDownLatch(1);
        List<Object> outcome = Collections.synchronizedList(new ArrayList<>());
        connect(done, outcome);
        assertTrue(done.await(3, TimeUnit.SECONDS));
        return outcome.get(0);
    }

    private void connect(CountDownLatch decided, List<Object> outcomes) {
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
        assertEquals("feature plugin[p1] failed in HostConnectHook: did not finish in 1 s; ", text);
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

    // the platform's async safe aspect, woven into the adapter's call of the hook, turns a throw into a failure of the
    // hook's completion with an internal error made by its error facade
    private static void setAsyncSafeErrorFacade(Object errf) throws Exception {
        Object aspect = Class.forName("org.zstack.core.aspect.AsyncSafeAspect").getMethod("aspectOf").invoke(null);
        Field f = aspect.getClass().getDeclaredField("errf");
        f.setAccessible(true);
        f.set(aspect, errf);
    }

    @Test
    public void aHookThatThrowsFailsTheConnectNamingThePlugin() throws Exception {
        setAsyncSafeErrorFacade(Proxy.newProxyInstance(getClass().getClassLoader(), new Class[]{ErrorFacade.class},
                (proxy, method, args) -> new ErrorCode("SYS.1006", "internal error", (String) args[0])));
        try {
            throwingHookFailsTheConnect();
        } finally {
            setAsyncSafeErrorFacade(null);
        }
    }

    private void throwingHookFailsTheConnect() throws Exception {
        // a proxy, as a plugin's class need not be woven
        hooks.add((HostConnectHook) Proxy.newProxyInstance(getClass().getClassLoader(),
                new Class[]{HostConnectHook.class}, (proxy, method, args) -> {
                    throw new IllegalStateException("no baseline");
                }));
        connect();
        assertTrue(decided.await(3, TimeUnit.SECONDS));
        String text = text(outcomes.get(0));
        assertTrue(text, text.startsWith("feature plugin[p1] failed in HostConnectHook: ") && text.contains("no baseline"));
    }

    // a hook of p1 that throws; a proxy, as a plugin's class need not be woven
    private static HostConnectHook throwing(RuntimeException e) {
        return (HostConnectHook) Proxy.newProxyInstance(TestKvmHostConnectHookAdapter.class.getClassLoader(),
                new Class[]{HostConnectHook.class}, (proxy, method, args) -> {
                    throw e;
                });
    }

    // the outcome of one connect, with the platform's async safe aspect able to make its errors
    private ErrorCode connectWithAspect() throws Exception {
        setAsyncSafeErrorFacade(Proxy.newProxyInstance(getClass().getClassLoader(), new Class[]{ErrorFacade.class},
                (proxy, method, args) -> new ErrorCode("SYS.1006", "internal error", (String) args[0])));
        try {
            return (ErrorCode) connectAndWait();
        } finally {
            setAsyncSafeErrorFacade(null);
        }
    }


    // the WARN lines of a logger while run runs: the text and the throwable logged with it
    private static List<Object[]> warnsOf(String loggerName, Callable<?> run) throws Exception {
        List<Object[]> warns = Collections.synchronizedList(new ArrayList<>());
        org.apache.logging.log4j.core.Logger logger = (org.apache.logging.log4j.core.Logger) LogManager.getLogger(loggerName);
        Level level = logger.getLevel();
        Appender appender = new AbstractAppender("test-" + loggerName, null, null, true, Property.EMPTY_ARRAY) {
            @Override
            public void append(LogEvent event) {
                if (event.getLevel() == Level.WARN) {
                    warns.add(new Object[]{event.getMessage().getFormattedMessage(), event.getThrown()});
                }
            }
        };
        appender.start();
        logger.addAppender(appender);
        Configurator.setLevel(loggerName, Level.INFO);
        try {
            run.call();
        } finally {
            logger.removeAppender(appender);
            Configurator.setLevel(loggerName, level);
        }
        return warns;
    }

    @Test
    public void aThrowNamesTheExceptionNotTheMethod() throws Exception {
        RuntimeException thrown = new RuntimeException("no baseline");
        hooks.add(throwing(thrown));
        ErrorCode[] error = new ErrorCode[1];
        List<Object[]> warns = warnsOf(FeaturePluginHookCalls.class.getName(), () -> error[0] = connectWithAspect());
        // the throw is logged once, with its stack trace, as the synchronous hooks log theirs
        assertEquals(1, warns.size());
        String line = (String) warns.get(0)[0];
        assertTrue(line, line.startsWith("HostConnectHook p1-") && line.endsWith(" of feature plugin p1 for host[uuid:host1] failed"));
        assertSame(thrown, warns.get(0)[1]);
        String text = text(error[0]);
        assertEquals("feature plugin[p1] failed in HostConnectHook: java.lang.RuntimeException: no baseline; "
                + "java.lang.RuntimeException: no baseline; ", text);
        assertFalse(text, text.contains("lambda$"));
    }

    @Test
    public void aPlatformErrorKeepsItsText() throws Exception {
        ErrorCode refusal = new ErrorCode("X", "refused", "the host has no baseline");
        hooks.add(throwing(new OperationFailureException(refusal)));
        ErrorCode error = connectWithAspect();
        assertEquals("feature plugin[p1] failed in HostConnectHook: the host has no baseline", error.getDetails());
        assertSame(refusal, error.getCause());
    }

    @Test
    public void theCauseIsLocalizedAsItsText() throws Exception {
        hooks.add(throwing(new RuntimeException("no baseline")));
        ErrorCode error = connectWithAspect();
        // the platform's texts of its error codes, from the files the management node reads
        Map<String, File> files = new HashMap<>();
        for (String locale : Arrays.asList("en_US", "zh_CN")) {
            String name = String.format("global-error-%s.json", locale);
            files.put("i18n/globalErrorCodeMapping/" + name, new File("../../conf/i18n/globalErrorCodeMapping/" + name));
        }
        GlobalErrorCodeI18nServiceImpl i18n = new GlobalErrorCodeI18nServiceImpl();
        i18n.featurePluginLoaded(new LoadedFeaturePlugin("platform", getClass().getClassLoader(),
                Collections.emptyList(), files, Collections.emptyList(), null));
        i18n.localizeErrorCode(error, "zh_CN");
        assertEquals("java.lang.RuntimeException: no baseline", error.getCause().getMessage());
    }

    @Test
    public void aHookPastItsBoundFailsItsNextCallAtOnce() throws Exception {
        adapter.setBoundSeconds(1);
        List<Completion> calls = Collections.synchronizedList(new ArrayList<>());
        hooks.add(new Silent() {
            @Override
            public void onConnecting(HostConnectContext ctx, Completion completion) {
                calls.add(completion);
                // the first call never answers in time, a later one answers at once
                if (calls.size() > 1) {
                    completion.success();
                }
            }
        });
        String text = text(connectAndWait());
        assertTrue(text, text.contains("did not finish in 1 s"));
        // the hook is not called again while its first call has not ended
        long start = System.currentTimeMillis();
        text = text(connectAndWait());
        assertTrue(String.valueOf(System.currentTimeMillis() - start), System.currentTimeMillis() - start < 500);
        assertEquals("feature plugin[p1] failed in HostConnectHook: an earlier call has not finished; ", text);
        assertEquals(1, calls.size());
        // the late answer of the first call frees the hook
        calls.get(0).success();
        assertEquals("next", connectAndWait());
        assertEquals(2, calls.size());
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
