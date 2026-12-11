package org.zstack.core.plugin;

import org.springframework.beans.factory.annotation.Autowired;
import org.zstack.core.cloudbus.CloudBus;
import org.zstack.core.thread.ChainTask;
import org.zstack.core.thread.SyncTaskChain;
import org.zstack.core.thread.ThreadFacade;
import org.zstack.core.thread.ThreadFacadeImpl;
import org.zstack.header.Component;
import org.zstack.header.apimediator.ApiMediatorConstant;
import org.zstack.header.exception.CloudRuntimeException;
import org.zstack.header.message.APIEvent;
import org.zstack.header.message.APIMessage;
import org.zstack.header.message.APISyncCallMessage;
import org.zstack.header.message.AbstractBeforeDeliveryMessageInterceptor;
import org.zstack.header.message.AbstractBeforePublishEventInterceptor;
import org.zstack.header.message.Event;
import org.zstack.header.message.Message;
import org.zstack.header.plugin.contract.MessageDoneHook;
import org.zstack.utils.Utils;
import org.zstack.utils.logging.CLogger;

import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Tells the MessageDoneHook extensions of feature plugins that an API they list is done. The hooks and the messages
 * they list are read when a plugin loads and dropped when it unloads. One delivery interceptor and one publish
 * interceptor are installed at start for all plugins (bus interceptors cannot be removed): the delivery of a listed
 * API message to its service keeps it by its id, the publish of its APIEvent takes it and queues one call per hook
 * listing it. The calls of a hook run one at a time in the order this node published the events, on threads of the
 * platform, so a hook never fails or delays the API; at most MAX_QUEUED_CALLS of them wait or run, a further one is
 * dropped with a warning. The hooks are the beans of a plugin that implement MessageDoneHook, read from the plugin's
 * own context at its load. An API message that a service forwards to another node's service (the tag service does)
 * is told on the node that publishes the event; the forwarding node's entry is dropped by age or by the bound.
 */
public class MessageDoneNotifier implements Component, FeaturePluginRuntimeExtensionPoint {
    private static final CLogger logger = Utils.getLogger(MessageDoneNotifier.class);
    static final int MAX_PENDING = 10000;
    static final int MAX_QUEUED_CALLS = 1000;
    private static final long MAX_AGE = TimeUnit.HOURS.toMillis(24);
    static final long HOOK_TIMEOUT_SECONDS = 60;

    @Autowired
    private CloudBus bus;
    @Autowired
    private ThreadFacade thdf;

    /**
     * A hook of a loaded plugin.
     */
    static class Hook {
        final String pluginId;
        final MessageDoneHook hook;
        // which load of the hook: a call left running by an earlier load of the plugin holds only its own queue
        final long load;
        // its calls that wait or run
        final AtomicInteger calls = new AtomicInteger();
        // a call was dropped and the count has not fallen below the bound since
        final AtomicBoolean dropping = new AtomicBoolean();

        Hook(String pluginId, MessageDoneHook hook, long load) {
            this.pluginId = pluginId;
            this.hook = hook;
            this.load = load;
        }

        String signature() {
            return String.format("message-done-hook-%s-%s-%s", pluginId, hook.getClass().getName(), load);
        }

        @Override
        public String toString() {
            return String.format("MessageDoneHook %s of feature plugin %s", hook.getClass().getName(), pluginId);
        }
    }

    private final AtomicLong loads = new AtomicLong();
    // plugin id -> its hooks -> the messages each lists; changed only by the loader's thread
    private final Map<String, Map<Hook, List<Class<? extends APIMessage>>>> byPlugin = new HashMap<>();
    // message class -> the hooks listing it, rebuilt from byPlugin at each change
    private volatile Map<Class<?>, List<Hook>> byMessage = Collections.emptyMap();
    // message id -> the delivered message, oldest first
    final LinkedHashMap<String, Pending> pending = new LinkedHashMap<>();
    // a pending message was dropped and their number has not fallen below the bound since; guarded by pending
    private boolean pendingFull;
    // the ids the bus gives the API service of this node, whose deliveries are not kept
    private final Set<String> apiServiceIds = new HashSet<>(Collections.singletonList(ApiMediatorConstant.SERVICE_ID));

    static class Pending {
        final APIMessage msg;
        final long time;

        Pending(APIMessage msg, long time) {
            this.msg = msg;
            this.time = time;
        }
    }

