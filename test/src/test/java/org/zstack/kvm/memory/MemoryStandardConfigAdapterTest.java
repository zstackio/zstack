package org.zstack.kvm.memory;

import org.junit.After;
import org.junit.Before;
import org.junit.Test;
import org.mockito.ArgumentCaptor;
import org.mockito.MockedStatic;
import org.zstack.core.componentloader.PluginRegistry;
import org.zstack.core.config.GlobalConfig;
import org.zstack.core.config.GlobalConfigBeforeUpdateExtensionPoint;
import org.zstack.core.config.GlobalConfigException;
import org.zstack.core.config.GlobalConfigUpdateExtensionPoint;
import org.zstack.core.db.Q;
import org.zstack.core.db.SQL;
import org.zstack.core.thread.Task;
import org.zstack.core.thread.ThreadFacade;
import org.zstack.header.host.HostVO;
import org.zstack.kvm.memory.MemoryStandardConfigurationCoordinator.ZramChange;
import org.zstack.resourceconfig.ResourceConfig;
import org.zstack.resourceconfig.ResourceConfigDeleteExtensionPoint;
import org.zstack.resourceconfig.ResourceConfigFacade;
import org.zstack.resourceconfig.ResourceConfigInventory;
import org.zstack.resourceconfig.ResourceConfigUpdateExtensionPoint;
import org.zstack.resourceconfig.ResourceConfigValidatorExtensionPoint;

import java.lang.reflect.Field;
import java.lang.reflect.Proxy;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.IdentityHashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Function;
import javax.persistence.EntityManager;

import static org.junit.Assert.*;
import static org.mockito.MockMakers.INLINE;
import static org.mockito.Mockito.*;
import static org.zstack.kvm.memory.MemoryStandardConfigurationCoordinator.ZramChange.*;

public class MemoryStandardConfigAdapterTest {
    private final Map<List<?>, Integer> callbackSizes = new IdentityHashMap<>();

    @Before public void rememberGlobalCallbacks() {
        for (MemoryStandardField field : MemoryStandardField.values()) {
            GlobalConfig config = field.config();
            for (List<?> callbacks : Arrays.<List<?>>asList(config.getValidators(),
                    config.getLocalBeforeUpdateExtensions(), config.getLocalUpdateExtensions())) {
                callbackSizes.put(callbacks, callbacks.size());
            }
        }
    }

    @After public void restoreGlobalCallbacks() {
        callbackSizes.forEach((callbacks, size) -> callbacks.subList(size, callbacks.size()).clear());
    }

    @Test public void onlyTurningZramOnCanResumeAManuallyDrainedHost() throws Exception {
        GlobalConfig zram = MemoryStandardField.ZRAM_ENABLED.config();
        ResourceConfig resource = mock(ResourceConfig.class);
        ResourceConfigFacade facade = mock(ResourceConfigFacade.class);
        when(facade.getResourceConfig(anyString())).thenReturn(new ResourceConfig());
        when(facade.getResourceConfig(zram.getIdentity())).thenReturn(resource);
        ThreadFacade threads = mock(ThreadFacade.class);
        doAnswer(call -> ((Task<?>) call.getArguments()[0]).call()).when(threads).submit(org.mockito.ArgumentMatchers.<Task<Void>>any());
        List<ZramChange> changes = new ArrayList<>();
        new MemoryStandardConfigurationCoordinator(null, null, threads, (uuid, change) -> changes.add(change)).install(facade);

        ArgumentCaptor<ResourceConfigUpdateExtensionPoint> update = ArgumentCaptor.forClass(ResourceConfigUpdateExtensionPoint.class);
        verify(resource).installLocalUpdateExtension(update.capture());
        GlobalConfigUpdateExtensionPoint global = zram.getLocalUpdateExtensions().get(zram.getLocalUpdateExtensions().size() - 1);
        GlobalConfig on = mock(GlobalConfig.class), off = mock(GlobalConfig.class);
        when(on.value()).thenReturn("true");
        when(off.value()).thenReturn("false");
        global.updateGlobalConfig(on, on);
        global.updateGlobalConfig(off, on);
        update.getValue().updateResourceConfig(resource, "host", "HostVO", "TRUE", "true");
        update.getValue().updateResourceConfig(resource, "host", "HostVO", "false", "true");
        update.getValue().updateResourceConfig(resource, "host", "HostVO", "true", "false");
        // A blank legacy override previously inherited the cluster switch.
        ResourceConfigInventory parent = new ResourceConfigInventory();
        parent.setResourceUuid("cluster");
        parent.setValue("true");
        ResourceConfigInventory written = new ResourceConfigInventory();
        written.setResourceUuid("host");
        written.setValue("true");
        when(resource.getEffectiveResourceConfigs("host")).thenReturn(Arrays.asList(written, parent));
        update.getValue().updateResourceConfig(resource, "host", "HostVO", "", "true");
        parent.setValue("false");
        update.getValue().updateResourceConfig(resource, "host", "HostVO", "", "true");
        assertEquals(Arrays.asList(NONE, REENABLED, NONE, REENABLED, NONE, NONE, REENABLED), changes);
    }

