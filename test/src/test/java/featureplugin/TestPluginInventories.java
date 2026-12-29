package featureplugin;

import org.junit.After;
import org.junit.Before;
import org.junit.Rule;
import org.junit.Test;
import org.zstack.core.plugin.LoadedFeaturePlugin;
import org.zstack.header.exception.CloudRuntimeException;
import org.zstack.header.query.APIQueryMessage;
import org.zstack.header.query.APIQueryReply;
import org.zstack.header.query.AutoQuery;
import org.zstack.header.query.ExpandedQueries;
import org.zstack.header.query.ExpandedQuery;
import org.zstack.header.rest.APINoSee;
import org.zstack.header.search.Inventory;
import org.zstack.header.vo.ToInventory;
import org.zstack.query.QueryFacadeImpl;
import org.zstack.query.QueryHelper;
import org.zstack.zql.ast.ZQLMetadata;

import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.net.URL;
import java.net.URLClassLoader;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.stream.Collectors;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertSame;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

/**
 * The query metadata and QueryFacadeImpl, built without Spring, taking the inventories and query APIs of plugins as
 * the loader has them do. A plugin's classes are defined by a throw-away class loader of their own; the classes this
 * test's loader defines stand for the platform's.
 */
public class TestPluginInventories {
    public static class PlatformThingVO {
        public String uuid;
        public String name;
    }

    @Inventory(mappingVOClass = PlatformThingVO.class)
    public class PlatformThingInventory {
        public String uuid;
        public String name;
    }

    public static class ProbeThingVO {
        public String uuid;
        public String secret;
    }

    // the plugin inventories here are not static, as a top-level class: the facade takes the @APINoSee fields of no
    // static class; one that a plugin loads is top level (below), as it needs static valueOf methods

    public static class APIQueryProbeThingReply extends APIQueryReply {
        public void setInventories(List<ProbeThingInventory> inventories) {
        }
    }

    @AutoQuery(replyClass = APIQueryProbeThingReply.class, inventoryClass = ProbeThingInventory.class)
    public static class APIQueryProbeThingMsg extends APIQueryMessage {
    }

    // defects a load refuses before it adds anything
    @AutoQuery(replyClass = APIQueryProbeThingReply.class, inventoryClass = PlatformThingInventory.class)
    public static class APIQueryPlatformThingMsg extends APIQueryMessage {
    }

    public static class Clash {
        // the query name of the platform's inventory, in another package of a plugin
        @Inventory(mappingVOClass = ProbeThingVO.class)
        public class PlatformThingInventory {
        }

        @AutoQuery(replyClass = APIQueryProbeThingReply.class, inventoryClass = PlatformThingInventory.class)
        public static class APIQueryClashMsg extends APIQueryMessage {
        }
    }

    @Inventory(mappingVOClass = PlatformThingVO.class)
    public static class SameEntityInventory {
    }

    // an entity of the platform no inventory maps
    public static class UnmappedVO {
        public String uuid;
    }

    @Inventory(mappingVOClass = UnmappedVO.class)
    public static class UnmappedEntityInventory {
    }

    @Inventory(mappingVOClass = ProbeThingVO.class)
    @ExpandedQueries({@ExpandedQuery(target = PlatformThingInventory.class, expandedField = "probe",
            inventoryClass = ExpandingInventory.class, foreignKey = "uuid", expandedInventoryKey = "uuid")})
    public class ExpandingInventory {
        public String uuid;
    }

    @AutoQuery(replyClass = APIQueryProbeThingReply.class, inventoryClass = ExpandingInventory.class)
    public static class APIQueryExpandingMsg extends APIQueryMessage {
    }

    // a plugin inventory extending the platform's would inherit its expanded queries
    @Inventory(mappingVOClass = ProbeThingVO.class)
    public class ExtendingInventory extends PlatformThingInventory {
    }

    @AutoQuery(replyClass = APIQueryProbeThingReply.class, inventoryClass = ExtendingInventory.class)
    public static class APIQueryExtendingMsg extends APIQueryMessage {
    }

    // two inventories of one plugin with one query name
    public static class Twin {
        @Inventory(mappingVOClass = ProbeThingVO.class)
        public class ProbeThingInventory {
        }

        @AutoQuery(replyClass = APIQueryProbeThingReply.class, inventoryClass = ProbeThingInventory.class)
        public static class APIQueryTwinMsg extends APIQueryMessage {
        }
    }

    // a static class, whose @APINoSee fields the facade would not take
    @Inventory(mappingVOClass = ProbeThingVO.class)
    public static class StaticInventory {
        @APINoSee
        public String secret;
    }

