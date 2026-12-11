package org.zstack.header.core.external.plugin;

import org.zstack.header.message.MessageReply;

import java.util.List;

public class GetFeaturePluginsOnNodeReply extends MessageReply {
    private List<FeaturePluginInventory> inventories;
    // the plugins the node's loader holds at the moment, recorded or not
    private List<String> loadedIds;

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
