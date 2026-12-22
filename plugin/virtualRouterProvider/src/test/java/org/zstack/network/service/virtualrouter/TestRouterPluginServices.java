package org.zstack.network.service.virtualrouter;

import com.google.gson.JsonObject;
import org.apache.commons.io.IOUtils;
import org.junit.Test;
import org.springframework.beans.factory.BeanCreationException;
import org.springframework.beans.factory.NoSuchBeanDefinitionException;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.config.AutowireCapableBeanFactory;
import org.springframework.beans.factory.config.BeanDefinition;
import org.springframework.beans.factory.support.AbstractBeanDefinition;
import org.springframework.beans.factory.support.RootBeanDefinition;
import org.springframework.context.annotation.AnnotationConfigUtils;
import org.springframework.context.support.GenericApplicationContext;
import org.zstack.core.plugin.FeaturePlugins;
import org.zstack.header.core.Completion;
import org.zstack.header.core.ReturnValueCompletion;
import org.zstack.header.errorcode.ErrorCode;
import org.zstack.header.plugin.contract.RouterFillInSet;
import org.zstack.header.plugin.contract.RouterFillIns;
import org.zstack.header.plugin.contract.RouterPluginCommands;

import java.io.IOException;
import java.io.InputStream;
import java.lang.reflect.Method;
import java.util.Collections;
import java.util.HashMap;
import java.util.Map;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;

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
        ErrorCode error(String fmt, Object... args) {
            ErrorCode e = new ErrorCode();
            e.setCode("TEST");
            e.setDetails(String.format(fmt, args));
            return e;
        }

        @Override
        RouterPluginChannel.AsyncPoster posterFor(String routerUuid) {
            TestRouterPluginChannel.FakePoster p = posters.get(routerUuid);
            if (p == null) {
                throw new IllegalStateException("router not reachable");
            }
            return (path, body, logBody, timeout, completion) -> {
                try {
                    completion.success(p.post(path, body, logBody, timeout));
                } catch (IOException e) {
                    completion.fail(error("%s", e.getMessage()));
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

    /** Defines PluginBean anew, as the class loader of one plugin package does. */
    private static final class PluginLoader extends ClassLoader {
        PluginLoader() {
            super(TestRouterPluginServices.class.getClassLoader());
        }

        @Override
        protected Class<?> loadClass(String name, boolean resolve) throws ClassNotFoundException {
            if (!name.equals(PluginBean.class.getName())) {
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

    private static void loaded(Map<String, ClassLoader> plugins) throws Exception {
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
        PluginLoader a = new PluginLoader();
        PluginLoader b = new PluginLoader();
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

    /** Takes every bean of the platform by type, as AnsibleRunner's autowired Map<String, Object> property does. */
    public static class CollectsEveryBean {
        Map<String, Object> arguments;

        public void setArguments(Map<String, Object> arguments) {
            this.arguments = arguments;
        }
    }

    @Test
    public void aPlatformBeanThatCollectsEveryBeanByTypeIsCreatedWithoutTheServices() throws Exception {
        PluginLoader a = new PluginLoader();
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
    public void bothRoutersOfAPairAreTriedAndEachOutcomeIsNamed() {
        Fixture f = new Fixture();
        f.posters.get(ROUTER).replies.put("/plugin/router-probe/echo", "{\"success\":false,\"error\":\"router plugin router-probe is not running on this router\"}");
        AtomicReference<Map<String, String>> ok = new AtomicReference<>();
        AtomicReference<ErrorCode> failed = new AtomicReference<>();
        f.postWithPeer(ROUTER, "echo", "{}", capture(ok, failed));
        assertNotNull(failed.get());
        assertEquals("the peer is tried after the first router failed", 1, f.posters.get(PEER).paths.size());
        assertTrue(failed.get().getDetails().contains("router[uuid:" + ROUTER + "] failed"));
        assertTrue(failed.get().getDetails().contains("router[uuid:" + PEER + "] succeeded"));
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
}
