package org.zstack.core.plugin;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.zstack.core.db.DatabaseFacade;
import org.zstack.core.db.EntityEvent;
import org.zstack.core.db.EntityLifeCycleCallback;
import org.zstack.core.db.HardDeleteEntityExtensionPoint;
import org.zstack.core.db.SoftDeleteEntityExtensionPoint;
import org.zstack.header.exception.CloudRuntimeException;
import org.zstack.header.plugin.contract.ResourceChangeHook;
import org.zstack.header.plugin.contract.ResourceChangeHook.Change;
import org.zstack.header.vo.ResourceVO;

import javax.persistence.metamodel.EntityType;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/** Observe platform writes without running plugin code, querying or serializing an entity during flush. */
public class ResourceChangeNotifier extends FeaturePluginNotifier<ResourceChangeHook>
        implements EntityLifeCycleCallback, SoftDeleteEntityExtensionPoint, HardDeleteEntityExtensionPoint {
    private static final List<EntityEvent> EVENTS = Arrays.asList(EntityEvent.POST_PERSIST,
            EntityEvent.POST_UPDATE, EntityEvent.POST_REMOVE);

    @Autowired
    private DatabaseFacade dbf;

    public ResourceChangeNotifier() {
        super(ResourceChangeHook.class);
    }

    @Override
    List<Class<?>> topics(Hook hook) {
        List<String> types = hook.hook.resourceTypes();
        if (types == null || types.isEmpty()) {
            throw new CloudRuntimeException(hook + " lists no resource types");
        }
        Set<String> names = new HashSet<>(types);
        Set<String> missing = new HashSet<>(names);
        List<Class<?>> matched = new ArrayList<>();
        for (EntityType<?> entity : dbf.getEntityManager().getMetamodel().getEntities()) {
            Class<?> type = entity.getJavaType();
            if (type != ResourceVO.class && ResourceVO.class.isAssignableFrom(type)
                    && type.getSimpleName().endsWith("VO") && names.contains(type.getSimpleName())) {
                if (!missing.remove(type.getSimpleName())) {
                    throw new CloudRuntimeException(hook + " lists ambiguous resource " + type.getSimpleName());
                }
                matched.add(type);
            }
        }
        if (!missing.isEmpty()) {
            throw new CloudRuntimeException(hook + " lists unknown platform resources " + missing);
        }
        return matched;
    }

    @Override
    public synchronized void featurePluginLoaded(LoadedFeaturePlugin plugin) {
        Collection<Class<?>> before = subscribedTopics();
        super.featurePluginLoaded(plugin);
        for (Class<?> type : subscribedTopics()) {
            if (!before.contains(type)) {
                EVENTS.forEach(event -> dbf.installEntityLifeCycleCallback(type, event, this));
            }
        }
    }

    @Override
    public synchronized void featurePluginUnloading(LoadedFeaturePlugin plugin) {
        Collection<Class<?>> before = subscribedTopics();
        super.featurePluginUnloading(plugin);
        for (Class<?> type : before) {
            if (hooksFor(type).isEmpty()) {
                EVENTS.forEach(event -> dbf.uninstallEntityLifeCycleCallback(type, event, this));
            }
        }
    }

    @Override
    public void entityLifeCycleEvent(EntityEvent event, Object entity) {
        Pending pending = pending(entity.getClass());
        if (pending != null) {
            pending.add(((ResourceVO) entity).getUuid(), event == EntityEvent.POST_PERSIST ? Change.CREATE
                    : event == EntityEvent.POST_REMOVE ? Change.DELETE : Change.UPDATE);
        }
    }

    @Override
    public void bulkEntityLifeCycleEvent(EntityEvent event, Class<?> type, List<Object[]> ids) {
        Pending pending = pending(type);
        if (pending != null) {
            for (Object[] id : ids) {
                if (id.length == 1 && id[0] instanceof String) {
                    pending.add((String) id[0], event == EntityEvent.POST_REMOVE ? Change.DELETE : Change.UPDATE);
                }
            }
        }
    }

    // DatabaseFacade also handles soft deletions that update a different entity type.
    @Override
    public List<Class> getEntityClassForSoftDeleteEntityExtension() {
        return null;
    }

    @Override
    public List<Class> getEntityClassForHardDeleteEntityExtension() {
        return null;
    }

    @Override
    public void postSoftDelete(Collection ids, Class type) {
        postHardDelete(ids, type);
    }

    @Override
    public void postHardDelete(Collection ids, Class type) {
        Pending pending = pending(type);
        if (pending != null) {
            for (Object id : ids) {
                if (id instanceof String) {
                    pending.add((String) id, Change.DELETE);
                }
            }
        }
    }

    private Pending pending(Class<?> type) {
        List<Hook> subscribers = hooksFor(type);
        if (subscribers.isEmpty() || !TransactionSynchronizationManager.isSynchronizationActive()
                || !TransactionSynchronizationManager.isActualTransactionActive()) {
            return null;
        }
        // The synchronization belongs to this transaction, including across REQUIRES_NEW suspension.
        for (TransactionSynchronization sync : TransactionSynchronizationManager.getSynchronizations()) {
            if (sync instanceof Pending && ((Pending) sync).type == type) {
                return (Pending) sync;
            }
        }
        Pending pending = new Pending(type, subscribers);
        TransactionSynchronizationManager.registerSynchronization(pending);
        return pending;
    }

    private final class Pending implements TransactionSynchronization {
        final Class<?> type;
        final List<Hook> subscribers;
        final Map<String, Change> changes = new LinkedHashMap<>();

        Pending(Class<?> type, List<Hook> subscribers) {
            this.type = type;
            this.subscribers = subscribers;
        }

        void add(String uuid, Change change) {
            if (uuid == null || uuid.isEmpty()) {
                return;
            }
            Change previous = changes.get(uuid);
            if (previous == null && changes.containsKey(uuid) && change != Change.CREATE) {
                return;
            }
            if (previous == Change.CREATE && change == Change.DELETE) {
                // A later JPA remove may repeat the DatabaseFacade delete in this flush.
                changes.put(uuid, null);
            } else if (previous == Change.DELETE && change == Change.CREATE) {
                changes.put(uuid, Change.UPDATE);
            } else if (previous == null || change != Change.UPDATE) {
                changes.put(uuid, change);
            }
        }

        @Override
        public void afterCommit() {
            String name = type.getSimpleName();
            changes.forEach((uuid, change) -> {
                if (change != null) {
                    notifyHooks(type, subscribers, name + " " + change, hook -> hook.changed(name, uuid, change));
                }
            });
        }
    }
}
