package org.zstack.core.db;

/**
 * Created by xing5 on 2016/3/12.
 */
public interface EntityLifeCycleCallback {
    void entityLifeCycleEvent(EntityEvent evt, Object o);

    // A bulk statement has IDs but no managed instances. Existing entity observers remain opt-in.
    default void bulkEntityLifeCycleEvent(EntityEvent event, Class<?> type, java.util.List<Object[]> ids) {
    }
}
