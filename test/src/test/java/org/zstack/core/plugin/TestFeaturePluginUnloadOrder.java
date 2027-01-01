package org.zstack.core.plugin;

import featureplugin.KeptStatics;
import featureplugin.ProjectApiFixtures.*;
import org.junit.ClassRule;
import org.junit.Test;
import org.apache.commons.io.FileUtils;
import org.springframework.aop.config.AopConfigUtils;
import org.springframework.beans.factory.BeanClassLoaderAware;
import org.springframework.beans.factory.InitializingBean;
import org.springframework.beans.factory.wiring.BeanConfigurerSupport;
import org.springframework.beans.factory.wiring.BeanWiringInfo;
import org.springframework.context.annotation.AnnotationConfigUtils;
import org.springframework.context.support.GenericApplicationContext;
import org.springframework.http.HttpEntity;
import org.zstack.core.cloudbus.CloudBus;
import org.zstack.core.componentloader.PluginRegistry;
import org.zstack.core.componentloader.PluginRegistryImpl;
import org.zstack.core.db.FeaturePluginPersistenceUnits;
import org.zstack.core.rest.RESTFacadeImpl;
import org.zstack.core.thread.SyncTask;
import org.zstack.core.thread.SyncTaskStatistic;
import org.zstack.core.thread.ThreadFacadeImpl;
import org.zstack.header.Component;
import org.zstack.header.Service;
import org.zstack.header.errorcode.ErrorCode;
import org.zstack.header.exception.CloudRuntimeException;
import org.zstack.header.identity.OwnedByAccount;
import org.zstack.header.managementnode.ManagementNodeReadyExtensionPoint;
import org.zstack.header.message.Message;
import org.zstack.header.rest.SyncHttpCallHandler;
import org.zstack.header.vo.ResourceVO;
import org.zstack.utils.FeaturePluginClasses;
import org.zstack.utils.gson.JSONObjectUtil;

import javax.persistence.EntityManagerFactory;
import java.io.File;
import java.lang.ref.WeakReference;
import java.lang.reflect.InvocationTargetException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.LinkedHashMap;

import java.lang.reflect.Constructor;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.net.URL;
import java.net.URLClassLoader;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Future;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

/**
 * FeaturePluginLoader.deactivate as an unload runs it: the unloading steps, the services unregistered, the drain of
 * the messages they handle, the drained steps, the components stopped. The loader is built without Spring; its bus
 * and thread facade record what is asked of them.
 */
public class TestFeaturePluginUnloadOrder {
    @ClassRule
    public static final KeptStatics STATICS = new KeptStatics(FeaturePlugins.class, FeaturePluginClasses.class);

    private final List<String> events = new CopyOnWriteArrayList<>();

    // a thread facade without queues: a sync task gets a thread of its own, the drain reads no statistic, stopping
    // cancels no task
    public static class QuietThreadFacade extends ThreadFacadeImpl {
        public QuietThreadFacade() {
            // nobody stops it, so the threads of its timers end now
            try {
                Field timers = ThreadFacadeImpl.class.getDeclaredField("timerPool");
                timers.setAccessible(true);
                Method stop = timers.getType().getDeclaredMethod("stop");
                stop.setAccessible(true);
                stop.invoke(timers.get(this));
            } catch (ReflectiveOperationException e) {
                throw new IllegalStateException(e);
            }
        }

        @Override
        public <T> Future<T> syncSubmit(SyncTask<T> task) {
            FutureTask<T> ret = new FutureTask<>(task);
            Thread thread = new Thread(ret, task.getName());
            thread.setDaemon(true);
            thread.start();
            return ret;
        }

        @Override
        public Map<String, SyncTaskStatistic> getSyncTaskStatistics() {
            return Collections.emptyMap();
        }

        @Override
        public int cancelTasksOf(ClassLoader cl) {
            return 0;
        }
    }

    class Step implements FeaturePluginRuntimeExtensionPoint {
        final String name;
        final AtomicInteger handling;
        final boolean throwsWhenDrained;

        Step(String name, AtomicInteger handling, boolean throwsWhenDrained) {
            this.name = name;
            this.handling = handling;
            this.throwsWhenDrained = throwsWhenDrained;
        }

