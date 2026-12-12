package org.zstack.compute.vm;

import org.apache.logging.log4j.Level;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.core.Appender;
import org.apache.logging.log4j.core.LogEvent;
import org.apache.logging.log4j.core.appender.AbstractAppender;
import org.apache.logging.log4j.core.config.Configurator;
import org.apache.logging.log4j.core.config.Property;
import org.junit.After;
import org.junit.Test;
import org.zstack.core.errorcode.ErrorFacade;
import org.zstack.core.errorcode.GlobalErrorCodeI18nServiceImpl;
import org.zstack.core.plugin.LoadedFeaturePlugin;
import org.zstack.core.plugin.FeaturePluginHookCalls;
import org.zstack.core.thread.ThreadFacade;
import org.zstack.core.thread.ThreadFacadeImpl;
import org.zstack.header.core.Completion;
import org.zstack.header.errorcode.ErrorCode;
import org.zstack.header.errorcode.OperationFailureException;
import org.zstack.header.plugin.contract.VmMigrationCheck;
import org.zstack.header.vm.VmInstanceInventory;

import java.io.File;
import java.lang.reflect.Field;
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
 * VmMigrationCheckAdapter with the plugins' checks added as the loader does, a ThreadFacade whose tasks run on a pool
 * and whose timeout tasks run on a real timer, and errors made without the platform's error facade.
 */
public class TestVmMigrationCheckAdapter {
    private final ScheduledExecutorService timer = Executors.newSingleThreadScheduledExecutor();
    private final ExecutorService pool = Executors.newCachedThreadPool();
    private final VmInstanceInventory vm = new VmInstanceInventory();

