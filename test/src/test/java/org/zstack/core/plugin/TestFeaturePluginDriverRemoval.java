package org.zstack.core.plugin;

import featureplugin.KeptStatics;
import org.apache.commons.io.FileUtils;
import org.junit.After;
import org.junit.Before;
import org.junit.ClassRule;
import org.junit.Test;
import org.zstack.abstraction.PluginDriver;
import org.zstack.abstraction.sns.EndpointDriver;
import org.zstack.abstraction.sns.PluginEndpointData;
import org.zstack.core.CoreGlobalProperty;
import org.zstack.header.errorcode.ErrorCode;
import org.zstack.header.plugin.sdk.LicenseCheckPoint;
import org.zstack.header.plugin.sdk.PluginDescriptor;

import javax.tools.JavaCompiler;
import javax.tools.ToolProvider;
import java.io.File;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.Collections;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.jar.JarEntry;
import java.util.jar.JarOutputStream;

import static org.junit.Assert.*;

public class TestFeaturePluginDriverRemoval {
    @ClassRule
    public static final KeptStatics STATICS = new KeptStatics(FeaturePlugins.class);

    private File tempDir;
    private File driverDir;
    private String previousDataDir;
    private ProbePluginManager manager;

    @Before
    public void setUp() throws Exception {
        previousDataDir = CoreGlobalProperty.DATA_DIR;
        tempDir = Files.createTempDirectory("feature-plugin-driver-test").toFile();
        CoreGlobalProperty.DATA_DIR = tempDir.getAbsolutePath();
        driverDir = new File(tempDir, "plugins");
        assertTrue(driverDir.mkdirs());
        manager = new ProbePluginManager();
        manager.setFileDirPath(driverDir.getAbsolutePath());
        manager.registerLegacy();
    }

    @After
    public void tearDown() {
        if (manager != null) {
            manager.stop();
        }
        CoreGlobalProperty.DATA_DIR = previousDataDir;
        FileUtils.deleteQuietly(tempDir);
    }

    @Test
    public void licensedJarIsCheckedBeforeClassLoadingAndCanReturnAfterRenewal() throws Exception {
        File jar = new File(driverDir, "licensed.jar");
        writeDriverJar(jar, "ProbeDriverV1", "1.0.0", false);
        writeFeaturePluginRecord("feature-probe", jar);
        FileUtils.writeStringToFile(new File(FeaturePlugins.recordDir(), "feature-probe.yaml"),
                "license:\n  addon: vtpm\n", StandardCharsets.UTF_8, true);
        AtomicBoolean allowed = new AtomicBoolean();
        java.lang.reflect.Field field = PluginManagerImpl.class.getDeclaredField("coordinator");
        field.setAccessible(true);
        field.set(manager, new FeaturePluginCoordinator() {
            @Override
            ErrorCode licenseError(PluginDescriptor descriptor, LicenseCheckPoint point) {
                assertEquals("vtpm", descriptor.getLicenseAddon());
                return allowed.get() ? null : new ErrorCode("test", "unlicensed");
            }
        });
        int originalRows = manager.persistedRows.get();
        manager.scan(driverDir);
        assertNull(manager.optionalDriver("feature-plugin-probe-driver"));
        assertEquals(originalRows, manager.persistedRows.get());
        allowed.set(true);
        manager.scan(driverDir);
        PluginDriver current = manager.driver("feature-plugin-probe-driver");
        assertNotNull(current);
        allowed.set(false);
        manager.scan(driverDir);
        assertNull(manager.optionalDriver("feature-plugin-probe-driver"));
        assertFalse(manager.hasPluginClassLoader(current.getClass().getClassLoader()));
        assertTrue(jar.exists());
        assertNotNull(manager.driver("legacy-sms-driver"));
        allowed.set(true);
        manager.scan(driverDir);
        assertNotNull(manager.driver("feature-plugin-probe-driver"));
    }

