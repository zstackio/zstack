package org.zstack.query;

import org.zstack.header.core.StaticInit;
import org.zstack.header.query.APIQueryMessage;
import org.zstack.header.query.AutoQuery;
import org.zstack.utils.BeanUtils;

import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

public class QueryHelper {
    // read by the permission check of ZQL queries; QueryFacadeImpl adds and removes the query APIs of feature plugins
    public static Map<Class, Class> inventoryQueryMessageMap = new ConcurrentHashMap<>();

    @StaticInit
    static void staticInit() {
        BeanUtils.reflections.getSubTypesOf(APIQueryMessage.class).forEach(msgClass -> {
            AutoQuery at = msgClass.getAnnotation(AutoQuery.class);
            if (at == null) {
                return;
            }

            inventoryQueryMessageMap.put(at.inventoryClass(), msgClass);
        });
    }
}
