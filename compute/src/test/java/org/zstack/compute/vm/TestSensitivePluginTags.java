package org.zstack.compute.vm;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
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
import org.zstack.core.cloudbus.CloudBusGson;
import org.zstack.core.log.LogSafeGson;
import org.zstack.core.plugin.LoadedFeaturePlugin;
import org.zstack.header.message.APIMessage;
import org.zstack.header.tag.APIUpdateSystemTagMsg;
import org.zstack.header.tag.TagDefinition;
import org.zstack.header.vm.APICreateVmInstanceMsg;
import org.zstack.header.vm.VmInstanceVO;
import org.zstack.tag.PatternedSystemTag;
import org.zstack.tag.SensitiveTag;
import org.zstack.tag.SensitiveTagOutputHandler;
import org.zstack.tag.SystemTag;
import org.zstack.tag.TagManagerImpl;

import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.net.URL;
import java.net.URLClassLoader;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Base64;
import java.util.Collections;
import java.util.List;
import java.util.function.Consumer;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotEquals;
import static org.junit.Assert.assertSame;
import static org.junit.Assert.assertTrue;

/**
 * The tags marked sensitive, a plugin's and the platform's, in the management node's logs: the bus log
 * (CloudBusGson / LogSafeGson) and the REST request log's body. TagManagerImpl is built without Spring and installs
 * its hider as its start does; a plugin's class is defined by a throw-away class loader of its own.
 */
public class TestSensitivePluginTags {
    // made-up values, no real secret
    private static final String SECRET = "made-up-secret-5d2e";
    private static final String PLAIN = "made-up-plain-81c4";

    // a plugin's tags; public with a public handler: the handler is made by newInstance()
    @TagDefinition
    public static class ProbeTags {
        @SensitiveTag(tokens = {"secret"})
        public static PatternedSystemTag SECRET_TAG = new PatternedSystemTag("probeSecret::{secret}",
                VmInstanceVO.class);
        public static PatternedSystemTag PLAIN_TAG = new PatternedSystemTag("probePlain::{value}", VmInstanceVO.class);
        @SensitiveTag(tokens = {"secret"}, customizeOutput = ThrowingOutput.class)
        public static PatternedSystemTag BROKEN_TAG = new PatternedSystemTag("probeBroken::{secret}",
                VmInstanceVO.class);
    }

    public static class ThrowingOutput implements SensitiveTagOutputHandler {
        @Override
        public String desensitizeTag(SystemTag systemTag, String tag) {
            throw new IllegalStateException("cannot read " + tag);
        }
    }

    // a message masker that fails after it began; the list keeps it, so it acts only while a test arms it
    static class Throwing implements Consumer<JsonObject> {
        static volatile boolean armed;

        @Override
        public void accept(JsonObject json) {
            if (armed) {
                json.addProperty("name", "half-done");
                throw new IllegalStateException("cannot mask " + json);
            }
        }
    }

    public static class APIProbeCreateMsg extends APIMessage {
        public String name;
        public Integer size;
    }

    private final TagManagerImpl mgr = new TagManagerImpl();
    private LoadedFeaturePlugin probe;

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

    @Before
    public void setUp() throws Exception {
        // the platform's own sensitive tags, as its start registers them
        Method register = TagManagerImpl.class.getDeclaredMethod("registerTagField", Field.class);
        register.setAccessible(true);
        for (String name : new String[]{"CONSOLE_PASSWORD", "USERDATA"}) {
            register.invoke(mgr, VmSystemTags.class.getDeclaredField(name));
        }
        // the hider TagManagerImpl installs into LogSafeGson at its start
        Method hider = TagManagerImpl.class.getDeclaredMethod("registrySensitiveTagHider");
        hider.setAccessible(true);
        hider.invoke(mgr);

        Class<?> tags = loadApart(ProbeTags.class);
        probe = new LoadedFeaturePlugin("probe", tags.getClassLoader(), Collections.singletonList(tags),
                Collections.emptyMap(), Collections.emptyList(), null);
        mgr.featurePluginLoaded(probe);
        LogSafeGson.addClasses(Collections.singletonList(APIProbeCreateMsg.class));
    }

    @After
    public void tearDown() {
        mgr.featurePluginUnloading(probe);
        LogSafeGson.registryTagHider(t -> t);
    }

    private static APIProbeCreateMsg message(List<String> systemTags, List<String> userTags) {
        APIProbeCreateMsg msg = new APIProbeCreateMsg();
        msg.name = "vm1";
        msg.size = 3;
        msg.setSystemTags(systemTags);
        msg.setUserTags(userTags);
        return msg;
    }

