package org.zstack.core.plugin;

import com.google.common.base.Throwables;
import org.apache.commons.io.FileUtils;
import org.springframework.beans.BeansException;
import org.springframework.beans.CachedIntrospectionResults;
import org.springframework.beans.PropertyValue;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.config.BeanDefinition;
import org.springframework.beans.factory.config.ConstructorArgumentValues;
import org.springframework.beans.factory.config.TypedStringValue;
import org.springframework.beans.factory.support.DefaultListableBeanFactory;
import org.springframework.beans.factory.support.ManagedMap;
import org.springframework.beans.factory.xml.XmlBeanDefinitionReader;
import org.springframework.context.ApplicationContext;
import org.springframework.context.ApplicationContextAware;
import org.springframework.context.annotation.AnnotationConfigUtils;
import org.springframework.context.support.GenericXmlApplicationContext;
import org.springframework.core.ResolvableType;
import org.springframework.core.annotation.AnnotationUtils;
import org.springframework.core.io.FileSystemResource;
import org.springframework.orm.jpa.LocalContainerEntityManagerFactoryBean;
import org.springframework.transaction.aspectj.AnnotationTransactionAspect;
import org.springframework.transaction.interceptor.AbstractFallbackTransactionAttributeSource;
import org.springframework.transaction.interceptor.TransactionAttributeSource;
import org.springframework.util.ReflectionUtils;
import org.zstack.core.cloudbus.CloudBus;
import org.zstack.core.cloudbus.CloudBusGson;
import org.zstack.core.componentloader.PluginExtension;
import org.zstack.core.componentloader.PluginRegistry;
import org.zstack.core.componentloader.PluginRegistryImpl;
import org.zstack.core.db.DatabaseFacade;
import org.zstack.core.db.DatabaseFacadeImpl;
import org.zstack.core.db.FeaturePluginPersistenceUnits;
import org.zstack.core.log.LogSafeGson;
import org.zstack.core.thread.SyncTaskStatistic;
import org.zstack.core.thread.ThreadFacade;
import org.zstack.core.thread.ThreadFacadeImpl;
import org.zstack.header.Component;
import org.zstack.header.Service;
import org.zstack.header.errorcode.OperationFailureException;
import org.zstack.header.exception.CloudRuntimeException;
import org.zstack.header.identity.OwnedByAccount;
import org.zstack.header.identity.rbac.RBAC;
import org.zstack.header.identity.rbac.RBACDescription;
import org.zstack.core.gc.GarbageCollector;
import org.zstack.header.longjob.LongJobFor;
import org.zstack.header.managementnode.ManagementNodeReadyExtensionPoint;
import org.zstack.header.message.APIMessage;
import org.zstack.header.message.Message;
import org.zstack.header.plugin.contract.ContractVersion;
import org.zstack.header.plugin.contract.DeclaredDefault;
import org.zstack.header.vo.ResourceVO;
import org.zstack.utils.FeaturePluginClasses;
import org.zstack.utils.Utils;
import org.zstack.utils.YamlUtils;
import org.zstack.utils.gson.JSONObjectUtil;
import org.zstack.utils.logging.CLogger;

import javax.persistence.EntityManagerFactory;
import javax.persistence.metamodel.EntityType;
import javax.sql.DataSource;

import java.beans.Introspector;
import java.io.File;
import java.lang.management.GarbageCollectorMXBean;
import java.lang.management.ManagementFactory;
import java.lang.ref.WeakReference;
import java.lang.reflect.Field;
import java.lang.reflect.Modifier;
import java.net.URL;
import java.net.URLClassLoader;
import java.nio.charset.StandardCharsets;
import java.util.*;
import java.util.concurrent.Callable;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Consumer;
import java.util.jar.JarEntry;
import java.util.jar.JarFile;
import java.util.stream.Collectors;

/**
 * Loads the management node part of a feature plugin into the running management node and unloads it, without a
 * restart. A plugin has a class loader, a Spring context (a child of the platform's) and a persistence unit of its
 * own; its parts are registered with the platform and dropped again in the reverse order.
 */
public class FeaturePluginLoader implements ApplicationContextAware, Component {
    private static final CLogger logger = Utils.getLogger(FeaturePluginLoader.class);
    static final long DRAIN_MILLIS = TimeUnit.SECONDS.toMillis(5);
    private static final String SPRING_FOLDER = "pluginSpringConfigXml/";

    @Autowired
    private CloudBus bus;
    @Autowired
    private PluginRegistry pluginRgty;
    @Autowired
    private DatabaseFacade dbf;
    @Autowired
    private ThreadFacade thdf;

    // how long the loader waits for a piece of a plugin's own code: its beans built, a component started, a ready hook
    long loadMillis = TimeUnit.SECONDS.toMillis(120);
    // the same while it unloads the plugin: a component stopped, its beans closed
    long unloadMillis = TimeUnit.SECONDS.toMillis(30);
    // what such a piece is -> its calls
    private final Map<String, FeaturePluginHookCalls> ownCode = new ConcurrentHashMap<>();

    private ApplicationContext platform;
    private boolean nodeReady;

    private static class Plugin {
        String id;
        File dir;
        URLClassLoader classLoader;
        // plugin.yaml requires a plugin contract version (requires.contract)
        int contractMinor = -1;
        List<Class<?>> classes = new ArrayList<>();
        List<Class<?>> entities = new ArrayList<>();
        final Set<String> gcClasses = new HashSet<>();
        EntityManagerFactory emf;
        volatile GenericXmlApplicationContext context;
        final List<PluginExtension> extensions = new ArrayList<>();
        final Set<ManagementNodeReadyExtensionPoint> readyHooks = new LinkedHashSet<>();
        final List<PluginExtension> entryPoints = new ArrayList<>();
        LoadedFeaturePlugin view;