    @Test public void deletingAnOffOverrideUnderAnOnParentResumesTheHost() throws Exception {
        GlobalConfig zram = MemoryStandardField.ZRAM_ENABLED.config();
        ResourceConfig resource = mock(ResourceConfig.class);
        ResourceConfigFacade facade = mock(ResourceConfigFacade.class);
        when(facade.getResourceConfig(anyString())).thenReturn(new ResourceConfig());
        when(facade.getResourceConfig(zram.getIdentity())).thenReturn(resource);
        ThreadFacade threads = mock(ThreadFacade.class);
        doAnswer(call -> ((Task<?>) call.getArguments()[0]).call()).when(threads).submit(org.mockito.ArgumentMatchers.<Task<Void>>any());
        List<ZramChange> changes = new ArrayList<>();
        new MemoryStandardConfigurationCoordinator(null, null, threads, (uuid, change) -> changes.add(change)).install(facade);
        ArgumentCaptor<ResourceConfigDeleteExtensionPoint> delete = ArgumentCaptor.forClass(ResourceConfigDeleteExtensionPoint.class);
        verify(resource).installLocalDeleteExtension(delete.capture());

        // The override row is gone: the Host now inherits the cluster.
        ResourceConfigInventory parent = new ResourceConfigInventory();
        parent.setResourceUuid("cluster");
        parent.setValue("true");
        when(resource.getEffectiveResourceConfigs("host")).thenReturn(Collections.singletonList(parent));
        delete.getValue().deleteResourceConfig(resource, "host", "HostVO", "false");
        delete.getValue().deleteResourceConfig(resource, "host", "HostVO", "true");
        delete.getValue().deleteResourceConfig(resource, "host", "HostVO", "");
        parent.setValue("false");
        delete.getValue().deleteResourceConfig(resource, "host", "HostVO", "false");
        assertEquals(Arrays.asList(REENABLED, NONE, NONE, NONE), changes);
    }

