package org.zstack.header.plugin.contract;

import org.zstack.header.core.Completion;
import org.zstack.header.core.NoErrorCompletion;
import org.zstack.header.plugin.sdk.PluginSdk;
import org.zstack.header.vm.VmInstanceInventory;

import java.util.List;

/**
 * A step of a feature plugin in the VM operations it lists, which the operation waits for: a bean of the plugin that
 * implements this interface (no extension declaration is needed) is run after the VM runs on its host and before the
 * operation reports success, on a create and on a start. A step that fails its completion, throws or has not answered
 * within its bound fails the operation with an error naming the plugin, and the operation rolls back as for a failure
 * of its own steps, calling the step's rollback. Steps of several plugins run one after another in plugin id order. A
 * call past the bound is not interrupted, and its late answer is ignored.
 */
@PluginSdk(since = "1.2")
public interface VmOperationStep {
    /**
     * @return the operations the step is added to, VmInstanceConstant.VmOperation names: NewCreate, Start; read once,
     * when the plugin loads: a step that throws here, returns null or an empty list, or lists another name fails the
     * load
     */
    List<String> operations();

    /**
     * @return the bound of run and of rollback, in seconds, 1 to 1800; read once, when the plugin loads: a value
     * outside the range fails the load
     */
    default int timeoutSeconds() {
        return 300;
    }

    /**
     * @param vm the VM as the operation sees it, a copy whose host is the destination (vm.getHostUuid() is
     * destHostUuid), to be read only
     * @param operation one of operations()
     * @param destHostUuid the host the VM runs on
     * @param completion success lets the operation go on; fail fails it with the error as the cause
     */
    void run(VmInstanceInventory vm, String operation, String destHostUuid, Completion completion);

    /**
     * Called when the operation fails after run succeeded, failed or ran past its bound; not called for a step that was
     * skipped. Its failure, throw or bound is logged and the operation's rollback goes on.
     */
    default void rollback(VmInstanceInventory vm, String operation, String destHostUuid, NoErrorCompletion completion) {
        completion.done();
    }
}