    @Test
    public void successfulEmptyDirectoryScanUnregistersOnlyItsCurrentDriversWithoutDeletingSharedRows() throws Exception {
        File probeJar = new File(driverDir, "probe.jar");
        writeDriverJar(probeJar, "ProbeDriverV1", "1.0.0", false);
        writeFeaturePluginRecord("feature-probe", probeJar);
        manager.scan(driverDir);
        PluginDriver probe = manager.driver("feature-plugin-probe-driver");
        assertEquals("1.0.0", probe.version());
        assertNotNull(manager.driver("legacy-sms-driver"));
        int persistedRows = manager.persistedRows.get();

        assertTrue(probeJar.delete());
        removeFeaturePluginRecord("feature-probe");
        manager.scan(driverDir);

        assertNull(manager.optionalDriver("feature-plugin-probe-driver"));
        assertNotNull(manager.driver("legacy-sms-driver"));
        assertEquals(persistedRows, manager.persistedRows.get());
        assertEquals(1, manager.driverList().size());
        assertFalse(manager.hasPluginClassLoader(probe.getClass().getClassLoader()));
    }

    @Test
    public void failedScanAndMissingDirectoryNeverUnloadPreviouslyLoadedDrivers() throws Exception {
        File probeJar = new File(driverDir, "probe.jar");
        writeDriverJar(probeJar, "ProbeDriverV1", "1.0.0", false);
        writeFeaturePluginRecord("feature-probe", probeJar);
        manager.scan(driverDir);
        PluginDriver probe = manager.driver("feature-plugin-probe-driver");
        assertTrue(probeJar.delete());
        writeDriverJar(new File(driverDir, "invalid.jar"), "InvalidProbeDriver", "1.0.0", true);

        try {
            manager.scan(driverDir);
            fail("invalid driver registration must report a failed scan");
        } catch (RuntimeException expected) {
            assertSame(probe, manager.driver("feature-plugin-probe-driver"));
        }
        File missing = new File(tempDir, "missing-plugin-driver-directory");
        try {
            manager.scan(missing);
            fail("a missing driver directory must not be interpreted as an empty one");
        } catch (RuntimeException expected) {
            assertSame(probe, manager.driver("feature-plugin-probe-driver"));
        }
        assertNotNull(manager.driver("legacy-sms-driver"));
    }

    @Test
    public void aNewJarOwnerWithTheSameUuidIsNotRemovedWithTheOldJar() throws Exception {
        File oldJar = new File(driverDir, "old.jar");
        writeDriverJar(oldJar, "ProbeDriverV1", "1.0.0", false);
        writeFeaturePluginRecord("feature-probe", oldJar);
        manager.scan(driverDir);
        PluginDriver old = manager.driver("feature-plugin-probe-driver");
        assertEquals("1.0.0", old.version());

        assertTrue(oldJar.delete());
        removeFeaturePluginRecord("feature-probe");
        File newJar = new File(driverDir, "new.jar");
        writeDriverJar(newJar, "ProbeDriverV2", "2.0.0", false);
        writeFeaturePluginRecord("feature-probe", newJar);
        manager.scan(driverDir);

        PluginDriver replacement = manager.driver("feature-plugin-probe-driver");
        assertNotSame(old, replacement);
        assertEquals("2.0.0", replacement.version());
        assertFalse(manager.hasPluginClassLoader(old.getClass().getClassLoader()));
        assertNotNull(manager.driver("legacy-sms-driver"));
    }

    @Test
    public void featureJarStillPresentAfterRecordRemovalKeepsItsOwnershipUntilTheJarDisappears() throws Exception {
        File probeJar = new File(driverDir, "probe.jar");
        writeDriverJar(probeJar, "ProbeDriverV1", "1.0.0", false);
        writeFeaturePluginRecord("feature-probe", probeJar);
        manager.scan(driverDir);
        PluginDriver probe = manager.driver("feature-plugin-probe-driver");

        removeFeaturePluginRecord("feature-probe");
        manager.scan(driverDir);
        PluginDriver refreshed = manager.driver("feature-plugin-probe-driver");
        assertNotSame(probe, refreshed);
        assertTrue(manager.hasPluginClassLoader(refreshed.getClass().getClassLoader()));

        assertTrue(probeJar.delete());
        manager.scan(driverDir);
        assertNull(manager.optionalDriver("feature-plugin-probe-driver"));
        assertFalse(manager.hasPluginClassLoader(refreshed.getClass().getClassLoader()));
    }

