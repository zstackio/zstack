package org.zstack.header.volume.encryption;

public class ConvertToLuksVolumeMsg extends LuksVolumeWriteMsg {
    private LuksVolumeConvertSource source;

    public LuksVolumeConvertSource getSource() {
        return source;
    }

    public void setSource(LuksVolumeConvertSource source) {
        this.source = source;
    }
}
