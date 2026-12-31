package org.zstack.sdk;

import org.zstack.sdk.VmInstanceInventory;

public class PrimaryStorageMigrateVmResult {
    public VmInstanceInventory inventory;
    public void setInventory(VmInstanceInventory inventory) {
        this.inventory = inventory;
    }
    public VmInstanceInventory getInventory() {
        return this.inventory;
    }

    public java.lang.String memoryMigrationMethod;
    public void setMemoryMigrationMethod(java.lang.String memoryMigrationMethod) {
        this.memoryMigrationMethod = memoryMigrationMethod;
    }
    public java.lang.String getMemoryMigrationMethod() {
        return this.memoryMigrationMethod;
    }

    public java.lang.String memoryMigrationFallbackReason;
    public void setMemoryMigrationFallbackReason(java.lang.String memoryMigrationFallbackReason) {
        this.memoryMigrationFallbackReason = memoryMigrationFallbackReason;
    }
    public java.lang.String getMemoryMigrationFallbackReason() {
        return this.memoryMigrationFallbackReason;
    }

}
