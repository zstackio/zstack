package org.zstack.header.core.external.plugin;

import org.zstack.header.message.APIReply;
import org.zstack.header.plugin.contract.ContractVersion;
import org.zstack.header.rest.RestResponse;

import java.util.Collections;
import java.util.List;

@RestResponse(fieldsTo = {"inventories", "lastApply", "contractVersion"})
public class APIGetFeaturePluginsReply extends APIReply {
    private List<FeaturePluginInventory> inventories;
    // the last restart of the management nodes to apply plugins, as this node recorded it
    private FeaturePluginApplyResult lastApply;
    // the plugin contract version this platform provides
    private String contractVersion;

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
