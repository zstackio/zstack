package org.zstack.header.volume.encryption;

import org.zstack.header.message.NeedReplyMessage;

public class ResizeLuksVolumeMsg extends NeedReplyMessage {
    private String hostUuid;
    private LuksVolumeTarget target;

    public String getHostUuid() {
        return hostUuid;
    }

    public void setHostUuid(String hostUuid) {
        this.hostUuid = hostUuid;
    }

    public LuksVolumeTarget getTarget() {
        return target;
    }

    public void setTarget(LuksVolumeTarget target) {
        this.target = target;
    }
}