        @Override
        public void featurePluginLoaded(LoadedFeaturePlugin plugin) {
        }

        @Override
        public void featurePluginUnloading(LoadedFeaturePlugin plugin) {
            events.add(name + " unloading, handling " + handling.get());
        }

        @Override
        public void featurePluginDrained(LoadedFeaturePlugin plugin) {
            events.add(name + " drained, handling " + handling.get());
            if (throwsWhenDrained) {
                throw new IllegalStateException("made-up failure of a drained step");
            }
        }
    }

    static void set(Object o, String field, Object value) throws Exception {
        Field f = o.getClass().getDeclaredField(field);
        f.setAccessible(true);
        f.set(o, value);
    }

    // a loader without Spring: its bus records what is asked of it, its registry holds the runtime steps given
    private FeaturePluginLoader loader(List<FeaturePluginRuntimeExtensionPoint> registry) throws Exception {
        FeaturePluginLoader loader = new FeaturePluginLoader();
        set(loader, "pluginRgty", Proxy.newProxyInstance(getClass().getClassLoader(), new Class[]{PluginRegistry.class},
                (proxy, method, args) -> method.getName().equals("getExtensionList") ? registry : null));
        set(loader, "bus", Proxy.newProxyInstance(getClass().getClassLoader(), new Class[]{CloudBus.class},
                (proxy, method, args) -> {
                    if (method.getName().equals("unregisterService")) {
                        events.add("service unregistered");
                    }
                    return null;
                }));
        set(loader, "thdf", new QuietThreadFacade());
        // what zstack.xml switches on: annotation-config and aspectj-autoproxy
        GenericApplicationContext platform = new GenericApplicationContext();
        AnnotationConfigUtils.registerAnnotationConfigProcessors(platform);
        AopConfigUtils.registerAspectJAnnotationAutoProxyCreatorIfNecessary(platform);
        platform.refresh();
        set(loader, "platform", platform);
        return loader;
    }

    @SuppressWarnings("unchecked")
    private void unload(boolean secondStepThrows) throws Exception {
        // a message of the plugin's service still being handled; it ends while the loader drains
        AtomicInteger handling;
        Service service = new Service() {
            @Override
            public void handleMessage(Message msg) {
            }

            @Override
            public String getId() {
                return "probe-service";
            }

            @Override
            public int getSyncLevel() {
                return 0;
            }

            @Override
            public List<String> getAliasIds() {
                return null;
            }

            @Override
            public boolean start() {
                return true;
            }

            @Override
            public boolean stop() {
                return true;
            }
        };
        FeaturePluginLoader.CountingService counting = new FeaturePluginLoader.CountingService(service);
        handling = counting.handling;
        handling.set(1);

        Class<?> pluginClass = Class.forName(FeaturePluginLoader.class.getName() + "$Plugin");
        Constructor<?> c = pluginClass.getDeclaredConstructor();
        c.setAccessible(true);
        Object p = c.newInstance();
        URLClassLoader cl = new URLClassLoader(new URL[0], getClass().getClassLoader());
        set(p, "id", "probe");
        set(p, "classLoader", cl);
        set(p, "view", new LoadedFeaturePlugin("probe", cl, Collections.emptyList(), Collections.emptyMap(),
                Collections.emptyList(), null));
        List<FeaturePluginRuntimeExtensionPoint> steps = Arrays.asList(new Step("first", handling, false),
                new Step("second", handling, secondStepThrows));
        FeaturePluginLoader loader = loader(steps);
        ((List<Object>) get(p, "runtimeExtensions")).addAll(steps);
        ((List<Object>) get(p, "services")).add(counting);
        ((List<Object>) get(p, "components")).add(new Component() {
            @Override
            public boolean start() {
                return true;
            }

            @Override
            public boolean stop() {
                events.add("components stopped");
                return true;
            }
        });

        Thread ends = new Thread(() -> {
            try {
                Thread.sleep(300);
            } catch (InterruptedException ignored) {
            }
            events.add("handling ended");
            handling.set(0);
        });
        ends.start();

        Method deactivate = FeaturePluginLoader.class.getDeclaredMethod("deactivate", pluginClass);
        deactivate.setAccessible(true);
        deactivate.invoke(loader, p);
        ends.join();
    }

