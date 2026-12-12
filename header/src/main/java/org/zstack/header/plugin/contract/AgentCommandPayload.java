package org.zstack.header.plugin.contract;

import org.zstack.header.plugin.sdk.PluginSdk;

import java.util.List;
import java.util.Map;

/**
 * Sends a feature plugin's data to its kvmagent part with an agent command of a KVM host: a bean of the plugin that
 * implements this interface (no extension declaration is needed) is asked, before the management node posts a command
 * to a path it lists, for the plugin's data for that call. The data is placed at kvmHostAddons.plugins.&lt;plugin id&gt;
 * of the command, where the agent part reads it with sdk.get_payload(cmd, plugin_id). A hook runs on a thread of the
 * platform for at most 5 seconds; a hook that throws or does not return within that bound fails the agent call, and
 * so the operation it belongs to (a VM start fails and is rolled back), with an error naming the plugin. A call past
 * the bound is not interrupted, and its late answer is ignored.
 */
@PluginSdk(since = "1.2")
public interface AgentCommandPayload {
    /**
     * @return the agent paths this hook adds data to, exactly as the platform's constants name them (for a VM start
     * KVMConstant.KVM_START_VM_PATH, "/vm/start"); read once, when the plugin loads: a hook that throws here or
     * returns null fails the load
     */
    List<String> paths();

    /**
     * @param path one of paths()
     * @param hostUuid the uuid of the host the command goes to
     * @param command a copy of the command's body, which the hook may read; changing it changes nothing
     * @return the plugin's data for this call, made of values JSON can carry (maps, lists, strings, numbers,
     * booleans), or null for none
     */
    Map<String, Object> payload(String path, String hostUuid, Map<String, Object> command);
}