        // what activate registered, for deactivate to undo
        boolean retiring;
        boolean unitRegistered;
        boolean apisAdded;
        RBAC.PluginRbac rbac;
        AdoptableModules adoption;
        final List<FeaturePluginRuntimeExtensionPoint> runtimeExtensions = new ArrayList<>();
        boolean extensionsAdded;
        final List<Service> services = new ArrayList<>();
        final List<Component> components = new CopyOnWriteArrayList<>();
    }

    private static class Unloaded {
        final String id;
        final WeakReference<ClassLoader> classLoader;
        final long fullGcCount;

        Unloaded(String id, ClassLoader classLoader, long fullGcCount) {
            this.id = id;
            this.classLoader = new WeakReference<>(classLoader);
            this.fullGcCount = fullGcCount;
        }
    }

    private final Map<String, Plugin> loaded = new ConcurrentHashMap<>();
    private final List<Unloaded> unloaded = new CopyOnWriteArrayList<>();

    @Override
    public void setApplicationContext(ApplicationContext ctx) throws BeansException {
        platform = ctx;
    }

    /**
     * Calls the ready hooks of the loaded plugins; from now on a load calls them. The starting management node calls only
     * those of the platform, where one that throws or does not come back keeps it from getting ready.
     *
     * @return plugin id -> why its hook failed
     */
    synchronized Map<String, String> callReadyHooks() {
        nodeReady = true;
        Map<String, String> failures = new HashMap<>();
        for (Plugin p : loaded.values()) {
            try {
                ready(p);
            } catch (Throwable t) {
                logger.warn(String.format("feature plugin %s failed when the management node got ready", p.id), t);
                failures.put(p.id, failure(p.id, t).getMessage());
            }
        }
        return failures;
    }

    private void ready(Plugin p) {
        for (ManagementNodeReadyExtensionPoint hook : p.readyHooks) {
            limited(p, "managementNodeReady", p.dir, hook.getClass().getName(), loadMillis, () -> {
                hook.managementNodeReady();
                return null;
            });
        }
    }

    /**
     * Runs a piece of the plugin's own code on another thread and waits for it up to the limit: the caller holds this
     * loader and, while the management node starts, the node. Code that does not come back is left alone; when it ends
     * one day, what it registered after its load was undone goes.
     *
     * @param key while a call with this key does not come back, another one is refused at once: the folder of the package
     * for a load, which would hang again; each stop and each end of the beans has its own
     */
    private void limited(Plugin p, String what, Object key, String where, long limitMillis, Callable<?> code) {
        AtomicBoolean givenUp = new AtomicBoolean();
        Throwable[] thrown = new Throwable[1];
        try {
            ownCode.computeIfAbsent(what, FeaturePluginHookCalls::new).call(thdf, p.id, String.valueOf(key), "in " + where,
                    () -> true, limitMillis, () -> {
                        try {
                            code.call();
                        } catch (Throwable t) {
                            thrown[0] = t;
                        }
                        if (givenUp.get()) {
                            synchronized (this) {
                                drained(p);
                                stopComponents(p);
                                closeContext(p);
                            }
                        }
                        return null;
                    });
        } catch (OperationFailureException e) {
            givenUp.set(true);
            throw new CloudRuntimeException(e.getErrorCode().getDetails());
        }
        if (thrown[0] != null) {
            throw Throwables.propagate(thrown[0]);
        }
    }

    @Override
    public boolean start() {
        return true;
    }

    // the management node stops the platform's components when it stops; the plugins' components are started here
    @Override
    public boolean stop() {
        for (Plugin p : loaded.values()) {
            // on this thread, the thread facade may have stopped before
            stopComponents(p, Component::stop);
        }
        return true;
    }

    public boolean isLoaded(String id) {
        return loaded.containsKey(id);
    }

    synchronized List<RBAC.Role> contractRoles(String id) {
        Plugin plugin = loaded.get(id);
        return plugin != null && plugin.contractMinor >= 0 ? plugin.rbac.getRoles() : Collections.emptyList();
    }

    // asked for the jobs of the platform, too, and by a plugin's own code while this loader waits for it
    public Class<?> garbageCollectorClass(String name) {
        for (Plugin plugin : loaded.values()) {
            if (plugin.gcClasses.contains(name)) {
                for (Class<?> candidate : plugin.classes) {
                    if (candidate.getName().equals(name) && candidate.getClassLoader() == plugin.classLoader) {
                        return candidate;
                    }
                }
            }
        }
        return null;
    }

    public Set<String> loadedIds() {
        return new HashSet<>(loaded.keySet());
    }

    /**
     * @return plugin id -> the class loader the plugin is loaded by now
     */
    public Map<String, ClassLoader> classLoaders() {
        Map<String, ClassLoader> ret = new HashMap<>();
        loaded.forEach((id, p) -> ret.put(id, p.classLoader));
        return ret;
    }

    /**
     * @param dir the folder zstack-ctl laid the plugin's management node part out in, holding plugin.yaml, lib/ and classes/
     */
    public synchronized LoadedFeaturePlugin load(String id, File dir) {
        if (loaded.containsKey(id)) {
            throw new CloudRuntimeException(String.format("feature plugin %s is already loaded", id));
        }
        reportKeptClassLoaders();
        Plugin p = prepare(id, dir);
        try {
            activate(p);
        } catch (Throwable t) {
            deactivate(p);
            release(p);
            throw failure(id, t);
        }
        loaded.put(id, p);
        logger.info(String.format("loaded feature plugin %s from %s", id, dir));
        return p.view;
    }

