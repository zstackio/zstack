package org.zstack.header.host;

import org.zstack.header.message.MessageReply;

public class MigrateVmOnHypervisorReply extends MessageReply {
    /**
     * @desc how the VM's memory migrated: cold-page-direct, source-direct-read or ordinary; null when the
     * memory module did not choose a method
     */
    private String memoryMigrationMethod;
    /**
     * @desc why the memory did not migrate cold-page direct; empty when it did or when no method was chosen
     */
    private String memoryMigrationFallbackReason;

    public String getMemoryMigrationMethod() {
        return memoryMigrationMethod;
    }

    public void setMemoryMigrationMethod(String memoryMigrationMethod) {
        this.memoryMigrationMethod = memoryMigrationMethod;
    }

    public String getMemoryMigrationFallbackReason() {
        return memoryMigrationFallbackReason;
    }

    public void setMemoryMigrationFallbackReason(String memoryMigrationFallbackReason) {
        this.memoryMigrationFallbackReason = memoryMigrationFallbackReason;
    }
}
