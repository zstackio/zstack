package org.zstack.header.volume.encryption;

import org.zstack.header.message.MessageReply;

public class RunLuksVolumeOperationReply extends MessageReply {
    private Long actualSize;
    private VolumeKeyRollbackInfo rollbackInfo;

    public Long getActualSize() {
        return actualSize;
    }

    public void setActualSize(Long actualSize) {
        this.actualSize = actualSize;
    }

    public VolumeKeyRollbackInfo getRollbackInfo() {
        return rollbackInfo;
    }

    public void setRollbackInfo(VolumeKeyRollbackInfo rollbackInfo) {
        this.rollbackInfo = rollbackInfo;
    }
}