    private static Object get(Object o, String field) throws Exception {
        Field f = o.getClass().getDeclaredField(field);
        f.setAccessible(true);
        return f.get(o);
    }

    private static final String PATH = "/plugin/probe/report";

    // a handler of the class loader given, as a plugin's bean registers it
    @SuppressWarnings("unchecked")
    static SyncHttpCallHandler<LinkedHashMap> handlerOf(ClassLoader cl) {
        return (SyncHttpCallHandler<LinkedHashMap>) Proxy.newProxyInstance(cl, new Class[]{SyncHttpCallHandler.class},
                (proxy, method, args) -> {
                    switch (method.getName()) {
                        case "handleSyncHttpCall":
                            return "answer";
                        case "hashCode":
                            return System.identityHashCode(proxy);
                        case "equals":
                            return proxy == args[0];
                        default:
                            return "probe handler";
                    }
                });
    }

    // a plugin bean registering a handler while the plugin's context is built
    public static class RegisteringBean implements BeanClassLoaderAware, InitializingBean {
        static RESTFacadeImpl facade;
        private ClassLoader cl;

        @Override
        public void setBeanClassLoader(ClassLoader cl) {
            this.cl = cl;
        }

        @Override
        public void afterPropertiesSet() {
            facade.registerSyncHttpCallHandler(PATH, LinkedHashMap.class, handlerOf(cl));
        }
    }

    public static class FailingBean implements InitializingBean {
        @Override
        public void afterPropertiesSet() {
            throw new IllegalStateException("made-up failure of a plugin bean");
        }
    }

    private static File pluginDir(boolean failing) throws Exception {
        String beans = "<bean id=\"registering\" class=\"" + RegisteringBean.class.getName() + "\"/>"
                + (failing ? "<bean id=\"failing\" class=\"" + FailingBean.class.getName() + "\"/>" : "");
        return pluginDir(beans);
    }

    static File pluginDir(String beans) throws Exception {
        return pluginDir(beans, "requires: {contract: '>=1.0'}\n");
    }

    private static File pluginDir(String beans, String yamlFields) throws Exception {
        File dir = Files.createTempDirectory("probe-plugin").toFile();
        FileUtils.writeStringToFile(new File(dir, "plugin.yaml"), "id: probe\n" + yamlFields, StandardCharsets.UTF_8);
        FileUtils.writeStringToFile(new File(dir, "classes/pluginSpringConfigXml/probe.xml"),
                "<?xml version=\"1.0\" encoding=\"UTF-8\"?><beans xmlns=\"http://www.springframework.org/schema/beans\""
                        + " xmlns:zstack=\"http://zstack.org/schema/zstack\""
                        + " xmlns:xsi=\"http://www.w3.org/2001/XMLSchema-instance\" xsi:schemaLocation=\""
                        + "http://www.springframework.org/schema/beans"
                        + " http://www.springframework.org/schema/beans/spring-beans-3.0.xsd"
                        + " http://zstack.org/schema/zstack http://zstack.org/schema/zstack/plugin.xsd\">" + beans + "</beans>",
                StandardCharsets.UTF_8);
        return dir;
    }

