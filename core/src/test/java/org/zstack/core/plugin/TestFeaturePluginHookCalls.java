package org.zstack.core.plugin;

import org.apache.commons.io.FileUtils;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;
import org.springframework.beans.factory.support.RootBeanDefinition;
import org.springframework.context.annotation.AnnotationConfigUtils;
import org.springframework.context.support.GenericApplicationContext;
import org.zstack.core.config.GlobalConfig;
import org.zstack.core.config.GlobalConfigFacade;
import org.zstack.core.config.GlobalConfigVO;
import org.zstack.core.errorcode.ErrorFacade;
import org.zstack.header.identity.AccountConstant;
import org.zstack.header.identity.SessionInventory;
import org.zstack.header.plugin.contract.ListColumnFilter;
import org.zstack.header.plugin.contract.CheckDecider;
import org.zstack.header.plugin.contract.OperationCheck;
import org.zstack.header.plugin.contract.DeclaredDefault.ByteThresholds;
import org.zstack.header.plugin.contract.DeclaredDefault.KvmAgentMemory;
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
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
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

    private DeclaredDefaults platformDefaults(Map<String, GlobalConfig> settings) {
        DeclaredDefaults defaults = new DeclaredDefaults();
        String alarm = "kvm.kvmagent.physicalmemory.usage.alarm.threshold";
        String hard = "kvm.kvmagent.physicalmemory.usage.hardlimit";
        defaults.setPoints(Arrays.asList(new DeclaredDefaults.Point("kvmAgentMemory", alarm, hard),
                new DeclaredDefaults.Point("second", "other.alarm", "other.limit")));
        GlobalConfigVO setting = new GlobalConfigVO();
        setting.setDefaultValue("2");
        setting.setValue("2");
        settings.put(alarm, GlobalConfig.valueOf(setting));
        settings.put("other.alarm", GlobalConfig.valueOf(setting));
        setting.setDefaultValue("10");
        setting.setValue("10");
        settings.put(hard, GlobalConfig.valueOf(setting));
        settings.put("other.limit", GlobalConfig.valueOf(setting));
        defaults.configs = (GlobalConfigFacade) Proxy.newProxyInstance(getClass().getClassLoader(),
                new Class[]{GlobalConfigFacade.class}, (proxy, method, args) -> settings);
        return defaults;
    }

    @Test
    public void namedThresholdsShareLegacyOwnershipButNotOtherSettings() {
        Map<String, GlobalConfig> settings = new LinkedHashMap<>();
        DeclaredDefaults defaults = platformDefaults(settings);
        ByteThresholds pair = new ByteThresholds(2, 5, true);
        LoadedFeaturePlugin other = provider("other", "second", pair);
        LoadedFeaturePlugin first = provider("memory", "kvmAgentMemory", new ByteThresholds(3, 7, false));
        defaults.featurePluginLoaded(other);
        assertNull(defaults.kvmAgentMemory());
        defaults.featurePluginLoaded(first);
        assertEquals(7, defaults.kvmAgentMemory().hardLimitBytes);
        assertFalse(defaults.kvmAgentMemory().warnBeforeHardLimit);
        try {
            defaults.featurePluginLoaded(provider("old", "second", new KvmAgentMemory(4, 9, true)));
            org.junit.Assert.fail("legacy and named providers cannot occupy the same point");
        } catch (IllegalStateException conflict) {
            assertTrue(conflict.getMessage().contains("memory"));
        }
        assertEquals(pair, defaults.thresholds("second"));
        GlobalConfig original = settings.remove("other.limit");
        assertNull(defaults.thresholds("second"));
        assertEquals(3, defaults.thresholds("kvmAgentMemory").alarmBytes);
        settings.put("other.limit", original);
        defaults.featurePluginUnloading(first);
        assertNull(defaults.kvmAgentMemory());
        assertEquals(pair, defaults.thresholds("second"));
        defaults.featurePluginUnloading(other);
        assertNull(defaults.thresholds("second"));
    }

    @Test
    public void pluginCannotPublishItsOwnThresholdOrPartiallyLoadDefaults() {
        DeclaredDefaults defaults = platformDefaults(new LinkedHashMap<>());
        LoadedFeaturePlugin plugin = provider("p", "second", new ByteThresholds(2, 5, false));
        GenericApplicationContext child = (GenericApplicationContext) plugin.getApplicationContext();
        child.getBeanFactory().registerSingleton("fake", new DeclaredDefaults.Point("invented", "a", "b"));
        child.getBeanFactory().registerSingleton("invented", new ByteThresholds(2, 4, false));
        try {
            defaults.featurePluginLoaded(plugin);
            org.junit.Assert.fail("unknown threshold");
        } catch (IllegalArgumentException expected) {
            assertTrue(expected.getMessage().contains("invented"));
        }
        assertNull(defaults.thresholds("second"));
        assertNull(defaults.thresholds("invented"));
    }

    @Test
    public void typedDefaultsHaveOneOwnerAndAreRemovedWithThePlugin() {
        DeclaredDefaults defaults = platformDefaults(new LinkedHashMap<>());
        assertNull(defaults.kvmAgentMemory());
        KvmAgentMemory first = new KvmAgentMemory(2L << 30, 5L << 30, true);
        LoadedFeaturePlugin p1 = provider("p1", "limits", first);
        LoadedFeaturePlugin p2 = provider("p2", "otherName", new KvmAgentMemory(3L << 30, 6L << 30, false));
        defaults.featurePluginLoaded(p1);
        assertEquals(first, defaults.kvmAgentMemory());
        try {
            defaults.featurePluginLoaded(p2);
            org.junit.Assert.fail("conflicting defaults");
        } catch (IllegalStateException conflict) {
            assertTrue(conflict.getMessage().contains("p1"));
            defaults.featurePluginUnloading(p2);
        }
        assertEquals(first, defaults.kvmAgentMemory());
        defaults.featurePluginUnloading(p1);
        assertNull(defaults.kvmAgentMemory());
        defaults.featurePluginLoaded(p2);
        assertEquals(6L << 30, defaults.kvmAgentMemory().hardLimitBytes);
        assertFalse(defaults.kvmAgentMemory().warnBeforeHardLimit);
    }

    @Test
    public void editedMemorySettingsTakePrecedenceUntilReset() {
        Map<String, GlobalConfig> settings = new LinkedHashMap<>();
        DeclaredDefaults defaults = platformDefaults(settings);
        settings.clear();
        KvmAgentMemory policy = new KvmAgentMemory(2L << 30, 5L << 30, true);
        LoadedFeaturePlugin plugin = provider("memory", "limits", policy);
        defaults.featurePluginLoaded(plugin);
        assertNull(defaults.kvmAgentMemory());
        GlobalConfigVO alarm = new GlobalConfigVO();
        alarm.setDefaultValue("2147483648");
        GlobalConfigVO hard = new GlobalConfigVO();
        hard.setDefaultValue("10737418240");
        for (GlobalConfigVO setting : new GlobalConfigVO[]{alarm, hard}) {
            boolean custom = setting == alarm;
            alarm.setValue(custom ? "3221225472" : alarm.getDefaultValue());
            hard.setValue(custom ? hard.getDefaultValue() : "8589934592");
            settings.put("kvm.kvmagent.physicalmemory.usage.alarm.threshold", GlobalConfig.valueOf(alarm));
            settings.put("kvm.kvmagent.physicalmemory.usage.hardlimit", GlobalConfig.valueOf(hard));
            assertNull(defaults.kvmAgentMemory());
        }
        hard.setValue(hard.getDefaultValue());
        settings.put("kvm.kvmagent.physicalmemory.usage.hardlimit", GlobalConfig.valueOf(hard));
        assertEquals(policy, defaults.kvmAgentMemory());
        defaults.featurePluginUnloading(plugin);
        assertNull(defaults.kvmAgentMemory());
        assertEquals("10737418240", settings.get("kvm.kvmagent.physicalmemory.usage.hardlimit").value());
    }

    @Test
    public void invalidMemoryDefaultsAreRefusedBeforePublication() {
        for (long[] pair : new long[][]{{0, 5}, {-1, 5}, {5, 5}, {6, 5}}) {
            try {
                new ByteThresholds(pair[0], pair[1], true);
                org.junit.Assert.fail("invalid named thresholds");
            } catch (IllegalArgumentException expected) {
                assertTrue(expected.getMessage().contains("hard limit"));
            }
            try {
                new KvmAgentMemory(pair[0], pair[1], true);
                org.junit.Assert.fail("invalid thresholds");
            } catch (IllegalArgumentException expected) {
                assertTrue(expected.getMessage().contains("hard limit"));
            }
        }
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
    public void operationChecksAreOrderedRefusalsAndCannotWaiveAnotherGuard() {
        OperationChecks checks = new OperationChecks();
        checks.calls = calls;
        checks.thdf = thdf;
        String name = OperationCheck.SNAPSHOT_REVERT;
        List<String> seen = new ArrayList<>();
        LoadedFeaturePlugin b = provider("b", name, (OperationCheck) context -> {
            seen.add("b");
            return "protected";
        });
        LoadedFeaturePlugin a = provider("a", name, (OperationCheck) context -> {
            seen.add("a");
            return context.containsKey("volumeUuid") ? null : "missing volume";
        });
        checks.featurePluginLoaded(b);
        checks.featurePluginLoaded(a);
        assertNull(checks.check(OperationCheck.VM_STOP, () -> { throw new AssertionError(); }));
        assertTrue(checks.check(name, Collections::emptyMap).getDetails().contains("missing volume"));
        assertEquals(Collections.singletonList("a"), seen);
        seen.clear();
        assertTrue(checks.check(name, () -> Collections.singletonMap("volumeUuid", "v"))
                .getDetails().contains("protected"));
        assertEquals(java.util.Arrays.asList("a", "b"), seen);
        checks.featurePluginUnloading(b);
        assertNull(checks.check(name, () -> Collections.singletonMap("volumeUuid", "v")));
        checks.featurePluginUnloading(a);
        assertNull(checks.check(name, () -> { throw new AssertionError(); }));
    }

    @Test
    public void unknownOperationsFailLoadingAndFaultyChecksRefuseOnlyWhileLoaded() {
        OperationChecks checks = new OperationChecks(200);
        checks.calls = calls;
        checks.thdf = thdf;
        String name = OperationCheck.VOLUME_DELETE;
        OperationCheck invalid = facts -> facts.put("volumeUuid", "other");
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
            assertTrue(checks.check(name, Collections::emptyMap).getDetails().contains("did not"));
            checks.featurePluginUnloading(slow);
            checks.featurePluginLoaded(broken);
            checks.featurePluginUnloading(slow);
            assertTrue(checks.check(name, Collections::emptyMap).getDetails().contains("UnsupportedOperationException"));
        } finally {
            release.countDown();
        }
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
    public void staleUnloadDoesNotRemoveNewDefaultsWithTheSameId() {
        DeclaredDefaults defaults = platformDefaults(new LinkedHashMap<>());
        KvmAgentMemory newer = new KvmAgentMemory(3L << 30, 6L << 30, false);
        LoadedFeaturePlugin before = provider("same", "limits", new KvmAgentMemory(2L << 30, 5L << 30, true));
        LoadedFeaturePlugin after = provider("same", "limits", newer);
        defaults.featurePluginLoaded(before);
        defaults.featurePluginUnloading(before);
        defaults.featurePluginLoaded(after);
        defaults.featurePluginUnloading(before);
        assertEquals(newer, defaults.kvmAgentMemory());
        defaults.featurePluginUnloading(after);
        assertNull(defaults.kvmAgentMemory());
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
