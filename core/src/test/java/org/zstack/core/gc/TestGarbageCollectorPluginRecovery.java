package org.zstack.core.gc;

import org.junit.Test;
import org.zstack.core.cloudbus.ResourceDestinationMaker;
import org.zstack.core.plugin.FeaturePluginLoader;

import java.lang.reflect.Constructor;
import java.lang.reflect.Field;
import java.lang.reflect.Proxy;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.junit.Assert.*;

public class TestGarbageCollectorPluginRecovery {
    public static class TestPluginGC extends EventBasedGarbageCollector {
        @Override
        protected void setup() {
        }

        @Override
        protected void triggerNow(GCCompletion completion) {
        }
    }
    private static void set(Object target, String name, Object value) throws Exception {
        Field field = field(target.getClass(), name);
        field.setAccessible(true);
        field.set(target, value);
    }

    private static Object get(Object target, String name) throws Exception {
        Field field = field(target.getClass(), name);
        field.setAccessible(true);
        return field.get(target);
    }

    private static Field field(Class<?> type, String name) throws NoSuchFieldException {
        for (Class<?> current = type; current != null; current = current.getSuperclass()) {
            try {
                return current.getDeclaredField(name);
            } catch (NoSuchFieldException ignored) {
                // inspect the parent
            }
        }
        throw new NoSuchFieldException(name);
    }

    @Test
    public void aMissingRunnerDoesNotBlockRecoveryOfTheNextOrphan() throws Exception {
        List<String> attempted = new ArrayList<>();
        GarbageCollectorManagerImpl manager = new GarbageCollectorManagerImpl() {
            @Override
            GarbageCollector loadGCJob(GarbageCollectorVO vo) {
                attempted.add(vo.getRunnerClass());
                if (vo.getRunnerClass().startsWith("missing.")) {
                    throw new IllegalStateException("class was unloaded");
                }
                return null;
            }
        };
        set(manager, "destinationMaker", Proxy.newProxyInstance(getClass().getClassLoader(),
                new Class<?>[]{ResourceDestinationMaker.class}, (proxy, method, args) ->
                        method.getName().equals("isManagedByUs")));
        GarbageCollectorVO missing = new GarbageCollectorVO();
        missing.setUuid("missing-job");
        missing.setRunnerClass("missing.PluginGC");
        GarbageCollectorVO available = new GarbageCollectorVO();
        available.setUuid("available-job");
        available.setRunnerClass("platform.PlatformGC");

        assertEquals(1, manager.loadOrphanJobs(Arrays.asList(missing, available)));
        assertEquals(Arrays.asList("missing.PluginGC", "platform.PlatformGC"), attempted);
    }

    @SuppressWarnings("unchecked")
    @Test
    public void onlyLoadedDeclaredClassesResolveAndUnloadedPluginsStopResolving() throws Exception {
        FeaturePluginLoader loader = new FeaturePluginLoader();
        Map<String, Object> loaded = (Map<String, Object>) get(loader, "loaded");
        Class<?> pluginType = Class.forName(FeaturePluginLoader.class.getName() + "$Plugin");
        Constructor<?> constructor = pluginType.getDeclaredConstructor();
        constructor.setAccessible(true);
        Object plugin = constructor.newInstance();
        Class<?> gcClass = TestPluginGC.class;
        set(plugin, "id", "probe");
        set(plugin, "classLoader", gcClass.getClassLoader());
        ((Set<String>) get(plugin, "gcClasses")).add(gcClass.getName());
        ((List<Class<?>>) get(plugin, "classes")).add(gcClass);
        loaded.put("probe", plugin);

        assertSame(gcClass, loader.garbageCollectorClass(gcClass.getName()));
        assertNull(loader.garbageCollectorClass("unlisted.PluginGC"));
        loaded.remove("probe");
        assertNull(loader.garbageCollectorClass(gcClass.getName()));
    }
}
