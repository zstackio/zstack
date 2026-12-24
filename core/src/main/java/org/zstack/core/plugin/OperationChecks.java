package org.zstack.core.plugin;

import org.springframework.beans.factory.annotation.Autowired;
import org.zstack.core.thread.ThreadFacade;
import org.zstack.header.errorcode.ErrorCode;
import org.zstack.header.errorcode.OperationFailureException;
import org.zstack.header.plugin.contract.OperationCheck;
import org.zstack.utils.Utils;
import org.zstack.utils.logging.CLogger;

import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.concurrent.TimeUnit;
import java.util.function.BooleanSupplier;
import java.util.function.Supplier;

import static org.zstack.header.plugin.contract.OperationCheck.*;

/** Several plugins can independently refuse a platform operation. No extension can waive it. */
public class OperationChecks implements FeaturePluginRuntimeExtensionPoint {
    private static final CLogger logger = Utils.getLogger(OperationChecks.class);
    private static final List<String> OPERATIONS = Arrays.asList(VM_CREATE, VM_START, VM_STOP, VM_REBOOT,
            VM_DESTROY, VM_ATTACH_VOLUME, VM_DETACH_VOLUME, VOLUME_CREATE, VOLUME_DELETE,
            SNAPSHOT_CREATE, SNAPSHOT_REVERT, VM_MIGRATE);
    private static final List<String> OPERATIONS_SINCE_9 = Arrays.asList(JOB_START, SNAPSHOT_DELETE, VM_EXPUNGE,
            VOLUME_EXPUNGE);
    // it waits in one of the few threads that start all scheduled jobs
    private static final long JOB_START_BOUND_MILLIS = TimeUnit.SECONDS.toMillis(5);

    @Autowired
    ThreadFacade thdf;
    FeaturePluginHookCalls calls = new FeaturePluginHookCalls("OperationCheck", FeaturePluginHookCalls.CONCURRENT_CALLS);
    private final long boundMillis;
    private long loads;
    private volatile Map<String, Map<String, Hook>> hooks = Collections.emptyMap();

    private static final class Hook {
        final LoadedFeaturePlugin owner;
        final OperationCheck bean;
        final String key;

        Hook(LoadedFeaturePlugin owner, OperationCheck bean, String operation, long load) {
            this.owner = owner;
            this.bean = bean;
            this.key = owner.getId() + "-" + operation + "-" + load;
        }
    }

    public OperationChecks() {
        this(TimeUnit.SECONDS.toMillis(30));
    }

    OperationChecks(long boundMillis) {
        this.boundMillis = boundMillis;
    }

    @Override
    public synchronized void featurePluginLoaded(LoadedFeaturePlugin plugin) {
        Map<String, OperationCheck> beans = plugin.getApplicationContext().getBeansOfType(OperationCheck.class);
        if (beans.isEmpty()) {
            return;
        }
        plugin.requireContractMinor(8, OperationCheck.class);
        Map<String, Map<String, Hook>> next = new HashMap<>(hooks);
        beans.forEach((operation, bean) -> {
            if (OPERATIONS_SINCE_9.contains(operation)) {
                plugin.requireContractMinor(9, "operation check " + operation);
            } else if (!OPERATIONS.contains(operation)) {
                throw new IllegalArgumentException("unknown plugin operation check: " + operation);
            }
            Map<String, Hook> checks = new TreeMap<>(next.getOrDefault(operation, Collections.emptyMap()));
            if (checks.putIfAbsent(plugin.getId(), new Hook(plugin, bean, operation, ++loads)) != null) {
                throw new IllegalStateException("duplicate operation check for " + plugin.getId());
            }
            next.put(operation, checks);
        });
        hooks = next;
    }

    @Override
    public synchronized void featurePluginUnloading(LoadedFeaturePlugin plugin) {
        Map<String, Map<String, Hook>> next = new HashMap<>(hooks);
        hooks.forEach((operation, checks) -> {
            Hook check = checks.get(plugin.getId());
            if (check != null && check.owner == plugin) {
                Map<String, Hook> remaining = new TreeMap<>(checks);
                remaining.remove(plugin.getId());
                if (remaining.isEmpty()) {
                    next.remove(operation);
                } else {
                    next.put(operation, remaining);
                }
            }
        });
        hooks = next;
    }

    public boolean hasChecks(String operation) {
        return hooks.containsKey(operation);
    }

    public ErrorCode check(String operation, Supplier<Map<String, String>> facts) {
        Map<String, Hook> checks = hooks.get(operation);
        if (checks == null) {
            return null;
        }
        Map<String, String> context = Collections.unmodifiableMap(new HashMap<>(facts.get()));
        String forWhat = String.format("for %s of %s", operation, context);
        long bound = JOB_START.equals(operation) ? Math.min(boundMillis, JOB_START_BOUND_MILLIS) : boundMillis;
        for (Hook hook : checks.values()) {
            String id = hook.owner.getId();
            BooleanSupplier current = () -> hooks.getOrDefault(operation, Collections.emptyMap()).get(id) == hook;
            try {
                // a check that gives no answer in time refuses nothing
                ErrorCode refusal = calls.callOrPass(thdf, id, hook.key, forWhat, current, bound, () -> {
                    try {
                        ErrorCode error = hook.bean.refuse(context);
                        return error == null ? null : calls.refusal(id, error);
                    } catch (OperationFailureException e) {
                        return calls.refusal(id, e.getErrorCode());
                    }
                });
                if (refusal != null && current.getAsBoolean()) {
                    logger.info(String.format("feature plugin[%s] refuses %s of %s: %s", id, operation, context,
                            refusal.getReadableDetails()));
                    return refusal;
                }
            } catch (OperationFailureException denied) {
                if (current.getAsBoolean()) {
                    return denied.getErrorCode();
                }
            }
        }
        return null;
    }
}
