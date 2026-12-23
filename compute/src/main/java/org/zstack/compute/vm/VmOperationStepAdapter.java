package org.zstack.compute.vm;

import org.springframework.beans.factory.annotation.Autowired;
import org.zstack.core.plugin.FeaturePluginHookCalls;
import org.zstack.core.plugin.FeaturePluginRuntimeExtensionPoint;
import org.zstack.core.plugin.LoadedFeaturePlugin;
import org.zstack.core.thread.ThreadFacade;
import org.zstack.header.core.Completion;
import org.zstack.header.core.NoErrorCompletion;
import org.zstack.header.core.workflow.Flow;
import org.zstack.header.core.workflow.FlowRollback;
import org.zstack.header.core.workflow.FlowTrigger;
import org.zstack.header.errorcode.ErrorCode;
import org.zstack.header.errorcode.OperationFailureException;
import org.zstack.header.exception.CloudRuntimeException;
import org.zstack.header.host.HostInventory;
import org.zstack.header.plugin.contract.VmOperationStep;
import org.zstack.header.vm.VmInstanceConstant.VmOperation;
import org.zstack.header.vm.VmInstanceInventory;
import org.zstack.header.vm.VmInstanceSpec;
import org.zstack.header.vm.VmOperationAdditionalFlowExtensionPoint;
import org.zstack.utils.Utils;
import org.zstack.utils.logging.CLogger;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import java.util.stream.Collectors;

/**
 * Adds the VmOperationSteps of feature plugins to the VM create and start operations, as flows after the operation's
 * own (VmInstanceBase.setAdditionalFlow), one per step listing the operation, in plugin id order. The steps, the
 * operations they list and their bounds are read when a plugin loads and dropped when it unloads. A step and its
 * rollback run on a thread of the platform for at most the step's bound; a step that fails, throws or runs past it
 * fails the operation with an error naming the plugin (FeaturePluginHookCalls); a rollback that does is logged and the
 * operation's rollback goes on. An operation keeps the steps it took when it was built: a step whose plugin was
 * unloaded or upgraded before the step began is skipped, a running one ends or reaches its bound.
 */
public class VmOperationStepAdapter implements VmOperationAdditionalFlowExtensionPoint, FeaturePluginRuntimeExtensionPoint {
    private static final CLogger logger = Utils.getLogger(VmOperationStepAdapter.class);
    private static final Set<String> OPERATIONS = new HashSet<>(Arrays.asList(VmOperation.NewCreate.name(),
            VmOperation.Start.name()));
    static final int MIN_BOUND_SECONDS = 1;
    static final int MAX_BOUND_SECONDS = 1800;

    @Autowired
    private ThreadFacade thdf;

    // package-private: the tests make errors without the platform's error facade
    FeaturePluginHookCalls calls = new FeaturePluginHookCalls("VmOperationStep", FeaturePluginHookCalls.CONCURRENT_CALLS);

    static class Hook {
        final String pluginId;
        final VmOperationStep step;
        final Set<String> operations;
        final long boundMillis;
        // names the hook's queue and marks: one per hook and per load of its plugin; its rollback has its own
        final String key;

        Hook(String pluginId, VmOperationStep step, Set<String> operations, int boundSeconds, long load) {
            this.pluginId = pluginId;
            this.step = step;
            this.operations = operations;
            this.boundMillis = TimeUnit.SECONDS.toMillis(boundSeconds);
            this.key = String.format("%s-%s-%s", pluginId, step.getClass().getName(), load);
        }
    }

    private final AtomicLong loads = new AtomicLong();
    // plugin id -> its steps; changed only by the loader's thread
    private final Map<String, List<Hook>> byPlugin = new TreeMap<>();
    // all steps in plugin id order, rebuilt from byPlugin at each change
    private volatile List<Hook> hooks = Collections.emptyList();

    synchronized void add(String pluginId, Collection<VmOperationStep> steps) {
        List<Hook> read = new ArrayList<>();
        for (VmOperationStep s : steps) {
            String what = String.format("VmOperationStep %s of feature plugin %s", s.getClass().getName(), pluginId);
            List<String> operations;
            int bound;
            try {
                operations = s.operations();
                bound = s.timeoutSeconds();
            } catch (Throwable t) {
                throw new CloudRuntimeException(String.format("%s failed to declare its operations or bound: %s", what, t), t);
            }
            if (operations == null || operations.isEmpty()) {
                throw new CloudRuntimeException(String.format("%s lists no operation (%s); it would never run",
                        what, operations));
            }
            if (!OPERATIONS.containsAll(operations)) {
                throw new CloudRuntimeException(String.format("%s lists the operations %s; it may list only %s",
                        what, operations, OPERATIONS));
            }
            if (bound < MIN_BOUND_SECONDS || bound > MAX_BOUND_SECONDS) {
                throw new CloudRuntimeException(String.format("%s declares the bound timeoutSeconds() %d, outside %d to %d",
                        what, bound, MIN_BOUND_SECONDS, MAX_BOUND_SECONDS));
            }
            read.add(new Hook(pluginId, s, new HashSet<>(operations), bound, loads.incrementAndGet()));
        }
        if (read.isEmpty()) {
            return;
        }
        byPlugin.put(pluginId, read);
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
        add(plugin.getId(), plugin.getApplicationContext().getBeansOfType(VmOperationStep.class).values());
    }