    static class Busy extends CloudRuntimeException {
        Busy(String id) {
            super("feature plugin " + id + " still has running hooks, retry after they finish");
        }
    }

    synchronized boolean retiring(String id) {
        Plugin p = loaded.get(id);
        return p != null && p.retiring;
    }

    public void unload(String id) {
        Plugin p;
        synchronized (this) {
            p = loaded.get(id);
            if (p == null) {
                return;
            }
            if (p.view.stopIfIdle()) {
                finishUnload(p);
                return;
            }
            retire(p);
        }
        // Never hold the loader monitor while a worker may need it to finish.
        if (!p.view.awaitCalls(DRAIN_MILLIS)) {
            throw new Busy(id);
        }
        synchronized (this) {
            if (loaded.get(id) == p) {
                finishUnload(p);
            }
        }
    }

    private void finishUnload(Plugin p) {
        deactivate(p);
        release(p);
        logger.info(String.format("unloaded feature plugin %s", p.id));
    }

    /**
     * Switches a loaded plugin to another version. The new version is prepared first; its REST requests wait while
     * the old version is taken away and the new one registered. When the new version cannot be registered, the old
     * one is loaded again.
     */
    public synchronized LoadedFeaturePlugin switchTo(String id, File dir) {
        Plugin old = loaded.get(id);
        if (old == null) {
            return load(id, dir);
        }

        if (old.retiring) {
            throw new Busy(id);
        }
        reportKeptClassLoaders();
        Plugin next = prepare(id, dir);
        String previousSha256 = old.view.activePackageSha256();
        // Do not dismantle the old package if a switch cannot go ahead.
        if (!old.view.stopIfIdle()) {
            drained(next);
            release(next);
            throw new Busy(id);
        }
        FeaturePluginGate.open(id);
        try {
            deactivate(old);
            try {
                activate(next);
            } catch (Throwable t) {
                deactivate(next);
                release(next);
                logger.warn(String.format("feature plugin %s cannot switch to %s, loading %s again", id, dir, old.dir), t);
                Plugin back = prepare(id, old.dir);
                try {
                    activate(back);
                    back.view.bindPackageSha256(previousSha256);
                } catch (Throwable t2) {
                    deactivate(back);
                    release(back);
                    logger.warn(String.format("feature plugin %s cannot be loaded from %s again", id, old.dir), t2);
                    throw failure(id, t);
                }
                loaded.put(id, back);
                throw failure(id, t);
            }
            loaded.put(id, next);
            logger.info(String.format("switched feature plugin %s to %s", id, dir));
            return next.view;
        } finally {
            FeaturePluginGate.close(id);
            // after the gate: closing the old version's context and dropping its caches is most of a switch
            release(old);
        }
    }

    private static CloudRuntimeException failure(String id, Throwable t) {
        if (t instanceof CloudRuntimeException && t.getMessage() != null && t.getMessage().startsWith("feature plugin " + id)) {
            return (CloudRuntimeException) t;
        }
        return new CloudRuntimeException(String.format("feature plugin %s cannot be loaded: %s", id, t.getMessage()), t);
    }

    /** Reads the plugin.yaml of a package and checks what must hold before anything of the package is used. */
    @SuppressWarnings("unchecked")
    private static Map<String, Object> describe(Plugin p) throws Exception {
        Map<String, Object> desc = (Map<String, Object>) YamlUtils.load(
                FileUtils.readFileToString(new File(p.dir, "plugin.yaml"), StandardCharsets.UTF_8));
        Map<String, Object> requires = (Map<String, Object>) desc.get("requires");
        ContractVersion.Requirement contract = ContractVersion.requiredBy(requires);
        if (contract == ContractVersion.Requirement.MALFORMED) {
            throw new CloudRuntimeException(String.format("feature plugin %s has a malformed requires.contract %s,"
                    + " which must be >=MAJOR.MINOR", p.id, JSONObjectUtil.toJsonString(requires.get("contract"))));
        }
        if (contract == ContractVersion.Requirement.SPEC) {
            p.contractMinor = ContractVersion.requiredMinor(requires);
        }
        p.adoption = AdoptableModules.verify(p.id, p.dir, desc, p.contractMinor, jars(desc));
        return desc;
    }

    @SuppressWarnings("unchecked")
    private static List<String> jars(Map<String, Object> desc) {
        Map<String, Object> mn = (Map<String, Object>) desc.get("mn");
        return mn == null || mn.get("jars") == null ? new ArrayList<>() : (List<String>) mn.get("jars");
    }

    private static Map<String, File> classesFiles(File dir) {
        Map<String, File> files = new HashMap<>();
        File classesDir = new File(dir, "classes");
        if (classesDir.isDirectory()) {
            for (File f : FileUtils.listFiles(classesDir, null, true)) {
                files.put(classesDir.toPath().relativize(f.toPath()).toString().replace(File.separatorChar, '/'), f);
            }
        }
        return files;
    }

    private static List<FileSystemResource> springFiles(Map<String, File> files) {
        return files.entrySet().stream().filter(e -> e.getKey().startsWith(SPRING_FOLDER) && e.getKey().endsWith(".xml"))
                .sorted(Map.Entry.comparingByKey()).map(e -> new FileSystemResource(e.getValue())).collect(Collectors.toList());
    }

