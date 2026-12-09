package org.zstack.header.identity.rbac;

import java.util.Collections;
import java.util.Set;

public interface RBACEntityFormatter {
    default Set<String> getScopedResourceTypes() {
        return Collections.emptySet();
    }

    Class[] getAPIClasses();

    RBACEntity format(RBACEntity entity);
}
