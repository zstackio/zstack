package org.zstack.header.identity.rbac;

import org.zstack.header.vo.ResourceVO;

import java.util.Set;

public interface ResourceTypeScopeResolverExtensionPoint {
    Class<? extends ResourceVO> getBaseResourceType();

    Set<String> getScopeSuffixes();

    // Return a declared suffix, or null when the resource cannot be resolved.
    String resolveScopeSuffix(String resourceUuid);
}