    synchronized void add(String pluginId, Collection<MessageDoneHook> hooks) {
        Map<Hook, List<Class<? extends APIMessage>>> listed = new LinkedHashMap<>();
        for (MessageDoneHook h : hooks) {
            Hook hook = new Hook(pluginId, h, loads.incrementAndGet());
            List<Class<? extends APIMessage>> messages;
            try {
                messages = h.messages();
            } catch (Throwable t) {
                throw new CloudRuntimeException(String.format("%s failed to list its messages: %s", hook, t), t);
            }
            if (messages == null) {
                throw new CloudRuntimeException(String.format("%s lists no messages (null)", hook));
            }
            for (Class<? extends APIMessage> c : messages) {
                if (c != null && APISyncCallMessage.class.isAssignableFrom(c)) {
                    throw new CloudRuntimeException(String.format("%s lists %s, an APISyncCallMessage: it is answered"
                            + " by a reply, not an event, and never told", hook, c.getName()));
                }
            }
            listed.put(hook, new ArrayList<>(messages));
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
        byPlugin.values().forEach(hooks -> hooks.forEach((hook, messages) -> messages.forEach(m ->
                table.computeIfAbsent(m, k -> new ArrayList<>()).add(hook))));
        byMessage = table;
    }

    List<Hook> hooksFor(Class<?> msgClass) {
        return byMessage.getOrDefault(msgClass, Collections.emptyList());
    }

    @Override
    public void featurePluginLoaded(LoadedFeaturePlugin plugin) {
        add(plugin.getId(), plugin.getApplicationContext().getBeansOfType(MessageDoneHook.class).values());
    }

    @Override
    public void featurePluginUnloading(LoadedFeaturePlugin plugin) {
        remove(plugin.getId());
    }

    // package-private: the tests see what is logged as a warning
    void warn(String text) {
        logger.warn(text);
    }

    void delivered(Message msg) {
        if (!(msg instanceof APIMessage) || msg instanceof APISyncCallMessage || hooksFor(msg.getClass()).isEmpty()
                || apiServiceIds.contains(msg.getServiceId())) {
            return;
        }
        long now = System.currentTimeMillis();
        synchronized (pending) {
            Iterator<Map.Entry<String, Pending>> it = pending.entrySet().iterator();
            while (it.hasNext()) {
                Map.Entry<String, Pending> e = it.next();
                if (now - e.getValue().time <= MAX_AGE) {
                    break;
                }
                it.remove();
            }
            pending.remove(msg.getId());
            if (pending.size() < MAX_PENDING) {
                pendingFull = false;
            }
            pending.put(msg.getId(), new Pending((APIMessage) msg, now));
            if (pending.size() > MAX_PENDING) {
                it = pending.entrySet().iterator();
                Pending dropped = it.next().getValue();
                it.remove();
                if (!pendingFull) {
                    pendingFull = true;
                    warn(String.format("%s API messages wait for their events, %s[%s] is dropped: its MessageDoneHook"
                            + " extensions are not told; further messages are dropped until the queue shortens",
                            MAX_PENDING, dropped.msg.getClass().getSimpleName(), dropped.msg.getId()));
                }
            }
        }
    }

    void published(Event evt) {
        if (!(evt instanceof APIEvent)) {
            return;
        }
        Pending p;
        synchronized (pending) {
            p = pending.remove(((APIEvent) evt).getApiId());
        }
        if (p == null) {
            return;
        }
        for (Hook hook : hooksFor(p.msg.getClass())) {
            if (hook.calls.incrementAndGet() > MAX_QUEUED_CALLS) {
                hook.calls.decrementAndGet();
                if (hook.dropping.compareAndSet(false, true)) {
                    warn(String.format("%s calls of %s wait already, it is not told of %s[%s]; further calls are"
                            + " dropped until the queue shortens", MAX_QUEUED_CALLS, hook,
                            p.msg.getClass().getSimpleName(), p.msg.getId()));
                }
                continue;
            }
            try {
                thdf.chainSubmit(call(hook, p.msg, (APIEvent) evt));
            } catch (Throwable t) {
                ended(hook);
                logger.warn(String.format("cannot queue the call of %s for %s[%s]", hook,
                        p.msg.getClass().getSimpleName(), p.msg.getId()), t);
            }
        }
    }

    private static void ended(Hook hook) {
        if (hook.calls.decrementAndGet() < MAX_QUEUED_CALLS) {
            hook.dropping.set(false);
        }
    }

    private ChainTask call(Hook hook, APIMessage msg, APIEvent evt) {
        String what = String.format("%s told of %s[%s]", hook, msg.getClass().getSimpleName(), msg.getId());
        return new ChainTask(null) {
            @Override
            public void run(SyncTaskChain chain) {
                try {
                    // the plugin was unloaded or upgraded while the call waited
                    if (!hooksFor(msg.getClass()).contains(hook)) {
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
                        hook.hook.done(msg, evt);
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

    @Override
    public boolean start() {
        apiServiceIds.add(bus.makeLocalServiceId(ApiMediatorConstant.SERVICE_ID));
        bus.installBeforeDeliveryMessageInterceptor(new AbstractBeforeDeliveryMessageInterceptor() {
            @Override
            public void beforeDeliveryMessage(Message msg) {
                try {
                    delivered(msg);
                } catch (Throwable t) {
                    logger.warn(String.format("failed to keep %s for the MessageDoneHook extensions", msg.getId()), t);
                }
            }
        });
        bus.installBeforePublishEventInterceptor(new AbstractBeforePublishEventInterceptor() {
            @Override
            public void beforePublishEvent(Event evt) {
                try {
                    published(evt);
                } catch (Throwable t) {
                    logger.warn(String.format("failed to tell the MessageDoneHook extensions of %s", evt.getId()), t);
                }
            }
        });
        return true;
    }

    @Override
    public boolean stop() {
        return true;
    }
}
