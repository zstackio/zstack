package org.zstack.header.vm;

import org.zstack.header.core.Completion;
import org.zstack.header.core.workflow.Flow;

public interface ExternalVmNicPolicyExtensionPoint {
    default boolean handlesNicQos(VmNicInventory nic) {
        return false;
    }

    default void setNicQos(VmInstanceInventory vm, VmNicInventory nic,
                           Long outboundBandwidth, Long inboundBandwidth, Completion completion) {
        completion.success();
    }

    default void deleteNicQos(VmInstanceInventory vm, VmNicInventory nic,
                              String direction, Completion completion) {
        completion.success();
    }

    default Flow createNicCleanTrafficFlow(VmNicInventory nic, boolean enable) {
        return null;
    }
}
