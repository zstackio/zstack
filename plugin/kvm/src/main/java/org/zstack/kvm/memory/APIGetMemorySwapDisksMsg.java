package org.zstack.kvm.memory;

import org.springframework.http.HttpMethod;
import org.zstack.header.cluster.ClusterVO;
import org.zstack.header.host.HostConstant;
import org.zstack.header.host.HostVO;
import org.zstack.header.identity.Action;
import org.zstack.header.message.APIParam;
import org.zstack.header.message.APISyncCallMessage;
import org.zstack.header.rest.RestRequest;

import java.util.Collections;
import java.util.List;

/** The swap disks of the KVM Hosts of a Cluster or of the listed Hosts, each queried as GetHostMemorySwapDisks. */
@Action(category = HostConstant.ACTION_CATEGORY, adminOnly = true, names = {"read"})
@RestRequest(path = "/memory-swap-disks", method = HttpMethod.GET, responseClass = APIGetMemorySwapDisksReply.class)
public class APIGetMemorySwapDisksMsg extends APISyncCallMessage {
    @APIParam(required = false, resourceType = HostVO.class)
    private List<String> hostUuids;

    @APIParam(required = false, resourceType = ClusterVO.class)
    private String clusterUuid;

    public List<String> getHostUuids() { return hostUuids; }
    public void setHostUuids(List<String> value) { hostUuids = value; }
    public String getClusterUuid() { return clusterUuid; }
    public void setClusterUuid(String value) { clusterUuid = value; }

    public static APIGetMemorySwapDisksMsg __example__() {
        APIGetMemorySwapDisksMsg msg = new APIGetMemorySwapDisksMsg();
        msg.setHostUuids(Collections.singletonList("1106a40096e946839d9aaed1b97d4672"));
        return msg;
    }
}
