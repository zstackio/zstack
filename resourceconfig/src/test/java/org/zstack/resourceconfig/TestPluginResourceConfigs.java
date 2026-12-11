package org.zstack.resourceconfig;

import org.junit.Before;
import org.junit.Test;
import org.zstack.core.config.GlobalConfig;
import org.zstack.core.config.GlobalConfigFacadeImpl;
import org.zstack.core.plugin.LoadedFeaturePlugin;
import org.zstack.header.exception.CloudRuntimeException;
import org.zstack.header.vm.VmInstanceVO;
import org.zstack.header.volume.VolumeVO;

import java.lang.reflect.Field;
import java.net.URL;
import java.net.URLClassLoader;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertSame;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

/**
 * ResourceConfigFacadeImpl built without Spring, binding the resource configs of plugins as the loader has it do.
 * Its resource configs record what installs and takes back their event callbacks (init() and uninstall()): real ones
 * need the platform, whose start this test does not run.
 */
public class TestPluginResourceConfigs {
    static class TpmConfigs {
        @BindResourceConfig({VmInstanceVO.class})
        static GlobalConfig FLAG = new GlobalConfig("tpm", "flag");
    }

    static class OtherConfigs {
        @BindResourceConfig({VolumeVO.class})
        static GlobalConfig LEVEL = new GlobalConfig("other", "level");
    }

    // public: a plugin's class, defined by another loader, reads it
    public static class PlatformConfigs {
        @BindResourceConfig({VmInstanceVO.class})
        public static GlobalConfig SHARED = new GlobalConfig("vm", "shared");

        @BindResourceConfig({VmInstanceVO.class})
        static GlobalConfig FLAG = new GlobalConfig("tpm", "flag");
    }

    // a plugin's field on a config it does not declare
    static class BorrowingConfigs {
        @BindResourceConfig({VmInstanceVO.class})
        static GlobalConfig SHARED = PlatformConfigs.SHARED;
    }

    // the order in which resource configs installed (+) and took back (-) their callbacks
    private final List<String> callbacks = new ArrayList<>();

    private class Recording extends ResourceConfig {
        @Override
        void init() {
            callbacks.add("+" + globalConfig.getIdentity());
        }

        @Override
        void uninstall() {
            callbacks.add("-" + globalConfig.getIdentity());
        }
    }

    private final ResourceConfigFacadeImpl facade = new ResourceConfigFacadeImpl() {
        @Override
        protected void buildResourceConfig(Field field) throws Exception {
            Recording rc = new Recording();
            rc.globalConfig = (GlobalConfig) field.get(null);
            resourceConfigs.putIfAbsent(rc.globalConfig.getIdentity(), rc);
        }
    };

    // the configs each plugin declares, as GlobalConfigFacadeImpl records them when it loads the plugin's configs
    @Before
    public void setUp() throws Exception {
        GlobalConfigFacadeImpl gcf = new GlobalConfigFacadeImpl();
        Field f = GlobalConfigFacadeImpl.class.getDeclaredField("pluginConfigs");
        f.setAccessible(true);
        Map<String, Set<String>> declared = (Map<String, Set<String>>) f.get(gcf);
        declared.put("tpm", Collections.singleton("tpm.flag"));
        declared.put("other", Collections.singleton("other.level"));
        // a second plugin declaring the same config, which the global config facade refuses before
        declared.put("again", Collections.singleton("other.level"));
        Field g = ResourceConfigFacadeImpl.class.getDeclaredField("gcf");
        g.setAccessible(true);
        g.set(facade, gcf);
    }

    // the platform's binding at start
    private ResourceConfig bindAtStart(String field) throws Exception {
        Field f = PlatformConfigs.class.getDeclaredField(field);
        facade.buildResourceConfig(f);
        ResourceConfig rc = facade.getResourceConfig(((GlobalConfig) f.get(null)).getIdentity());
        rc.init();
        callbacks.clear();
        return rc;
    }

    // the class defined again by a loader of its own, as a plugin's class is
    private static Class<?> loadApart(Class<?> c) throws Exception {
        URL where = c.getProtectionDomain().getCodeSource().getLocation();
        ClassLoader loader = new URLClassLoader(new URL[]{where}, c.getClassLoader()) {
            @Override
            protected Class<?> loadClass(String name, boolean resolve) throws ClassNotFoundException {
                if (!name.equals(c.getName())) {
                    return super.loadClass(name, resolve);
                }
                synchronized (getClassLoadingLock(name)) {
                    Class<?> loaded = findLoadedClass(name);
                    return loaded != null ? loaded : findClass(name);
                }
            }
        };
        return loader.loadClass(c.getName());
    }

