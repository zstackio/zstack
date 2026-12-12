package org.zstack.rest;

import org.apache.logging.log4j.Level;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.core.Appender;
import org.apache.logging.log4j.core.LogEvent;
import org.apache.logging.log4j.core.appender.AbstractAppender;
import org.apache.logging.log4j.core.config.Configurator;
import org.apache.logging.log4j.core.config.Property;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;
import org.zstack.core.errorcode.GlobalErrorCodeI18nService;
import org.zstack.core.errorcode.GlobalErrorCodeI18nServiceImpl;
import org.zstack.core.errorcode.LocaleUtils;
import org.zstack.core.plugin.LoadedFeaturePlugin;
import org.zstack.header.core.trash.TrashCleanupResult;
import org.zstack.header.errorcode.ErrorCode;
import org.zstack.utils.gson.JSONObjectUtil;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

/**
 * What RestServer.writeResponse does with the errors a reply's inventories hold: each is localized for the caller's
 * Accept-Language as the reply's own error is, the plugin's texts read from its global-error-<locale>.<id>.json.
 * RestServer itself is not built here: its class initialization starts the platform.
 */
public class TestInventoryErrorLocalization {
    private static final String CODE = "ORG_ZSTACK_PLUGIN_PROBE_10001";
    private static final String DETAILS = "the guest agent did not answer within 300 s";

    // a plugin's inventory keeping a stored reason as an error
    public static class ProbeThingInventory {
        private String uuid;
        private String reason;
        private ErrorCode reasonError;
    }

    // an inventory keeping several errors
    public static class ProbeAttemptsInventory {
        private List<ErrorCode> attemptErrors;
        private ErrorCode[] stepErrors;
    }

    // an inventory without errors
    public static class PlainInventory {
        private String uuid;
        private List<String> names;
    }

    // a result holding inventories, as the platform's clone answer holds CloneVmInstanceInventory
    public static class ProbeResults {
        private int number;
        private List<ProbeThingInventory> inventories;
    }

    private File dir;
    private GlobalErrorCodeI18nServiceImpl i18n;

    @Before
    public void setUp() throws Exception {
        dir = Files.createTempDirectory("inventory-errors").toFile();
        Map<String, File> files = new HashMap<>();
        files.put("i18n/globalErrorCodeMapping/global-error-zh_CN.probe.json",
                write("global-error-zh_CN.probe.json", Collections.singletonMap(CODE, "设置未完成：%s")));
        files.put("i18n/globalErrorCodeMapping/global-error-en_US.probe.json",
                write("global-error-en_US.probe.json", Collections.singletonMap(CODE, "the setup did not end: %s")));
        i18n = new GlobalErrorCodeI18nServiceImpl();
        i18n.start();
        i18n.featurePluginLoaded(new LoadedFeaturePlugin("probe", getClass().getClassLoader(), Collections.emptyList(),
                files, Collections.emptyList(), null));
    }

    @After
    public void tearDown() {
        for (File f : dir.listFiles()) {
            f.delete();
        }
        dir.delete();
    }

    private File write(String name, Map<String, String> messages) throws Exception {
        File f = new File(dir, name);
        Files.write(f.toPath(), JSONObjectUtil.toJsonString(messages).getBytes(StandardCharsets.UTF_8));
        return f;
    }

    // an error as Platform.operr makes it: the message in the default locale at creation
    private static ErrorCode error(String code, String details) {
        ErrorCode error = new ErrorCode("SYS.1006", "Operation Error", details);
        error.setGlobalErrorCode(code);
        error.setFormatArgs(new String[]{details});
        error.setMessage(details);
        return error;
    }

    private static ProbeThingInventory thing(String uuid, ErrorCode error) {
        ProbeThingInventory inv = new ProbeThingInventory();
        inv.uuid = uuid;
        inv.reason = "stored before";
        inv.reasonError = error;
        return inv;
    }

    private String locale(String acceptLanguage) {
        return LocaleUtils.resolveLocale(acceptLanguage, i18n.getAvailableLocales());
    }

    private static ApiResponse response(String key, Object value) {
        ApiResponse response = new ApiResponse();
        response.put(key, value);
        return response;
    }

    @Test
    public void anErrorFieldOfAnInventoryIsLocalizedForTheCaller() {
        ProbeThingInventory inv = thing("thing-1", error(CODE, DETAILS));
        ApiResponse response = response("inventory", inv);

        InventoryErrors.localize(response, i18n, locale("zh-CN"));
        assertEquals("设置未完成：" + DETAILS, inv.reasonError.getMessage());
        assertEquals("the plugin's own text stays in details", DETAILS, inv.reasonError.getDetails());

        InventoryErrors.localize(response, i18n, locale("en-US"));
        assertEquals("the setup did not end: " + DETAILS, inv.reasonError.getMessage());
        assertEquals(DETAILS, inv.reasonError.getDetails());
        assertEquals("stored before", inv.reason);
    }

