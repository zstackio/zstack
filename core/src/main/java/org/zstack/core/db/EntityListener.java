package org.zstack.core.db;

import org.apache.commons.lang.SerializationUtils;
import org.zstack.core.CoreGlobalProperty;
import org.zstack.core.Platform;
import org.zstack.header.vo.ResourceVO;
import org.zstack.header.vo.ShadowEntity;
import org.zstack.utils.Utils;
import org.zstack.utils.logging.CLogger;

import javax.persistence.*;
import java.io.Serializable;

/**
 * Created by xing5 on 2016/3/12.
 */
public class EntityListener {
    private static CLogger logger = Utils.getLogger(EntityListener.class);

    private static DatabaseFacadeImpl dbf;

    public static synchronized DatabaseFacadeImpl getDataBaseFacade() {
        if (dbf == null) {
            dbf = Platform.getComponentLoader().getComponent(DatabaseFacadeImpl.class);
        }

        return dbf;
    }


    // The platform bulk strategy already selected these IDs. Never query during a write or
    // let a notification failure roll back the original statement.
    public static void afterBulkWrite(EntityEvent event, Class<?> type, java.util.List<Object[]> ids) {
        if (type != null && ResourceVO.class.isAssignableFrom(type) && !ids.isEmpty()) {
            try {
                getDataBaseFacade().bulkEntityEvent(event, type, ids);
            } catch (RuntimeException ex) {
                logger.warn("Failed to notify bulk change of " + type.getName(), ex);
            }
        }
    }

    @PrePersist
    void onPrePersist(Object o) {
        getDataBaseFacade().entityEvent(EntityEvent.PRE_PERSIST, o);
    }

    @PostPersist
    void onPostPersist(Object o) {
        getDataBaseFacade().entityEvent(EntityEvent.POST_PERSIST, o);
    }

    @PostLoad
    void onPostLoad(Object o) {
        getDataBaseFacade().entityEvent(EntityEvent.POST_LOAD, o);

        if (CoreGlobalProperty.SHADOW_ENTITY_ON) {
            if (o instanceof ShadowEntity) {
                ShadowEntity s = (ShadowEntity) o;
                s.setShadow(SerializationUtils.clone((Serializable) o));
            }
        }
    }

    @PreUpdate
    void onPreUpdate(Object o) {
        getDataBaseFacade().entityEvent(EntityEvent.PRE_UPDATE, o);
    }

    @PostUpdate
    void onPostUpdate(Object o) {
        getDataBaseFacade().entityEvent(EntityEvent.POST_UPDATE, o);
    }

    @PreRemove
    void onPreRemove(Object o) {
        getDataBaseFacade().entityEvent(EntityEvent.PRE_REMOVE, o);
    }

    @PostRemove
    void onPostRemove(Object o) {
        getDataBaseFacade().entityEvent(EntityEvent.POST_REMOVE, o);
    }
}
