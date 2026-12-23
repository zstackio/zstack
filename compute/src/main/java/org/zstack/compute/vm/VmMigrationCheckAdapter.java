package org.zstack.compute.vm;

import org.springframework.beans.factory.annotation.Autowired;
import org.zstack.core.plugin.OperationChecks;
import org.zstack.header.core.Completion;
import org.zstack.header.errorcode.ErrorCode;
import org.zstack.header.plugin.contract.OperationCheck;
import org.zstack.header.vm.VmInstanceInventory;
import org.zstack.header.vm.VmInstanceMigrateExtensionPoint;

import java.util.HashMap;
import java.util.Map;

/**
 * Asks the OperationChecks of feature plugins for vm.migrate before a live migration starts, and refuses it with the
 * first objection. It is one of the platform's migrate extensions because both kinds of live migration call those: the
 * migrate call through VmInstanceExtensionPointEmitter.preMigrateVm, a migration together with its storage on its own.
 */
public class VmMigrationCheckAdapter implements VmInstanceMigrateExtensionPoint {
    @Autowired
    private OperationChecks operationChecks;

    @Override
    public void preMigrateVm(VmInstanceInventory inv, String destHostUuid, Completion completion) {
        ErrorCode denied = operationChecks.check(OperationCheck.VM_MIGRATE, () -> {
            Map<String, String> facts = new HashMap<>();
            facts.put("vmUuid", inv.getUuid());
            facts.put("vmName", inv.getName());
            facts.put("vmState", inv.getState());
            facts.put("hostUuid", inv.getHostUuid());
            facts.put("destHostUuid", destHostUuid);
            return facts;
        });
        if (denied != null) {
            completion.fail(denied);
            return;
        }
        completion.success();
    }

    @Override
    public void beforeMigrateVm(VmInstanceInventory inv, String destHostUuid) {
    }
}