    @Test public void enablingTheParentRespectsHostsWithTheirOwnZramSetting() throws Exception {
        Map<String, ZramChange> planned = new LinkedHashMap<>();
        MemoryOptimizationManager manager = new MemoryOptimizationManager() {
            @Override void planConfiguration(String host, ZramChange change) {
                planned.put(host, change);
            }
        };
        Field repository = MemoryOptimizationManager.class.getDeclaredField("repository");
        repository.setAccessible(true);
        repository.set(manager, new MemoryRepository() {
            @Override protected <T> T transaction(Function<EntityManager, T> work) { return work.apply(null); }
        });
        Q hosts = mock(Q.class, RETURNS_SELF);
        when(hosts.listValues()).thenReturn(Arrays.asList("inheriting", "overridden"));
        SQL overrides = mock(SQL.class, RETURNS_SELF);
        when(overrides.list()).thenReturn(Collections.singletonList("overridden"));
        try (MockedStatic<Q> queries = mockStatic(Q.class, withSettings().mockMaker(INLINE));
             MockedStatic<SQL> sql = mockStatic(SQL.class, withSettings().mockMaker(INLINE))) {
            queries.when(() -> Q.New(HostVO.class)).thenReturn(hosts);
            sql.when(() -> SQL.New(anyString(), eq(String.class))).thenReturn(overrides);
            manager.standardConfigurationChanged(null, REENABLED);
        }
        assertEquals(REENABLED, planned.get("inheriting"));
        assertEquals(NONE, planned.get("overridden"));
    }

    @Test public void aFirstHostOverrideComparesWithTheClusterValueItInherited() throws Exception {
        GlobalConfig zram = MemoryStandardField.ZRAM_ENABLED.config();
        ResourceConfig resource = mock(ResourceConfig.class);
        ResourceConfigFacade facade = mock(ResourceConfigFacade.class);
        when(facade.getResourceConfig(anyString())).thenReturn(new ResourceConfig());
        when(facade.getResourceConfig(zram.getIdentity())).thenReturn(resource);
        ThreadFacade threads = mock(ThreadFacade.class);
        doAnswer(call -> ((Task<?>) call.getArguments()[0]).call()).when(threads).submit(org.mockito.ArgumentMatchers.<Task<Void>>any());
        PluginRegistry registry = (PluginRegistry) Proxy.newProxyInstance(PluginRegistry.class.getClassLoader(),
                new Class<?>[]{PluginRegistry.class}, (proxy, method, args) ->
                        "getExtensionList".equals(method.getName())
                                ? Collections.singletonList((MemoryLicenseExtensionPoint) () -> Long.MAX_VALUE) : null);
        MemoryRepository repository = new MemoryRepository() {
            @Override public String standardChangeRefusal(MemoryStandardField changed, String resourceUuid, String newValue) {
                return null;
            }
        };
        List<ZramChange> changes = new ArrayList<>();
        new MemoryStandardConfigurationCoordinator(repository, registry, threads, (uuid, change) -> changes.add(change)).install(facade);
        ArgumentCaptor<ResourceConfigValidatorExtensionPoint> validator = ArgumentCaptor.forClass(ResourceConfigValidatorExtensionPoint.class);
        ArgumentCaptor<ResourceConfigUpdateExtensionPoint> update = ArgumentCaptor.forClass(ResourceConfigUpdateExtensionPoint.class);
        verify(resource).installValidatorExtension(validator.capture());
        verify(resource).installLocalUpdateExtension(update.capture());

        // The global switch is on and the Host inherits the cluster's off: ResourceConfig reports the global value.
        when(resource.getResourceConfigValue("host", String.class)).thenReturn("false");
        validator.getValue().validateResourceConfig("host", "true", "true");
        update.getValue().updateResourceConfig(resource, "host", "HostVO", "true", "true");
        // The Host now has its own on: setting it again changes nothing.
        when(resource.getResourceConfigValue("host", String.class)).thenReturn("true");
        validator.getValue().validateResourceConfig("host", "true", "true");
        update.getValue().updateResourceConfig(resource, "host", "HostVO", "true", "true");
        assertEquals(Arrays.asList(REENABLED, NONE), changes);
    }

