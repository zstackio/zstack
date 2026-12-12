package org.zstack.core.plugin;

import org.apache.commons.io.FileUtils;
import org.junit.Test;
import org.zstack.header.errorcode.ErrorCode;
import org.zstack.utils.gson.JSONObjectUtil;

import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

/**
 * The failure FeaturePluginHookCalls gives, rendered as the platform renders an error: its global error code's
 * template of a locale file formatted with the error's arguments.
 */
public class TestFeaturePluginHookCalls {
    private static final File LOCALES = new File("../conf/i18n/globalErrorCodeMapping");
    private static final String CODE = "ORG_ZSTACK_PLUGIN_SDK_10002";

    private static Map<String, String> templates(File file) throws IOException {
        return JSONObjectUtil.toObject(FileUtils.readFileToString(file, StandardCharsets.UTF_8), LinkedHashMap.class);
    }

    // what the failure is made of: the arguments of each error it builds
    private final List<Object[]> made = new ArrayList<>();
    private final FeaturePluginHookCalls calls = new FeaturePluginHookCalls("AgentCommandPayload") {
        @Override
        protected ErrorCode error(String fmt, Object... args) {
            made.add(args);
            return new ErrorCode(CODE, "operation error", String.format(fmt, args));
        }
    };

    private static String rendered(Object[] args) throws IOException {
        return String.format(templates(new File(LOCALES, "global-error-en_US.json")).get(CODE), args);
    }

    @Test
    public void theFailureRendersWithItsCause() throws IOException {
        ErrorCode err = calls.failure("p1", "did not finish in 5 s");
        assertEquals(1, made.size());
        assertNull(err.getCause());
        assertEquals("feature plugin[p1] failed in AgentCommandPayload: did not finish in 5 s", rendered(made.get(0)));
    }

    @Test
    public void theFailureOfAHooksOwnErrorRendersWithItsText() throws IOException {
        ErrorCode own = new ErrorCode("P1.1", "no baseline", "the cluster has no baseline");
        ErrorCode err = calls.failure("p1", own);
        assertEquals(1, made.size());
        assertEquals(own, err.getCause());
        assertEquals("feature plugin[p1] failed in AgentCommandPayload: the cluster has no baseline", rendered(made.get(0)));
    }

    @Test
    public void everyLocaleTemplateOfTheFailureTakesThreeArguments() throws IOException {
        Pattern spec = Pattern.compile("%[^%]");
        File[] files = LOCALES.listFiles((d, n) -> n.startsWith("global-error-") && n.endsWith(".json"));
        assertNotNull(files);
        int checked = 0;
        for (File f : files) {
            Map<String, String> t = templates(f);
            // the locale files that carry the plugin errors at all
            if (!t.containsKey("ORG_ZSTACK_PLUGIN_SDK_10001")) {
                continue;
            }
            String template = t.get(CODE);
            assertNotNull(f.getName(), template);
            Matcher m = spec.matcher(template);
            int n = 0;
            while (m.find()) {
                assertEquals(f.getName() + ": " + template, "%s", m.group());
                n++;
            }
            assertEquals(f.getName() + ": " + template, 3, n);
            checked++;
        }
        assertTrue(checked >= 2);
    }
}
