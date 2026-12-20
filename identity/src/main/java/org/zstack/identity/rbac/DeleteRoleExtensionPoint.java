package org.zstack.identity.rbac;

public interface DeleteRoleExtensionPoint {
    void beforeDeleteRole(String roleUuid);

    default boolean isRoleAssigned(String roleUuid) {
        return false;
    }
}
