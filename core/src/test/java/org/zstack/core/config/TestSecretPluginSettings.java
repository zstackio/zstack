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
import java.util.Arrays;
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

        // the order of the writes: the setting's row lock, the platform's row, the store
        final List<String> writes = new ArrayList<>();

        @Override
        void lockSettingRow() {
            writes.add("lock");
        }

        // whatever the real code decides to write into the platform's row is recorded here
        @Override
        void writeSecretRow(String value) {
            writes.add("row");
            rowValue = value;
        }

        final Map<String, String> resourceStore = new java.util.HashMap<>();   // per-resource store rows
        final List<String[]> resourceRows = new ArrayList<>();   // ResourceConfigVO rows: {uuid, res, type, value}

        @Override
        void writeSecretStoreValue(String resourceUuid, String resourceType, String clearValue) {
            writes.add("store");
            if (resourceUuid == null) {
                storeValue = clearValue;
            } else {
                resourceStore.put(resourceUuid, clearValue);
            }
        }

        @Override
        List<String[]> loadResourceValuesToMove() {
            List<String[]> out = new ArrayList<>();
            for (String[] r : resourceRows) {
                // as the statement selects: neither the mark nor empty
                if (!SECRET_MARK.equals(r[3]) && !r[3].isEmpty()) {
                    out.add(r.clone());
                }
            }
            return out;
        }

        @Override
        void writeResourceRowMark(String rowUuid) {
            for (String[] r : resourceRows) {
                if (r[0].equals(rowUuid)) {
                    r[3] = SECRET_MARK;
                }
            }
        }

        @Override
        String loadRowValue() {
            return rowValue;
        }

        // the rows holding the mark with no store row back to empty, as the real statements do
        @Override
        void writeUnsetRows() {
            writes.add("unset");
            rowValue = "";
            for (String[] r : resourceRows) {
                if (SECRET_MARK.equals(r[3]) && !resourceStore.containsKey(r[1])) {
                    r[3] = "";
                }
            }
        }

        int storeAsked;

        @Override
        boolean hasStoredSecret() {
            storeAsked++;
            return storeValue != null || !resourceStore.isEmpty();
        }

        // a transactional update's row, locked by its caller; what the real code merges into it; the commit
        final GlobalConfigVO lockedVo = new GlobalConfigVO();
        final List<Runnable> afterCommit = new ArrayList<>();

        @Override
        GlobalConfigVO lockedRow() {
            lockedVo.setCategory(getCategory());
            lockedVo.setName(getName());
            lockedVo.setValue(rowValue);
            return lockedVo;
        }

        @Override
        void mergeRow(GlobalConfigVO vo) {
            rowValue = vo.getValue();
        }

        @Override
        void afterCommit(Runnable runnable) {
            afterCommit.add(runnable);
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
    private static GlobalConfigVO answerRow(Secret s) {
        GlobalConfigVO vo = new GlobalConfigVO();
        vo.setCategory(s.getCategory());
        vo.setName(s.getName());
        vo.setValue(s.rowValue);
        return vo;
    }

    private static GlobalConfigInventory answerFromRow(Secret s) {
        return GlobalConfigInventory.valueOf(answerRow(s));
    }

    @Test
    public void aSecretSettingIsAnsweredAsTheMarkByQueryAndZql() {
        config.updateValue("s3cr3t");

        // R1: the query/ZQL answer reads GlobalConfigVO.value, here what the real update path wrote into the row (the
        // double records it, it does not decide it): a condition on the clear value finds no row, the answer is the mark
        List<GlobalConfigVO> rows = Collections.singletonList(answerRow(config));
        assertTrue(rows.stream().noneMatch(r -> "s3cr3t".equals(r.getValue())));
        GlobalConfigInventory inv = GlobalConfigInventory.valueOf(rows.get(0));
        assertEquals(GlobalConfig.SECRET_MARK, inv.getValue());
        assertFalse(inv.toString(), JSONObjectUtil.toJsonString(inv).contains("s3cr3t"));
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

    // ---- before its plugin loads, upgrades that change secrecy, the caller's transaction, the mark ----

    @Test
    public void aMarkWithoutAStoreRowIsNotSet() {
        // the merge put the row's mark into memory; the store holds nothing (a removal kept the platform's row, or an
        // ordinary value was literally the mark); a resource's row holds the mark with no store row, another with one
        config.rowValue = GlobalConfig.SECRET_MARK;
        config.setValue(GlobalConfig.SECRET_MARK);
        config.resourceRows.add(new String[]{"row1", "res1", "VmInstance", GlobalConfig.SECRET_MARK});
        config.resourceRows.add(new String[]{"row2", "res2", "VmInstance", GlobalConfig.SECRET_MARK});
        config.resourceStore.put("res2", "kept");
        config.loadValueFromStore();
        assertEquals("", config.value());
        assertFalse(config.toString().contains(GlobalConfig.SECRET_MARK));
        // the rows say "not set" too, so the APIs and the pages do
        assertEquals("", config.rowValue);
        assertEquals("", config.resourceRows.get(0)[3]);
        assertEquals(GlobalConfig.SECRET_MARK, config.resourceRows.get(1)[3]);
    }

    @Test
    public void theLoadMovesNothingSoAFailedUpgradeLeavesRowsAndStore() {
        // an upgrade declares the ordinary setting probe.key secret; its config load (the same on each node) reads the
        // value from the row as before and writes nothing, so when a later step or a second node fails, the former
        // version (ordinary) loads again on the rows and the store as they were
        config.rowValue = "clearOld";
        config.setValue("clearOld");
        config.resourceRows.add(new String[]{"row1", "res1", "VmInstance", "clearA"});
        config.loadValueFromStore();
        assertEquals("clearOld", config.value());
        assertEquals("clearOld", config.rowValue);
        assertNull(config.storeValue);
        assertEquals("clearA", config.resourceRows.get(0)[3]);
        assertTrue(config.resourceStore.isEmpty());
        assertTrue(config.writes.toString(), config.writes.isEmpty());

        org.zstack.core.config.schema.GlobalConfig.Config c = new org.zstack.core.config.schema.GlobalConfig.Config();
        c.setCategory("probe");
        c.setName("key");
        c.setType(String.class.getName());
        c.setValue("");
        // the store holds no name of the plugin: the former version is not refused
        assertNull(GlobalConfigFacadeImpl.noLongerSecretError(Collections.singletonList(GlobalConfig.valueOf(c)),
                "probe", Collections.emptySet()));
    }

    @Test
    public void theMarkIsRefusedAsASubmittedValue() throws Exception {
        String err = refusal(withPlatformValidator(true, null), GlobalConfig.SECRET_MARK);
        assertTrue(err, err.contains("probe.key"));
        assertFalse(err, err.contains(GlobalConfig.SECRET_MARK));
        // pin: an ordinary setting may hold the text
        withPlatformValidator(false, null).validate(GlobalConfig.SECRET_MARK);
    }

    @Test
    public void anUpdateInTheCallersTransactionKeepsASecretInTheStore() {
        config.storeValue = "old";
        config.loadValueFromStore();
        List<String> seen = new ArrayList<>();
        config.installUpdateExtension((oldConfig, newConfig) -> seen.add(oldConfig.value() + "->" + newConfig.value()));
        System.setProperty("secretTestProp", "SUBSTITUTED");
        try {
            config.updateValueInCurrentTransaction("${secretTestProp}-new");
        } finally {
            System.clearProperty("secretTestProp");
        }

        // in the caller's transaction: the mark into the row, the clear value (not substituted) into the store
        assertEquals(GlobalConfig.SECRET_MARK, config.rowValue);
        assertEquals("${secretTestProp}-new", config.storeValue);
        assertTrue(seen.isEmpty());
        // after the commit: the clear value in memory and for the listeners, the event carries the mark
        config.afterCommit.forEach(Runnable::run);
        assertEquals("${secretTestProp}-new", config.value());
        assertEquals(Collections.singletonList("old->${secretTestProp}-new"), seen);
        UpdateEvent evt = (UpdateEvent) firedData.get(firedData.size() - 1);
        assertEquals(GlobalConfig.SECRET_MARK, evt.getNewValue());
        assertEquals(GlobalConfig.SECRET_MARK, evt.getOldValue());
    }

    @Test
    public void theMoveAsTheLastStepMovesEveryValueOfThePlugin() {
        // the rows as an ordinary setting left them: the global value and two resources' values in clear, a third
        // resource already holding the mark with its store row, a fourth empty (not set: not moved)
        config.rowValue = "clearG";
        config.resourceRows.add(new String[]{"row1", "res1", "VmInstance", "clearA"});
        config.resourceRows.add(new String[]{"row2", "res2", "VmInstance", "clearB"});
        config.resourceRows.add(new String[]{"row3", "res3", "VmInstance", GlobalConfig.SECRET_MARK});
        config.resourceRows.add(new String[]{"row4", "res4", "VmInstance", ""});
        config.resourceStore.put("res3", "kept");
        Secret other = new Secret("probe", "key2");
        other.wire(null, evtf);
        other.rowValue = "clearH";

        MoveFacade facade = new MoveFacade(config, other);
        facade.moveSecretValues("probe");

        // one transaction for all of the plugin's settings
        assertEquals(1, facade.transactions);
        assertEquals("clearG", config.storeValue);
        assertEquals(GlobalConfig.SECRET_MARK, config.rowValue);
        assertEquals("clearA", config.resourceStore.get("res1"));
        assertEquals("clearB", config.resourceStore.get("res2"));
        assertEquals("kept", config.resourceStore.get("res3"));
        assertFalse(config.resourceStore.containsKey("res4"));
        assertEquals("", config.resourceRows.get(3)[3]);
        assertEquals("clearH", other.storeValue);
        assertEquals(GlobalConfig.SECRET_MARK, other.rowValue);

        // a row holding the mark (already moved) or nothing is left alone
        Secret again = new Secret("probe", "key3");
        again.wire(null, evtf);
        again.storeValue = "kept";
        again.rowValue = GlobalConfig.SECRET_MARK;
        again.moveValuesIntoStore();
        assertEquals("kept", again.storeValue);
        again.rowValue = "";
        again.moveValuesIntoStore();
        assertEquals("kept", again.storeValue);
    }

    @Test
    public void aFailureInTheMoveMovesNoneAndFailsTheStep() throws Exception {
        // the second setting's move fails: the failure leaves the one transaction (rolled back by the database, the
        // double keeps what the first wrote only inside it), and the coordinator's last step reports it
        Secret failing = new Secret("probe", "key2") {
            @Override
            String loadRowValue() {
                throw new RuntimeException("database error");
            }
        };
        config.rowValue = "clearG";
        MoveFacade facade = new MoveFacade(config, failing);
        try {
            facade.moveSecretValues("probe");
            throw new AssertionError("the failure did not leave the move");
        } catch (RuntimeException e) {
            assertEquals("database error", e.getMessage());
        }
        assertEquals(1, facade.transactions);
        assertNull(facade.committed);
    }

    // GlobalConfigFacadeImpl whose plugin "probe" declared the given secret configs; its transaction counts and records
    // what committed (null after a failure)
    static class MoveFacade extends GlobalConfigFacadeImpl {
        int transactions;
        String committed;

        @SuppressWarnings("unchecked")
        MoveFacade(GlobalConfig... configs) throws RuntimeException {
            java.util.Set<String> ids = new java.util.HashSet<>();
            for (GlobalConfig c : configs) {
                getAllConfig().put(c.getIdentity(), c);
                ids.add(c.getIdentity());
            }
            try {
                java.lang.reflect.Field f = GlobalConfigFacadeImpl.class.getDeclaredField("pluginConfigs");
                f.setAccessible(true);
                ((Map<String, java.util.Set<String>>) f.get(this)).put("probe", ids);
            } catch (ReflectiveOperationException e) {
                throw new RuntimeException(e);
            }
        }

        @Override
        void inOneTransaction(Runnable runnable) {
            transactions++;
            runnable.run();
            committed = "yes";
        }
    }

    @Test
    public void aSettingWithStoredSecretsAndNoDefinitionTakesNoValue() {
        // a setting the node knows from its row alone (uninstalled with its data kept, or no longer declared by the
        // loaded version) while the store holds its values
        Secret row = new Secret("probe", "gone");
        row.wire(null, evtf);
        row.setSecret(false);
        row.setUndefined(true);
        row.setValue(GlobalConfig.SECRET_MARK);
        row.rowValue = GlobalConfig.SECRET_MARK;
        row.storeValue = "kept";

        for (Runnable write : Arrays.<Runnable>asList(() -> row.updateValue("typed-secret-1"),
                () -> row.updateValueInCurrentTransaction("typed-secret-1"))) {
            try {
                write.run();
                throw new AssertionError("a value was taken");
            } catch (GlobalConfigException e) {
                assertTrue(e.getMessage(), e.getMessage().contains("probe.gone"));
                assertFalse(e.getMessage(), e.getMessage().contains("typed-secret-1"));
            }
        }
        assertEquals(GlobalConfig.SECRET_MARK, row.rowValue);
        assertEquals("kept", row.storeValue);
        assertTrue(firedData.isEmpty());

        // an empty value only removes: the store row goes with the row's content, no event shows anything
        row.updateValue("");
        assertNull(row.storeValue);
        assertEquals("", row.rowValue);
        assertEquals("", row.value());

        // the same in the caller's transaction
        Secret again = new Secret("probe", "gone2");
        again.wire(null, evtf);
        again.setSecret(false);
        again.setUndefined(true);
        again.rowValue = GlobalConfig.SECRET_MARK;
        again.storeValue = "kept";
        again.updateValueInCurrentTransaction("");
        assertNull(again.storeValue);
        assertEquals("", again.rowValue);

        // a config with a definition asks nothing of the store
        Secret defined = new Secret("vm", "count");
        defined.setSecret(false);
        assertFalse(defined.refusesValue("3"));
        assertEquals(0, defined.storeAsked);
    }

    @Test
    public void aSecretSettingTurnedOrdinaryFailsTheLoad() {
        org.zstack.core.config.schema.GlobalConfig.Config c = new org.zstack.core.config.schema.GlobalConfig.Config();
        c.setCategory("probe");
        c.setName("key");
        c.setType(String.class.getName());
        c.setValue("");
        GlobalConfig ordinaryNow = GlobalConfig.valueOf(c);
        List<GlobalConfig> configs = Collections.singletonList(ordinaryNow);

        String err = GlobalConfigFacadeImpl.noLongerSecretError(configs, "probe", Collections.singleton("key"));
        assertNotNull(err);
        assertTrue(err, err.contains("probe.key"));
        // no secret value stored, or still declared secret: the load goes on
        assertNull(GlobalConfigFacadeImpl.noLongerSecretError(configs, "probe", Collections.emptySet()));
        assertNull(GlobalConfigFacadeImpl.noLongerSecretError(Collections.singletonList(config), "probe",
                Collections.singleton("key")));
    }

    // GlobalConfigFacadeImpl with the installed plugins of the platform's plugin table stood in for
    static class Facade extends GlobalConfigFacadeImpl {
        final java.util.Set<String> installed = new java.util.HashSet<>();
        int asked;

        @Override
        protected java.util.Set<String> installedPluginIds() {
            asked++;
            return installed;
        }
    }

    static class Counting extends GlobalConfig {
        int resets;

        Counting(String category, String name) {
            super(category, name);
        }

        @Override
        public void resetValue() {
            resets++;
        }
    }

    @SuppressWarnings("unchecked")
    private static <T> T field(Object o, String name) throws Exception {
        java.lang.reflect.Field f = GlobalConfigFacadeImpl.class.getDeclaredField(name);
        f.setAccessible(true);
        return (T) f.get(o);
    }

    @Test
    public void aSettingOfAPluginNotLoadedIsNotWritten() throws Exception {
        Facade facade = new Facade();
        facade.installed.add("probe");
        // probe.key: taken from its database row alone at start, its plugin installed but not loaded
        Counting pluginRow = new Counting("probe", "key");
        Counting pluginRow2 = new Counting("probe", "key2");
        Counting platform = new Counting("vm", "count");
        facade.getAllConfig().put(pluginRow.getIdentity(), pluginRow);
        facade.getAllConfig().put(pluginRow2.getIdentity(), pluginRow2);
        facade.getAllConfig().put(platform.getIdentity(), platform);
        java.util.Set<String> undefined = field(facade, "undefinedAtStart");
        undefined.add(pluginRow.getIdentity());
        undefined.add(pluginRow2.getIdentity());

        assertEquals("probe", facade.notLoadedPluginOf(pluginRow));
        // a platform setting asks nothing of the plugin table and is written as before
        facade.asked = 0;
        assertNull(facade.notLoadedPluginOf(platform));
        assertEquals(0, facade.asked);

        // a reset of all settings skips it and says so, reading the plugin table once
        facade.asked = 0;
        List<String> logs = facadeLogsOf(() -> facade.resetAll(null));
        assertEquals(1, facade.asked);
        assertEquals(0, pluginRow.resets);
        assertEquals(0, pluginRow2.resets);
        assertEquals(1, platform.resets);
        assertTrue(logs.toString(), logs.stream().anyMatch(l -> l.contains("probe.key") && l.contains("not loaded")));

        // once the plugin is loaded, or when it is not installed, the row is an ordinary one again
        Map<String, java.util.Set<String>> loaded = field(facade, "pluginConfigs");
        loaded.put("probe", Collections.emptySet());
        assertNull(facade.notLoadedPluginOf(pluginRow));
        loaded.clear();
        facade.installed.clear();
        assertNull(facade.notLoadedPluginOf(pluginRow));
    }

    private static List<String> facadeLogsOf(Runnable call) {
        List<String> logged = Collections.synchronizedList(new ArrayList<>());
        String loggerName = GlobalConfigFacadeImpl.class.getName();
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

    // ---- one store row per secret setting ----

    @Test
    public void theStoreKeysAGlobalValueSoItIsUnique() throws Exception {
        // the unique key binds (category, name, resourceKey): resourceKey is never NULL, the empty string for the
        // global value, so a second global row of the same setting is impossible (a NULL resourceUuid binds nothing)
        javax.persistence.Table table = PluginSecretConfigVO.class.getAnnotation(javax.persistence.Table.class);
        assertEquals(Arrays.asList("category", "name", "resourceKey"),
                Arrays.asList(table.uniqueConstraints()[0].columnNames()));
        java.lang.reflect.Method prePersist = Arrays.stream(PluginSecretConfigVO.class.getDeclaredMethods())
                .filter(m -> m.isAnnotationPresent(javax.persistence.PrePersist.class)).findFirst()
                .orElseThrow(() -> new AssertionError("no @PrePersist"));
        prePersist.setAccessible(true);
        java.lang.reflect.Field key = PluginSecretConfigVO.class.getDeclaredField("resourceKey");
        key.setAccessible(true);

        PluginSecretConfigVO global = new PluginSecretConfigVO();
        prePersist.invoke(global);
        assertEquals("", key.get(global));
        PluginSecretConfigVO perResource = new PluginSecretConfigVO();
        perResource.setResourceUuid("res1");
        prePersist.invoke(perResource);
        assertEquals("res1", key.get(perResource));

        // the table the upgrade creates says the same
        String sql = new String(java.nio.file.Files.readAllBytes(java.nio.file.Paths.get(
                "../conf/db/upgrade/V5.5.48.5__schema.sql")), java.nio.charset.StandardCharsets.UTF_8);
        assertTrue(sql, sql.matches("(?s).*`resourceKey`\\s+VARCHAR\\(32\\)\\s+NOT NULL.*"));
        assertTrue(sql, sql.contains("UNIQUE (`category`, `name`, `resourceKey`)"));
        assertFalse(sql, sql.contains("UNIQUE (`category`, `name`, `resourceUuid`)"));
    }

    @Test
    public void aSecretWriteLocksItsSettingBeforeTheStore() {
        // two nodes writing the same setting at once are serialized by the lock on its GlobalConfigVO row, taken
        // first in the write's transaction, so the second finds the first's store row instead of adding another
        config.updateValue("s3cr3t");
        assertEquals("lock", config.writes.get(0));
        config.writes.clear();
        config.resetValue();
        assertEquals("lock", config.writes.get(0));
        config.writes.clear();
        config.rowValue = "clear";
        config.moveValuesIntoStore();
        assertEquals("lock", config.writes.get(0));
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
