package org.zstack.header.identity;

/**
 * Created by xing5 on 2016/5/20.
 */
public interface ResourceOwnerPreChangeExtensionPoint {
    void resourceOwnerPreChange(AccountResourceRefInventory ref, String newOwnerUuid);

    /** Only a direct owner-change API request from the initial administrator sets this flag. */
    default void resourceOwnerPreChange(AccountResourceRefInventory ref, String newOwnerUuid, boolean initiatedByAdmin) {
        resourceOwnerPreChange(ref, newOwnerUuid);
    }
}
