package org.zstack.header.plugin.contract;

import org.zstack.header.plugin.sdk.PluginSdk;

/**
 * A peer joined or left this management node's routing ring. Called asynchronously in local observation order.
 * Both ordinary events and heartbeat reconciliation can produce a change. Recheck current ownership before acting.
 * This is a wake-up for durable recovery, not an election or a replacement for periodic reconciliation.
 */
@PluginSdk(since = "1.4")
public interface ManagementNodeChangeHook {
    void nodeJoin(String nodeUuid);

    void nodeLeft(String nodeUuid);
}