    @Test public void blankGlobalCapacityResetIsLeftForTheAtomicApiInterceptor() throws Exception {
        MemoryStandardField field = MemoryStandardField.ZRAM_LOGICAL_CAPACITY;
        GlobalConfig config = field.config();
        Field defaultValue = GlobalConfig.class.getDeclaredField("defaultValue");
        defaultValue.setAccessible(true);
        Object previousDefault = defaultValue.get(config);
        final boolean[] checked = {false};
        MemoryRepository repository = new MemoryRepository() {
            @Override public String standardChangeRefusal(MemoryStandardField changed, String resourceUuid, String newValue) {
                assertSame(field, changed);
                assertNull(resourceUuid);
                assertEquals("4096", newValue);
                checked[0] = true;
                return "capacity refusal";
            }
        };
        PluginRegistry registry = (PluginRegistry) Proxy.newProxyInstance(PluginRegistry.class.getClassLoader(),
                new Class<?>[]{PluginRegistry.class}, (proxy, method, args) ->
                        "getExtensionList".equals(method.getName())
                                ? Collections.singletonList((MemoryLicenseExtensionPoint) () -> Long.MAX_VALUE) : null);
        ThreadFacade thdf = (ThreadFacade) Proxy.newProxyInstance(ThreadFacade.class.getClassLoader(),
                new Class<?>[]{ThreadFacade.class}, (proxy, method, args) -> null);
        ResourceConfig resource = new ResourceConfig();
        ResourceConfigFacade rcf = (ResourceConfigFacade) Proxy.newProxyInstance(ResourceConfigFacade.class.getClassLoader(),
                new Class<?>[]{ResourceConfigFacade.class}, (proxy, method, args) -> resource);

        try {
            defaultValue.set(config, "");
            new MemoryStandardConfigurationCoordinator(repository, registry, thdf, (uuid, change) -> {}).install(rcf);
            GlobalConfigBeforeUpdateExtensionPoint installed = config.getLocalBeforeUpdateExtensions()
                    .get(config.getLocalBeforeUpdateExtensions().size() - 1);

            installed.beforeUpdateExtensionPoint(config, "");
            assertFalse("blank reset is validated atomically by the API interceptor, not this per-key callback", checked[0]);
            try {
                installed.beforeUpdateExtensionPoint(config, "4096");
                fail("a non-default update must keep the normal capacity validation");
            } catch (GlobalConfigException expected) {
                assertTrue(expected.getMessage().contains("capacity refusal"));
            }
            assertTrue("the UpdateGlobalConfig local before-update path must still validate normal values", checked[0]);
        } finally {
            defaultValue.set(config, previousDefault);
        }
    }

    @Test public void resettingAGlobalSettingToItsDefaultIsAlwaysAllowed() throws Exception {
        MemoryStandardField field = MemoryStandardField.forPath("zram.logicalCapacityBytes");
        Field defaultValue = org.zstack.core.config.GlobalConfig.class.getDeclaredField("defaultValue");
        defaultValue.setAccessible(true);
        Object previous = defaultValue.get(field.config());
        defaultValue.set(field.config(), "");
        try {
            // ResetGlobalConfig writes the blank default; validating it would stop the reset half way.
            assertTrue(MemoryStandardConfigurationCoordinator.restoresDefault(field, ""));
            assertFalse(MemoryStandardConfigurationCoordinator.restoresDefault(field, "8589934592"));
        } finally {
            defaultValue.set(field.config(), previous);
        }
    }

    @Test public void thePreparedBackendIsRecordedNotConfigured() {
        // Only a successful PrepareHostMemoryWritebackBackend records the backend the Host really claimed.
        for (String path : Arrays.asList("writeback.backendResourceUuid", "writeback.backendCapacityBytes")) {
            MemoryStandardField field = MemoryStandardField.forPath(path);
            GlobalConfigException refused = assertThrows(GlobalConfigException.class,
                    () -> MemoryStandardConfigurationCoordinator.requireConfigurable(field));
            assertEquals("deleting the Host override is refused like an update", refused.getMessage(),
                    new MemoryRepository().capacityOverrideDeleteRefusal(field.category(), field.configName(), "host-1"));
        }
        for (String path : Arrays.asList("writeback.enabled", "zram.enabled", "zram.logicalCapacityBytes")) {
            MemoryStandardConfigurationCoordinator.requireConfigurable(MemoryStandardField.forPath(path));
        }
    }

