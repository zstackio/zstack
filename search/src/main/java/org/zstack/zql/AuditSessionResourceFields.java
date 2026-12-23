package org.zstack.zql;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Audit field projection can select resourceUuid without resourceType.
 * The extra type column stays out of the public row and is used only to
 * decide whether that resourceUuid is a login session id.
 */
public final class AuditSessionResourceFields {
    public static final String RESOURCE_UUID = "resourceUuid";
    public static final String RESOURCE_TYPE = "resourceType";
    public static final String MASK = "*****";

    private AuditSessionResourceFields() {
    }

    public static boolean applies(Class<?> inventoryClass) {
        return inventoryClass != null && "AuditsInventory".equals(inventoryClass.getSimpleName());
    }

    public static boolean isSessionResource(String resourceType) {
        return "SessionVO".equals(resourceType)
                || (resourceType != null && resourceType.endsWith(".SessionVO"));
    }

    public static String maskResourceUuid(String resourceType, String resourceUuid) {
        if (resourceUuid == null || resourceUuid.isEmpty() || !isSessionResource(resourceType)) {
            return resourceUuid;
        }
        return MASK;
    }

    public static List<String> selectFields(Class<?> inventoryClass, List<String> requested) {
        if (!applies(inventoryClass) || requested == null
                || requested.contains(RESOURCE_TYPE) || !requested.contains(RESOURCE_UUID)) {
            return requested;
        }
        List<String> selected = new ArrayList<String>(requested);
        selected.add(RESOURCE_TYPE);
        return selected;
    }

    public static Map<String, Object> toPublicFields(Class<?> inventoryClass, List<String> requested,
                                                     List<String> selected, Object[] row) {
        String resourceType = null;
        Object typeValue = valueAt(selected, row, RESOURCE_TYPE);
        if (typeValue instanceof String) {
            resourceType = (String) typeValue;
        }
        Map<String, Object> pub = new LinkedHashMap<String, Object>();
        if (requested == null) {
            return pub;
        }
        for (String field : requested) {
            Object value = valueAt(selected, row, field);
            if (applies(inventoryClass) && RESOURCE_UUID.equals(field) && value instanceof String) {
                value = maskResourceUuid(resourceType, (String) value);
            }
            pub.put(field, value);
        }
        return pub;
    }

    static Object valueAt(List<String> selected, Object[] row, String field) {
        if (selected == null || row == null) {
            return null;
        }
        int index = selected.indexOf(field);
        if (index < 0 || index >= row.length) {
            return null;
        }
        return row[index];
    }
}
