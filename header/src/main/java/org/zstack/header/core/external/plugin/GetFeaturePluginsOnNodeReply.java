package org.zstack.header.core.external.plugin;

import org.zstack.header.message.MessageReply;

import java.util.List;
import java.util.Map;

public class GetFeaturePluginsOnNodeReply extends MessageReply {
    private List<FeaturePluginInventory> inventories;
    // the plugins the node's loader holds at the moment, recorded or not
    private List<String> loadedIds;
    // A local descriptor may have changed before the loader switches. Absent on earlier nodes.
    private Map<String, String> loadedSha256;
    private String nodeUuid;
    // Router uuid to plugin id to {state, reason}: what the routers this node manages last reported of plugins that do
    // not run as they should. A router without a problem has an empty entry, one the node has not heard from has none.
    // Absent on earlier nodes.
    private Map<String, Map<String, Map<String, String>>> routerProblems;
    // Whether the node knows of a restart of the management nodes that is running. Absent on earlier nodes.
    private Boolean restartRunning;

    public Boolean getRestartRunning() {
        return restartRunning;
    }

    public void setRestartRunning(Boolean restartRunning) {
        this.restartRunning = restartRunning;
    }

    public Map<String, Map<String, Map<String, String>>> getRouterProblems() {
        return routerProblems;
    }

    public void setRouterProblems(Map<String, Map<String, Map<String, String>>> routerProblems) {
        this.routerProblems = routerProblems;
    }

    public String getNodeUuid() {
        return nodeUuid;
    }

    public void setNodeUuid(String nodeUuid) {
        this.nodeUuid = nodeUuid;
    }

    public Map<String, String> getLoadedSha256() {
        return loadedSha256;
    }

    public void setLoadedSha256(Map<String, String> loadedSha256) {
        this.loadedSha256 = loadedSha256;
    }

    public List<FeaturePluginInventory> getInventories() {
        return inventories;
    }

    public void setInventories(List<FeaturePluginInventory> inventories) {
        this.inventories = inventories;
    }

    public List<String> getLoadedIds() {
        return loadedIds;
    }

    public void setLoadedIds(List<String> loadedIds) {
        this.loadedIds = loadedIds;
    }
}
