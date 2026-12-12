package org.zstack.rest;

import org.zstack.core.errorcode.GlobalErrorCodeI18nService;
import org.zstack.header.errorcode.ErrorCode;
import org.zstack.utils.Utils;
import org.zstack.utils.logging.CLogger;

import java.lang.reflect.Field;
import java.lang.reflect.GenericArrayType;
import java.lang.reflect.Modifier;
import java.lang.reflect.ParameterizedType;
import java.lang.reflect.Type;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.Collections;
import java.util.HashSet;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

/**
 * The errors a reply's inventories keep (a field of type ErrorCode, as a plugin keeps a stored reason) are localized
 * for the caller as the reply's own error is: their message in the caller's locale, their details as they are.
 */
class InventoryErrors {
    private static final CLogger logger = Utils.getLogger(InventoryErrors.class);

    // class -> its fields that hold an error, errors, or an object or a collection of objects that may hold one; a
    // plugin's classes leave it at the plugin's unload (forget)
    static final Map<Class<?>, List<Field>> fieldsOfClass = new ConcurrentHashMap<>();

    private static class Failure extends RuntimeException {
        private final Class<?> inventoryClass;

        private Failure(Class<?> inventoryClass, Throwable cause) {
            super(cause);
            this.inventoryClass = inventoryClass;
        }
    }

    /**
     * Localizes the errors held by the values of a response; a failure leaves the response as it is and is logged.
     */
    static void localize(Map<?, ?> response, GlobalErrorCodeI18nService i18n, String locale) {
        Set<Object> seen = Collections.newSetFromMap(new IdentityHashMap<>());
        for (Object value : response.values()) {
            try {
                localizeValue(value, i18n, locale, seen);
            } catch (Throwable t) {
                Failure f = t instanceof Failure ? (Failure) t : new Failure(value.getClass(), t);
                logger.warn(String.format("cannot localize the errors of %s, they are answered as they are: %s",
                        f.inventoryClass.getName(), f.getCause().getClass().getName()));
                return;
            }
        }
    }

    /**
     * Drops the classes of a class loader, a plugin's at its unload.
     */
    static void forget(ClassLoader loader) {
        fieldsOfClass.keySet().removeIf(c -> c.getClassLoader() == loader);
    }

    private static void localizeValue(Object value, GlobalErrorCodeI18nService i18n, String locale, Set<Object> seen) {
        if (value instanceof Collection) {
            for (Object element : (Collection<?>) value) {
                localizeValue(element, i18n, locale, seen);
            }
            return;
        }

        if (value == null || value instanceof ErrorCode) {
            return;
        }

        try {
            List<Field> fields = fieldsOf(value.getClass());
            if (fields.isEmpty() || !seen.add(value)) {
                return;
            }

            for (Field f : fields) {
                Object v = f.get(value);
                if (v instanceof Object[]) {
                    v = Arrays.asList((Object[]) v);
                }
                if (v instanceof Collection) {
                    for (Object element : (Collection<?>) v) {
                        localizeFieldValue(element, i18n, locale, seen);
                    }
                } else {
                    localizeFieldValue(v, i18n, locale, seen);
                }
            }
        } catch (Failure e) {
            throw e;
        } catch (Throwable t) {
            throw new Failure(value.getClass(), t);
        }
    }

    private static void localizeFieldValue(Object v, GlobalErrorCodeI18nService i18n, String locale, Set<Object> seen) {
        if (v instanceof ErrorCode) {
            i18n.localizeErrorCode((ErrorCode) v, locale);
        } else {
            localizeValue(v, i18n, locale, seen);
        }
    }

    private static List<Field> fieldsOf(Class<?> clz) {
        List<Field> fields = fieldsOfClass.get(clz);
        if (fields == null) {
            fields = new ArrayList<>();
            if (!outside(clz)) {
                for (Field f : declaredFields(clz)) {
                    if (mayHoldError(f.getGenericType(), new HashSet<>())) {
                        f.setAccessible(true);
                        fields.add(f);
                    }
                }
            }
            fieldsOfClass.put(clz, fields);
        }
        return fields;
    }

    // a class of the JDK, a primitive, an enum or an array: never looked into
    private static boolean outside(Class<?> clz) {
        return clz.isPrimitive() || clz.isArray() || clz.isEnum() || clz.getName().startsWith("java.");
    }

    private static List<Field> declaredFields(Class<?> clz) {
        List<Field> fields = new ArrayList<>();
        for (Class<?> c = clz; c != null && !outside(c); c = c.getSuperclass()) {
            for (Field f : c.getDeclaredFields()) {
                if (!Modifier.isStatic(f.getModifiers()) && !f.isSynthetic()) {
                    fields.add(f);
                }
            }
        }
        return fields;
    }

    // judged by the declared types: an error, a collection or an array of what may hold one, or a class with such a
    // field
    private static boolean mayHoldError(Type type, Set<Class<?>> seen) {
        if (type instanceof GenericArrayType) {
            return mayHoldError(((GenericArrayType) type).getGenericComponentType(), seen);
        }
        if (type instanceof ParameterizedType) {
            ParameterizedType p = (ParameterizedType) type;
            Type raw = p.getRawType();
            if (raw instanceof Class && Collection.class.isAssignableFrom((Class<?>) raw)) {
                return mayHoldError(p.getActualTypeArguments()[0], seen);
            }
            return mayHoldError(raw, seen);
        }

        if (!(type instanceof Class)) {
            return false;
        }

        Class<?> clz = (Class<?>) type;
        if (clz.isArray()) {
            return mayHoldError(clz.getComponentType(), seen);
        }
        if (ErrorCode.class.isAssignableFrom(clz)) {
            return true;
        }
        if (outside(clz) || !seen.add(clz)) {
            return false;
        }
        for (Field f : declaredFields(clz)) {
            if (mayHoldError(f.getGenericType(), seen)) {
                return true;
            }
        }
        return false;
    }
}
