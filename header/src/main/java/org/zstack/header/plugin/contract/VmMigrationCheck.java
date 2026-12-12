package org.zstack.header.plugin.contract;

import org.zstack.header.core.Completion;
import org.zstack.header.plugin.sdk.PluginSdk;
import org.zstack.header.vm.VmInstanceInventory;

/**
 * Checks a live migration before it starts: a bean of the plugin that implements this interface (no extension
 * declaration is needed) is called after the destination host is chosen and before anything moves. The checks of
 * several plugins run one after another in plugin id order and stop at the first refusal. A check that fails its
 * completion, throws or has not answered within 30 seconds refuses the migration with an error naming the plugin; the
 * VM keeps running where it was. A call past the bound is not interrupted, and its late answer is ignored.
 */
@PluginSdk(since = "1.2")
public interface VmMigrationCheck {
    /**
     * @param vm the VM to migrate, on its source host, to be read only
     * @param destHostUuid the destination host chosen for it
     * @param completion success lets the migration go on; fail refuses it with the error as the reason
     */
    void check(VmInstanceInventory vm, String destHostUuid, Completion completion);
}
