package org.zstack.core.plugin;

import org.springframework.beans.factory.annotation.Autowired;
import org.zstack.core.thread.ThreadFacade;
import org.zstack.header.errorcode.OperationFailureException;
import org.zstack.header.plugin.contract.CheckDecider;
import org.zstack.header.plugin.contract.CheckDecider.Decision;
import org.zstack.utils.Utils;
import org.zstack.utils.logging.CLogger;

import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.TimeUnit;
import java.util.function.Supplier;

/** One provider per explicitly named platform check. No provider means the original check runs. */
public class DeclaredCheck implements FeaturePluginRuntimeExtensionPoint {
    private static final CLogger logger = Utils.getLogger(DeclaredCheck.class);
    // Keep the original published names for source compatibility. Business modules
    // declare the actual points in the platform context, never in a plugin context.
    public static final String SLB_CIDR_OVERLAP = "slb.cidrOverlap";
    public static final String VM_OWNER_SECURITY_GROUP = "vm.ownerChange.securityGroupPermission";

    public static final class Point {
        private final String name;
        private final int contractMinor;

        public Point(String name) {
            this(name, 0);
        }

        /** @param contractMinor of the contract 1.x that brought the check, when that is later than CheckDecider */
        public Point(String name, int contractMinor) {
            if (name == null || name.isEmpty() || !name.equals(name.trim())) {
                throw new IllegalArgumentException("missing or malformed check name");
            }
            this.name = name;
            this.contractMinor = contractMinor;
        }
    }

    private Map<String, Integer> points = Collections.emptyMap();

    @Autowired(required = false)
    void setPoints(List<Point> declared) {
        Map<String, Integer> names = new HashMap<>();
        for (Point point : declared) {
            if (names.put(point.name, point.contractMinor) != null) {
                throw new IllegalArgumentException("duplicate platform check: " + point.name);
            }
        }
        points = Collections.unmodifiableMap(names);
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
            Integer minor = points.get(id);
            if (minor == null) {
                throw new IllegalArgumentException("unknown declared check: " + id);
            }
            plugin.requireContractMinor(minor, "check " + id);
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
        if (decision != Decision.ALLOW) {
            return false;
        }
        logger.info(String.format("feature plugin[%s] waives the check %s for %s", hook.owner.getId(), id, context));
        return true;
    }

    /**
     * allows(), for a check that has refused already: any answer but ALLOW, a throw and no answer in time leave the
     * refusal of the platform as it is.
     */
    public boolean waives(String id, Supplier<Map<String, String>> facts) {
        if (!hasProvider(id)) {
            return false;
        }
        Map<String, String> context = facts.get();
        try {
            return allows(id, context);
        } catch (OperationFailureException e) {
            logger.warn(String.format("the check %s refuses %s: %s", id, context, e.getErrorCode().getDetails()));
            return false;
        }
    }
}
