package org.zstack.header.plugin.contract;

import org.zstack.header.plugin.sdk.PluginSdk;

/** Trusted, asynchronous observer of completed LoginManager flows. Never an authentication step. */
@PluginSdk(since = "1.5")
public interface LoginResultHook {
    /** Identity is supplied only for a successful login. Validation-only calls produce no notice. */
    void completed(String backend, boolean success, String accountUuid, String userUuid);
}
