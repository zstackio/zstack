package org.zstack.header.volume.encryption;

public class CreateLuksVolumeMsg extends LuksVolumeWriteMsg {
    private String sourceActivePath;
    private String imageUuid;
    private String backupStorageUuid;

    public String getSourceActivePath() {
        return sourceActivePath;
    }

    public void setSourceActivePath(String sourceActivePath) {
        this.sourceActivePath = sourceActivePath;
    }

    public String getImageUuid() {
        return imageUuid;
    }

    public void setImageUuid(String imageUuid) {
        this.imageUuid = imageUuid;
    }

    public String getBackupStorageUuid() {
        return backupStorageUuid;
    }

    public void setBackupStorageUuid(String backupStorageUuid) {
        this.backupStorageUuid = backupStorageUuid;
    }
}
