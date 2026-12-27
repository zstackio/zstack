package org.zstack.network.service.virtualrouter;

import com.google.gson.JsonObject;
import org.apache.commons.io.FileUtils;
import org.apache.commons.io.IOUtils;
import org.junit.Test;
import org.springframework.beans.factory.BeanCreationException;
import org.springframework.beans.factory.InitializingBean;
import org.springframework.beans.factory.NoSuchBeanDefinitionException;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.config.AutowireCapableBeanFactory;
import org.springframework.beans.factory.config.BeanDefinition;
import org.springframework.beans.factory.support.AbstractBeanDefinition;
import org.springframework.beans.factory.support.RootBeanDefinition;
import org.springframework.context.annotation.AnnotationConfigUtils;
import org.springframework.context.support.GenericApplicationContext;
import org.zstack.core.componentloader.PluginRegistryImpl;
import org.zstack.core.plugin.FeaturePluginLoader;
import org.zstack.core.plugin.FeaturePlugins;
import org.zstack.core.thread.SyncTask;
import org.zstack.core.thread.SyncTaskStatistic;
import org.zstack.core.thread.ThreadFacadeImpl;
import org.zstack.header.core.Completion;
import org.zstack.header.core.ReturnValueCompletion;
import org.zstack.header.errorcode.ErrorCode;
import org.zstack.header.exception.CloudRuntimeException;
import org.zstack.header.plugin.contract.RouterFillInSet;
import org.zstack.header.plugin.contract.RouterFillIns;
import org.zstack.header.plugin.contract.RouterPluginCommands;
import org.zstack.utils.gson.JSONObjectUtil;

import javax.tools.ToolProvider;
import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.lang.reflect.Method;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.Map;
import java.util.Properties;
import java.util.concurrent.Future;
import java.util.concurrent.FutureTask;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import java.util.jar.JarEntry;
import java.util.jar.JarOutputStream;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

public class TestRouterPluginServices {
    private static final String ROUTER = "0123456789abcdef0123456789abcdef";
    private static final String PEER = "fedcba9876543210fedcba9876543210";

    static class Fixture extends RouterPluginServices {
        final Map<String, TestRouterPluginChannel.FakePoster> posters = new HashMap<>();
        // the database counter both management nodes share
        static final AtomicLong generations = new AtomicLong();
        // what a router named at its last status, as long as nobody has sent a set since
        final Map<String, Map<String, String>> reports = new HashMap<>();

        Fixture(String plugin) {
            super(plugin);
            for (String r : new String[]{ROUTER, PEER}) {
                TestRouterPluginChannel.FakePoster p = new TestRouterPluginChannel.FakePoster();
                p.replies.put("/plugin/" + plugin + "/echo", "{\"success\":true,\"reply\":{\"from\":\"" + r + "\"}}");
                p.replies.put("/pluginruntime/fillins", "{\"success\":true}");
                posters.put(r, p);
            }
        }

        Fixture() {
            this("router-probe");
        }

        @Override
        ErrorCode codedError(String globalErrorCode, String fmt, Object... args) {
            ErrorCode e = new ErrorCode();
            e.setCode("TEST");
            e.setDetails(String.format(fmt, args));
            e.setGlobalErrorCode(globalErrorCode);
            e.setFormatArgs(Arrays.stream(args).map(String::valueOf).toArray(String[]::new));
            return e;
        }

        @Override
        RouterPluginChannel.AsyncPoster posterFor(String routerUuid) {
            TestRouterPluginChannel.FakePoster p = posters.get(routerUuid);
            if (p == null) {
                return super.posterFor(routerUuid);
            }
            return (path, body, logBody, timeout, completion) -> {
                try {
                    completion.success(p.post(path, body, logBody, timeout));
                } catch (IOException e) {
                    completion.fail(codedError("TEST", "%s", e.getMessage()));
                }
            };
        }

        @Override
        String peerOf(String routerUuid) {
            return ROUTER.equals(routerUuid) ? PEER : null;
        }

        @Override
        long generation(String routerUuid) {
            return generations.incrementAndGet();
        }

