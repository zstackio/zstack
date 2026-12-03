package org.zstack.header.volume.encryption;

import org.zstack.header.message.NeedReplyMessage;

public class CopyVolumeKeyBindingMsg extends NeedReplyMessage {
    private String sourceResourceType;
    private String sourceResourceUuid;
    private String targetResourceType;
    private String targetResourceUuid;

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
}