    /**
     * The other defaults a package declares for settings of the platform, read from its Spring files before the package
     * is loaded and without loading anything of it. Each bean is "category.name" -> value, null for a value that only
     * the load can tell: one with a placeholder or a reference.
     */
    static List<Map<String, String>> declaredDefaults(String id, File dir) throws Exception {
        List<FileSystemResource> files = springFiles(classesFiles(dir));
        boolean declares = false;
        for (FileSystemResource f : files) {
            declares |= FileUtils.readFileToString(f.getFile(), StandardCharsets.UTF_8).contains(DeclaredDefault.class.getName());
        }
        if (!declares) {
            return Collections.emptyList();
        }

        Plugin p = new Plugin();
        p.id = id;
        p.dir = dir;
        describe(p);
        LoadedFeaturePlugin.requireContractMinor(p.contractMinor, 8, DeclaredDefault.class.getName());
        DefaultListableBeanFactory beans = new DefaultListableBeanFactory();
        XmlBeanDefinitionReader reader = new XmlBeanDefinitionReader(beans);
        files.forEach(reader::loadBeanDefinitions);
        List<Map<String, String>> ret = new ArrayList<>();
        for (String name : beans.getBeanDefinitionNames()) {
            BeanDefinition bean = beans.getBeanDefinition(name);
            if (DeclaredDefault.class.getName().equals(bean.getBeanClassName()) && !bean.isAbstract()) {
                ret.add(writtenMap(bean.getConstructorArgumentValues()));
            }
        }
        ret.removeIf(Map::isEmpty);
        return ret;
    }

    // the only argument when it is a map written out in the file, else an empty map
    private static Map<String, String> writtenMap(ConstructorArgumentValues args) {
        Map<String, String> ret = new LinkedHashMap<>();
        List<ConstructorArgumentValues.ValueHolder> values = new ArrayList<>(args.getGenericArgumentValues());
        values.addAll(args.getIndexedArgumentValues().values());
        if (values.size() == 1 && values.get(0).getValue() instanceof ManagedMap) {
            ((ManagedMap<?, ?>) values.get(0).getValue()).forEach((key, value) -> ret.put(literal(key), literal(value)));
        }
        return ret.containsKey(null) ? Collections.emptyMap() : ret;
    }

    private static String literal(Object written) {
        String text = written instanceof TypedStringValue ? ((TypedStringValue) written).getValue() : null;
        return text == null || text.contains("${") || text.contains("#{") ? null : text;
    }

