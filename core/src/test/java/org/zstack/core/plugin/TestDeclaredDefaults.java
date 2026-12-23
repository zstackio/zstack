package org.zstack.core.plugin;

import org.apache.commons.io.FileUtils;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;
import org.zstack.core.CoreGlobalProperty;
import org.zstack.core.cloudbus.CloudBus;
import org.zstack.core.componentloader.PluginRegistryImpl;
import org.zstack.core.config.GlobalConfig;
import org.zstack.core.config.GlobalConfigFacadeImpl;
import org.zstack.core.thread.ThreadFacadeImpl;
import org.zstack.core.thread.SyncTaskStatistic;
import org.zstack.header.core.external.plugin.FeaturePluginInventory;

import java.io.File;
import java.lang.reflect.Field;
import java.lang.reflect.Proxy;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.Map;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

/**
 * The other defaults of packages laid out in a folder, with the real loader and coordinator: what a setting gives a
 * component that starts before the packages load, what the load changes and what its listeners hear.
 */
public class TestDeclaredDefaults {
    private static final String RETENTION = "prometheus.storage.local.retention";
    private final List<String> told = new ArrayList<>();
    private final GlobalConfigFacadeImpl gcf = new GlobalConfigFacadeImpl();
    private DeclaredDefaults defaults;
    private FeaturePluginCoordinator coordinator;
    private GlobalConfig retention;
    private GlobalConfig interval;
    private File dataDir;
    private String platformDataDir;

    private static void set(Object o, String field, Object value) throws Exception {
        Class<?> c = o.getClass();
        while (Arrays.stream(c.getDeclaredFields()).noneMatch(f -> f.getName().equals(field))) {
            c = c.getSuperclass();
        }
        Field f = c.getDeclaredField(field);
        f.setAccessible(true);
        f.set(o, value);
    }

    private GlobalConfig setting(String category, String name, String defaultValue, String value) {
        org.zstack.core.config.schema.GlobalConfig.Config c = new org.zstack.core.config.schema.GlobalConfig.Config();
        c.setCategory(category);
        c.setName(name);
        c.setType(Long.class.getName());
        c.setDefaultValue(defaultValue);
        c.setValue(value);
        GlobalConfig config = GlobalConfig.valueOf(c);
        config.installValidateExtension((of, n, old, now) -> Long.parseLong(now));
        config.installUpdateExtension((old, now) -> told.add(name + " " + old.value() + " -> " + now.value()));
        gcf.getAllConfig().put(config.getIdentity(), config);
        return config;
    }

    @Before
    public void setUp() throws Exception {
        dataDir = Files.createTempDirectory("declared-defaults-test").toFile();
        platformDataDir = CoreGlobalProperty.DATA_DIR;
        CoreGlobalProperty.DATA_DIR = dataDir.getAbsolutePath();
        assertTrue(FeaturePlugins.recordDir().mkdirs());
        FeaturePlugins.refresh();

        retention = setting("prometheus", "storage.local.retention", "6", "6");
        interval = setting("host", "ping.interval", "60", "60");
        defaults = new DeclaredDefaults();
        set(defaults, "gcf", gcf);
        PluginRegistryImpl registry = new PluginRegistryImpl() {
            @Override
            @SuppressWarnings("unchecked")
            public <T> List<T> getExtensionList(Class<T> clazz) {
                return clazz == FeaturePluginRuntimeExtensionPoint.class
                        ? (List<T>) Collections.singletonList(defaults) : Collections.emptyList();
            }
        };
        FeaturePluginLoader loader = new FeaturePluginLoader();
        set(loader, "pluginRgty", registry);
        set(loader, "bus", Proxy.newProxyInstance(getClass().getClassLoader(), new Class[]{CloudBus.class}, (p, m, a) -> null));
        set(loader, "thdf", new ThreadFacadeImpl() {
            @Override
            public Map<String, SyncTaskStatistic> getSyncTaskStatistics() {
                return Collections.emptyMap();
            }

            @Override
            public int cancelTasksOf(ClassLoader cl) {
                return 0;
            }
        });
        coordinator = new FeaturePluginCoordinator();
        set(coordinator, "loader", loader);
        set(coordinator, "pluginRgty", registry);
        set(coordinator, "declaredDefaults", defaults);
    }

    @After
    public void tearDown() {
        CoreGlobalProperty.DATA_DIR = platformDataDir;
        FeaturePlugins.refresh();
        FileUtils.deleteQuietly(dataDir);
    }

    private static String entry(String setting, String value) {
        return String.format("<entry key=\"%s\" value=\"%s\"/>", setting, value);
    }

    private static String group(String... entries) {
        return "<bean class=\"org.zstack.header.plugin.contract.DeclaredDefault\"><constructor-arg><map>"
                + String.join("", entries) + "</map></constructor-arg></bean>";
    }