    @Override
    public void featurePluginUnloading(LoadedFeaturePlugin plugin) {
        remove(plugin.getId());
    }

    @Override
    public List<Flow> getBeforeFormalWorkFlows(VmInstanceSpec spec) {
        return Collections.emptyList();
    }

    @Override
    public List<Flow> getAdditionalVmOperationFlows(VmInstanceSpec spec) {
        List<Hook> current = hooks;
        if (current.isEmpty() || spec.getCurrentVmOperation() == null) {
            return Collections.emptyList();
        }
        String operation = spec.getCurrentVmOperation().name();
        return current.stream().filter(h -> h.operations.contains(operation))
                .map(h -> flow(h, operation, spec)).collect(Collectors.toList());
    }

    // the VM as the operation sees it when the step begins, on its destination host
    private static VmInstanceInventory vmOf(VmInstanceSpec spec) {
        VmInstanceInventory vm = VmInstanceInventory.copyFrom(spec.getVmInventory());
        HostInventory dest = spec.getDestHost();
        if (dest != null) {
            vm.setHostUuid(dest.getUuid());
            vm.setClusterUuid(dest.getClusterUuid());
            vm.setZoneUuid(dest.getZoneUuid());
        }
        return vm;
    }

    private Flow flow(Hook hook, String operation, VmInstanceSpec spec) {
        return new Flow() {
            String __name__ = String.format("feature-plugin-%s-step-%s", hook.pluginId, hook.step.getClass().getSimpleName());

            private volatile boolean ran;
            private VmInstanceInventory vm;
            private String destHostUuid;

            private String forWhat() {
                return String.format("for %s of vm[uuid:%s] on host[uuid:%s]", operation, vm.getUuid(), destHostUuid);
            }

            @Override
            public void run(FlowTrigger trigger, Map data) {
                vm = vmOf(spec);
                destHostUuid = spec.getDestHost() == null ? null : spec.getDestHost().getUuid();
                if (!hooks.contains(hook)) {
                    logger.info(String.format("VmOperationStep %s of feature plugin %s %s is skipped: the plugin was"
                            + " unloaded or upgraded before the step began", hook.key, hook.pluginId, forWhat()));
                    trigger.next();
                    return;
                }
                calls.call(thdf, hook.pluginId, hook.key, forWhat(),
                        // unloaded while the call waited for its turn
                        () -> hooks.contains(hook), hook.boundMillis, c -> {
                            ran = true;
                            // a throw as the exception, not as this woven lambda (FeaturePluginHookCalls.cause)
                            try {
                                hook.step.run(VmInstanceInventory.copyFrom(vm), operation, destHostUuid, c);
                            } catch (OperationFailureException e) {
                                throw e;
                            } catch (Throwable t) {
                                throw new OperationFailureException(calls.cause(t, hook.pluginId, hook.key, forWhat()));
                            }
                        }, new Completion(trigger) {
                            @Override
                            public void success() {
                                trigger.next();
                            }

                            @Override
                            public void fail(ErrorCode errorCode) {
                                trigger.fail(errorCode);
                            }
                        });
            }

            @Override
            public void rollback(FlowRollback trigger, Map data) {
                if (!ran) {
                    trigger.rollback();
                    return;
                }
                // still called when the plugin was unloaded meanwhile
                calls.call(thdf, hook.pluginId, hook.key + "-rollback", forWhat(), () -> true, hook.boundMillis,
                        c -> {
                            try {
                                hook.step.rollback(VmInstanceInventory.copyFrom(vm), operation, destHostUuid,
                                        new NoErrorCompletion(c) {
                                            @Override
                                            public void done() {
                                                c.success();
                                            }
                                        });
                            } catch (OperationFailureException e) {
                                throw e;
                            } catch (Throwable t) {
                                throw new OperationFailureException(calls.cause(t, hook.pluginId,
                                        hook.key + "-rollback", forWhat()));
                            }
                        }, new Completion(trigger) {
                            @Override
                            public void success() {
                                trigger.rollback();
                            }

                            @Override
                            public void fail(ErrorCode errorCode) {
                                logger.warn(String.format("the rollback of VmOperationStep %s %s failed, the operation's"
                                        + " rollback goes on: %s", hook.key, forWhat(), errorCode.getReadableDetails()));
                                trigger.rollback();
                            }
                        });
            }
        };
    }
}
