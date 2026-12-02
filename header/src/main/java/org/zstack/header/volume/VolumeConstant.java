package org.zstack.header.volume;

public interface VolumeConstant {
    String SERVICE_ID = "volume";

    String ACTION_CATEGORY = "volume";

    String VOLUME_SIZE_QUOTA = "volume.capacity";

    String VOLUME_FORMAT_RAW = "raw";
    String VOLUME_FORMAT_QCOW2 = "qcow2";
    String VOLUME_FORMAT_VMTX = "vmtx";
    String VOLUME_FORMAT_VMDK = "vmdk";
    int DEFAULT_MAX_DATA_VOLUME_NUMBER = 24;
    String BLOCK_VOLUME_TYPE = "blockVolume";
    String ENCRYPTED_VOLUME_TAG = "encrypted::luks";

    enum Capability {
        MigrationInCurrentPrimaryStorage,
        MigrationToOtherPrimaryStorage
    }
}
