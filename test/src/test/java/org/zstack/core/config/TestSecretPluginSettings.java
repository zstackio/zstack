package org.zstack.core.config;

import org.apache.logging.log4j.Level;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.core.Appender;
import org.apache.logging.log4j.core.LogEvent;
import org.apache.logging.log4j.core.appender.AbstractAppender;
import org.apache.logging.log4j.core.config.Configurator;
import org.apache.logging.log4j.core.config.Property;
import org.junit.Before;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;
import org.springframework.transaction.annotation.Transactional;
import org.zstack.core.cloudbus.AbstractEventFacadeCallback;
import org.zstack.core.cloudbus.AutoOffEventCallback;
import org.zstack.core.cloudbus.EventCallback;
import org.zstack.core.cloudbus.EventFacade;
import org.zstack.core.cloudbus.EventRunnable;
import org.zstack.core.config.GlobalConfigCanonicalEvents.UpdateEvent;
import org.zstack.core.convert.PasswordConverter;

import javax.persistence.Convert;
import javax.xml.bind.JAXBContext;
import java.io.File;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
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
import static org.junit.Assert.assertSame;
import static org.junit.Assert.assertThrows;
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
            return storeRead();
        }

        // the global store row as this double keeps it; another node's double may share one
        String storeRead() {
            return storeValue;
        }

        void storeWrite(String value) {
            storeValue = value;
        }

        // the store row is written by the real code, in the transaction this stand-in opens and holds
        final OneTransactionStore db = new OneTransactionStore(key -> storeRead(), (key, value) -> storeWrite(value));

        @Override
        void wire(org.zstack.core.db.DatabaseFacade dbf, EventFacade evtf) {
            super.wire(db.dbf(), evtf);
        }

        @Override
        void inOneTransaction(Runnable runnable) {
            db.inTransaction(runnable);
        }

        // Platform, which makes uuids, is not started in a unit test
        @Override
        String newStoreRowUuid() {
            return "storeRowUuid";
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

        // as the statement counts: per-resource rows neither empty nor the mark, with no store row
        @Override
        long countOrdinaryResourceValues() {
            return resourceRows.stream().filter(r -> !SECRET_MARK.equals(r[3]) && !r[3].isEmpty()
                    && !resourceStore.containsKey(r[1])).count();
        }

        @Override
        String loadRowValue() {
            return rowValue;
        }

        // the per-resource rows holding the mark with no store row back to empty, as the real statement does
        @Override
        void healResourceRows() {
            writes.add("heal");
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
            storeWrite(null);
        }

        // no management node id is loaded in a unit test; the fired path is irrelevant to these assertions
        @Override
        String makeUpdateEventPath() {
            return "test:update:" + getCategory() + ":" + getName();
        }
    }

    /**
     * The store's rows (PluginSecretConfigVO, by resourceKey) as the database treats the writes of a transaction a
     * caller opened: the transaction's entity manager reads a row locked (SELECT ... FOR UPDATE; under READ COMMITTED
     * a row that does not exist locks nothing) and writes in that transaction. A DatabaseFacade write (persist,
     * update, remove, ...) runs in a transaction of its own (REQUIRES_NEW): while the caller's transaction is open it
     * waits on a row that transaction locked and fails as MySQL does after its lock wait (here at once, with the
     * PessimisticLockException); on any other row it commits apart from its caller, and the test fails when the
     * caller's transaction ends, as a later failure of the caller would leave that row behind.
     */
    static class OneTransactionStore {
        private final java.util.function.Function<String, String> read;
        private final java.util.function.BiConsumer<String, String> write;
        private int depth;
        private final java.util.Set<String> locked = new java.util.HashSet<>();
        private final List<String> committedApart = new ArrayList<>();
        private final javax.persistence.EntityManager em;
        private final org.zstack.core.db.DatabaseFacade dbf;

        // read: the clear value of a resourceKey, null when no row; write: a resourceKey's value, null removes the row
        OneTransactionStore(java.util.function.Function<String, String> read,
                            java.util.function.BiConsumer<String, String> write) {
            this.read = read;
            this.write = write;
            this.em = proxy(javax.persistence.EntityManager.class, this::entityManagerCall);
            this.dbf = proxy(org.zstack.core.db.DatabaseFacade.class, this::databaseFacadeCall);
            quietEncryptColumnAspect();
        }

        org.zstack.core.db.DatabaseFacade dbf() {
            return dbf;
        }

        // the caller's transaction; a nested one joins it. A started platform asks its own manager for one as well
        @Transactional
        void inTransaction(Runnable runnable) {
            depth++;
            try {
                runnable.run();
            } finally {
                if (--depth == 0) {
                    locked.clear();
                }
            }
            if (depth == 0 && !committedApart.isEmpty()) {
                String ops = committedApart.toString();
                committedApart.clear();
                throw new AssertionError("DatabaseFacade " + ops + " committed a store row in a transaction of its own,"
                        + " apart from its caller's");
            }
        }

        private static String key(Object entity) {
            String resourceUuid = ((PluginSecretConfigVO) entity).getResourceUuid();
            return resourceUuid == null ? "" : resourceUuid;
        }

        private void requireTransaction(String what) {
            if (depth == 0) {
                throw new javax.persistence.TransactionRequiredException(what + " needs a transaction");
            }
        }

        private Object databaseFacadeCall(java.lang.reflect.Method m, Object[] args) {
            switch (m.getName()) {
                case "getEntityManager":
                    return em;
                case "persist":
                case "persistAndRefresh":
                case "update":
                case "updateAndRefresh":
                case "remove":
                    String key = key(args[0]);
                    if (depth > 0) {
                        if (locked.contains(key)) {
                            throw new javax.persistence.PessimisticLockException("Lock wait timeout exceeded;"
                                    + " DatabaseFacade." + m.getName() + " runs in a transaction of its own and waits"
                                    + " on the store row its caller's open transaction locked");
                        }
                        committedApart.add(m.getName());
                    }
                    write.accept(key, "remove".equals(m.getName()) ? null
                            : ((PluginSecretConfigVO) args[0]).getValue());
                    return args[0];
                default:
                    throw new UnsupportedOperationException("DatabaseFacade." + m.getName());
            }
        }

        private Object entityManagerCall(java.lang.reflect.Method m, Object[] args) {
            switch (m.getName()) {
                case "createQuery":
                    if (!((String) args[0]).contains("PluginSecretConfigVO")) {
                        throw new UnsupportedOperationException("a query of " + args[0]);
                    }
                    return query();
                case "persist":
                    requireTransaction("persist");
                    if (read.apply(key(args[0])) != null) {
                        throw new javax.persistence.EntityExistsException("a second store row of " + key(args[0]));
                    }
                    write.accept(key(args[0]), ((PluginSecretConfigVO) args[0]).getValue());
                    return null;
                case "merge":
                    requireTransaction("merge");
                    write.accept(key(args[0]), ((PluginSecretConfigVO) args[0]).getValue());
                    return args[0];
                default:
                    throw new UnsupportedOperationException("EntityManager." + m.getName());
            }
        }

        private javax.persistence.TypedQuery<?> query() {
            Map<String, Object> params = new java.util.HashMap<>();
            javax.persistence.LockModeType[] lock = {javax.persistence.LockModeType.NONE};
            javax.persistence.TypedQuery<?>[] self = new javax.persistence.TypedQuery<?>[1];
            self[0] = proxy(javax.persistence.TypedQuery.class, (m, args) -> {
                switch (m.getName()) {
                    case "setParameter":
                        params.put((String) args[0], args[1]);
                        return self[0];
                    case "setLockMode":
                        lock[0] = (javax.persistence.LockModeType) args[0];
                        return self[0];
                    case "getResultList":
                        String key = (String) params.get("key");
                        if (lock[0] == javax.persistence.LockModeType.PESSIMISTIC_WRITE) {
                            requireTransaction("a locked read");
                        }
                        String value = read.apply(key);
                        if (value == null) {
                            return Collections.emptyList();
                        }
                        if (lock[0] == javax.persistence.LockModeType.PESSIMISTIC_WRITE) {
                            locked.add(key);
                        }
                        PluginSecretConfigVO vo = new PluginSecretConfigVO();
                        vo.setCategory((String) params.get("category"));
                        vo.setName((String) params.get("name"));
                        vo.setResourceUuid(key.isEmpty() ? null : key);
                        vo.setValue(value);
                        return Collections.singletonList(vo);
                    default:
                        throw new UnsupportedOperationException("TypedQuery." + m.getName());
                }
            });
            return self[0];
        }

        @SuppressWarnings("unchecked")
        private static <T> T proxy(Class<T> type,
                                   java.util.function.BiFunction<java.lang.reflect.Method, Object[], Object> calls) {
            return (T) java.lang.reflect.Proxy.newProxyInstance(type.getClassLoader(), new Class<?>[]{type},
                    (p, m, args) -> {
                        switch (m.getName()) {
                            case "toString":
                                return "stand-in " + type.getSimpleName();
                            case "hashCode":
                                return System.identityHashCode(p);
                            case "equals":
                                return p == args[0];
                            default:
                                return calls.apply(m, args);
                        }
                    });
        }

        // EncryptColumnAspect runs after every EntityManager persist and merge and asks the platform's plugin registry,
        // which a unit test has not got: an empty one stands in
        private static void quietEncryptColumnAspect() {
            try {
                java.lang.reflect.Field f = org.zstack.core.aspect.EncryptColumnAspect.class
                        .getDeclaredField("pluginRegistry");
                f.setAccessible(true);
                Object aspect = org.zstack.core.aspect.EncryptColumnAspect.aspectOf();
                if (f.get(aspect) == null) {
                    f.set(aspect, proxy(org.zstack.core.componentloader.PluginRegistry.class, (m, args) -> {
                        if ("getExtensionList".equals(m.getName())) {
                            return Collections.emptyList();
                        }
                        throw new UnsupportedOperationException("PluginRegistry." + m.getName());
                    }));
                }
            } catch (ReflectiveOperationException e) {
                throw new AssertionError(e);
            }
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
    public void aSecondNodeReadsAClearedSecretAsEmpty() {
        // node 1 cleared or reset the value: the store holds no row; node 2 had the old clear value
        config.storeValue = "old";
        config.loadValueFromStore();
        config.storeValue = null;
        List<String> seen = new ArrayList<>();
        // a plugin's validator and listener that use the new value as a string
        config.installValidateExtension((category, name, oldValue, newValue) -> seen.add("valid:" + newValue.length()));
        config.installUpdateExtension((oldConfig, newConfig) -> seen.add(oldConfig.value() + "->" + newConfig.value()));

        config.applyRemoteUpdate();

        // the empty string, as node 1 and a node that loads later hold, never null
        assertEquals("", config.value());
        assertEquals(Arrays.asList("valid:0", "old->"), seen);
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

    // ---- a value pattern declared in XML: applied to a plugin's settings, a platform XML's left as upstream ----

    @Rule
    public TemporaryFolder tmp = new TemporaryFolder();

    // a plugin's classes/globalConfig XML declaring one setting of the category probe
    private File pluginXml(String name, String defaultValue, boolean secret, String regex) throws Exception {
        File f = tmp.newFile(name + ".xml");
        String xml = "<?xml version=\"1.0\" encoding=\"UTF-8\"?>\n"
                + "<globalConfig xmlns=\"http://zstack.org/schema/zstack\"><config>"
                + "<category>probe</category><name>" + name + "</name><type>java.lang.String</type>"
                + (defaultValue == null ? "" : "<defaultValue>" + defaultValue + "</defaultValue>")
                + (secret ? "<secret>true</secret>" : "")
                + "<validatorRegularExpression>" + regex + "</validatorRegularExpression>"
                + "</config></globalConfig>";
        Files.write(f.toPath(), xml.getBytes(StandardCharsets.UTF_8));
        return f;
    }

    // the config loader of a feature plugin's load (pluginId) or of the node's start (null)
    private static Object initializer(String pluginId) throws Exception {
        return initializer(new GlobalConfigFacadeImpl(), pluginId);
    }

    private static Object initializer(GlobalConfigFacadeImpl facade, String pluginId) throws Exception {
        Class<?> ic = Class.forName("org.zstack.core.config.GlobalConfigFacadeImpl$GlobalConfigInitializer");
        java.lang.reflect.Field context = GlobalConfigFacadeImpl.class.getDeclaredField("context");
        context.setAccessible(true);
        context.set(facade, JAXBContext.newInstance("org.zstack.core.config.schema"));
        if (pluginId == null) {
            java.lang.reflect.Constructor<?> ctor = ic.getDeclaredConstructor(GlobalConfigFacadeImpl.class);
            ctor.setAccessible(true);
            return ctor.newInstance(facade);
        }
        java.lang.reflect.Constructor<?> ctor = ic.getDeclaredConstructor(GlobalConfigFacadeImpl.class, String.class,
                List.class, java.util.Collection.class, List.class);
        ctor.setAccessible(true);
        return ctor.newInstance(facade, pluginId, Collections.emptyList(), Collections.emptyList(),
                Collections.emptyList());
    }

    private static Object step(Object init, String method, Object... args) throws Exception {
        for (java.lang.reflect.Method m : init.getClass().getDeclaredMethods()) {
            if (m.getName().equals(method) && m.getParameterCount() == args.length) {
                m.setAccessible(true);
                try {
                    return m.invoke(init, args);
                } catch (java.lang.reflect.InvocationTargetException e) {
                    if (e.getCause() instanceof Error) {
                        throw (Error) e.getCause();
                    }
                    throw (Exception) e.getCause();
                }
            }
        }
        throw new NoSuchMethodException(method);
    }

    // the configs a load makes of these XML files, through the checks it runs before it writes anything: each file
    // parsed, the validators installed, the values of the XML checked
    private static Map<String, GlobalConfig> loaded(Object init, File... files) throws Exception {
        for (File f : files) {
            step(init, "parseConfig", f);
        }
        step(init, "createValidatorForBothXmlAndDatabase");
        step(init, "validateConfigFromXml");
        return configs(init);
    }

    @SuppressWarnings("unchecked")
    private static Map<String, GlobalConfig> configs(Object init) throws Exception {
        java.lang.reflect.Field configs = init.getClass().getDeclaredField("configsFromXml");
        configs.setAccessible(true);
        return (Map<String, GlobalConfig>) configs.get(init);
    }

    @Test
    public void aPatternInAPluginsXmlChecksItsOrdinarySetting() throws Exception {
        GlobalConfig c = loaded(initializer("probe"), pluginXml("plain", "trialmark-0", false,
                "^trialmark-[0-9]+$")).get("probe.plain");
        c.validate("trialmark-42");
        String err = refusal(c, "trialrefused-42");
        // the refusal of a pattern declared by annotation, naming the ordinary value as before
        assertTrue(err, err.contains("trialrefused-42") && err.contains("^trialmark-[0-9]+$"));
    }

    @Test
    public void aPatternInAPluginsXmlChecksItsSecretSettingWithoutQuotingTheValue() throws Exception {
        GlobalConfig c = loaded(initializer("probe"), pluginXml("key", null, true,
                "^trialmark-[0-9a-f]{20}$")).get("probe.key");
        c.validate("trialmark-0123456789abcdef0123");
        String err = refusal(c, "trialrefused-0123456789abcdef0123");
        assertEquals(GlobalConfigFacadeImpl.secretRegexMismatchError("probe", "key", "^trialmark-[0-9a-f]{20}$"), err);
        assertFalse(err, err.contains("trialrefused"));
        // the mark is still refused as what the setting answers
        err = refusal(c, GlobalConfig.SECRET_MARK);
        assertTrue(err, err.contains("is the mark the setting answers"));
    }

    @Test
    public void aPatternInAPlatformXmlStaysUnappliedAsUpstream() throws Exception {
        // upstream's primaryStorage.xml declares ^/(.*) for a setting whose default is 86400: the start loads it,
        // its value kept, and the setting takes what it takes today
        Map<String, GlobalConfig> configs = loaded(initializer(null),
                new File("../conf/globalConfig/primaryStorage.xml"),
                new File("../conf/globalConfig/nfsPrimaryStorage.xml"));
        GlobalConfig interval = configs.get("primaryStorage.imageCache.garbageCollector.interval");
        assertEquals("86400", interval.value());
        interval.validate("86400");
        interval.validate("3600");
        GlobalConfig mountBase = configs.get("nfsPrimaryStorage.mount.base");
        assertEquals("/opt/zstack/nfsprimarystorage", mountBase.value());
        mountBase.validate("/mnt/nfs");
        mountBase.validate("relative/nfs");
    }

    @Test
    public void aPluginWhoseValueDoesNotMatchItsPatternIsRefusedNamingTheSetting() throws Exception {
        // its own default: the load is refused before anything is written, the text naming the setting
        File xml = pluginXml("interval", "86400", false, "^/(.*)");
        Exception e = assertThrows(GlobalConfigException.class, () -> loaded(initializer("probe"), xml));
        assertTrue(e.getMessage(), e.getMessage().contains("category:probe, name:interval"));

        // a value stored by a version without the pattern: refused as for a pattern declared by annotation, by the
        // check of the merged values; a secret's text names no value
        Object init = initializer("probe");
        Map<String, GlobalConfig> configs = loaded(init, pluginXml("key", null, true, "^trialmark-[0-9]+$"),
                pluginXml("plain", "trialmark-0", false, "^trialmark-[0-9]+$"));
        configs.get("probe.key").setValue("stored-before");
        e = assertThrows(IllegalArgumentException.class, () -> step(init, "validateAll"));
        assertTrue(e.getMessage(), e.getMessage().contains("\"name\":\"key\""));
        assertFalse(e.getMessage(), e.getMessage().contains("stored-before"));
        assertFalse(e.getCause().getMessage(), e.getCause().getMessage().contains("stored-before"));
        configs.get("probe.key").setValue("trialmark-1");
        configs.get("probe.plain").setValue("stored-before");
        e = assertThrows(IllegalArgumentException.class, () -> step(init, "validateAll"));
        assertTrue(e.getMessage(), e.getMessage().contains("\"name\":\"plain\""));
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
        // a plugin's definition fields of a secret and an ordinary setting, as a plugin declares them: no validation
        static GlobalConfig UNVALIDATED_SECRET = new GlobalConfig("probe", "unvalidatedSecret");
        static GlobalConfig UNVALIDATED_PLAIN = new GlobalConfig("probe", "unvalidatedPlain");
        @GlobalConfigValidation(inNumberRange = {1, 5})
        static GlobalConfig PLATFORM_RANGE = new GlobalConfig("vm", "range");
    }

    @Test
    public void theOptionsOfASettingWhoseFieldHasNoValidationAnswer() throws Exception {
        // a secret setting declared in a plugin's XML, its definition field without @GlobalConfigValidation
        GlobalConfigOptions options = linked("UNVALIDATED_SECRET", true).getOptions();
        assertEquals(Boolean.TRUE, options.getSecret());
        assertNull(options.getValidValue());
        // an ordinary one: no options, as a setting no definition field links
        assertNull(linked("UNVALIDATED_PLAIN", false).getOptions());

        // pins: an ordinary plugin setting and a platform setting with validation answer as before, not secret
        GlobalConfigOptions choice = linked("PLAIN_CHOICE", false).getOptions();
        assertEquals(Arrays.asList("a", "b"), choice.getValidValue());
        assertNull(choice.getSecret());
        GlobalConfigOptions range = linked("PLATFORM_RANGE", false).getOptions();
        assertEquals(Long.valueOf(1), range.getNumberGreaterThanOrEqual());
        assertEquals(Long.valueOf(5), range.getNumberLessThanOrEqual());
        assertNull(range.getSecret());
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
        // under the setting's lock
        assertEquals("lock", config.writes.get(0));
    }

    @Test
    public void theWriteBackOfAMarkChecksTheStoreUnderTheLockAndHealsResourcesOnTheirOwn() {
        // another node set the value after this one merged the row: the store holds it, the row keeps the mark
        config.rowValue = GlobalConfig.SECRET_MARK;
        config.setValue(GlobalConfig.SECRET_MARK);
        config.storeValue = "set-meanwhile";
        config.loadValueFromStore();
        assertEquals(GlobalConfig.SECRET_MARK, config.rowValue);
        assertEquals("set-meanwhile", config.value());

        // the global row holds no mark: a per-resource mark with no store row is healed all the same
        Secret other = new Secret("probe", "key2");
        other.wire(null, evtf);
        other.rowValue = "";
        other.resourceRows.add(new String[]{"row1", "res1", "VmInstance", GlobalConfig.SECRET_MARK});
        other.loadValueFromStore();
        assertEquals("", other.resourceRows.get(0)[3]);
        assertEquals("", other.rowValue);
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
            config.db.inTransaction(() -> config.updateValueInCurrentTransaction("${secretTestProp}-new"));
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
    public void aSecretIsSetReplacedClearedAndSetAgainInItsCallersTransaction() {
        // every store write is made in the transaction that locked the setting and writes its row: the insert, the
        // replace of a row that transaction read locked, the delete
        config.updateValue("first");
        assertEquals("first", config.storeValue);
        assertEquals(GlobalConfig.SECRET_MARK, config.rowValue);

        config.updateValue("second");
        assertEquals("second", config.storeValue);
        assertEquals("second", config.value());

        config.updateValue("");
        assertNull(config.storeValue);
        assertEquals("", config.rowValue);

        config.updateValue("third");
        assertEquals("third", config.storeValue);
        assertEquals(GlobalConfig.SECRET_MARK, config.rowValue);

        // the same in a caller's own transaction
        config.db.inTransaction(() -> config.updateValueInCurrentTransaction("fourth"));
        assertEquals("fourth", config.storeValue);
    }

    @Test
    public void aVersionDeclaringSecretASettingWithAnOrdinaryValueIsRefused() {
        // the global row holds an ordinary value: refused, naming the setting and the ways on, nothing written
        config.rowValue = "clearOld";
        String err = GlobalConfigFacadeImpl.turnedSecretError(Collections.singletonList(config), "probe");
        assertNotNull(err);
        assertTrue(err, err.contains("probe.key"));
        assertFalse(err, err.contains("clearOld"));
        assertTrue(err, err.contains("empty its global value and each per-resource value")
                && err.contains("new secret setting"));
        assertTrue(config.writes.toString(), config.writes.isEmpty());
        assertEquals("clearOld", config.rowValue);
        assertNull(config.storeValue);

        // only a per-resource row holds one: refused too
        config.rowValue = "";
        config.resourceRows.add(new String[]{"row1", "res1", "VmInstance", "clearA"});
        assertNotNull(GlobalConfigFacadeImpl.turnedSecretError(Collections.singletonList(config), "probe"));

        // empty values and the mark (with or without a store row) are no ordinary values: accepted
        config.resourceRows.clear();
        config.resourceRows.add(new String[]{"row1", "res1", "VmInstance", ""});
        config.resourceRows.add(new String[]{"row2", "res2", "VmInstance", GlobalConfig.SECRET_MARK});
        assertNull(GlobalConfigFacadeImpl.turnedSecretError(Collections.singletonList(config), "probe"));
        config.rowValue = GlobalConfig.SECRET_MARK;
        assertNull(GlobalConfigFacadeImpl.turnedSecretError(Collections.singletonList(config), "probe"));
        config.storeValue = "kept";
        assertNull(GlobalConfigFacadeImpl.turnedSecretError(Collections.singletonList(config), "probe"));
        assertTrue(config.writes.toString(), config.writes.isEmpty());
    }

    @Test
    public void theWayOutTheTurnedSecretRefusalNamesMakesTheLoadPass() {
        // the steps the text names, done with the former (ordinary) version: empty the global value, empty or delete
        // each per-resource value; then this version loads
        config.rowValue = "clearOld";
        config.resourceRows.add(new String[]{"row1", "res1", "VmInstance", "clearA"});
        config.resourceRows.add(new String[]{"row2", "res2", "VmInstance", "clearB"});
        assertNotNull(GlobalConfigFacadeImpl.turnedSecretError(Collections.singletonList(config), "probe"));
        config.rowValue = "";
        config.resourceRows.get(0)[3] = "";
        config.resourceRows.remove(1);
        assertNull(GlobalConfigFacadeImpl.turnedSecretError(Collections.singletonList(config), "probe"));
    }

    @Test
    public void theWayOutTheNoLongerSecretRefusalNamesMakesTheLoadPass() {
        org.zstack.core.config.schema.GlobalConfig.Config c = new org.zstack.core.config.schema.GlobalConfig.Config();
        c.setCategory("probe");
        c.setName("key");
        c.setType(String.class.getName());
        c.setValue("");
        List<GlobalConfig> ordinaryVersion = Collections.singletonList(GlobalConfig.valueOf(c));
        // the version that declares it secret holds a global and a per-resource value
        config.updateValue("s3cr3t");
        config.resourceStore.put("res1", "clearA");
        String err = GlobalConfigFacadeImpl.noLongerSecretError(ordinaryVersion, "probe", storedNames(config));
        assertNotNull(err);
        // the text names no reset (the only reset API resets every platform setting and no per-resource value)
        assertFalse(err, err.contains("reset"));
        assertTrue(err, err.contains("empty its global value") && err.contains("delete each of its per-resource values"));

        // its steps: the empty global value removes the global store row; each per-resource delete removes that
        // resource's store row (ResourceConfig.deleteRows, TestSecretPluginResourceSettings.aDeleteRemovesTheStoreRow)
        config.updateValue("");
        config.resourceStore.remove("res1");
        assertNull(GlobalConfigFacadeImpl.noLongerSecretError(ordinaryVersion, "probe", storedNames(config)));
    }

    // the names secretStoreNames reads from the store, for the double's store rows
    private static java.util.Set<String> storedNames(Secret s) {
        return s.storeValue != null || !s.resourceStore.isEmpty() ? Collections.singleton(s.getName())
                : Collections.emptySet();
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
        // the identities with a store row; how often the store was read for them
        final java.util.Set<String> stored = new java.util.HashSet<>();
        int storeRead;
        // the configs of the platform's rows, as the start reads them; those started as undefined
        final List<GlobalConfig> rows = new ArrayList<>();
        final List<GlobalConfig> started = new ArrayList<>();

        @Override
        protected java.util.Set<String> installedPluginIds() {
            asked++;
            return installed;
        }

        @Override
        protected java.util.Set<String> storedSecretIdentities() {
            storeRead++;
            return stored;
        }

        @Override
        protected List<GlobalConfig> rowConfigs(java.util.Set<String> categories) {
            List<GlobalConfig> out = new ArrayList<>();
            rows.stream().filter(c -> categories.contains(c.getCategory())).forEach(out::add);
            return out;
        }

        @Override
        protected void startUndefined(GlobalConfig c) {
            started.add(c);
        }

        // the identities whose GlobalConfigVO row is gone (deleted with the plugin's data)
        final java.util.Set<String> rowsGone = new java.util.HashSet<>();

        @Override
        protected boolean rowExists(GlobalConfig c) {
            return !rowsGone.contains(c.getIdentity());
        }
    }

    static class Disposing extends Counting {
        int disposed;

        Disposing(String category, String name) {
            super(category, name);
        }

        @Override
        void dispose() {
            disposed++;
        }
    }

    @Test
    public void aRemovedPluginsSettingsLeaveTheNodesMemory() throws Exception {
        // the uninstall's unload kept probe.key known; the removal then deleted its row underneath
        Facade facade = new Facade();
        Disposing gone = new Disposing("probe", "key");
        gone.setUndefined(true);
        Counting kept = new Counting("probe", "kept");
        kept.setUndefined(true);
        Counting platform = new Counting("vm", "count");
        facade.getAllConfig().put(gone.getIdentity(), gone);
        facade.getAllConfig().put(kept.getIdentity(), kept);
        facade.getAllConfig().put(platform.getIdentity(), platform);
        java.util.Set<String> undefined = field(facade, "undefinedAtStart");
        undefined.add(gone.getIdentity());
        undefined.add(kept.getIdentity());
        facade.rowsGone.add(gone.getIdentity());

        // the reset of all settings completes, resets the others and drops the one whose row is gone
        facade.resetAll(null);
        assertEquals(0, gone.resets);
        assertEquals(1, kept.resets);
        assertEquals(1, platform.resets);
        assertFalse(facade.getAllConfig().containsKey(gone.getIdentity()));
        assertFalse(undefined.contains(gone.getIdentity()));
        assertEquals(1, gone.disposed);

        // the options and update APIs find no such setting
        Disposing again = new Disposing("probe", "key2");
        again.setUndefined(true);
        facade.getAllConfig().put(again.getIdentity(), again);
        undefined.add(again.getIdentity());
        facade.rowsGone.add(again.getIdentity());
        assertNull(facade.knownConfig(again.getIdentity()));
        assertFalse(facade.getAllConfig().containsKey(again.getIdentity()));
        // a defined setting is found without asking for its row
        assertSame(platform, facade.knownConfig(platform.getIdentity()));
    }

    @Test
    public void anEntryReplacedAtAPluginsLoadIsDisposed() {
        Facade facade = new Facade();
        Disposing undefinedRow = new Disposing("probe", "key");
        undefinedRow.setUndefined(true);
        facade.getAllConfig().put(undefinedRow.getIdentity(), undefinedRow);
        Map<String, GlobalConfig> loaded = new java.util.HashMap<>();
        loaded.put(config.getIdentity(), config);
        facade.putLoaded(loaded);
        assertSame(config, facade.getAllConfig().get(config.getIdentity()));
        assertEquals(1, undefinedRow.disposed);
    }

    // the row of a plugin's setting as the start reads it: not secret, not defined; its store holds a value or not
    private Secret row(String name, String storeValue) {
        Secret r = new Secret("probe", name);
        r.wire(null, evtf);
        r.setSecret(false);
        r.setValue(GlobalConfig.SECRET_MARK);
        r.rowValue = GlobalConfig.SECRET_MARK;
        r.storeValue = storeValue;
        return r;
    }

    @Test
    @SuppressWarnings("unchecked")
    public void afterAnUnloadItsSettingsStayKnownSoTheWayOutWorksAtOnce() throws Exception {
        Facade facade = new Facade();
        facade.installed.add("probe");
        // the loaded version's secret setting
        facade.getAllConfig().put(config.getIdentity(), config);
        Map<String, java.util.Set<String>> loaded = field(facade, "pluginConfigs");
        loaded.put("probe", new java.util.HashSet<>(Collections.singletonList(config.getIdentity())));
        Secret kept = row("key", "kept");
        facade.rows.add(kept);

        // the unload (also the undo of an upgrade whose next load is refused): the row is known at once
        facade.removePluginConfigs("probe");
        assertSame(kept, facade.getAllConfig().get("probe.key"));
        assertTrue(kept.isUndefined());
        assertEquals(Collections.singletonList(kept), facade.started);
        java.util.Set<String> undefined = field(facade, "undefinedAtStart");
        assertTrue(undefined.contains("probe.key"));

        // a value is refused as designed: by the global API (not loaded) and by the config itself (stored values)
        assertEquals("probe", facade.notLoadedRefusal(kept, "typed-secret-2"));
        try {
            kept.updateValue("typed-secret-2");
            throw new AssertionError("a value was taken");
        } catch (GlobalConfigException e) {
            assertFalse(e.getMessage(), e.getMessage().contains("typed-secret-2"));
        }
        // the removing write needs no restart: let through and it removes the store row with the row's content
        assertNull(facade.notLoadedRefusal(kept, ""));
        kept.updateValue("");
        assertNull(kept.storeValue);
        assertEquals("", kept.rowValue);
    }

    @Test
    public void anOrdinarySettingOfAPluginNotLoadedTakesNoWriteAtAll() throws Exception {
        Facade facade = new Facade();
        facade.installed.add("probe");
        Secret plain = row("plain", null);
        plain.setUndefined(true);
        facade.getAllConfig().put(plain.getIdentity(), plain);
        java.util.Set<String> undefined = field(facade, "undefinedAtStart");
        undefined.add(plain.getIdentity());
        // no store row: an empty value is refused too, as every write
        assertEquals("probe", facade.notLoadedRefusal(plain, ""));
        assertEquals("probe", facade.notLoadedRefusal(plain, "v"));
        assertFalse(facade.removableWithoutDefinition(plain));
    }

    @Test
    public void aResetLeavesASettingWithStoredSecretsAndNoDefinitionAlone() throws Exception {
        Facade facade = new Facade();
        // uninstalled with its data kept: not installed, its store holds values; a second one holds none
        Counting kept = new Counting("gone", "key");
        kept.setUndefined(true);
        Counting plain = new Counting("gone", "plain");
        plain.setUndefined(true);
        Counting platform = new Counting("vm", "count");
        facade.getAllConfig().put(kept.getIdentity(), kept);
        facade.getAllConfig().put(plain.getIdentity(), plain);
        facade.getAllConfig().put(platform.getIdentity(), platform);
        java.util.Set<String> undefined = field(facade, "undefinedAtStart");
        undefined.add(kept.getIdentity());
        undefined.add(plain.getIdentity());
        facade.stored.add(kept.getIdentity());

        facade.resetAll(null);
        assertEquals(0, kept.resets);
        assertEquals(1, plain.resets);
        assertEquals(1, platform.resets);
        assertEquals(1, facade.storeRead);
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
                "../conf/db/upgrade/V5.7.0.1001__schema.sql")), java.nio.charset.StandardCharsets.UTF_8);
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
    }

    @Test
    public void secretInAPlatformXmlFailsTheStart() {
        // a platform XML (loaded at start, hotLoaded=false) is refused
        assertEquals("the config probe.key is declared secret; only a plugin's config may be",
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

    // ---- two nodes write one global secret at once: every node ends serving the store's committed row ----

    // the global store row the nodes' database holds; with encryption on its column holds the converted form, as the
    // platform's password converter writes it, and a read gives the clear value back
    static class SharedStore {
        final boolean encrypted;
        String column;

        SharedStore(boolean encrypted) {
            this.encrypted = encrypted;
        }

        String read() {
            if (column == null || !encrypted) {
                return column;
            }
            return new StringBuilder(column.substring("enc:".length())).reverse().toString();
        }

        void write(String clear) {
            column = clear == null || !encrypted ? clear : "enc:" + new StringBuilder(clear).reverse();
        }
    }

    // one management node's config of the setting, over the store the nodes share
    static class Node extends Secret {
        final SharedStore shared;
        // what the other node does while this node's write waits for the setting's lock, before its transaction
        Runnable whileWaiting;
        // a thread whose second read of the store pauses after reading, until released
        Thread paused;
        int pausedReads;
        final java.util.concurrent.CountDownLatch reading = new java.util.concurrent.CountDownLatch(1);
        final java.util.concurrent.CountDownLatch released = new java.util.concurrent.CountDownLatch(1);

        Node(SharedStore shared) {
            super("probe", "key");
            this.shared = shared;
        }

        @Override
        String storeRead() {
            return shared.read();
        }

        @Override
        void storeWrite(String value) {
            shared.write(value);
        }

        // the next read of the store fails, as a lost connection makes it; whileFailing is what happens elsewhere while
        // that read is slow to fail
        RuntimeException failNextRead;
        Runnable whileFailing;

        @Override
        String loadSecretValue() {
            if (failNextRead != null) {
                RuntimeException e = failNextRead;
                failNextRead = null;
                if (whileFailing != null) {
                    whileFailing.run();
                }
                throw e;
            }
            String v = storeRead();
            if (Thread.currentThread() == paused && ++pausedReads == 2) {
                reading.countDown();
                try {
                    released.await(10, java.util.concurrent.TimeUnit.SECONDS);
                } catch (InterruptedException e) {
                    throw new AssertionError(e);
                }
            }
            return v;
        }

        @Override
        void inOneTransaction(Runnable runnable) {
            Runnable r = whileWaiting;
            whileWaiting = null;
            if (r != null) {
                r.run();
            }
            super.inOneTransaction(runnable);
        }

        // what other nodes commit just before this node's listener is registered: their events reach no listener
        Runnable beforeListening;
        boolean listening;

        // the listener's registration (the real one makes a callback, which needs the started Platform)
        @Override
        void init() {
            if (beforeListening != null) {
                beforeListening.run();
            }
            listening = true;
        }

        // the other node's update event reaching this one (its listener, past the own-node guard)
        void event() {
            applyRemoteUpdate();
        }
    }

    private Node node(SharedStore store, String value) {
        Node n = new Node(store);
        n.wire(null, evtf);
        n.setValue(value);
        return n;
    }

    private static void assertBothServeTheStore(String what, SharedStore store, Node n1, Node n2) {
        String stored = store.read() == null ? "" : store.read();
        assertEquals(what + ": node 1", stored, n1.value());
        assertEquals(what + ": node 2", stored, n2.value());
        if (store.encrypted && store.column != null) {
            assertFalse(what, store.column.equals(stored));
        }
    }

    // node 1 writes a, node 2 writes b, from the value both hold; each order of the two commits and the two update
    // events, including either event read while the receiving node's own write waits for the lock
    private void raceInEveryOrder(String held, String a, String b) {
        for (boolean encrypted : new boolean[]{false, true}) {
            String[] orders = {"s1 e1 s2 e2", "s1 s2 e1 e2", "s1 s2 e2 e1", "s2(s1 e1) e2", "s1(s2 e2) e1"};
            for (String order : orders) {
                SharedStore store = new SharedStore(encrypted);
                store.write(held.isEmpty() ? null : held);
                Node n1 = node(store, held);
                Node n2 = node(store, held);
                switch (order) {
                    case "s1 e1 s2 e2":
                        n1.updateValue(a); n2.event(); n2.updateValue(b); n1.event();
                        break;
                    case "s1 s2 e1 e2":
                        n1.updateValue(a); n2.updateValue(b); n2.event(); n1.event();
                        break;
                    case "s1 s2 e2 e1":
                        n1.updateValue(a); n2.updateValue(b); n1.event(); n2.event();
                        break;
                    case "s2(s1 e1) e2":
                        // node 2's write waits for the lock while node 1's commits and its event reaches node 2
                        n2.whileWaiting = () -> { n1.updateValue(a); n2.event(); };
                        n2.updateValue(b); n1.event();
                        break;
                    default:
                        n1.whileWaiting = () -> { n2.updateValue(b); n1.event(); };
                        n1.updateValue(a); n2.event();
                }
                assertBothServeTheStore(order + (encrypted ? ", encrypted" : ""), store, n1, n2);
            }
        }
    }

    @Test
    public void twoNodesFirstSetsWithDifferentValuesEndOnTheStoresRow() {
        raceInEveryOrder("", "fromNode1", "fromNode2");
    }

    @Test
    public void aSetAgainstAClearOnTwoNodesEndsOnTheStoresRow() {
        raceInEveryOrder("held", "fromNode1", "");
        raceInEveryOrder("held", "", "fromNode2");
    }

    @Test
    public void aPeersEventReadDuringThisNodesOwnWriteDoesNotOverwriteIt() throws Exception {
        // node 2's event thread reads the store (node 1's value) before node 2's own write commits, and is slow to set
        // what it read; node 2's write commits and sets its value meanwhile: the older read may not be set last
        SharedStore store = new SharedStore(false);
        store.write("fromNode1");
        Node n2 = node(store, "");
        Thread event = new Thread(n2::event);
        n2.paused = event;
        event.start();
        assertTrue(n2.reading.await(10, java.util.concurrent.TimeUnit.SECONDS));
        Thread write = new Thread(() -> n2.updateValue("fromNode2"));
        write.start();
        long deadline = System.currentTimeMillis() + 10000;
        // released only once node 2's write has committed and is held back from setting its read (it is never held
        // without the monitor: it then ends, and the older read is set last)
        while (!("fromNode2".equals(store.read()) && write.getState() == Thread.State.BLOCKED)
                && write.getState() != Thread.State.TERMINATED && System.currentTimeMillis() < deadline) {
            Thread.sleep(5);
        }
        n2.released.countDown();
        event.join(10000);
        write.join(10000);
        assertEquals("fromNode2", store.read());
        assertEquals("fromNode2", n2.value());
    }

    @Test
    public void aPeersCommitBeforeTheLoadRegistersTheListenerIsServed() throws Exception {
        // the load read the store (loadSecretValues), then a peer committed a new value and fired its event before the
        // load registered this node's listener (initAllConfig): no listener got the event
        SharedStore store = new SharedStore(false);
        store.write("old");
        Node n = node(store, "old");
        n.beforeListening = () -> store.write("committedMeanwhile");
        GlobalConfigFacadeImpl facade = new GlobalConfigFacadeImpl();
        java.lang.reflect.Field events = GlobalConfigFacadeImpl.class.getDeclaredField("evtf");
        events.setAccessible(true);
        events.set(facade, evtf);
        Object init = initializer(facade, "probe");
        configs(init).put(n.getIdentity(), n);
        step(init, "initAllConfig");
        assertTrue(n.listening);
        assertEquals("committedMeanwhile", n.value());
    }

    @Test
    public void aFailedReadBackAfterTheCommitStillSendsTheEventAndAnswersTheWrite() {
        // the value is committed; the read of the store after the commit fails: the write is not answered as failed,
        // the peers are told (they re-read), and this node serves the value it committed
        SharedStore store = new SharedStore(false);
        Node n = node(store, "");
        n.failNextRead = new RuntimeException("the connection was lost");
        int before = firedData.size();
        n.updateValue("committed");
        assertEquals("committed", store.read());
        assertEquals(before + 1, firedData.size());
        UpdateEvent evt = (UpdateEvent) firedData.get(firedData.size() - 1);
        assertEquals(GlobalConfig.SECRET_MARK, evt.getNewValue());
        assertEquals("committed", n.value());
    }

    @Test
    public void aSlowFailedReadBackDoesNotSetTheValueOverANewerRead() {
        // node 1 commits A; its read back is slow to fail, and meanwhile node 2 commits B and node 2's event is read
        // on node 1: node 1 serves B, the store's row, not the value it committed
        SharedStore store = new SharedStore(false);
        Node n1 = node(store, "");
        n1.failNextRead = new RuntimeException("no connection in time");
        n1.whileFailing = () -> {
            store.write("fromNode2");
            n1.event();
        };
        n1.updateValue("fromNode1");
        assertEquals("fromNode2", store.read());
        assertEquals("fromNode2", n1.value());
    }

    @Test
    public void aFailedSecondReadAtTheLoadKeepsTheFirstAndTheLoadGoesOn() throws Exception {
        SharedStore store = new SharedStore(false);
        store.write("first");
        Node n = node(store, "first");
        n.failNextRead = new RuntimeException("the connection was lost");
        GlobalConfigFacadeImpl facade = new GlobalConfigFacadeImpl();
        java.lang.reflect.Field events = GlobalConfigFacadeImpl.class.getDeclaredField("evtf");
        events.setAccessible(true);
        events.set(facade, evtf);
        Object init = initializer(facade, "probe");
        configs(init).put(n.getIdentity(), n);
        step(init, "initAllConfig");
        assertTrue(n.listening);
        assertEquals("first", n.value());
    }
}