    @Test
    public void aListOfInventoriesIsLocalizedEach() {
        ProbeThingInventory first = thing("thing-1", error(CODE, "first"));
        ProbeThingInventory second = thing("thing-2", error(CODE, "second"));
        ProbeThingInventory none = thing("thing-3", null);

        InventoryErrors.localize(response("inventories", new ArrayList<>(Arrays.asList(first, none, second))), i18n,
                locale("zh-CN"));
        assertEquals("设置未完成：first", first.reasonError.getMessage());
        assertEquals("设置未完成：second", second.reasonError.getMessage());
        assertNull(none.reasonError);
    }

    @Test
    public void anErrorInsideAResultIsLocalized() {
        ProbeResults results = new ProbeResults();
        results.number = 1;
        ProbeThingInventory inv = thing("thing-1", error(CODE, DETAILS));
        results.inventories = Collections.singletonList(inv);

        InventoryErrors.localize(response("result", results), i18n, locale("zh-CN"));
        assertEquals("设置未完成：" + DETAILS, inv.reasonError.getMessage());
    }

    @Test
    public void anInventoryWithoutErrorFieldsIsUnchanged() {
        PlainInventory inv = new PlainInventory();
        inv.uuid = "plain-1";
        inv.names = Arrays.asList("a", "b");
        ApiResponse response = response("inventories", Collections.singletonList(inv));
        response.put("total", 1L);
        String before = JSONObjectUtil.toJsonString(response);

        InventoryErrors.localize(response, i18n, locale("zh-CN"));
        assertEquals(before, JSONObjectUtil.toJsonString(response));
    }

    @Test
    public void aCodeWithoutTextKeepsItsOwnText() {
        ErrorCode error = error("ORG_ZSTACK_PLUGIN_PROBE_10099", DETAILS);
        error.setMessage(null);
        ProbeThingInventory inv = thing("thing-1", error);

        InventoryErrors.localize(response("inventory", inv), i18n, locale("zh-CN"));
        assertEquals(DETAILS, inv.reasonError.getMessage());
        assertEquals(DETAILS, inv.reasonError.getDetails());
    }

    @Test
    public void aLocalizationThatThrowsLeavesTheReply() throws Exception {
        GlobalErrorCodeI18nService failing = new GlobalErrorCodeI18nService() {
            @Override
            public String getLocalizedMessage(String globalErrorCode, String locale, String[] formatArgs) {
                throw new IllegalStateException("i18n broken");
            }

            @Override
            public void localizeErrorCode(ErrorCode error, String locale) {
                throw new IllegalStateException("i18n broken");
            }

            @Override
            public ErrorCode localizeErrorCodeDetails(ErrorCode error, String locale) {
                throw new IllegalStateException("i18n broken");
            }

            @Override
            public Set<String> getAvailableLocales() {
                return Collections.emptySet();
            }
        };
        ProbeThingInventory first = thing("thing-1", error(CODE, DETAILS));
        ProbeThingInventory second = thing("thing-2", error(CODE, DETAILS));
        ApiResponse response = response("inventories", Arrays.asList(first, second));
        String before = JSONObjectUtil.toJsonString(response);

        List<String> warns = warnsOf(() -> InventoryErrors.localize(response, failing, "zh_CN"));
        assertEquals(before, JSONObjectUtil.toJsonString(response));
        assertEquals(warns.toString(), 1, warns.size());
        assertTrue(warns.get(0), warns.get(0).contains(ProbeThingInventory.class.getName()));
    }

    private static List<String> warnsOf(Runnable run) {
        List<String> warns = new ArrayList<>();
        org.apache.logging.log4j.core.Logger logger =
                (org.apache.logging.log4j.core.Logger) LogManager.getLogger(InventoryErrors.class.getName());
        Appender appender = new AbstractAppender("test-inventory-errors", null, null, true, Property.EMPTY_ARRAY) {
            @Override
            public void append(LogEvent event) {
                if (event.getLevel() == Level.WARN) {
                    warns.add(event.getMessage().getFormattedMessage());
                }
            }
        };
        Level level = logger.getLevel();
        appender.start();
        logger.addAppender(appender);
        Configurator.setLevel(logger.getName(), Level.WARN);
        try {
            run.run();
        } finally {
            logger.removeAppender(appender);
            Configurator.setLevel(logger.getName(), level);
        }
        return warns;
    }

