package org.zstack.header.storage.primary;

import org.zstack.header.message.MessageReply;
import org.zstack.header.volume.encryption.ConvertVolumeEncryptionOnHostMsg;

public class ConvertVolumeEncryptionOnPrimaryStorageMsg extends VolumeEncryptionOnPrimaryStorageMsg {
    @Override
    public ConvertVolumeEncryptionOnHostMsg toHostMsg() {
        ConvertVolumeEncryptionOnHostMsg msg = ConvertVolumeEncryptionOnHostMsg.forSnapshots(this);
        msg.addVolume(getVolume().getInstallPath());
        return msg;
    }

    @Override
    public ConvertVolumeEncryptionOnPrimaryStorageReply toPrimaryStorageReply(MessageReply reply) {
        return new ConvertVolumeEncryptionOnPrimaryStorageReply(this, reply);
    }
}
