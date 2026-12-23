package org.zstack.header.plugin.contract;

import org.zstack.header.plugin.sdk.PluginSdk;

import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.regex.Pattern;

/**
 * Other defaults for settings of the platform, given as a Spring bean of the plugin. While the plugin runs and every
 * setting of the bean still has the platform's default, they have these values; one bean is one group, all or none. As
 * soon as an administrator changes one of them, all of them have the values the global settings show. The stored rows
 * stay as they are, so nothing is left behind when the plugin goes.
 * Every global setting of the platform can be named except secret ones, the categories quota (an account copies the
 * stored row) and encrypt, and settings whose change is carried out by one management node only; the guide lists them.
 * Each value passes the setting's own check when the plugin loads. A setting has at most one declared default: a second
 * plugin that names it does not load.
 * The listeners of a setting are called on every node when its value in effect changes, so also when the plugin goes.
 * When a node starts, a map written as literals is in effect before the platform's components start; a setting that is
 * read only then needs a restart after the plugin's installation.
 * Before contract 1.8 only the memory limits of the KVM agent had such a default, in a form of their own.
 */
@PluginSdk(since = "1.4")
public final class DeclaredDefault {
    private static final Pattern SETTING = Pattern.compile("[^.\\s]+\\.\\S+");

    /** "category.name" -> value. */
    public final Map<String, String> values;

    /**
     * @param values "category.name", the identity of a global setting, -> its default while the plugin runs
     */
    public DeclaredDefault(Map<String, String> values) {
        if (values == null || values.isEmpty()) {
            throw new IllegalArgumentException("a declared default names at least one setting");
        }
        values.forEach((setting, value) -> {
            if (setting == null || !SETTING.matcher(setting).matches() || value == null) {
                throw new IllegalArgumentException("a declared default needs category.name and a value: " + setting);
            }
        });
        this.values = Collections.unmodifiableMap(new LinkedHashMap<>(values));
    }
}
