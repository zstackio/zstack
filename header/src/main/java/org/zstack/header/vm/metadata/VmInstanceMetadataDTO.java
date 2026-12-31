package org.zstack.header.vm.metadata;

import java.util.List;

public class VmInstanceMetadataDTO {
    private String schemaVersion;
    private ResourceMetadata vm;
    private List<ResourceMetadata> volumes;

    public String getSchemaVersion() {
        return schemaVersion;
    }

    public void setSchemaVersion(String schemaVersion) {
        this.schemaVersion = schemaVersion;
    }

    public ResourceMetadata getVm() {
        return vm;
    }

    public void setVm(ResourceMetadata vm) {
        this.vm = vm;
    }

    public List<ResourceMetadata> getVolumes() {
        return volumes;
    }

    public void setVolumes(List<ResourceMetadata> volumes) {
        this.volumes = volumes;
    }
}
