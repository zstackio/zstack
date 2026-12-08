package org.zstack.identity.rbac;

import org.zstack.header.apimediator.ApiMessageInterceptionException;
import org.zstack.header.identity.PolicyStatement;
import org.zstack.header.identity.StatementEffect;
import org.zstack.header.identity.rbac.RBAC;

import java.util.List;
import java.util.Set;

import static org.zstack.core.Platform.argerr;

public class PolicyUtils {
    public static void validateResourceTypeScopes(List<PolicyStatement> statements) {
        if (statements == null) {
            return;
        }

        for (PolicyStatement statement : statements) {
            List<String> types = statement.getTargetResourceTypes();
            if (types == null) {
                continue;
            }

            List<String> actions = statement.getActions();
            if (statement.getEffect() != StatementEffect.Allow || actions == null || actions.size() != 1) {
                throw new ApiMessageInterceptionException(argerr("resource type scopes require an Allow statement with one action"));
            }

            Set<String> supported = RBAC.getScopedResourceTypes(actions.get(0));
            if (types.isEmpty() || !supported.containsAll(types)) {
                throw new ApiMessageInterceptionException(argerr("invalid resource type scopes for action[%s], supported types: %s",
                        actions.get(0), supported));
            }
        }
    }

    public static boolean isAdminOnlyAction(String action) {
        return RBAC.isAdminOnlyAPI(apiNamePatternFromAction(action));
    }

    public static String apiNamePatternFromAction(String action) {
        return apiNamePatternFromAction(action, false);
    }

    public static String apiNamePatternFromAction(String action, boolean oldPolicy) {
        if (!oldPolicy) {
            return action.split(":")[0];
        }

        String[] splited = action.split(":");

        if (splited.length != 2) {
            return splited[0];
        } else {
            return splited[1];
        }
    }
}
