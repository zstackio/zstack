package org.zstack.header.core.external.plugin;

import java.util.Collections;
import java.util.List;
import java.util.Map;

/**
 * Objects of one type that use a plugin, as zstack-ctl plugin disable --check reports them.
 */
public class FeaturePluginUsage {
    private String pluginId;
    // the type in each page locale (zh-CN, en-US), absent when the plugin does not give it
    private Map<String, String> type;
    // the first ten
    private List<String> names;
    // 0 when the plugin looked and found none
    private int total;
    // why it cannot be told what uses the plugin; the other fields are empty then
    private String error;

    public String getPluginId() {
        return pluginId;
    }

    public void setPluginId(String pluginId) {
        this.pluginId = pluginId;
    }

    public Map<String, String> getType() {
        return type;
    }

    public void setType(Map<String, String> type) {
        this.type = type;
    }

    public List<String> getNames() {
        return names;
    }

    public void setNames(List<String> names) {
        this.names = names;
    }

    public int getTotal() {
        return total;
    }

    public void setTotal(int total) {
        this.total = total;
    }

    public String getError() {
        return error;
    }

    public void setError(String error) {
        this.error = error;
    }

    public static FeaturePluginUsage __example__() {
        FeaturePluginUsage usage = new FeaturePluginUsage();
        usage.setPluginId("flow-meter");
        usage.setNames(Collections.singletonList("vm-1"));
        usage.setTotal(1);
        return usage;
    }
}
