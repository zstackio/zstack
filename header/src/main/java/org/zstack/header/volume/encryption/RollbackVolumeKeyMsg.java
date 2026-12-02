package org.zstack.header.volume.encryption;

import org.zstack.header.message.NeedReplyMessage;

public class RollbackVolumeKeyMsg extends NeedReplyMessage {
    private String hostUuid;
    private VolumeKeyRollbackInfo rollbackInfo;

    public String getHostUuid() {
        return hostUuid;
    }

    public void setHostUuid(String hostUuid) {
        this.hostUuid = hostUuid;
    }

    public VolumeKeyRollbackInfo getRollbackInfo() {
        return rollbackInfo;
    }

    public void setRollbackInfo(VolumeKeyRollbackInfo rollbackInfo) {
        this.rollbackInfo = rollbackInfo;
    }
}
