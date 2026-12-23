package org.zstack.core.config;

import org.zstack.core.encrypt.EncryptGlobalConfig;
import org.zstack.header.identity.AccountConstant;

import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;

/**
 * The other defaults a feature plugin declares for one group of the platform's settings (DeclaredDefault). They are in
 * effect while the stored value of every setting of the group is the platform's default. What is stored never changes.
 */
public class DeclaredValues {
    // what this thread sees of a group while a value is checked that may be held against its other settings: at the
    // load the group's values, which count already, at an update the stored ones, as the update ends the group
    private static final ThreadLocal<Map<GlobalConfig, String>> seen = new ThreadLocal<>();

    private final String pluginId;
    private final Map<GlobalConfig, String> values = new LinkedHashMap<>();

    /**
     * Checks each value as an update of its setting is checked. Throws when a setting takes no other default.
     *
     * @param declared "category.name" -> value
     */
    public DeclaredValues(String pluginId, Map<String, String> declared, GlobalConfigFacade gcf) {
        this.pluginId = pluginId;
        declared.forEach((identity, value) -> {
            GlobalConfig config = gcf.getAllConfig().get(identity);
            String reason = refusal(config, gcf);
            if (reason != null) {
                throw refused(identity, reason, null);
            }
            values.put(config, value);
        });

        seeing(values, () -> values.forEach((config, value) -> {
            try {
                config.validate(value);
            } catch (RuntimeException e) {
                throw refused(config.getIdentity(), e.getMessage(), e);
            }
        }));
        values.replaceAll(GlobalConfig::normalized);
    }

    private static void seeing(Map<GlobalConfig, String> values, Runnable check) {
        Map<GlobalConfig, String> outer = seen.get();
        seen.set(values);
        try {
            check.run();
        } finally {
            if (outer == null) {
                seen.remove();
            } else {
                seen.set(outer);
            }
        }
    }

    /** Checks the value an update gives a setting, against the stored values of the group the setting is in. */
    static void checkUpdate(GlobalConfig config, String newValue) {
        Map<GlobalConfig, String> stored = new LinkedHashMap<>();
        DeclaredValues group = config.getDeclared();
        if (group != null) {
            group.values.keySet().forEach(c -> stored.put(c, c.storedValue()));
        }
        seeing(stored, () -> config.validate(newValue));
    }

    private IllegalArgumentException refused(String identity, String reason, RuntimeException cause) {
        return new IllegalArgumentException(String.format("feature plugin %s cannot give the setting %s another default: %s",
                pluginId, identity, reason), cause);
    }

    // why a setting takes no other default, null when it does
    private static String refusal(GlobalConfig config, GlobalConfigFacade gcf) {
        if (config == null || config.isUndefined()) {
            return "the platform has no such setting";
        }
        if (((GlobalConfigFacadeImpl) gcf).isPluginConfig(config.getIdentity())) {
            return "it belongs to a feature plugin";
        }
        if (AccountConstant.QUOTA_GLOBAL_CONFIG_CATETORY.equals(config.getCategory())) {
            return "each account copies the stored value";
        }
        if (EncryptGlobalConfig.CATEGORY.equals(config.getCategory())) {
            return "it says how stored data is encrypted";
        }
        if (config.isNamedSecret()) {
            return "it holds a secret";
        }
        if (config.changedByOneNode()) {
            return "a change of it is carried out by one management node only";
        }
        return null;
    }

    /** The value a feature plugin gives this setting now, null when the stored one is in effect. */
    static String of(GlobalConfig config) {
        Map<GlobalConfig, String> checked = seen.get();
        if (checked != null && checked.containsKey(config)) {
            return checked.get(config);
        }
        DeclaredValues group = config.getDeclared();
        return group != null && group.isInEffect() ? group.values.get(config) : null;
    }

    public boolean isInEffect() {
        return values.keySet().stream().allMatch(config -> config.isDefault(config.storedValue()));
    }

    public String getPluginId() {
        return pluginId;
    }

    public Map<GlobalConfig, String> getValues() {
        return Collections.unmodifiableMap(values);
    }

    /** The values in effect of all settings of the group a setting is in, empty for a setting in none. */
    static Map<GlobalConfig, String> inEffectWith(GlobalConfig config) {
        DeclaredValues group = config.getDeclared();
        return group == null ? Collections.emptyMap() : inEffect(group.values.keySet());
    }

    private static Map<GlobalConfig, String> inEffect(Collection<GlobalConfig> configs) {
        Map<GlobalConfig, String> ret = new LinkedHashMap<>();
        configs.forEach(config -> ret.put(config, config.value()));
        return ret;
    }

    /** Tells the listeners of each setting whose value in effect is no longer the one given, except those of one setting. */
    static void tellChanges(Map<GlobalConfig, String> before, GlobalConfig told) {
        before.forEach((config, old) -> {
            if (config != told && !Objects.equals(old, config.value())) {
                config.valueInEffectChanged(old);
            }
        });
    }

    /** Puts the group in effect and tells nobody: at the start of the node, before anything reads a setting. */
    public void takeEffect() {
        values.keySet().forEach(config -> config.setDeclared(this));
    }

    /**
     * Puts groups in effect in the place of others, those of the plugin's version before. Listeners hear of the settings
     * whose value in effect is another one then.
     */
    public static void replace(List<DeclaredValues> former, List<DeclaredValues> next) {
        List<GlobalConfig> configs = new ArrayList<>();
        former.forEach(group -> configs.addAll(group.values.keySet()));
        next.forEach(group -> configs.addAll(group.values.keySet()));
        Map<GlobalConfig, String> before = inEffect(configs);

        // the next ones first: no reader sees the platform's value in between
        next.forEach(DeclaredValues::takeEffect);
        former.forEach(group -> group.values.keySet().stream().filter(config -> config.getDeclared() == group)
                .forEach(config -> config.setDeclared(null)));
        tellChanges(before, null);
    }
}
