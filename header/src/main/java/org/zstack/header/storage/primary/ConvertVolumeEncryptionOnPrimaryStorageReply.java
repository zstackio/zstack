package org.zstack.header.storage.primary;

import org.zstack.header.message.MessageReply;
import org.zstack.header.volume.VolumeInventory;
import org.zstack.header.volume.encryption.ConvertVolumeEncryptionOnHostReply;

public class ConvertVolumeEncryptionOnPrimaryStorageReply extends VolumeEncryptionOnPrimaryStorageReply {
    private VolumeInventory volume;
    private String installPathToGc;

    public ConvertVolumeEncryptionOnPrimaryStorageReply() {
    }

    public ConvertVolumeEncryptionOnPrimaryStorageReply(ConvertVolumeEncryptionOnPrimaryStorageMsg msg, MessageReply reply) {
        super(msg, reply);
        if (reply.isSuccess()) {
            ConvertVolumeEncryptionOnHostReply host = reply.castReply();
            volume = msg.getVolume();
            installPathToGc = volume.getInstallPath();
            volume.setInstallPath(host.getPaths().get(volume.getUuid()));
            Long size = host.getSizes().get(volume.getUuid());
            if (size != null) {
                volume.setActualSize(size);
            }
        }
    }

    public VolumeInventory getVolume() {
        return volume;
    }

    public void setVolume(VolumeInventory volume) {
        this.volume = volume;
    }

    public String getInstallPathToGc() {
        return installPathToGc;
    }

    public void setInstallPathToGc(String installPathToGc) {
        this.installPathToGc = installPathToGc;
    }
}
