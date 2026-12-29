package featureplugin;

import org.junit.rules.ExternalResource;

import java.lang.reflect.Field;
import java.lang.reflect.Modifier;
import java.util.ArrayList;
import java.util.Collection;
import java.util.IdentityHashMap;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * Puts the static fields of platform classes back after a test that changes them, also when it fails: a merge request
 * runs these tests in the JVM of a started platform. The static collections and maps get their content back as well.
 */
public class KeptStatics extends ExternalResource {
    private final Class<?>[] classes;
    private final Map<Field, Object> values = new LinkedHashMap<>();
    private final Map<Object, Object> contents = new IdentityHashMap<>();

    public KeptStatics(Class<?>... classes) {
        this.classes = classes;
    }

    @Override
    protected void before() throws Exception {
        for (Class<?> c : classes) {
            for (Field f : c.getDeclaredFields()) {
                if (!Modifier.isStatic(f.getModifiers())) {
                    continue;
                }
                f.setAccessible(true);
                Object value = f.get(null);
                if (!Modifier.isFinal(f.getModifiers())) {
                    values.put(f, value);
                }
                if (value instanceof Collection) {
                    contents.put(value, new ArrayList<>((Collection<?>) value));
                } else if (value instanceof Map) {
                    contents.put(value, new LinkedHashMap<>((Map<?, ?>) value));
                }
            }
        }
    }

    /** Empties a collection of these classes for the time of the test. */
    public void clear(String field) throws Exception {
        for (Class<?> c : classes) {
            for (Field f : c.getDeclaredFields()) {
                if (f.getName().equals(field)) {
                    f.setAccessible(true);
                    ((Collection<?>) f.get(null)).clear();
                    return;
                }
            }
        }
        throw new NoSuchFieldException(field);
    }

    @Override
    @SuppressWarnings("unchecked")
    protected void after() {
        values.forEach((field, value) -> {
            try {
                field.set(null, value);
            } catch (IllegalAccessException e) {
                throw new IllegalStateException(e);
            }
        });
        contents.forEach((value, kept) -> {
            if (value instanceof Map && !value.equals(kept)) {
                ((Map<Object, Object>) value).keySet().retainAll(((Map<Object, Object>) kept).keySet());
                ((Map<Object, Object>) value).putAll((Map<Object, Object>) kept);
            } else if (value instanceof Collection && !new ArrayList<>((Collection<?>) value).equals(kept)) {
                ((Collection<Object>) value).clear();
                ((Collection<Object>) value).addAll((Collection<Object>) kept);
            }
        });
    }
}
