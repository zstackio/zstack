package org.zstack.core.config;

import org.apache.logging.log4j.Level;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.core.Appender;
import org.apache.logging.log4j.core.LogEvent;
import org.apache.logging.log4j.core.appender.AbstractAppender;
import org.apache.logging.log4j.core.config.Configurator;
import org.apache.logging.log4j.core.config.Property;
import org.junit.Before;
import org.junit.Test;
import org.zstack.core.cloudbus.AbstractEventFacadeCallback;
import org.zstack.core.cloudbus.AutoOffEventCallback;
import org.zstack.core.cloudbus.EventCallback;
import org.zstack.core.cloudbus.EventFacade;
import org.zstack.core.cloudbus.EventRunnable;
import org.zstack.core.config.GlobalConfigCanonicalEvents.UpdateEvent;
import org.zstack.core.convert.PasswordConverter;

import javax.persistence.Convert;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;

import org.zstack.utils.gson.JSONObjectUtil;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

/**
 * A global setting a plugin declares secret: its value is kept in PluginSecretConfigVO and the platform's GlobalConfigVO
 * row holds only the mark; the declaring plugin reads the clear value; no system-property substitution. These run
 * GlobalConfig without a database, the store and the platform row stood in for by in-memory fields.
 */
public class TestSecretPluginSettings {
    // GlobalConfig with its store reads and writes and its transaction stood in for by memory
    static class Secret extends GlobalConfig {
        String rowValue = "";   // the platform's GlobalConfigVO row: empty until a value is set, then the mark
        String storeValue;      // the PluginSecretConfigVO row: the clear value

        Secret(String category, String name) {
            super(category, name);
            setType(String.class.getName());
            setValue("");
            setSecret(true);
        }

        @Override
        String loadSecretValue() {
            return storeValue;
        }

        @Override
        void inOneTransaction(Runnable runnable) {
            runnable.run();
        }

        @Override
        void writeSecretRowMark() {
            rowValue = SECRET_MARK;
        }

        @Override
        void writeSecretStoreValue(String clearValue) {
            storeValue = clearValue;
        }

        @Override
        void writeSecretRowEmpty() {
            rowValue = "";
        }

        @Override
        void deleteSecretStoreValue() {
            storeValue = null;
        }

        // no management node id is loaded in a unit test; the fired path is irrelevant to these assertions
        @Override
        String makeUpdateEventPath() {
            return "test:update:" + getCategory() + ":" + getName();
        }
    }

    private final List<String> fired = new ArrayList<>();
    private final List<Object> firedData = new ArrayList<>();

    private final EventFacade evtf = new EventFacade() {
        public void on(String path, AutoOffEventCallback cb) {}
        public void on(String path, EventCallback cb) {}
        public void on(String path, EventRunnable runnable) {}
        public void off(AbstractEventFacadeCallback cb) {}
        public void onLocal(String path, AutoOffEventCallback cb) {}
        public void onLocal(String path, EventCallback cb) {}
        public void onLocal(String path, EventRunnable runnable) {}
        public void fire(String path, Object data) { fired.add(path); firedData.add(data); }
        public boolean isFromThisManagementNode(Map tokens) { return false; }
    };

    private Secret config;

    @Before
    public void setUp() {
        config = new Secret("probe", "key");
        config.wire(null, evtf);
    }

    @Test
    public void theValueIsStoredOnlyInTheSecretStoreThroughTheConverter() throws Exception {
        config.updateValue("s3cr3t");

        assertEquals("s3cr3t", config.storeValue);     // clear value only in the store
        assertEquals(GlobalConfig.SECRET_MARK, config.rowValue);  // the platform row holds the mark

        // the store column goes through the platform's password converter, so it is encrypted when the platform does
        Convert convert = PluginSecretConfigVO.class.getDeclaredField("value").getAnnotation(Convert.class);
        assertNotNull(convert);
        assertEquals(PasswordConverter.class, convert.converter());
    }

    @Test
    public void theRowHoldsTheMarkOrNothing() {
        // a secret setting with no value set: the platform row is the empty string, the store holds nothing
        assertEquals("", config.rowValue);
        assertNull(config.storeValue);

        config.updateValue("s3cr3t");
        assertEquals(GlobalConfig.SECRET_MARK, config.rowValue);
    }

    @Test
    public void thePluginReadsItsGlobalValueInClearAfterStartAndAfterItsLoad() {
        // at the node's start and at the plugin's load the in-memory value is read in clear from the store
        config.storeValue = "s3cr3t";
        config.loadValueFromStore();
        assertEquals("s3cr3t", config.value());

        // a secret setting with no stored value keeps the merged default (empty)
        Secret unset = new Secret("probe", "key2");
        unset.wire(null, evtf);
        unset.loadValueFromStore();
        assertEquals("", unset.value());
    }

