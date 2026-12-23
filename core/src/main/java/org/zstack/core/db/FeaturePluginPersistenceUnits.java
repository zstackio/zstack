package org.zstack.core.db;

import org.hibernate.Session;
import org.hibernate.SessionFactory;
import org.springframework.core.io.DefaultResourceLoader;
import org.springframework.jdbc.datasource.DataSourceUtils;
import org.springframework.orm.jpa.EntityManagerHolder;
import org.springframework.orm.jpa.LocalContainerEntityManagerFactoryBean;
import org.springframework.orm.jpa.SharedEntityManagerCreator;
import org.springframework.orm.jpa.vendor.HibernateJpaDialect;
import org.springframework.orm.jpa.vendor.HibernateJpaVendorAdapter;
import org.springframework.transaction.support.TransactionSynchronizationAdapter;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.zstack.header.exception.CloudRuntimeException;
import org.zstack.header.identity.AccountResourceRefVO;
import org.zstack.header.identity.OwnedByAccount;
import org.zstack.header.identity.SharedResourceVO;
import org.zstack.header.tag.SystemTagVO;
import org.zstack.header.tag.TagPatternVO;
import org.zstack.header.tag.UserTagVO;
import org.zstack.header.vo.ResourceVO;
import org.zstack.utils.Utils;
import org.zstack.utils.data.JpqlEntityNames;
import org.zstack.utils.logging.CLogger;

import javax.persistence.EntityManager;
import javax.persistence.EntityManagerFactory;
import javax.persistence.criteria.AbstractQuery;
import javax.persistence.criteria.CriteriaDelete;
import javax.persistence.criteria.CriteriaUpdate;
import javax.persistence.criteria.Root;
import javax.sql.DataSource;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.sql.Connection;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * The persistence units of feature plugins loaded at runtime. The platform's unit is built once at start and cannot
 * take new entities, so each plugin has a unit of its own on the platform's data source. {@link DatabaseFacadeImpl}
 * hands out an EntityManager that sends each call to the unit that maps its entities, so Q, SQL and dbf work on plugin
 * entities unchanged. Inside a platform transaction a plugin unit uses the transaction's JDBC connection, so plugin and
 * platform changes commit or roll back together.
 */
public class FeaturePluginPersistenceUnits {
    private static final CLogger logger = Utils.getLogger(FeaturePluginPersistenceUnits.class);
    private static final Object PLATFORM = new Object();
    private static final int MAX_CACHED_STATEMENTS = 10000;
    // a statement holds its values; one with many of them comes once and takes much memory
    private static final int MAX_CACHED_LENGTH = 4000;

    static class Unit {
        final String pluginId;
        final EntityManagerFactory emf;
        final DataSource dataSource;
        final EntityManager shared;
        final Set<Class<?>> entities;
        final Set<String> sharedResources;

        Unit(String pluginId, EntityManagerFactory emf, DataSource dataSource, Collection<Class<?>> entities,
             Collection<String> shared) {
            this.sharedResources = new HashSet<>(shared);
            this.pluginId = pluginId;
            this.emf = emf;
            this.dataSource = dataSource;
            this.shared = SharedEntityManagerCreator.createSharedEntityManager(emf);
            this.entities = new HashSet<>(entities);
        }
    }

    private static final Map<String, Unit> units = new ConcurrentHashMap<>();
    private static volatile Map<Class<?>, Unit> byClass = Collections.emptyMap();
    private static volatile Map<String, Unit> byName = Collections.emptyMap();
    private static final Map<String, Object> unitOfStatement = new ConcurrentHashMap<>();
    private static volatile EntityManager platform;

    /**
     * Builds the unit of a plugin with the platform unit's settings, except hibernate-search.
     */
    public static EntityManagerFactory build(String pluginId, ClassLoader cl, List<Class<?>> entities, DataSource ds,
                                             Map<String, Object> platformJpaProperties) {
        return build(pluginId, cl, entities, ds, platformJpaProperties, Collections.emptySet());
    }

