package org.zstack.header.storage.primary;

import org.zstack.header.message.MessageReply;

public class ConvertVolumeSnapshotTreeEncryptionOnPrimaryStorageReply extends VolumeEncryptionOnPrimaryStorageReply {
    public ConvertVolumeSnapshotTreeEncryptionOnPrimaryStorageReply() {
    }

    public ConvertVolumeSnapshotTreeEncryptionOnPrimaryStorageReply(ConvertVolumeSnapshotTreeEncryptionOnPrimaryStorageMsg msg, MessageReply reply) {
        super(msg, reply);
    }
}