    @Test
    public void withdrawNewWorkButKeepHandlersUntilDrained() throws Exception {
        PluginRegistryImpl registry = new PluginRegistryImpl();
        List<CharSequence> entries = registry.getExtensionList(CharSequence.class);
        List<Appendable> handlers = registry.getExtensionList(Appendable.class);
        registry.saveExtensionAsMap(CharSequence.class, CharSequence::length);
        registry.getExtensionList(FeaturePluginRuntimeExtensionPoint.class).add(new FeaturePluginRuntimeExtensionPoint() {
            @Override
            public void featurePluginLoaded(LoadedFeaturePlugin plugin) {
            }

            @Override
            public List<Class<?>> featurePluginEntryPoints() {
                return Collections.singletonList(CharSequence.class);
            }

            @Override
            public void featurePluginUnloading(LoadedFeaturePlugin plugin) {
                events.add(entries.size() + "/" + handlers.size() + "/" +
                        (registry.getExtensionFromMap(0, CharSequence.class) == null));
            }
        });
        FeaturePluginLoader loader = loader(Collections.emptyList());
        set(loader, "pluginRgty", registry);
        File dir = pluginDir("<bean id=\"probe\" class=\"java.lang.StringBuilder\"><zstack:plugin>"
                + "<zstack:extension interface=\"java.lang.CharSequence\"/>"
                + "<zstack:extension interface=\"java.lang.Appendable\"/></zstack:plugin></bean>");
        try {
            loader.load("probe", dir);
            assertEquals(1, entries.size());
            assertEquals(entries.get(0), registry.getExtensionFromMap(0, CharSequence.class));
            loader.unload("probe");
            assertEquals(Collections.singletonList("0/1/true"), events);
            assertTrue(handlers.isEmpty());
        } finally {
            FileUtils.deleteDirectory(dir);
        }
    }

    private static String answer(RESTFacadeImpl facade) throws Exception {
        Field f = RESTFacadeImpl.class.getDeclaredField("httpCallhandlers");
        f.setAccessible(true);
        Object wrapper = ((Map<?, ?>) f.get(facade)).get(PATH);
        if (wrapper == null) {
            return null;
        }
        Method handle = wrapper.getClass().getMethod("handle", HttpEntity.class);
        handle.setAccessible(true);
        return (String) handle.invoke(wrapper, new HttpEntity<>("{}"));
    }

    @Test
    public void aFailedActivationLeavesNoHandlerOfThePlugin() throws Exception {
        // an activation failing before the runtime steps (the entity check, the RBAC check): deactivate gets a
        // plugin whose runtime extensions were never told of it
        RESTFacadeImpl facade = new RESTFacadeImpl();
        FeaturePluginLoader loader = loader(Collections.singletonList(facade));
        URLClassLoader cl = new URLClassLoader(new URL[0], getClass().getClassLoader());
        facade.registerSyncHttpCallHandler(PATH, LinkedHashMap.class, handlerOf(cl));
        Class<?> pluginClass = Class.forName(FeaturePluginLoader.class.getName() + "$Plugin");
        Constructor<?> c = pluginClass.getDeclaredConstructor();
        c.setAccessible(true);
        Object p = c.newInstance();
        set(p, "id", "probe");
        set(p, "classLoader", cl);
        set(p, "view", new LoadedFeaturePlugin("probe", cl, Collections.emptyList(), Collections.emptyMap(),
                Collections.emptyList(), null));

        Method deactivate = FeaturePluginLoader.class.getDeclaredMethod("deactivate", pluginClass);
        deactivate.setAccessible(true);
        deactivate.invoke(loader, p);

        assertNull(answer(facade));
        // the corrected package registers the path at once
        facade.registerSyncHttpCallHandler(PATH, LinkedHashMap.class,
                handlerOf(new URLClassLoader(new URL[0], getClass().getClassLoader())));
        assertEquals("answer", answer(facade));
    }

    @Test
    public void switchHoldsOnlyTheOwningPluginAndPreservesInterruption() {
        String id = "switch-probe";
        FeaturePluginGate.open(id);
        try {
            assertTrue(FeaturePluginGate.isSwitching(id));
            assertTrue(FeaturePluginGate.awaitPlugin(id + "-other"));
            assertNull(FeaturePluginGate.awaitPath("/" + id + "-other/query"));
            Thread.currentThread().interrupt();
            org.junit.Assert.assertFalse(FeaturePluginGate.awaitPlugin(id));
            assertTrue(Thread.currentThread().isInterrupted());
            assertEquals(id, FeaturePluginGate.awaitPath("/" + id + "/query"));
            assertTrue(Thread.currentThread().isInterrupted());
        } finally {
            Thread.interrupted();
            FeaturePluginGate.close(id);
        }
        org.junit.Assert.assertFalse(FeaturePluginGate.isSwitching(id));
        assertTrue(FeaturePluginGate.awaitPlugin(id));
        assertNull(FeaturePluginGate.awaitPath("/" + id));
    }