    // a package as zstack-ctl lays it out, and its record
    private void install(String id, char sha, String contract, String record, String... beans) throws Exception {
        String sha256 = String.join("", Collections.nCopies(64, String.valueOf(sha)));
        File dir = FeaturePlugins.pluginDir(id, sha256);
        FileUtils.writeStringToFile(new File(dir, "plugin.yaml"), String.format("id: %s\nrequires:\n  contract: \"%s\"\nmn:\n"
                + "  jars: []\n", id, contract), StandardCharsets.UTF_8);
        FileUtils.writeStringToFile(new File(dir, "classes/pluginSpringConfigXml/" + id + ".xml"),
                "<beans xmlns=\"http://www.springframework.org/schema/beans\" xmlns:xsi=\"http://www.w3.org/2001/XMLSchema-instance\""
                + " xsi:schemaLocation=\"http://www.springframework.org/schema/beans"
                + " http://www.springframework.org/schema/beans/spring-beans.xsd\">" + String.join("", beans) + "</beans>",
                StandardCharsets.UTF_8);
        FileUtils.writeStringToFile(new File(FeaturePlugins.recordDir(), id + ".yaml"), String.format("id: %s\nname: %s\n"
                + "version: 1.0.0\nsha256: %s\n%s", id, id, sha256, record), StandardCharsets.UTF_8);
        FeaturePlugins.refresh();
    }

    private void install(String id, String... beans) throws Exception {
        install(id, 'a', ">=1.8", "mn:\n  jars: []\n", beans);
    }

    private void assertTold(String... expected) {
        assertEquals(Arrays.asList(expected), told);
        told.clear();
    }

    @Test
    public void aComponentThatStartsBeforeThePackagesLoadReadsTheirValue() throws Exception {
        install("keep-longer", group(entry(RETENTION, "12")));
        defaults.readInstalled();
        // what PrometheusFactory.start() passes to Prometheus, which deletes everything older
        assertEquals(Long.valueOf(12), retention.value(Long.class));

        assertTrue(coordinator.apply().isEmpty());
        assertEquals("12", retention.value());
        assertTold();
        assertEquals("[{category=prometheus, name=storage.local.retention, value=12, inEffect=true}]",
                String.valueOf(defaults.rows("keep-longer")));
        assertNull(defaults.rows("other"));
    }

    @Test
    public void aValueThePlatformDoesNotUseIsNotInEffect() throws Exception {
        // as a setting that needs the enterprise licence reads itself without one
        GlobalConfig licensed = new GlobalConfig("host", "licensed.interval") {
            @Override
            public String value() {
                return getDefaultValue();
            }
        };
        set(licensed, "defaultValue", "60");
        set(licensed, "value", "60");
        gcf.getAllConfig().put(licensed.getIdentity(), licensed);
        install("keep-longer", group(entry(RETENTION, "12"), entry("host.licensed.interval", "30")));
        assertTrue(coordinator.apply().isEmpty());
        assertEquals("[{category=prometheus, name=storage.local.retention, value=12, inEffect=true},"
                + " {category=host, name=licensed.interval, value=30, inEffect=false}]",
                String.valueOf(defaults.rows("keep-longer")));

        // an administrator who stores the very value of the plugin has a value of their own
        set(retention, "value", "12");
        assertEquals("[{category=prometheus, name=storage.local.retention, value=12, inEffect=false},"
                + " {category=host, name=licensed.interval, value=30, inEffect=false}]",
                String.valueOf(defaults.rows("keep-longer")));
    }

    @Test
    public void aPackageThatDoesNotLoadGivesItsSettingBackOnce() throws Exception {
        String broken = "<bean class=\"org.zstack.plugin.gone.Missing\"/>";
        install("keep-longer", group(entry(RETENTION, "12")), broken);
        defaults.readInstalled();
        assertEquals("12", retention.value());
        assertTrue(coordinator.apply().containsKey("keep-longer"));
        assertEquals("6", retention.value());
        assertTold("storage.local.retention 12 -> 6");
        assertNull(defaults.rows("keep-longer"));
    }

    @Test
    public void aPackageGoneBeforeTheLoadGivesItsSettingBackOnce() throws Exception {
        install("keep-longer", group(entry(RETENTION, "12")));
        defaults.readInstalled();
        FileUtils.forceDelete(new File(FeaturePlugins.recordDir(), "keep-longer.yaml"));
        coordinator.apply();
        assertEquals("6", retention.value());
        assertTold("storage.local.retention 12 -> 6");
    }

    @Test
    public void aSettingTheAdministratorChangedStaysTheAdministrators() throws Exception {
        retention = setting("prometheus", "storage.local.retention", "6", "9");
        install("keep-longer", group(entry(RETENTION, "12"), entry("host.ping.interval", "30")));
        defaults.readInstalled();
        assertEquals("9", retention.value());
        assertEquals("60", interval.value());
        assertTrue(coordinator.apply().isEmpty());
        assertEquals("9", retention.value());
        assertEquals("60", interval.value());
        assertTold();
    }