    @Test
    public void sharedDirectoryJarWithoutFeaturePluginRecordIsNeverAutomaticallyUnregistered() throws Exception {
        File legacyJar = new File(driverDir, "manual-legacy.jar");
        writeDriverJar(legacyJar, "LegacyJarDriver", "1.0.0", false);
        manager.scan(driverDir);
        PluginDriver legacyJarDriver = manager.driver("feature-plugin-probe-driver");

        assertTrue(legacyJar.delete());
        manager.scan(driverDir);

        assertSame(legacyJarDriver, manager.driver("feature-plugin-probe-driver"));
        assertTrue(manager.hasPluginClassLoader(legacyJarDriver.getClass().getClassLoader()));
        assertNotNull(manager.driver("legacy-sms-driver"));
    }

    @Test
    public void aNodeWhoseDriverFolderCannotBeReadStartsWithoutDrivers() throws Exception {
        File file = new File(tempDir, "a-file");
        assertTrue(file.createNewFile());
        manager.setFileDirPath(new File(file, "plugins").getAbsolutePath());

        assertTrue(start());

        assertNotNull(manager.driver("legacy-sms-driver"));
    }

    @Test
    public void aBrokenDriverOfAFeaturePluginDoesNotKeepTheNodeFromStarting() throws Exception {
        File broken = new File(driverDir, "broken.jar");
        writeDriverJar(broken, "InvalidProbeDriver", "1.0.0", true);
        writeFeaturePluginRecord("feature-probe", broken);
        writeDriverJar(new File(driverDir, "manual.jar"), "ProbeDriverV1", "1.0.0", false);

        assertTrue(start());
        assertNotNull(manager.driver("feature-plugin-probe-driver"));

        // a refresh reports it, and so does the start for a driver somebody put there by hand
        assertThrows(RuntimeException.class, () -> manager.scan(driverDir));
        removeFeaturePluginRecord("feature-probe");
        assertThrows(RuntimeException.class, this::start);
    }

    @Test
    public void aNodeThatCannotReadWhoOwnsTheDriversStartsWithoutLoadingThem() throws Exception {
        File jar = new File(driverDir, "probe.jar");
        writeDriverJar(jar, "ProbeDriverV1", "1.0.0", false);
        assertTrue(new File(FeaturePlugins.recordDir(), "feature-probe.files").mkdirs());

        assertTrue(start());
        assertNull(manager.optionalDriver("feature-plugin-probe-driver"));
        assertThrows(RuntimeException.class, () -> manager.scan(driverDir));
    }

    // a platform started for the tests loads no drivers
    private boolean start() {
        boolean unitTest = CoreGlobalProperty.UNIT_TEST_ON;
        CoreGlobalProperty.UNIT_TEST_ON = false;
        try {
            return manager.start();
        } finally {
            CoreGlobalProperty.UNIT_TEST_ON = unitTest;
        }
    }

    private void writeFeaturePluginRecord(String pluginId, File driverJar) throws Exception {
        File recordDir = FeaturePlugins.recordDir();
        assertTrue(recordDir.isDirectory() || recordDir.mkdirs());
        String descriptor = "id: " + pluginId + "\nversion: 1.0.0\nactivation: H\n";
        Files.write(new File(recordDir, pluginId + ".yaml").toPath(), descriptor.getBytes(StandardCharsets.UTF_8));
        Files.write(new File(recordDir, pluginId + ".files").toPath(),
                driverJar.getCanonicalPath().getBytes(StandardCharsets.UTF_8));
    }

    private void removeFeaturePluginRecord(String pluginId) {
        File recordDir = FeaturePlugins.recordDir();
        FileUtils.deleteQuietly(new File(recordDir, pluginId + ".yaml"));
        FileUtils.deleteQuietly(new File(recordDir, pluginId + ".files"));
    }

