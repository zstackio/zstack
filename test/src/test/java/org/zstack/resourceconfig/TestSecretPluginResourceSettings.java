package org.zstack.resourceconfig;

import featureplugin.KeptStatics;
import org.apache.logging.log4j.Level;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.core.Appender;
import org.apache.logging.log4j.core.LogEvent;
import org.apache.logging.log4j.core.appender.AbstractAppender;
import org.apache.logging.log4j.core.config.Configurator;
import org.apache.logging.log4j.core.config.Property;
import org.junit.Before;
import org.junit.ClassRule;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;
import org.zstack.core.cloudbus.AbstractEventFacadeCallback;
import org.zstack.core.cloudbus.AutoOffEventCallback;
import org.zstack.core.cloudbus.EventCallback;
import org.zstack.core.cloudbus.EventFacade;
import org.zstack.core.cloudbus.EventRunnable;
import org.zstack.core.config.GlobalConfig;
import org.zstack.core.config.GlobalConfigException;
import org.zstack.core.config.GlobalConfigFacadeImpl;
import org.zstack.core.config.PluginSecretConfigVO;
import org.zstack.core.log.LogSafeGson;
import org.zstack.header.identity.AccountConstant;
import org.zstack.header.identity.SessionInventory;
import org.zstack.resourceconfig.ResourceConfigCanonicalEvents.DeleteEvent;
import org.zstack.resourceconfig.ResourceConfigCanonicalEvents.UpdateEvent;
import org.zstack.utils.gson.JSONObjectUtil;

import javax.persistence.Tuple;
import javax.persistence.TupleElement;
import javax.xml.bind.JAXBContext;
import java.io.File;
import java.lang.reflect.Constructor;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertSame;
import static org.junit.Assert.assertTrue;

/**
 * A per-resource setting a plugin declares secret: the two loaders read the clear value from PluginSecretConfigVO, the
 * getter's own value and its parent fallback included; the write puts the mark into the ResourceConfigVO row and the
 * clear value into the store; the update listeners see clear values. Run without a database, the store stood in for by
 * an in-memory map.
 */
public class TestSecretPluginResourceSettings {
    @ClassRule
    public static final KeptStatics LOG_MASKS = new KeptStatics(LogSafeGson.class);

    // only get(int, Class) is used by the loaders and the batch getter
    static class Row implements Tuple {
        private final Object[] values;
        Row(Object... values) { this.values = values; }
        @SuppressWarnings("unchecked")
        public <X> X get(int i, Class<X> type) { return (X) values[i]; }
        public Object get(int i) { return values[i]; }
        public <X> X get(String alias, Class<X> type) { throw new UnsupportedOperationException(); }
        public Object get(String alias) { throw new UnsupportedOperationException(); }
        public <X> X get(TupleElement<X> tupleElement) { throw new UnsupportedOperationException(); }
        public Object[] toArray() { return values; }
        public List<TupleElement<?>> getElements() { throw new UnsupportedOperationException(); }
    }

    static class SecretRc extends ResourceConfig {
        final Map<String, String> store = new HashMap<>();   // the per-resource secret store (clear values)
        final Map<String, String> parents = new HashMap<>(); // a resource -> its parent resource
        final java.util.Set<String> rows = new java.util.HashSet<>(); // ResourceConfigVO rows that exist
        String markedRow;      // the ResourceConfigVO row value the write set
        String storedClear;    // the store value the write set

        @Override
        protected void deleteResourceRow(String resourceUuid) {
            writes.add("deleteRow");
            rows.remove(resourceUuid);
            rowValues.remove(resourceUuid);
        }

        @Override
        protected void deleteSecretResourceStore(String resourceUuid) {
            writes.add("deleteStore");
            store.remove(resourceUuid);
        }

        @Override
        protected String readSecretStoreValue(String resourceUuid) {
            return store.get(resourceUuid);
        }

        @Override
        protected List<Tuple> readSecretStoreValues(List<String> resourceUuids) {
            List<Tuple> out = new ArrayList<>();
            for (String u : resourceUuids) {
                if (store.containsKey(u)) {
                    out.add(new Row(u, store.get(u)));
                }
            }
            return out;
        }

        @Override
        String loadParentUuid(String sql, String resourceUuid) {
            return parents.get(resourceUuid);
        }

        // whatever the real write decides to put into the ResourceConfigVO row is recorded, and read back by loadConfig
        final Map<String, String> rowValues = new HashMap<>();

        final List<String> writes = new ArrayList<>();

        @Override
        protected void lockSettingRow() {
            writes.add("lock");
        }

        @Override
        protected void writeSecretResourceRow(String resourceUuid, String resourceType, String rowValue) {
            writes.add("row");
            markedRow = rowValue;
            rowValues.put(resourceUuid, rowValue);
            rows.add(resourceUuid);
        }

        @Override
        ResourceConfigVO loadConfig(String resourceUuid) {
            if (!rowValues.containsKey(resourceUuid)) {
                return null;
            }
            ResourceConfigVO vo = new ResourceConfigVO();
            vo.setCategory(globalConfig.getCategory());
            vo.setName(globalConfig.getName());
            vo.setResourceUuid(resourceUuid);
            vo.setResourceType("VmInstance");
            vo.setValue(rowValues.get(resourceUuid));
            return vo;
        }

        // the store row is written by the real code, in the transaction this stand-in opens and holds
        final OneTransactionStore db = new OneTransactionStore(store::get, (resourceUuid, value) -> {
            writes.add("store");
            storedClear = value;
            if (value == null) {
                store.remove(resourceUuid);
            } else {
                store.put(resourceUuid, value);
            }
        });

        @Override
        void wire(org.zstack.core.db.DatabaseFacade dbf, EventFacade evtf) {
            super.wire(db.dbf(), evtf);
        }

        // Platform, which makes uuids, is not started in a unit test
        @Override
        protected String newStoreRowUuid() {
            return "storeRowUuid";
        }

        // the real updateValueInDb/deleteInDb are @Transactional (woven), with no transaction manager in a unit test:
        // the stand-in opens the transaction they run in
        @Override
        protected void updateValueInDb(String resourceUuid, String resourceType, String newValue) {
            db.inTransaction(() -> super.updateValueInDb(resourceUuid, resourceType, newValue));
        }

        @Override
        protected void deleteInDb(String resourceUuid) {
            db.inTransaction(() -> super.deleteInDb(resourceUuid));
        }

        // no management node id is loaded in a unit test; the fired path is irrelevant to these assertions
        @Override
        String makeUpdateEventPath() {
            return "test:update:" + globalConfig.getCategory() + ":" + globalConfig.getName();
        }

