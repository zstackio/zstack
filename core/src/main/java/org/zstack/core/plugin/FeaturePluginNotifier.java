package org.zstack.core.plugin;

import org.springframework.beans.factory.annotation.Autowired;
import org.zstack.core.thread.ChainTask;
import org.zstack.core.thread.SyncTaskChain;
import org.zstack.core.thread.ThreadFacade;
import org.zstack.core.thread.ThreadFacadeImpl;
import org.zstack.utils.Utils;
import org.zstack.utils.logging.CLogger;

import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Consumer;

/** Ordered asynchronous notifications with a separate bounded queue for each load of each plugin bean. */
public abstract class FeaturePluginNotifier<T> implements FeaturePluginRuntimeExtensionPoint {
    private final CLogger logger = Utils.getLogger(getClass());
    static final int MAX_QUEUED_CALLS = 1000;
    static final long HOOK_TIMEOUT_SECONDS = 60;
    private final Class<T> type;

    protected FeaturePluginNotifier(Class<T> type) {
        this.type = type;
    }

    @Autowired
    private ThreadFacade thdf;

    /**
     * A hook of a loaded plugin.
     */
    class Hook {
        final String pluginId;
        final T hook;
        // which load of the hook: a call left running by an earlier load of the plugin holds only its own queue
        final long load;
        // its calls that wait or run
        final AtomicInteger calls = new AtomicInteger();
        // a call was dropped and the count has not fallen below the bound since
        final AtomicBoolean dropping = new AtomicBoolean();

        Hook(String pluginId, T hook, long load) {
            this.pluginId = pluginId;
            this.hook = hook;
            this.load = load;
        }

        String signature() {
            return String.format("%s-%s-%s-%s", type.getSimpleName(), pluginId, hook.getClass().getName(), load);
        }

        @Override
        public String toString() {
            return String.format("%s %s of feature plugin %s", type.getSimpleName(), hook.getClass().getName(), pluginId);
        }
    }

    private final AtomicLong loads = new AtomicLong();
    // plugin id -> its hooks -> their topics; changed only by the loader's thread
    private final Map<String, Map<Hook, List<Class<?>>>> byPlugin = new HashMap<>();
    // topic -> the hooks listing it, rebuilt from byPlugin at each change
    private volatile Map<Class<?>, List<Hook>> byTopic = Collections.emptyMap();

    List<Class<?>> topics(Hook hook) {
        return Collections.singletonList(type);
    }

    synchronized void add(String pluginId, Collection<T> hooks) {
        Map<Hook, List<Class<?>>> listed = new LinkedHashMap<>();
        for (T bean : hooks) {
            Hook hook = new Hook(pluginId, bean, loads.incrementAndGet());
            listed.put(hook, topics(hook));
        }
        if (listed.isEmpty()) {
            return;
        }
        byPlugin.put(pluginId, listed);
        rebuild();
    }

    synchronized void remove(String pluginId) {
        if (byPlugin.remove(pluginId) != null) {
            rebuild();
        }
    }

    private void rebuild() {
        Map<Class<?>, List<Hook>> table = new HashMap<>();
        byPlugin.values().forEach(hooks -> hooks.forEach((hook, topics) -> topics.forEach(m ->
                table.computeIfAbsent(m, k -> new ArrayList<>()).add(hook))));
        byTopic = table;
    }

    Collection<Class<?>> subscribedTopics() {
        return byTopic.keySet();
    }

    List<Hook> hooksFor(Class<?> topic) {
        return byTopic.getOrDefault(topic, Collections.emptyList());
    }

    @Override
    public void featurePluginLoaded(LoadedFeaturePlugin plugin) {
        add(plugin.getId(), plugin.getApplicationContext().getBeansOfType(type).values());
    }

    @Override
    public void featurePluginUnloading(LoadedFeaturePlugin plugin) {
        remove(plugin.getId());
    }

    // package-private: the tests see what is logged as a warning
    void warn(String text) {
        logger.warn(text);
    }

    protected final boolean hasListeners() {
        return !hooksFor(type).isEmpty();
    }

    protected final void notifyHooks(String event, Consumer<T> action) {
        notifyHooks(type, event, action);
    }

    final void notifyHooks(Class<?> topic, String event, Consumer<T> action) {
        notifyHooks(topic, hooksFor(topic), event, action);
    }

    // A transaction can commit after a plugin has been replaced. Only notify the original subscribers.
    final void notifyHooks(Class<?> topic, List<Hook> subscribers, String event, Consumer<T> action) {
        for (Hook hook : subscribers) {
            if (hook.calls.incrementAndGet() > MAX_QUEUED_CALLS) {
                hook.calls.decrementAndGet();
                if (hook.dropping.compareAndSet(false, true)) {
                    warn(String.format("%s calls of %s wait already, it is not told of %s; further calls are"
                            + " dropped until the queue shortens", MAX_QUEUED_CALLS, hook,
                            event));
                }
                continue;
            }
            try {
                thdf.chainSubmit(call(hook, topic, event, action));
            } catch (Throwable t) {
                ended(hook);
                logger.warn(String.format("cannot queue the call of %s for %s", hook, event), t);
            }
        }
    }

    private void ended(Hook hook) {
        if (hook.calls.decrementAndGet() < MAX_QUEUED_CALLS) {
            hook.dropping.set(false);
        }
    }

    private ChainTask call(Hook hook, Class<?> topic, String event, Consumer<T> action) {
        String what = hook + " told of " + event;
        return new ChainTask(null) {
            @Override
            public void run(SyncTaskChain chain) {
                try {
                    // the plugin was unloaded or upgraded while the call waited
                    if (!hooksFor(topic).contains(hook)) {
                        return;
                    }
                    AtomicBoolean done = new AtomicBoolean();
                    ThreadFacadeImpl.TimeoutTaskReceipt watchdog = thdf.submitTimeoutTask(() -> {
                        if (!done.get()) {
                            warn(String.format("%s still runs after %s seconds: later notifications of this hook"
                                    + " wait for it", what, HOOK_TIMEOUT_SECONDS));
                        }
                    }, TimeUnit.SECONDS, HOOK_TIMEOUT_SECONDS);
                    try {
                        action.accept(hook.hook);
                    } catch (Throwable t) {
                        logger.warn(String.format("%s failed", what), t);
                    } finally {
                        done.set(true);
                        if (watchdog != null) {
                            watchdog.cancel();
                        }
                    }
                } finally {
                    ended(hook);
                    chain.next();
                }
            }

            @Override
            public String getSyncSignature() {
                return hook.signature();
            }

            @Override
            public String getName() {
                return what;
            }

            @Override
            protected int getSyncLevel() {
                return 1;
            }
        };
    }

}
