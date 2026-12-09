package org.zstack.header.core.external.plugin;

import java.time.OffsetDateTime;
import java.time.format.DateTimeFormatter;
import java.time.format.DateTimeParseException;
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
    // rolling: one node at a time, the UI kept up; full: all nodes stopped, then started
    private String mode;
    // what the restart is doing now, null once it finished
    private String step;
    // uninstalls refused just before the restart, as data appeared: id, version and reason of each
    private List<Map<String, String>> keptPlugins;

    /**
     * Whether this restart still goes on at nowMillis: it started, has not finished and started less than maxSeconds ago;
     * an older record is from a restart that never finished.
     */
    public boolean isRunning(long nowMillis, int maxSeconds) {
        if (startedAt == null || finishedAt != null || "done".equals(step)) {
            return false;
        }
        try {
            // zstack-ctl writes the offset as +0800
            long started = OffsetDateTime.parse(startedAt, DateTimeFormatter.ofPattern("yyyy-MM-dd'T'HH:mm:ssxx"))
                    .toInstant().toEpochMilli();
            return nowMillis - started < maxSeconds * 1000L;
        } catch (DateTimeParseException e) {
            return false;
        }
    }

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

    public String getMode() {
        return mode;
    }

    public void setMode(String mode) {
        this.mode = mode;
    }

    public String getStep() {
        return step;
    }

    public void setStep(String step) {
        this.step = step;
    }

    public List<Map<String, String>> getKeptPlugins() {
        return keptPlugins;
    }

    public void setKeptPlugins(List<Map<String, String>> keptPlugins) {
        this.keptPlugins = keptPlugins;
    }
}
