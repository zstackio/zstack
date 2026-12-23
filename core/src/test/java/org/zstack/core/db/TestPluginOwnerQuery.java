package org.zstack.core.db;

import org.junit.Test;
import org.springframework.orm.jpa.EntityManagerHolder;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.zstack.header.exception.CloudRuntimeException;
import org.zstack.header.identity.OwnedByAccount;
import org.zstack.header.vo.ResourceVO;
import org.zstack.header.tag.TagPatternVO;

import javax.persistence.EntityManager;
import javax.persistence.EntityManagerFactory;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.Map;

import static org.junit.Assert.*;

public class TestPluginOwnerQuery {
    abstract static class OwnedRecordVO implements OwnedByAccount {}
    static class OtherRecordVO {}
    static class SecondPluginResourceVO extends ResourceVO implements OwnedByAccount {
        private String accountUuid;
        @Override
        public String getAccountUuid() {
            return accountUuid;
        }
        @Override
        public void setAccountUuid(String accountUuid) {
            this.accountUuid = accountUuid;
        }
    }
    static class PluginResourceVO extends ResourceVO implements OwnedByAccount {
        private String accountUuid;
        @Override
        public String getAccountUuid() {
            return accountUuid;
        }
        @Override
        public void setAccountUuid(String accountUuid) {
            this.accountUuid = accountUuid;
        }
    }

    /** Statements hold their values, and one with a thousand uuids comes only once. */
    @Test
    public void aLongStatementIsNotKept() throws Exception {
        Field f = FeaturePluginPersistenceUnits.class.getDeclaredField("unitOfStatement");
        f.setAccessible(true);
        Map<?, ?> kept = (Map<?, ?>) f.get(null);
        String statement = "select r from AccountResourceRefVO r where r.accountUuid = 'a-short-one'";
        String uuids = String.join(",", Collections.nCopies(1000, "'0123456789abcdef0123456789abcdef'"));
        FeaturePluginPersistenceUnits.unitOfStatement(statement);
        FeaturePluginPersistenceUnits.unitOfStatement(statement + " and r.resourceUuid in (" + uuids + ")");
        assertTrue(kept.containsKey(statement));
        assertTrue(kept.keySet().stream().allMatch(s -> s.toString().length() < 4000));
    }

    @Test
    public void persistFlushesOnlyPluginResourcesBeforeOwnerInsertion() throws Exception {
        ClassLoader cl = getClass().getClassLoader();
        List<String> calls = new ArrayList<>();
        EntityManagerFactory factory = (EntityManagerFactory) Proxy.newProxyInstance(cl,
                new Class<?>[]{EntityManagerFactory.class}, (proxy, method, args) ->
                        "hashCode".equals(method.getName()) ? System.identityHashCode(proxy) : null);
        EntityManager plugin = (EntityManager) Proxy.newProxyInstance(cl, new Class<?>[]{EntityManager.class},
                (proxy, method, args) -> {
                    calls.add("plugin." + method.getName());
                    return null;
                });
        EntityManager nativeManager = (EntityManager) Proxy.newProxyInstance(cl, new Class<?>[]{EntityManager.class},
                (proxy, method, args) -> {
                    calls.add("platform." + method.getName());
                    return null;
                });
        Field platform = FeaturePluginPersistenceUnits.class.getDeclaredField("platform");
        platform.setAccessible(true);
        Object previous = platform.get(null);
        FeaturePluginPersistenceUnits.register("owner-order", factory, null,
                Arrays.asList(PluginResourceVO.class, OtherRecordVO.class));
        TransactionSynchronizationManager.initSynchronization();
        try {
            TransactionSynchronizationManager.bindResource(factory, new EntityManagerHolder(plugin));
            EntityManager routed = FeaturePluginPersistenceUnits.routing(nativeManager);
            // Exercise the routing proxy before the caller-side persist aspects run.
            Method persist = EntityManager.class.getMethod("persist", Object.class);
            persist.invoke(routed, new OtherRecordVO());
            persist.invoke(routed, new ResourceVO());
            assertEquals(Arrays.asList("plugin.persist", "platform.persist"), calls);
            persist.invoke(routed, new PluginResourceVO());
            assertEquals(Arrays.asList("plugin.persist", "platform.persist", "plugin.persist",
                    "platform.flush", "plugin.flush"), calls);
        } finally {
            TransactionSynchronizationManager.unbindResourceIfPossible(factory);
            TransactionSynchronizationManager.clearSynchronization();
            FeaturePluginPersistenceUnits.unregister("owner-order");
            platform.set(null, previous);
        }
    }