    @Test
    public void theUpdateListenersGetClearValues() {
        config.storeValue = "old";
        config.loadValueFromStore();

        List<String> seen = new ArrayList<>();
        config.installUpdateExtension((oldConfig, newConfig) -> seen.add(oldConfig.value() + "->" + newConfig.value()));

        config.updateValue("new");
        // the listener sees the previous clear value and the new clear value, not the row's mark
        assertEquals(1, seen.size());
        assertEquals("old->new", seen.get(0));
        assertEquals("new", config.value());
    }

    @Test
    public void aSecondNodeReadsTheClearValueFromTheStore() {
        // node 1 wrote the mark into the row and the clear value into the store, and fired the update event carrying
        // the mark; node 2's listener (after its own-node guard) re-reads through applyRemoteUpdate()
        config.storeValue = "fromNode1";

        config.applyRemoteUpdate();

        // node 2 re-read the clear value from the store, not the mark from the row
        assertEquals("fromNode1", config.value());
    }

    @Test
    public void aDollarBraceInASecretIsKept() {
        System.setProperty("secretTestProp", "SUBSTITUTED");
        try {
            config.updateValue("${secretTestProp}");
            // a secret value is never passed through system-property substitution
            assertEquals("${secretTestProp}", config.value());
            assertEquals("${secretTestProp}", config.storeValue);
        } finally {
            System.clearProperty("secretTestProp");
        }
    }

    @Test
    public void anOrdinarySettingIsStoredAndReadAsBefore() {
        // a config with no <secret> is not secret, and the secret-store load leaves it alone
        org.zstack.core.config.schema.GlobalConfig.Config c = new org.zstack.core.config.schema.GlobalConfig.Config();
        c.setCategory("vm");
        c.setName("count");
        c.setValue("3");
        GlobalConfig ordinary = GlobalConfig.valueOf(c);
        assertFalse(ordinary.isSecret());

        ordinary.wire(null, evtf);
        ordinary.setValue("3");
        ordinary.loadValueFromStore();
        assertEquals("3", ordinary.value());
    }

    // ---- 25b: a secret setting is answered only as the mark; the events, the error and the options ----

    // the platform's GlobalConfigVO row of a secret setting, as an update leaves it, read back as a query/ZQL answer
    private static GlobalConfigInventory answerFromRow(Secret s) {
        GlobalConfigVO vo = new GlobalConfigVO();
        vo.setCategory(s.getCategory());
        vo.setName(s.getName());
        vo.setValue(s.rowValue);
        return GlobalConfigInventory.valueOf(vo);
    }

    @Test
    public void aSecretSettingIsAnsweredAsTheMarkByQueryAndZql() {
        config.updateValue("s3cr3t");

        // R1: the query/ZQL answer reads GlobalConfigVO.value, which holds the mark, so a ZQL condition on the value
        // can never match the clear secret — it finds nothing
        GlobalConfigInventory inv = answerFromRow(config);
        assertEquals(GlobalConfig.SECRET_MARK, inv.getValue());
        assertFalse("s3cr3t".equals(inv.getValue()));
    }

    @Test
    public void theUpdateAndResetAnswersCarryTheMark() {
        // R2: the update answer is GlobalConfigInventory.valueOf(reload()); the reloaded row holds the mark
        config.updateValue("s3cr3t");
        assertEquals(GlobalConfig.SECRET_MARK, answerFromRow(config).getValue());

        // the reset answer: the row is back to the empty string, so the answer is the empty string, not the mark
        config.resetValue();
        assertEquals("", answerFromRow(config).getValue());
    }

    @Test
    public void theUpdateAndDeleteEventsCarryTheMark() {
        // GlobalConfig has only an update event (no delete); the resource delete event is covered in the
        // resourceconfig suite. R5: the canonical update event carries the mark only, never the clear value.
        config.storeValue = "old";
        config.loadValueFromStore();

        config.updateValue("new");

        UpdateEvent evt = (UpdateEvent) firedData.get(firedData.size() - 1);
        assertEquals(GlobalConfig.SECRET_MARK, evt.getOldValue());
        assertEquals(GlobalConfig.SECRET_MARK, evt.getNewValue());
        assertFalse("old".equals(evt.getOldValue()));
        assertFalse("new".equals(evt.getNewValue()));
    }

    // the platform validator the start installs on a config of the XML (createValidator), driven as an update does
    private static GlobalConfig withPlatformValidator(boolean secret, String regex) throws Exception {
        GlobalConfig c = new GlobalConfig("probe", secret ? "key" : "plain");
        c.setType(String.class.getName());
        c.setSecret(secret);
        c.setValue("");
        c.setDefaultValue(secret ? "" : "0");
        c.setValidatorRegularExpression(regex);
        Class<?> ic = Class.forName("org.zstack.core.config.GlobalConfigFacadeImpl$GlobalConfigInitializer");
        java.lang.reflect.Constructor<?> ctor = ic.getDeclaredConstructor(GlobalConfigFacadeImpl.class);
        ctor.setAccessible(true);
        Object init = ctor.newInstance(new GlobalConfigFacadeImpl());
        java.lang.reflect.Method create = ic.getDeclaredMethod("createValidator", GlobalConfig.class);
        create.setAccessible(true);
        create.invoke(init, c);
        return c;
    }

