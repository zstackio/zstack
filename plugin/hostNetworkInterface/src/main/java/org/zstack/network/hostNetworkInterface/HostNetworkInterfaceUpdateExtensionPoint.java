package org.zstack.network.hostNetworkInterface;

import java.util.List;

public interface HostNetworkInterfaceUpdateExtensionPoint {
    public void afterCreated(String hostUuid, List<HostNetworkInterfaceVO> interfaceVOS, List<HostNetworkBondingVO> bondingVOS);

    /** Optionally observe the next successful lightweight reply. No callback for old agents or reconnects. */
    default java.util.function.Consumer<List<HostNetworkInterfaceInventory>> beforeStateSync(String hostUuid) {
        return null;
    }

    /** Discard pre-event observations. Return true to request a fresh, read-only snapshot. */
    default boolean invalidateInterfaceState(String hostUuid) {
        return false;
    }
}
