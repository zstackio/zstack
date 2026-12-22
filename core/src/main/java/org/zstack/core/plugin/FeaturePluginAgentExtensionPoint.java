package org.zstack.core.plugin;

import java.io.File;
import java.util.Collections;
import java.util.List;
import java.util.Map;

/**
 * Implemented by a hypervisor module that deploys the agent parts of feature plugins to its hosts.
 */
public interface FeaturePluginAgentExtensionPoint {
    /**
     * The agent parts of feature plugins on this management node changed while it keeps running: deploy them to
     * the hosts it manages now. A management node that restarts instead finds its agent module changed on boot
     * and reconnects its hosts then.
     */
    void agentPartsChanged();

    /**
     * A plugin package was uploaded: install the system packages its agent part depends on, in the background, so
     * that installing the plugin later does not wait for them.
     */
    default void packageAdded(String pluginId, String sha256, File pkg) {
    }

    /**
     * @return plugin id -&gt; the hosts that do not run the plugin's current agent part, read from the database:
     * {hostUuid, hostName, state, version, reason}; state is Waiting (it gets the agent part when it connects),
     * Refused or Failed (with the reason, and the version the host still runs if any)
     */
    default Map<String, List<Map<String, String>>> deployingHosts() {
        return Collections.emptyMap();
    }

    /**
     * Outstanding router deliveries keyed by plugin id, with pluginSha for deployments or pluginId for removals.
     *
     * @param problemsByNode uuid of each management node that answered -&gt; its routerProblems()
     */
    default Map<String, List<Map<String, String>>> deployingRouters(
            Map<String, Map<String, Map<String, Map<String, String>>>> problemsByNode) {
        return Collections.emptyMap();
    }

    /**
     * From memory: router uuid -&gt; plugin id -&gt; {state, reason}, what the routers this management node manages last
     * reported of plugins that do not run as they should. A router without a problem has an empty entry, one this node
     * has not heard from has none.
     */
    default Map<String, Map<String, Map<String, String>>> routerProblems() {
        return Collections.emptyMap();
    }

    /** Latest in-memory health snapshots for connected hosts, keyed by plugin id. */
    default Map<String, List<Map<String, String>>> hostHealth() {
        return Collections.emptyMap();
    }
}
