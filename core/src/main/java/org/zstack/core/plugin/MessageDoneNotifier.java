package org.zstack.core.plugin;

import org.springframework.beans.factory.annotation.Autowired;
import org.zstack.core.cloudbus.CloudBus;
import org.zstack.core.componentloader.PluginRegistry;
import org.zstack.core.thread.Task;
import org.zstack.core.thread.ThreadFacade;
import org.zstack.header.Component;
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
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Executor;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.function.Supplier;

/**
 * Tells the MessageDoneHook extensions of feature plugins that an API they list is done. One delivery interceptor and
 * one publish interceptor are installed at start for all plugins (bus interceptors cannot be removed): the delivery
 * of a listed API message keeps it by its id, the publish of its APIEvent takes it and calls the hooks listed at that
 * moment on threads of the platform, so a hook never fails or delays the API.
 */
public class MessageDoneNotifier implements Component {
    private static final CLogger logger = Utils.getLogger(MessageDoneNotifier.class);
    static final int MAX_PENDING = 10000;
    private static final long MAX_AGE = TimeUnit.HOURS.toMillis(24);
    private static final long HOOK_TIMEOUT_SECONDS = 60;

    @Autowired
    private CloudBus bus;
    @Autowired
    private PluginRegistry pluginRgty;
    @Autowired
    private ThreadFacade thdf;

    private final Supplier<List<MessageDoneHook>> hooks;
    private final Executor executor;
    // message id -> the delivered message, oldest first
    final LinkedHashMap<String, Pending> pending = new LinkedHashMap<>();

    static class Pending {
        final APIMessage msg;
        final long time;

        Pending(APIMessage msg, long time) {
            this.msg = msg;
            this.time = time;
        }
    }

    public MessageDoneNotifier() {
        hooks = () -> pluginRgty.getExtensionList(MessageDoneHook.class);
        executor = this::submit;
    }

    MessageDoneNotifier(Supplier<List<MessageDoneHook>> hooks, Executor executor) {
        this.hooks = hooks;
        this.executor = executor;
    }

    /**
     * One hook called for one API.
     */
    private static class HookCall implements Runnable {
        final MessageDoneHook hook;
        final APIMessage msg;
        final APIEvent evt;

        HookCall(MessageDoneHook hook, APIMessage msg, APIEvent evt) {
            this.hook = hook;
            this.msg = msg;
            this.evt = evt;
        }

        @Override
        public void run() {
            try {
                hook.done(msg, evt);
            } catch (Throwable t) {
                logger.warn(String.format("%s failed", this), t);
            }
        }

        @Override
        public String toString() {
            return String.format("MessageDoneHook %s of feature plugin %s told of %s[%s]", hook.getClass().getName(),
                    FeaturePlugins.pluginIdOf(hook.getClass()), msg.getClass().getSimpleName(), msg.getId());
        }
    }

    private void submit(Runnable hookCall) {
        Future<Void> f = thdf.submit(new Task<Void>() {
            @Override
            public Void call() {
                hookCall.run();
                return null;
            }

            @Override
            public String getName() {
                return "message-done-hook";
            }
        });
        thdf.submitTimeoutTask(() -> {
            if (!f.isDone()) {
                logger.warn(String.format("%s still runs after %s seconds, it is interrupted", hookCall,
                        HOOK_TIMEOUT_SECONDS));
                f.cancel(true);
            }
        }, TimeUnit.SECONDS, HOOK_TIMEOUT_SECONDS);
    }

    List<MessageDoneHook> hooksFor(Class<?> msgClass) {
        List<MessageDoneHook> ret = new ArrayList<>();
        for (MessageDoneHook hook : hooks.get()) {
            List<Class<? extends APIMessage>> listed;
            try {
                listed = hook.messages();
            } catch (Throwable t) {
                logger.warn(String.format("MessageDoneHook %s of feature plugin %s failed to list its messages",
                        hook.getClass().getName(), FeaturePlugins.pluginIdOf(hook.getClass())), t);
                continue;
            }
            if (listed != null && listed.contains(msgClass)) {
                ret.add(hook);
            }
        }
        return ret;
    }

    void delivered(Message msg) {
        if (!(msg instanceof APIMessage) || msg instanceof APISyncCallMessage || hooksFor(msg.getClass()).isEmpty()) {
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
            pending.put(msg.getId(), new Pending((APIMessage) msg, now));
            if (pending.size() > MAX_PENDING) {
                it = pending.entrySet().iterator();
                Pending dropped = it.next().getValue();
                it.remove();
                logger.warn(String.format("%s API messages wait for their events, %s[%s] is dropped: its"
                        + " MessageDoneHook extensions are not told", MAX_PENDING,
                        dropped.msg.getClass().getSimpleName(), dropped.msg.getId()));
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
        for (MessageDoneHook hook : hooksFor(p.msg.getClass())) {
            try {
                executor.execute(new HookCall(hook, p.msg, (APIEvent) evt));
            } catch (Throwable t) {
                logger.warn(String.format("cannot tell MessageDoneHook %s of %s[%s]", hook.getClass().getName(),
                        p.msg.getClass().getSimpleName(), p.msg.getId()), t);
            }
        }
    }

    @Override
    public boolean start() {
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
