package org.zstack.header.core.external.plugin;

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
}
