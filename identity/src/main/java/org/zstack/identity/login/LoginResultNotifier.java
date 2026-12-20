package org.zstack.identity.login;

import org.zstack.core.plugin.FeaturePluginNotifier;
import org.zstack.header.identity.SessionInventory;
import org.zstack.header.identity.login.LoginContext;
import org.zstack.header.plugin.contract.LoginResultHook;

public class LoginResultNotifier extends FeaturePluginNotifier<LoginResultHook> {
    public LoginResultNotifier() {
        super(LoginResultHook.class);
    }

    void completed(LoginContext context, boolean success, SessionInventory session) {
        if (!hasListeners() || context.isValidateOnly()) {
            return;
        }
        String backend = context.getLoginBackendType();
        // Never retain the login context, session or exception in the queued callback.
        String account = success && session != null ? session.getAccountUuid() : null;
        String user = success && session != null ? session.getUserUuid() : null;
        notifyHooks("login result", hook -> hook.completed(backend, success, account, user));
    }
}
