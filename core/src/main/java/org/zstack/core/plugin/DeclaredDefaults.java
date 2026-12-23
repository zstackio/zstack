package org.zstack.core.plugin;

import org.springframework.beans.factory.annotation.Autowired;
import org.zstack.core.config.DeclaredValues;
import org.zstack.core.config.GlobalConfig;
import org.zstack.core.config.GlobalConfigFacade;
import org.zstack.header.core.external.plugin.FeaturePluginInventory;
import org.zstack.header.plugin.contract.DeclaredDefault;
import org.zstack.utils.Utils;
import org.zstack.utils.logging.CLogger;

import java.io.File;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.stream.Collectors;

/**
 * The other defaults that feature plugins declare for settings of the platform (DeclaredDefault), at most one for a
 * setting. They are in effect from the plugin's start to its unload; when the node starts, from before the components of
 * the platform start, as some read a setting only then.
 */
public class DeclaredDefaults implements FeaturePluginRuntimeExtensionPoint {
    private static final CLogger logger = Utils.getLogger(DeclaredDefaults.class);

    @Autowired
    private GlobalConfigFacade gcf;

    // "category.name" -> the id of the plugin that declares a default for it
    private final Map<String, String> owners = new ConcurrentHashMap<>();
    // plugin id -> its groups in effect
    private final Map<String, List<DeclaredValues>> groups = new ConcurrentHashMap<>();
    // plugin id -> the groups of the version being loaded
    private final Map<String, List<DeclaredValues>> loading = new ConcurrentHashMap<>();

    /**
     * As soon as the settings are read when the node starts: puts the defaults in effect that the plugins declare which
     * this start loads later. A failure is left to that load, it never stops the start.
     */
    public void readInstalled() {
        try {
            FeaturePlugins.records().stream().filter(FeaturePlugins::isLoadable)
                    .forEach(r -> readInstalled(r.getId(), FeaturePlugins.pluginDir(r.getId(), r.getSha256())));
        } catch (Throwable t) {
            logger.warn("the settings that feature plugins give another default have the platform's until the plugins load", t);
        }
    }

    private void readInstalled(String pluginId, File dir) {
        try {
            List<Map<String, String>> declared = FeaturePluginLoader.declaredDefaults(pluginId, dir);
            claim(pluginId, declared);
            List<DeclaredValues> read = declared.stream().filter(values -> !values.containsValue(null))
                    .map(values -> new DeclaredValues(pluginId, values, gcf)).collect(Collectors.toList());
            // nobody has read a setting yet, so there is nobody to tell
            read.forEach(DeclaredValues::takeEffect);
            groups.put(pluginId, read);
        } catch (Throwable t) {
            drop(pluginId);
            logger.warn(String.format("the settings that feature plugin %s gives another default have the platform's until it"
                    + " loads: %s", pluginId, t));
        }
    }

    @Override
    public void featurePluginLoaded(LoadedFeaturePlugin plugin) {
        List<Map<String, String>> declared = plugin.getApplicationContext().getBeansOfType(DeclaredDefault.class)
                .values().stream().map(group -> group.values).collect(Collectors.toList());
        if (!declared.isEmpty()) {
            plugin.requireContractMinor(8, DeclaredDefault.class);
        }
        claim(plugin.getId(), declared);
        loading.put(plugin.getId(), declared.stream().map(values -> new DeclaredValues(plugin.getId(), values, gcf))
                .collect(Collectors.toList()));
    }

    @Override
    public void featurePluginActivated(LoadedFeaturePlugin plugin) {
        replace(plugin.getId(), loading.remove(plugin.getId()));
    }

    @Override
    public void featurePluginUnloading(LoadedFeaturePlugin plugin) {
        // in a switch the values of the version before stay until the next one has started
        if (!FeaturePluginGate.isSwitching(plugin.getId())) {
            drop(plugin.getId());
        }
    }

    // the first plugin that names a setting has it, in the order in which a start of the node loads them
    private void claim(String pluginId, Collection<Map<String, String>> declared) {
        Set<String> settings = new HashSet<>();
        declared.stream().flatMap(values -> values.keySet().stream()).forEach(setting -> {
            String owner = settings.add(setting) ? owners.getOrDefault(setting, pluginId) : null;
            if (!pluginId.equals(owner)) {
                throw new IllegalStateException(String.format("the default of the setting %s that feature plugin %s declares"
                        + " is already declared by feature plugin %s", setting, pluginId, owner == null ? pluginId : owner));
            }
        });
        settings.forEach(setting -> owners.put(setting, pluginId));
    }

    private void replace(String pluginId, List<DeclaredValues> next) {
        Set<String> settings = next.stream().flatMap(group -> group.getValues().keySet().stream())
                .map(GlobalConfig::getIdentity).collect(Collectors.toSet());
        owners.entrySet().removeIf(e -> e.getValue().equals(pluginId) && !settings.contains(e.getKey()));
        List<DeclaredValues> former = groups.put(pluginId, next);
        DeclaredValues.replace(former == null ? Collections.emptyList() : former, next);
    }

    /** Gives the settings back that a plugin has another default for. */
    void drop(String pluginId) {
        loading.remove(pluginId);
        replace(pluginId, Collections.emptyList());
        groups.remove(pluginId);
    }

    /** Drops what the start of the node read of plugins that it does not load after all. */
    void retain(Collection<String> pluginIds) {
        new HashSet<>(owners.values()).stream().filter(id -> !pluginIds.contains(id)).forEach(this::drop);
    }

    /** What a plugin declares, as the list of plugins shows it; null for nothing. */
    List<Map<String, String>> rows(String pluginId) {
        List<Map<String, String>> rows = new ArrayList<>();
        for (DeclaredValues group : groups.getOrDefault(pluginId, Collections.emptyList())) {
            boolean inEffect = group.isInEffect();
            group.getValues().forEach((config, value) -> {
                Map<String, String> row = new LinkedHashMap<>();
                row.put("category", config.getCategory());
                row.put("name", config.getName());
                row.put("value", value);
                // a setting that needs a licence reads itself as the platform's default without it
                row.put("inEffect", String.valueOf(inEffect && Objects.equals(value, config.value())));
                rows.add(row);
            });
        }
        return rows.isEmpty() ? null : rows;
    }
}
