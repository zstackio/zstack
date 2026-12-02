package org.zstack.kvm.memory;

import org.junit.Test;
import org.zstack.core.componentloader.PluginRegistry;
import org.zstack.core.config.GlobalConfig;
import org.zstack.core.config.GlobalConfigBeforeUpdateExtensionPoint;
import org.zstack.core.config.GlobalConfigException;
import org.zstack.core.thread.ThreadFacade;
import org.zstack.resourceconfig.ResourceConfig;
import org.zstack.resourceconfig.ResourceConfigFacade;

import java.lang.reflect.Field;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.lang.reflect.Proxy;

import static org.junit.Assert.*;

public class MemoryStandardConfigAdapterTest {
    @Test public void blankGlobalCapacityResetIsLeftForTheAtomicApiInterceptor() throws Exception {
        MemoryStandardField field = MemoryStandardField.ZRAM_LOGICAL_CAPACITY;
        GlobalConfig config = field.config();
        Field defaultValue = GlobalConfig.class.getDeclaredField("defaultValue");
        defaultValue.setAccessible(true);
        Object previousDefault = defaultValue.get(config);
        List<GlobalConfigBeforeUpdateExtensionPoint> extensions = config.getLocalBeforeUpdateExtensions();
        GlobalConfigBeforeUpdateExtensionPoint[] previousExtensions = extensions.toArray(new GlobalConfigBeforeUpdateExtensionPoint[0]);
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
            extensions.clear();
            extensions.addAll(Arrays.asList(previousExtensions));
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
}
