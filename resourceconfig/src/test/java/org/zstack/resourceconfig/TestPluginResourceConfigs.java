package org.zstack.resourceconfig;

import org.junit.Before;
import org.junit.Test;
import org.zstack.core.config.GlobalConfig;
import org.zstack.core.config.GlobalConfigFacadeImpl;
import org.zstack.core.plugin.LoadedFeaturePlugin;
import org.zstack.header.exception.CloudRuntimeException;
import org.zstack.header.identity.AccountConstant;
import org.zstack.header.identity.SessionInventory;
import org.zstack.header.message.APIMessage;
import org.zstack.header.vm.VmInstanceVO;
import org.zstack.header.volume.VolumeVO;

import java.lang.reflect.Field;
import java.net.URL;
import java.net.URLClassLoader;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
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

    static class TwoConfigs {
        @BindResourceConfig({VmInstanceVO.class})
        static GlobalConfig FIRST = new GlobalConfig("two", "first");

        @BindResourceConfig({VmInstanceVO.class})
        static GlobalConfig SECOND = new GlobalConfig("two", "second");
    }

    // the order in which resource configs installed (+) and took back (-) their callbacks
    private final List<String> callbacks = new ArrayList<>();
    // the identities whose config the facade showed while it was being initialized
    private final List<String> visibleAtInit = new ArrayList<>();
    // the identity whose init() fails after it installed its callbacks, as a failing real init() can
    private String failingInit;

    private class Recording extends ResourceConfig {
        @Override
        void init() {
            callbacks.add("+" + globalConfig.getIdentity());
            if (facade.getResourceConfig(globalConfig.getIdentity()) == this) {
                visibleAtInit.add(globalConfig.getIdentity());
            }
            if (globalConfig.getIdentity().equals(failingInit)) {
                throw new IllegalStateException("init failed");
            }
        }

        @Override
        void uninstall() {
            callbacks.add("-" + globalConfig.getIdentity());
        }
    }

    private final ResourceConfigFacadeImpl facade = new ResourceConfigFacadeImpl() {
        @Override
        ResourceConfig newResourceConfig(Field field) throws Exception {
            Recording rc = new Recording();
            rc.globalConfig = (GlobalConfig) field.get(null);
            return rc;
        }
    };

    // no database here: an unload keeps no row known as a config without a definition
    private final GlobalConfigFacadeImpl gcf = new GlobalConfigFacadeImpl() {
        @Override
        protected List<GlobalConfig> rowConfigs(Set<String> categories) {
            return Collections.emptyList();
        }
    };

    // the configs each plugin declares, as GlobalConfigFacadeImpl records them when it loads the plugin's configs
    @Before
    public void setUp() throws Exception {
        Field f = GlobalConfigFacadeImpl.class.getDeclaredField("pluginConfigs");
        f.setAccessible(true);
        Map<String, Set<String>> declared = (Map<String, Set<String>>) f.get(gcf);
        declared.put("tpm", Collections.singleton("tpm.flag"));
        declared.put("other", Collections.singleton("other.level"));
        // a second plugin declaring the same config, which the global config facade refuses before
        declared.put("again", Collections.singleton("other.level"));
        declared.put("two", new HashSet<>(Arrays.asList("two.first", "two.second")));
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

    @Test
    public void aPluginConfigIsWiredBeforeItShows() throws Exception {
        facade.featurePluginLoaded(plugin("tpm", loadApart(TpmConfigs.class)));
        assertEquals(Collections.singletonList("+tpm.flag"), callbacks);
        assertTrue(visibleAtInit.isEmpty());
        assertNotNull(facade.getResourceConfig("tpm.flag"));
    }

    @Test
    public void aFailedLoadLeavesTheFacadeAsBefore() throws Exception {
        bindAtStart("SHARED");
        bindAtStart("FLAG");
        Map<String, ResourceConfig> before = new HashMap<>(facade.resourceConfigs);

        // refused while checking (bound already, not declared), and failing after one config was bound
        List<LoadedFeaturePlugin> failing = Arrays.asList(plugin("tpm", loadApart(TpmConfigs.class)),
                plugin("other", loadApart(TpmConfigs.class)), plugin("two", loadApart(TwoConfigs.class)));
        failingInit = "two.second";
        for (int attempt = 0; attempt < 2; attempt++) {
            for (LoadedFeaturePlugin p : failing) {
                try {
                    facade.featurePluginLoaded(p);
                    fail("loaded " + p.getId());
                } catch (CloudRuntimeException e) {
                    // the loader undoes the load
                    facade.featurePluginUnloading(p);
                }
                assertEquals(before, facade.resourceConfigs);
                assertTrue(facade.pluginLoaders.isEmpty());
            }
        }
        // every callback installed was taken back, the one of the config whose init failed at once
        List<String> once = Arrays.asList("+two.first", "+two.second", "-two.second", "-two.first");
        List<String> twice = new ArrayList<>(once);
        twice.addAll(once);
        assertEquals(twice, callbacks);
    }

    // the API check of the resource config APIs, its facades set as Spring would
    private ResourceConfigApiInterceptor interceptor() throws Exception {
        gcf.getAllConfig().put("tpm.flag", value(TpmConfigs.class, "FLAG"));
        gcf.getAllConfig().put("vm.shared", PlatformConfigs.SHARED);
        ResourceConfigApiInterceptor interceptor = new ResourceConfigApiInterceptor();
        Field g = ResourceConfigApiInterceptor.class.getDeclaredField("gcf");
        g.setAccessible(true);
        g.set(interceptor, gcf);
        return interceptor;
    }

    private static <T extends APIMessage> T by(String accountUuid, T msg) {
        SessionInventory session = new SessionInventory();
        session.setAccountUuid(accountUuid);
        session.setUserUuid(accountUuid);
        msg.setSession(session);
        return msg;
    }

    private static APIUpdateResourceConfigMsg update(String category, String name) {
        APIUpdateResourceConfigMsg msg = new APIUpdateResourceConfigMsg();
        msg.setCategory(category);
        msg.setName(name);
        msg.setResourceUuid("vm");
        msg.setValue("true");
        return msg;
    }

    private static APIDeleteResourceConfigMsg delete(String category, String name) {
        APIDeleteResourceConfigMsg msg = new APIDeleteResourceConfigMsg();
        msg.setCategory(category);
        msg.setName(name);
        msg.setResourceUuid("vm");
        return msg;
    }

    // a batch of category.name items
    private static APIUpdateResourceConfigsMsg updates(String... identities) {
        List<APIUpdateResourceConfigsMsg.ResourceConfigAO> items = new ArrayList<>();
        for (String identity : identities) {
            APIUpdateResourceConfigsMsg.ResourceConfigAO ao = new APIUpdateResourceConfigsMsg.ResourceConfigAO();
            ao.setCategory(identity.split("\\.")[0]);
            ao.setName(identity.split("\\.")[1]);
            ao.setValue("true");
            items.add(ao);
        }
        APIUpdateResourceConfigsMsg msg = new APIUpdateResourceConfigsMsg();
        msg.setResourceUuid("vm");
        msg.setResourceConfigs(items);
        return msg;
    }

    private static final String ADMIN = AccountConstant.INITIAL_SYSTEM_ADMIN_UUID;
    private static final String TENANT = "1f2e3d4c5b6a49788796a5b4c3d2e1f0";

    // its lookup takes off the list what it has found, as the real one does
    private static class Found extends ResourceConfig {
        @Override
        protected Map<String, String> getResourceConfigValues(List<String> resourceUuids) {
            Map<String, String> values = new HashMap<>();
            resourceUuids.forEach(uuid -> values.put(uuid, "on"));
            resourceUuids.clear();
            return values;
        }
    }

    @Test
    public void aReadForManyResourcesLeavesTheCallersListAsItWas() {
        ResourceConfig config = new Found();
        List<String> listeners = new ArrayList<>(Arrays.asList("l1", "l2"));
        assertEquals(2, config.getResourceConfigValues(listeners, String.class).size());
        // a plugin reads its next setting for the same resources
        assertEquals(2, config.getResourceConfigValues(listeners, String.class).size());
        assertEquals(Arrays.asList("l1", "l2"), listeners);
    }

    @Test
    public void onlyTheAdminWritesAPluginSetting() throws Exception {
        ResourceConfigApiInterceptor check = interceptor();
        GlobalConfig flag = value(TpmConfigs.class, "FLAG");

        assertNull(check.pluginConfigRefused(by(ADMIN, update("tpm", "flag"))));
        assertNull(check.pluginConfigRefused(by(ADMIN, delete("tpm", "flag"))));
        assertNull(check.pluginConfigRefused(by(ADMIN, updates("tpm.flag", "vm.shared"))));

        assertSame(flag, check.pluginConfigRefused(by(TENANT, update("tpm", "flag"))));
        assertSame(flag, check.pluginConfigRefused(by(TENANT, delete("tpm", "flag"))));
        assertSame(flag, check.pluginConfigRefused(by(TENANT, updates("tpm.flag"))));
        // a batch with a plugin's setting is refused as a whole, wherever the setting stands in it
        assertSame(flag, check.pluginConfigRefused(by(TENANT, updates("vm.shared", "tpm.flag"))));
    }

    @Test
    public void readsAndPlatformSettingsKeepTheirRules() throws Exception {
        ResourceConfigApiInterceptor check = interceptor();

        APIGetResourceConfigMsg get = new APIGetResourceConfigMsg();
        get.setCategory("tpm");
        get.setName("flag");
        get.setResourceUuid("vm");
        assertNull(check.pluginConfigRefused(by(TENANT, get)));
        APIGetResourceConfigsMsg gets = new APIGetResourceConfigsMsg();
        gets.setCategory("tpm");
        gets.setNames(Collections.singletonList("flag"));
        gets.setResourceUuid("vm");
        assertNull(check.pluginConfigRefused(by(TENANT, gets)));

        assertNull(check.pluginConfigRefused(by(TENANT, update("vm", "shared"))));
        assertNull(check.pluginConfigRefused(by(TENANT, delete("vm", "shared"))));
        assertNull(check.pluginConfigRefused(by(TENANT, updates("vm.shared"))));
        assertNull(check.pluginConfigRefused(by(ADMIN, update("vm", "shared"))));
        // once the plugin is unloaded its identity is an unknown one, which the existing checks refuse
        gcf.removePluginConfigs("tpm");
        assertNull(check.pluginConfigRefused(by(TENANT, update("tpm", "flag"))));
    }
}
