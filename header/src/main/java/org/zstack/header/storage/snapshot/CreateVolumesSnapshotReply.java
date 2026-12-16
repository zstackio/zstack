package org.zstack.header.storage.snapshot;

import org.zstack.header.errorcode.ErrorCode;
import org.zstack.header.message.MessageReply;

import java.util.List;

/**
 * Create by weiwang at 2018/6/11
 */
public class CreateVolumesSnapshotReply extends MessageReply {
    private List<VolumeSnapshotInventory> inventories;
    private List<String> hostBackupFileUuidList;
    private ErrorCode hostBackupError;

    public ErrorCode getHostBackupError() {
        return hostBackupError;
    }

    public void setHostBackupError(ErrorCode hostBackupError) {
        this.hostBackupError = hostBackupError;
    }

    public List<VolumeSnapshotInventory> getInventories() {
        return inventories;
    }

    public void setInventories(List<VolumeSnapshotInventory> inventories) {
        this.inventories = inventories;
    }

    public List<String> getHostBackupFileUuidList() {
        return hostBackupFileUuidList;
    }

    public void setHostBackupFileUuidList(List<String> hostBackupFileUuidList) {
        this.hostBackupFileUuidList = hostBackupFileUuidList;
    }
}