    @Test public void typedBlankWritesRejectButFeatureNoneIsAccepted() {
        MemoryStandardField field = MemoryStandardField.forPath("ksm.enabled");
        assertThrows(org.zstack.core.config.GlobalConfigException.class,
                () -> MemoryStandardConfigurationCoordinator.validateScalar(field, " \t "));
        assertNull(MemoryStandardConfigCodec.decode("ksm.enabled", "   "));
        for (String path : Arrays.asList("ksm.enabled", "ksm.zeroPagesEnabled", "zram.enabled", "writeback.enabled")) {
            try { MemoryStandardConfigurationCoordinator.validateScalar(MemoryStandardField.forPath(path), "none"); }
            catch (RuntimeException invalid) { fail(path + " must accept the existing none encoding: " + invalid.getMessage()); }
            assertNull(MemoryStandardConfigCodec.decode(path, "none"));
        }
        assertThrows(IllegalArgumentException.class,
                () -> MemoryStandardConfigCodec.decode("zram.logicalCapacityBytes", "none"));
    }

    @Test public void aRamLimitAboveTheZramLogicalCapacityIsRefused() {
        long memory = 16464789504L;
        // The default logical capacity is half of MemTotal, page aligned, as the service resolves it.
        long half = 8232394752L;
        assertNotNull(MemoryStandardConfigurationCoordinator.capacityRefusal(null, 8769265664L, memory));
        assertNull(MemoryStandardConfigurationCoordinator.capacityRefusal(null, half, memory));
        assertNotNull(MemoryStandardConfigurationCoordinator.capacityRefusal(null, half + 4096, memory));
        assertNotNull(MemoryStandardConfigurationCoordinator.capacityRefusal(4L << 30, 5L << 30, memory));
        assertNull(MemoryStandardConfigurationCoordinator.capacityRefusal(12L << 30, 10L << 30, memory));
        // A RAM limit left to the service default follows the logical capacity.
        assertNull(MemoryStandardConfigurationCoordinator.capacityRefusal(4L << 30, null, memory));
        // Without the Host's memory the default cannot be judged here; the service still refuses it.
        assertNull(MemoryStandardConfigurationCoordinator.capacityRefusal(null, 8769265664L, null));
        String reason = MemoryStandardConfigurationCoordinator.capacityRefusal(null, 8769265664L, memory);
        assertTrue(reason, reason.contains("8769265664") && reason.contains("8232394752"));
    }

    @Test public void hotMemoryIntervalIsSecondsWithIndependentBounds() {
        MemoryStandardField field = MemoryStandardField.forPath("hotMemory.interval");
        for (String value : Arrays.asList("300", "301", "600", "86400")) {
            MemoryStandardConfigurationCoordinator.validateScalar(field, value);
            assertEquals(Long.valueOf(value), MemoryStandardConfigCodec.decode(field.path(), value));
        }
        for (String value : Arrays.asList("0", "299", "86401", "-1", "600.5", "none", "true")) {
            assertThrows(org.zstack.core.config.GlobalConfigException.class,
                    () -> MemoryStandardConfigurationCoordinator.validateScalar(field, value));
        }
        // Adding a seconds field must not weaken existing byte-count validation.
        assertThrows(org.zstack.core.config.GlobalConfigException.class,
                () -> MemoryStandardConfigurationCoordinator.validateScalar(
                        MemoryStandardField.ZRAM_RAM_LIMIT, "600"));
        assertEquals(Boolean.TRUE, MemoryStandardConfigCodec.decode("hotMemory.enabled", "true"));
        assertEquals(Boolean.FALSE, MemoryStandardConfigCodec.decode("hotMemory.enabled", "false"));
        assertNull(MemoryStandardConfigCodec.decode("hotMemory.enabled", "none"));
    }
}
