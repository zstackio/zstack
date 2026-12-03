package org.zstack.header.volume.encryption;

import org.zstack.header.message.MessageReply;

public class ResizeLuksVolumeReply extends MessageReply {
    private Long size;

    public Long getSize() {
        return size;
    }

    public void setSize(Long size) {
        this.size = size;
    }
}
