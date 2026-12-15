package org.zstack.header.volume.encryption;

import org.zstack.header.message.MessageReply;

public class CopyVolumeKeyBindingReply extends MessageReply {
    private VolumeKeyRollbackInfo rollbackInfo;

    public VolumeKeyRollbackInfo getRollbackInfo() {
        return rollbackInfo;
    }

    public void setRollbackInfo(VolumeKeyRollbackInfo rollbackInfo) {
        this.rollbackInfo = rollbackInfo;
    }
}
