package org.zstack.header.plugin.contract;

import org.zstack.header.core.ReturnValueCompletion;
import org.zstack.header.plugin.sdk.PluginSdk;

import java.util.Map;

/**
 * Sends a feature plugin's own commands to its program on a cloud router: a POST of JSON to /plugin/&lt;plugin
 * id&gt;/&lt;operation&gt;, which zvr forwards to the program within 30 seconds. The platform provides the bean; a plugin
 * autowires it. caller is the plugin's own object (usually this): the plugin id is taken from its class, never from
 * an argument, so a plugin reaches only its own program. A command fails when the plugin is not running on that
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
    void post(Object caller, String routerUuid, String operation, String json, ReturnValueCompletion<String> completion);

    /**
     * Like post, then to the router's HA peer if it has one. The answer maps each router uuid to its answer; it fails
     * if either router fails, naming it.
     */
    void postWithPeer(Object caller, String routerUuid, String operation, String json,
                      ReturnValueCompletion<Map<String, String>> completion);
}