    @SuppressWarnings("unchecked")
    private Plugin prepare(String id, File dir) {
        Plugin p = new Plugin();
        p.id = id;
        p.dir = dir;
        try {
            Map<String, Object> desc = describe(p);
            Map<String, Object> mn = desc.get("mn") == null ? new HashMap<>() : (Map<String, Object>) desc.get("mn");
            List<String> jars = jars(desc);
            List<String> entityNames = mn.get("entities") == null ? new ArrayList<>() : (List<String>) mn.get("entities");
            Map<String, Object> license = desc.get("license") == null
                    ? Collections.emptyMap() : (Map<String, Object>) desc.get("license");
            String licenseAddon = license.get("addon") == null ? null : (String) license.get("addon");
            List<URL> urls = new ArrayList<>();
            for (String jar : jars) {
                urls.add(new File(dir, jar).toURI().toURL());
            }
            p.classLoader = new URLClassLoader(urls.toArray(new URL[0]), getClass().getClassLoader());
            FeaturePlugins.loading(p.classLoader, id);
            for (String jar : jars) {
                try (JarFile f = new JarFile(new File(dir, jar))) {
                    for (JarEntry e : Collections.list(f.entries())) {
                        if (e.getName().endsWith(".class")) {
                            String name = e.getName().substring(0, e.getName().length() - ".class".length()).replace('/', '.');
                            p.classes.add(Class.forName(name, false, p.classLoader));
                        }
                    }
                }
            }
            Object declaredGc = mn.get("gc");
            if (declaredGc != null || mn.containsKey("gc")) {
                if (p.contractMinor < 5 || !(declaredGc instanceof List) || ((List<?>) declaredGc).isEmpty()) {
                    throw new CloudRuntimeException("mn.gc must be a non-empty list and requires contract >=1.5");
                }
                String prefix = "org.zstack.plugin." + id.replace("-", "") + ".";
                for (Object value : (List<?>) declaredGc) {
                    if (!(value instanceof String)) {
                        throw new CloudRuntimeException("mn.gc contains an invalid class name");
                    }
                    String name = (String) value;
                    if (!name.startsWith(prefix) || name.length() > 512 || name.contains("$")
                            || !p.gcClasses.add(name)) {
                        throw new CloudRuntimeException("mn.gc contains an invalid or duplicate class: " + name);
                    }
                    Class<?> gcClass = null;
                    for (Class<?> candidate : p.classes) {
                        if (candidate.getName().equals(name)) {
                            gcClass = candidate;
                            break;
                        }
                    }
                    int modifiers = gcClass == null ? Modifier.ABSTRACT : gcClass.getModifiers();
                    if (gcClass == null || gcClass.getClassLoader() != p.classLoader
                            || !GarbageCollector.class.isAssignableFrom(gcClass)
                            || Modifier.isAbstract(modifiers) || Modifier.isInterface(modifiers)) {
                        throw new CloudRuntimeException("mn.gc class must be a concrete plugin GarbageCollector: " + name);
                    }
                    for (Plugin loadedPlugin : loaded.values()) {
                        if (!id.equals(loadedPlugin.id) && loadedPlugin.gcClasses.contains(name)) {
                            throw new CloudRuntimeException("mn.gc class is already declared by another loaded plugin: " + name);
                        }
                    }
                }
            }
            // The offline uninstall guard uses the same names, even after all nodes have stopped.
            List<String> targets = p.classes.stream().filter(cls -> cls.isAnnotationPresent(LongJobFor.class))
                    .map(cls -> cls.getAnnotation(LongJobFor.class).value().getName()).collect(Collectors.toList());
            if (!targets.isEmpty() || mn.containsKey("longJobs")) {
                Object declared = mn.get("longJobs");
                if (p.contractMinor < 5 || targets.isEmpty() || !(declared instanceof List)
                        || ((List<?>) declared).size() != targets.size() || new HashSet<>(targets).size() != targets.size()
                        || !new HashSet<>(targets).equals(new HashSet<>((List<?>) declared))) {
                    throw new CloudRuntimeException("mn.longJobs must match this plugin's @LongJobFor APIs (contract >=1.5)");
                }
            }
            for (String name : entityNames) {
                Class<?> entity = Class.forName(name, true, p.classLoader);
                if (ResourceVO.class.isAssignableFrom(entity) && (p.contractMinor < 5
                        || entity.getClassLoader() != p.classLoader || entity.getSuperclass() != ResourceVO.class)) {
                    throw new CloudRuntimeException("a plugin resource must extend ResourceVO directly (contract >=1.5): " + name);
                }
                // the row of the owner refers to the row in ResourceVO, so without one persist would fail each time
                if (OwnedByAccount.class.isAssignableFrom(entity) && !ResourceVO.class.isAssignableFrom(entity)) {
                    throw new CloudRuntimeException("a plugin entity that implements OwnedByAccount must extend ResourceVO,"
                            + " the platform keeps an owner for resources only: " + name);
                }
                p.entities.add(entity);
            }

            Map<String, File> files = classesFiles(dir);

            if (!p.entities.isEmpty()) {
                // The controller runs migrations before loading. A parent 'create' setting would drop even
                // the platform owner table while preparing a plugin, before the API permissions are checked.
                Map<String, Object> properties = new HashMap<>(platformJpaProperties());
                if (!"validate".equals(properties.get("hibernate.hbm2ddl.auto"))) {
                    properties.put("hibernate.hbm2ddl.auto", "none");
                }
                properties.remove("javax.persistence.schema-generation.database.action");
                p.emf = FeaturePluginPersistenceUnits.build(id, p.classLoader, p.entities, dataSource(),
                        properties, p.adoption.sharedResources);
            }

            limited(p, "the construction of its beans", p.dir, SPRING_FOLDER, loadMillis, () -> p.context = springContext(p, files));
            p.view = new LoadedFeaturePlugin(id, p.classLoader, p.classes, files, p.entities, p.context,
                    (String) desc.get("adopts"), licenseAddon, p.contractMinor);
            p.view.acceptCalls(false);
            return p;
        } catch (Throwable t) {
            // the beans built before the failure may have registered things, e.g. a host call handler
            drained(p);
            release(p);
            throw failure(id, t);
        }
    }

    /**
     * The drained step of every platform runtime extension, in the reverse order of loading: also those never told
     * of the plugin, when its load failed before them or while its context was built, so that what its beans
     * registered on the platform goes with it.
     */
    private void drained(Plugin p) {
        if (p.classLoader == null) {
            return;
        }

        LoadedFeaturePlugin view = p.view != null ? p.view : new LoadedFeaturePlugin(p.id, p.classLoader, p.classes,
                Collections.emptyMap(), p.entities, p.context);
        List<FeaturePluginRuntimeExtensionPoint> exts = new ArrayList<>(pluginRgty.getExtensionList(FeaturePluginRuntimeExtensionPoint.class));
        Collections.reverse(exts);
        for (FeaturePluginRuntimeExtensionPoint ext : exts) {
            quietly(String.format("finish the unload of feature plugin %s in %s", p.id, ext.getClass().getName()), () -> ext.featurePluginDrained(view));
        }
    }

    @SuppressWarnings("unchecked")
    private GenericXmlApplicationContext springContext(Plugin p, Map<String, File> files) throws ClassNotFoundException {
        GenericXmlApplicationContext ctx = new GenericXmlApplicationContext();
        ctx.setParent(platform);
        ctx.setClassLoader(p.classLoader);
        ctx.getBeanFactory().setBeanClassLoader(p.classLoader);
        AnnotationConfigUtils.registerAnnotationConfigProcessors(ctx);
        springFiles(files).forEach(ctx::load);

        // <zstack:plugin> registers an extension registry bean of its own in the plugin's context; its declared
        // extensions go to the platform's registry instead, and the bean must not shadow the platform's registry
        Map<String, List<PluginExtension>> declared = new HashMap<>();
        if (ctx.containsBeanDefinition(PluginRegistry.PLUGIN_REGISTRY_BEAN_NAME)) {
            PropertyValue pv = ctx.getBeanDefinition(PluginRegistry.PLUGIN_REGISTRY_BEAN_NAME).getPropertyValues()
                    .getPropertyValue(PluginRegistry.PLUGIN_REGISTRYIMPL_PLUGINS_FIELD_NAME);
            if (pv != null) {
                declared = (Map<String, List<PluginExtension>>) pv.getValue();
            }
            ctx.removeBeanDefinition(PluginRegistry.PLUGIN_REGISTRY_BEAN_NAME);
        }
        ctx.refresh();

        for (List<PluginExtension> exts : declared.values()) {
            for (PluginExtension ext : exts) {
                String bean = ext.getInstanceId() == null || ext.getInstanceId().isEmpty() ? ext.getBeanName() : ext.getInstanceId();
                ext.setInstance(ctx.getBean(bean));
                Class<?> iface = Class.forName(ext.getReferenceInterface(), false, p.classLoader);
                if (!iface.isInstance(ext.getInstance())) {
                    throw new CloudRuntimeException(String.format("bean %s is not an instance of %s", bean, iface.getName()));
                }
                if (iface == ManagementNodeReadyExtensionPoint.class) {
                    p.readyHooks.add((ManagementNodeReadyExtensionPoint) ext.getInstance());
                } else {
                    p.extensions.add(ext);
                }
            }
        }
        return ctx;
    }