        @Override
        Map<String, String> reported(String routerUuid, String digest) {
            Map<String, String> report = reports.get(routerUuid);
            return report != null && digest.equals(report.get("fillInDigest")) ? report : null;
        }
    }

    private static <T> ReturnValueCompletion<T> capture(AtomicReference<T> ok, AtomicReference<ErrorCode> failed) {
        return new ReturnValueCompletion<T>(null) {
            @Override
            public void success(T returnValue) {
                ok.set(returnValue);
            }

            @Override
            public void fail(ErrorCode errorCode) {
                failed.set(errorCode);
            }
        };
    }

    private static Completion capture(boolean[] done, AtomicReference<ErrorCode> failed) {
        return new Completion(null) {
            @Override
            public void success() {
                done[0] = true;
            }

            @Override
            public void fail(ErrorCode errorCode) {
                failed.set(errorCode);
            }
        };
    }

    /** A bean of a feature plugin that autowires both services, as a plugin's Spring context creates it. */
    public static class PluginBean {
        @Autowired
        RouterPluginCommands commands;
        @Autowired
        RouterFillIns fillIns;
    }

    /** A platform bean: no plugin defined its class. */
    public static class PlatformBean {
        @Autowired
        RouterPluginCommands commands;
    }

    /** Defines one class anew, as the class loader of one plugin package does. */
    static final class PluginLoader extends ClassLoader {
        private final Class<?> own;

        PluginLoader(Class<?> own) {
            super(TestRouterPluginServices.class.getClassLoader());
            this.own = own;
        }

        @Override
        protected Class<?> loadClass(String name, boolean resolve) throws ClassNotFoundException {
            // with its nested classes: the weaver moves a method with a completion into one
            if (!(name + "$").startsWith(own.getName() + "$")) {
                return super.loadClass(name, resolve);
            }
            synchronized (getClassLoadingLock(name)) {
                Class<?> c = findLoadedClass(name);
                if (c == null) {
                    try (InputStream in = getParent().getResourceAsStream(name.replace('.', '/') + ".class")) {
                        byte[] bytes = IOUtils.toByteArray(in);
                        c = defineClass(name, bytes, 0, bytes.length);
                    } catch (IOException e) {
                        throw new ClassNotFoundException(name, e);
                    }
                }
                return c;
            }
        }
    }

    static void loaded(Map<String, ClassLoader> plugins) throws Exception {
        Method set = FeaturePlugins.class.getDeclaredMethod("setClassLoaders", Map.class);
        set.setAccessible(true);
        set.invoke(null, plugins);
    }

    /** The platform's context with the services bean as VirtualRouter.xml declares it. */
    private static GenericApplicationContext platform() {
        GenericApplicationContext platform = new GenericApplicationContext();
        RootBeanDefinition services = new RootBeanDefinition(RouterPluginServices.class);
        services.setFactoryMethodName("boundTo");
        services.setScope(BeanDefinition.SCOPE_PROTOTYPE);
        services.setAutowireMode(AbstractBeanDefinition.AUTOWIRE_CONSTRUCTOR);
        platform.registerBeanDefinition("RouterPluginServices", services);
        platform.refresh();
        return platform;
    }

    private static Object pluginBean(GenericApplicationContext platform, Class<?> beanClass) {
        GenericApplicationContext ctx = new GenericApplicationContext();
        ctx.setParent(platform);
        ctx.setClassLoader(beanClass.getClassLoader());
        AnnotationConfigUtils.registerAnnotationConfigProcessors(ctx);
        ctx.registerBeanDefinition("bean", new RootBeanDefinition(beanClass));
        ctx.refresh();
        return ctx.getBean("bean");
    }

    private static java.lang.reflect.Field field(Class<?> c, String name) throws NoSuchFieldException {
        java.lang.reflect.Field f = c.getDeclaredField(name);
        f.setAccessible(true);
        return f;
    }

