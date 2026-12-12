package org.zstack.core.plugin;

import org.apache.commons.io.FileUtils;
import org.junit.After;
import org.junit.Test;
import org.zstack.core.thread.SyncTask;
import org.zstack.core.thread.ThreadFacade;
import org.zstack.core.thread.ThreadFacadeImpl;
import org.zstack.header.errorcode.OperationFailureException;
import org.zstack.header.errorcode.ErrorCode;
import org.zstack.utils.gson.JSONObjectUtil;

import java.io.File;
import java.io.IOException;
import java.lang.reflect.Constructor;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

/**
 * The failure FeaturePluginHookCalls gives, rendered as the platform renders an error: its global error code's
 * template of a locale file formatted with the error's arguments; and its calls run on a ThreadFacade whose sync tasks
 * go through the platform's own dispatch queue (DispatchQueueImpl), on threads of a pool of the test.
 */
public class TestFeaturePluginHookCalls {
    private static final File LOCALES = new File("../conf/i18n/globalErrorCodeMapping");
    private static final String CODE = "ORG_ZSTACK_PLUGIN_SDK_10002";

    private static Map<String, String> templates(File file) throws IOException {
        return JSONObjectUtil.toObject(FileUtils.readFileToString(file, StandardCharsets.UTF_8), LinkedHashMap.class);
    }

    // what the failure is made of: the arguments of each error it builds
    private final List<Object[]> made = new ArrayList<>();
    private final FeaturePluginHookCalls calls = new FeaturePluginHookCalls("AgentCommandPayload") {
        @Override
        protected ErrorCode error(String fmt, Object... args) {
            made.add(args);
            return new ErrorCode(CODE, "operation error", String.format(fmt, args));
        }
    };

    private final ExecutorService pool = Executors.newCachedThreadPool();
    private final ScheduledExecutorService timer = Executors.newSingleThreadScheduledExecutor();
    private final ThreadFacade thdf = platformThreads();

    @After
    public void tearDown() {
        pool.shutdownNow();
        timer.shutdownNow();
    }

    private ThreadFacade platformThreads() {
        try {
            Class<?> c = Class.forName("org.zstack.core.thread.DispatchQueueImpl");
            Constructor<?> ctor = c.getDeclaredConstructor();
            ctor.setAccessible(true);
            Object dpq = ctor.newInstance();
            Method syncSubmit = c.getMethod("syncSubmit", SyncTask.class);
            syncSubmit.setAccessible(true);
            ThreadFacade facade = (ThreadFacade) Proxy.newProxyInstance(getClass().getClassLoader(),
                    new Class[]{ThreadFacade.class}, (proxy, method, args) -> {
                        switch (method.getName()) {
                            case "submit":
                            case "submitTargetPool":
                            case "submitSyncPool":
                                return pool.submit((Callable<?>) args[0]);
                            case "syncSubmit":
                                return syncSubmit.invoke(dpq, args[0]);
                            case "submitTimeoutTask":
                                ScheduledFuture<?> f = timer.schedule((Runnable) args[0], (Long) args[2], (TimeUnit) args[1]);
                                return (ThreadFacadeImpl.TimeoutTaskReceipt) () -> f.cancel(false);
                            default:
                                return null;
                        }
                    });
            Field f = c.getDeclaredField("_threadFacade");
            f.setAccessible(true);
            f.set(dpq, facade);
            return facade;
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    private Object callOnce(String key, Callable<Object> fn) {
        return calls.call(thdf, "p1", key, "for /vm/start", () -> true, 200, fn);
    }

    // forty callers at once, each waiting for its own outcome: the payload, or the failure's text
    private List<Object> burst(String key, Callable<Object> fn) throws Exception {
        CountDownLatch go = new CountDownLatch(1);
        List<Future<Object>> callers = new ArrayList<>();
        ExecutorService callerThreads = Executors.newFixedThreadPool(40);
        try {
            for (int i = 0; i < 40; i++) {
                callers.add(callerThreads.submit(() -> {
                    go.await();
                    long start = System.currentTimeMillis();
                    try {
                        return callOnce(key, fn);
                    } catch (OperationFailureException e) {
                        long took = System.currentTimeMillis() - start;
                        assertTrue(String.valueOf(took), took < 200 + 300);
                        return e.getErrorCode().getDetails();
                    }
                }));
            }
            go.countDown();
            List<Object> outcomes = new ArrayList<>();
            for (Future<Object> c : callers) {
                outcomes.add(c.get(5, TimeUnit.SECONDS));
            }
            return outcomes;
        } finally {
            callerThreads.shutdownNow();
        }
    }

    @Test
    public void aHookThatHangsRunsAtMostFourCallsAndTheOthersFailInTheirBound() throws Exception {
        String hook = "p1-Hook-1";
        CountDownLatch release = new CountDownLatch(1);
        AtomicInteger begun = new AtomicInteger();
        List<Object> outcomes = burst(hook, () -> {
            begun.incrementAndGet();
            release.await();
            return "late";
        });
        assertTrue(String.valueOf(begun.get()), begun.get() <= FeaturePluginHookCalls.CONCURRENT_CALLS);
        for (Object o : outcomes) {
            assertTrue(String.valueOf(o), String.valueOf(o).startsWith("feature plugin[p1] failed in AgentCommandPayload: "));
        }
        int before = begun.get();
        release.countDown();
        Thread.sleep(500);
        // the callers that gave up while their call waited are not run
        assertEquals(before, begun.get());
    }

    @Test
    public void aHealthyHookAnswersFortyCallsAtOnce() throws Exception {
        List<Object> outcomes = burst("p1-Hook-1", () -> {
            Thread.sleep(10);
            return "data";
        });
        for (Object o : outcomes) {
            assertEquals("data", o);
        }
    }

    private static String rendered(Object[] args) throws IOException {
        return String.format(templates(new File(LOCALES, "global-error-en_US.json")).get(CODE), args);
    }

    @Test
    public void theFailureRendersWithItsCause() throws IOException {
        ErrorCode err = calls.failure("p1", "did not finish in 5 s");
        assertEquals(1, made.size());
        assertNull(err.getCause());
        assertEquals("feature plugin[p1] failed in AgentCommandPayload: did not finish in 5 s", rendered(made.get(0)));
    }

    @Test
    public void theFailureOfAHooksOwnErrorRendersWithItsText() throws IOException {
        ErrorCode own = new ErrorCode("P1.1", "no baseline", "the cluster has no baseline");
        ErrorCode err = calls.failure("p1", own);
        assertEquals(1, made.size());
        assertEquals(own, err.getCause());
        assertEquals("feature plugin[p1] failed in AgentCommandPayload: the cluster has no baseline", rendered(made.get(0)));
    }

    @Test
    public void everyLocaleTemplateOfTheFailureTakesThreeArguments() throws IOException {
        Pattern spec = Pattern.compile("%[^%]");
        File[] files = LOCALES.listFiles((d, n) -> n.startsWith("global-error-") && n.endsWith(".json"));
        assertNotNull(files);
        int checked = 0;
        for (File f : files) {
            Map<String, String> t = templates(f);
            // the locale files that carry the plugin errors at all
            if (!t.containsKey("ORG_ZSTACK_PLUGIN_SDK_10001")) {
                continue;
            }
            String template = t.get(CODE);
            assertNotNull(f.getName(), template);
            Matcher m = spec.matcher(template);
            int n = 0;
            while (m.find()) {
                assertEquals(f.getName() + ": " + template, "%s", m.group());
                n++;
            }
            assertEquals(f.getName() + ": " + template, 3, n);
            checked++;
        }
        assertTrue(checked >= 2);
    }
}
