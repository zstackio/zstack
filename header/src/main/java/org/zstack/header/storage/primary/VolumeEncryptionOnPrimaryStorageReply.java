package org.zstack.header.storage.primary;

import org.zstack.header.message.MessageReply;
import org.zstack.header.storage.snapshot.VolumeSnapshotInventory;
import org.zstack.header.volume.encryption.ConvertVolumeEncryptionOnHostReply;
import org.zstack.header.volume.encryption.VolumeKeyRollbackInfo;

import java.util.ArrayList;
import java.util.List;

public class VolumeEncryptionOnPrimaryStorageReply extends MessageReply {
    private String hostUuid;
    private VolumeKeyRollbackInfo rollbackInfo;
    private List<VolumeSnapshotInventory> snapshots = new ArrayList<>();

    public VolumeEncryptionOnPrimaryStorageReply() {
    }

    protected VolumeEncryptionOnPrimaryStorageReply(VolumeEncryptionOnPrimaryStorageMsg msg, MessageReply reply) {
        if (reply.isCanceled()) {
            setCanceled(reply.getError());
        } else if (!reply.isSuccess()) {
            setError(reply.getError());
        } else {
            ConvertVolumeEncryptionOnHostReply converted = reply.castReply();
            setHostUuid(converted.getHostUuid());
            setRollbackInfo(converted.getRollbackInfo());
            for (VolumeSnapshotInventory snapshot : msg.getSnapshots()) {
                snapshot.setPrimaryStorageInstallPath(converted.getPaths().get(snapshot.getUuid()));
                Long size = converted.getSizes().get(snapshot.getUuid());
                if (size != null) {
                    snapshot.setSize(size);
                }
                getSnapshots().add(snapshot);
            }
        }
    }

    public List<VolumeSnapshotInventory> getSnapshots() {
        return snapshots;
    }

    public void setSnapshots(List<VolumeSnapshotInventory> snapshots) {
        this.snapshots = snapshots;
    }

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
