package org.zstack.header.storage.primary;

import org.zstack.header.message.MessageReply;
import org.zstack.header.message.NeedReplyMessage;
import org.zstack.header.storage.snapshot.VolumeSnapshotInventory;
import org.zstack.header.volume.VolumeInventory;
import org.zstack.header.volume.VolumeEncryptionState;
import org.zstack.header.volume.encryption.ConvertVolumeEncryptionOnHostMsg;

import java.util.ArrayList;
import java.util.List;

public abstract class VolumeEncryptionOnPrimaryStorageMsg extends NeedReplyMessage implements PrimaryStorageMessage {
    private String primaryStorageUuid;
    private VolumeInventory volume;
    private String taskId;
    private String runUuid;
    private String sourceKeyType;
    private String sourceKeyUuid;
    private VolumeEncryptionState targetEncryptionState;
    private List<VolumeSnapshotInventory> snapshots = new ArrayList<>();

    public String getPrimaryStorageUuid() {
        return primaryStorageUuid;
    }

    public void setPrimaryStorageUuid(String primaryStorageUuid) {
        this.primaryStorageUuid = primaryStorageUuid;
    }

    public String getVolumeUuid() {
        return volume.getUuid();
    }

    public VolumeInventory getVolume() {
        return volume;
    }

    public void setVolume(VolumeInventory volume) {
        this.volume = volume;
    }

    public String getRunUuid() {
        return runUuid;
    }

    public void setRunUuid(String runUuid) {
        this.runUuid = runUuid;
    }

    public String getTaskId() {
        return taskId;
    }

    public void setTaskId(String taskId) {
        this.taskId = taskId;
    }

    public String getSourceKeyType() {
        return sourceKeyType;
    }

    public void setSourceKeyType(String sourceKeyType) {
        this.sourceKeyType = sourceKeyType;
    }

    public String getSourceKeyUuid() {
        return sourceKeyUuid;
    }

    public void setSourceKeyUuid(String sourceKeyUuid) {
        this.sourceKeyUuid = sourceKeyUuid;
    }

    public VolumeEncryptionState getTargetEncryptionState() {
        return targetEncryptionState;
    }

    public void setTargetEncryptionState(VolumeEncryptionState targetEncryptionState) {
        this.targetEncryptionState = targetEncryptionState;
    }

    public List<VolumeSnapshotInventory> getSnapshots() {
        return snapshots;
    }

    public void setSnapshots(List<VolumeSnapshotInventory> snapshots) {
        this.snapshots = snapshots;
    }

    public abstract ConvertVolumeEncryptionOnHostMsg toHostMsg();

    public abstract VolumeEncryptionOnPrimaryStorageReply toPrimaryStorageReply(MessageReply reply);
}
