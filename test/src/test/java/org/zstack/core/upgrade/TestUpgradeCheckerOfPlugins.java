package org.zstack.core.upgrade;

import featureplugin.KeptStatics;
import org.apache.commons.io.FileUtils;
import org.junit.After;
import org.junit.Before;
import org.junit.ClassRule;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;
import org.zstack.core.CoreGlobalProperty;
import org.zstack.core.plugin.FeaturePlugins;

import java.io.File;
import java.lang.reflect.Field;
import java.nio.charset.StandardCharsets;
import java.util.Collections;
import java.util.Map;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

public class TestUpgradeCheckerOfPlugins {
    @ClassRule
    public static final KeptStatics STATICS = new KeptStatics(UpgradeChecker.class, FeaturePlugins.class);

    @Rule
    public TemporaryFolder folder = new TemporaryFolder();
    private final String dataDir = CoreGlobalProperty.DATA_DIR;
    // the platform's own file, which is not on the class path of this module's tests
    private File platform;

    @Before
    public void setUp() throws Exception {
        CoreGlobalProperty.DATA_DIR = folder.getRoot().getAbsolutePath();
        platform = new File(new File(getClass().getResource("/").toURI()), "grayUpgrade/grayUpgrade.json");
        FileUtils.writeStringToFile(platform, "{\"PlatformCmd\": {}}", StandardCharsets.UTF_8);
    }

    @After
    public void tearDown() {
        FileUtils.deleteQuietly(platform.getParentFile());
        CoreGlobalProperty.DATA_DIR = dataDir;
        FeaturePlugins.refresh();
    }

    private static void plugin(String id, String grayUpgrade) throws Exception {
        String sha256 = String.join("", Collections.nCopies(64, "a"));
        FileUtils.writeStringToFile(new File(FeaturePlugins.recordDir(), id + ".yaml"), String.format(
                "id: %s\nname: %s\nversion: 1.0.0\nsha256: %s\nmn:\n  jars: []\n", id, id, sha256), StandardCharsets.UTF_8);
        FileUtils.writeStringToFile(new File(FeaturePlugins.pluginDir(id, sha256), "classes/grayUpgrade/" + id + ".json"),
                grayUpgrade, StandardCharsets.UTF_8);
        FeaturePlugins.refresh();
    }

    @SuppressWarnings("unchecked")
    @Test
    public void theFileOfOnePluginThatCannotBeReadStopsNeitherTheNodeNorTheOthers() throws Exception {
        plugin("broken", "{\"BrokenCmd\": {");
        plugin("empty", "null");
        plugin("good", "{\"GoodCmd\": {\"field\": \"5.7.0\"}}");

        new UpgradeChecker().initGrayScaleConfig();

        Field f = UpgradeChecker.class.getDeclaredField("grayUpgradeConfigMap");
        f.setAccessible(true);
        Map<String, Map<String, String>> configs = (Map<String, Map<String, String>>) f.get(null);
        assertEquals(Collections.singletonMap("field", "5.7.0"), configs.get("GoodCmd"));
        assertFalse(configs.containsKey("BrokenCmd"));
        assertTrue(configs.containsKey("PlatformCmd"));
    }
}
