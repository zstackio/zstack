package org.zstack.header.storage.primary;

import org.zstack.header.message.MessageReply;
import org.zstack.header.volume.encryption.ConvertVolumeEncryptionOnHostMsg;

public class ConvertVolumeSnapshotTreeEncryptionOnPrimaryStorageMsg extends VolumeEncryptionOnPrimaryStorageMsg {
    private String treeUuid;

    public String getTreeUuid() {
        return treeUuid;
    }

    public void setTreeUuid(String treeUuid) {
        this.treeUuid = treeUuid;
    }

    @Override
    public ConvertVolumeEncryptionOnHostMsg toHostMsg() {
        if (treeUuid == null || treeUuid.isEmpty() || getSnapshots().isEmpty() ||
                getSnapshots().stream().anyMatch(snapshot -> !treeUuid.equals(snapshot.getTreeUuid()))) {
            throw new IllegalArgumentException("snapshot conversion requires the members of one historical tree");
        }
        return ConvertVolumeEncryptionOnHostMsg.forSnapshots(this);
    }

    @Override
    public ConvertVolumeSnapshotTreeEncryptionOnPrimaryStorageReply toPrimaryStorageReply(MessageReply reply) {
        return new ConvertVolumeSnapshotTreeEncryptionOnPrimaryStorageReply(this, reply);
    }
}
