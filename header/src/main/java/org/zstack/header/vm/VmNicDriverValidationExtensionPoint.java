package org.zstack.header.vm;

/** Additional restrictions imposed by the hypervisor's effective NIC backend. */
public interface VmNicDriverValidationExtensionPoint {
    default boolean requiresVirtio(VmInstanceInventory vm, VmNicInventory nic) {
        return false;
    }

    void validateNicDriver(VmInstanceInventory vm, VmNicInventory nic);
}