    @Test
    @SuppressWarnings("unchecked")
    public void busyUpgradeKeepsTheOldLoadAndDropsPreparedHandlers() throws Exception {
        RESTFacadeImpl facade = new RESTFacadeImpl();
        RegisteringBean.facade = facade;
        FeaturePluginLoader loader = loader(Collections.singletonList(facade));
        Constructor<?> ctor = Class.forName(FeaturePluginLoader.class.getName() + "$Plugin").getDeclaredConstructor();
        ctor.setAccessible(true);
        Object p = ctor.newInstance();
        File dir = pluginDir(false);
        try (URLClassLoader cl = new URLClassLoader(new URL[0], getClass().getClassLoader())) {
            LoadedFeaturePlugin old = new LoadedFeaturePlugin("probe", cl, Collections.emptyList(),
                    Collections.emptyMap(), Collections.emptyList(), null);
            set(p, "id", old.getId());
            set(p, "classLoader", cl);
            set(p, "view", old);
            ((Map<String, Object>) get(loader, "loaded")).put(old.getId(), p);
            assertTrue(old.enterCall());
            try {
                org.junit.Assert.assertThrows(FeaturePluginLoader.Busy.class, () -> loader.switchTo(old.getId(), dir));
                assertNull(answer(facade));
                assertEquals(cl, loader.classLoaders().get(old.getId()));
            } finally {
                old.leaveCall();
            }
            assertTrue(old.enterCall());
            old.leaveCall();
        } finally {
            FileUtils.deleteQuietly(dir);
        }
    }

    @Test
    public void aFailedPrepareLeavesNoHandlerOfThePlugin() throws Exception {
        RESTFacadeImpl facade = new RESTFacadeImpl();
        RegisteringBean.facade = facade;
        FeaturePluginLoader loader = loader(Collections.singletonList(facade));
        Method prepare = FeaturePluginLoader.class.getDeclaredMethod("prepare", String.class, File.class);
        prepare.setAccessible(true);

        // a bean registers the handler, the next bean fails: the context is not built
        try {
            prepare.invoke(loader, "probe", pluginDir(true));
            fail("the plugin's context was built");
        } catch (InvocationTargetException e) {
            assertTrue(e.getCause().getMessage(), e.getCause().getMessage().contains("made-up failure"));
        }
        assertNull(answer(facade));

        // the corrected package registers the same path
        prepare.invoke(loader, "probe", pluginDir(false));
        assertEquals("answer", answer(facade));
    }

    @Test
    public void theDrainedStepsComeAfterTheDrainAndBeforeTheComponentsStop() throws Exception {
        unload(false);
        assertEquals(Arrays.asList(
                "second unloading, handling 1",
                "first unloading, handling 1",
                "service unregistered",
                "handling ended",
                "second drained, handling 0",
                "first drained, handling 0",
                "components stopped"), events);
    }

    @Test
    public void aDrainedStepThatThrowsDoesNotStopTheUnload() throws Exception {
        unload(true);
        assertEquals(Arrays.asList(
                "second unloading, handling 1",
                "first unloading, handling 1",
                "service unregistered",
                "handling ended",
                "second drained, handling 0",
                "first drained, handling 0",
                "components stopped"), events);
    }

    static class PlainVO {
    }

    private static void call(String step, FeaturePluginLoader loader, Object plugin) throws Exception {
        Method m = FeaturePluginLoader.class.getDeclaredMethod(step, plugin.getClass());
        m.setAccessible(true);
        try {
            m.invoke(loader, plugin);
        } catch (InvocationTargetException e) {
            throw (Exception) e.getCause();
        }
    }

