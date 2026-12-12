package org.zstack.compute.allocator;

import org.springframework.beans.factory.annotation.Autowired;
import org.zstack.core.plugin.FeaturePluginHookCalls;
import org.zstack.core.plugin.FeaturePluginRuntimeExtensionPoint;
import org.zstack.core.plugin.LoadedFeaturePlugin;
import org.zstack.core.thread.ThreadFacade;
import org.zstack.header.allocator.HostAllocatorFilterExtensionPoint;
import org.zstack.header.allocator.HostAllocatorSpec;
import org.zstack.header.errorcode.OperationFailureException;
import org.zstack.header.host.HostVO;
import org.zstack.header.plugin.contract.HostCandidateFilter;

import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import java.util.stream.Collectors;

/**
 * Asks the HostCandidateFilters of feature plugins, in plugin id order, which of the candidates of a host allocation
 * the VM must not use, and removes them. Declared with an order lower than every platform filter's, it runs after
 * them. The filters are read when a plugin loads and dropped when it unloads. A filter runs on a thread of the platform
 * for at most the bound; one that throws or runs past it fails the allocation with an error naming the plugin
 * (FeaturePluginHookCalls), and so does one that refuses every candidate left: the adapter throws with the plugin's
 * reasons rather than return an empty list, which FilterFlow would answer with a generic error naming no plugin.
 */
public class HostCandidateFilterAdapter implements HostAllocatorFilterExtensionPoint, FeaturePluginRuntimeExtensionPoint {
    static final long HOOK_BOUND_SECONDS = 5;
    // the refused hosts named in the error of a filter that left none
    static final int LISTED_HOSTS = 5;

    @Autowired
    private ThreadFacade thdf;

    private final long boundMillis;
    // package-private: the tests make errors without the platform's error facade
    FeaturePluginHookCalls calls = new FeaturePluginHookCalls("HostCandidateFilter");

    static class Hook {
        final String pluginId;
        final HostCandidateFilter filter;
        // names the hook's queue and marks: one per hook and per load of its plugin
        final String key;

        Hook(String pluginId, HostCandidateFilter filter, long load) {
            this.pluginId = pluginId;
            this.filter = filter;
            this.key = String.format("%s-%s-%s", pluginId, filter.getClass().getName(), load);
        }
    }

    private final AtomicLong loads = new AtomicLong();
    // plugin id -> its filters; changed only by the loader's thread
    private final Map<String, List<Hook>> byPlugin = new TreeMap<>();
    // all filters in plugin id order, rebuilt from byPlugin at each change
    private volatile List<Hook> hooks = Collections.emptyList();

    public HostCandidateFilterAdapter() {
        this(TimeUnit.SECONDS.toMillis(HOOK_BOUND_SECONDS));
    }

    HostCandidateFilterAdapter(long boundMillis) {
        this.boundMillis = boundMillis;
    }

    synchronized void add(String pluginId, Collection<HostCandidateFilter> filters) {
        if (filters.isEmpty()) {
            return;
        }
        byPlugin.put(pluginId, filters.stream().map(f -> new Hook(pluginId, f, loads.incrementAndGet()))
                .collect(Collectors.toList()));
        rebuild();
    }

    synchronized void remove(String pluginId) {
        if (byPlugin.remove(pluginId) != null) {
            rebuild();
        }
    }

    private void rebuild() {
        List<Hook> all = new ArrayList<>();
        byPlugin.values().forEach(all::addAll);
        hooks = Collections.unmodifiableList(all);
    }

    @Override
    public void featurePluginLoaded(LoadedFeaturePlugin plugin) {
        add(plugin.getId(), plugin.getApplicationContext().getBeansOfType(HostCandidateFilter.class).values());
    }

    @Override
    public void featurePluginUnloading(LoadedFeaturePlugin plugin) {
        remove(plugin.getId());
    }

    @Override
    public List<HostVO> filterHostCandidates(List<HostVO> candidates, HostAllocatorSpec spec) {
        List<Hook> current = hooks;
        List<HostVO> left = candidates;
        for (Hook hook : current) {
            List<String> uuids = Collections.unmodifiableList(left.stream().map(HostVO::getUuid).collect(Collectors.toList()));
            String vmUuid = spec.getVmInstance() == null ? null : spec.getVmInstance().getUuid();
            Map<String, String> refused = calls.call(thdf, hook.pluginId, hook.key,
                    String.format("for vm[uuid:%s] (%s)", vmUuid, spec.getVmOperation()),
                    // unloaded while the call waited for its turn
                    () -> hooks.contains(hook),
                    boundMillis, () -> hook.filter.refuse(spec.getVmInstance(), spec.getVmOperation(), uuids));
            if (refused == null || refused.isEmpty()) {
                continue;
            }
            List<HostVO> kept = left.stream().filter(h -> !refused.containsKey(h.getUuid())).collect(Collectors.toList());
            if (kept.isEmpty()) {
                throw new OperationFailureException(calls.failure(hook.pluginId, leftNoHost(uuids, refused)));
            }
            left = kept;
        }
        return left;
    }

    private static String leftNoHost(List<String> uuids, Map<String, String> refused) {
        List<String> reasons = uuids.stream().limit(LISTED_HOSTS)
                .map(u -> String.format("%s: %s", u, refused.get(u))).collect(Collectors.toList());
        if (uuids.size() > LISTED_HOSTS) {
            reasons.add(String.format("and %d more", uuids.size() - LISTED_HOSTS));
        }
        return "left no host: " + String.join("; ", reasons);
    }

    @Override
    public String filterErrorReason() {
        // not reached: a filter that leaves no host fails the allocation with its own error
        return "a feature plugin's HostCandidateFilter left no host";
    }
}