    @AutoQuery(replyClass = APIQueryProbeThingReply.class, inventoryClass = StaticInventory.class)
    public static class APIQueryStaticMsg extends APIQueryMessage {
    }

    @AutoQuery(replyClass = APIQueryProbeThingReply.class, inventoryClass = BrokenInventory.class)
    public static class APIQueryBrokenMsg extends APIQueryMessage {
    }

    @AutoQuery(replyClass = APIQueryProbeThingReply.class, inventoryClass = NoValueOfInventory.class)
    public static class APIQueryNoValueOfMsg extends APIQueryMessage {
    }

    // a plugin's inventory, its entity and its query API
    private static final Class<?>[] PROBE = {ProbeThingInventory.class, ProbeThingVO.class,
            APIQueryProbeThingMsg.class, APIQueryProbeThingReply.class};

    private static Class<?>[] with(Class<?>[] base, Class<?>... more) {
        List<Class<?>> all = new ArrayList<>(Arrays.asList(base));
        all.addAll(Arrays.asList(more));
        return all.toArray(new Class<?>[0]);
    }

    private final QueryFacadeImpl facade = new QueryFacadeImpl();

    @Rule
    public final KeptStatics platform = new KeptStatics(ZQLMetadata.class, QueryHelper.class);

    // the inventories of a started platform are not there while a test has its own
    static void emptyQueryMetadata() {
        ZQLMetadata.inventoryMetadata = new ConcurrentHashMap<>();
        ZQLMetadata.typeFieldToParentInventory = new ConcurrentHashMap<>();
        ZQLMetadata.inventoryTypeFields = new ConcurrentHashMap<>();
    }

    @Before
    public void forgetThePlatform() {
        emptyQueryMetadata();
        QueryHelper.inventoryQueryMessageMap = new ConcurrentHashMap<>();
    }

    @After
    public void forgetThePlugins() {
        ToInventory.inventoryMetadata.keySet().removeIf(c -> c.getClassLoader() != getClass().getClassLoader());
    }

    // the classes defined again by a loader of their own, as a plugin's are, with the classes enclosing them (a nested
    // class names its enclosing one in its simple name); the classes they reference stay the platform's
    private static List<Class<?>> loadApart(Class<?>... cs) throws Exception {
        Set<String> names = new HashSet<>();
        for (Class<?> c : cs) {
            for (Class<?> e = c; e != null; e = e.getEnclosingClass()) {
                names.add(e.getName());
            }
        }
        URL where = TestPluginInventories.class.getProtectionDomain().getCodeSource().getLocation();
        ClassLoader loader = new URLClassLoader(new URL[]{where}, TestPluginInventories.class.getClassLoader()) {
            @Override
            protected Class<?> loadClass(String name, boolean resolve) throws ClassNotFoundException {
                if (name.equals(MissingFromPlugins.class.getName())) {
                    throw new ClassNotFoundException(name);
                }
                if (!names.contains(name)) {
                    return super.loadClass(name, resolve);
                }
                synchronized (getClassLoadingLock(name)) {
                    Class<?> loaded = findLoadedClass(name);
                    return loaded != null ? loaded : findClass(name);
                }
            }
        };
        List<Class<?>> ret = new ArrayList<>();
        for (Class<?> c : cs) {
            ret.add(loader.loadClass(c.getName()));
        }
        return ret;
    }

    private static LoadedFeaturePlugin plugin(String id, List<Class<?>> classes) {
        return new LoadedFeaturePlugin(id, classes.get(0).getClassLoader(), classes, Collections.emptyMap(),
                Collections.emptyList(), null);
    }

    private static boolean found(String queryName) {
        try {
            ZQLMetadata.findInventoryMetadata(queryName);
            return true;
        } catch (Throwable t) {
            return false;
        }
    }

    private static void addPlatform() {
        ZQLMetadata.addInventories(Collections.singletonList(PlatformThingInventory.class));
    }

    private static Object read(Class<?> c, Object o, String name) throws Exception {
        Field f = c.getDeclaredField(name);
        f.setAccessible(true);
        return f.get(o);
    }

    // the metadata maps and the facade's caches as they are
    private Map<String, Object> state() throws Exception {
        Map<String, Object> state = new HashMap<>();
        state.put("inventoryMetadata", new HashMap<>(ZQLMetadata.inventoryMetadata));
        state.put("typeFieldToParentInventory", new HashMap<>(ZQLMetadata.typeFieldToParentInventory));
        state.put("inventoryTypeFields", new HashMap<>(ZQLMetadata.inventoryTypeFields));
        state.put("inventoryQueryMessageMap", new HashMap<>(QueryHelper.inventoryQueryMessageMap));
        state.put("toInventory", new HashMap<>(ToInventory.inventoryMetadata));
        for (String name : new String[]{"apiNoSeeFields", "inventoryFamilies", "autoQueryMap", "replySetter"}) {
            state.put(name, new HashMap<>((Map<?, ?>) read(QueryFacadeImpl.class, facade, name)));
        }
        return state;
    }

