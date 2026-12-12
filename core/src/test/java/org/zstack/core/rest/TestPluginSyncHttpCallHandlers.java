package org.zstack.core.rest;

import org.junit.Test;
import org.springframework.http.HttpEntity;
import org.zstack.core.plugin.LoadedFeaturePlugin;
import org.zstack.header.exception.CloudRuntimeException;
import org.zstack.header.rest.SyncHttpCallHandler;
import org.zstack.header.rest.SyncHttpResponse;
import org.zstack.header.rest.SyncHttpStatusBodyCallHandler;

import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;

import static org.junit.Assert.*;

/**
 * The synchronous HTTP call handlers of a plugin, defined by the plugin's class loader, leave RESTFacadeImpl when the
 * plugin is unloaded; the platform's stay.
 */
public class TestPluginSyncHttpCallHandlers {
    private static final String PLUGIN_PATH = "/plugin/probe-msg-add/report";
    private static final String PLATFORM_PATH = "/platform/report";

    public static class Answer implements SyncHttpCallHandler<LinkedHashMap> {
        @Override
        public String handleSyncHttpCall(LinkedHashMap cmd) {
            return "answer of " + getClass().getClassLoader().hashCode();
        }
    }

    public static class StatusAnswer implements SyncHttpStatusBodyCallHandler<LinkedHashMap> {
        @Override
        public SyncHttpResponse handleSyncHttpCall(LinkedHashMap cmd) {
            return new SyncHttpResponse(200, "status answer");
        }
    }

    // a class loader of a plugin: it defines its own copy of the handler classes, as a plugin's jar does
    static class PluginLoader extends ClassLoader {
        PluginLoader() {
            super(TestPluginSyncHttpCallHandlers.class.getClassLoader());
        }

        Object newInstanceOf(Class<?> clz) throws Exception {
            try (InputStream in = getParent().getResourceAsStream(clz.getName().replace('.', '/') + ".class")) {
                ByteArrayOutputStream out = new ByteArrayOutputStream();
                byte[] buf = new byte[4096];
                for (int n; (n = in.read(buf)) > 0; ) {
                    out.write(buf, 0, n);
                }
                byte[] bytes = out.toByteArray();
                Class<?> defined = defineClass(clz.getName(), bytes, 0, bytes.length);
                assertSame(this, defined.getClassLoader());
                return defined.getDeclaredConstructor().newInstance();
            }
        }
    }

    private static LoadedFeaturePlugin plugin(String id, ClassLoader cl) {
        return new LoadedFeaturePlugin(id, cl, Collections.emptyList(), Collections.emptyMap(),
                Collections.emptyList(), null);
    }

    @SuppressWarnings("unchecked")
    private static void register(RESTFacadeImpl facade, String path, Object handler) {
        facade.registerSyncHttpCallHandler(path, LinkedHashMap.class, (SyncHttpCallHandler<LinkedHashMap>) handler);
    }

    // what the handler registered for the path answers, null when none is
    private static String answer(RESTFacadeImpl facade, String path) throws Exception {
        Field f = RESTFacadeImpl.class.getDeclaredField("httpCallhandlers");
        f.setAccessible(true);
        Object wrapper = ((Map<?, ?>) f.get(facade)).get(path);
        if (wrapper == null) {
            return null;
        }
        Method handle = wrapper.getClass().getMethod("handle", HttpEntity.class);
        handle.setAccessible(true);
        return (String) handle.invoke(wrapper, new HttpEntity<>("{}"));
    }

    // an unload as the loader runs it: the unloading step, the drain of the plugin's operations, the drained step
    private static void unload(RESTFacadeImpl facade, LoadedFeaturePlugin plugin) {
        facade.featurePluginUnloading(plugin);
        facade.featurePluginDrained(plugin);
    }

