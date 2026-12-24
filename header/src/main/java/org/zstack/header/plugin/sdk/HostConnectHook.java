package org.zstack.header.plugin.sdk;

import org.zstack.header.core.Completion;

/**
 * Called while a host connects, after its facts are collected. A failure or an exception fails the connection. No
 * answer within 30 seconds is no refusal: the host connects, the log names the plugin, a later answer is ignored.
 */
@PluginSdk(since = "1.0")
public interface HostConnectHook {
    void onConnecting(HostConnectContext ctx, Completion completion);
}
