package org.zstack.sdk;

import org.zstack.sdk.VolumeSnapshotTreeInventory;

public class ChangeVolumeSnapshotTreeEncryptionResult {
    public VolumeSnapshotTreeInventory inventory;
    public void setInventory(VolumeSnapshotTreeInventory inventory) {
        this.inventory = inventory;
    }
    public VolumeSnapshotTreeInventory getInventory() {
        return this.inventory;
    }

}
