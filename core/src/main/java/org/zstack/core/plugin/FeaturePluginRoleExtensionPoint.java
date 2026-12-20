package org.zstack.core.plugin;

import org.zstack.header.identity.rbac.RBAC;

import java.util.List;

/** Platform identity provider for role declarations collected by the feature plugin loader. */
public interface FeaturePluginRoleExtensionPoint {
    void checkFeaturePluginRolesUnused(String pluginId);

    void removeFeaturePluginRoles(String pluginId, String packageSha256, List<String> backedUpRoleUuids);

    void installFeaturePluginRoles(String pluginId, String packageSha256, List<RBAC.Role> roles);
}
