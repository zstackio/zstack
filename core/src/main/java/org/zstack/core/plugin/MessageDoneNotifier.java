package org.zstack.core.plugin;

import org.springframework.beans.factory.annotation.Autowired;
import org.zstack.core.cloudbus.CloudBus;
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
import java.util.Collections;
import java.util.HashSet;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.TimeUnit;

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
public class MessageDoneNotifier extends FeaturePluginNotifier<MessageDoneHook> implements Component {
    private static final CLogger logger = Utils.getLogger(MessageDoneNotifier.class);
    static final int MAX_PENDING = 10000;
    private static final long MAX_AGE = TimeUnit.HOURS.toMillis(24);

    @Autowired
    private CloudBus bus;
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

    public MessageDoneNotifier() {
        super(MessageDoneHook.class);
    }

    @Override
    List<Class<?>> topics(Hook hook) {
        List<Class<? extends APIMessage>> messages;
        try {
            messages = hook.hook.messages();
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
        return new ArrayList<>(messages);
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
        notifyHooks(p.msg.getClass(), p.msg.getClass().getSimpleName() + "[" + p.msg.getId() + "]",
                hook -> hook.done(p.msg, (APIEvent) evt));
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
