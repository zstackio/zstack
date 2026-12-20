package org.zstack.header.core.external.plugin;

import org.zstack.header.message.APIReply;
import org.zstack.header.plugin.contract.ContractVersion;
import org.zstack.header.rest.RestResponse;

import java.util.Collections;
import java.util.List;
import java.util.Map;

@RestResponse(fieldsTo = {"inventories", "lastApply", "contractVersion", "loadedIdsByNode", "unknownNodes",
        "routerRemovalCount", "routerRemovals", "routerStatusUnavailable"})
public class APIGetFeaturePluginsReply extends APIReply {
    private List<FeaturePluginInventory> inventories;
    // the last restart of the management nodes to apply plugins, as this node recorded it
    private FeaturePluginApplyResult lastApply;
    // the plugin contract version this platform provides
    private String contractVersion;

    // Only nodes that report their loader are present, including an empty list for a known empty loader.
    private Map<String, List<String>> loadedIdsByNode;
    private List<String> unknownNodes;

    // Removals remain observable when even the last catalog entry is gone.
    private Integer routerRemovalCount;
    private List<Map<String, String>> routerRemovals;
    private Boolean routerStatusUnavailable;

    public Integer getRouterRemovalCount() {
        return routerRemovalCount;
    }

    public void setRouterRemovalCount(Integer count) {
        routerRemovalCount = count;
    }

    public List<Map<String, String>> getRouterRemovals() {
        return routerRemovals;
    }

    public void setRouterRemovals(List<Map<String, String>> rows) {
        routerRemovals = rows;
    }

    public Boolean getRouterStatusUnavailable() {
        return routerStatusUnavailable;
    }

    public void setRouterStatusUnavailable(Boolean unavailable) {
        routerStatusUnavailable = unavailable;
    }

    public Map<String, List<String>> getLoadedIdsByNode() {
        return loadedIdsByNode;
    }

    public void setLoadedIdsByNode(Map<String, List<String>> loadedIdsByNode) {
        this.loadedIdsByNode = loadedIdsByNode;
    }

    public List<String> getUnknownNodes() {
        return unknownNodes;
    }

    public void setUnknownNodes(List<String> unknownNodes) {
        this.unknownNodes = unknownNodes;
    }

    public String getContractVersion() {
        return contractVersion;
    }

    public void setContractVersion(String contractVersion) {
        this.contractVersion = contractVersion;
    }

    public FeaturePluginApplyResult getLastApply() {
        return lastApply;
    }

    public void setLastApply(FeaturePluginApplyResult lastApply) {
        this.lastApply = lastApply;
    }

    public List<FeaturePluginInventory> getInventories() {
        return inventories;
    }

    public void setInventories(List<FeaturePluginInventory> inventories) {
        this.inventories = inventories;
    }

    public static APIGetFeaturePluginsReply __example__() {
        APIGetFeaturePluginsReply reply = new APIGetFeaturePluginsReply();
        FeaturePluginInventory inv = new FeaturePluginInventory();
        inv.setId("flowMeter");
        inv.setName("flowMeter");
        inv.setCategory("network");
        inv.setVersion("5.5.48-1");
        inv.setStatus(FeaturePluginInventory.STATUS_LOADED);
        reply.setInventories(Collections.singletonList(inv));
        reply.setContractVersion(ContractVersion.CURRENT);
        return reply;
    }
}