    public static EntityManagerFactory build(String pluginId, ClassLoader cl, List<Class<?>> entities, DataSource ds,
                                             Map<String, Object> platformJpaProperties, Collection<String> shared) {
        LocalContainerEntityManagerFactoryBean f = new LocalContainerEntityManagerFactoryBean();
        f.setPersistenceUnitName("featurePlugin." + pluginId);
        f.setDataSource(ds);
        // no persistence.xml and no META-INF/orm.xml: the one in the core jar names a class that no longer exists
        f.setPersistenceXmlLocation("classpath*:META-INF/feature-plugin-unit-none.xml");
        f.setPackagesToScan();
        f.setMappingResources();
        f.setPersistenceUnitPostProcessors(unit -> {
            entities.forEach(e -> unit.addManagedClassName(e.getName()));
            boolean resourcePlugin = entities.stream().anyMatch(e -> e != ResourceVO.class
                    && ResourceVO.class.isAssignableFrom(e));
            if (resourcePlugin) {
                // These platform entities are mapped only inside this PU for plugin ResourceVO queries.
                // They are not added to the plugin entity inventory or ownership map.
                unit.addManagedClassName(SystemTagVO.class.getName());
                unit.addManagedClassName(UserTagVO.class.getName());
                unit.addManagedClassName(TagPatternVO.class.getName());
            }
            // An owner restriction in a plugin ZQL query is evaluated in that query's unit.
            // The reference table itself is owned and maintained by the platform.
            if (entities.stream().anyMatch(OwnedByAccount.class::isAssignableFrom)) {
                unit.addManagedClassName(AccountResourceRefVO.class.getName());
                if (entities.stream().anyMatch(e -> shared.contains(e.getName()))) {
                    unit.addManagedClassName(SharedResourceVO.class.getName());
                }
            }
            unit.setExcludeUnlistedClasses(true);
        });
        f.setResourceLoader(new DefaultResourceLoader(cl));
        f.setBeanClassLoader(cl);
        f.setJpaVendorAdapter(new HibernateJpaVendorAdapter());
        f.setJpaDialect(new HibernateJpaDialect());

        Map<String, Object> props = new HashMap<>();
        platformJpaProperties.forEach((k, v) -> {
            if (!k.startsWith("hibernate.search.")) {
                props.put(k, v);
            }
        });
        props.put("hibernate.search.autoregister_listeners", "false");
        // inside a platform transaction the session runs on its connection, the platform commits it
        props.put("hibernate.allow_update_outside_transaction", "true");
        f.setJpaPropertyMap(props);

        ClassLoader tccl = Thread.currentThread().getContextClassLoader();
        Thread.currentThread().setContextClassLoader(cl);
        try {
            f.afterPropertiesSet();
        } finally {
            Thread.currentThread().setContextClassLoader(tccl);
        }
        return f.getObject();
    }

    public static synchronized void register(String pluginId, EntityManagerFactory emf, DataSource ds, Collection<Class<?>> entities) {
        register(pluginId, emf, ds, entities, Collections.emptySet());
    }

    public static synchronized void register(String pluginId, EntityManagerFactory emf, DataSource ds,
                                             Collection<Class<?>> entities, Collection<String> shared) {
        units.put(pluginId, new Unit(pluginId, emf, ds, entities, shared));
        rebuild();
    }

    public static synchronized void unregister(String pluginId) {
        units.remove(pluginId);
        rebuild();
    }

    private static void rebuild() {
        Map<Class<?>, Unit> c = new HashMap<>();
        Map<String, Unit> n = new HashMap<>();
        for (Unit u : units.values()) {
            for (Class<?> e : u.entities) {
                c.put(e, u);
                n.put(e.getSimpleName(), u);
            }
        }
        byClass = c;
        byName = n;
        unitOfStatement.clear();
    }

    /**
     * @return the id of the loaded feature plugin with an entity of this simple name, null if none
     */
    public static String ownerOf(String entityName) {
        Unit u = byName.get(entityName);
        return u == null ? null : u.pluginId;
    }

    public static boolean isAccountResource(Class<?> entity) {
        return OwnedByAccount.class.isAssignableFrom(entity) && byClass.containsKey(entity);
    }

    static boolean isEmpty() {
        return units.isEmpty();
    }

    static Unit unitOf(Class<?> clz) {
        Map<Class<?>, Unit> m = byClass;
        for (Class<?> c = clz; c != null && c != Object.class; c = c.getSuperclass()) {
            Unit u = m.get(c);
            if (u != null) {
                return u;
            }
        }
        return null;
    }