    private void writeDriverJar(File jar, String simpleName, String version, boolean privateConstructor) throws Exception {
        String packageName = "org.zstack.core.plugin.generated";
        String className = packageName + "." + simpleName;
        File buildDir = Files.createTempDirectory(tempDir.toPath(), "driver-jar-").toFile();
        File sourceDir = new File(buildDir, "src/" + packageName.replace('.', '/'));
        File classesDir = new File(buildDir, "classes");
        assertTrue(sourceDir.mkdirs());
        assertTrue(classesDir.mkdirs());
        File source = new File(sourceDir, simpleName + ".java");
        String constructor = privateConstructor ? "private " + simpleName + "() {}" : "public " + simpleName + "() {}";
        String code = "package " + packageName + ";\n"
                + "import java.util.Collections; import java.util.Map;\n"
                + "import org.zstack.abstraction.sns.EndpointDriver;\n"
                + "import org.zstack.abstraction.sns.PluginEndpointData;\n"
                + "public class " + simpleName + " implements EndpointDriver {\n"
                + constructor + "\n"
                + "public boolean send(PluginEndpointData data) { return true; }\n"
                + "public String type() { return \"probe-sms\"; }\n"
                + "public String name() { return \"feature plugin probe\"; }\n"
                + "public String uuid() { return \"feature-plugin-probe-driver\"; }\n"
                + "public String version() { return \"" + version + "\"; }\n"
                + "public Map<String, Boolean> features() { return Collections.emptyMap(); }\n"
                + "public String description() { return \"isolated\"; }\n"
                + "public String vendor() { return \"test\"; }\n"
                + "public String url() { return \"https://invalid.local\"; }\n"
                + "public String license() { return \"test\"; }\n"
                + "}\n";
        Files.write(source.toPath(), code.getBytes(StandardCharsets.UTF_8));
        JavaCompiler compiler = ToolProvider.getSystemJavaCompiler();
        assertNotNull("JDK compiler is required for the isolated JAR probe", compiler);
        int result = compiler.run(null, null, null, "-classpath", System.getProperty("java.class.path"),
                "-d", classesDir.getAbsolutePath(), source.getAbsolutePath());
        assertEquals("probe driver compilation", 0, result);
        File classFile = new File(classesDir, className.replace('.', '/') + ".class");
        String entryName = className.replace('.', '/') + ".class";
        try (InputStream input = Files.newInputStream(classFile.toPath());
             JarOutputStream output = new JarOutputStream(new FileOutputStream(jar))) {
            output.putNextEntry(new JarEntry(entryName));
            byte[] buffer = new byte[4096];
            int count;
            while ((count = input.read(buffer)) != -1) {
                output.write(buffer, 0, count);
            }
            output.closeEntry();
        }
    }

    private static class ProbePluginManager extends PluginManagerImpl {
        private final AtomicInteger persistedRows = new AtomicInteger();

        @Override
        protected void persistPluginDriver(PluginDriver driver) {
            persistedRows.incrementAndGet();
        }

        void scan(File dir) {
            scanAndLoadPlugins(dir.getAbsolutePath());
        }

        void registerLegacy() {
            registerPluginAsSingleton(LegacyDriver.class, EndpointDriver.class);
        }

        PluginDriver driver(String uuid) {
            return getPlugin(uuid);
        }

        PluginDriver optionalDriver(String uuid) {
            try {
                return getPlugin(uuid);
            } catch (RuntimeException ignored) {
                return null;
            }
        }

        java.util.List<EndpointDriver> driverList() {
            return getPluginList(EndpointDriver.class);
        }

        boolean hasPluginClassLoader(ClassLoader classLoader) {
            try {
                java.lang.reflect.Field field = PluginManagerImpl.class.getDeclaredField("pluginClassLoaders");
                field.setAccessible(true);
                Map<?, ?> loaders = (Map<?, ?>) field.get(this);
                return loaders.containsValue(classLoader);
            } catch (ReflectiveOperationException e) {
                throw new AssertionError(e);
            }
        }
    }

    public static class LegacyDriver implements EndpointDriver {
        public boolean send(PluginEndpointData message) { return true; }
        public String type() { return "legacy-sms"; }
        public String name() { return "Legacy SMS driver"; }
        public String uuid() { return "legacy-sms-driver"; }
        public String version() { return "1.0.0"; }
        public Map<String, Boolean> features() { return Collections.emptyMap(); }
        public String description() { return "legacy"; }
        public String vendor() { return "test"; }
        public String url() { return "https://invalid.local"; }
        public String license() { return "test"; }
    }
}