    // why a package with an API open to projects and these entities is refused, null when it is activated
    @SuppressWarnings("unchecked")
    private String refusal(Class<?>... entities) throws Exception {
        FeaturePluginLoader loader = loader(Collections.emptyList());
        set(loader, "pluginRgty", new PluginRegistryImpl());
        Method prepare = FeaturePluginLoader.class.getDeclaredMethod("prepare", String.class, File.class);
        prepare.setAccessible(true);
        File dir = pluginDir("");
        Object p = prepare.invoke(loader, "probe", dir);
        ClassLoader cl = getClass().getClassLoader();
        set(p, "classLoader", cl);
        set(p, "view", new LoadedFeaturePlugin("probe", cl, Collections.emptyList(), Collections.emptyMap(),
                Collections.emptyList(), null));
        ((List<Class<?>>) get(p, "classes")).addAll(Arrays.asList(APIOpenThingMsg.class, OpenToProjects.class));
        ((List<Class<?>>) get(p, "entities")).addAll(Arrays.asList(entities));
        FeaturePluginPersistenceUnits.register("probe", (EntityManagerFactory) Proxy.newProxyInstance(cl,
                new Class[]{EntityManagerFactory.class}, (proxy, method, args) -> null), null, Arrays.asList(entities));
        try {
            call("activate", loader, p);
            return null;
        } catch (CloudRuntimeException e) {
            return e.getMessage();
        } finally {
            call("deactivate", loader, p);
            FeaturePluginPersistenceUnits.unregister("probe");
            FileUtils.deleteQuietly(dir);
        }
    }

    @Test
    public void projectsReachAPackageWithResourcesOnlyWhenEachOfThemHasAnOwner() throws Exception {
        String refused = "feature plugin probe opens APIs to projects and stores resources (%s): declare all its APIs in"
                + " adminOnlyAPIs, or let every one of these resources implement OwnedByAccount";
        assertNull(refusal(OwnedThingVO.class));
        assertNull(refusal(OwnedThingVO.class, PlainVO.class));
        assertNull(refusal(PlainVO.class));
        assertEquals(String.format(refused, "OwnedThingVO, ThingVO"), refusal(ThingVO.class, OwnedThingVO.class));
    }

    @Test
    public void onlyAResourceCanHaveAnOwner() throws Exception {
        Method prepare = FeaturePluginLoader.class.getDeclaredMethod("prepare", String.class, File.class);
        prepare.setAccessible(true);
        InvocationTargetException e = org.junit.Assert.assertThrows(InvocationTargetException.class,
                () -> prepare.invoke(loader(Collections.emptyList()), "probe",
                        pluginDir("", "requires: {contract: '>=1.0'}\nmn: {entities: ['" + OwnedPlainVO.class.getName()
                                + "']}\n")));
        assertTrue(e.getCause().getMessage(), e.getCause().getMessage().contains("a plugin entity that implements"
                + " OwnedByAccount must extend ResourceVO, the platform keeps an owner for resources only: "
                + OwnedPlainVO.class.getName()));
    }

    /** A plugin whose own code does not come back in the step that hangsIn names, until it is released. */
    public static class HangingBean implements BeanClassLoaderAware, InitializingBean, Component,
            ManagementNodeReadyExtensionPoint {
        static volatile String hangsIn;
        static volatile CountDownLatch released;
        static RESTFacadeImpl facade;
        static final List<String> steps = new CopyOnWriteArrayList<>();
        private ClassLoader cl;

        static void hangIn(String step) {
            hangsIn = step;
            released = new CountDownLatch(1);
            facade = new RESTFacadeImpl();
            steps.clear();
        }

        private void step(String step) {
            steps.add(step);
            if (step.equals(hangsIn)) {
                try {
                    released.await();
                } catch (InterruptedException e) {
                    throw new IllegalStateException(e);
                }
                // what a slow step registers when the platform has given up
                facade.registerSyncHttpCallHandler(PATH, LinkedHashMap.class, handlerOf(cl));
                steps.add(step + " ended");
            }
        }

        @Override
        public void setBeanClassLoader(ClassLoader cl) {
            this.cl = cl;
        }

        @Override
        public void afterPropertiesSet() {
            step("bean");
        }

        @Override
        public boolean start() {
            step("start");
            return true;
        }

        @Override
        public void managementNodeReady() {
            step("ready");
        }

        @Override
        public boolean stop() {
            step("stop");
            return true;
        }
    }

    static final String HANGING_BEAN = "<bean id=\"probe\" class=\"" + HangingBean.class.getName() + "\"><zstack:plugin>"
            + "<zstack:extension interface=\"org.zstack.header.Component\"/>"
            + "<zstack:extension interface=\"org.zstack.header.managementnode.ManagementNodeReadyExtensionPoint\"/>"
            + "</zstack:plugin></bean>";

