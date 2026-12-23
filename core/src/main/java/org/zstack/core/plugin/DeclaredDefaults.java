package org.zstack.core.plugin;

import org.zstack.header.plugin.contract.DeclaredDefault;

import java.util.HashMap;
import java.util.Map;

/** The defaults that feature plugins declare for settings of the platform: at most one for a setting. */
public class DeclaredDefaults implements FeaturePluginRuntimeExtensionPoint {
    // "category.name" -> the plugin that declares a default for it
    private final Map<String, LoadedFeaturePlugin> owners = new HashMap<>();

    @Override
    public synchronized void featurePluginLoaded(LoadedFeaturePlugin plugin) {
        Map<String, DeclaredDefault> groups = plugin.getApplicationContext().getBeansOfType(DeclaredDefault.class);
        if (groups.isEmpty()) {
            return;
        }
        plugin.requireContractMinor(8, DeclaredDefault.class);
        Map<String, LoadedFeaturePlugin> next = new HashMap<>(owners);
        groups.values().forEach(group -> group.values.keySet().forEach(setting -> {
            LoadedFeaturePlugin other = next.putIfAbsent(setting, plugin);
            if (other != null) {
                throw new IllegalStateException(String.format("the default of the setting %s that feature plugin %s declares"
                        + " is already declared by feature plugin %s", setting, plugin.getId(), other.getId()));
            }
        }));
        owners.putAll(next);
    }

    @Override
    public synchronized void featurePluginUnloading(LoadedFeaturePlugin plugin) {
        owners.values().removeIf(owner -> owner == plugin);
    }
}
