package org.zstack.header.volume.encryption;

import org.zstack.header.message.NeedReplyMessage;

public class PrepareVolumeKeyForHostMsg extends NeedReplyMessage {
    private String hostUuid;
    private String targetResourceType;
    private String targetResourceUuid;
    private String targetFormat;
    private String sourceResourceType;
    private String sourceResourceUuid;
    private VolumeKeyPolicy keyPolicy;

    public String getHostUuid() {
        return hostUuid;
    }

    public void setHostUuid(String hostUuid) {
        this.hostUuid = hostUuid;
    }

    public String getTargetResourceType() {
        return targetResourceType;
    }

    public void setTargetResourceType(String targetResourceType) {
        this.targetResourceType = targetResourceType;
    }

    public String getTargetResourceUuid() {
        return targetResourceUuid;
    }

    public void setTargetResourceUuid(String targetResourceUuid) {
        this.targetResourceUuid = targetResourceUuid;
    }

    public String getTargetFormat() {
        return targetFormat;
    }

    public void setTargetFormat(String targetFormat) {
        this.targetFormat = targetFormat;
    }

    public String getSourceResourceType() {
        return sourceResourceType;
    }

    public void setSourceResourceType(String sourceResourceType) {
        this.sourceResourceType = sourceResourceType;
    }

    public String getSourceResourceUuid() {
        return sourceResourceUuid;
    }

    public void setSourceResourceUuid(String sourceResourceUuid) {
        this.sourceResourceUuid = sourceResourceUuid;
    }

    public VolumeKeyPolicy getKeyPolicy() {
        return keyPolicy;
    }

    public void setKeyPolicy(VolumeKeyPolicy keyPolicy) {
        this.keyPolicy = keyPolicy;
    }
}