    private FeaturePluginLoader loaderOfReadyNode() throws Exception {
        FeaturePluginLoader loader = loader(Collections.emptyList());
        PluginRegistryImpl registry = new PluginRegistryImpl();
        registry.getExtensionList(FeaturePluginRuntimeExtensionPoint.class).add(HangingBean.facade);
        set(loader, "pluginRgty", registry);
        // long enough for the steps that do come back, on a busy machine too
        limitTo(loader, 3000);
        set(loader, "nodeReady", true);
        return loader;
    }

    @Test(timeout = 60000)
    public void aPluginWhoseCodeDoesNotComeBackIsNotLoadedAndTheNextOneIs() throws Exception {
        for (String step : Arrays.asList("bean", "start", "ready")) {
            HangingBean.hangIn(step);
            FeaturePluginLoader loader = loaderOfReadyNode();
            File hanging = pluginDir(HANGING_BEAN);
            File good = pluginDir(HANGING_BEAN);
            try {
                CloudRuntimeException e = org.junit.Assert.assertThrows(step, CloudRuntimeException.class,
                        () -> loader.load("probe", hanging));
                assertTrue(e.getMessage(), e.getMessage().startsWith("feature plugin probe cannot be loaded: "));
                assertTrue(e.getMessage(), e.getMessage().endsWith("did not finish in 3 s"));
                org.junit.Assert.assertFalse(step, loader.isLoaded("probe"));

                // the same package again is refused at once, its code still holds a thread
                e = org.junit.Assert.assertThrows(step, CloudRuntimeException.class, () -> loader.load("probe", hanging));
                assertTrue(e.getMessage(), e.getMessage().endsWith(FeaturePluginHookCalls.EARLIER_CALL));

                // the corrected package
                HangingBean.hangsIn = null;
                loader.load("probe", good);
                assertTrue(step, loader.isLoaded("probe"));
                loader.unload("probe");
                org.junit.Assert.assertFalse(step, loader.isLoaded("probe"));
            } finally {
                HangingBean.released.countDown();
                FileUtils.deleteQuietly(hanging);
                FileUtils.deleteQuietly(good);
            }
        }
    }

    @Test(timeout = 60000)
    public void whatACodeThatComesBackLateRegisteredGoes() throws Exception {
        for (String step : Arrays.asList("bean", "start", "ready")) {
            HangingBean.hangIn(step);
            FeaturePluginLoader loader = loaderOfReadyNode();
            File dir = pluginDir(HANGING_BEAN);
            try {
                org.junit.Assert.assertThrows(step, CloudRuntimeException.class, () -> loader.load("probe", dir));
                CountDownLatch undone = new CountDownLatch(1);
                ((PluginRegistryImpl) get(loader, "pluginRgty")).getExtensionList(FeaturePluginRuntimeExtensionPoint.class)
                        .add(0, new Step("late", new AtomicInteger(), false) {
                            @Override
                            public void featurePluginDrained(LoadedFeaturePlugin plugin) {
                                undone.countDown();
                            }
                        });
                HangingBean.released.countDown();
                assertTrue(step, undone.await(10, TimeUnit.SECONDS));
                assertTrue(step, HangingBean.steps.contains(step + " ended"));
                assertNull(step, answer(HangingBean.facade));
            } finally {
                FileUtils.deleteQuietly(dir);
            }
        }
    }

    @Test(timeout = 60000)
    public void theNextLoadForgetsTheClassesAnAnswerAfterTheUnloadBroughtBack() throws Exception {
        HangingBean.hangIn(null);
        FeaturePluginLoader loader = loaderOfReadyNode();
        File dir = pluginDir(HANGING_BEAN);
        try {
            loader.load("probe", dir);
            ClassLoader cl = loader.classLoaders().get("probe");
            Class<?> own = Proxy.getProxyClass(cl, Runnable.class);
            loader.unload("probe");
            JSONObjectUtil.toObject("null", own);
            loader.load("probe", dir);
            assertEquals(0, JSONObjectUtil.forgetTypes(cl));
        } finally {
            FileUtils.deleteQuietly(dir);
        }
    }

