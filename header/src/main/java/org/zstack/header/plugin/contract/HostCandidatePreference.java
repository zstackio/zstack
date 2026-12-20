package org.zstack.header.plugin.contract;

import org.zstack.header.plugin.sdk.PluginSdk;

import java.util.Map;
import java.util.Set;

/**
 * A soft preference within the platform's current placement tier. All candidates remain eligible.
 * Answer from local data. The platform can ignore a failed, late or invalid answer.
 */
@PluginSdk(since = "1.4")
public interface HostCandidatePreference {
    /**
     * @param purpose ALLOCATE or HA_START
     * @param hostClusters read-only candidate host UUID to cluster UUID map in the current order
     * @return UUIDs to prefer within this tier, or null or empty for no preference
     */
    Set<String> prefer(String vmUuid, String vmClusterUuid, String vmOperation, String purpose,
                       long memoryBytes, Map<String, String> hostClusters);

    /**
     * Since 1.5. The requested vCPU count is zero when unavailable. Existing preferences
     * continue to receive the original callback.
     */
    default Set<String> prefer(String vmUuid, String vmClusterUuid, String vmOperation, String purpose,
                               long memoryBytes, int cpuNum, Map<String, String> hostClusters) {
        return prefer(vmUuid, vmClusterUuid, vmOperation, purpose, memoryBytes, hostClusters);
    }

    /**
     * Since 1.6. Opt in to a separate first tier for subsequent platform sort steps.
     * Other candidates remain available if reservation in that tier fails.
     */
    default boolean preferAsTier() {
        return false;
    }
}