    // each step is recorded before it runs, so that deactivate also undoes one that failed halfway
    private void activate(Plugin p) {
        for (Class<?> clz : p.classes) {
            int modifiers = clz.getModifiers();
            if (clz.getClassLoader() == p.classLoader && APIMessage.class.isAssignableFrom(clz)
                    && !Modifier.isStatic(modifiers) && !Modifier.isAbstract(modifiers)
                    && RBAC.isContractTenantAPI(clz.getName())) {
                throw new CloudRuntimeException(String.format(
                        "feature plugin %s API %s conflicts with a contract tenant API",
                        p.id, clz.getName()));
            }
        }
        FeaturePluginClasses.add(p.classLoader);
        // the REST server masks the @NoLogging fields of the plugin's messages when it adds their routes
        LogSafeGson.addClasses(p.classes);
        if (p.emf != null) {
            checkEntityNames(p);
            p.unitRegistered = true;
            FeaturePluginPersistenceUnits.register(p.id, p.emf, dataSource(), p.entities, p.adoption.sharedResources);
            ((DatabaseFacadeImpl) dbf).addPluginEntities(p.entities);
        }

        p.apisAdded = true;
        APIMessage.addPluginApiClasses(p.classes);
        // undoes itself when it fails
        if (p.contractMinor >= 0) {
            p.rbac = RBAC.addContractDescriptions(p.id, p.classes, p.classLoader, p.adoption.role);
            List<String> open = RBAC.apisNotAdminOnly(p.classes, p.classLoader);
            if (p.contractMinor >= 5) {
                Set<Class<?>> resources = p.entities.stream().filter(ResourceVO.class::isAssignableFrom)
                        .collect(Collectors.toSet());
                if (!open.isEmpty() && !resources.isEmpty() && p.view.getAdoptedModule() == null) {
                    // The platform lists, checks and counts the rows of an account by their owner.
                    if (p.contractMinor < 8 || !resources.stream().allMatch(FeaturePluginPersistenceUnits::isAccountResource)) {
                        throw new CloudRuntimeException(String.format("feature plugin %s opens APIs to projects and stores"
                                        + " resources (%s): declare all its APIs in adminOnlyAPIs, or require contract >=1.8"
                                        + " and let every one of these resources implement OwnedByAccount", p.id,
                                resources.stream().map(Class::getSimpleName).sorted().collect(Collectors.joining(", "))));
                    }
                } else if (!open.isEmpty() && !resources.isEmpty()) {
                    // Only a signed transfer can preserve tenant operations on resources. Every operation must
                    // belong to its original role and target exactly the registered, account-owned resource types.
                    Set<String> covered = p.classes.stream().filter(RBAC::isAdoptedAPI)
                            .filter(api -> resources.equals(new HashSet<>(RBAC.contractTenantPermission(api).getTargetResources())))
                            .map(Class::getName).collect(Collectors.toSet());
                    if (p.adoption.role == null || !covered.containsAll(open)
                            || !resources.stream().allMatch(FeaturePluginPersistenceUnits::isAccountResource)) {
                        throw new CloudRuntimeException("plugin resource APIs currently require an admin-only declaration");
                    }
                }
                // A role covers only this package's exact API classes, never an undeclared operation.
                open.removeIf(api -> p.id.equals(RBAC.contractTenantOwner(api)));
                if (!open.isEmpty()) {
                    throw new CloudRuntimeException("feature plugin " + p.id
                            + " has APIs without an admin declaration or tenant role: " + String.join(", ", open));
                }
            } else if (!open.isEmpty()) {
                throw new CloudRuntimeException(String.format("feature plugin %s requires a plugin contract, whose APIs"
                        + " must be admin only, but its RBAC description does not declare %s in adminOnlyAPIs",
                        p.id, String.join(", ", open)));
            }
        } else {
            p.rbac = RBAC.addDescriptions(p.classes.stream().filter(c -> RBACDescription.class.isAssignableFrom(c)
                    && !c.isInterface() && !Modifier.isAbstract(c.getModifiers())).collect(Collectors.toList()));
        }

        for (FeaturePluginRuntimeExtensionPoint ext : new ArrayList<>(pluginRgty.getExtensionList(FeaturePluginRuntimeExtensionPoint.class))) {
            p.runtimeExtensions.add(ext);
            ext.featurePluginLoaded(p.view);
        }

        Set<String> entryTypes = p.runtimeExtensions.stream()
                .flatMap(ext -> ext.featurePluginEntryPoints().stream())
                .map(Class::getName).collect(Collectors.toSet());
        for (PluginExtension ext : p.extensions) {
            if (entryTypes.contains(ext.getReferenceInterface())) {
                p.entryPoints.add(ext);
            }
        }
        p.extensionsAdded = true;
        ((PluginRegistryImpl) pluginRgty).addExtensions(p.extensions, p.classLoader);
        for (Object o : instancesOf(p, Service.class)) {
            CountingService s = new CountingService((Service) o);
            p.services.add(s);
            bus.registerService(s);
        }
        for (Object o : instancesOf(p, Component.class)) {
            limited(p, "Component.start", p.dir, o.getClass().getName(), loadMillis, () -> {
                if (!((Component) o).start()) {
                    throw new CloudRuntimeException(String.format("%s did not start", o.getClass().getName()));
                }
                return p.components.add((Component) o);
            });
        }
        if (nodeReady) {
            ready(p);
        }
        for (FeaturePluginRuntimeExtensionPoint ext : p.runtimeExtensions) {
            ext.featurePluginActivated(p.view);
        }
        p.view.acceptCalls(true);
    }

