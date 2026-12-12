package org.zstack.core.plugin;

import org.junit.Test;
import org.zstack.core.cloudbus.CloudBus;
import org.zstack.core.thread.SyncTaskStatistic;
import org.zstack.core.thread.ThreadFacadeImpl;
import org.zstack.header.Component;
import org.zstack.header.Service;
import org.zstack.header.message.Message;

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
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.Assert.assertEquals;

/**
 * FeaturePluginLoader.deactivate as an unload runs it: the unloading steps, the services unregistered, the drain of
 * the messages they handle, the drained steps, the components stopped. The loader is built without Spring; its bus
 * and thread facade record what is asked of them.
 */
public class TestFeaturePluginUnloadOrder {
    private final List<String> events = new CopyOnWriteArrayList<>();

    // a thread facade without queues: the drain reads no statistic, stopping cancels no task
    static class QuietThreadFacade extends ThreadFacadeImpl {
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

    private static void set(Object o, String field, Object value) throws Exception {
        Field f = o.getClass().getDeclaredField(field);
        f.setAccessible(true);
        f.set(o, value);
    }

    @SuppressWarnings("unchecked")
    private void unload(boolean secondStepThrows) throws Exception {
        FeaturePluginLoader loader = new FeaturePluginLoader();
        set(loader, "bus", Proxy.newProxyInstance(getClass().getClassLoader(), new Class[]{CloudBus.class},
                (proxy, method, args) -> {
                    if (method.getName().equals("unregisterService")) {
                        events.add("service unregistered");
                    }
                    return null;
                }));
        set(loader, "thdf", new QuietThreadFacade());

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
        ((List<Object>) get(p, "runtimeExtensions")).addAll(Arrays.asList(new Step("first", handling, false),
                new Step("second", handling, secondStepThrows)));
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
}