    private static LoadedFeaturePlugin plugin(String id, Class<?> c) {
        return new LoadedFeaturePlugin(id, c.getClassLoader(), Collections.singletonList(c), Collections.emptyMap(),
                Collections.emptyList(), null);
    }

    private static GlobalConfig value(Class<?> c, String field) throws Exception {
        Field f = c.getDeclaredField(field);
        f.setAccessible(true);
        return (GlobalConfig) f.get(null);
    }

    @Test
    public void aPluginFieldIsBoundAndFound() throws Exception {
        Class<?> tpm = loadApart(TpmConfigs.class);
        assertNull(facade.getResourceConfig("tpm.flag"));

        facade.featurePluginLoaded(plugin("tpm", tpm));

        ResourceConfig rc = facade.getResourceConfig("tpm.flag");
        assertNotNull(rc);
        assertSame(value(tpm, "FLAG"), rc.globalConfig);
        assertEquals(Collections.singletonList("+tpm.flag"), callbacks);
    }

    @Test
    public void unbindTakesBackItsCallbacksAndOnlyItsConfigs() throws Exception {
        ResourceConfig platformConfig = bindAtStart("SHARED");
        Class<?> tpm = loadApart(TpmConfigs.class);
        Class<?> other = loadApart(OtherConfigs.class);
        facade.featurePluginLoaded(plugin("other", other));
        facade.featurePluginLoaded(plugin("tpm", tpm));
        callbacks.clear();

        facade.featurePluginUnloading(plugin("tpm", tpm));

        assertNull(facade.getResourceConfig("tpm.flag"));
        assertEquals(Collections.singletonList("-tpm.flag"), callbacks);
        assertFalse(facade.pluginLoaders.containsValue(tpm.getClassLoader()));
        assertSame(value(other, "LEVEL"), facade.getResourceConfig("other.level").globalConfig);
        assertSame(platformConfig, facade.getResourceConfig("vm.shared"));

        // a platform binding is no plugin's, whatever loader defined its class
        facade.unbind(PlatformConfigs.class.getClassLoader());
        assertSame(platformConfig, facade.getResourceConfig("vm.shared"));
        assertEquals(Collections.singletonList("-tpm.flag"), callbacks);

        facade.featurePluginUnloading(plugin("other", other));
        assertNull(facade.getResourceConfig("other.level"));
        assertTrue(facade.pluginLoaders.isEmpty());
        assertEquals(Collections.singleton("vm.shared"), facade.resourceConfigs.keySet());
    }

    @Test
    public void aSecondBindingOfAnIdentityFailsTheLoad() throws Exception {
        ResourceConfig platformConfig = bindAtStart("FLAG");
        Class<?> tpm = loadApart(TpmConfigs.class);
        try {
            facade.featurePluginLoaded(plugin("tpm", tpm));
            fail("bound twice");
        } catch (CloudRuntimeException e) {
            assertEquals("resource config tpm.flag of feature plugin tpm is bound already", e.getMessage());
        }
        assertSame(platformConfig, facade.getResourceConfig("tpm.flag"));
        assertTrue(callbacks.isEmpty());
        assertTrue(facade.pluginLoaders.isEmpty());

        Class<?> other = loadApart(OtherConfigs.class);
        facade.featurePluginLoaded(plugin("other", other));
        callbacks.clear();
        try {
            facade.featurePluginLoaded(plugin("again", loadApart(OtherConfigs.class)));
            fail("bound twice");
        } catch (CloudRuntimeException e) {
            assertEquals("resource config other.level of feature plugin again is bound already", e.getMessage());
        }
        assertSame(value(other, "LEVEL"), facade.getResourceConfig("other.level").globalConfig);
        assertTrue(callbacks.isEmpty());
    }

    @Test
    public void aPluginBindsOnlyTheConfigsItDeclares() throws Exception {
        try {
            facade.featurePluginLoaded(plugin("tpm", loadApart(BorrowingConfigs.class)));
            fail("bound a config the plugin does not declare");
        } catch (CloudRuntimeException e) {
            assertEquals("feature plugin tpm binds the global config[category:vm, name:shared] as a resource config,"
                    + " but does not declare it", e.getMessage());
        }
        try {
            facade.featurePluginLoaded(plugin("other", loadApart(TpmConfigs.class)));
            fail("bound a config of another plugin");
        } catch (CloudRuntimeException e) {
            assertEquals("feature plugin other binds the global config[category:tpm, name:flag] as a resource config,"
                    + " but does not declare it", e.getMessage());
        }
        assertNull(facade.getResourceConfig("vm.shared"));
        assertNull(facade.getResourceConfig("tpm.flag"));
        assertTrue(facade.resourceConfigs.isEmpty());
        assertTrue(facade.pluginLoaders.isEmpty());
        assertTrue(callbacks.isEmpty());
    }
}