    private VmMigrationCheckAdapter adapter(long boundMillis) throws Exception {
        VmMigrationCheckAdapter adapter = new VmMigrationCheckAdapter(boundMillis);
        adapter.calls = new FeaturePluginHookCalls("VmMigrationCheck") {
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
        Field f = VmMigrationCheckAdapter.class.getDeclaredField("thdf");
        f.setAccessible(true);
        f.set(adapter, Proxy.newProxyInstance(getClass().getClassLoader(), new Class[]{ThreadFacade.class},
                (proxy, method, args) -> {
                    if (method.getName().equals("syncSubmit")) {
                        return pool.submit((Callable<?>) args[0]);
                    }
                    if (!method.getName().equals("submitTimeoutTask")) {
                        return null;
                    }
                    ScheduledFuture<?> sf = timer.schedule((Runnable) args[0], (Long) args[2], (TimeUnit) args[1]);
                    return (ThreadFacadeImpl.TimeoutTaskReceipt) () -> sf.cancel(false);
                }));
        vm.setUuid("vm1");
        return adapter;
    }

    @After
    public void tearDown() {
        timer.shutdownNow();
        pool.shutdownNow();
    }

    // the outcome of one pre-migrate call: "success" or the error's text with its causes
    private Object migrate(VmMigrationCheckAdapter adapter) throws InterruptedException {
        Object outcome = migrateOutcome(adapter);
        if (!(outcome instanceof ErrorCode)) {
            return outcome;
        }
        StringBuilder b = new StringBuilder();
        for (ErrorCode e = (ErrorCode) outcome; e != null; e = e.getCause()) {
            b.append(e.getDetails()).append("; ");
        }
        return b.toString();
    }

    // "success" or the error
    private Object migrateOutcome(VmMigrationCheckAdapter adapter) throws InterruptedException {
        CountDownLatch done = new CountDownLatch(1);
        Object[] outcome = new Object[1];
        adapter.preMigrateVm(vm, "host2", new Completion(null) {
            @Override
            public void success() {
                outcome[0] = "success";
                done.countDown();
            }

            @Override
            public void fail(ErrorCode errorCode) {
                outcome[0] = errorCode;
                done.countDown();
            }
        });
        assertTrue(done.await(3, TimeUnit.SECONDS));
        return outcome[0];
    }

    private static VmMigrationCheck answering(String name, List<String> calls, ErrorCode refusal) {
        return (vm, dest, completion) -> {
            calls.add(name + ":" + vm.getUuid() + "->" + dest);
            if (refusal == null) {
                completion.success();
            } else {
                completion.fail(refusal);
            }
        };
    }

    @Test
    public void aFailedCheckRefusesWithThePluginsReason() throws Exception {
        VmMigrationCheckAdapter adapter = adapter(5000);
        List<String> calls = new ArrayList<>();
        adapter.add("p1", Collections.singletonList(answering("p1", calls,
                new ErrorCode("X", "refused", "host2 has no baseline"))));
        assertEquals("feature plugin[p1] failed in VmMigrationCheck: host2 has no baseline; host2 has no baseline; ",
                migrate(adapter));
        assertEquals(Collections.singletonList("p1:vm1->host2"), calls);
    }

    // the platform's async safe aspect, woven into the call of the check, turns a throw into a failure of the check's
    // completion with an internal error made by its error facade
    private static void setAsyncSafeErrorFacade(Object errf) throws Exception {
        Object aspect = Class.forName("org.zstack.core.aspect.AsyncSafeAspect").getMethod("aspectOf").invoke(null);
        Field f = aspect.getClass().getDeclaredField("errf");
        f.setAccessible(true);
        f.set(aspect, errf);
    }

    @Test
    public void aThrowRefusesNamingThePlugin() throws Exception {
        setAsyncSafeErrorFacade(Proxy.newProxyInstance(getClass().getClassLoader(), new Class[]{ErrorFacade.class},
                (proxy, method, args) -> new ErrorCode("SYS.1006", "internal error", (String) args[0])));
        try {
            VmMigrationCheckAdapter adapter = adapter(5000);
            // a proxy, as a plugin's class need not be woven
            adapter.add("p1", Collections.singletonList((VmMigrationCheck) Proxy.newProxyInstance(
                    getClass().getClassLoader(), new Class[]{VmMigrationCheck.class}, (proxy, method, args) -> {
                        throw new IllegalStateException("no baseline");
                    })));
            String text = (String) migrate(adapter);
            assertTrue(text, text.startsWith("feature plugin[p1] failed in VmMigrationCheck: ") && text.contains("no baseline"));
        } finally {
            setAsyncSafeErrorFacade(null);
        }
    }

    // a check of a plugin that throws; a proxy, as a plugin's class need not be woven
    private static VmMigrationCheck throwing(RuntimeException e) {
        return (VmMigrationCheck) Proxy.newProxyInstance(TestVmMigrationCheckAdapter.class.getClassLoader(),
                new Class[]{VmMigrationCheck.class}, (proxy, method, args) -> {
                    throw e;
                });
    }

    private Object migrateWithAspect(VmMigrationCheckAdapter adapter, boolean text) throws Exception {
        setAsyncSafeErrorFacade(Proxy.newProxyInstance(getClass().getClassLoader(), new Class[]{ErrorFacade.class},
                (proxy, method, args) -> new ErrorCode("SYS.1006", "internal error", (String) args[0])));
        try {
            return text ? migrate(adapter) : migrateOutcome(adapter);
        } finally {
            setAsyncSafeErrorFacade(null);
        }
    }


    // the WARN lines of a logger while run runs: the text and the throwable logged with it
    static List<Object[]> warnsOf(String loggerName, Callable<?> run) throws Exception {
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
        VmMigrationCheckAdapter adapter = adapter(5000);
        RuntimeException thrown = new RuntimeException("no baseline");
        adapter.add("p1", Collections.singletonList(throwing(thrown)));
        String[] text = new String[1];
        List<Object[]> warns = warnsOf(FeaturePluginHookCalls.class.getName(),
                () -> text[0] = (String) migrateWithAspect(adapter, true));
        assertEquals("feature plugin[p1] failed in VmMigrationCheck: java.lang.RuntimeException: no baseline; "
                + "java.lang.RuntimeException: no baseline; ", text[0]);
        assertFalse(text[0], text[0].contains("lambda$"));
        // the throw is logged once, with its stack trace, as the synchronous hooks log theirs
        assertEquals(1, warns.size());
        String line = (String) warns.get(0)[0];
        assertTrue(line, line.startsWith("VmMigrationCheck p1-") && line.endsWith(" of feature plugin p1 for vm[uuid:vm1]"
                + " to host[uuid:host2] failed"));
        assertSame(thrown, warns.get(0)[1]);
    }

    @Test
    public void aPlatformErrorKeepsItsText() throws Exception {
        VmMigrationCheckAdapter adapter = adapter(5000);
        ErrorCode refusal = new ErrorCode("X", "refused", "host2 has no baseline");
        adapter.add("p1", Collections.singletonList(throwing(new OperationFailureException(refusal))));
        ErrorCode error = (ErrorCode) migrateWithAspect(adapter, false);
        assertEquals("feature plugin[p1] failed in VmMigrationCheck: host2 has no baseline", error.getDetails());
        assertSame(refusal, error.getCause());
    }

    // the platform's texts of its error codes, from the files the management node reads
    static GlobalErrorCodeI18nServiceImpl platformTexts(String conf) {
        Map<String, File> files = new HashMap<>();
        for (String locale : Arrays.asList("en_US", "zh_CN")) {
            String name = String.format("global-error-%s.json", locale);
            files.put("i18n/globalErrorCodeMapping/" + name, new File(conf, "i18n/globalErrorCodeMapping/" + name));
        }
        GlobalErrorCodeI18nServiceImpl i18n = new GlobalErrorCodeI18nServiceImpl();
        i18n.featurePluginLoaded(new LoadedFeaturePlugin("platform", TestVmMigrationCheckAdapter.class.getClassLoader(),
                Collections.emptyList(), files, Collections.emptyList(), null));
        return i18n;
    }

    @Test
    public void theCauseIsLocalizedAsItsText() throws Exception {
        VmMigrationCheckAdapter adapter = adapter(5000);
        adapter.add("p1", Collections.singletonList(throwing(new RuntimeException("no baseline"))));
        ErrorCode error = (ErrorCode) migrateWithAspect(adapter, false);
        platformTexts("../conf").localizeErrorCode(error, "zh_CN");
        assertEquals("java.lang.RuntimeException: no baseline", error.getCause().getMessage());
    }

    @Test
    public void aCheckPastItsBoundRefuses() throws Exception {
        VmMigrationCheckAdapter adapter = adapter(300);
        List<String> calls = new ArrayList<>();
        // never answers
        adapter.add("p1", Collections.singletonList((vm, dest, completion) -> calls.add("p1")));
        long start = System.currentTimeMillis();
        Object outcome = migrate(adapter);
        long took = System.currentTimeMillis() - start;
        assertTrue(String.valueOf(took), took >= 280 && took < 1500);
        assertEquals("feature plugin[p1] failed in VmMigrationCheck: did not finish in 0.3 s; ", outcome);
    }

    @Test
    public void checksRunOneAfterAnotherAndStopAtTheFirstRefusal() throws Exception {
        VmMigrationCheckAdapter adapter = adapter(5000);
        List<String> calls = Collections.synchronizedList(new ArrayList<>());
        adapter.add("p3", Collections.singletonList(answering("p3", calls, null)));
        adapter.add("p2", Collections.singletonList(answering("p2", calls, new ErrorCode("X", "refused", "no"))));
        adapter.add("p1", Collections.singletonList(answering("p1", calls, null)));
        Object outcome = migrate(adapter);
        assertTrue(String.valueOf(outcome), String.valueOf(outcome).startsWith("feature plugin[p2] failed in VmMigrationCheck: no"));
        assertEquals(Arrays.asList("p1:vm1->host2", "p2:vm1->host2"), calls);
    }

    @Test
    public void noPluginCheckLetsTheMigrationGoOn() throws Exception {
        VmMigrationCheckAdapter adapter = adapter(5000);
        List<String> calls = new ArrayList<>();
        assertAnsweredAtOnce(adapter);
        adapter.add("p1", Collections.singletonList(answering("p1", calls, new ErrorCode("X", "refused", "no"))));
        adapter.remove("p1");
        assertAnsweredAtOnce(adapter);
        assertTrue(calls.isEmpty());
    }

    // without a check, the migration goes on in the caller's thread, before preMigrateVm returns
    private void assertAnsweredAtOnce(VmMigrationCheckAdapter adapter) {
        Thread[] answeredOn = new Thread[1];
        adapter.preMigrateVm(vm, "host2", new Completion(null) {
            @Override
            public void success() {
                answeredOn[0] = Thread.currentThread();
            }

            @Override
            public void fail(ErrorCode errorCode) {
            }
        });
        assertSame(Thread.currentThread(), answeredOn[0]);
    }
}