    @Test
    public void aPluginsHandlerServesWhileThePluginDrains() throws Exception {
        RESTFacadeImpl facade = new RESTFacadeImpl();
        PluginLoader cl = new PluginLoader();
        register(facade, PLUGIN_PATH, cl.newInstanceOf(Answer.class));
        LoadedFeaturePlugin probe = plugin("probe-msg-add", cl);

        // the unload began: an operation still draining gets its agent's report
        facade.featurePluginUnloading(probe);
        assertEquals("answer of " + cl.hashCode(), answer(facade, PLUGIN_PATH));

        // drained: the path is free, a call gets the 404
        facade.featurePluginDrained(probe);
        assertNull(answer(facade, PLUGIN_PATH));
    }

    @Test
    public void aPluginsHandlerGoesAtUnload() throws Exception {
        RESTFacadeImpl facade = new RESTFacadeImpl();
        PluginLoader cl = new PluginLoader();
        register(facade, PLUGIN_PATH, cl.newInstanceOf(Answer.class));
        assertEquals("answer of " + cl.hashCode(), answer(facade, PLUGIN_PATH));

        unload(facade, plugin("probe-msg-add", cl));

        assertNull(answer(facade, PLUGIN_PATH));
    }

    @Test
    public void aReloadedPluginRegistersItsPathAgain() throws Exception {
        RESTFacadeImpl facade = new RESTFacadeImpl();
        PluginLoader v1 = new PluginLoader();
        register(facade, PLUGIN_PATH, v1.newInstanceOf(Answer.class));
        unload(facade, plugin("probe-msg-add", v1));

        // the upgrade without a restart: version 2 loads in a loader of its own and takes the path
        PluginLoader v2 = new PluginLoader();
        register(facade, PLUGIN_PATH, v2.newInstanceOf(Answer.class));
        assertEquals("answer of " + v2.hashCode(), answer(facade, PLUGIN_PATH));
    }

    @Test
    public void aPlatformHandlerStaysAtAPluginsUnload() throws Exception {
        RESTFacadeImpl facade = new RESTFacadeImpl();
        register(facade, PLATFORM_PATH, new Answer());
        PluginLoader cl = new PluginLoader();
        register(facade, PLUGIN_PATH, cl.newInstanceOf(Answer.class));
        // another plugin's handler stays too
        PluginLoader other = new PluginLoader();
        register(facade, "/plugin/other/report", other.newInstanceOf(Answer.class));

        unload(facade, plugin("probe-msg-add", cl));

        assertEquals("answer of " + getClass().getClassLoader().hashCode(), answer(facade, PLATFORM_PATH));
        assertEquals("answer of " + other.hashCode(), answer(facade, "/plugin/other/report"));
    }

    @Test
    public void aPluginCannotTakeAPlatformPath() throws Exception {
        RESTFacadeImpl facade = new RESTFacadeImpl();
        register(facade, PLATFORM_PATH, new Answer());
        PluginLoader cl = new PluginLoader();

        try {
            register(facade, PLATFORM_PATH, cl.newInstanceOf(Answer.class));
            fail("a plugin took a platform path");
        } catch (CloudRuntimeException e) {
            assertTrue(e.getMessage(), e.getMessage().contains("duplicate SyncHttpCallHandler"));
        }
        assertEquals("answer of " + getClass().getClassLoader().hashCode(), answer(facade, PLATFORM_PATH));
    }

    @Test
    @SuppressWarnings("unchecked")
    public void aPluginsStatusBodyHandlerGoesAtUnload() throws Exception {
        RESTFacadeImpl facade = new RESTFacadeImpl();
        PluginLoader cl = new PluginLoader();
        facade.registerSyncHttpStatusBodyCallHandler(PLUGIN_PATH, LinkedHashMap.class,
                (SyncHttpStatusBodyCallHandler<LinkedHashMap>) cl.newInstanceOf(StatusAnswer.class));
        assertEquals("status answer", answer(facade, PLUGIN_PATH));

        unload(facade, plugin("probe-msg-add", cl));

        assertNull(answer(facade, PLUGIN_PATH));
        facade.registerSyncHttpStatusBodyCallHandler(PLUGIN_PATH, LinkedHashMap.class,
                (SyncHttpStatusBodyCallHandler<LinkedHashMap>) new PluginLoader().newInstanceOf(StatusAnswer.class));
        assertEquals("status answer", answer(facade, PLUGIN_PATH));
    }
}