    @Test
    public void aPluginInventoryIsFoundAfterAddAndGoneAfterRemove() throws Exception {
        Class<?> inv = loadApart(ProbeThingInventory.class).get(0);
        assertFalse(found("ProbeThing"));

        ZQLMetadata.addInventories(Collections.singletonList(inv));
        assertSame(inv, ZQLMetadata.findInventoryMetadata("ProbeThing").selfInventoryClass);

        ZQLMetadata.removeInventories(inv.getClassLoader());
        assertFalse(found("ProbeThing"));
        assertFalse(ZQLMetadata.inventoryMetadata.containsKey(inv.getName()));
    }

    @Test
    public void removeKeepsPlatformInventories() throws Exception {
        addPlatform();
        ZQLMetadata.InventoryMetadata platform = ZQLMetadata.findInventoryMetadata("PlatformThing");
        Class<?> inv = loadApart(ProbeThingInventory.class).get(0);

        ZQLMetadata.addInventories(Collections.singletonList(inv));
        ZQLMetadata.removeInventories(inv.getClassLoader());
        assertSame(platform, ZQLMetadata.findInventoryMetadata("PlatformThing"));
        assertEquals(Collections.singleton(PlatformThingInventory.class.getName()), ZQLMetadata.inventoryMetadata.keySet());
    }

    @Test
    public void unloadLeavesTheFacadeAsBefore() throws Exception {
        addPlatform();
        Map<String, Object> before = state();
        List<Class<?>> classes = loadApart(ProbeThingInventory.class, APIQueryProbeThingReply.class,
                APIQueryProbeThingMsg.class, ProbeThingVO.class);
        LoadedFeaturePlugin p = plugin("probe", classes);

        facade.featurePluginLoaded(p);
        assertSame(classes.get(0), ZQLMetadata.findInventoryMetadata("ProbeThing").selfInventoryClass);
        assertEquals(classes.get(2), QueryHelper.inventoryQueryMessageMap.get(classes.get(0)));
        assertEquals(Collections.singletonList("secret"),
                ((Map<?, ?>) read(QueryFacadeImpl.class, facade, "apiNoSeeFields")).get(classes.get(0).getName()));
        // ZQL turns the plugin's entities into its inventories
        Object vo = classes.get(3).newInstance();
        classes.get(3).getField("uuid").set(vo, "u1");
        Object inv = ToInventory.toInventory(vo);
        assertSame(classes.get(0), inv.getClass());
        assertEquals("u1", read(classes.get(0), inv, "uuid"));

        facade.featurePluginUnloading(p);
        assertEquals(before, state());
        assertFalse(found("ProbeThing"));
        try {
            ToInventory.toInventory(vo);
            fail("converted after the unload");
        } catch (CloudRuntimeException e) {
            assertEquals("no Inventory class for " + classes.get(3), e.getMessage());
        }
    }

    // a query keeps the annotation and the reply setter of the platform's classes only: a plugin's query running
    // while its plugin is unloaded cannot put a class of it back, which would keep its class loader for good
    @Test
    public void theFacadeCachesNoClassOfAPlugin() throws Exception {
        List<Class<?>> classes = loadApart(PROBE);
        Method autoQuery = QueryFacadeImpl.class.getDeclaredMethod("autoQueryOf", Class.class);
        Method replySetter = QueryFacadeImpl.class.getDeclaredMethod("getReplySetter", AutoQuery.class);
        autoQuery.setAccessible(true);
        replySetter.setAccessible(true);
        Map<?, ?> autoQueries = (Map<?, ?>) read(QueryFacadeImpl.class, facade, "autoQueryMap");
        Map<?, ?> setters = (Map<?, ?>) read(QueryFacadeImpl.class, facade, "replySetter");

        AutoQuery at = (AutoQuery) autoQuery.invoke(facade, classes.get(2));
        assertEquals(classes.get(0), at.inventoryClass());
        assertEquals(classes.get(3), ((Method) replySetter.invoke(facade, at)).getDeclaringClass());
        assertTrue(autoQueries.isEmpty());
        assertTrue(setters.isEmpty());

        autoQuery.invoke(facade, APIQueryProbeThingMsg.class);
        replySetter.invoke(facade, APIQueryProbeThingMsg.class.getAnnotation(AutoQuery.class));
        assertEquals(Collections.singleton(APIQueryProbeThingMsg.class), autoQueries.keySet());
        assertEquals(Collections.singleton(ProbeThingInventory.class), setters.keySet());
    }

