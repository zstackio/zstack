package org.zstack.kvm;

import org.springframework.beans.factory.annotation.Autowired;
import org.zstack.core.plugin.FeaturePluginHookCalls;
import org.zstack.core.plugin.FeaturePluginRuntimeExtensionPoint;
import org.zstack.core.plugin.LoadedFeaturePlugin;
import org.zstack.core.thread.ThreadFacade;
import org.zstack.header.exception.CloudRuntimeException;
import org.zstack.header.plugin.contract.AgentCommandPayload;
import org.zstack.utils.gson.JSONObjectUtil;

import java.net.URI;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Asks the AgentCommandPayload hooks of feature plugins for their data before an agent command of a KVM host is
 * posted, and places each plugin's data at kvmHostAddons.plugins.&lt;plugin id&gt;. The hooks and the paths they list
 * are read when a plugin loads and dropped when it unloads. A hook runs on a thread of the platform for at most the
 * bound; one that throws or runs past it fails the call with an error naming the plugin, and while a call of a hook
 * runs past its bound, the hook's next calls fail at once (FeaturePluginHookCalls).
 */
public class KvmAgentCommandPayloadAdapter implements KVMBeforeAsyncJsonPostExtensionPoint, FeaturePluginRuntimeExtensionPoint {
    static final long HOOK_BOUND_SECONDS = 5;
    private static final String HOOK = "AgentCommandPayload";

    @Autowired
    private ThreadFacade thdf;

    private final long boundMillis;
    // package-private: the tests make errors without the platform's error facade
    FeaturePluginHookCalls calls = new FeaturePluginHookCalls(HOOK, FeaturePluginHookCalls.CONCURRENT_CALLS);

    static class Hook {
        final String pluginId;
        final AgentCommandPayload hook;
        // names the hook's queue and marks: one per hook and per load of its plugin
        final String key;

        Hook(String pluginId, AgentCommandPayload hook, long load) {
            this.pluginId = pluginId;
            this.hook = hook;
            this.key = String.format("%s-%s-%s", pluginId, hook.getClass().getName(), load);
        }
    }

    private final AtomicLong loads = new AtomicLong();

    // plugin id -> its hooks -> the paths each lists; changed only by the loader's thread
    private final Map<String, Map<Hook, List<String>>> byPlugin = new TreeMap<>();
    // agent path -> the hooks listing it, by plugin id, rebuilt from byPlugin at each change
    private volatile Map<String, List<Hook>> byPath = Collections.emptyMap();

    public KvmAgentCommandPayloadAdapter() {
        this(TimeUnit.SECONDS.toMillis(HOOK_BOUND_SECONDS));
    }

    KvmAgentCommandPayloadAdapter(long boundMillis) {
        this.boundMillis = boundMillis;
    }

    synchronized void add(String pluginId, Collection<AgentCommandPayload> hooks) {
        Map<Hook, List<String>> listed = new LinkedHashMap<>();
        for (AgentCommandPayload h : hooks) {
            List<String> paths;
            try {
                paths = h.paths();
            } catch (Throwable t) {
                throw new CloudRuntimeException(String.format("%s %s of feature plugin %s failed to list its paths: %s",
                        HOOK, h.getClass().getName(), pluginId, t), t);
            }
            if (paths == null) {
                throw new CloudRuntimeException(String.format("%s %s of feature plugin %s lists no paths (null)",
                        HOOK, h.getClass().getName(), pluginId));
            }
            listed.put(new Hook(pluginId, h, loads.incrementAndGet()), new ArrayList<>(paths));
        }
        if (listed.isEmpty()) {
            return;
        }
        byPlugin.put(pluginId, listed);
        rebuild();
    }

    synchronized void remove(String pluginId) {
        if (byPlugin.remove(pluginId) != null) {
            rebuild();
        }
    }

    private void rebuild() {
        Map<String, List<Hook>> table = new HashMap<>();
        byPlugin.values().forEach(hooks -> hooks.forEach((hook, paths) -> paths.forEach(p ->
                table.computeIfAbsent(p, k -> new ArrayList<>()).add(hook))));
        byPath = table;
    }

    @Override
    public void featurePluginLoaded(LoadedFeaturePlugin plugin) {
        add(plugin.getId(), plugin.getApplicationContext().getBeansOfType(AgentCommandPayload.class).values());
    }

    @Override
    public void featurePluginUnloading(LoadedFeaturePlugin plugin) {
        remove(plugin.getId());
    }

    @Override
    public LinkedHashMap kvmBeforeAsyncJsonPostExtensionPoint(String path, LinkedHashMap commandMap, Map header) {
        // path is the command's URL
        String agentPath = URI.create(path).getPath();
        List<Hook> hooks = byPath.get(agentPath);
        if (hooks == null || hooks.isEmpty()) {
            return new LinkedHashMap();
        }
        String hostUuid = (String) header.get(KVMConstant.PLUGIN_HOOK_HOST_UUID);
        String commandStr = JSONObjectUtil.toJsonString(commandMap);
        Map<String, Object> plugins = new LinkedHashMap<>();
        for (Hook hook : hooks) {
            Map<String, Object> command = JSONObjectUtil.toObject(commandStr, LinkedHashMap.class);
            Map<String, Object> data = calls.call(thdf, hook.pluginId, hook.key,
                    String.format("for %s on host[uuid:%s]", agentPath, hostUuid),
                    // unloaded while the call waited for its turn
                    () -> byPath.getOrDefault(agentPath, Collections.emptyList()).contains(hook),
                    boundMillis, () -> hook.hook.payload(agentPath, hostUuid, command));
            if (data == null) {
                continue;
            }
            // two hooks of one plugin on one path: their data is merged, the later hook's keys win
            Map<String, Object> merged = (Map<String, Object>) plugins.computeIfAbsent(hook.pluginId, k -> new LinkedHashMap<>());
            merged.putAll(data);
        }
        LinkedHashMap ret = new LinkedHashMap();
        if (!plugins.isEmpty()) {
            ret.put("plugins", plugins);
        }
        return ret;
    }
}
