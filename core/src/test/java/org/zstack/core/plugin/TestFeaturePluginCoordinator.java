package org.zstack.core.plugin;

import org.apache.commons.io.FileUtils;
import org.junit.AfterClass;
import org.junit.Before;
import org.junit.BeforeClass;
import org.junit.Test;
import org.zstack.core.CoreGlobalProperty;
import org.zstack.core.componentloader.PluginRegistry;
import org.zstack.header.core.external.plugin.FeaturePluginInventory;
import org.zstack.header.exception.CloudRuntimeException;

import java.io.File;
import java.lang.reflect.Field;
import java.lang.reflect.Proxy;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.*;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

/**
 * FeaturePluginCoordinator.apply with the records in a folder of its own and a loader that only remembers what it
 * loaded.
 */
public class TestFeaturePluginCoordinator {
    private static final String SHA_OLD = repeat('a');
    private static final String SHA_NEW = repeat('b');
    private static File dataDir;
    private static String platformDataDir;

    private StubLoader loader;
    private FeaturePluginCoordinator coordinator;

    private static String repeat(char c) {
        char[] chars = new char[64];
        Arrays.fill(chars, c);
        return new String(chars);
    }

    static class StubLoader extends FeaturePluginLoader {
        final Map<String, File> loaded = new HashMap<>();
        // the package folder whose version cannot be registered; the loader goes back to the old one
        File refused;

        @Override
        public boolean isLoaded(String id) {
            return loaded.containsKey(id);
        }

        @Override
        public Set<String> loadedIds() {
            return new HashSet<>(loaded.keySet());
        }

        @Override
        public Map<String, ClassLoader> classLoaders() {
            return new HashMap<>();
        }

        @Override
        public LoadedFeaturePlugin load(String id, File dir) {
            loaded.put(id, dir);
            return null;
        }

        @Override
        public LoadedFeaturePlugin switchTo(String id, File dir) {
            if (dir.equals(refused)) {
                throw new CloudRuntimeException(String.format("feature plugin %s cannot be loaded: refused", id));
            }
            loaded.put(id, dir);
            return null;
        }

        @Override
        public void unload(String id) {
            loaded.remove(id);
        }
    }

    @BeforeClass
    public static void setUpClass() throws Exception {
        dataDir = Files.createTempDirectory("feature-plugin-test").toFile();
        platformDataDir = CoreGlobalProperty.DATA_DIR;
        CoreGlobalProperty.DATA_DIR = dataDir.getAbsolutePath();
    }

    @AfterClass
    public static void tearDownClass() {
        CoreGlobalProperty.DATA_DIR = platformDataDir;
        FileUtils.deleteQuietly(dataDir);
    }

    @Before
    public void setUp() throws Exception {
        loader = new StubLoader();
        coordinator = new FeaturePluginCoordinator();
        set("loader", loader);
        // no license checker
        set("pluginRgty", Proxy.newProxyInstance(getClass().getClassLoader(), new Class[]{PluginRegistry.class},
                (proxy, method, args) -> method.getReturnType() == List.class ? new ArrayList<>() : null));
    }

    private void set(String field, Object value) throws Exception {
        Field f = FeaturePluginCoordinator.class.getDeclaredField(field);
        f.setAccessible(true);
        f.set(coordinator, value);
    }

    private static void record(String id, String version, String sha256) throws Exception {
        File dir = FeaturePlugins.recordDir();
        FileUtils.writeStringToFile(new File(dir, id + ".yaml"), String.format("id: %s\nname: %s\nversion: %s\n"
                + "sha256: %s\nmn:\n  jars: []\n", id, id, version, sha256), StandardCharsets.UTF_8);
        // the records are read again when their folder changed
        dir.setLastModified(dir.lastModified() + 1000);
    }

    private static FeaturePluginInventory installed(String id) {
        return FeaturePlugins.installed().stream().filter(p -> p.getId().equals(id)).findFirst().get();
    }

    @Test
    public void aPluginBackOnItsOldVersionAfterARefusedUpgradeIsLoaded() throws Exception {
        record("p", "0.9.0", SHA_OLD);
        assertTrue(coordinator.apply().isEmpty());

        // the upgrade: the new version cannot be registered, the loader loads the old one again
        loader.refused = FeaturePlugins.pluginDir("p", SHA_NEW);
        record("p", "1.0.1", SHA_NEW);
        Map<String, String> failures = coordinator.apply();
        assertEquals("feature plugin p cannot be loaded: refused", failures.get("p"));
        assertEquals(FeaturePluginInventory.STATUS_FAILED, installed("p").getStatus());
        assertEquals(FeaturePlugins.pluginDir("p", SHA_OLD), loader.loaded.get("p"));

        // the undo installs the old version again
        record("p", "0.9.0", SHA_OLD);
        assertTrue(coordinator.apply().isEmpty());
        FeaturePluginInventory inv = installed("p");
        assertEquals("0.9.0", inv.getVersion());
        assertEquals(FeaturePluginInventory.STATUS_LOADED, inv.getStatus());
        assertNull(inv.getError());
    }
}
