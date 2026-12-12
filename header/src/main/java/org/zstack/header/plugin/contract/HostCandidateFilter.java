package org.zstack.header.plugin.contract;

import org.zstack.header.plugin.sdk.PluginSdk;
import org.zstack.header.vm.VmInstanceInventory;

import java.util.List;
import java.util.Map;

/**
 * Removes hosts from the candidates of a host allocation: a bean of the plugin that implements this interface (no
 * extension declaration is needed) is asked at each allocation of a host for a VM (create, start, migrate, and the
 * lists of candidate hosts) which of the candidates left by the platform's filters the VM must not use; it runs after
 * all of them. Filters of several plugins run one after another in plugin id order, each seeing the candidates the
 * earlier ones left. By default a management node runs its allocations one after another, so a filter's time is added
 * to every allocation waiting behind it: a filter must answer in milliseconds from what the plugin already holds. A
 * filter runs on a thread of the platform for at most 5 seconds per call; one that throws or does not return within
 * that bound fails the allocation with an error naming the plugin, and so does a filter that refuses every candidate
 * left, with its reasons. A call past the bound is not interrupted, its late answer is ignored, and until it ends the
 * filter's further calls fail at once.
 */
@PluginSdk(since = "1.2")
public interface HostCandidateFilter {
    /**
     * @param vm the VM the host is allocated for, as the allocation sees it, to be read only; for the candidate list
     * of a VM not yet created, a stand-in carrying the requested offering, image and default network
     * @param vmOperation the operation, a VmInstanceConstant.VmOperation name: NewCreate, Start, Migrate, ...
     * @param candidateHostUuids the uuids of the candidates left, to be read only
     * @return host uuid -> reason, for the candidates this VM must not use; empty (or null) for none
     */
    Map<String, String> refuse(VmInstanceInventory vm, String vmOperation, List<String> candidateHostUuids);
}