    @Test
    public void theFirstOfTwoPackagesHasTheSettingAtTheStartAsAtTheLoad() throws Exception {
        install("b-second", group(entry("host.ping.interval", "30")), group(entry(RETENTION, "24")));
        install("a-first", group(entry(RETENTION, "12")));
        defaults.readInstalled();
        assertEquals("12", retention.value());
        // the second does not load, so none of its values is in effect
        assertEquals("60", interval.value());

        Map<String, String> failures = coordinator.apply();
        assertEquals(Collections.singleton("b-second"), failures.keySet());
        assertTrue(failures.get("b-second"), failures.get("b-second").contains("the default of the setting " + RETENTION
                + " that feature plugin b-second declares is already declared by feature plugin a-first"));
        assertEquals("12", retention.value());
        assertEquals("60", interval.value());
        assertTold();
    }

    @Test
    public void theSecondOfTwoPackagesHasTheSettingWhenTheFirstDoesNotLoad() throws Exception {
        install("a-first", group(entry(RETENTION, "12")), "<bean class=\"org.zstack.plugin.gone.Missing\"/>");
        install("b-second", group(entry(RETENTION, "24")));
        defaults.readInstalled();
        assertEquals("12", retention.value());
        assertEquals(Collections.singleton("a-first"), coordinator.apply().keySet());
        assertEquals("24", retention.value());
        assertTold("storage.local.retention 12 -> 6", "storage.local.retention 6 -> 24");
    }

    @Test
    public void aValueThatOnlyTheLoadCanTellWaitsForItAndKeepsItsSetting() throws Exception {
        String placeholders = "<bean class=\"org.springframework.context.support.PropertySourcesPlaceholderConfigurer\">"
                + "<property name=\"properties\"><props><prop key=\"months\">12</prop></props></property></bean>";
        GlobalConfig timeout = setting("host", "ping.timeout", "5", "5");
        // one bean is one group: the literal beside the placeholder waits too
        install("a-first", placeholders, group(entry(RETENTION, "${months}"), entry("host.ping.timeout", "8")),
                group(entry("host.ping.interval", "30")));
        install("b-second", group(entry(RETENTION, "24")));
        defaults.readInstalled();
        assertEquals("6", retention.value());
        assertEquals("5", timeout.value());
        assertEquals("30", interval.value());
        assertEquals(Collections.singleton("b-second"), coordinator.apply().keySet());
        assertEquals("12", retention.value());
        assertEquals("8", timeout.value());
        assertTold("storage.local.retention 6 -> 12", "ping.timeout 5 -> 8");
    }

    @Test
    public void whatCannotBeReadAtTheStartKeepsThePlatformsValueAndStopsNothing() throws Exception {
        install("a-later-contract", 'a', ">=1.99", "mn:\n  jars: []\n", group(entry(RETENTION, "12")));
        install("b-earlier-contract", 'a', ">=1.7", "mn:\n  jars: []\n", group(entry(RETENTION, "12")));
        install("c-no-xml", group(entry(RETENTION, "12")) + "<bean");
        install("d-unknown", group(entry(RETENTION, "12"), entry("host.gone", "1")));
        install("e-good", group(entry("host.ping.interval", "30")));
        defaults.readInstalled();
        assertEquals("6", retention.value());
        assertEquals("30", interval.value());
        assertEquals(4, coordinator.apply().size());
        assertEquals("6", retention.value());
        assertEquals("30", interval.value());
        assertTold();
    }

    @Test
    public void onlyPackagesThisStartLoadsAreRead() throws Exception {
        String values = group(entry(RETENTION, "12"));
        install("no-part", 'a', ">=1.8", "", values);
        install("restart", 'a', ">=1.8", "activation: R\nmn:\n  jars: []\n", values);
        install("skipped", 'a', ">=1.8", "mn:\n  jars: []\nskip:\n  status: Incompatible\n  reason: other build\n", values);
        assertEquals(FeaturePluginInventory.STATUS_INCOMPATIBLE, FeaturePlugins.records().get(2).getStatus());
        defaults.readInstalled();
        assertEquals("6", retention.value());
    }

    @Test
    public void theValueStaysWhileThePluginIsSwitchedAndEndsWithIt() throws Exception {
        install("keep-longer", group(entry(RETENTION, "12")));
        assertTrue(coordinator.apply().isEmpty());
        assertTold("storage.local.retention 6 -> 12");

        install("keep-longer", 'b', ">=1.8", "mn:\n  jars: []\n", group(entry(RETENTION, "12"), entry("host.ping.interval", "30")));
        assertTrue(coordinator.apply().isEmpty());
        assertTold("ping.interval 60 -> 30");

        // the version before is loaded again, its values never left
        install("keep-longer", 'c', ">=1.8", "mn:\n  jars: []\n", group(entry(RETENTION, "24"), entry("host.gone", "1")));
        assertTrue(coordinator.apply().containsKey("keep-longer"));
        assertEquals("12", retention.value());
        assertTold();

        FileUtils.forceDelete(new File(FeaturePlugins.recordDir(), "keep-longer.yaml"));
        coordinator.apply();
        assertTold("storage.local.retention 12 -> 6", "ping.interval 30 -> 60");
    }
}