    @Test
    public void eachPluginGetsServicesBoundToItselfAndNoOneElseGetsAny() throws Exception {
        PluginLoader a = new PluginLoader(PluginBean.class);
        PluginLoader b = new PluginLoader(PluginBean.class);
        Class<?> beanA = a.loadClass(PluginBean.class.getName());
        Class<?> beanB = b.loadClass(PluginBean.class.getName());
        Map<String, ClassLoader> plugins = new HashMap<>();
        plugins.put("plugin-a", a);
        plugins.put("plugin-b", b);
        loaded(plugins);
        try {
            GenericApplicationContext platform = platform();
            Object inA = pluginBean(platform, beanA);
            Object inB = pluginBean(platform, beanB);
            RouterPluginServices commandsA = (RouterPluginServices) field(beanA, "commands").get(inA);
            RouterPluginServices fillInsA = (RouterPluginServices) field(beanA, "fillIns").get(inA);
            RouterPluginServices commandsB = (RouterPluginServices) field(beanB, "commands").get(inB);
            assertEquals("plugin-a", commandsA.pluginId());
            assertEquals("plugin-a", fillInsA.pluginId());
            assertEquals("plugin-b", commandsB.pluginId());
            // no call takes a plugin id or an object to take it from: plugin A holding plugin B's bean still sends as A
            for (Method m : RouterPluginCommands.class.getMethods()) {
                for (Class<?> p : m.getParameterTypes()) {
                    assertTrue(m + " takes an argument a plugin could forge", p != Object.class);
                }
            }

            try {
                pluginBean(platform, PlatformBean.class);
                fail("a platform bean got router plugin services");
            } catch (BeanCreationException expected) {
                assertTrue(expected.getMostSpecificCause() instanceof NoSuchBeanDefinitionException);
            }
            try {
                platform.getBean("RouterPluginServices");
                fail("a lookup without injection got router plugin services");
            } catch (BeanCreationException expected) {
                // no injection point, no plugin
            }
        } finally {
            loaded(new HashMap<>());
        }
    }

    /** The last bean of the plugin made by pluginFolder; it can make the load fail when the bean before it is there. */
    public static class LastBean implements InitializingBean {
        static boolean fails;
        static Object probe;

        public void setProbe(Object bean) {
            probe = bean;
        }

        @Override
        public void afterPropertiesSet() {
            if (fails) {
                throw new IllegalStateException("made-up failure of a plugin bean");
            }
        }
    }

    /** A plugin's folder as zstack-ctl lays it out; only the plugin's own class loader can define the class of its bean. */
    private static File pluginFolder() throws Exception {
        File dir = Files.createTempDirectory("router-probe").toFile();
        File source = new File(dir, "probe/ProbeBean.java");
        FileUtils.writeStringToFile(source, "package probe;\n"
                + "import org.springframework.beans.factory.annotation.Autowired;\n"
                + "public class ProbeBean {\n"
                + "    @Autowired org.zstack.header.plugin.contract.RouterPluginCommands commands;\n"
                + "    @Autowired org.zstack.header.plugin.contract.RouterFillIns fillIns;\n"
                + "}\n", StandardCharsets.UTF_8);
        assertEquals(0, ToolProvider.getSystemJavaCompiler().run(null, null, null,
                "-classpath", System.getProperty("java.class.path"), source.getPath()));
        File jar = new File(dir, "lib/router-probe.jar");
        assertTrue(jar.getParentFile().mkdir());
        try (JarOutputStream out = new JarOutputStream(Files.newOutputStream(jar.toPath()))) {
            out.putNextEntry(new JarEntry("probe/ProbeBean.class"));
            out.write(Files.readAllBytes(new File(dir, "probe/ProbeBean.class").toPath()));
        }
        FileUtils.writeStringToFile(new File(dir, "plugin.yaml"),
                "id: router-probe\nrequires: {contract: '>=1.7'}\nmn:\n  jars: [lib/router-probe.jar]\n", StandardCharsets.UTF_8);
        FileUtils.writeStringToFile(new File(dir, "classes/pluginSpringConfigXml/router-probe.xml"),
                "<beans xmlns=\"http://www.springframework.org/schema/beans\""
                        + " xmlns:xsi=\"http://www.w3.org/2001/XMLSchema-instance\" xsi:schemaLocation=\""
                        + "http://www.springframework.org/schema/beans"
                        + " http://www.springframework.org/schema/beans/spring-beans-3.0.xsd\">"
                        + "<bean id=\"probe\" class=\"probe.ProbeBean\"/>"
                        + "<bean id=\"last\" class=\"" + LastBean.class.getName() + "\">"
                        + "<property name=\"probe\" ref=\"probe\"/></bean></beans>", StandardCharsets.UTF_8);
        return dir;
    }

