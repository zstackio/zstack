package org.zstack.compute.vm;

import org.springframework.beans.factory.annotation.Autowired;
import org.zstack.core.asyncbatch.While;
import org.zstack.core.plugin.FeaturePluginHookCalls;
import org.zstack.core.plugin.FeaturePluginRuntimeExtensionPoint;
import org.zstack.core.plugin.LoadedFeaturePlugin;
import org.zstack.core.thread.ThreadFacade;
import org.zstack.header.core.Completion;
import org.zstack.header.core.WhileDoneCompletion;
import org.zstack.header.errorcode.ErrorCode;
import org.zstack.header.errorcode.ErrorCodeList;
import org.zstack.header.errorcode.OperationFailureException;
import org.zstack.header.plugin.contract.VmMigrationCheck;
import org.zstack.header.vm.VmInstanceInventory;
import org.zstack.header.vm.VmInstanceMigrateExtensionPoint;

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
 * Calls the VmMigrationChecks of feature plugins before a live migration starts, one after another in plugin id order,
 * and refuses the migration at the first that fails. The checks are read when a plugin loads and dropped when it
 * unloads. A check runs on a thread of the platform; one that throws or has not answered within the bound refuses the
 * migration with an error naming the plugin, and until its late answer the check's next calls fail at once
 * (FeaturePluginHookCalls).
 */
public class VmMigrationCheckAdapter implements VmInstanceMigrateExtensionPoint, FeaturePluginRuntimeExtensionPoint {
    static final long HOOK_BOUND_SECONDS = 30;

    @Autowired
    private ThreadFacade thdf;

    private final long boundMillis;
    // package-private: the tests make errors without the platform's error facade
    FeaturePluginHookCalls calls = new FeaturePluginHookCalls("VmMigrationCheck");

    static class Hook {
        final String pluginId;
        final VmMigrationCheck check;
        // names the hook's queue and marks: one per hook and per load of its plugin
        final String key;

        Hook(String pluginId, VmMigrationCheck check, long load) {
            this.pluginId = pluginId;
            this.check = check;
            this.key = String.format("%s-%s-%s", pluginId, check.getClass().getName(), load);
        }
    }

    private final AtomicLong loads = new AtomicLong();
    // plugin id -> its checks; changed only by the loader's thread
    private final Map<String, List<Hook>> byPlugin = new TreeMap<>();
    // all checks in plugin id order, rebuilt from byPlugin at each change
    private volatile List<Hook> hooks = Collections.emptyList();

    public VmMigrationCheckAdapter() {
        this(TimeUnit.SECONDS.toMillis(HOOK_BOUND_SECONDS));
    }

    VmMigrationCheckAdapter(long boundMillis) {
        this.boundMillis = boundMillis;
    }

    synchronized void add(String pluginId, Collection<VmMigrationCheck> checks) {
        if (checks.isEmpty()) {
            return;
        }
        byPlugin.put(pluginId, checks.stream().map(c -> new Hook(pluginId, c, loads.incrementAndGet()))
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
        add(plugin.getId(), plugin.getApplicationContext().getBeansOfType(VmMigrationCheck.class).values());
    }

    @Override
    public void featurePluginUnloading(LoadedFeaturePlugin plugin) {
        remove(plugin.getId());
    }

    @Override
    public void preMigrateVm(VmInstanceInventory inv, String destHostUuid, Completion completion) {
        List<Hook> current = hooks;
        if (current.isEmpty()) {
            completion.success();
            return;
        }
        String forWhat = String.format("for vm[uuid:%s] to host[uuid:%s]", inv.getUuid(), destHostUuid);
        new While<>(current).each((hook, com) -> calls.call(thdf, hook.pluginId, hook.key, forWhat,
                // unloaded while the call waited for its turn
                () -> hooks.contains(hook),
                boundMillis, c -> {
                    // a throw as the exception, not as this woven lambda (FeaturePluginHookCalls.cause)
                    try {
                        hook.check.check(inv, destHostUuid, c);
                    } catch (OperationFailureException e) {
                        throw e;
                    } catch (Throwable t) {
                        throw new OperationFailureException(calls.cause(t, hook.pluginId, hook.key, forWhat));
                    }
                }, new Completion(com) {
                    @Override
                    public void success() {
                        com.done();
                    }

                    @Override
                    public void fail(ErrorCode errorCode) {
                        com.addError(errorCode);
                        com.allDone();
                    }
                })).run(new WhileDoneCompletion(completion) {
            @Override
            public void done(ErrorCodeList errorCodeList) {
                if (!errorCodeList.getCauses().isEmpty()) {
                    completion.fail(errorCodeList.getCauses().get(0));
                    return;
                }
                completion.success();
            }
        });
    }

    @Override
    public void beforeMigrateVm(VmInstanceInventory inv, String destHostUuid) {
    }
}
