package org.zstack.core.plugin;

import org.springframework.beans.factory.annotation.Autowired;
import org.zstack.core.config.GlobalConfig;
import org.zstack.core.config.GlobalConfigFacade;
import org.zstack.header.plugin.contract.DeclaredDefault;
import org.zstack.header.plugin.contract.DeclaredDefault.ByteThresholds;
import org.zstack.header.plugin.contract.DeclaredDefault.KvmAgentMemory;

import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/** The platform reads a typed snapshot, never plugin code, on the request path. */
public class DeclaredDefaults implements FeaturePluginRuntimeExtensionPoint {
    private static final String KVM_MEMORY = "kvmAgentMemory";

    /** Only the owning platform module can choose which settings protect the pair. */
    public static final class Point {
        private final String name;
        private final String alarm;
        private final String hard;

        public Point(String name, String alarm, String hard) {
            for (String key : new String[]{name, alarm, hard}) {
                if (key == null || key.isEmpty() || !key.equals(key.trim())) {
                    throw new IllegalArgumentException("missing or malformed threshold point or setting");
                }
            }
            if (alarm.equals(hard)) {
                throw new IllegalArgumentException("alarm and hard limit must use different settings");
            }
            this.name = name;
            this.alarm = alarm;
            this.hard = hard;
        }
    }

    private Map<String, Point> points = Collections.emptyMap();

    @Autowired(required = false)
    void setPoints(List<Point> declared) {
        Map<String, Point> byName = new HashMap<>();
        for (Point point : declared) {
            if (byName.put(point.name, point) != null) {
                throw new IllegalArgumentException("duplicate platform threshold: " + point.name);
            }
        }
        points = Collections.unmodifiableMap(byName);
    }

    private static final class Entry {
        final LoadedFeaturePlugin owner;
        final ByteThresholds value;
        final KvmAgentMemory legacy;

        Entry(LoadedFeaturePlugin owner, String name, DeclaredDefault bean) {
            this.owner = owner;
            if (bean instanceof KvmAgentMemory) {
                legacy = (KvmAgentMemory) bean;
                value = new ByteThresholds(legacy.alarmBytes, legacy.hardLimitBytes, legacy.warnBeforeHardLimit);
            } else {
                value = (ByteThresholds) bean;
                legacy = KVM_MEMORY.equals(name)
                        ? new KvmAgentMemory(value.alarmBytes, value.hardLimitBytes, value.warnBeforeHardLimit) : null;
            }
        }
    }

    private volatile Map<String, Entry> entries = Collections.emptyMap();

    @Override
    public synchronized void featurePluginLoaded(LoadedFeaturePlugin plugin) {
        Map<String, DeclaredDefault> values = plugin.getApplicationContext().getBeansOfType(DeclaredDefault.class);
        if (values.isEmpty()) {
            return;
        }
        Map<String, Entry> next = new HashMap<>(entries);
        values.forEach((id, value) -> {
            // The original 1.4 contract used the type alone, irrespective of the plugin's bean id.
            String name = value instanceof KvmAgentMemory ? KVM_MEMORY : id;
            if (!points.containsKey(name)) {
                throw new IllegalArgumentException("unknown platform threshold: " + name);
            }
            Entry other = next.putIfAbsent(name, new Entry(plugin, name, value));
            if (other != null) {
                throw new IllegalStateException("default " + name + " already provided by " + other.owner.getId());
            }
        });
        entries = Collections.unmodifiableMap(next);
    }

    @Override
    public synchronized void featurePluginUnloading(LoadedFeaturePlugin plugin) {
        Map<String, Entry> next = new HashMap<>(entries);
        if (next.values().removeIf(entry -> entry.owner == plugin)) {
            entries = Collections.unmodifiableMap(next);
        }
    }

    @Autowired
    GlobalConfigFacade configs;

    // Apply both defaults or neither. The next read observes an administrator edit or a reset.
    private Entry effective(String name) {
        Entry entry = entries.get(name);
        if (entry == null) {
            return null;
        }
        Point point = points.get(name);
        Map<String, GlobalConfig> current = configs.getAllConfig();
        return unchanged(current.get(point.alarm)) && unchanged(current.get(point.hard)) ? entry : null;
    }

    public ByteThresholds thresholds(String name) {
        Entry entry = effective(name);
        return entry == null ? null : entry.value;
    }

    public KvmAgentMemory kvmAgentMemory() {
        Entry entry = effective(KVM_MEMORY);
        return entry == null ? null : entry.legacy;
    }

    private static boolean unchanged(GlobalConfig config) {
        return config != null && config.getDefaultValue() != null && config.getDefaultValue().equals(config.value());
    }
}