    /** The loader of the management node, which knows of no plugin but those it loads. */
    private static FeaturePluginLoader loader() throws Exception {
        FeaturePluginLoader loader = new FeaturePluginLoader();
        loader.setApplicationContext(platform());
        field(FeaturePluginLoader.class, "pluginRgty").set(loader, new PluginRegistryImpl());
        field(FeaturePluginLoader.class, "thdf").set(loader, new ThreadFacadeImpl() {
            @Override
            public <T> Future<T> syncSubmit(SyncTask<T> task) {
                FutureTask<T> ret = new FutureTask<>(task);
                ret.run();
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
        });
        return loader;
    }

    private static void assertBothServicesAreOf(String pluginId, Object bean) throws Exception {
        for (String name : new String[]{"commands", "fillIns"}) {
            assertEquals(pluginId, ((RouterPluginServices) field(bean.getClass(), name).get(bean)).pluginId());
        }
    }

    @Test
    public void aPluginGetsBothServicesWhenTheManagementNodeLoadsIt() throws Exception {
        FeaturePluginLoader loader = loader();
        File dir = pluginFolder();
        LastBean.fails = false;
        try {
            Object bean = loader.load("router-probe", dir).getApplicationContext().getBean("probe");
            assertBothServicesAreOf("router-probe", bean);
            assertEquals("router-probe", FeaturePlugins.pluginIdOf(bean.getClass()));
            loader.unload("router-probe");
            assertNull(FeaturePlugins.pluginIdOf(bean.getClass()));
        } finally {
            FileUtils.deleteQuietly(dir);
        }
    }

    @Test
    public void aFailedLoadIsForgottenAndTheNextLoadGetsBothServices() throws Exception {
        FeaturePluginLoader loader = loader();
        File dir = pluginFolder();
        LastBean.fails = true;
        try {
            loader.load("router-probe", dir);
            fail("a plugin was loaded although one of its beans fails");
        } catch (CloudRuntimeException e) {
            assertTrue(e.getMessage(), e.getMessage().contains("made-up failure of a plugin bean"));
            assertNull(FeaturePlugins.pluginIdOf(LastBean.probe.getClass()));
            LastBean.fails = false;
            assertBothServicesAreOf("router-probe", loader.load("router-probe", dir).getApplicationContext().getBean("probe"));
            loader.unload("router-probe");
        } finally {
            FileUtils.deleteQuietly(dir);
        }
    }

    /** Takes every bean of the platform by type, as AnsibleRunner's autowired Map<String, Object> property does. */
    public static class CollectsEveryBean {
        Map<String, Object> arguments;

        public void setArguments(Map<String, Object> arguments) {
            this.arguments = arguments;
        }
    }

    @Test
    public void aPlatformBeanThatCollectsEveryBeanByTypeIsCreatedWithoutTheServices() throws Exception {
        PluginLoader a = new PluginLoader(PluginBean.class);
        Class<?> beanA = a.loadClass(PluginBean.class.getName());
        loaded(Collections.singletonMap("plugin-a", a));
        try {
            GenericApplicationContext platform = platform();
            CollectsEveryBean bean = new CollectsEveryBean();
            // what @Configurable(autowire = BY_TYPE) does for each new object
            platform.getBeanFactory().autowireBeanProperties(bean, AutowireCapableBeanFactory.AUTOWIRE_BY_TYPE, false);
            assertFalse(bean.arguments.isEmpty());
            assertFalse(bean.arguments.containsKey("RouterPluginServices"));
            RouterPluginServices commandsA = (RouterPluginServices) field(beanA, "commands").get(pluginBean(platform, beanA));
            assertEquals("plugin-a", commandsA.pluginId());
        } finally {
            loaded(new HashMap<>());
        }
    }

    @Test
    public void aCommandReachesOnlyTheBoundPluginsOwnProgramOnBothHaRouters() {
        Fixture f = new Fixture();
        AtomicReference<Map<String, String>> ok = new AtomicReference<>();
        AtomicReference<ErrorCode> failed = new AtomicReference<>();
        f.postWithPeer(ROUTER, "echo", "{}", capture(ok, failed));
        assertNull(failed.get());
        assertEquals("{\"from\":\"" + PEER + "\"}", ok.get().get(PEER));
        assertEquals("/plugin/router-probe/echo", f.posters.get(ROUTER).paths.get(0));

        AtomicReference<String> one = new AtomicReference<>();
        f.post(ROUTER, "../pluginruntime/fillins", "{}", capture(one, failed));
        assertNotNull("a path outside the plugin's own was posted", failed.get());
        assertEquals(1, f.posters.get(ROUTER).paths.size());

        Fixture other = new Fixture("plugin-b");
        other.posters.putAll(f.posters);
        failed.set(null);
        other.post(ROUTER, "echo", "{}", capture(one, failed));
        assertEquals("/plugin/plugin-b/echo", f.posters.get(ROUTER).paths.get(1));
    }

    @Test
    public void bothRoutersOfAPairAreTriedAndEachOutcomeIsNamed() throws Exception {
        Fixture f = new Fixture();
        f.posters.get(ROUTER).replies.put("/plugin/router-probe/echo", "{\"success\":false,\"error\":\"router plugin router-probe is not running on this router\"}");
        AtomicReference<Map<String, String>> ok = new AtomicReference<>();
        AtomicReference<ErrorCode> failed = new AtomicReference<>();
        f.postWithPeer(ROUTER, "echo", "{}", capture(ok, failed));
        assertNotNull(failed.get());
        assertEquals("the peer is tried after the first router failed", 1, f.posters.get(PEER).paths.size());
        assertTrue(failed.get().getDetails().contains("router[uuid:" + ROUTER + "] failed"));
        assertTrue(failed.get().getDetails().contains("router[uuid:" + PEER + "] succeeded"));

        // a user reads the translation of the error code, filled with the arguments of the error
        for (String locale : new String[]{"zh_CN", "en_US"}) {
            File translations = new File("../../conf/i18n/globalErrorCodeMapping/global-error-" + locale + ".json");
            String template = JSONObjectUtil.toObject(FileUtils.readFileToString(translations, StandardCharsets.UTF_8), Properties.class)
                    .getProperty(failed.get().getGlobalErrorCode());
            assertEquals(failed.get().getDetails(), String.format(template, (Object[]) failed.get().getFormatArgs()));
        }
    }

    @Test
    public void aFillInSetGoesWithTheBoundPluginIdAndANewerGenerationFromEitherNode() {
        Fixture f = new Fixture();
        RouterFillInSet set = new RouterFillInSet().haproxyServer("*", "*", "ssl verify none").dnsmasq("address=/a.local/192.0.2.1")
                .file("ca.pem", new byte[]{1, 2}).firewallChain6("ZSP0123abcdo6", "-j RETURN")
                .firewallJump("observe", "in", "*", "ZSP0123abcdo6", "ipv6");
        AtomicReference<ErrorCode> failed = new AtomicReference<>();
        boolean[] done = {false};
        f.setWithPeer(ROUTER, set, capture(done, failed));
        assertTrue(failed.get() == null && done[0]);
        JsonObject body = f.posters.get(PEER).bodies.get(0);
        assertEquals("/pluginruntime/fillins", f.posters.get(PEER).paths.get(0));
        assertEquals(PEER, body.get("routerUuid").getAsString());
        assertEquals("router-probe", body.get("pluginId").getAsString());
        assertTrue(body.get("complete").getAsBoolean() && body.get("generation").getAsLong() > 0);
        assertEquals("ssl verify none", body.getAsJsonObject("haproxy").getAsJsonObject("*").getAsJsonObject("server").get("*").getAsString());
        assertEquals("AQI=", body.getAsJsonObject("files").get("ca.pem").getAsString());
        assertEquals("ipv6", body.getAsJsonObject("firewall").getAsJsonArray("jumps").get(0).getAsJsonObject().get("family").getAsString());
        assertTrue(!f.posters.get(PEER).logged.get(0).contains("AQI="));
        long first = body.get("generation").getAsLong();

        // the other management node, started at another time, still sends a newer generation
        Fixture otherNode = new Fixture();
        otherNode.set(ROUTER, new RouterFillInSet(), capture(done, failed));
        assertNull(failed.get());
        assertTrue(otherNode.posters.get(ROUTER).bodies.get(0).get("generation").getAsLong() > first);
    }

    private static RouterFillInSet withFile(int... content) {
        byte[] bytes = new byte[content.length];
        for (int i = 0; i < content.length; i++) {
            bytes[i] = (byte) content[i];
        }
        return new RouterFillInSet().dnsmasq("address=/a.local/192.0.2.1").file("ca.pem", bytes);
    }

    @Test
    public void aSetTheRouterReportsIsNotSentAgain() {
        Fixture f = new Fixture();
        TestRouterPluginChannel.FakePoster router = f.posters.get(ROUTER), peer = f.posters.get(PEER);
        AtomicReference<ErrorCode> failed = new AtomicReference<>();
        boolean[] done = {false};
        f.set(ROUTER, withFile(1, 2), capture(done, failed));
        f.set(ROUTER, withFile(1, 2), capture(done, failed));
        String digest = router.bodies.get(0).get("digest").getAsString();
        assertTrue(digest.matches("[0-9a-f]{64}"));
        assertEquals("the digest does not depend on the generation", digest, router.bodies.get(1).get("digest").getAsString());
        f.set(ROUTER, withFile(1, 3), capture(done, failed));
        assertFalse("a file's content counts", digest.equals(router.bodies.get(2).get("digest").getAsString()));

        f.reports.put(ROUTER, Collections.singletonMap("fillInDigest", digest));
        done[0] = false;
        f.setWithPeer(ROUTER, withFile(1, 2), capture(done, failed));
        assertTrue(failed.get() == null && done[0]);
        assertEquals("the router has it", 3, router.bodies.size());
        assertEquals("nothing is known of the peer", 1, peer.bodies.size());
        f.set(ROUTER, withFile(1, 3), capture(done, failed));
        assertEquals("another set goes out", 4, router.bodies.size());
        assertNull(failed.get());
    }

    @Test
    public void aDisconnectedRouterFailsTheCallbackAndItsPeerIsStillTried() throws Exception {
        Fixture f = new Fixture();
        f.posters.remove(ROUTER);
        field(RouterPluginServices.class, "directory").set(f, new RouterPluginDirectory() {
            @Override
            String managementIp(String routerUuid, String pluginId) {
                return null;
            }
        });

        AtomicReference<ErrorCode> failed = new AtomicReference<>();
        f.posterFor(ROUTER).post("/pluginruntime/fillins", "{}", "{}", 1000,
                capture(new AtomicReference<>(), failed));
        assertTrue(failed.getAndSet(null).getDetails().contains(ROUTER));

        boolean[] done = {false};
        f.setWithPeer(ROUTER, withFile(1), capture(done, failed));
        assertFalse(done[0]);
        assertTrue(failed.get().getDetails().contains("router[uuid:" + ROUTER + "] failed"));
        assertEquals(1, f.posters.get(PEER).paths.size());
    }

    @Test
    public void aSetTheRouterHasRefusedFailsWithTheSameReasonWithoutASend() {
        Fixture f = new Fixture();
        TestRouterPluginChannel.FakePoster router = f.posters.get(ROUTER);
        router.replies.put("/pluginruntime/fillins", "{\"success\":false,\"error\":\"dnsmasq: no such option\"}");
        AtomicReference<ErrorCode> failed = new AtomicReference<>();
        boolean[] done = {false};
        f.set(ROUTER, withFile(1), capture(done, failed));
        String details = failed.getAndSet(null).getDetails();
        assertTrue(details, details.contains("dnsmasq: no such option"));

        Map<String, String> report = new HashMap<>();
        report.put("fillInDigest", router.bodies.get(0).get("digest").getAsString());
        report.put("fillInRefusal", "dnsmasq: no such option");
        f.reports.put(ROUTER, report);
        f.set(ROUTER, withFile(1), capture(done, failed));
        assertEquals(details, failed.get().getDetails());
        assertEquals(1, router.bodies.size());
        assertFalse(done[0]);
    }
}
