package org.zstack.header.core.external.plugin;

import java.util.List;
import java.util.Map;

/**
 * How the last restart of the management nodes to apply feature plugins went, as zstack-ctl plugin apply wrote it.
 */
public class FeaturePluginApplyResult {
    private String startedAt;
    // null while the restart goes on
    private String finishedAt;
    // management node ip -> "ok" or why it failed
    private Map<String, String> nodes;
    // the first management node to start could not start with the plugin changes: it, why, and the changes undone
    private String undoneNode;
    private String undoneReason;
    private List<FeaturePluginInventory> undonePlugins;

    public String getStartedAt() {
        return startedAt;
    }

    public void setStartedAt(String startedAt) {
        this.startedAt = startedAt;
    }

    public String getFinishedAt() {
        return finishedAt;
    }

    public void setFinishedAt(String finishedAt) {
        this.finishedAt = finishedAt;
    }

    public Map<String, String> getNodes() {
        return nodes;
    }

    public void setNodes(Map<String, String> nodes) {
        this.nodes = nodes;
    }

    public String getUndoneNode() {
        return undoneNode;
    }

    public void setUndoneNode(String undoneNode) {
        this.undoneNode = undoneNode;
    }

    public String getUndoneReason() {
        return undoneReason;
    }

    public void setUndoneReason(String undoneReason) {
        this.undoneReason = undoneReason;
    }

    public List<FeaturePluginInventory> getUndonePlugins() {
        return undonePlugins;
    }

    public void setUndonePlugins(List<FeaturePluginInventory> undonePlugins) {
        this.undonePlugins = undonePlugins;
    }
}
