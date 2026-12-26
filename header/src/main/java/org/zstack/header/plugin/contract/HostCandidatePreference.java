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
    /** The kind of a preference for a place, such as the cluster the VM comes from. */
    String LOCATION = "location";
    /** The kind of a preference for the hosts with the most room. */
    String LOAD = "load";

    /**
     * Since contract 1.8 the only form; the one without cpuNum is gone.
     *
     * @param purpose ALLOCATE or HA_START
     * @param cpuNum the requested vCPU count, zero when unavailable
     * @param hostClusters read-only candidate host UUID to cluster UUID map in the current order
     * @return UUIDs to prefer within this tier, or null or empty for no preference
     */
    Set<String> prefer(String vmUuid, String vmClusterUuid, String vmOperation, String purpose,
                       long memoryBytes, int cpuNum, Map<String, String> hostClusters);

    /**
     * Since 1.6. Opt in to a separate first tier for subsequent platform sort steps.
     * Other candidates remain available if reservation in that tier fails.
     */
    default boolean preferAsTier() {
        return false;
    }

    /**
     * Since 1.10. The platform sets the order by the kind, not the plugins: LOCATION first, then the preferences
     * without a kind (or with one the platform does not know), LOAD last, and in plugin id order within each. Read once,
     * when the plugin loads. An earlier platform does not ask and keeps the plugin id order.
     *
     * @return LOCATION, LOAD or null
     */
    default String kind() {
        return null;
    }
}
