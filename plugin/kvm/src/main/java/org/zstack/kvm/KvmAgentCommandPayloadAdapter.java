package org.zstack.kvm;

import org.springframework.beans.factory.annotation.Autowired;
import org.zstack.core.plugin.FeaturePluginRuntimeExtensionPoint;
import org.zstack.core.plugin.LoadedFeaturePlugin;
import org.zstack.core.thread.Task;
import org.zstack.core.thread.ThreadFacade;
import org.zstack.header.errorcode.ErrorCode;
import org.zstack.header.errorcode.OperationFailureException;
import org.zstack.header.exception.CloudRuntimeException;
import org.zstack.header.plugin.contract.AgentCommandPayload;
import org.zstack.utils.Utils;
import org.zstack.utils.gson.JSONObjectUtil;
import org.zstack.utils.logging.CLogger;

import java.math.BigDecimal;
import java.net.URI;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.zstack.core.Platform.operr;
import static org.zstack.utils.clouderrorcode.CloudOperationsErrorCode.ORG_ZSTACK_PLUGIN_SDK_10001;

/**
 * Asks the AgentCommandPayload hooks of feature plugins for their data before an agent command of a KVM host is
 * posted, and places each plugin's data at kvmHostAddons.plugins.&lt;plugin id&gt;. The hooks and the paths they list
 * are read when a plugin loads and dropped when it unloads. A hook runs on a thread of the platform for at most the
 * bound; one that throws or runs past it fails the call with an error naming the plugin.
 */
public class KvmAgentCommandPayloadAdapter implements KVMBeforeAsyncJsonPostExtensionPoint, FeaturePluginRuntimeExtensionPoint {
    private static final CLogger logger = Utils.getLogger(KvmAgentCommandPayloadAdapter.class);
    static final long HOOK_BOUND_SECONDS = 5;
    private static final String HOOK = "AgentCommandPayload";

    @Autowired
    private ThreadFacade thdf;

    private final long boundMillis;

    static class Hook {
        final String pluginId;
        final AgentCommandPayload hook;

        Hook(String pluginId, AgentCommandPayload hook) {
            this.pluginId = pluginId;
            this.hook = hook;
        }
    }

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
            listed.put(new Hook(pluginId, h), new ArrayList<>(paths));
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

    // package-private: the tests make errors without the platform's error facade
    ErrorCode error(String fmt, Object... args) {
        return operr(ORG_ZSTACK_PLUGIN_SDK_10001, fmt, args);
    }

    private OperationFailureException failure(Hook hook, String cause) {
        ErrorCode err = error("feature plugin[%s] failed in %s", hook.pluginId, HOOK);
        err.setCause(error("%s", cause));
        return new OperationFailureException(err);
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
            Map<String, Object> data = call(hook, agentPath, hostUuid, JSONObjectUtil.toObject(commandStr, LinkedHashMap.class));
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

    private Map<String, Object> call(Hook hook, String path, String hostUuid, Map<String, Object> command) {
        String what = String.format("%s %s of feature plugin %s for %s", HOOK, hook.hook.getClass().getName(),
                hook.pluginId, path);
        AtomicBoolean late = new AtomicBoolean();
        Future<Map<String, Object>> f = thdf.submit(new Task<Map<String, Object>>() {
            @Override
            public Map<String, Object> call() {
                Map<String, Object> data = hook.hook.payload(path, hostUuid, command);
                if (late.get()) {
                    logger.warn(String.format("%s answered after its bound, the answer is ignored", what));
                }
                return data;
            }

            @Override
            public String getName() {
                return what;
            }
        });
        try {
            return f.get(boundMillis, TimeUnit.MILLISECONDS);
        } catch (TimeoutException e) {
            late.set(true);
            throw failure(hook, String.format("did not finish in %s s",
                    BigDecimal.valueOf(boundMillis, 3).stripTrailingZeros().toPlainString()));
        } catch (ExecutionException e) {
            Throwable cause = e.getCause() == null ? e : e.getCause();
            logger.warn(String.format("%s failed", what), cause);
            throw failure(hook, cause.toString());
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw failure(hook, e.toString());
        }
    }
}
