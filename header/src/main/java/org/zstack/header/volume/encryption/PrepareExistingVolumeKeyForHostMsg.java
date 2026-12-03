package org.zstack.header.volume.encryption;

import org.zstack.header.message.NeedReplyMessage;

public class PrepareExistingVolumeKeyForHostMsg extends NeedReplyMessage {
    private String hostUuid;
    private String resourceType;
    private String resourceUuid;
    private String format;
    private String sourceSnapshotUuid;

    public String getSourceSnapshotUuid() {
        return sourceSnapshotUuid;
    }

    public void setSourceSnapshotUuid(String sourceSnapshotUuid) {
        this.sourceSnapshotUuid = sourceSnapshotUuid;
    }

    public String getHostUuid() {
        return hostUuid;
    }

    public void setHostUuid(String hostUuid) {
        this.hostUuid = hostUuid;
    }

    public String getResourceType() {
        return resourceType;
    }

    public void setResourceType(String resourceType) {
        this.resourceType = resourceType;
    }

    public String getResourceUuid() {
        return resourceUuid;
    }

    public void setResourceUuid(String resourceUuid) {
        this.resourceUuid = resourceUuid;
    }

    public String getFormat() {
        return format;
    }

    public void setFormat(String format) {
        this.format = format;
    }
}