    private static List<String> texts(JsonElement array) {
        List<String> lst = new ArrayList<>();
        for (JsonElement e : array.getAsJsonArray()) {
            lst.add(e.getAsString());
        }
        return lst;
    }

    // the message as the bus log prints it: {"<class name>": {...}}
    private static JsonObject busLog(APIMessage msg) {
        JsonObject printed = JsonParser.parseString(CloudBusGson.toLogSafeJson(msg)).getAsJsonObject();
        return printed.getAsJsonObject(msg.getClass().getName());
    }

    private static JsonObject restLog(Class<?> apiClass, String body) {
        return JsonParser.parseString(LogSafeGson.maskRequestBody(apiClass, "params", Collections.emptyMap(), body))
                .getAsJsonObject();
    }

    private static String body(List<String> systemTags, List<String> userTags) {
        JsonObject body = new JsonObject();
        JsonObject params = new JsonObject();
        params.addProperty("name", "vm1");
        params.addProperty("size", 3);
        body.add("params", params);
        JsonArray s = new JsonArray();
        systemTags.forEach(s::add);
        body.add("systemTags", s);
        JsonArray u = new JsonArray();
        userTags.forEach(u::add);
        body.add("userTags", u);
        return body.toString();
    }

    @Test
    public void aSensitiveTagIsMaskedInTheBusLog() {
        APIProbeCreateMsg msg = message(Arrays.asList("probePlain::" + PLAIN, "probeSecret::" + SECRET), null);

        String json = LogSafeGson.toJson(msg);
        assertFalse(json, json.contains(SECRET));
        assertEquals(Arrays.asList("probePlain::" + PLAIN, "probeSecret::*****"),
                texts(JsonParser.parseString(json).getAsJsonObject().get("systemTags")));
        assertEquals(Arrays.asList("probePlain::" + PLAIN, "probeSecret::*****"), texts(busLog(msg).get("systemTags")));
        // the message itself is not changed
        assertEquals(Arrays.asList("probePlain::" + PLAIN, "probeSecret::" + SECRET), msg.getSystemTags());
    }

    @Test
    public void aSensitiveUserTagIsMasked() {
        APIProbeCreateMsg msg = message(null, Collections.singletonList("probeSecret::" + SECRET));

        JsonObject printed = busLog(msg);
        assertFalse(printed.toString(), printed.toString().contains(SECRET));
        assertEquals(Collections.singletonList("probeSecret::*****"), texts(printed.get("userTags")));
    }

    @Test
    public void anOrdinaryTagIsPrintedAsGiven() {
        List<String> tags = Arrays.asList("probePlain::" + PLAIN, "usbRedirect::true", "no::such::tag");
        APIProbeCreateMsg msg = message(tags, tags);

        JsonObject printed = busLog(msg);
        assertEquals(tags, texts(printed.get("systemTags")));
        assertEquals(tags, texts(printed.get("userTags")));
    }

    @Test
    public void aMessageWithoutTagsIsUnchanged() {
        for (List<String> none : Arrays.asList(null, Collections.<String>emptyList())) {
            APIProbeCreateMsg msg = message(none, none);
            String masked = CloudBusGson.toLogSafeJson(msg);
            LogSafeGson.registryTagHider(t -> t);
            String plain = CloudBusGson.toLogSafeJson(msg);
            assertEquals(plain, masked);
        }
    }

    @Test
    public void aRequestBodyTagIsMaskedInTheRestLog() {
        String body = body(Arrays.asList("probeSecret::" + SECRET, "probePlain::" + PLAIN),
                Collections.singletonList("probeSecret::" + SECRET + "-2"));

        String printed = LogSafeGson.maskRequestBody(APIProbeCreateMsg.class, "params", Collections.emptyMap(), body);
        assertFalse(printed, printed.contains(SECRET));
        JsonObject logged = JsonParser.parseString(printed).getAsJsonObject();
        assertEquals(Arrays.asList("probeSecret::*****", "probePlain::" + PLAIN), texts(logged.get("systemTags")));
        assertEquals(Collections.singletonList("probeSecret::*****"), texts(logged.get("userTags")));
    }

