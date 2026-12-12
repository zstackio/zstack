package org.zstack.resourceconfig;

import org.junit.Before;
import org.junit.Test;
import org.zstack.core.config.GlobalConfig;

import javax.persistence.Tuple;
import javax.persistence.TupleElement;
import java.lang.reflect.Constructor;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

/**
 * A per-resource setting a plugin declares secret: the two loaders read the clear value from PluginSecretConfigVO, the
 * getter's own value and its parent fallback included; the write puts the mark into the ResourceConfigVO row and the
 * clear value into the store; the update listeners see clear values. Run without a database, the store stood in for by
 * an in-memory map.
 */
public class TestSecretPluginResourceSettings {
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
            rows.remove(resourceUuid);
        }

        @Override
        protected void deleteSecretResourceStore(String resourceUuid) {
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

        @Override
        protected void writeSecretResourceRowMark(String resourceUuid, String resourceType) {
            markedRow = GlobalConfig.SECRET_MARK;
        }

        @Override
        protected void writeSecretResourceStoreValue(String resourceUuid, String resourceType, String clearValue) {
            storedClear = clearValue;
        }
    }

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
    }

    // the private inner getter, built with the outer instance and a parent SQL
    private Object getter(List<String> parentSql) throws Exception {
        Class<?> gc = Class.forName("org.zstack.resourceconfig.ResourceConfig$ResourceConfigGetter");
        Constructor<?> ctor = gc.getDeclaredConstructor(ResourceConfig.class);
        ctor.setAccessible(true);
        Object g = ctor.newInstance(rc);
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
        rc.writeSecretResourceValue("res1", "VmInstance", "s3cr3t");
        assertEquals(GlobalConfig.SECRET_MARK, rc.markedRow);  // the ResourceConfigVO row: the mark
        assertEquals("s3cr3t", rc.storedClear);               // the store: the clear value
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
    public void anOrdinaryResourceDeleteDoesNotTouchTheStore() {
        SecretRc ord = new SecretRc();
        ord.globalConfig = global("v", false);
        ord.rows.add("res1");
        ord.store.put("res1", "leftover");

        ord.deleteRows("res1");

        assertFalse(ord.rows.contains("res1"));     // the ResourceConfigVO row is removed as before
        assertTrue(ord.store.containsKey("res1"));  // an ordinary setting never touches the store
    }
}