    @Test
    public void aListOrAnArrayOfErrorsIsLocalizedEach() {
        ProbeAttemptsInventory inv = new ProbeAttemptsInventory();
        inv.attemptErrors = Arrays.asList(error(CODE, "first"), error(CODE, "second"));
        inv.stepErrors = new ErrorCode[]{error(CODE, "third")};

        InventoryErrors.localize(response("inventory", inv), i18n, locale("zh-CN"));
        assertEquals("设置未完成：first", inv.attemptErrors.get(0).getMessage());
        assertEquals("设置未完成：second", inv.attemptErrors.get(1).getMessage());
        assertEquals("设置未完成：third", inv.stepErrors[0].getMessage());
    }

    // a platform answer type holding errors: the trash cleanup's results (APICleanUpTrashOnPrimaryStorageEvent)
    @Test
    public void aPlatformResultsErrorFollowsTheCallersLanguage() {
        // the platform's texts of its error codes, from the files the management node reads
        Map<String, File> files = new HashMap<>();
        for (String locale : Arrays.asList("en_US", "zh_CN")) {
            String name = String.format("global-error-%s.json", locale);
            files.put("i18n/globalErrorCodeMapping/" + name, new File("../conf/i18n/globalErrorCodeMapping/" + name));
        }
        GlobalErrorCodeI18nServiceImpl platform = new GlobalErrorCodeI18nServiceImpl();
        platform.featurePluginLoaded(new LoadedFeaturePlugin("platform", getClass().getClassLoader(),
                Collections.emptyList(), files, Collections.emptyList(), null));
        String english = "cannot stop vm[name:vm-1, uuid:vm-uuid]: hostUuid is null, cannot determine its current host";
        ErrorCode error = new ErrorCode("SYS.1006", "Operation Error", english);
        error.setGlobalErrorCode("ORG_ZSTACK_COMPUTE_VM_10349");
        error.setFormatArgs(new String[]{"vm-1", "vm-uuid"});
        error.setMessage("a message from elsewhere");
        ApiResponse response = response("results", Collections.singletonList(new TrashCleanupResult("vm-uuid", 1, error)));

        InventoryErrors.localize(response, platform, LocaleUtils.resolveLocale("zh-CN", platform.getAvailableLocales()));
        assertEquals("无法停止云主机[名称:vm-1, uuid:vm-uuid]：hostUuid 为空，无法确定当前所在的物理机", error.getMessage());
        InventoryErrors.localize(response, platform, LocaleUtils.resolveLocale("en-US", platform.getAvailableLocales()));
        assertEquals(english, error.getMessage());
        // a caller without Accept-Language gets en_US
        error.setMessage("a message from elsewhere");
        InventoryErrors.localize(response, platform, LocaleUtils.resolveLocale(null, platform.getAvailableLocales()));
        assertEquals(english, error.getMessage());
        assertEquals(english, error.getDetails());
    }

    // a class loader of a plugin: it defines its own copy of a class, as a plugin's jar does
    static class PluginLoader extends ClassLoader {
        PluginLoader() {
            super(TestInventoryErrorLocalization.class.getClassLoader());
        }

        Object newInstanceOf(Class<?> clz) throws Exception {
            try (InputStream in = getParent().getResourceAsStream(clz.getName().replace('.', '/') + ".class")) {
                ByteArrayOutputStream out = new ByteArrayOutputStream();
                byte[] buf = new byte[4096];
                for (int n; (n = in.read(buf)) > 0; ) {
                    out.write(buf, 0, n);
                }
                byte[] bytes = out.toByteArray();
                return defineClass(clz.getName(), bytes, 0, bytes.length).getDeclaredConstructor().newInstance();
            }
        }
    }

    @Test
    public void aPluginsClassesAreNotKeptAfterItsUnload() throws Exception {
        PluginLoader loader = new PluginLoader();
        Object inv = loader.newInstanceOf(ProbeThingInventory.class);
        InventoryErrors.localize(response("inventory", inv), i18n, locale("zh-CN"));
        assertTrue(InventoryErrors.fieldsOfClass.keySet().stream().anyMatch(c -> c.getClassLoader() == loader));

        InventoryErrors.localize(response("inventory", thing("thing-1", error(CODE, DETAILS))), i18n, locale("zh-CN"));
        InventoryErrors.forget(loader);
        assertFalse(InventoryErrors.fieldsOfClass.keySet().stream().anyMatch(c -> c.getClassLoader() == loader));
        // the platform's own entries stay
        assertTrue(InventoryErrors.fieldsOfClass.containsKey(ProbeThingInventory.class));
    }
}