    @Test
    public void aPathWithoutSensitiveFieldsStaysLogged() {
        // nothing to mask: the very text, spacing and number forms included
        String plain = "{ \"params\": {\"name\": \"vm=1<a>\", \"size\": 3, \"ratio\": 2.50},\n"
                + "  \"systemTags\": [\"probePlain::" + PLAIN + "\"] }";
        assertSame(plain, LogSafeGson.maskRequestBody(APIProbeCreateMsg.class, "params", Collections.emptyMap(),
                plain));

        // a masked tag changes the tag only
        String body = body(Collections.singletonList("probeSecret::" + SECRET), Collections.emptyList());
        JsonObject logged = restLog(APIProbeCreateMsg.class, body);
        JsonObject given = JsonParser.parseString(body).getAsJsonObject();
        assertEquals(given.get("params"), logged.get("params"));
        assertEquals(given.get("userTags"), logged.get("userTags"));
        assertEquals(given.keySet(), logged.keySet());
        assertEquals(Collections.singletonList("probeSecret::*****"), texts(logged.get("systemTags")));

        // the path is not put among the sensitive paths, whose body the request log blanks
        assertFalse(LogSafeGson.needMaskLog(APIProbeCreateMsg.class));
        assertFalse(LogSafeGson.needMaskLog(APICreateVmInstanceMsg.class));
    }

    @Test
    public void aTagOfAnUnloadedPluginIsPrintedAsGiven() {
        APIProbeCreateMsg msg = message(Collections.singletonList("probeSecret::" + SECRET), null);
        // masked while the plugin is loaded
        assertEquals(Collections.singletonList("probeSecret::*****"), texts(busLog(msg).get("systemTags")));

        mgr.featurePluginUnloading(probe);
        assertEquals(Collections.singletonList("probeSecret::" + SECRET), texts(busLog(msg).get("systemTags")));
        String body = body(Collections.singletonList("probeSecret::" + SECRET), Collections.emptyList());
        assertEquals(Collections.singletonList("probeSecret::" + SECRET),
                texts(restLog(APIProbeCreateMsg.class, body).get("systemTags")));
    }

    @Test
    public void aPlatformSensitiveTagIsMaskedToo() {
        String password = "made-up-root-pw-3b9";
        String userdata = "userdata::" + Base64.getEncoder().encodeToString(("#cloud-config\nchpasswd:\n  list: |\n"
                + "    root:" + password + "\n  expire: False\n").getBytes(StandardCharsets.UTF_8));
        String console = "consolePassword::" + SECRET;
        // userdata in its own handler's form
        String userdataMasked = VmSystemTags.USERDATA.hideSensitiveInfo(userdata);
        assertNotEquals(userdata, userdataMasked);
        assertFalse(new String(Base64.getDecoder().decode(userdataMasked.substring("userdata::".length())),
                StandardCharsets.UTF_8).contains(password));

        APICreateVmInstanceMsg msg = new APICreateVmInstanceMsg();
        msg.setName("vm1");
        msg.setSystemTags(Arrays.asList(console, userdata));
        List<String> expected = Arrays.asList("consolePassword::*****", userdataMasked);
        assertEquals(expected, texts(busLog(msg).get("systemTags")));

        String body = body(Arrays.asList(console, userdata), Collections.emptyList());
        String printed = LogSafeGson.maskRequestBody(APICreateVmInstanceMsg.class, "params", Collections.emptyMap(),
                body);
        assertFalse(printed, printed.contains(SECRET));
        assertEquals(expected, texts(JsonParser.parseString(printed).getAsJsonObject().get("systemTags")));
    }

    // the WARN lines LogSafeGson logs while the call runs
    private static List<String> warnsOf(Runnable call) {
        List<String> logged = Collections.synchronizedList(new ArrayList<>());
        String loggerName = LogSafeGson.class.getName();
        org.apache.logging.log4j.core.Logger logger =
                (org.apache.logging.log4j.core.Logger) LogManager.getLogger(loggerName);
        Level level = logger.getLevel();
        Appender appender = new AbstractAppender("test-warns-" + loggerName, null, null, true, Property.EMPTY_ARRAY) {
            @Override
            public void append(LogEvent event) {
                if (event.getLevel() == Level.WARN) {
                    logged.add(event.getMessage().getFormattedMessage());
                }
            }
        };
        appender.start();
        logger.addAppender(appender);
        Configurator.setLevel(loggerName, Level.INFO);
        try {
            call.run();
        } finally {
            logger.removeAppender(appender);
            Configurator.setLevel(loggerName, level);
        }
        return logged;
    }

    @Test
    public void userDataThatIsNotYamlIsPrintedAsGivenWithoutAWarn() {
        // user data the userdata handler cannot read as YAML: a MIME multipart body, a shell script with a key: value
        String mime = "Content-Type: multipart/mixed; boundary=\"//\"\nMIME-Version: 1.0\n\n--//\n"
                + "Content-Type: text/x-shellscript; charset=\"us-ascii\"\n\n#!/bin/bash\necho hello\n--//--\n";
        String script = "#!/bin/bash\necho hello\nlabel: value\n";
        for (String userdata : Arrays.asList(mime, script)) {
            String tag = "userdata::" + Base64.getEncoder().encodeToString(userdata.getBytes(StandardCharsets.UTF_8));
            APICreateVmInstanceMsg msg = new APICreateVmInstanceMsg();
            msg.setName("vm1");
            msg.setSystemTags(Arrays.asList(tag, "consolePassword::" + SECRET));
            List<String> warns = warnsOf(() -> {
                assertEquals(tag, VmSystemTags.USERDATA.hideSensitiveInfo(tag));
                assertEquals(Arrays.asList(tag, "consolePassword::*****"), texts(busLog(msg).get("systemTags")));
            });
            assertEquals(Collections.emptyList(), warns);
        }
    }

