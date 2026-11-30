package org.zstack.header.volume.encryption;

import org.zstack.header.message.NeedReplyMessage;

public class RunLuksVolumeOperationMsg extends NeedReplyMessage {
    private String hostUuid;
    private LuksVolumeOperation operation;
    private LuksVolumeTarget target;
    private LuksVolumeSource source;

    public String getHostUuid() {
        return hostUuid;
    }

    public void setHostUuid(String hostUuid) {
        this.hostUuid = hostUuid;
    }

    public LuksVolumeOperation getOperation() {
        return operation;
    }

    public void setOperation(LuksVolumeOperation operation) {
        this.operation = operation;
    }

    public LuksVolumeTarget getTarget() {
        return target;
    }

    public void setTarget(LuksVolumeTarget target) {
        this.target = target;
    }

    public LuksVolumeSource getSource() {
        return source;
    }

    public void setSource(LuksVolumeSource source) {
        this.source = source;
    }
}