        @Override
        String makeDeleteEventPath() {
            return "test:delete:" + globalConfig.getCategory() + ":" + globalConfig.getName();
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

        // the caller's transaction; a nested one joins it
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
    // captures the canonical events the update and delete paths fire
    private final List<Object> firedData = new ArrayList<>();
    private final EventFacade evtf = new EventFacade() {
        public void on(String path, AutoOffEventCallback cb) {}
        public void on(String path, EventCallback cb) {}
        public void on(String path, EventRunnable runnable) {}
        public void off(AbstractEventFacadeCallback cb) {}
        public void onLocal(String path, AutoOffEventCallback cb) {}
        public void onLocal(String path, EventCallback cb) {}
        public void onLocal(String path, EventRunnable runnable) {}
        public void fire(String path, Object data) { firedData.add(data); }
        public boolean isFromThisManagementNode(Map tokens) { return false; }
    };

    private SecretRc rc;

    private static GlobalConfig secretGlobal(String clearGlobalValue) {
        return global(clearGlobalValue, true);
    }

    private static GlobalConfig global(String value, boolean secret) {
        org.zstack.core.config.schema.GlobalConfig.Config c = new org.zstack.core.config.schema.GlobalConfig.Config();
        c.setCategory("probe");
        c.setName("key");
        c.setType(String.class.getName());
        c.setSecret(secret);
        c.setValue(value);
        return GlobalConfig.valueOf(c);
    }

    @Before
    public void setUp() {
        rc = new SecretRc();
        rc.globalConfig = secretGlobal("clearGlobal");
        rc.wire(null, evtf);
    }

    // the private inner getter, built with the outer instance and a parent SQL
    private Object getter(List<String> parentSql) throws Exception {
        return getter(rc, parentSql);
    }

    private static Object getter(ResourceConfig owner, List<String> parentSql) throws Exception {
        Class<?> gc = Class.forName("org.zstack.resourceconfig.ResourceConfig$ResourceConfigGetter");
        Constructor<?> ctor = gc.getDeclaredConstructor(ResourceConfig.class);
        ctor.setAccessible(true);
        Object g = ctor.newInstance(owner);
        Field f = gc.getDeclaredField("parentTypeSql");
        f.setAccessible(true);
        f.set(g, parentSql);
        return g;
    }

    private static String single(Object getter, String uuid) throws Exception {
        Method m = getter.getClass().getDeclaredMethod("getResourceConfigValue", String.class);
        m.setAccessible(true);
        return (String) m.invoke(getter, uuid);
    }

    @SuppressWarnings("unchecked")
    private static Map<String, String> batch(Object getter, List<String> uuids) throws Exception {
        Method m = getter.getClass().getDeclaredMethod("getResourceConfigValues", List.class);
        m.setAccessible(true);
        return (Map<String, String>) m.invoke(getter, uuids);
    }

    @Test
    public void theResourceGetterReadsClearDirectlyAndThroughItsParent() throws Exception {
        rc.store.put("res1", "clearA");    // res1 has its own secret value
        rc.store.put("parentX", "clearB"); // parentX carries a secret value
        rc.parents.put("res2", "parentX"); // res2 has none of its own, its parent does

        Object g = getter(Collections.singletonList("parentSql"));

        assertEquals("clearA", single(g, "res1"));         // read directly from the store, in clear
        assertEquals("clearB", single(g, "res2"));         // read from the parent's store row, in clear
        assertEquals("clearGlobal", single(g, "res3"));    // no row and no parent: the clear global value
    }

    @Test
    public void theBatchGetterReadsClear() throws Exception {
        rc.store.put("res1", "clearA");
        rc.store.put("res2", "clearB");

        Object g = getter(Collections.emptyList());
        Map<String, String> values = batch(g, new ArrayList<>(java.util.Arrays.asList("res1", "res2", "res3")));

        assertEquals("clearA", values.get("res1"));        // from the store, in clear
        assertEquals("clearB", values.get("res2"));
        assertEquals("clearGlobal", values.get("res3"));   // no row: the clear global value
    }

    @Test
    public void theResourceRowHoldsTheMarkAndTheStoreTheClearValue() {
        rc.db.inTransaction(() -> rc.writeSecretResourceValue("res1", "VmInstance", "s3cr3t"));
        assertEquals(GlobalConfig.SECRET_MARK, rc.markedRow);  // the ResourceConfigVO row: the mark
        assertEquals("s3cr3t", rc.storedClear);               // the store: the clear value
    }

    @Test
    public void aSecretResourceWriteLocksItsSettingBeforeTheStore() {
        // a per-resource write takes the lock on its setting's GlobalConfigVO row first in its transaction, so two
        // nodes setting the same resource at once do not both add a store row
        rc.db.inTransaction(() -> rc.writeSecretResourceValue("res1", "VmInstance", "s3cr3t"));
        assertEquals(Arrays.asList("lock", "row", "store"), rc.writes);
    }

    // the local update of a resource, as the APIs run it (the resource type looked up)
    private static void updateLocally(ResourceConfig rc, String resourceUuid, String value) throws Exception {
        Method update = ResourceConfig.class.getDeclaredMethod("updateValue", String.class, String.class,
                String.class, boolean.class);
        update.setAccessible(true);
        try {
            update.invoke(rc, resourceUuid, "VmInstance", value, true);
        } catch (java.lang.reflect.InvocationTargetException e) {
            if (e.getCause() instanceof Error) {
                throw (Error) e.getCause();
            }
            throw (Exception) e.getCause();
        }
    }

    @Test
    public void aResourceSecretIsSetReplacedClearedAndSetAgainInItsCallersTransaction() throws Exception {
        // every store write is made in the transaction that locked the setting and writes the resource's row: the
        // insert, the replace of a row that transaction read locked, the delete of an emptied value
        updateLocally(rc, "res1", "first");
        assertEquals("first", rc.store.get("res1"));
        assertEquals(GlobalConfig.SECRET_MARK, rc.loadConfig("res1").getValue());

        updateLocally(rc, "res1", "second");
        assertEquals("second", rc.store.get("res1"));
        assertEquals("second", single(getter(Collections.emptyList()), "res1"));

        updateLocally(rc, "res1", "");
        assertFalse(rc.store.containsKey("res1"));
        assertNull(rc.loadConfig("res1"));

        updateLocally(rc, "res1", "third");
        assertEquals("third", rc.store.get("res1"));
        assertEquals(GlobalConfig.SECRET_MARK, rc.loadConfig("res1").getValue());
    }

    @Test
    public void anEmptyPerResourceSecretIsADeleteAndTheAnswersAgree() throws Exception {
        // the resource's own secret; the global value is set
        rc.store.put("res1", "own");
        rc.rowValues.put("res1", GlobalConfig.SECRET_MARK);
        rc.rows.add("res1");
        List<String> validated = new ArrayList<>();
        rc.installValidatorExtension((uuid, oldValue, newValue) -> validated.add(newValue));

        updateLocally(rc, "res1", "");

        // the resource's row and store row are gone: it inherits again
        assertNull(rc.loadConfig("res1"));
        assertFalse(rc.store.containsKey("res1"));
        // a delete validates nothing, and its event is the delete event (what a second node acts on), not an update
        assertTrue(validated.isEmpty());
        assertTrue(firedData.get(firedData.size() - 1) instanceof DeleteEvent);
        assertFalse(firedData.stream().anyMatch(e -> e instanceof UpdateEvent));
        // the get answer and the plugin's getter agree: the inherited global value is in effect
        assertTrue(effective("res1").isEmpty());
        assertEquals(GlobalConfig.SECRET_MARK, ResourceConfigFacadeImpl.fallbackValue(rc));
        assertEquals("clearGlobal", single(getter(Collections.emptyList()), "res1"));

        // the batch's check does not run validators on an empty secret value either
        rc.validateNewValue("res1", "");
        assertTrue(validated.isEmpty());
    }

    @Rule
    public TemporaryFolder tmp = new TemporaryFolder();

    // the setting a feature plugin's load makes of its classes/globalConfig XML, with the validators the load
    // installs (GlobalConfigFacadeImpl's config loader, through the checks it runs before it writes anything)
    @SuppressWarnings("unchecked")
    private GlobalConfig loadedFromPluginXml(String name, String defaultValue, boolean secret, String regex)
            throws Exception {
        File f = tmp.newFile(name + ".xml");
        String xml = "<?xml version=\"1.0\" encoding=\"UTF-8\"?>\n"
                + "<globalConfig xmlns=\"http://zstack.org/schema/zstack\"><config>"
                + "<category>probe</category><name>" + name + "</name><type>java.lang.String</type>"
                + (defaultValue == null ? "" : "<defaultValue>" + defaultValue + "</defaultValue>")
                + (secret ? "<secret>true</secret>" : "")
                + "<validatorRegularExpression>" + regex + "</validatorRegularExpression>"
                + "</config></globalConfig>";
        Files.write(f.toPath(), xml.getBytes(StandardCharsets.UTF_8));

        GlobalConfigFacadeImpl facade = new GlobalConfigFacadeImpl();
        Field context = GlobalConfigFacadeImpl.class.getDeclaredField("context");
        context.setAccessible(true);
        context.set(facade, JAXBContext.newInstance("org.zstack.core.config.schema"));
        Class<?> ic = Class.forName("org.zstack.core.config.GlobalConfigFacadeImpl$GlobalConfigInitializer");
        Constructor<?> ctor = ic.getDeclaredConstructor(GlobalConfigFacadeImpl.class, String.class, List.class,
                java.util.Collection.class, List.class);
        ctor.setAccessible(true);
        Object init = ctor.newInstance(facade, "probe", Collections.singletonList(f), Collections.emptyList(),
                Collections.emptyList());
        Method parse = ic.getDeclaredMethod("parseConfig", File.class);
        parse.setAccessible(true);
        parse.invoke(init, f);
        Method validators = ic.getDeclaredMethod("createValidatorForBothXmlAndDatabase");
        validators.setAccessible(true);
        validators.invoke(init);
        Field configs = ic.getDeclaredField("configsFromXml");
        configs.setAccessible(true);
        return ((Map<String, GlobalConfig>) configs.get(init)).get("probe." + name);
    }

    private static String refusal(Runnable write) {
        try {
            write.run();
        } catch (GlobalConfigException e) {
            return e.getMessage();
        }
        throw new AssertionError("the value was not refused");
    }

    @Test
    public void aPatternInAPluginsXmlChecksTheResourceValue() throws Exception {
        // the batch's and the APIs' check, and the local update, refuse a value the pattern does not match, before
        // anything is written, the refusal naming the setting, never the value; the mark is still refused (an
        // ordinary per-resource value is checked by the same validators of its setting: core's tests)
        rc.globalConfig = loadedFromPluginXml("key", null, true, "^trialmark-[0-9a-f]{20}$");
        rc.validateNewValue("res1", "trialmark-0123456789abcdef0123");
        String err = refusal(() -> rc.validateNewValue("res1", "trialrefused-0123456789abcdef0123"));
        assertTrue(err, err.contains("probe.key"));
        assertFalse(err, err.contains("trialrefused"));
        err = refusal(() -> {
            try {
                updateLocally(rc, "res1", "trialrefused-0123456789abcdef0123");
            } catch (Exception e) {
                throw (RuntimeException) e;
            }
        });
        assertFalse(err, err.contains("trialrefused"));
        assertTrue(rc.writes.isEmpty());
        assertTrue(rc.store.isEmpty());
        err = refusal(() -> rc.validateNewValue("res1", GlobalConfig.SECRET_MARK));
        assertTrue(err, err.contains("is the mark the setting answers"));
        updateLocally(rc, "res1", "trialmark-0123456789abcdef0123");
        assertEquals("trialmark-0123456789abcdef0123", rc.store.get("res1"));
    }

    @Test
    public void twoNodesWritingOneResourceAtOnceBothReadTheStoresRow() throws Exception {
        // a per-resource secret is held in no node's memory: every read goes to the store's committed row. Node 2
        // over the same database; its write waits for the lock while node 1's commits and node 1's event reaches it,
        // then commits, and its event reaches node 1. The rows are the one database's, written by the one double.
        SecretRc node2 = new SecretRc() {
            @Override
            protected String readSecretStoreValue(String resourceUuid) {
                return rc.store.get(resourceUuid);
            }
        };
        node2.globalConfig = rc.globalConfig;
        node2.wire(null, evtf);
        Method remote = ResourceConfig.class.getDeclaredMethod("updateValue", String.class, String.class,
                String.class, boolean.class);
        remote.setAccessible(true);

        updateLocally(rc, "res1", "fromNode1");
        remote.invoke(node2, "res1", "VmInstance", rc.store.get("res1"), false);
        updateLocally(rc, "res1", "fromNode2");
        remote.invoke(rc, "res1", "VmInstance", rc.store.get("res1"), false);
        assertEquals("fromNode2", single(getter(Collections.emptyList()), "res1"));
        Object node2Getter = getter(node2, Collections.emptyList());
        assertEquals("fromNode2", single(node2Getter, "res1"));

        // a clear committed last: both read no value of the resource, so the global value
        updateLocally(rc, "res1", "");
        assertEquals("clearGlobal", single(getter(Collections.emptyList()), "res1"));
        assertEquals("clearGlobal", single(node2Getter, "res1"));
    }

    @Test
    public void aSecondNodeSeesTheEmptiedSecretAsADelete() throws Exception {
        // node 2 gets the delete event and runs the delete's listeners, as for any delete; its getter inherits too
        rc.store.put("res1", "own");
        List<String> deleted = new ArrayList<>();
        rc.installDeleteExtension((config, resourceUuid, resourceType, originValue) -> deleted.add(resourceUuid));
        Method delete = ResourceConfig.class.getDeclaredMethod("deleteValue", String.class, String.class, boolean.class);
        delete.setAccessible(true);
        // the writing node's store row is gone before node 2 acts
        rc.store.remove("res1");
        delete.invoke(rc, "res1", "VmInstance", false);
        assertEquals(Collections.singletonList("res1"), deleted);
        assertEquals("clearGlobal", single(getter(Collections.emptyList()), "res1"));
    }

    @Test
    @SuppressWarnings("unchecked")
    public void aBatchWithEmptyAndNonEmptySecretItems() throws Exception {
        SecretRc emptied = batchSecret("emptied");
        SecretRc set = batchSecret("set");
        emptied.store.put("res1", "own");
        emptied.rowValues.put("res1", GlobalConfig.SECRET_MARK);
        GlobalConfigFacadeImpl gcf = new GlobalConfigFacadeImpl();
        gcf.getAllConfig().put(emptied.globalConfig.getIdentity(), emptied.globalConfig);
        gcf.getAllConfig().put(set.globalConfig.getIdentity(), set.globalConfig);
        ResourceConfigFacadeImpl facade = new ResourceConfigFacadeImpl();
        Field g = ResourceConfigFacadeImpl.class.getDeclaredField("gcf");
        g.setAccessible(true);
        g.set(facade, gcf);
        facade.resourceConfigs.put(emptied.globalConfig.getIdentity(), emptied);
        facade.resourceConfigs.put(set.globalConfig.getIdentity(), set);

        APIUpdateResourceConfigsMsg msg = new APIUpdateResourceConfigsMsg();
        msg.setResourceUuid("res1");
        msg.setResourceConfigs(Arrays.asList(item("emptied", ""), item("set", "s3cr3t")));
        facade.updateEach(msg);

        assertNull(emptied.loadConfig("res1"));
        assertFalse(emptied.store.containsKey("res1"));
        assertEquals(GlobalConfig.SECRET_MARK, set.loadConfig("res1").getValue());
        assertEquals("s3cr3t", set.store.get("res1"));
    }

    // a secret resource config whose public update runs the local update with the resource's type
    private SecretRc batchSecret(String name) {
        SecretRc r = new SecretRc() {
            @Override
            public void updateValue(String resourceUuid, String newValue) {
                try {
                    updateLocally(this, resourceUuid, newValue);
                } catch (Exception e) {
                    throw new RuntimeException(e);
                }
            }
        };
        r.globalConfig = globalWith("probe", name, "clearGlobal", true);
        r.wire(null, evtf);
        return r;
    }

    @Test
    public void theUpdateListenersGetClearValues() throws Exception {
        // a resource whose own clear value is in the store; on a remote node's update the listener re-reads clear
        rc.store.put("res1", "old");
        List<String> seen = new ArrayList<>();
        rc.installUpdateExtension((config, resourceUuid, resourceType, oldValue, newValue) ->
                seen.add(oldValue + "->" + newValue));

        // the node-2 path (localUpdate=false): no database write, the listener sees the clear old and new values
        Method update = ResourceConfig.class.getDeclaredMethod("updateValue", String.class, String.class,
                String.class, boolean.class);
        update.setAccessible(true);
        update.invoke(rc, "res1", "VmInstance", "new", false);

        assertEquals(Collections.singletonList("old->new"), seen);
    }

    @Test
    public void aSecretResourceDeleteRemovesBothTheRowAndTheStore() {
        rc.rows.add("res1");
        rc.store.put("res1", "s3cr3t");

        rc.deleteRows("res1");

        // neither the ResourceConfigVO row nor the store row survives, so nothing is left to read in clear
        assertFalse(rc.rows.contains("res1"));
        assertFalse(rc.store.containsKey("res1"));
        // deleteInDb is @Transactional so the two deletes also roll back together on a partial failure; that
        // atomicity-on-failure is provable only live
    }

    @Test
    public void aSecretResourceDeleteLocksItsSettingBeforeItRemovesAnything() throws Exception {
        // as every write of the setting: its GlobalConfigVO row locked first, so a delete on one node and a set of the
        // same resource on another take turns and leave no store row without its ResourceConfigVO row
        rc.rows.add("res1");
        rc.rowValues.put("res1", GlobalConfig.SECRET_MARK);
        rc.store.put("res1", "s3cr3t");
        Method delete = ResourceConfig.class.getDeclaredMethod("deleteValue", String.class, String.class, boolean.class);
        delete.setAccessible(true);
        delete.invoke(rc, "res1", "VmInstance", true);
        assertEquals(Arrays.asList("lock", "deleteRow", "deleteStore"), rc.writes);

        // pin: an ordinary setting's delete takes no lock and touches no store, as before
        SecretRc ord = new SecretRc();
        ord.globalConfig = global("v", false);
        ord.rows.add("res1");
        ord.deleteRows("res1");
        assertEquals(Collections.singletonList("deleteRow"), ord.writes);
    }

    @Test
    public void anOrdinaryResourceDeleteDoesNotTouchTheStore() {
        SecretRc ord = new SecretRc();
        ord.globalConfig = global("v", false);
        ord.rows.add("res1");
        ord.store.put("res1", "leftover");

        ord.deleteRows("res1");

        assertFalse(ord.rows.contains("res1"));     // the ResourceConfigVO row is removed as before
        assertTrue(ord.store.containsKey("res1"));  // an ordinary setting never touches the store
    }

    // ---- 25b: a secret resource setting is answered only as the mark; the events, the delete, the describe field ----

    // the effective configs a get answers for a resource, by the real getter (no parent here)
    @SuppressWarnings("unchecked")
    private List<ResourceConfigInventory> effective(String uuid) throws Exception {
        Object g = getter(Collections.emptyList());
        Method m = g.getClass().getDeclaredMethod("getConnectedResourceConfigs", String.class);
        m.setAccessible(true);
        return (List<ResourceConfigInventory>) m.invoke(g, uuid);
    }

    @Test
    public void aSecretResourceSettingIsAnsweredAsTheMarkByEveryGet() throws Exception {
        // R3: a resource with its own value, written by the real update path — the effective config the get answers is
        // read from the row the write left: the mark, never the clear value
        rc.updateValueInDb("res1", "VmInstance", "s3cr3t");
        List<ResourceConfigInventory> configs = effective("res1");
        assertEquals(1, configs.size());
        assertEquals(GlobalConfig.SECRET_MARK, configs.get(0).getValue());
        assertFalse(JSONObjectUtil.toJsonString(configs).contains("s3cr3t"));

        // R3: a resource with none of its own, falling back to the global value — the answer is the mark when a global
        // value is set, never the clear global value
        assertEquals(GlobalConfig.SECRET_MARK, ResourceConfigFacadeImpl.fallbackValue(rc));

        // and the empty string when no global value is set
        SecretRc unset = new SecretRc();
        unset.globalConfig = secretGlobal("");
        assertEquals("", ResourceConfigFacadeImpl.fallbackValue(unset));
    }

    @Test
    public void theUpdateAnswersInventoriesCarryTheMark() throws Exception {
        // R4: APIUpdateResourceConfigEvent.inventory is ResourceConfigInventory.valueOf(rc.loadConfig(uuid)) after
        // the real local update: the row it reads holds what that update wrote
        Method update = ResourceConfig.class.getDeclaredMethod("updateValue", String.class, String.class,
                String.class, boolean.class);
        update.setAccessible(true);
        update.invoke(rc, "res1", "VmInstance", "s3cr3t", true);

        ResourceConfigInventory inv = ResourceConfigInventory.valueOf(rc.loadConfig("res1"));
        assertEquals(GlobalConfig.SECRET_MARK, inv.getValue());
        assertFalse(JSONObjectUtil.toJsonString(inv).contains("s3cr3t"));
    }

    @Test
    public void theUpdateAndDeleteEventsCarryTheMark() throws Exception {
        // R5/D: the canonical update and delete events of a secret resource setting carry the mark only, never the
        // clear value
        rc.store.put("res1", "old");

        Method update = ResourceConfig.class.getDeclaredMethod("updateValue", String.class, String.class,
                String.class, boolean.class);
        update.setAccessible(true);
        update.invoke(rc, "res1", "VmInstance", "new", true);

        UpdateEvent up = (UpdateEvent) firedData.get(firedData.size() - 1);
        assertEquals(GlobalConfig.SECRET_MARK, up.getOldValue());
        assertFalse("old".equals(up.getOldValue()));

        Method delete = ResourceConfig.class.getDeclaredMethod("deleteValue", String.class, String.class, boolean.class);
        delete.setAccessible(true);
        delete.invoke(rc, "res1", "VmInstance", true);

        DeleteEvent del = (DeleteEvent) firedData.get(firedData.size() - 1);
        assertEquals(GlobalConfig.SECRET_MARK, del.getOldValue());
        assertFalse("old".equals(del.getOldValue()));
    }

    @Test
    public void aDeleteRemovesTheStoreRow() throws Exception {
        // D: a local delete removes both the ResourceConfigVO row and the store row, so nothing is left to read clear
        rc.rows.add("res1");
        rc.store.put("res1", "s3cr3t");

        Method delete = ResourceConfig.class.getDeclaredMethod("deleteValue", String.class, String.class, boolean.class);
        delete.setAccessible(true);
        delete.invoke(rc, "res1", "VmInstance", true);

        assertFalse(rc.rows.contains("res1"));
        assertNull(rc.readSecretStoreValue("res1"));   // the store row is gone
    }

    @SuppressWarnings("unchecked")
    private static void setResourceClasses(ResourceConfig rc, List<Class> classes) throws Exception {
        Field f = ResourceConfig.class.getDeclaredField("resourceClasses");
        f.setAccessible(true);
        f.set(rc, classes);
    }

    @Test
    public void theBindableConfigSaysSecret() throws Exception {
        // the describe API tells the page a bindable setting is secret
        setResourceClasses(rc, Collections.singletonList(org.zstack.header.vm.VmInstanceVO.class));
        APIGetResourceBindableConfigReply.ResourceBindableConfigStruct struct =
                APIGetResourceBindableConfigReply.ResourceBindableConfigStruct.valueOf(rc);
        assertEquals(Boolean.TRUE, struct.getSecret());
    }

    @Test
    public void anOrdinarySettingsAnswersAndOptionsAreUnchanged() throws Exception {
        // pin: an ordinary setting gets no secret flag on its describe answer, and falls back to its clear value
        SecretRc ord = new SecretRc();
        ord.globalConfig = global("v", false);
        setResourceClasses(ord, Collections.singletonList(org.zstack.header.vm.VmInstanceVO.class));

        assertEquals("v", ResourceConfigFacadeImpl.fallbackValue(ord));   // the clear global value, as before

        APIGetResourceBindableConfigReply.ResourceBindableConfigStruct struct =
                APIGetResourceBindableConfigReply.ResourceBindableConfigStruct.valueOf(ord);
        assertNull(struct.getSecret());
        assertFalse(JSONObjectUtil.toJsonString(struct).contains("secret"));
    }

    // ---- Fix round 1: R4 batch update event — the batch inventory masks a secret item too ----

    private static GlobalConfig globalWith(String category, String name, String value, boolean secret) {
        org.zstack.core.config.schema.GlobalConfig.Config c = new org.zstack.core.config.schema.GlobalConfig.Config();
        c.setCategory(category);
        c.setName(name);
        c.setType(String.class.getName());
        c.setSecret(secret);
        c.setValue(value);
        return GlobalConfig.valueOf(c);
    }

    // a resource config that, driven by the batch handler, writes nothing to a database and has no effective config,
    // so the batch inventory takes the fallback — the exact case the leak exposed
    private static SecretRc batchStub(GlobalConfig gc) {
        SecretRc rc = new SecretRc() {
            @Override
            public void updateValue(String resourceUuid, String newValue) { }

            @Override
            public List<ResourceConfigInventory> getEffectiveResourceConfigs(String resourceUuid) {
                return Collections.emptyList();
            }
        };
        rc.globalConfig = gc;
        return rc;
    }

    @Test
    @SuppressWarnings("unchecked")
    public void theBatchUpdateEventInventoryCarriesTheMark() throws Exception {
        // R4 batch event: the batch update event's inventories are built by ResourceConfigFacadeImpl's
        // batchUpdateInventories (which the APIUpdateResourceConfigsMsg handler calls). A secret item whose effective
        // configs are empty — an item whose per-item update was swallowed by the batch try/catch, or a resource with
        // no own value and no parent row — must answer the mark there, never the clear global value, in the API
        // response, the audit response and the bus. An ordinary item still carries its real value.
        // (The handler itself cannot be invoked whole in a unit test: it ends in bus.publish, and CloudBus references
        // a servlet class absent from the test classpath, so neither a Proxy nor an implementation of it can be made.)
        ResourceConfigFacadeImpl facade = new ResourceConfigFacadeImpl();

        SecretRc secret = batchStub(globalWith("probe", "secretKey", "clearGlobal", true));
        SecretRc ordinary = batchStub(globalWith("probe", "plainKey", "plainValue", false));

        Field rcf = ResourceConfigFacadeImpl.class.getDeclaredField("resourceConfigs");
        rcf.setAccessible(true);
        Map<String, ResourceConfig> configs = (Map<String, ResourceConfig>) rcf.get(facade);
        configs.put("probe.secretKey", secret);
        configs.put("probe.plainKey", ordinary);

        List<ResourceConfigStruct> inventories =
                facade.batchUpdateInventories(Arrays.asList("probe.secretKey", "probe.plainKey"), "res1");

        assertNotNull(inventories);
        Map<String, String> valueByName = new HashMap<>();
        for (ResourceConfigStruct s : inventories) {
            valueByName.put(s.getName(), s.getValue());
        }

        assertEquals(GlobalConfig.SECRET_MARK, valueByName.get("secretKey"));
        assertFalse("clearGlobal".equals(valueByName.get("secretKey")));
        assertEquals("plainValue", valueByName.get("plainKey"));   // pin: an ordinary item keeps its real value
    }

    // ---- 25c: L4, the config's own log lines print the mark; (5) admin only ----

    // the messages ResourceConfig's logger prints while a call runs, at DEBUG and above
    private static List<String> logsOf(Runnable call) {
        List<String> logged = Collections.synchronizedList(new ArrayList<>());
        String loggerName = ResourceConfig.class.getName();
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
    public void theConfigLogLinesPrintTheMark() throws Exception {
        // L4: the update log line of a secret resource setting prints the mark, never the clear old or new value
        rc.store.put("res1", "old");
        Method update = ResourceConfig.class.getDeclaredMethod("updateValue", String.class, String.class,
                String.class, boolean.class);
        update.setAccessible(true);
        List<String> logs = logsOf(() -> {
            try {
                update.invoke(rc, "res1", "VmInstance", "new", true);
            } catch (Exception e) {
                throw new RuntimeException(e);
            }
        });

        String updated = logs.stream().filter(l -> l.contains("updated resource config")).findFirst()
                .orElseThrow(() -> new AssertionError("no update log line: " + logs));
        assertFalse(updated, updated.contains("old"));
        assertFalse(updated, updated.contains("new"));
        assertTrue(updated, updated.contains(GlobalConfig.SECRET_MARK + " to " + GlobalConfig.SECRET_MARK));
    }

    // the messages ResourceConfigFacadeImpl's logger prints while a call runs, at DEBUG and above
    private static List<String> facadeLogsOf(Runnable call) {
        List<String> logged = Collections.synchronizedList(new ArrayList<>());
        String loggerName = ResourceConfigFacadeImpl.class.getName();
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

    // a resource config whose per-item update fails, as a validator's refusal or a database error makes it
    private static SecretRc failing(GlobalConfig gc) {
        SecretRc rc = new SecretRc() {
            @Override
            public void updateValue(String resourceUuid, String newValue) {
                throw new org.zstack.core.config.GlobalConfigException("refused");
            }
        };
        rc.globalConfig = gc;
        return rc;
    }

    private static APIUpdateResourceConfigsMsg.ResourceConfigAO item(String name, String value) {
        APIUpdateResourceConfigsMsg.ResourceConfigAO ao = new APIUpdateResourceConfigsMsg.ResourceConfigAO();
        ao.setCategory("probe");
        ao.setName(name);
        ao.setValue(value);
        return ao;
    }

    @Test
    @SuppressWarnings("unchecked")
    public void aFailedBatchItemsLogLineHoldsTheMarkNotTheValue() throws Exception {
        GlobalConfig secretGc = globalWith("probe", "secretKey", "", true);
        GlobalConfig plainGc = globalWith("probe", "plainKey", "", false);
        GlobalConfigFacadeImpl gcf = new GlobalConfigFacadeImpl();
        gcf.getAllConfig().put(secretGc.getIdentity(), secretGc);
        gcf.getAllConfig().put(plainGc.getIdentity(), plainGc);

        ResourceConfigFacadeImpl facade = new ResourceConfigFacadeImpl();
        Field g = ResourceConfigFacadeImpl.class.getDeclaredField("gcf");
        g.setAccessible(true);
        g.set(facade, gcf);
        facade.resourceConfigs.put(secretGc.getIdentity(), failing(secretGc));
        facade.resourceConfigs.put(plainGc.getIdentity(), failing(plainGc));

        APIUpdateResourceConfigsMsg msg = new APIUpdateResourceConfigsMsg();
        msg.setResourceUuid("res1");
        msg.setResourceConfigs(Arrays.asList(item("secretKey", "made-up-secret-7c1"), item("plainKey", "plain-v")));

        List<String> logs = facadeLogsOf(() -> facade.updateEach(msg));

        String secretLine = logs.stream().filter(l -> l.contains("secretKey")).findFirst()
                .orElseThrow(() -> new AssertionError("no failure line: " + logs));
        assertFalse(secretLine, secretLine.contains("made-up-secret-7c1"));
        assertTrue(secretLine, secretLine.contains(GlobalConfig.SECRET_MARK));
        // pin: an ordinary item's failure line keeps its value, as before
        String plainLine = logs.stream().filter(l -> l.contains("plainKey")).findFirst()
                .orElseThrow(() -> new AssertionError("no failure line: " + logs));
        assertTrue(plainLine, plainLine.contains("plain-v"));
    }

    // GlobalConfigFacadeImpl with the installed plugins of the platform's plugin table stood in for
    static class Facade extends GlobalConfigFacadeImpl {
        final java.util.Set<String> installed = new java.util.HashSet<>();
        // the identities whose store holds values while no loaded definition declares them secret (decided and
        // tested in core: GlobalConfig.refusesValue)
        final java.util.Set<String> storedWithoutDefinition = new java.util.HashSet<>();

        @Override
        protected java.util.Set<String> installedPluginIds() {
            return installed;
        }

        @Override
        public boolean takesNoValue(GlobalConfig config) {
            return storedWithoutDefinition.contains(config.getIdentity());
        }

        @Override
        public boolean removableWithoutDefinition(GlobalConfig config) {
            return storedWithoutDefinition.contains(config.getIdentity());
        }
    }

    private static <T extends org.zstack.header.message.APIMessage> T by(String account, T msg) {
        SessionInventory session = new SessionInventory();
        session.setAccountUuid(account);
        session.setUserUuid(account);
        msg.setSession(session);
        return msg;
    }

    @Test
    @SuppressWarnings("unchecked")
    public void aSettingOfAPluginNotLoadedIsNotWrittenPerResource() throws Exception {
        Facade gcf = new Facade();
        gcf.installed.add("probe");
        // probe.key, as the node took it from its database row at start: no definition, so not known to be secret
        GlobalConfig row = global("*****", false);
        gcf.getAllConfig().put(row.getIdentity(), row);
        Field u = GlobalConfigFacadeImpl.class.getDeclaredField("undefinedAtStart");
        u.setAccessible(true);
        ((java.util.Set<String>) u.get(gcf)).add(row.getIdentity());

        ResourceConfigApiInterceptor check = new ResourceConfigApiInterceptor();
        Field g = ResourceConfigApiInterceptor.class.getDeclaredField("gcf");
        g.setAccessible(true);
        g.set(check, gcf);

        // the admin's update and batch update, which carry a value, are refused, naming the setting
        assertEquals(row, check.notLoadedPluginConfig(updateBy(ADMIN, "probe", "key")));
        APIUpdateResourceConfigsMsg batch = by(ADMIN, new APIUpdateResourceConfigsMsg());
        batch.setResourceUuid("res1");
        batch.setResourceConfigs(Collections.singletonList(item("key", "s3cr3t")));
        assertEquals(row, check.notLoadedPluginConfig(batch));
        // an ordinary setting of a plugin not loaded takes no write at all, a delete included
        APIDeleteResourceConfigMsg delete = by(ADMIN, new APIDeleteResourceConfigMsg());
        delete.setCategory("probe");
        delete.setName("key");
        delete.setResourceUuid("res1");
        assertEquals(row, check.notLoadedPluginConfig(delete));
        assertFalse(check.deletesWithoutDefinition(delete, row));
        // with values in the store the delete only removes them: let through, also past the missing binding
        gcf.storedWithoutDefinition.add(row.getIdentity());
        assertNull(check.notLoadedPluginConfig(delete));
        assertTrue(check.deletesWithoutDefinition(delete, row));
        gcf.storedWithoutDefinition.clear();
        // another session gets the answer it got before: the checks after the admin check do not name the plugin
        assertNull(check.notLoadedPluginConfig(updateBy(TENANT, "probe", "key")));
        assertFalse(check.deletesWithoutDefinition(by(TENANT, delete), row));

        // once the plugin is loaded the check lets it through to the usual rules
        Field pc = GlobalConfigFacadeImpl.class.getDeclaredField("pluginConfigs");
        pc.setAccessible(true);
        ((Map<String, java.util.Set<String>>) pc.get(gcf)).put("probe", Collections.emptySet());
        assertNull(check.notLoadedPluginConfig(updateBy(ADMIN, "probe", "key")));
    }

    @Test
    @SuppressWarnings("unchecked")
    public void aSettingWithStoredSecretsAndNoDefinitionTakesNoValuePerResource() throws Exception {
        Facade gcf = new Facade();
        // probe.gone: the loaded version no longer declares it, or its plugin was uninstalled with its data kept,
        // while the store holds its values
        GlobalConfig row = global("*****", false);
        gcf.getAllConfig().put(row.getIdentity(), row);
        gcf.storedWithoutDefinition.add(row.getIdentity());

        ResourceConfigApiInterceptor check = new ResourceConfigApiInterceptor();
        Field g = ResourceConfigApiInterceptor.class.getDeclaredField("gcf");
        g.setAccessible(true);
        g.set(check, gcf);

        // the admin's update and batch update are refused
        assertEquals(row, check.storedSecretConfig(updateBy(ADMIN, "probe", "key")));
        APIUpdateResourceConfigsMsg batch = by(ADMIN, new APIUpdateResourceConfigsMsg());
        batch.setResourceUuid("res1");
        batch.setResourceConfigs(Collections.singletonList(item("key", "s3cr3t")));
        assertEquals(row, check.storedSecretConfig(batch));
        // a delete is let through, and removes the store row with the platform's row (deleteWithoutDefinition)
        APIDeleteResourceConfigMsg delete = by(ADMIN, new APIDeleteResourceConfigMsg());
        delete.setCategory("probe");
        delete.setName("key");
        delete.setResourceUuid("res1");
        assertNull(check.storedSecretConfig(delete));
        assertTrue(check.deletesWithoutDefinition(delete, row));
        // the admin check first: another session's write gets the answer it got before
        assertNull(check.storedSecretConfig(updateBy(TENANT, "probe", "key")));
        assertNull(check.pluginConfigRefused(updateBy(TENANT, "probe", "key")));
    }

    // the facade whose registry the request-log and bus maskers read, registered once as the facade's start does
    private static ResourceConfigFacadeImpl maskingFacade;

    @SuppressWarnings("unchecked")
    private static synchronized ResourceConfigFacadeImpl maskingFacade() throws Exception {
        if (maskingFacade == null) {
            GlobalConfigFacadeImpl gcf = new GlobalConfigFacadeImpl();
            // probe.gone: known from its row alone (its plugin not loaded, uninstalled, or the setting dropped)
            GlobalConfig gone = globalWith("probe", "gone", GlobalConfig.SECRET_MARK, false);
            GlobalConfig plain = globalWith("probe", "plain", "v", false);
            gcf.getAllConfig().put(gone.getIdentity(), gone);
            gcf.getAllConfig().put(plain.getIdentity(), plain);
            Field u = GlobalConfigFacadeImpl.class.getDeclaredField("undefinedAtStart");
            u.setAccessible(true);
            ((java.util.Set<String>) u.get(gcf)).add(gone.getIdentity());
            maskingFacade = new ResourceConfigFacadeImpl();
            Field g = ResourceConfigFacadeImpl.class.getDeclaredField("gcf");
            g.setAccessible(true);
            g.set(maskingFacade, gcf);
            // a started platform has these maskers already, with the settings it knows
            LOG_MASKS.clear("messageMaskers");
            ResourceConfigFacadeImpl.registerSecretLogMaskers(maskingFacade::isSecretSetting);
        }
        return maskingFacade;
    }

    private static String requestBody(String name, String value) {
        Map<String, String> path = new HashMap<>();
        path.put("category", "probe");
        path.put("name", name);
        return org.zstack.core.log.LogSafeGson.maskRequestBody(org.zstack.core.config.APIUpdateGlobalConfigMsg.class,
                "updateGlobalConfig", path, "{\"updateGlobalConfig\":{\"value\":\"" + value + "\"}}");
    }

    @Test
    public void aValueForASettingWithoutADefinitionIsMaskedInTheLogs() throws Exception {
        maskingFacade();
        // the request log's body, for a setting without a loaded definition and for one that does not exist
        String gone = requestBody("gone", "typed-secret-3");
        assertFalse(gone, gone.contains("typed-secret-3"));
        assertTrue(gone, gone.contains(GlobalConfig.SECRET_MARK));
        String missing = requestBody("nothing", "typed-secret-3");
        assertFalse(missing, missing.contains("typed-secret-3"));

        // the bus and WARN dumps (and the stored request, which follows them) of the three messages
        APIUpdateResourceConfigMsg resource = new APIUpdateResourceConfigMsg();
        resource.setCategory("probe");
        resource.setName("gone");
        resource.setResourceUuid("res1");
        resource.setValue("typed-secret-3");
        String dump = org.zstack.core.cloudbus.CloudBusGson.toLogSafeJson(resource);
        assertFalse(dump, dump.contains("typed-secret-3"));
        APIUpdateResourceConfigsMsg batch = new APIUpdateResourceConfigsMsg();
        batch.setResourceUuid("res1");
        batch.setResourceConfigs(Arrays.asList(item("gone", "typed-secret-3"), item("plain", "plain-v")));
        dump = org.zstack.core.cloudbus.CloudBusGson.toLogSafeJson(batch);
        assertFalse(dump, dump.contains("typed-secret-3"));
        assertTrue(dump, dump.contains("plain-v"));

        // pin: a defined ordinary setting's body is the very string given, its message printed as given
        String body = "{\"updateGlobalConfig\":{\"value\":\"plain-v\"}}";
        Map<String, String> path = new HashMap<>();
        path.put("category", "probe");
        path.put("name", "plain");
        assertSame(body, org.zstack.core.log.LogSafeGson.maskRequestBody(
                org.zstack.core.config.APIUpdateGlobalConfigMsg.class, "updateGlobalConfig", path, body));
        org.zstack.core.config.APIUpdateGlobalConfigMsg ordinary = new org.zstack.core.config.APIUpdateGlobalConfigMsg();
        ordinary.setCategory("probe");
        ordinary.setName("plain");
        ordinary.setValue("plain-v");
        assertTrue(org.zstack.core.cloudbus.CloudBusGson.toLogSafeJson(ordinary).contains("plain-v"));
    }

    @Test
    public void theLegacyApiControllersErrorLineMasksTheValue() throws Exception {
        maskingFacade();
        // POST /zstack/api carries {"<message class>": {...}}; its error line and answer print the body
        String secret = "{\"org.zstack.resourceconfig.APIUpdateResourceConfigMsg\":{\"category\":\"probe\","
                + "\"name\":\"gone\",\"resourceUuid\":\"res1\",\"value\":\"typed-secret-4\"}}";
        String logged = org.zstack.core.rest.RESTApiController.loggedBody(secret);
        assertFalse(logged, logged.contains("typed-secret-4"));
        assertTrue(logged, logged.contains(GlobalConfig.SECRET_MARK));

        // pin: an ordinary message's body, a body naming no class and one that is no JSON are the very text given
        String plain = "{\"org.zstack.resourceconfig.APIUpdateResourceConfigMsg\":{\"category\":\"probe\","
                + "\"name\":\"plain\",\"resourceUuid\":\"res1\",\"value\":\"plain-v\"}}";
        assertSame(plain, org.zstack.core.rest.RESTApiController.loggedBody(plain));
        String unknown = "{\"org.zstack.NoSuchMsg\":{\"value\":\"x\"}}";
        assertSame(unknown, org.zstack.core.rest.RESTApiController.loggedBody(unknown));
        String notJson = "value=typed";
        assertSame(notJson, org.zstack.core.rest.RESTApiController.loggedBody(notJson));
    }

    private static final String ADMIN = AccountConstant.INITIAL_SYSTEM_ADMIN_UUID;
    private static final String TENANT = "1f2e3d4c5b6a49788796a5b4c3d2e1f0";

    private static APIUpdateResourceConfigMsg updateBy(String account, String category, String name) {
        APIUpdateResourceConfigMsg msg = new APIUpdateResourceConfigMsg();
        msg.setCategory(category);
        msg.setName(name);
        msg.setResourceUuid("res1");
        msg.setValue("s3cr3t");
        SessionInventory session = new SessionInventory();
        session.setAccountUuid(account);
        session.setUserUuid(account);
        msg.setSession(session);
        return msg;
    }

    @Test
    @SuppressWarnings("unchecked")
    public void aNonAdminCannotSetIt() throws Exception {
        // point (5), pinned: a plugin's secret setting is set by the admin only; a non-admin update is refused by the
        // same interceptor rule that guards every plugin setting (ResourceConfigApiInterceptor.pluginConfigRefused)
        GlobalConfigFacadeImpl gcf = new GlobalConfigFacadeImpl();
        GlobalConfig secret = secretGlobal("");   // probe.key, declared secret
        gcf.getAllConfig().put(secret.getIdentity(), secret);
        Field pc = GlobalConfigFacadeImpl.class.getDeclaredField("pluginConfigs");
        pc.setAccessible(true);
        ((Map<String, java.util.Set<String>>) pc.get(gcf)).put("probe",
                Collections.singleton(secret.getIdentity()));

        ResourceConfigApiInterceptor check = new ResourceConfigApiInterceptor();
        Field g = ResourceConfigApiInterceptor.class.getDeclaredField("gcf");
        g.setAccessible(true);
        g.set(check, gcf);

        // a non-admin's update of the secret setting is refused (the config is returned, so intercept() throws)
        assertNotNull(check.pluginConfigRefused(updateBy(TENANT, "probe", "key")));
        // the admin may set it
        assertNull(check.pluginConfigRefused(updateBy(ADMIN, "probe", "key")));
    }
}