    @Test
    public void thePermissionAndTheHiddenFieldsAreThereWhileTheMetadataIs() throws Exception {
        List<Class<?>> classes = loadApart(PROBE);
        Class<?> inv = classes.get(0);
        Map<?, ?> apiNoSee = (Map<?, ?>) read(QueryFacadeImpl.class, facade, "apiNoSeeFields");
        List<String> seen = new ArrayList<>();
        Map<String, ZQLMetadata.InventoryMetadata> metadata = ZQLMetadata.inventoryMetadata;
        Map<Class, Class> permissions = QueryHelper.inventoryQueryMessageMap;
        // what a ZQL query would find at the moment the plugin's metadata appears, and when its permission goes
        ZQLMetadata.inventoryMetadata = new ConcurrentHashMap<String, ZQLMetadata.InventoryMetadata>() {
            @Override
            public void putAll(Map<? extends String, ? extends ZQLMetadata.InventoryMetadata> m) {
                seen.add("metadata appears, permission " + QueryHelper.inventoryQueryMessageMap.containsKey(inv) + ", hidden fields "
                        + apiNoSee.containsKey(inv.getName()));
                super.putAll(m);
            }
        };
        QueryHelper.inventoryQueryMessageMap = new ConcurrentHashMap<Class, Class>() {
            @Override
            public Class remove(Object key) {
                seen.add("permission goes, metadata " + found("ProbeThing"));
                return super.remove(key);
            }
        };
        try {
            LoadedFeaturePlugin p = plugin("probe", classes);
            facade.featurePluginLoaded(p);
            facade.featurePluginUnloading(p);
        } finally {
            ZQLMetadata.inventoryMetadata = metadata;
            QueryHelper.inventoryQueryMessageMap = permissions;
        }
        assertEquals(Arrays.asList("metadata appears, permission true, hidden fields true",
                "permission goes, metadata false"), seen);
    }

    // the load fails naming the plugin; nothing of it is added, neither after the failure nor after the loader's
    // undo, nor on a second attempt; returns the message
    private String refused(String id, Class<?>... cs) throws Exception {
        Map<String, Object> before = state();
        LoadedFeaturePlugin p = plugin(id, loadApart(cs));
        String message = null;
        for (int attempt = 0; attempt < 2; attempt++) {
            try {
                facade.featurePluginLoaded(p);
                fail("loaded " + Arrays.toString(cs));
            } catch (CloudRuntimeException e) {
                message = e.getMessage();
            }
            assertEquals(before, state());
            facade.featurePluginUnloading(p);
            assertEquals(before, state());
        }
        return message;
    }

