package org.zstack.core.plugin;

import org.apache.commons.io.FileUtils;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;
import org.springframework.beans.factory.support.RootBeanDefinition;
import org.springframework.context.annotation.AnnotationConfigUtils;
import org.springframework.context.support.GenericApplicationContext;
import org.zstack.core.errorcode.ErrorFacade;
import org.zstack.header.identity.AccountConstant;
import org.zstack.header.identity.SessionInventory;
import org.zstack.header.plugin.contract.ListColumnFilter;
import org.zstack.header.plugin.contract.CheckDecider;
import org.zstack.header.plugin.contract.OperationCheck;
import org.zstack.header.plugin.contract.DeclaredDefault;
import java.util.Collections;
import org.zstack.core.thread.SyncTask;
import org.zstack.core.thread.ThreadFacade;
import org.zstack.core.thread.ThreadFacadeImpl;
import org.zstack.header.errorcode.OperationFailureException;
import org.zstack.header.errorcode.ErrorCode;
import org.zstack.header.core.Completion;
import org.zstack.header.core.ReturnValueCompletion;
import org.zstack.header.exception.CloudRuntimeException;
import org.zstack.utils.gson.JSONObjectUtil;

import java.io.File;
import java.io.IOException;
import java.lang.reflect.Constructor;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Function;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

/**
 * The failure FeaturePluginHookCalls gives, rendered as the platform renders an error: its global error code's
 * template of a locale file formatted with the error's arguments; and its calls run on a ThreadFacade whose sync tasks
 * go through the platform's own dispatch queue (DispatchQueueImpl), on threads of a pool of the test.
 */
public class TestFeaturePluginHookCalls {
    @Test
    public void newHookRequiresDeclaredContractFloor() {
        for (int minor : new int[]{-1, 5, 6}) {
            LoadedFeaturePlugin plugin = new LoadedFeaturePlugin("test", getClass().getClassLoader(),
                    Collections.emptyList(), Collections.emptyMap(), Collections.emptyList(), null, null, minor);
            if (minor == 5) {
                org.junit.Assert.assertThrows(IllegalArgumentException.class,
                        () -> plugin.requireContractMinor(6, Runnable.class));
            } else {
                plugin.requireContractMinor(6, Runnable.class);
            }
        }
    }

    static final File LOCALES = new File("../conf/i18n/globalErrorCodeMapping");
    private static final String CODE = "ORG_ZSTACK_PLUGIN_SDK_10002";

    static Map<String, String> templates(File file) throws IOException {
        return JSONObjectUtil.toObject(FileUtils.readFileToString(file, StandardCharsets.UTF_8), LinkedHashMap.class);
    }

    // what the failure is made of: the arguments of each error it builds
    private final List<Object[]> made = new ArrayList<>();
    private final BlockingQueue<String> alarms = new LinkedBlockingQueue<>();
    private final FeaturePluginHookCalls calls = calls(1);

    private FeaturePluginHookCalls calls(int hangingLimit) {
        return new FeaturePluginHookCalls("AgentCommandPayload", hangingLimit) {
            @Override
            protected ErrorCode error(String fmt, Object... args) {
                made.add(args);
                return new ErrorCode(CODE, "operation error", String.format(fmt, args));
            }

            @Override
            protected ErrorCode codedError(String globalErrorCode, String fmt, Object... args) {
                return pluginError(globalErrorCode, String.format(fmt, args));
            }

            @Override
            protected void fire(String pluginId) {
                alarms.add(pluginId);
            }
        };
    }

    private final ExecutorService pool = Executors.newCachedThreadPool();
    private final ScheduledExecutorService timer = Executors.newSingleThreadScheduledExecutor();
    private final ThreadFacade thdf = platformThreads();
    private Object asyncSafe;
    private Object previousAsyncSafeErrors;

    @Before
    public void installAsyncSafeErrorFacade() throws Exception {
        // Match the existing ErrorFacade injection used by MemoryWritebackManagerCallbackTest:
        // AsyncSafeAspect reports thrown Completion-method errors through fail(error).
        asyncSafe = Class.forName("org.zstack.core.aspect.AsyncSafeAspect").getMethod("aspectOf").invoke(null);
        Field errors = asyncSafe.getClass().getDeclaredField("errf");
        errors.setAccessible(true);
        previousAsyncSafeErrors = errors.get(asyncSafe);
        errors.set(asyncSafe, Proxy.newProxyInstance(ErrorFacade.class.getClassLoader(), new Class<?>[]{ErrorFacade.class},
                (proxy, method, args) -> {
                    if (!"stringToInternalError".equals(method.getName())) {
                        return null;
                    }
                    ErrorCode internal = new ErrorCode();
                    internal.setCode("SYS.1006");
                    internal.setDetails(String.valueOf(args[0]));
                    return internal;
                }));
    }

