package org.zstack.core.plugin;

import java.util.Collections;
import java.util.List;

/**
 * Lets a platform registry outside the core module add and drop the parts of a feature plugin that is loaded or
 * unloaded at runtime. Platform internal, not part of the plugin SDK.
 */
public interface FeaturePluginRuntimeExtensionPoint {
    /**
     * Throws when the plugin cannot be registered; the loader then undoes what was registered before.
     */
    void featurePluginLoaded(LoadedFeaturePlugin plugin);

    /** All services and components started. May also run for the restored version after a failed switch. */
    default void featurePluginActivated(LoadedFeaturePlugin plugin) {
    }

    /**
     * Must not throw: an unload goes on whatever a registry reports. Called in the reverse order of loading.
     */
    void featurePluginUnloading(LoadedFeaturePlugin plugin);

    /** Registry entries that start new operations. Other extensions remain until in-flight work drains. */
    default List<Class<?>> featurePluginEntryPoints() {
        return Collections.emptyList();
    }

    /** Return platform-owned reasons that prevent uninstalling this plugin. */
    default List<String> featurePluginUninstallRefusals(String pluginId) {
        return Collections.emptyList();
    }

    /**
     * Called at the plugin's unload after the messages its services were handling are drained, before its components
     * stop, in the reverse order of loading; also for a load that fails, at any point and whether or not
     * featurePluginLoaded was called for the plugin: an implementer drops only what the plugin's class loader defined.
     * Must not throw: an unload goes on whatever a registry reports.
     */
    default void featurePluginDrained(LoadedFeaturePlugin plugin) {
    }
}
