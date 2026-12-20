package org.zstack.header.plugin.contract;

import org.zstack.header.plugin.sdk.PluginSdk;

import java.util.Map;

/**
 * A refusal-only, side-effect-free check. Register one Spring bean per operation, with the
 * operation as its bean name. A group and its members can both be checked. No API session is
 * required. Returning null continues the native operation, it never bypasses a platform check.
 */
@PluginSdk(since = "1.5")
public interface OperationCheck {
    String VM_CREATE = "vm.create";
    String VM_START = "vm.start";
    String VM_STOP = "vm.stop";
    String VM_REBOOT = "vm.reboot";
    String VM_DESTROY = "vm.destroy";
    String VM_ATTACH_VOLUME = "vm.attachVolume";
    String VM_DETACH_VOLUME = "vm.detachVolume";
    String VOLUME_CREATE = "volume.create";
    String VOLUME_DELETE = "volume.delete";
    String SNAPSHOT_CREATE = "snapshot.create";
    String SNAPSHOT_REVERT = "snapshot.revert";

    /** Return a user-visible refusal reason or null. The platform supplies read-only facts. */
    String refuse(Map<String, String> context);
}
