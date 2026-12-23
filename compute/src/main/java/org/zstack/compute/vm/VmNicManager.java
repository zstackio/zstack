package org.zstack.compute.vm;

import org.zstack.header.network.l3.L3NetworkInventory;
import org.zstack.header.vm.VmInstanceInventory;
import org.zstack.header.vm.VmNicInventory;
import org.zstack.header.vm.VmNicType;

import java.util.List;

public interface VmNicManager {

    List<String> getSupportNicDriverTypes();

    String getDefaultPVNicDriver();

    String getDefaultNicDriver();

    String getPcNetNicDriver();

    void validateNicDriver(VmNicInventory nic, VmInstanceInventory vm, boolean explicitModel);

    String getDefaultNicDriver(VmInstanceInventory vm, boolean virtioEnabled);

    void changeVmPlatform(VmInstanceInventory target);

    String getDefaultNicDriver(VmInstanceInventory vm, VmNicInventory nic, String inheritedDriverType);

    VmNicType getVmNicType(String vmUuid, L3NetworkInventory l3nw);

    VmNicType getVmNicType(String vmUuid, L3NetworkInventory l3nw, List<String> vmSystemTags);
}