    private static final String OWNER_FILTER = ".uuid IN (SELECT ref.resourceUuid FROM AccountResourceRefVO ref"
            + " WHERE ref.ownerAccountUuid IN (%s) AND ref.concreteResourceType = '%s')";
    // A transferred resource keeps its native sharing policy only if the signed platform catalog names its class.
    private static final String SHARED_FILTER = ".uuid IN (SELECT ref.resourceUuid FROM AccountResourceRefVO ref"
            + " WHERE (ref.ownerAccountUuid IN (%1$s) OR ref.resourceUuid IN (SELECT s.resourceUuid FROM SharedResourceVO s"
            + " WHERE s.ownerAccountUuid = ref.ownerAccountUuid AND s.resourceType = ref.resourceType"
            + " AND (s.receiverAccountUuid IN (%3$s) OR s.toPublic = true))) AND ref.concreteResourceType = '%2$s')";
    private static final String ACCOUNTS = "\\E(?<accounts>'[^']++'(?:,'[^']++')*+)\\Q";
    private static final String CONCRETE_TYPE = "\\E([^']++)\\Q";
    private static final Pattern OWNER_QUERY = Pattern.compile(String.format(Pattern.quote(OWNER_FILTER), ACCOUNTS, CONCRETE_TYPE));
    private static final Pattern SHARED_QUERY = Pattern.compile(String.format(Pattern.quote(SHARED_FILTER),
            ACCOUNTS, CONCRETE_TYPE, "\\E\\k<accounts>\\Q"));

    public static String ownerRestriction(String inventory, String accountScope, Class<?> entity) {
        Unit unit = byClass.get(entity);
        String filter = unit != null && unit.sharedResources.contains(entity.getName()) ? SHARED_FILTER : OWNER_FILTER;
        return "(" + inventory + String.format(filter, accountScope, entity.getName(), accountScope) + ")";
    }

    // Permit only the generated owner subquery. Never ignore a second reference such as a cross join.
    private static boolean ownerRead(String jpql, Unit unit, String root) {
        if (unit == null || !jpql.trim().regionMatches(true, 0, "select ", 0, 7)) {
            return false;
        }
        boolean shared = jpql.contains(SharedResourceVO.class.getSimpleName());
        Matcher filter = (shared ? SHARED_QUERY : OWNER_QUERY).matcher(jpql);
        StringBuffer rest = new StringBuffer();
        while (filter.find()) {
            filter.appendReplacement(rest, "");
            String type = filter.group(2);
            if (shared && !unit.sharedResources.contains(type)) {
                return false;
            }
            if (unit.entities.stream().noneMatch(e -> e.getSimpleName().equals(root) && e.getName().equals(type)
                    && OwnedByAccount.class.isAssignableFrom(e))) {
                return false;
            }
        }
        String remaining = filter.appendTail(rest).toString();
        return !remaining.contains(AccountResourceRefVO.class.getSimpleName())
                && !remaining.contains(SharedResourceVO.class.getSimpleName());
    }

    private static final Pattern FIRST_FROM = Pattern.compile("(?i)\\bfrom\\s+([\\w.$]+)\\s+(\\w+)");
    private static final Pattern TAG_FROM = Pattern.compile("(?i)\\bfrom\\s+(SystemTagVO|UserTagVO)\\s+(\\w+)");

    private static boolean tagSubquery(String query, String rootName, Unit unit) {
        if (unit == null || unit.entities.stream().noneMatch(e -> e.getSimpleName().equals(rootName)
                && ResourceVO.class.isAssignableFrom(e))) {
            return false;
        }
        Matcher from = TAG_FROM.matcher(query);
        if (!from.find()) {
            return false;
        }
        String tagEntity = from.group(1);
        String tagAlias = from.group(2);
        String prefix = String.format("(?is)^\\s*select\\s+%s\\.resourceUuid\\s+from\\s+%s\\s+%s\\s+where\\s+",
                Pattern.quote(tagAlias), tagEntity, Pattern.quote(tagAlias));
        Matcher outer = Pattern.compile(prefix).matcher(query);
        if (!outer.find()) {
            return false;
        }
        String condition = query.substring(outer.end());
        Matcher nested = TAG_FROM.matcher(condition);
        if (nested.find()) {
            String innerTagEntity = nested.group(1);
            String innerAlias = nested.group(2);
            if (!innerTagEntity.equals(tagEntity)) {
                return false;
            }
            String nestedPattern = String.format("(?is)^%s\\.uuid\\s+in\\s*\\(\\s*select\\s+%s\\.uuid"
                            + "\\s+from\\s+%s\\s+%s\\s+where\\s+.+\\)\\s*$",
                    Pattern.quote(tagAlias), Pattern.quote(innerAlias), innerTagEntity, Pattern.quote(innerAlias));
            if (!Pattern.compile(nestedPattern).matcher(condition).matches() || nested.find()) {
                return false;
            }
        }
        return JpqlEntityNames.of(query).stream().allMatch(n -> n.equals(tagEntity))
                && !query.contains("AccountResourceRefVO");
    }

