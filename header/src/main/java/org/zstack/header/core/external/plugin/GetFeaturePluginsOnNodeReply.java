package org.zstack.header.core.external.plugin;

import org.zstack.header.message.MessageReply;

import java.util.List;

public class GetFeaturePluginsOnNodeReply extends MessageReply {
    private List<FeaturePluginInventory> inventories;

    public List<FeaturePluginInventory> getInventories() {
        return inventories;
    }

    public void setInventories(List<FeaturePluginInventory> inventories) {
        this.inventories = inventories;
    }
}
