package org.zstack.header.plugin.contract;

import org.zstack.header.core.ReturnValueCompletion;
import org.zstack.header.plugin.sdk.PluginSdk;

import java.util.Map;

/**
 * Sends a feature plugin's own commands to its program on a cloud router: a POST of JSON to /plugin/&lt;plugin
 * id&gt;/&lt;operation&gt;, which zvr forwards to the program within 30 seconds. The platform provides the bean; a plugin
 * autowires it into its own beans and gets an instance bound to itself at injection, so no argument names the plugin
 * and a plugin reaches only its own program. A command fails when the plugin is not running on that
 * router (not installed there, refused, failed or stopped on an HA backup). A command body travels in clear, as every
 * router command does: send no secret.
 */
@PluginSdk(since = "1.7")
public interface RouterPluginCommands {
    /**
     * @param operation [A-Za-z0-9][A-Za-z0-9_-]{0,63}
     * @param json a JSON body of at most 64 KiB
     * @param completion the program's JSON answer, or "" for none
     */
    void post(String routerUuid, String operation, String json, ReturnValueCompletion<String> completion);

    /**
     * Like post, to the router and its HA peer if it has one, both at once. The answer maps each router uuid to its
     * answer; it fails if either router fails, naming the outcome on each.
     */
    void postWithPeer(String routerUuid, String operation, String json,
                      ReturnValueCompletion<Map<String, String>> completion);
}
