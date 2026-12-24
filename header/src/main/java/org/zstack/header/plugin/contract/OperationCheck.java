package org.zstack.header.plugin.contract;

import org.zstack.header.errorcode.ErrorCode;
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
    /**
     * Since contract 1.8. A live migration, alone or together with the storage of the VM, after its destination host is
     * chosen and before anything moves. Facts: vmUuid, vmName, vmState, hostUuid, destHostUuid.
     */
    String VM_MIGRATE = "vm.migrate";
    /**
     * Since contract 1.9. A run of a scheduled job, before it does anything. Facts: jobUuid, jobType, jobGroupUuid or
     * null, targetResourceUuid, triggerUuid.
     */
    String JOB_START = "job.start";
    /**
     * Since contract 1.9. The deletion of a snapshot, by a user, a job or the platform itself, but not when its volume
     * goes as a whole. Facts: snapshotUuid, volumeUuid, snapshotUuids (it and those that go with it, comma-separated),
     * snapshotGroupUuid or null.
     */
    String SNAPSHOT_DELETE = "snapshot.delete";
    /** Since contract 1.9. A deleted VM goes for good. Facts: vmUuid, vmState, hostUuid. */
    String VM_EXPUNGE = "vm.expunge";
    /** Since contract 1.9. A deleted data volume goes for good. Facts: volumeUuid. */
    String VOLUME_EXPUNGE = "volume.expunge";

    /**
     * Since contract 1.8 the refusal is an ErrorCode; before it was a text.
     *
     * @param context read-only facts about the operation
     * @return the error the user reads, as the plugin made it (its texts come from the plugin's
     * global-error-&lt;locale&gt; files), or null for no objection. An OperationFailureException thrown is the same as
     * its error returned; any other throw refuses the operation with an error that names the plugin. No answer within
     * 30 seconds, for job.start 5, refuses nothing: the operation goes on, and the log names the plugin.
     */
    ErrorCode refuse(Map<String, String> context);
}