    // Only correlated reads emitted by TagZQLExtension may use platform tag tables.
    private static boolean tagRead(String jpql, Unit unit, String rootName, String rootAlias) {
        if (unit == null || !jpql.trim().regionMatches(true, 0, "select ", 0, 7)
                || unit.entities.stream().noneMatch(e -> e.getSimpleName().equals(rootName)
                && ResourceVO.class.isAssignableFrom(e))) {
            return false;
        }
        String reference = Pattern.quote(rootAlias) + "\\.uuid\\s+(?:not\\s+)?in\\s*\\(";
        Matcher refs = Pattern.compile("(?i)" + reference).matcher(jpql);
        StringBuilder rest = new StringBuilder();
        Set<String> aliases = new HashSet<>();
        int count = 0;
        int cursor = 0;
        while (refs.find()) {
            int open = jpql.indexOf('(', refs.start());
            int depth = 1;
            int close = open + 1;
            while (close < jpql.length() && depth > 0) {
                char c = jpql.charAt(close++);
                if (c == '(') depth++;
                else if (c == ')') depth--;
            }
            String subquery = jpql.substring(open + 1, close - 1);
            if (depth != 0 || !tagSubquery(subquery, rootName, unit)) {
                return false;
            }
            Matcher tagAliases = TAG_FROM.matcher(subquery);
            while (tagAliases.find()) {
                aliases.add(tagAliases.group(2));
            }
            rest.append(jpql, cursor, refs.start());
            cursor = close;
            count++;
        }
        rest.append(jpql.substring(cursor));
        if (count == 0) {
            return false;
        }
        Set<String> tags = new HashSet<>(Arrays.asList(
                SystemTagVO.class.getSimpleName(), UserTagVO.class.getSimpleName()));
        String remaining = rest.toString();
        return JpqlEntityNames.of(remaining).stream().noneMatch(tags::contains)
                && aliases.stream().noneMatch(alias ->
                Pattern.compile("(?i)\\b" + Pattern.quote(alias) + "\\s*\\.").matcher(remaining).find());
    }

    static Unit unitOfStatement(String jpql) {
        Object u = unitOfStatement.get(jpql);
        if (u == null) {
            Map<String, Unit> m = byName;
            Set<Object> found = new HashSet<>();
            Set<String> names = JpqlEntityNames.of(jpql);
            Matcher firstFrom = FIRST_FROM.matcher(jpql);
            String root = null;
            String rootAlias = null;
            if (firstFrom.find()) {
                String entityName = firstFrom.group(1);
                root = entityName.substring(entityName.lastIndexOf('.') + 1);
                rootAlias = firstFrom.group(2);
            }
            boolean pluginTagRead = root != null && rootAlias != null
                    && tagRead(jpql, m.get(root), root, rootAlias);
            boolean ownerRead = root != null && names.contains(AccountResourceRefVO.class.getSimpleName())
                    && ownerRead(jpql, m.get(root), root);
            for (String name : names) {
                if (ownerRead && (name.equals(AccountResourceRefVO.class.getSimpleName())
                        || name.equals(SharedResourceVO.class.getSimpleName()))) {
                    continue;
                }
                if (pluginTagRead && (name.equals(SystemTagVO.class.getSimpleName())
                        || name.equals(UserTagVO.class.getSimpleName()))) {
                    continue;
                }
                Unit unit = m.get(name);
                found.add(unit == null ? PLATFORM : unit);
            }
            if (found.size() > 1) {
                throw new CloudRuntimeException(String.format("a JPQL statement cannot use the entities of a feature" +
                        " plugin together with those of the platform or another plugin: %s", jpql));
            }
            u = found.isEmpty() ? PLATFORM : found.iterator().next();
            if (jpql.length() < MAX_CACHED_LENGTH && unitOfStatement.size() < MAX_CACHED_STATEMENTS) {
                unitOfStatement.put(jpql, u);
            }
        }
        return u == PLATFORM ? null : (Unit) u;
    }

    static Unit unitOfCriteria(Object criteria) {
        if (criteria instanceof AbstractQuery) {
            for (Root<?> r : ((AbstractQuery<?>) criteria).getRoots()) {
                Unit u = unitOf(r.getJavaType());
                if (u != null) {
                    return u;
                }
            }
            return null;
        }
        if (criteria instanceof CriteriaUpdate) {
            return unitOf(((CriteriaUpdate<?>) criteria).getRoot().getJavaType());
        }
        if (criteria instanceof CriteriaDelete) {
            return unitOf(((CriteriaDelete<?>) criteria).getRoot().getJavaType());
        }
        return null;
    }

