package org.zstack.header.plugin.contract;

import org.zstack.header.errorcode.ErrorCode;
import org.zstack.header.plugin.sdk.PluginSdk;
import org.zstack.header.vm.VmInstanceInventory;

import java.util.List;
import java.util.Map;

/**
 * Removes hosts from the candidates of a host allocation: a bean of the plugin that implements this interface (no
 * extension declaration is needed) is asked at each allocation of a host for a VM (create, start, migrate, and the
 * lists of candidate hosts) which of the candidates left by the platform's filters the VM must not use; it runs after
 * all of them. Filters of several plugins run one after another in plugin id order, each seeing the candidates the
 * earlier ones left. Where that leaves no host, each plugin that refused hosts before the last one is asked once more,
 * after all others, until a host is left: a filter may look at all candidates, such as one that refuses a host only while
 * another is left. So a filter can be asked more than once for one allocation, about other candidates each time, and
 * refuse() must not count its calls. By default a management node runs its allocations one after another, so a filter's
 * time is added to every allocation waiting behind it: a filter must answer in milliseconds from what the plugin already
 * holds. A filter runs on a thread of the platform for at most 5 seconds per call. One that throws fails the allocation
 * with an error naming the plugin; one that does not return within that bound removes no host, unless it declares
 * mustAnswer(), and the log names the plugin. Where the plugins are asked again, no host is used without the answer of
 * each. If no host is left, the allocation fails: the user reads the reason of a refused host as the plugin wrote it, the
 * details name the plugin and the hosts. A call past the bound is not interrupted and its late answer is ignored; while
 * four calls of a filter hang, it is not asked, as if it had not answered.
 * Since contract 1.8 a reason is an ErrorCode; before it was a text. A plugin with such a filter requires >=1.8.
 */
@PluginSdk(since = "1.2")
public interface HostCandidateFilter {
    /**
     * @param vm the VM the host is allocated for, as the allocation sees it, to be read only; for the candidate list
     * of a VM not yet created, a stand-in carrying the requested offering, image and default network
     * @param vmOperation the operation, a VmInstanceConstant.VmOperation name: NewCreate, Start, Migrate, ...
     * @param candidateHostUuids the uuids of the candidates left, to be read only
     * @return host uuid -> reason, for the candidates this VM must not use; empty (or null) for none. An
     * OperationFailureException thrown fails the allocation with its own error
     */
    Map<String, ErrorCode> refuse(VmInstanceInventory vm, String vmOperation, List<String> candidateHostUuids);

    /**
     * Since 1.10. Whether no host may be used without the answer of this filter. true: where it does not answer within
     * its bound, or throws anything but an OperationFailureException, the allocation fails, and the user reads which
     * plugin it was and that an administrator can disable it. A start by high availability goes on without the answer as
     * before: a plugin that hangs must not keep VMs down after a host has failed. Read once, when the plugin loads. An
     * earlier platform does not ask, and no answer removes no host there.
     */
    default boolean mustAnswer() {
        return false;
    }
}
