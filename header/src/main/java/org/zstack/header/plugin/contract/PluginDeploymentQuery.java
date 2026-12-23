package org.zstack.header.plugin.contract;

import org.zstack.header.core.ReturnValueCompletion;
import org.zstack.header.plugin.sdk.PluginSdk;

import java.util.Collection;
import java.util.List;
import java.util.Map;

/**
 * Tells a feature plugin where its own part does not run. The platform provides the bean; a plugin autowires it into
 * its own beans and gets an instance bound to itself at injection, like RouterPluginCommands, so no argument names the
 * plugin. Since contract 1.8.
 */
@PluginSdk(since = "1.8")
public interface PluginDeploymentQuery {
    String HOST = "host";
    String ROUTER = "router";

    /**
     * @param kind HOST for the plugin's part on KVM hosts, ROUTER for its part on cloud routers
     * @param uuids the hosts or routers asked about
     * @param completion one row for each of them on which the part does not run: uuid, name, state, reason; those on
     * which it runs have none. It fails when the plugin has no part for this kind
     */
    void notRunning(String kind, Collection<String> uuids, ReturnValueCompletion<List<Map<String, String>>> completion);
}
