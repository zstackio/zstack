package org.zstack.core.plugin;

import org.junit.Before;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;
import org.zstack.core.errorcode.GlobalErrorCodeI18nServiceImpl;

import java.io.File;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.Collections;
import java.util.HashMap;
import java.util.Map;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.fail;

/**
 * The messages a feature plugin brings for errors of the platform.
 */
public class TestPluginErrorTexts {
    private static final String CODE = "ORG_ZSTACK_STORAGE_PRIMARY_10001";
    private static final String NATIVE = "主存储[%s]在 %d 秒内没有应答";

    @Rule
    public TemporaryFolder tmp = new TemporaryFolder();

    private final GlobalErrorCodeI18nServiceImpl service = new GlobalErrorCodeI18nServiceImpl();

    @Before
    @SuppressWarnings("unchecked")
    public void setUp() throws Exception {
        Field messages = GlobalErrorCodeI18nServiceImpl.class.getDeclaredField("platformMessages");
        messages.setAccessible(true);
        Map<String, Map<String, String>> platform = (Map<String, Map<String, String>>) messages.get(service);
        platform.put("zh_CN", new HashMap<>(Collections.singletonMap(CODE, NATIVE)));
        platform.put("en_US", new HashMap<>(Collections.singletonMap(CODE, "no answer of %s in %s s")));
        Method merge = GlobalErrorCodeI18nServiceImpl.class.getDeclaredMethod("merge");
        merge.setAccessible(true);
        merge.invoke(service);
    }

    private LoadedFeaturePlugin plugin(String id, int contractMinor, String text) throws Exception {
        File file = new File(tmp.newFolder(), "global-error-zh_CN." + id + ".json");
        Files.write(file.toPath(), String.format("{\"%s\": \"%s\", \"ORG_ZSTACK_PLUGIN_SAMPLE_10001\": \"%s\"}", CODE, text, id)
                .getBytes(StandardCharsets.UTF_8));
        return new LoadedFeaturePlugin(id, getClass().getClassLoader(), Collections.emptyList(),
                Collections.singletonMap("i18n/globalErrorCodeMapping/" + file.getName(), file), Collections.emptyList(),
                null, null, contractMinor);
    }

    private String shown(String locale) {
        return service.getLocalizedMessage(CODE, locale, new String[]{"ps", "5"});
    }

    @Test
    public void aPluginGivesAnErrorOfThePlatformOtherWords() throws Exception {
        LoadedFeaturePlugin plugin = plugin("sample", 9, "请检查存储链路：%2$s 秒内 %1$s 没有应答");
        service.featurePluginLoaded(plugin);
        assertEquals("请检查存储链路：5 秒内 ps 没有应答", shown("zh_CN"));
        assertEquals("no answer of ps in 5 s", shown("en_US"));

        service.featurePluginUnloading(plugin);
        assertEquals(NATIVE, service.getLocalizedMessage(CODE, "zh_CN", null));
    }

    @Test
    public void aMessageWithOtherArgumentsIsRefused() throws Exception {
        for (String text : new String[]{"请检查存储链路", "%s", "%s %s %s", "%1$s %3$s", "%s %d", "%s %s 100%"}) {
            try {
                service.featurePluginLoaded(plugin("sample", 9, text));
                fail(text);
            } catch (IllegalArgumentException e) {
                assertEquals("feature plugin sample: its message of " + CODE + " for locale [zh_CN] needs the arguments of the"
                        + " platform's, each as %s or as %2$s with its number: " + NATIVE, e.getMessage());
            }
            assertEquals(NATIVE, service.getLocalizedMessage(CODE, "zh_CN", null));
        }
    }

    @Test
    public void amongPluginsTheFirstIdWins() throws Exception {
        LoadedFeaturePlugin first = plugin("alpha", 9, "alpha %s %s");
        service.featurePluginLoaded(plugin("beta", 9, "beta %s %s"));
        service.featurePluginLoaded(first);
        assertEquals("alpha ps 5", shown("zh_CN"));
        service.featurePluginUnloading(first);
        assertEquals("beta ps 5", shown("zh_CN"));
    }

    @Test
    public void thePlatformsMessageStaysForAnEarlierPlugin() throws Exception {
        for (int contractMinor : new int[]{-1, 8}) {
            LoadedFeaturePlugin plugin = plugin("sample", contractMinor, "其他 %s");
            service.featurePluginLoaded(plugin);
            assertEquals(NATIVE, service.getLocalizedMessage(CODE, "zh_CN", null));
            assertEquals("sample", service.getLocalizedMessage("ORG_ZSTACK_PLUGIN_SAMPLE_10001", "zh_CN", null));
            service.featurePluginUnloading(plugin);
        }
    }
}