    @Test
    public void aSensitiveTagInTheUpdateTagApiIsMasked() {
        // marked as the create-tag APIs' fields are: the REST server logs the path's request body as *****
        assertTrue(LogSafeGson.needMaskLog(APIUpdateSystemTagMsg.class));

        for (String[] tagAndPrinted : new String[][]{
                {"consolePassword::" + SECRET, "consolePassword::*****"},
                {"probeSecret::" + SECRET, "probeSecret::*****"},
                {"probePlain::" + PLAIN, "probePlain::" + PLAIN}}) {
            APIUpdateSystemTagMsg msg = new APIUpdateSystemTagMsg();
            msg.setUuid("tag-uuid-1");
            msg.setTag(tagAndPrinted[0]);
            JsonObject printed = JsonParser.parseString(LogSafeGson.toJson(msg)).getAsJsonObject();
            assertEquals(tagAndPrinted[1], printed.get("tag").getAsString());
            assertEquals(tagAndPrinted[1], busLog(msg).get("tag").getAsString());
            assertEquals("tag-uuid-1", printed.get("uuid").getAsString());
        }
    }

    @Test
    public void aThrowingMaskerLeavesTheTextAndWarns() {
        List<String> logged = Collections.synchronizedList(new ArrayList<>());
        String loggerName = LogSafeGson.class.getName();
        org.apache.logging.log4j.core.Logger logger =
                (org.apache.logging.log4j.core.Logger) LogManager.getLogger(loggerName);
        Level level = logger.getLevel();
        Appender appender = new AbstractAppender("test-" + loggerName, null, null, true, Property.EMPTY_ARRAY) {
            @Override
            public void append(LogEvent event) {
                if (event.getLevel() == Level.WARN) {
                    logged.add(event.getMessage().getFormattedMessage());
                }
            }
        };
        appender.start();
        logger.addAppender(appender);
        Configurator.setLevel(loggerName, Level.INFO);
        try {
            // the tag whose handler throws is printed as today, the other tags as masked
            List<String> tags = Arrays.asList("probeBroken::" + SECRET, "probeSecret::" + SECRET);
            APIProbeCreateMsg msg = message(tags, null);
            assertEquals(Arrays.asList("probeBroken::" + SECRET, "probeSecret::*****"),
                    texts(busLog(msg).get("systemTags")));
            assertEquals(1, logged.size());
            assertTrue(logged.get(0), logged.get(0).contains(APIProbeCreateMsg.class.getName()));
            assertFalse(logged.get(0), logged.get(0).contains(SECRET));

            logged.clear();
            assertEquals(Arrays.asList("probeBroken::" + SECRET, "probeSecret::*****"),
                    texts(restLog(APIProbeCreateMsg.class, body(tags, Collections.emptyList())).get("systemTags")));
            assertEquals(1, logged.size());
            assertFalse(logged.get(0), logged.get(0).contains(SECRET));

            // a message masker that throws leaves the message as printed without it
            Throwing.armed = true;
            LogSafeGson.addMessageMasker(APIProbeCreateMsg.class, new Throwing());
            logged.clear();
            APIProbeCreateMsg plain = message(Collections.singletonList("probePlain::" + PLAIN), null);
            plain.name = SECRET;
            JsonObject printed = busLog(plain);
            assertEquals(SECRET, printed.get("name").getAsString());
            assertEquals(1, logged.size());
            assertTrue(logged.get(0), logged.get(0).contains(Throwing.class.getName()));
            assertTrue(logged.get(0), logged.get(0).contains(APIProbeCreateMsg.class.getName()));
            assertFalse(logged.get(0), logged.get(0).contains(SECRET));

            logged.clear();
            String body = "{\"params\":{\"name\":\"" + SECRET + "\"}}";
            assertSame(body, LogSafeGson.maskRequestBody(APIProbeCreateMsg.class, "params", Collections.emptyMap(),
                    body));
            assertEquals(1, logged.size());
            assertFalse(logged.get(0), logged.get(0).contains(SECRET));
        } finally {
            Throwing.armed = false;
            logger.removeAppender(appender);
            Configurator.setLevel(loggerName, level);
        }
    }
}