    // JPQL names entities by their simple names, which must stay unique among the platform and the loaded plugins
    private void checkEntityNames(Plugin p) {
        Set<String> platform = dbf.getEntityManager().getMetamodel().getEntities().stream()
                .map(EntityType::getName).collect(Collectors.toSet());
        for (Class<?> e : p.entities) {
            String owner = FeaturePluginPersistenceUnits.ownerOf(e.getSimpleName());
            if (platform.contains(e.getSimpleName()) || (owner != null && !owner.equals(p.id))) {
                throw new CloudRuntimeException(String.format("entity %s of feature plugin %s has the name of an entity of %s",
                        e.getName(), p.id, owner == null ? "the platform" : "feature plugin " + owner));
            }
        }
    }

    /**
     * A plugin service as the cloud bus sees it, counting the messages being handled so that unloading can wait for
     * them; what a service continues later from a callback is not counted.
     */
    static class CountingService implements Service {
        final Service service;
        final AtomicInteger handling = new AtomicInteger();

        CountingService(Service service) {
            this.service = service;
        }

        @Override
        public void handleMessage(Message msg) {
            handling.incrementAndGet();
            try {
                service.handleMessage(msg);
            } finally {
                handling.decrementAndGet();
            }
        }

        @Override
        public String getId() {
            return service.getId();
        }

        @Override
        public int getSyncLevel() {
            return service.getSyncLevel();
        }

        @Override
        public List<String> getAliasIds() {
            return service.getAliasIds();
        }

        @Override
        public boolean start() {
            return service.start();
        }

        @Override
        public boolean stop() {
            return service.stop();
        }
    }

    private static List<Object> instancesOf(Plugin p, Class<?> iface) {
        List<Object> ret = new ArrayList<>();
        for (PluginExtension ext : p.extensions) {
            if (iface.getName().equals(ext.getReferenceInterface()) && !ret.contains(ext.getInstance())) {
                ret.add(ext.getInstance());
            }
        }
        return ret;
    }

    private static void quietly(String what, Runnable r) {
        try {
            r.run();
        } catch (Throwable t) {
            logger.warn(String.format("failed to %s", what), t);
        }
    }

    // Remove public entry points once. A busy plugin stays visible to peers so
    // data removal cannot proceed, and the next reconcile can finish the unload.
    private void retire(Plugin p) {
        if (p.retiring) {
            return;
        }
        p.retiring = true;
        p.view.acceptCalls(false);
        if (p.extensionsAdded && !p.entryPoints.isEmpty()) {
            quietly("withdraw entry points of feature plugin " + p.id, () ->
                    ((PluginRegistryImpl) pluginRgty).withdrawExtensions(p.entryPoints, p.classLoader));
        }
        List<FeaturePluginRuntimeExtensionPoint> exts = new ArrayList<>(p.runtimeExtensions);
        Collections.reverse(exts);
        for (FeaturePluginRuntimeExtensionPoint ext : exts) {
            quietly(String.format("drop feature plugin %s from %s", p.id, ext.getClass().getName()), () -> ext.featurePluginUnloading(p.view));
        }
        p.runtimeExtensions.clear();

        for (Service s : p.services) {
            quietly(String.format("unregister service %s", s.getId()), () -> bus.unregisterService(s));
        }
        drain(p);
    }

    /**
     * Undoes what activate registered, whatever fails on the way. REST routes and API dispatch go first; what the
     * plugin's running operations still need (its host call handlers) goes after they are drained.
     */
    private void deactivate(Plugin p) {
        loaded.remove(p.id, p);
        retire(p);
        drained(p);
        stopComponents(p);
        p.services.clear();

        if (p.extensionsAdded) {
            quietly("drop extensions of feature plugin " + p.id, () -> ((PluginRegistryImpl) pluginRgty).removeExtensions(p.extensions, p.classLoader));
            p.extensionsAdded = false;
        }
        if (p.rbac != null) {
            RBAC.remove(p.rbac);
            p.rbac = null;
        }
        if (p.apisAdded) {
            APIMessage.removePluginApiClasses(p.classes);
            p.apisAdded = false;
        }
        if (p.unitRegistered) {
            ((DatabaseFacadeImpl) dbf).removePluginEntities(p.entities);
            FeaturePluginPersistenceUnits.unregister(p.id);
            p.unitRegistered = false;
        }
    }

    private void stopComponents(Plugin p) {
        stopComponents(p, c -> limited(p, "Component.stop", p.dir + "@" + System.identityHashCode(c),
                c.getClass().getName(), unloadMillis, c::stop));
    }

