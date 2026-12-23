package org.zstack.core.plugin;

import org.springframework.beans.factory.annotation.Autowired;
import org.zstack.core.thread.ThreadFacade;
import org.zstack.header.errorcode.OperationFailureException;
import org.zstack.header.plugin.contract.CheckDecider;
import org.zstack.header.plugin.contract.CheckDecider.Decision;

import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.TimeUnit;

/** One provider per explicitly named platform check. No provider means the original check runs. */
public class DeclaredCheck implements FeaturePluginRuntimeExtensionPoint {
    // Keep the original published names for source compatibility. Business modules
    // declare the actual points in the platform context, never in a plugin context.
    public static final String SLB_CIDR_OVERLAP = "slb.cidrOverlap";
    public static final String VM_OWNER_SECURITY_GROUP = "vm.ownerChange.securityGroupPermission";

    public static final class Point {
        private final String name;

        public Point(String name) {
            if (name == null || name.isEmpty() || !name.equals(name.trim())) {
                throw new IllegalArgumentException("missing or malformed check name");
            }
            this.name = name;
        }
    }

    private Set<String> points = Collections.emptySet();

    @Autowired(required = false)
    void setPoints(List<Point> declared) {
        Set<String> names = new HashSet<>();
        for (Point point : declared) {
            if (!names.add(point.name)) {
                throw new IllegalArgumentException("duplicate platform check: " + point.name);
            }
        }
        points = Collections.unmodifiableSet(names);
    }

    @Autowired
    ThreadFacade thdf;
    FeaturePluginHookCalls calls = new FeaturePluginHookCalls("CheckDecider", FeaturePluginHookCalls.CONCURRENT_CALLS);
    private final long boundMillis;
    private long loads;
    private volatile Map<String, Hook> hooks = Collections.emptyMap();

    private static final class Hook {
        final LoadedFeaturePlugin owner;
        final CheckDecider decider;
        final String key;

        Hook(LoadedFeaturePlugin owner, CheckDecider decider, long load) {
            this.owner = owner;
            this.decider = decider;
            this.key = owner.getId() + "-" + load;
        }
    }

    public DeclaredCheck() {
        this(TimeUnit.SECONDS.toMillis(5));
    }

    DeclaredCheck(long boundMillis) {
        this.boundMillis = boundMillis;
    }

    @Override
    public synchronized void featurePluginLoaded(LoadedFeaturePlugin plugin) {
        Map<String, CheckDecider> beans = plugin.getApplicationContext().getBeansOfType(CheckDecider.class);
        if (beans.isEmpty()) {
            return;
        }
        Map<String, Hook> next = new HashMap<>(hooks);
        beans.forEach((id, decider) -> {
            if (!points.contains(id)) {
                throw new IllegalArgumentException("unknown declared check: " + id);
            }
            Hook other = next.get(id);
            if (other != null) {
                throw new IllegalStateException("check " + id + " already provided by " + other.owner.getId());
            }
            next.put(id, new Hook(plugin, decider, ++loads));
        });
        hooks = Collections.unmodifiableMap(next);
    }

    @Override
    public synchronized void featurePluginUnloading(LoadedFeaturePlugin plugin) {
        Map<String, Hook> next = new HashMap<>(hooks);
        if (next.values().removeIf(h -> h.owner == plugin)) {
            hooks = Collections.unmodifiableMap(next);
        }
    }

    public boolean hasProvider(String id) {
        return hooks.containsKey(id);
    }

    /** True waives this check only. An unloaded provider cannot waive a check with a late answer. */
    public boolean allows(String id, Map<String, String> context) {
        Hook hook = hooks.get(id);
        if (hook == null) {
            return false;
        }
        Decision decision = calls.call(thdf, hook.owner.getId(), hook.key, id, () -> hooks.get(id) == hook,
                boundMillis, () -> Objects.requireNonNull(hook.decider.decide(Collections.unmodifiableMap(context)),
                        "missing decision for " + id));
        if (hooks.get(id) != hook) {
            return false;
        }
        if (decision == Decision.DENY) {
            throw new OperationFailureException(calls.failure(hook.owner.getId(), "denied " + id));
        }
        return decision == Decision.ALLOW;
    }
}
