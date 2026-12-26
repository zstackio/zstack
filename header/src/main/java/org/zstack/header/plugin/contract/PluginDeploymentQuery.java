package org.zstack.header.plugin.contract;

import org.zstack.header.core.ReturnValueCompletion;
import org.zstack.header.plugin.sdk.PluginSdk;

import java.util.Collection;
import java.util.List;
import java.util.Map;

/**
 * Tells a feature plugin where its own part does not run, and which version of it each host runs. The platform provides
 * the bean; a plugin autowires it into its own beans and gets an instance bound to itself at injection, like
 * RouterPluginCommands, so no argument names the plugin. Since contract 1.8.
 */
@PluginSdk(since = "1.8")
public interface PluginDeploymentQuery {
    String HOST = "host";
    String ROUTER = "router";

    /**
     * @param kind HOST for the plugin's part on KVM hosts, ROUTER for its part on cloud routers
     * @param uuids the hosts or routers asked about
     * @param completion one row for each of them on which the part is not known to run: uuid, name (where it is known),
     * state and reason. state is Refused (it cannot take the plugin or refused it), Failed (the part did not load or
     * ended, or a router did not confirm it), Waiting (not connected, not answered yet, or its management node has not
     * reported) or Unbound (a router never reached, a host other than a KVM host, an unknown uuid). No row means that
     * the part runs there; so one that refused an update and keeps the version before has none, nor has an HA backup
     * whose program is stopped on purpose. Decide by state, reason is a text to show. The answer comes on another
     * thread, for routers after the other management nodes have answered. It fails when the plugin has no part for this
     * kind or the states cannot be read
     */
    void notRunning(String kind, Collection<String> uuids, ReturnValueCompletion<List<Map<String, String>>> completion);

    /**
     * Since 1.10.
     *
     * @param hostUuids the hosts asked about
     * @param completion one row for each of them: uuid, name (where it is known), state, version, wantedVersion and
     * reason. state is Loaded where the wanted version runs, otherwise as in notRunning. version is the one that runs:
     * absent where none runs or where it is not known, as on a host that is not connected; a host that refused an
     * update has the version before. wantedVersion is the installed one, reason is absent for Loaded. The answer comes
     * and fails as that of notRunning
     */
    void hostVersions(Collection<String> hostUuids, ReturnValueCompletion<List<Map<String, String>>> completion);
}
