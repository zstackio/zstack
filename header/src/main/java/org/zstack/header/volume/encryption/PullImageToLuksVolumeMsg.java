package org.zstack.header.volume.encryption;

public class PullImageToLuksVolumeMsg extends LuksVolumeWriteMsg {
    private LuksImagePullSource source;

    public LuksImagePullSource getSource() {
        return source;
    }

    public void setSource(LuksImagePullSource source) {
        this.source = source;
    }
}