    @Test
    public void onlyTheOwnerFilterMayCrossIntoThePlatformUnit() {
        EntityManagerFactory factory = (EntityManagerFactory) Proxy.newProxyInstance(getClass().getClassLoader(),
                new Class<?>[]{EntityManagerFactory.class}, (proxy, method, args) -> null);
        String query = "SELECT r FROM OwnedRecordVO r";
        String where = " WHERE " + FeaturePluginPersistenceUnits.ownerRestriction("r", "'A','B'", OwnedRecordVO.class);
        FeaturePluginPersistenceUnits.register("owner-test", factory, null,
                Arrays.asList(OwnedRecordVO.class, OtherRecordVO.class));
        try {
            assertEquals("owner-test", FeaturePluginPersistenceUnits.unitOfStatement(query + where).pluginId);
            assertNull(FeaturePluginPersistenceUnits.unitOfStatement("SELECT a FROM AccountResourceRefVO a"));
            for (String invalid : Arrays.asList(query + ", AccountResourceRefVO a",
                    query + ", AccountResourceRefVO a" + where, query + ", RoleVO t" + where,
                    query + " WHERE r.uuid IN (SELECT a.resourceUuid FROM AccountResourceRefVO a)",
                    "DELETE FROM OwnedRecordVO r" + where, "SELECT r FROM OtherRecordVO r" + where,
                    query + where.replace(OwnedRecordVO.class.getName(), OtherRecordVO.class.getName()))) {
                assertThrows(CloudRuntimeException.class, () -> FeaturePluginPersistenceUnits.unitOfStatement(invalid));
            }
        } finally {
            FeaturePluginPersistenceUnits.unregister("owner-test");
        }
        assertNull(FeaturePluginPersistenceUnits.unitOfStatement(query + where));
    }
    @Test
    public void onlyTransferredTypesMayReadTheNativeShareWithinTheSameAccountScope() {
        EntityManagerFactory factory = (EntityManagerFactory) Proxy.newProxyInstance(getClass().getClassLoader(),
                new Class<?>[]{EntityManagerFactory.class}, (proxy, method, args) -> null);
        String query = "SELECT r FROM PluginResourceVO r WHERE ";
        FeaturePluginPersistenceUnits.register("transfer", factory, null, Arrays.asList(PluginResourceVO.class),
                Arrays.asList(PluginResourceVO.class.getName()));
        String filter;
        try {
            filter = FeaturePluginPersistenceUnits.ownerRestriction("r", "'A','B'", PluginResourceVO.class);
            assertEquals("transfer", FeaturePluginPersistenceUnits.unitOfStatement(query + filter).pluginId);
            for (String invalid : Arrays.asList(query.replace(" r WHERE", " r, SharedResourceVO s WHERE") + filter,
                    query + filter.replace("s.receiverAccountUuid IN ('A','B')", "s.receiverAccountUuid IN ('C')"),
                    query.replace("SELECT r", "DELETE") + filter)) {
                assertThrows(CloudRuntimeException.class, () -> FeaturePluginPersistenceUnits.unitOfStatement(invalid));
            }
        } finally {
            FeaturePluginPersistenceUnits.unregister("transfer");
        }
        FeaturePluginPersistenceUnits.register("ordinary", factory, null, Arrays.asList(PluginResourceVO.class));
        try {
            assertThrows(CloudRuntimeException.class, () -> FeaturePluginPersistenceUnits.unitOfStatement(query + filter));
        } finally {
            FeaturePluginPersistenceUnits.unregister("ordinary");
        }
    }