    @After
    public void tearDown() throws Exception {
        pool.shutdownNow();
        timer.shutdownNow();
        if (asyncSafe != null) {
            Field errors = asyncSafe.getClass().getDeclaredField("errf");
            errors.setAccessible(true);
            errors.set(asyncSafe, previousAsyncSafeErrors);
        }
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

    private LoadedFeaturePlugin provider(String pluginId, String id, CheckDecider check) {
        return provider(pluginId, id, (Object) check);
    }

    private LoadedFeaturePlugin provider(String pluginId, String id, Object value) {
        GenericApplicationContext context = new GenericApplicationContext();
        context.getBeanFactory().registerSingleton(id, value);
        context.refresh();
        return new LoadedFeaturePlugin(pluginId, getClass().getClassLoader(), Collections.emptyList(),
                Collections.emptyMap(), Collections.emptyList(), context);
    }

    @Test
    public void aDeclaredDefaultNamesSettingsAndValues() {
        Map<String, String> none = new LinkedHashMap<>();
        for (Map<String, String> bad : Arrays.asList(null, none, Collections.singletonMap("memory", "1"),
                Collections.singletonMap("kvm. memory", "1"), Collections.singletonMap("kvm.memory", (String) null),
                Collections.singletonMap((String) null, "1"))) {
            org.junit.Assert.assertThrows(IllegalArgumentException.class, () -> new DeclaredDefault(bad));
        }
        Map<String, String> given = new LinkedHashMap<>(Collections.singletonMap("kvm.agent.memory.limit", "5"));
        DeclaredDefault group = new DeclaredDefault(given);
        given.clear();
        assertEquals(Collections.singletonMap("kvm.agent.memory.limit", "5"), group.values);
    }

    @Test
    public void listFilterRequiresAdminAndAUniqueCurrentProviderReturningOnlyUuids() {
        ListColumnFilters filters = new ListColumnFilters();
        filters.calls = calls;
        filters.thdf = thdf;
        SessionInventory admin = new SessionInventory();
        admin.setAccountUuid(AccountConstant.INITIAL_SYSTEM_ADMIN_UUID);
        admin.setUserUuid(AccountConstant.INITIAL_SYSTEM_ADMIN_UUID);
        String uuid = "0123456789abcdef0123456789abcdef";
        Map<String, Object> params = new LinkedHashMap<>();
        params.put("pluginId", "metrics");
        params.put("resource", "Volume");
        params.put("column", "rate");
        params.put("optionUuid", uuid);
        LoadedFeaturePlugin first = provider("metrics", "filter", (ListColumnFilter) (resource, field, option) ->
                "Volume".equals(resource) && "rate".equals(field) ? Collections.singletonList(option) : Collections.emptyList());
        filters.featurePluginLoaded(first);
        assertEquals(Collections.singletonList(uuid), filters.match(admin, "uuids", params));
        params.put("resource", "VmInstance");
        assertTrue(filters.match(admin, "uuids", params).isEmpty());
        org.junit.Assert.assertThrows(IllegalArgumentException.class,
                () -> filters.match(new SessionInventory(), "uuids", params));
        org.junit.Assert.assertThrows(IllegalArgumentException.class, () -> filters.match(admin, "value", params));
        params.put("optionUuid", "bad");
        org.junit.Assert.assertThrows(IllegalArgumentException.class, () -> filters.match(admin, "uuids", params));
        params.put("optionUuid", uuid);
        LoadedFeaturePlugin second = provider("metrics", "filter", (ListColumnFilter) (resource, field, option) ->
                Collections.singletonList("invalid"));
        org.junit.Assert.assertThrows(IllegalArgumentException.class, () -> filters.featurePluginLoaded(second));
        filters.featurePluginUnloading(first);
        org.junit.Assert.assertThrows(IllegalArgumentException.class, () -> filters.match(admin, "uuids", params));
        filters.featurePluginLoaded(second);
        filters.featurePluginUnloading(first);
        org.junit.Assert.assertThrows(OperationFailureException.class, () -> filters.match(admin, "uuids", params));
    }

    @Test
    public void listFilterGetsTheNameOfAnyListAndBoundsItsMatches() {
        ListColumnFilters filters = new ListColumnFilters();
        filters.calls = calls;
        filters.thdf = thdf;
        SessionInventory admin = new SessionInventory();
        admin.setAccountUuid(AccountConstant.INITIAL_SYSTEM_ADMIN_UUID);
        admin.setUserUuid(AccountConstant.INITIAL_SYSTEM_ADMIN_UUID);
        Map<String, Object> params = new LinkedHashMap<>();
        params.put("pluginId", "metrics");
        params.put("column", "rate");
        params.put("optionUuid", "0123456789abcdef0123456789abcdef");
        List<String> lists = new ArrayList<>();
        int[] rows = {3};
        filters.featurePluginLoaded(provider("metrics", "filter", (ListColumnFilter) (resource, field, option) -> {
            lists.add(resource);
            List<String> uuids = new ArrayList<>();
            for (int i = rows[0]; i > 0; i--) {
                uuids.add(String.format("%032x", i));
            }
            return uuids;
        }));
        for (String list : Arrays.asList("FlatNetwork", "L2Network.FlatNetwork")) {
            params.put("resource", list);
            assertEquals("in one order", Arrays.asList(String.format("%032x", 1), String.format("%032x", 2),
                    String.format("%032x", 3)), filters.match(admin, "uuids", params));
        }
        assertEquals(Arrays.asList("FlatNetwork", "L2Network.FlatNetwork"), lists);
        for (String bad : Arrays.asList("", "flatNetwork", "Volume'", "L2Network.", "Zone.L2Network.FlatNetwork")) {
            params.put("resource", bad);
            org.junit.Assert.assertThrows(bad, IllegalArgumentException.class, () -> filters.match(admin, "uuids", params));
        }
        params.put("resource", "Volume");
        rows[0] = 10000;
        assertEquals(10000, filters.match(admin, "uuids", params).size());
        rows[0] = 10001;
        ErrorCode tooMany = org.junit.Assert.assertThrows(OperationFailureException.class,
                () -> filters.match(admin, "uuids", params)).getErrorCode();
        assertEquals("ORG_ZSTACK_PLUGIN_SDK_10004", tooMany.getGlobalErrorCode());
        assertEquals("the filter of feature plugin metrics matches more than 10000 rows, choose a narrower one",
                tooMany.getDetails());
    }

    @Test
    public void operationChecksAreOrderedRefusalsAndCannotWaiveAnotherGuard() {
        OperationChecks checks = new OperationChecks();
        checks.calls = calls;
        checks.thdf = thdf;
        String name = OperationCheck.SNAPSHOT_REVERT;
        List<String> seen = new ArrayList<>();
        ErrorCode protectedVolume = pluginError("ORG_ZSTACK_PLUGIN_B_10001", "the volume v is protected", "v");
        LoadedFeaturePlugin b = provider("b", name, (OperationCheck) context -> {
            seen.add("b");
            return protectedVolume;
        });
        LoadedFeaturePlugin a = provider("a", name, (OperationCheck) context -> {
            seen.add("a");
            return context.containsKey("volumeUuid") ? null : pluginError("ORG_ZSTACK_PLUGIN_A_10001", "missing volume");
        });
        checks.featurePluginLoaded(b);
        checks.featurePluginLoaded(a);
        assertNull(checks.check(OperationCheck.VM_STOP, () -> { throw new AssertionError(); }));
        assertEquals("missing volume", checks.check(name, Collections::emptyMap).getDetails());
        assertEquals(Collections.singletonList("a"), seen);
        seen.clear();
        ErrorCode denied = checks.check(name, () -> Collections.singletonMap("volumeUuid", "v"));
        // as the plugin wrote it, so its own texts apply; the caller may change what it is given
        assertEquals("the volume v is protected", denied.getDetails());
        assertEquals("ORG_ZSTACK_PLUGIN_B_10001", denied.getGlobalErrorCode());
        org.junit.Assert.assertArrayEquals(new String[]{"v"}, denied.getFormatArgs());
        org.junit.Assert.assertNotSame(protectedVolume, denied);
        assertTrue("no failure of the platform's making", made.isEmpty());
        assertEquals(java.util.Arrays.asList("a", "b"), seen);
        checks.featurePluginUnloading(b);
        assertNull(checks.check(name, () -> Collections.singletonMap("volumeUuid", "v")));
        checks.featurePluginUnloading(a);
        assertNull(checks.check(name, () -> { throw new AssertionError(); }));
    }

    private static ErrorCode pluginError(String code, String details, String... args) {
        ErrorCode error = new ErrorCode("SYS.1006", "operation error", details);
        error.setGlobalErrorCode(code);
        error.setFormatArgs(args);
        return error;
    }

    private static class ErrorOfAPlugin extends ErrorCode {
        ErrorOfAPlugin(ErrorCode other) {
            super(other);
        }
    }

    @Test
    public void aThrownRefusalIsThePluginsOwnErrorAndAnotherThrowAFailureNamingThePlugin() {
        OperationChecks checks = new OperationChecks();
        checks.calls = calls;
        checks.thdf = thdf;
        String name = OperationCheck.VM_MIGRATE;
        ErrorCode own = new ErrorOfAPlugin(pluginError("ORG_ZSTACK_PLUGIN_P_10001", "not on this host"));
        for (ErrorCode thrown : new ErrorCode[]{own, null, new ErrorCode()}) {
            LoadedFeaturePlugin plugin = provider("p", name, (OperationCheck) facts -> {
                throw new OperationFailureException(thrown);
            });
            checks.featurePluginLoaded(plugin);
            ErrorCode denied = checks.check(name, Collections::emptyMap);
            assertEquals("no class of the plugin leaves it", ErrorCode.class, denied.getClass());
            assertEquals(thrown == own ? "not on this host"
                    : "feature plugin[p] failed in AgentCommandPayload: refused without a reason", denied.getDetails());
            assertEquals(thrown == own ? "ORG_ZSTACK_PLUGIN_P_10001" : null, denied.getGlobalErrorCode());
            checks.featurePluginUnloading(plugin);
        }
        LoadedFeaturePlugin broken = provider("p", name, (OperationCheck) facts -> {
            throw new IllegalStateException("no data");
        });
        checks.featurePluginLoaded(broken);
        assertEquals("feature plugin[p] failed in AgentCommandPayload: java.lang.IllegalStateException: no data",
                checks.check(name, Collections::emptyMap).getDetails());
    }

    @Test
    public void aCheckOfBeforeTheErrorCodeFormIsRefusedAtTheLoad() {
        LoadedFeaturePlugin now = provider("p", OperationCheck.VM_START, (OperationCheck) facts -> null);
        LoadedFeaturePlugin before = new LoadedFeaturePlugin("p", getClass().getClassLoader(), Collections.emptyList(),
                Collections.emptyMap(), Collections.emptyList(), now.getApplicationContext(), null, 7);
        OperationChecks checks = new OperationChecks();
        IllegalArgumentException refused = org.junit.Assert.assertThrows(IllegalArgumentException.class,
                () -> checks.featurePluginLoaded(before));
        assertEquals("org.zstack.header.plugin.contract.OperationCheck requires contract >=1.8", refused.getMessage());
        assertFalse(checks.hasChecks(OperationCheck.VM_START));
    }

    @Test
    public void anOperationOfALaterContractAsksForThatContract() {
        OperationChecks checks = new OperationChecks();
        for (String operation : new String[]{OperationCheck.JOB_START, OperationCheck.SNAPSHOT_DELETE,
                OperationCheck.VM_EXPUNGE, OperationCheck.VOLUME_EXPUNGE}) {
            LoadedFeaturePlugin plugin = provider("p", operation, (OperationCheck) facts -> null);
            IllegalArgumentException refused = org.junit.Assert.assertThrows(IllegalArgumentException.class,
                    () -> checks.featurePluginLoaded(ofContract(8, plugin)));
            assertEquals("operation check " + operation + " requires contract >=1.9", refused.getMessage());
            assertFalse(checks.hasChecks(operation));
            checks.featurePluginLoaded(ofContract(9, plugin));
            assertTrue(checks.hasChecks(operation));
        }
    }

    @Test
    public void aScheduledJobWaitsFiveSecondsForACheckThatHangs() {
        OperationChecks checks = new OperationChecks();
        checks.calls = calls(FeaturePluginHookCalls.CONCURRENT_CALLS);
        checks.thdf = thdf;
        CountDownLatch release = new CountDownLatch(1);
        checks.featurePluginLoaded(provider("p", OperationCheck.JOB_START, (OperationCheck) facts -> {
            try {
                release.await(20, TimeUnit.SECONDS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
            return pluginError("ORG_ZSTACK_PLUGIN_P_10001", "not now");
        }));
        long start = System.currentTimeMillis();
        try {
            assertNull(checks.check(OperationCheck.JOB_START, Collections::emptyMap));
        } finally {
            release.countDown();
        }
        assertTrue(System.currentTimeMillis() - start < 10000);
    }

    @Test
    public void aHookThatHangsForOneVmIsStillAskedForTheOthers() throws Exception {
        FeaturePluginHookCalls hooks = calls(FeaturePluginHookCalls.CONCURRENT_CALLS);
        CountDownLatch release = new CountDownLatch(1);
        Function<String, Callable<String>> hook = vm -> () -> {
            if (vm.equals("hangs")) {
                release.await(10, TimeUnit.SECONDS);
            }
            return "refused";
        };
        Function<String, String> check = vm -> hooks.callOrPass(thdf, "hung", "k", "for " + vm, () -> true, 200, hook.apply(vm));
        Function<String, String> strict = vm -> hooks.call(thdf, "hung", "k", "for " + vm, () -> true, 200, hook.apply(vm));
        try {
            for (int i = 1; i < FeaturePluginHookCalls.CONCURRENT_CALLS; i++) {
                assertNull(check.apply("hangs"));
                assertEquals("refused", check.apply("other"));
                assertEquals("refused", strict.apply("other"));
            }
            assertNull(check.apply("hangs"));
            // all its places hang: the check is passed and the strict hook fails, both at once
            long start = System.currentTimeMillis();
            assertNull(check.apply("other"));
            assertEquals("feature plugin[hung] failed in AgentCommandPayload: an earlier call has not finished",
                    org.junit.Assert.assertThrows(OperationFailureException.class, () -> strict.apply("other"))
                            .getErrorCode().getDetails());
            assertTrue(System.currentTimeMillis() - start < 150);
        } finally {
            release.countDown();
        }
        for (int i = 0; i < 100 && check.apply("other") == null; i++) {
            Thread.sleep(20);
        }
        assertEquals("refused", strict.apply("other"));
    }

    @Test
    public void unknownOperationsFailLoadingAndFaultyChecksRefuseOnlyWhileLoaded() throws Exception {
        OperationChecks checks = new OperationChecks(200);
        checks.calls = calls(FeaturePluginHookCalls.CONCURRENT_CALLS);
        checks.thdf = thdf;
        String name = OperationCheck.VOLUME_DELETE;
        OperationCheck invalid = facts -> {
            facts.put("volumeUuid", "other");
            return null;
        };
        try {
            checks.featurePluginLoaded(provider("p", "volume.typo", invalid));
            org.junit.Assert.fail("unknown operation");
        } catch (IllegalArgumentException expected) {
            assertTrue(expected.getMessage().contains("volume.typo"));
        }
        LoadedFeaturePlugin broken = provider("p", name, invalid);
        checks.featurePluginLoaded(broken);
        assertTrue(checks.check(name, Collections::emptyMap).getDetails().contains("UnsupportedOperationException"));
        checks.featurePluginUnloading(broken);
        CountDownLatch release = new CountDownLatch(1);
        LoadedFeaturePlugin slow = provider("p", name, (OperationCheck) facts -> {
            try {
                release.await(5, TimeUnit.SECONDS);
            } catch (InterruptedException ignored) {
                Thread.currentThread().interrupt();
            }
            return null;
        });
        checks.featurePluginLoaded(slow);
        try {
            // silence is no refusal: the operations go on after the bound
            assertNull(checks.check(name, Collections::emptyMap));
            assertNull(checks.check(name, Collections::emptyMap));
            // one alarm for them, and the state of the plugin says so until the calls end
            assertEquals("p", alarms.poll(5, TimeUnit.SECONDS));
            assertNull(alarms.poll(300, TimeUnit.MILLISECONDS));
            assertEquals("AgentCommandPayload did not finish in 0.2 s", FeaturePlugins.notResponding("p"));
            // the check of another plugin is still asked
            LoadedFeaturePlugin other = provider("q", name, invalid);
            checks.featurePluginLoaded(other);
            assertTrue(checks.check(name, Collections::emptyMap).getDetails().contains("UnsupportedOperationException"));
            checks.featurePluginUnloading(other);
            checks.featurePluginUnloading(slow);
            checks.featurePluginLoaded(broken);
            checks.featurePluginUnloading(slow);
            assertTrue(checks.check(name, Collections::emptyMap).getDetails().contains("UnsupportedOperationException"));
        } finally {
            release.countDown();
        }
        for (int i = 0; i < 100 && FeaturePlugins.notResponding("p") != null; i++) {
            Thread.sleep(20);
        }
        assertNull(FeaturePlugins.notResponding("p"));
        // a check that refuses or throws raises none
        assertTrue(alarms.isEmpty());
    }

    @Test
    public void theStateOfAPluginNamesAHookUntilNoneOfItsHooksHangs() throws Exception {
        CountDownLatch[] release = {new CountDownLatch(1), new CountDownLatch(1)};
        try {
            for (int i = 0; i < release.length; i++) {
                CountDownLatch hook = release[i];
                assertNull(calls.callOrPass(thdf, "two", "hook" + i, "for a vm", () -> true, 200 + 100 * i,
                        () -> hook.await(5, TimeUnit.SECONDS)));
            }
            assertEquals("AgentCommandPayload did not finish in 0.2 s", FeaturePlugins.notResponding("two"));
            release[0].countDown();
            for (int i = 0; i < 100 && !"AgentCommandPayload did not finish in 0.3 s".equals(FeaturePlugins.notResponding("two")); i++) {
                Thread.sleep(20);
            }
            assertEquals("AgentCommandPayload did not finish in 0.3 s", FeaturePlugins.notResponding("two"));
        } finally {
            release[0].countDown();
            release[1].countDown();
        }
        for (int i = 0; i < 100 && FeaturePlugins.notResponding("two") != null; i++) {
            Thread.sleep(20);
        }
        assertNull(FeaturePlugins.notResponding("two"));
    }

    private DeclaredCheck platformChecks(long timeout) {
        DeclaredCheck checks = new DeclaredCheck(timeout);
        checks.setPoints(Arrays.asList(new DeclaredCheck.Point(DeclaredCheck.SLB_CIDR_OVERLAP),
                new DeclaredCheck.Point(DeclaredCheck.VM_OWNER_SECURITY_GROUP)));
        return checks;
    }

    @Test
    public void onlyThePlatformCanDeclareAnotherCheck() {
        String name = "another.check";
        try (GenericApplicationContext platform = new GenericApplicationContext()) {
            AnnotationConfigUtils.registerAnnotationConfigProcessors(platform);
            platform.getBeanFactory().registerSingleton("threads", thdf);
            platform.getBeanFactory().registerSingleton("another", new DeclaredCheck.Point(name));
            platform.registerBeanDefinition("checks", new RootBeanDefinition(DeclaredCheck.class));
            platform.refresh();
            DeclaredCheck checks = platform.getBean(DeclaredCheck.class);
            checks.calls = calls;
            LoadedFeaturePlugin plugin = provider("p1", name, ctx -> CheckDecider.Decision.ALLOW);
            assertFalse(checks.allows(name, Collections.emptyMap()));
            checks.featurePluginLoaded(plugin);
            assertTrue(checks.allows(name, Collections.emptyMap()));
            checks.featurePluginUnloading(plugin);
            assertFalse(checks.allows(name, Collections.emptyMap()));

            LoadedFeaturePlugin unknown = provider("p1", "unpublished", ctx -> CheckDecider.Decision.ALLOW);
            ((GenericApplicationContext) unknown.getApplicationContext()).getBeanFactory()
                    .registerSingleton("fake", new DeclaredCheck.Point("unpublished"));
            try {
                checks.featurePluginLoaded(unknown);
                org.junit.Assert.fail("a plugin cannot publish a check");
            } catch (IllegalArgumentException expected) {
                assertFalse(checks.hasProvider("unpublished"));
            }
        }
    }

    @Test
    public void staleUnloadDoesNotRemoveChecksOfANewerLoadWithTheSameId() {
        DeclaredCheck checks = platformChecks(5000);
        checks.calls = calls;
        checks.thdf = thdf;
        String id = DeclaredCheck.SLB_CIDR_OVERLAP;
        LoadedFeaturePlugin before = provider("same", id, ctx -> CheckDecider.Decision.DEFAULT);
        LoadedFeaturePlugin after = provider("same", id, ctx -> CheckDecider.Decision.ALLOW);
        checks.featurePluginLoaded(before);
        checks.featurePluginUnloading(before);
        checks.featurePluginLoaded(after);
        checks.featurePluginUnloading(before);
        assertTrue(checks.allows(id, Collections.emptyMap()));
        checks.featurePluginUnloading(after);
        assertFalse(checks.hasProvider(id));
    }

    @Test
    public void onlyTheRegisteredProviderCanWaiveTheNamedCheck() {
        DeclaredCheck checks = platformChecks(5000);
        checks.calls = calls;
        checks.thdf = thdf;
        String id = DeclaredCheck.SLB_CIDR_OVERLAP;
        Map<String, String> context = Collections.singletonMap("frontL3Uuid", "front");
        assertFalse(checks.allows(id, context));
        LoadedFeaturePlugin first = provider("p1", id, ctx -> "front".equals(ctx.get("frontL3Uuid"))
                ? CheckDecider.Decision.ALLOW : CheckDecider.Decision.DEFAULT);
        checks.featurePluginLoaded(first);
        assertTrue(checks.allows(id, context));
        assertFalse(checks.allows(id, Collections.emptyMap()));
        String ownerCheck = DeclaredCheck.VM_OWNER_SECURITY_GROUP;
        assertFalse(checks.hasProvider(ownerCheck));
        LoadedFeaturePlugin owner = provider("owner", ownerCheck, ctx -> CheckDecider.Decision.ALLOW);
        checks.featurePluginLoaded(owner);
        assertTrue(checks.hasProvider(ownerCheck));
        assertTrue(checks.allows(ownerCheck, Collections.emptyMap()));
        assertFalse(checks.allows(id, Collections.emptyMap()));
        checks.featurePluginUnloading(owner);
        assertFalse(checks.hasProvider(ownerCheck));
        assertFalse(checks.allows(ownerCheck, Collections.emptyMap()));
        LoadedFeaturePlugin second = provider("p2", id, ctx -> CheckDecider.Decision.DENY);
        try {
            checks.featurePluginLoaded(second);
            org.junit.Assert.fail("two providers for the same check");
        } catch (IllegalStateException conflict) {
            assertTrue(conflict.getMessage().contains("p1"));
            checks.featurePluginUnloading(second);
        }
        assertTrue(checks.allows(id, context));
        checks.featurePluginUnloading(first);
        assertFalse(checks.allows(id, context));
        checks.featurePluginLoaded(second);
        try {
            checks.allows(id, context);
            org.junit.Assert.fail("denial must stop the operation");
        } catch (OperationFailureException denied) {
            assertTrue(denied.getErrorCode().getDetails().contains("p2"));
        }
    }

    @Test
    public void unknownChecksAndResultsFromUnloadedProvidersCannotWaiveACheck() throws Exception {
        DeclaredCheck checks = platformChecks(5000);
        checks.thdf = thdf;
        checks.calls = calls;
        String id = DeclaredCheck.SLB_CIDR_OVERLAP;
        try {
            checks.featurePluginLoaded(provider("p1", "unknown", ctx -> CheckDecider.Decision.ALLOW));
            org.junit.Assert.fail("undeclared check");
        } catch (IllegalArgumentException expected) {
            assertTrue(expected.getMessage().contains("unknown"));
        }

        CountDownLatch started = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        LoadedFeaturePlugin old = provider("p1", id, ctx -> {
            started.countDown();
            try {
                release.await();
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
            return CheckDecider.Decision.ALLOW;
        });
        checks.featurePluginLoaded(old);
        Future<Boolean> result = pool.submit(() -> checks.allows(id, Collections.emptyMap()));
        try {
            assertTrue(started.await(2, TimeUnit.SECONDS));
            checks.featurePluginUnloading(old);
            checks.featurePluginLoaded(provider("p1", id, ctx -> CheckDecider.Decision.DEFAULT));
        } finally {
            release.countDown();
        }
        assertFalse(result.get(2, TimeUnit.SECONDS));
    }

    @Test
    public void aBrokenOrLateProviderCannotAllowTheOperation() {
        DeclaredCheck checks = platformChecks(200);
        checks.calls = calls;
        checks.thdf = thdf;
        String id = DeclaredCheck.SLB_CIDR_OVERLAP;
        CountDownLatch release = new CountDownLatch(1);
        for (CheckDecider decider : new CheckDecider[]{
                ctx -> null,
                ctx -> { throw new IllegalStateException("broken"); },
                ctx -> {
                    try {
                        release.await();
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                    }
                    return CheckDecider.Decision.ALLOW;
                }}) {
            LoadedFeaturePlugin plugin = provider("p1", id, decider);
            checks.featurePluginLoaded(plugin);
            try {
                checks.allows(id, Collections.emptyMap());
                org.junit.Assert.fail("no decision");
            } catch (OperationFailureException failure) {
                assertTrue(failure.getErrorCode().getDetails().contains("p1"));
            } finally {
                checks.featurePluginUnloading(plugin);
            }
        }
        release.countDown();
        assertFalse(checks.allows(id, Collections.emptyMap()));
    }

    @Test
    public void aRefusalOfThePlatformStaysWithoutAClearAllow() {
        DeclaredCheck checks = new DeclaredCheck(200);
        checks.calls = calls;
        checks.thdf = thdf;
        String id = "drs.storageType";
        checks.setPoints(Collections.singletonList(new DeclaredCheck.Point(id, 9)));
        Map<String, String> facts = Collections.singletonMap("clusterUuid", "c1");
        assertFalse("without a package nobody asks for the facts", checks.waives(id, () -> {
            throw new AssertionError("asked");
        }));

        CountDownLatch release = new CountDownLatch(1);
        CheckDecider hangs = ctx -> {
            try {
                release.await();
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
            return CheckDecider.Decision.ALLOW;
        };
        for (CheckDecider decider : new CheckDecider[]{
                ctx -> CheckDecider.Decision.DEFAULT,
                ctx -> CheckDecider.Decision.DENY,
                ctx -> null,
                ctx -> { throw new IllegalStateException("broken"); },
                hangs}) {
            LoadedFeaturePlugin plugin = provider("p1", id, decider);
            checks.featurePluginLoaded(plugin);
            assertFalse(checks.waives(id, () -> facts));
            if (decider == hangs) {
                assertFalse("an earlier call still hangs", checks.waives(id, () -> facts));
            }
            checks.featurePluginUnloading(plugin);
        }
        release.countDown();

        LoadedFeaturePlugin allows = provider("p1", id, ctx -> facts.equals(ctx)
                ? CheckDecider.Decision.ALLOW : CheckDecider.Decision.DEFAULT);
        checks.featurePluginLoaded(allows);
        assertTrue(checks.waives(id, () -> facts));
        assertFalse(checks.waives(id, Collections::emptyMap));
        IllegalStateException taken = org.junit.Assert.assertThrows(IllegalStateException.class,
                () -> checks.featurePluginLoaded(provider("p2", id, ctx -> CheckDecider.Decision.DEFAULT)));
        assertEquals("check drs.storageType already provided by p1", taken.getMessage());
        assertTrue(checks.waives(id, () -> facts));
        checks.featurePluginUnloading(allows);
        assertFalse(checks.waives(id, () -> facts));
    }

    @Test
    public void aCheckOfALaterContractAsksForThatContract() {
        DeclaredCheck checks = platformChecks(5000);
        checks.setPoints(Arrays.asList(new DeclaredCheck.Point(DeclaredCheck.SLB_CIDR_OVERLAP),
                new DeclaredCheck.Point("drs.cpuModel", 9)));
        CheckDecider allow = ctx -> CheckDecider.Decision.ALLOW;
        checks.featurePluginLoaded(ofContract(4, provider("old", DeclaredCheck.SLB_CIDR_OVERLAP, allow)));
        IllegalArgumentException refused = org.junit.Assert.assertThrows(IllegalArgumentException.class,
                () -> checks.featurePluginLoaded(ofContract(8, provider("p1", "drs.cpuModel", allow))));
        assertEquals("check drs.cpuModel requires contract >=1.9", refused.getMessage());
        assertFalse(checks.hasProvider("drs.cpuModel"));
        checks.featurePluginLoaded(ofContract(9, provider("p1", "drs.cpuModel", allow)));
        assertTrue(checks.hasProvider("drs.cpuModel"));
    }

    private LoadedFeaturePlugin ofContract(int minor, LoadedFeaturePlugin plugin) {
        return new LoadedFeaturePlugin(plugin.getId(), getClass().getClassLoader(), Collections.emptyList(),
                Collections.emptyMap(), Collections.emptyList(), plugin.getApplicationContext(), null, minor);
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

    public interface AsyncService {
        void submit(Completion done);
    }

    public interface ValueService {
        void fetch(ReturnValueCompletion<String> done);
    }

    @Test
    public void serviceHoldsItsLoadThroughInlineAnswerAndReturn() {
        LoadedFeaturePlugin plugin = provider("p1", "service", new Object());
        AsyncService service = plugin.guardService(AsyncService.class, done -> {
            done.success();
            assertFalse(plugin.stopIfIdle());
            done.fail(null);
        });
        AtomicInteger replies = new AtomicInteger();
        Completion reply = new Completion(null) {
            @Override public void success() {
                assertFalse(plugin.stopIfIdle());
                replies.incrementAndGet();
            }
            @Override public void fail(ErrorCode error) { throw new AssertionError("unexpected second answer"); }
        };
        service.submit(reply);
        assertEquals(1, replies.get());
        assertTrue(plugin.stopIfIdle());
        try {
            service.submit(reply);
            org.junit.Assert.fail("inactive service must be rejected");
        } catch (CloudRuntimeException expected) {
            assertTrue(expected.getMessage().contains("no longer active"));
        }
        assertTrue(plugin.stopIfIdle());
    }

    @Test
    public void serviceWaitsForDeferredFailureAndReleasesOnThrow() {
        LoadedFeaturePlugin plugin = provider("p1", "service", new Object());
        List<ReturnValueCompletion<String>> pending = new ArrayList<>();
        ValueService service = plugin.guardService(ValueService.class, pending::add);
        ErrorCode expected = new ErrorCode();
        AtomicInteger replies = new AtomicInteger();
        service.fetch(new ReturnValueCompletion<String>(null) {
            @Override public void success(String ignored) { throw new AssertionError("unexpected second answer"); }
            @Override public void fail(ErrorCode error) {
                assertTrue(expected == error);
                assertFalse(plugin.stopIfIdle());
                replies.incrementAndGet();
            }
        });
        assertFalse(plugin.stopIfIdle());
        pending.get(0).fail(expected);
        pending.get(0).success("late");
        assertEquals(1, replies.get());
        AsyncService failing = plugin.guardService(AsyncService.class, done -> {
            throw new IllegalStateException("submission refused");
        });
        AtomicInteger failures = new AtomicInteger();
        AtomicReference<ErrorCode> submissionError = new AtomicReference<>();
        failing.submit(new Completion(null) {
            @Override public void success() { org.junit.Assert.fail("failed submission must not succeed"); }
            @Override public void fail(ErrorCode error) {
                failures.incrementAndGet();
                submissionError.set(error);
            }
        });
        assertEquals(1, failures.get());
        assertNotNull(submissionError.get());
        assertTrue(submissionError.get().getDetails().contains("submission refused"));
        assertTrue(plugin.stopIfIdle());
    }

    @Test
    public void aCallerTimeoutDoesNotReleaseTheWorkerOrPinAnotherLoad() throws Exception {
        LoadedFeaturePlugin old = provider("p1", "first", new Object());
        LoadedFeaturePlugin other = provider("p1", "second", new Object());
        CountDownLatch entered = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        Future<?> caller = pool.submit(() -> org.junit.Assert.assertThrows(OperationFailureException.class,
                () -> calls.callOwned(thdf, old, "owned", "test", () -> true, 1000, () -> {
                    entered.countDown();
                    release.await();
                    return null;
                })));
        try {
            assertTrue(entered.await(2, TimeUnit.SECONDS));
            caller.get(3, TimeUnit.SECONDS);
            assertFalse(old.stopIfIdle());
            assertTrue(other.stopIfIdle());
            old.acceptCalls(false);
            assertFalse(old.awaitCalls(0));
        } finally {
            release.countDown();
        }
        assertTrue(old.awaitCalls(2000));
        assertFalse(old.enterCall());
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