    static EntityManager entityManager(Unit u) {
        if (!TransactionSynchronizationManager.isSynchronizationActive()) {
            return u.shared;
        }
        EntityManagerHolder h = (EntityManagerHolder) TransactionSynchronizationManager.getResource(u.emf);
        if (h != null) {
            return h.getEntityManager();
        }

        // the connection the platform transaction manager bound for this transaction
        Connection con = DataSourceUtils.getConnection(u.dataSource);
        Session session = u.emf.unwrap(SessionFactory.class).withOptions().connection(con).openSession();
        EntityManagerHolder holder = new EntityManagerHolder(session);
        TransactionSynchronizationManager.bindResource(u.emf, holder);
        TransactionSynchronizationManager.registerSynchronization(new UnitSynchronization(u, holder, con));
        return session;
    }

    private static class UnitSynchronization extends TransactionSynchronizationAdapter {
        private final Unit unit;
        private final EntityManagerHolder holder;
        private final Connection con;

        UnitSynchronization(Unit unit, EntityManagerHolder holder, Connection con) {
            this.unit = unit;
            this.holder = holder;
            this.con = con;
        }

        @Override
        public void suspend() {
            TransactionSynchronizationManager.unbindResourceIfPossible(unit.emf);
        }

        @Override
        public void resume() {
            TransactionSynchronizationManager.bindResource(unit.emf, holder);
        }

        @Override
        public void beforeCommit(boolean readOnly) {
            if (readOnly) {
                return;
            }
            // platform rows first, plugin rows may refer to them
            if (platform != null) {
                platform.flush();
            }
            holder.getEntityManager().flush();
        }

        @Override
        public void afterCompletion(int status) {
            try {
                holder.getEntityManager().close();
            } catch (Throwable t) {
                logger.warn(String.format("failed to close the session of feature plugin %s", unit.pluginId), t);
            } finally {
                TransactionSynchronizationManager.unbindResourceIfPossible(unit.emf);
                DataSourceUtils.releaseConnection(con, unit.dataSource);
            }
        }
    }

    private static void flushPluginUnits() {
        units.values().forEach(FeaturePluginPersistenceUnits::flushPluginUnit);
    }

    private static void flushPluginUnit(Unit u) {
        EntityManagerHolder h = (EntityManagerHolder) TransactionSynchronizationManager.getResource(u.emf);
        if (h != null) {
            h.getEntityManager().flush();
        }
    }

    private static Unit route(Method m, Object[] args) {
        if (args == null || args.length == 0 || args[0] == null) {
            return null;
        }
        Object a = args[0];
        switch (m.getName()) {
            case "createQuery":
                return a instanceof String ? unitOfStatement((String) a) : unitOfCriteria(a);
            case "persist":
            case "merge":
            case "remove":
            case "refresh":
            case "detach":
            case "contains":
            case "lock":
            case "getLockMode":
                return unitOf(a.getClass());
            case "find":
            case "getReference":
                return a instanceof Class ? unitOf((Class<?>) a) : null;
            default:
                return null;
        }
    }

    /**
     * @return an EntityManager that sends each call to the unit mapping its entities, the platform's otherwise
     */
    static EntityManager routing(EntityManager platformEntityManager) {
        platform = platformEntityManager;
        return (EntityManager) Proxy.newProxyInstance(EntityManager.class.getClassLoader(), new Class[]{EntityManager.class},
                (proxy, m, args) -> {
                    if (m.getDeclaringClass() == Object.class) {
                        return m.invoke(platformEntityManager, args);
                    }
                    Unit u = route(m, args);
                    if (u == null && ("flush".equals(m.getName()) || "createNativeQuery".equals(m.getName()))) {
                        // native SQL may read plugin tables too
                        flushPluginUnits();
                    } else if (u != null && m.getName().startsWith("create")) {
                        // a plugin session runs outside a Hibernate transaction and does not flush before its queries
                        flushPluginUnit(u);
                    }
                    try {
                        Object result = m.invoke(u == null ? platformEntityManager : entityManager(u), args);
                        // OwnedByAccountAspect inserts the owner through the platform session as soon as
                        // persist returns. Its foreign key needs the joined ResourceVO on this connection.
                        if (u != null && "persist".equals(m.getName())
                                && args[0] instanceof ResourceVO && args[0] instanceof OwnedByAccount
                                && TransactionSynchronizationManager.hasResource(u.emf)) {
                            // As in beforeCommit, a plugin row may itself refer to new platform rows.
                            platformEntityManager.flush();
                            flushPluginUnit(u);
                        }
                        return result;
                    } catch (InvocationTargetException e) {
                        throw e.getTargetException();
                    }
                });
    }
}
