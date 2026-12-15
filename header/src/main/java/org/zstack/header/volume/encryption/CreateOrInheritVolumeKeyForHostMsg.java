package org.zstack.header.volume.encryption;

import org.zstack.header.message.NeedReplyMessage;
import org.zstack.header.volume.VolumeEncryptionState;

public class CreateOrInheritVolumeKeyForHostMsg extends NeedReplyMessage {
    private String hostUuid;
    private String targetResourceType;
    private String targetResourceUuid;
    private String targetFormat;
    private VolumeEncryptionState targetEncryptionState;
    private String sourceResourceType;
    private String sourceResourceUuid;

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

    public VolumeEncryptionState getTargetEncryptionState() {
        return targetEncryptionState;
    }

    public void setTargetEncryptionState(VolumeEncryptionState targetEncryptionState) {
        this.targetEncryptionState = targetEncryptionState;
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
}
