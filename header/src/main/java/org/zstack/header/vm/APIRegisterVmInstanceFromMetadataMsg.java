package org.zstack.header.vm;

import org.springframework.http.HttpMethod;
import org.zstack.header.cluster.ClusterVO;
import org.zstack.header.host.HostVO;
import org.zstack.header.identity.Action;
import org.zstack.header.log.NoLogging;
import org.zstack.header.message.APIMessage;
import org.zstack.header.message.APIParam;
import org.zstack.header.message.DefaultTimeout;
import org.zstack.header.rest.APINoSee;
import org.zstack.header.rest.RestRequest;
import org.zstack.header.storage.primary.PrimaryStorageVO;
import org.zstack.header.tag.TagResourceType;
import org.zstack.header.vm.metadata.VmInstanceMetadataDTO;
import org.zstack.header.volume.VolumeVO;
import org.zstack.utils.gson.JSONObjectUtil;

import java.util.Collections;
import java.util.concurrent.TimeUnit;

import static org.zstack.utils.CollectionDSL.e;
import static org.zstack.utils.CollectionDSL.map;

@Action(category = VmInstanceConstant.ACTION_CATEGORY, adminOnly = true)
@TagResourceType(VmInstanceVO.class)
@RestRequest(
        path = "/vm-instances/from/metadata",
        optionalPaths = {"/vm-instances/metadata/register"},
        method = HttpMethod.POST,
        responseClass = APIRegisterVmInstanceFromMetadataEvent.class,
        parameterName = "params"
)
@DefaultTimeout(timeunit = TimeUnit.HOURS, value = 1)
public class APIRegisterVmInstanceFromMetadataMsg extends APIMessage {
    @NoLogging
    @APIParam(nonempty = true, noTrim = true)
    private String metadata;

    @APIParam(resourceType = ClusterVO.class)
    private String clusterUuid;

    @APIParam(required = false, resourceType = HostVO.class)
    private String hostUuid;

    @APIParam(required = false, maxLength = 255)
    private String name;

    @APINoSee
    private String primaryStorageUuid;

    @APINoSee
    @NoLogging
    private VmInstanceMetadataDTO dto;

    public String getPrimaryStorageUuid() {
        return primaryStorageUuid;
    }

    public void setPrimaryStorageUuid(String primaryStorageUuid) {
        this.primaryStorageUuid = primaryStorageUuid;
    }

    public VmInstanceMetadataDTO getDto() {
        return dto;
    }

    public void setDto(VmInstanceMetadataDTO dto) {
        this.dto = dto;
    }

    public String getMetadata() {
        return metadata;
    }

    public void setMetadata(String metadata) {
        this.metadata = metadata;
    }

    public String getClusterUuid() {
        return clusterUuid;
    }

    public void setClusterUuid(String clusterUuid) {
        this.clusterUuid = clusterUuid;
    }

    public String getHostUuid() {
        return hostUuid;
    }

    public void setHostUuid(String hostUuid) {
        this.hostUuid = hostUuid;
    }

    public String getName() {
        return name;
    }

    public void setName(String name) {
        this.name = name;
    }

    public static APIRegisterVmInstanceFromMetadataMsg __example__() {
        APIRegisterVmInstanceFromMetadataMsg msg = new APIRegisterVmInstanceFromMetadataMsg();
        msg.clusterUuid = uuid(ClusterVO.class);
        String vmUuid = uuid(VmInstanceVO.class);
        String rootUuid = uuid(VolumeVO.class);
        String vm = JSONObjectUtil.toJsonString(map(e("uuid", vmUuid), e("name", "recovered-vm"),
                e("type", "UserVm"), e("hypervisorType", "KVM"), e("architecture", "x86_64"),
                e("platform", "Linux"), e("cpuNum", 2), e("memorySize", 2147483648L)));
        String root = JSONObjectUtil.toJsonString(map(e("uuid", rootUuid), e("vmInstanceUuid", vmUuid),
                e("primaryStorageUuid", uuid(PrimaryStorageVO.class)),
                e("name", "root"), e("type", "Root"), e("deviceId", 0), e("size", 10737418240L),
                e("format", "raw"), e("installPath", "ceph://recovery/root-" + rootUuid)));
        msg.metadata = JSONObjectUtil.toJsonString(map(e("schemaVersion", "1.1"),
                e("vm", map(e("resourceUuid", vmUuid), e("vo", vm))),
                e("volumes", Collections.singletonList(map(e("resourceUuid", rootUuid), e("vo", root))))));
        return msg;
    }
}
