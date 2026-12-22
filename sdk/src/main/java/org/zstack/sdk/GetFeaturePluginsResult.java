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

    public java.lang.String contractVersion;
    public void setContractVersion(java.lang.String contractVersion) {
        this.contractVersion = contractVersion;
    }
    public java.lang.String getContractVersion() {
        return this.contractVersion;
    }

    public java.util.Map loadedIdsByNode;
    public void setLoadedIdsByNode(java.util.Map loadedIdsByNode) {
        this.loadedIdsByNode = loadedIdsByNode;
    }
    public java.util.Map getLoadedIdsByNode() {
        return this.loadedIdsByNode;
    }

    public java.util.List unknownNodes;
    public void setUnknownNodes(java.util.List unknownNodes) {
        this.unknownNodes = unknownNodes;
    }
    public java.util.List getUnknownNodes() {
        return this.unknownNodes;
    }

    public java.lang.Integer routerRemovalCount;
    public void setRouterRemovalCount(java.lang.Integer routerRemovalCount) {
        this.routerRemovalCount = routerRemovalCount;
    }
    public java.lang.Integer getRouterRemovalCount() {
        return this.routerRemovalCount;
    }

    public java.util.List routerRemovals;
    public void setRouterRemovals(java.util.List routerRemovals) {
        this.routerRemovals = routerRemovals;
    }
    public java.util.List getRouterRemovals() {
        return this.routerRemovals;
    }

    public java.lang.Boolean routerStatusUnavailable;
    public void setRouterStatusUnavailable(java.lang.Boolean routerStatusUnavailable) {
        this.routerStatusUnavailable = routerStatusUnavailable;
    }
    public java.lang.Boolean getRouterStatusUnavailable() {
        return this.routerStatusUnavailable;
    }

}