    @Test
    public void onlyCorrelatedTagReadsForPluginResourcesMayCrossIntoThePlatformUnit() {
        EntityManagerFactory factory = (EntityManagerFactory) Proxy.newProxyInstance(getClass().getClassLoader(),
                new Class<?>[]{EntityManagerFactory.class}, (proxy, method, args) -> null);
        EntityManagerFactory secondFactory = (EntityManagerFactory) Proxy.newProxyInstance(getClass().getClassLoader(),
                new Class<?>[]{EntityManagerFactory.class}, (proxy, method, args) -> null);
        FeaturePluginPersistenceUnits.register("tag-read-test", factory, null,
                Arrays.asList(PluginResourceVO.class));
        FeaturePluginPersistenceUnits.register("tag-read-peer", secondFactory, null,
                Arrays.asList(SecondPluginResourceVO.class));
        try {
            String systemTag = "SELECT r FROM PluginResourceVO r WHERE r.uuid IN "
                    + "(SELECT tagvo.resourceUuid FROM SystemTagVO tagvo WHERE tagvo.tag = 'x')";
            String userTag = "SELECT r FROM PluginResourceVO r WHERE r.uuid NOT IN "
                    + "(SELECT tagvo.resourceUuid FROM UserTagVO tagvo WHERE tagvo.tag = 'x')";
            String negatedSystemTag = "SELECT r FROM PluginResourceVO r WHERE r.uuid NOT IN "
                    + "(SELECT tagvo.resourceUuid FROM SystemTagVO tagvo WHERE tagvo.uuid IN "
                    + "(SELECT tagvo_.uuid FROM SystemTagVO tagvo_ WHERE tagvo_.tag = 'x'))";
            for (String query : Arrays.asList(systemTag, userTag, negatedSystemTag)) {
                assertEquals("tag-read-test", FeaturePluginPersistenceUnits.unitOfStatement(query).pluginId);
            }

            assertNull(FeaturePluginPersistenceUnits.unitOfStatement(
                    "SELECT t FROM SystemTagVO t WHERE t.tag = 'x'"));
            assertNull(FeaturePluginPersistenceUnits.unitOfStatement(
                    "SELECT p FROM TagPatternVO p"));
            assertNull(FeaturePluginPersistenceUnits.ownerOf(TagPatternVO.class.getSimpleName()));
            assertNull(FeaturePluginPersistenceUnits.ownerOf("SystemTagVO"));
            assertNull(FeaturePluginPersistenceUnits.ownerOf("UserTagVO"));
            assertNull(FeaturePluginPersistenceUnits.ownerOf("ResourceVO"));
            for (String invalid : Arrays.asList(
                    "DELETE FROM PluginResourceVO r WHERE r.uuid IN "
                            + "(SELECT t.resourceUuid FROM SystemTagVO t WHERE t.tag = 'x')",
                    "SELECT r FROM PluginResourceVO r WHERE r.uuid IN "
                            + "(SELECT t.resourceUuid FROM SystemTagVO t WHERE t.tag = 'x') OR t.tag = 'y'",
                    "SELECT r FROM PluginResourceVO r, SecondPluginResourceVO s WHERE r.uuid IN "
                            + "(SELECT t.resourceUuid FROM SystemTagVO t WHERE t.tag = 'x')",
                    "SELECT r FROM PluginResourceVO r, HostVO h WHERE r.uuid IN "
                            + "(SELECT t.resourceUuid FROM SystemTagVO t WHERE t.tag = 'x')",
                    "SELECT r FROM PluginResourceVO r, TagPatternVO p WHERE r.uuid IN "
                            + "(SELECT t.resourceUuid FROM UserTagVO t WHERE t.tag = 'x')",
                    "DELETE FROM PluginResourceVO r WHERE r.uuid IN "
                            + "(SELECT t.resourceUuid FROM UserTagVO t WHERE t.tag = 'x')",
                    "SELECT r FROM PluginResourceVO r WHERE r.uuid IN "
                            + "(SELECT t.resourceUuid FROM SystemTagVO t, HostVO h WHERE t.tag = 'x')")) {
                assertThrows(CloudRuntimeException.class,
                        () -> FeaturePluginPersistenceUnits.unitOfStatement(invalid));
            }
        } finally {
            FeaturePluginPersistenceUnits.unregister("tag-read-peer");
            FeaturePluginPersistenceUnits.unregister("tag-read-test");
        }
        assertNull(FeaturePluginPersistenceUnits.unitOfStatement(
                "SELECT r FROM PluginResourceVO r WHERE r.uuid IN "
                        + "(SELECT tagvo.resourceUuid FROM SystemTagVO tagvo WHERE tagvo.tag = 'x')"));
    }
}