    @Test
    public void aPluginInventoryMustBeItsOwn() throws Exception {
        addPlatform();
        String prefix = "feature plugin probe cannot add its inventories to the query metadata: the inventory ";
        String platform = PlatformThingInventory.class.getName();
        assertEquals(prefix + platform + " has the name of the inventory " + platform,
                refused("probe", PlatformThingInventory.class, PlatformThingVO.class,
                        APIQueryPlatformThingMsg.class, APIQueryProbeThingReply.class));
        assertEquals(prefix + Clash.PlatformThingInventory.class.getName() + " has the name of the inventory "
                + platform, refused("probe", with(PROBE, Clash.PlatformThingInventory.class,
                Clash.APIQueryClashMsg.class)));
        assertEquals(prefix + ExpandingInventory.class.getName() + " adds an expanded query to the inventory "
                + platform + ", which is not one of its own", refused("probe", ExpandingInventory.class,
                ProbeThingVO.class, APIQueryExpandingMsg.class, APIQueryProbeThingReply.class));
        assertEquals(prefix + ExtendingInventory.class.getName() + " extends the inventory " + platform
                + ", which is not one of its own", refused("probe", ExtendingInventory.class, ProbeThingVO.class,
                APIQueryExtendingMsg.class, APIQueryProbeThingReply.class));
        assertEquals(prefix + Twin.ProbeThingInventory.class.getName() + " has the name of the inventory "
                + ProbeThingInventory.class.getName(), refused("probe", with(PROBE, Twin.ProbeThingInventory.class,
                Twin.APIQueryTwinMsg.class)));
        assertEquals("feature plugin probe declares the inventory " + StaticInventory.class.getName()
                + ", a static class, whose @APINoSee fields its queries would not leave out",
                refused("probe", StaticInventory.class, ProbeThingVO.class, APIQueryStaticMsg.class,
                        APIQueryProbeThingReply.class));
        // a failure after the checks takes back what was put already
        assertEquals("feature plugin probe cannot add its inventories to the query metadata:"
                + " Lfeatureplugin/MissingFromPlugins;", refused("probe", BrokenInventory.class, ProbeThingVO.class,
                APIQueryBrokenMsg.class, APIQueryProbeThingReply.class));
        // its inventories convert from its entities as the platform's do
        assertEquals("feature plugin probe cannot add its inventories to the query metadata: class["
                + NoValueOfInventory.class + "] annotated by @Inventory but not having a static method valueOf\nclass["
                + NoValueOfInventory.class + "] annotated by @Inventory but not having a static collection method"
                + " valueOf", refused("probe", NoValueOfInventory.class, ProbeThingVO.class,
                APIQueryNoValueOfMsg.class, APIQueryProbeThingReply.class));
        // every inventory of a plugin is answered by a query API of the plugin, which checks the permission
        assertEquals("feature plugin probe declares the inventory " + ProbeThingInventory.class.getName()
                + ", which no query API of it answers", refused("probe", ProbeThingInventory.class,
                ProbeThingVO.class));
        // its inventories map its own entities only, whether an inventory maps the entity already or not
        assertEquals("feature plugin probe declares the inventory " + SameEntityInventory.class.getName()
                + " over the entity " + PlatformThingVO.class.getName() + ", which is not one of its own",
                refused("probe", SameEntityInventory.class));
        assertEquals("feature plugin probe declares the inventory " + UnmappedEntityInventory.class.getName()
                + " over the entity " + UnmappedVO.class.getName() + ", which is not one of its own",
                refused("probe", UnmappedEntityInventory.class));
        // its query APIs answer from its own inventories only, also when it has inventories of its own
        assertEquals("feature plugin probe declares the query API " + APIQueryPlatformThingMsg.class.getName()
                + " over the inventory " + platform + ", which is not one of its own",
                refused("probe", ProbeThingInventory.class, APIQueryProbeThingReply.class,
                        APIQueryPlatformThingMsg.class, ProbeThingVO.class));
        assertEquals("feature plugin probe declares the query API " + APIQueryPlatformThingMsg.class.getName()
                + " over the inventory " + platform + ", which is not one of its own",
                refused("probe", APIQueryPlatformThingMsg.class));
        assertTrue(found("PlatformThing"));

        // nor may a second plugin take the first one's
        LoadedFeaturePlugin first = plugin("first", loadApart(PROBE));
        facade.featurePluginLoaded(first);
        assertEquals(prefix.replace("probe", "again") + ProbeThingInventory.class.getName()
                + " has the name of the inventory " + ProbeThingInventory.class.getName(),
                refused("again", PROBE));
        facade.featurePluginUnloading(first);
        assertFalse(found("ProbeThing"));
    }
}

// a class no plugin's class loader finds: reading the fields of an inventory using it fails (not nested: reading
// a nested class's enclosing class resolves all the classes nested in it)
class MissingFromPlugins {
}

// a plugin's inventory, its entity and its query API: top level, as a plugin's inventory is
@Inventory(mappingVOClass = TestPluginInventories.ProbeThingVO.class)
class ProbeThingInventory {
    public String uuid;
    @APINoSee
    public String secret;

    public static ProbeThingInventory valueOf(TestPluginInventories.ProbeThingVO vo) {
        ProbeThingInventory inv = new ProbeThingInventory();
        inv.uuid = vo.uuid;
        inv.secret = vo.secret;
        return inv;
    }

    public static List<ProbeThingInventory> valueOf(Collection<TestPluginInventories.ProbeThingVO> vos) {
        return vos.stream().map(ProbeThingInventory::valueOf).collect(Collectors.toList());
    }
}

// an inventory that cannot be made from its entity
@Inventory(mappingVOClass = TestPluginInventories.ProbeThingVO.class)
class NoValueOfInventory {
    public String uuid;
}

// an inventory whose fields cannot be read in a plugin (a field's class is missing)
@Inventory(mappingVOClass = TestPluginInventories.ProbeThingVO.class)
class BrokenInventory {
    public MissingFromPlugins missing;

    public static BrokenInventory valueOf(TestPluginInventories.ProbeThingVO vo) {
        return new BrokenInventory();
    }

    public static List<BrokenInventory> valueOf(Collection<TestPluginInventories.ProbeThingVO> vos) {
        return new ArrayList<>();
    }
}
