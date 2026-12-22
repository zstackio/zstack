package org.zstack.header.plugin.sdk;

import org.zstack.header.core.Completion;

/**
 * Called after the platform has completed its native router synchronization for a lifecycle event.
 * A hook failure is reported to the plugin log and does not fail the router operation.
 * If the plugins could not be delivered at the event, for example because another one was being installed, the context
 * has no channel; onConnected is called again with one, for the same scenario, after the next delivery that succeeds.
 */
@PluginSdk(since = "1.5")
public interface RouterConnectHook {
    void onConnected(RouterConnectContext context, Completion completion);
    /** Optional incremental work after a successful health check and verified installation.
     * Calls may be skipped or repeated. Persist the last committed cursor in the plugin.
     * The default never replays lifecycle side effects of an existing plugin.
     */
    default void onPoll(RouterConnectContext context, Completion completion) {
        completion.success();
    }
}