    // in the reverse order they started, then the periodic tasks they left
    private void stopComponents(Plugin p, Consumer<Component> stop) {
        List<Component> components = new ArrayList<>(p.components);
        p.components.clear();
        Collections.reverse(components);
        for (Component c : components) {
            quietly(String.format("stop %s", c.getClass().getName()), () -> stop.accept(c));
        }
        int cancelled = ((ThreadFacadeImpl) thdf).cancelTasksOf(p.classLoader);
        if (cancelled > 0) {
            logger.warn(String.format("feature plugin %s left %d periodic tasks running when it stopped, cancelled them", p.id, cancelled));
        }
    }

    // waits for the messages the plugin's services are still handling
    private void drain(Plugin p) {
        Set<String> ids = p.services.stream().map(Service::getId).collect(Collectors.toSet());
        Map<String, AtomicInteger> handling = p.services.stream().filter(s -> s instanceof CountingService)
                .collect(Collectors.toMap(Service::getId, s -> ((CountingService) s).handling, (a, b) -> a));
        long deadline = System.currentTimeMillis() + DRAIN_MILLIS;
        while (!ids.isEmpty() && System.currentTimeMillis() < deadline) {
            Map<String, SyncTaskStatistic> stats = ((ThreadFacadeImpl) thdf).getSyncTaskStatistics();
            ids.removeIf(id -> {
                SyncTaskStatistic s = stats.get(id);
                AtomicInteger n = handling.get(id);
                return (n == null || n.get() == 0) && (s == null || (s.getCurrentRunningThreadNum() == 0 && s.getPendingTaskNum() == 0));
            });
            if (!ids.isEmpty()) {
                try {
                    TimeUnit.MILLISECONDS.sleep(100);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    return;
                }
            }
        }
        if (!ids.isEmpty()) {
            logger.warn(String.format("services %s of feature plugin %s still handle messages after %d seconds, unloading it anyway",
                    ids, p.id, TimeUnit.MILLISECONDS.toSeconds(DRAIN_MILLIS)));
        }
    }

    /**
     * Closes what prepare made and drops the platform's cached references to the plugin's classes.
     */
    private void release(Plugin p) {
        closeContext(p);
        if (p.emf != null) {
            quietly("close the persistence unit of feature plugin " + p.id, p.emf::close);
        }
        if (p.classLoader == null) {
            return;
        }

        ClassLoader cl = p.classLoader;
        FeaturePluginClasses.remove(cl);
        FeaturePlugins.released(cl);
        JSONObjectUtil.forgetTypes(cl);
        CloudBusGson.forgetTypes(cl);
        LogSafeGson.forgetTypes(cl);
        LogSafeGson.removeClasses(cl);
        ((ThreadFacadeImpl) thdf).purgeTimers();
        CachedIntrospectionResults.clearClassLoader(cl);
        quietly("drop the transaction attributes of feature plugin " + p.id, FeaturePluginLoader::clearTransactionAttributes);
        ReflectionUtils.clearCache();
        AnnotationUtils.clearCache();
        ResolvableType.clearCache();
        Introspector.flushCaches();
        unloaded.add(new Unloaded(p.id, cl, fullGcCount()));
        quietly("close the class loader of feature plugin " + p.id, () -> {
            try {
                p.classLoader.close();
            } catch (java.io.IOException e) {
                throw new CloudRuntimeException(e);
            }
        });
    }

    private void closeContext(Plugin p) {
        GenericXmlApplicationContext context = p.context;
        if (context != null) {
            quietly("close the Spring context of feature plugin " + p.id, () ->
                    limited(p, "the destruction of its beans", p.dir + "@" + System.identityHashCode(p), SPRING_FOLDER,
                            unloadMillis, () -> {
                        context.close();
                        return null;
                    }));
        }
    }

    // the @Transactional attributes are cached by method, the plugin's among them; the cache fills again as methods run
    private static void clearTransactionAttributes() {
        TransactionAttributeSource tas = AnnotationTransactionAspect.aspectOf().getTransactionAttributeSource();
        if (tas instanceof AbstractFallbackTransactionAttributeSource) {
            Field f = ReflectionUtils.findField(AbstractFallbackTransactionAttributeSource.class, "attributeCache");
            ReflectionUtils.makeAccessible(f);
            ((Map<?, ?>) ReflectionUtils.getField(f, tas)).clear();
        }
    }

    /**
     * Logs the class loaders of unloaded plugin versions that a full GC since their unload has not collected; something
     * the plugin used still refers to them.
     */
    private void reportKeptClassLoaders() {
        unloaded.removeIf(u -> u.classLoader.get() == null);
        long now = fullGcCount();
        List<String> kept = unloaded.stream().filter(u -> now > u.fullGcCount).map(u -> u.id).collect(Collectors.toList());
        if (!kept.isEmpty()) {
            logger.warn(String.format("%d class loaders of unloaded feature plugins are kept after a full GC: %s", kept.size(), kept));
        }
    }

    private static long fullGcCount() {
        long n = 0;
        for (GarbageCollectorMXBean gc : ManagementFactory.getGarbageCollectorMXBeans()) {
            String name = gc.getName();
            if (name.contains("MarkSweep") || name.contains("Old") || name.contains("MSC")) {
                n += Math.max(0, gc.getCollectionCount());
            }
        }
        return n;
    }

    private DataSource dataSource() {
        return platform.getBean("DbFacadeDataSource", DataSource.class);
    }

    private Map<String, Object> platformJpaProperties() {
        return ((LocalContainerEntityManagerFactoryBean) platform.getBean("&entityManagerFactory")).getJpaPropertyMap();
    }
}