    @Test(timeout = 60000)
    public void theSpringContextOfThePlatformKeepsNoUnloadedPlugin() throws Exception {
        HangingBean.hangIn(null);
        FeaturePluginLoader loader = loaderOfReadyNode();
        BeanConfigurerSupport configurer = new BeanConfigurerSupport();
        configurer.setBeanFactory(((GenericApplicationContext) get(loader, "platform")).getBeanFactory());
        configurer.setBeanWiringInfoResolver(o -> new BeanWiringInfo(BeanWiringInfo.AUTOWIRE_BY_TYPE, false));
        File dir = pluginDir(HANGING_BEAN);
        try {
            for (WeakReference<?> unloaded : Arrays.asList(usedAndUnloaded(loader, dir, configurer), usedAndUnloaded(loader, dir, configurer))) {
                for (int i = 0; i < 100 && unloaded.get() != null; i++) {
                    System.gc();
                    Thread.sleep(50);
                }
                assertNull("the class loader of an unloaded plugin", unloaded.get());
            }
        } finally {
            FileUtils.deleteQuietly(dir);
        }
    }

    // a plugin that made an object of a @Configurable class, which the platform's Spring context configured
    private static WeakReference<ClassLoader> usedAndUnloaded(FeaturePluginLoader loader, File dir, BeanConfigurerSupport configurer) {
        loader.load("probe", dir);
        ClassLoader cl = loader.classLoaders().get("probe");
        configurer.configureBean(Proxy.newProxyInstance(cl, new Class[]{Runnable.class}, (proxy, method, args) -> null));
        loader.unload("probe");
        return new WeakReference<>(cl);
    }

    @Test(timeout = 60000)
    public void aComponentThatDoesNotStopDoesNotHoldTheUnload() throws Exception {
        HangingBean.hangIn("stop");
        FeaturePluginLoader loader = loaderOfReadyNode();
        File dir = pluginDir(HANGING_BEAN);
        try {
            loader.load("probe", dir);
            loader.unload("probe");
            org.junit.Assert.assertFalse(loader.isLoaded("probe"));
            HangingBean.hangsIn = null;
            loader.load("probe", dir);
            assertTrue(loader.isLoaded("probe"));
        } finally {
            HangingBean.released.countDown();
            FileUtils.deleteQuietly(dir);
        }
    }

    @Test(timeout = 60000)
    public void theOtherComponentsAreStoppedWhenOneDoesNotStop() throws Exception {
        FeaturePluginLoader loader = loaderOfReadyNode();
        // the last component stops first
        File dir = pluginDir(HANGING_BEAN.replace("probe", "last") + HANGING_BEAN);
        try {
            HangingBean.hangIn("stop");
            loader.load("probe", dir);
            loader.unload("probe");
            assertEquals("both were asked to stop", 2, Collections.frequency(HangingBean.steps, "stop"));

            // the same package, loaded again while a stop of its earlier load still hangs
            HangingBean.hangsIn = null;
            loader.load("probe", dir);
            loader.unload("probe");
            assertEquals("both were asked to stop again", 4, Collections.frequency(HangingBean.steps, "stop"));
        } finally {
            HangingBean.released.countDown();
            FileUtils.deleteQuietly(dir);
        }
    }

    // the limits of a plugin's own code, and the text of a failure without the platform's error facade
    @SuppressWarnings("unchecked")
    static void limitTo(FeaturePluginLoader loader, long millis) throws Exception {
        for (String limit : Arrays.asList("loadMillis", "unloadMillis")) {
            set(loader, limit, millis);
        }
        set(loader, "ownCode", new java.util.concurrent.ConcurrentHashMap<String, FeaturePluginHookCalls>() {
            @Override
            public FeaturePluginHookCalls computeIfAbsent(String what,
                    java.util.function.Function<? super String, ? extends FeaturePluginHookCalls> unused) {
                return super.computeIfAbsent(what, k -> new FeaturePluginHookCalls(k) {
                    @Override
                    protected ErrorCode error(String fmt, Object... args) {
                        return new ErrorCode("SYS.1000", "operation error", String.format(fmt, args));
                    }
                });
            }
        });
    }
}
