package org.zstack.plugin.netprobe;

import org.zstack.header.message.APIReply;
import org.zstack.header.rest.RestResponse;
import java.util.List;

@RestResponse(allTo = "inventories")
public class APIGetNetProbeSearchReply extends APIReply {
    private List<NetProbeSearchInventory> inventories;
    public List<NetProbeSearchInventory> getInventories() { return inventories; }
    public void setInventories(List<NetProbeSearchInventory> inventories) { this.inventories = inventories; }
}