    @Test
    public void aRefusedSecretValueIsNotInTheError() throws Exception {
        // V: the platform's value-regex validator, refusing a secret value, names the config and the pattern, never
        // the refused value, so the error (the API's answer, logged at WARN) holds no secret
        String err = refusal(withPlatformValidator(true, "[0-9]+"), "s3cr3t");
        assertFalse(err, err.contains("s3cr3t"));
        assertTrue(err, err.contains("probe.key"));

        // pin: an ordinary setting's refusal names the value, as before
        err = refusal(withPlatformValidator(false, "[0-9]+"), "s3cr3t");
        assertTrue(err, err.contains("s3cr3t"));
    }

    @Test
    public void aResetOfAllSettingsClearsTheSecret() {
        // Z: resetting every global setting resets a secret one too — its store row (global) is removed and its
        // platform row goes back to the empty string, leaving nothing to read in clear
        config.updateValue("s3cr3t");
        assertEquals(GlobalConfig.SECRET_MARK, config.rowValue);
        assertEquals("s3cr3t", config.storeValue);

        config.resetValue();

        assertEquals("", config.rowValue);
        assertNull(config.storeValue);
    }

    @Test
    public void theOptionsSaySecret() {
        // the describe API's options tell the page the setting is secret
        assertEquals(Boolean.TRUE, config.getOptions().getSecret());
    }

    @Test
    public void anOrdinarySettingsAnswersAndOptionsAreUnchanged() {
        // pin: an ordinary setting gets no secret flag, so its options answer is byte-for-byte as before
        org.zstack.core.config.schema.GlobalConfig.Config c = new org.zstack.core.config.schema.GlobalConfig.Config();
        c.setCategory("vm");
        c.setName("count");
        c.setValue("3");
        GlobalConfig ordinary = GlobalConfig.valueOf(c);
        ordinary.wire(null, evtf);
        assertNull(ordinary.getOptions());   // no query extension and not secret: null, as before

        GlobalConfigOptions options = new GlobalConfigOptions();
        assertNull(options.getSecret());
        assertFalse(JSONObjectUtil.toJsonString(options).contains("secret"));
    }

    // ---- 25c: L4, the config's own log lines print the mark ----

    // the messages GlobalConfig's logger prints while a call runs, at DEBUG and above
    private static List<String> logsOf(Runnable call) {
        List<String> logged = Collections.synchronizedList(new ArrayList<>());
        String loggerName = GlobalConfig.class.getName();
        org.apache.logging.log4j.core.Logger logger =
                (org.apache.logging.log4j.core.Logger) LogManager.getLogger(loggerName);
        Level level = logger.getLevel();
        Appender appender = new AbstractAppender("test-logs-" + loggerName, null, null, true, Property.EMPTY_ARRAY) {
            @Override
            public void append(LogEvent event) {
                logged.add(event.getMessage().getFormattedMessage());
            }
        };
        appender.start();
        logger.addAppender(appender);
        Configurator.setLevel(loggerName, Level.DEBUG);
        try {
            call.run();
        } finally {
            logger.removeAppender(appender);
            Configurator.setLevel(loggerName, level);
        }
        return logged;
    }

    @Test
    public void theConfigLogLinesPrintTheMark() {
        // L4: the update log line of a secret setting prints the mark, never the clear old or new value
        config.storeValue = "old";
        config.loadValueFromStore();
        List<String> secretLogs = logsOf(() -> config.updateValue("s3cr3t"));
        String updated = secretLogs.stream().filter(l -> l.contains("updated global config")).findFirst()
                .orElseThrow(() -> new AssertionError("no update log line: " + secretLogs));
        assertFalse(updated, updated.contains("s3cr3t"));
        assertFalse(updated, updated.contains("old"));
        // both the old and the new value show the mark
        assertTrue(updated, updated.contains(GlobalConfig.SECRET_MARK + " to " + GlobalConfig.SECRET_MARK));
    }

    // ---- the value stays out of error texts: the config's text and the annotation validators' errors ----

