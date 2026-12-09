package org.zstack.sdk;

import org.zstack.sdk.FeaturePluginApplyResult;

public class GetFeaturePluginsResult {
    public java.util.List inventories;
    public void setInventories(java.util.List inventories) {
        this.inventories = inventories;
    }
    public java.util.List getInventories() {
        return this.inventories;
    }

    public FeaturePluginApplyResult lastApply;
    public void setLastApply(FeaturePluginApplyResult lastApply) {
        this.lastApply = lastApply;
    }
    public FeaturePluginApplyResult getLastApply() {
        return this.lastApply;
    }

}
