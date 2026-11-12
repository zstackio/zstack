package org.zstack.kvm;

import org.zstack.header.vm.VmNicInventory;

import java.util.List;

/**
 * More IPv4 addresses the clean traffic (anti-spoofing) filter of a nic lets through besides the nic's own, e.g. a
 * VIP in the vm. Asked only when clean traffic is on for the nic's vm, each time the nic is given to the hypervisor;
 * every implementation is asked and the addresses are added up.
 */
public interface VmNicCleanTrafficIpExtensionPoint {
    /**
     * @return IPv4 addresses, null or empty for none
     */
    List<String> getExtraCleanTrafficIps(VmNicInventory nic);
}