    @Test
    public void theConfigsTextHoldsTheMarkNotTheValue() {
        // toString() is the text of the load-time validation error (validateAll) and of the start's debug lines
        config.updateValue("s3cr3t");
        String text = config.toString();
        assertFalse(text, text.contains("s3cr3t"));
        assertTrue(text, text.contains(GlobalConfig.SECRET_MARK));

        // an unset secret setting prints nothing for its value, not the mark
        Secret unset = new Secret("probe", "key2");
        assertFalse(unset.toString(), unset.toString().contains(GlobalConfig.SECRET_MARK));

        // pin: an ordinary setting's text keeps its value
        org.zstack.core.config.schema.GlobalConfig.Config c = new org.zstack.core.config.schema.GlobalConfig.Config();
        c.setCategory("vm");
        c.setName("count");
        c.setValue("31415");
        assertTrue(GlobalConfig.valueOf(c).toString().contains("31415"));
    }

    static class Annotated {
        @GlobalConfigValidation(validValues = {"a", "b"})
        static GlobalConfig CHOICE = new GlobalConfig("probe", "choice");
        @GlobalConfigValidation(numberLessThan = 10)
        static GlobalConfig NUMBER = new GlobalConfig("probe", "number");
        @GlobalConfigValidation(validValues = {"a", "b"})
        static GlobalConfig PLAIN_CHOICE = new GlobalConfig("probe", "plainChoice");
    }

    // the config the start's link() makes of a definition field and its XML config, with the validators its
    // @GlobalConfigValidation installs
    @SuppressWarnings("unchecked")
    private static GlobalConfig linked(String fieldName, boolean secret) throws Exception {
        java.lang.reflect.Field field = Annotated.class.getDeclaredField(fieldName);
        GlobalConfig old = (GlobalConfig) field.get(null);
        GlobalConfig xml = new GlobalConfig(old.getCategory(), old.getName());
        xml.setType(String.class.getName());
        xml.setSecret(secret);
        xml.setValue("");
        xml.setDefaultValue("");
        Class<?> ic = Class.forName("org.zstack.core.config.GlobalConfigFacadeImpl$GlobalConfigInitializer");
        java.lang.reflect.Constructor<?> ctor = ic.getDeclaredConstructor(GlobalConfigFacadeImpl.class);
        ctor.setAccessible(true);
        Object init = ctor.newInstance(new GlobalConfigFacadeImpl());
        java.lang.reflect.Field xmlConfigs = ic.getDeclaredField("configsFromXml");
        xmlConfigs.setAccessible(true);
        ((Map<String, GlobalConfig>) xmlConfigs.get(init)).put(xml.getIdentity(), xml);
        java.lang.reflect.Method link = ic.getDeclaredMethod("link", java.lang.reflect.Field.class, GlobalConfig.class);
        link.setAccessible(true);
        link.invoke(init, field, old);
        return (GlobalConfig) field.get(null);
    }

    private static String refusal(GlobalConfig c, String value) {
        try {
            c.validate(value);
        } catch (GlobalConfigException e) {
            return e.getMessage();
        }
        throw new AssertionError("the value was not refused");
    }

    @Test
    public void theAnnotationValidatorsNameTheConfigNotTheSecretValue() throws Exception {
        String err = refusal(linked("CHOICE", true), "s3cr3t");
        assertFalse(err, err.contains("s3cr3t"));
        err = refusal(linked("NUMBER", true), "s3cr3t");
        assertFalse(err, err.contains("s3cr3t"));
        err = refusal(linked("NUMBER", true), "31415");
        assertFalse(err, err.contains("31415"));

        // pin: an ordinary setting's refusal still names the refused value, as before
        err = refusal(linked("PLAIN_CHOICE", false), "s3cr3t");
        assertTrue(err, err.contains("s3cr3t"));
    }

    @Test
    public void secretInAPlatformXmlFailsTheStart() {
        // a platform XML or a restart-taking plugin's XML (both loaded at start, hotLoaded=false) is refused
        assertEquals("the config probe.key is declared secret; only a hot-loaded plugin's config may be",
                GlobalConfigFacadeImpl.secretConfigLoadError("probe.key", "java.lang.String", "", "", false));
    }

    @Test
    public void aSecretWithADefaultAValueOrANonStringTypeFailsTheLoad() {
        assertEquals("the config probe.key is declared secret and must be of type java.lang.String",
                GlobalConfigFacadeImpl.secretConfigLoadError("probe.key", "java.lang.Integer", "", "", true));
        String withValue = "the config probe.key is declared secret and may not give a default or a value:"
                + " the package holds them in clear";
        assertEquals(withValue,
                GlobalConfigFacadeImpl.secretConfigLoadError("probe.key", "java.lang.String", "d", "", true));
        assertEquals(withValue,
                GlobalConfigFacadeImpl.secretConfigLoadError("probe.key", "java.lang.String", "", "v", true));
        // a hot-loaded String secret config with no default or value is accepted
        assertNull(GlobalConfigFacadeImpl.secretConfigLoadError("probe.key", "java.lang.String", "", "", true));
    }
}
