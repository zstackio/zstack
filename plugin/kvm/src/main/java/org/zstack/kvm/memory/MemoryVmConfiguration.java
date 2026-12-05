package org.zstack.kvm.memory;

import org.zstack.core.Platform;
import org.zstack.core.cloudbus.CloudBus;
import org.zstack.core.cloudbus.CloudBusCallBack;
import org.zstack.core.config.GlobalConfig;
import org.zstack.core.config.GlobalConfigException;
import org.zstack.core.thread.ChainTask;
import org.zstack.core.thread.SyncTaskChain;
import org.zstack.core.thread.ThreadFacade;
import org.zstack.header.message.MessageReply;
import org.zstack.header.vm.VmInstanceState;
import org.zstack.resourceconfig.ResourceConfig;
import org.zstack.resourceconfig.ResourceConfigFacade;
import org.zstack.utils.Utils;
import org.zstack.utils.logging.CLogger;
import java.util.*;
import java.util.function.Consumer;
import static org.zstack.kvm.memory.MemoryVmConfigurationMsg.Action.*;

/**
 * VM memory configuration: the ResourceConfig is saved first, then applied to the running VM on its own queue.
 * A setting that cannot be applied now stays saved and takes effect at the VM's next start; like other
 * VM-level configurations, a failure to apply it is only logged.
 */
final class MemoryVmConfiguration {
    private static final CLogger logger = Utils.getLogger(MemoryVmConfiguration.class);
    private final CloudBus bus;
    private final ThreadFacade threads;
    private final MemoryRepository repository;
    private final MemoryOptimizationManager manager;
    MemoryVmConfiguration(CloudBus bus, ThreadFacade threads, MemoryRepository repository, MemoryOptimizationManager manager) {
        this.bus = bus; this.threads = threads; this.repository = repository; this.manager = manager;
    }

    void install(ResourceConfigFacade configs) {
        GlobalConfig reclaim = MemoryStandardGlobalConfig.VM_ZRAM_RECLAIM_ENABLED;
        reclaim.installValidateExtension((category, name, oldValue, newValue) -> {
            // The same rule as a VM-level save; a value that does not change, as at start-up, is not a change.
            if (!Objects.equals(oldValue, newValue)) {
                manager.checkConfigurationLicense();
            }
            if (!"true".equals(newValue) && !"false".equals(newValue)) {
                throw new GlobalConfigException("VM ZRAM reclaim must be true or false");
            }
        });
        installSaveThenApply(configs.getResourceConfig(reclaim.getIdentity()), RECONCILE, "zram");
        // A tenant must not take its VM out of the Host's reclaim, or split its merged pages.
        ResourceConfig ksm = repository.vmPageSharingConfig();
        if (ksm == null) {
            return; // Optional commercial module; never invent a second KSM config.
        }
        installSaveThenApply(ksm, APPLY_KSM, "ksm");
    }

    /** Like other VM-level configurations: refused before saving only by its validators, applied after saving. */
    private void installSaveThenApply(ResourceConfig config, MemoryVmConfigurationMsg.Action action, String feature) {
        config.installValidatorExtension((uuid, oldValue, newValue) -> manager.checkConfigurationLicense());
        config.installLocalUpdateExtension((rc, uuid, type, oldValue, newValue) -> applyAfterSave(uuid, action, feature));
        config.installLocalDeleteExtension((rc, uuid, type, oldValue) -> applyAfterSave(uuid, action, feature));
    }

    private MemoryVmConfigurationMsg message(String vm, MemoryVmConfigurationMsg.Action action) {
        MemoryVmConfigurationMsg msg = new MemoryVmConfigurationMsg();
        msg.setVmUuid(vm);
        msg.setAction(action);
        bus.makeTargetServiceIdByResourceUuid(msg, MemoryOptimizationManager.SERVICE_ID, vm);
        return msg;
    }

    /** The value is saved; the API returns now and the running VM is changed on its own queue. */
    private void applyAfterSave(String vm, MemoryVmConfigurationMsg.Action action, String feature) {
        try {
            send(vm, action, result -> {
                if (result == null || !result.isSuccess()) {
                    logger.warn(String.format("VM[%s] %s configuration was saved, but it is not applied yet: %s", vm, feature,
                            result == null ? "NO_REPLY" : MemoryOptimizationManager.failure(result)));
                }
            });
        } catch (RuntimeException e) {
            logger.warn(String.format("VM[%s] %s configuration was saved, but applying it could not be scheduled", vm, feature), e);
        }
    }

    void reconcile(String vm, Consumer<MemoryAgentResponse> completion) {
        send(vm, RECONCILE, completion);
    }

    private void send(String vm, MemoryVmConfigurationMsg.Action action, Consumer<MemoryAgentResponse> completion) {
        bus.send(message(vm, action), new CloudBusCallBack(null) {
            @Override public void run(MessageReply reply) {
                MemoryAgentResponse result = new MemoryAgentResponse();
                result.setSuccess(reply.isSuccess());
                result.reasonCode = reply.isSuccess() ? null : reply.getError().getDetails();
                completion.accept(result);
            }
        });
    }

    void handle(MemoryVmConfigurationMsg msg) {
        threads.chainSubmit(new ChainTask(msg) {
            @Override public String getSyncSignature() { return "Vm-" + msg.getVmUuid(); }
            @Override public String getName() { return "vm-memory-configuration-" + msg.getVmUuid(); }
            @Override public void run(SyncTaskChain chain) {
                execute(msg, reply -> {
                    try { bus.reply(msg, reply); } finally { chain.next(); }
                });
            }
        });
    }

    private void execute(MemoryVmConfigurationMsg msg, Consumer<MemoryVmConfigurationMsg.Reply> done) {
        try {
            MemoryRepository.VmPlacement placement = repository.vmPlacement(msg.getVmUuid());
            if (placement == null) {
                finish(done, null, "VM_NOT_FOUND");
                return;
            }
            if (placement.state != VmInstanceState.Running || placement.hostUuid == null) {
                if (placement.state == VmInstanceState.Unknown) {
                    finish(done, null, "VM_STATE_UNKNOWN");
                    return;
                }
                // The saved value takes effect at the next start.
                finish(done, null, null);
                return;
            }
            String host = placement.hostUuid;
            Map<String, Object> command = new LinkedHashMap<>();
            command.put("hostUuid", host); command.put("resourceUuid", msg.getVmUuid());
            command.put("operationUuid", Platform.getUuid());
            // A binding needs only this VM's identity, not an observation of the whole Host.
            command.put(msg.getAction() == RECONCILE ? "vmIdentity" : "vmMemoryState", true);
            manager.call(host, "state", command, observed -> {
                try { applyObserved(msg, host, command, observed, done); }
                catch (RuntimeException e) {
                    String reason = e.getMessage();
                    finish(done, null, reason == null || reason.trim().isEmpty() ? "VM_MEMORY_OBSERVATION_UNAVAILABLE" : reason);
                }
            });
        } catch (RuntimeException e) {
            String reason = e.getMessage();
            finish(done, null, reason == null || reason.trim().isEmpty() ? "VM_MEMORY_OBSERVATION_UNAVAILABLE" : reason);
        }
    }

    private void applyObserved(MemoryVmConfigurationMsg msg, String host, Map<String, Object> command,
                               MemoryAgentResponse observed, Consumer<MemoryVmConfigurationMsg.Reply> done) {
        if (observed == null || !observed.isSuccess() || observed.state == null) {
            finish(done, null, "VM_MEMORY_OBSERVATION_UNAVAILABLE"); return;
        }
        MemoryRepository.VmPlacement placement = repository.vmPlacement(msg.getVmUuid());
        if (placement == null || placement.state != VmInstanceState.Running || !host.equals(placement.hostUuid)) {
            finish(done, null, "VM_PLACEMENT_CHANGED"); return;
        }
        String generation = MemoryLifecycleHooks.instanceGeneration(observed, msg.getVmUuid());
        if (msg.getAction() == APPLY_KSM) {
            Object raw = observed.state.get("vmMemoryState");
            Map<?, ?> proof = raw instanceof Map ? (Map<?, ?>) raw : Collections.emptyMap();
            if (Boolean.FALSE.equals(proof.get("supported"))) {
                // Saved; the running VM cannot change it, so it takes effect at the next start.
                finish(done, null, "KSM_RUNTIME_UNSUPPORTED_NEXT_START");
                return;
            }
            if (!Boolean.TRUE.equals(proof.get("supported")) || !Objects.equals(generation, proof.get("instanceGeneration"))) {
                finish(done, null, "KSM_RUNTIME_STATE_UNKNOWN");
                return;
            }
        }
        if (generation == null) {
            finish(done, null, "VM_IDENTITY_UNKNOWN");
            return;
        }
        command.put("expectedInstanceGeneration", generation);
        command.remove("vmMemoryState"); command.remove("vmIdentity");
        if (msg.getAction() == RECONCILE) {
            command.put("action", "bind");
            command.put("scope", "VM");
            command.put("participation", "deny".equals(repository.vmReclaimMode(msg.getVmUuid())) ? "deny" : "allow");
        } else {
            Boolean enabled = repository.vmSharePages(msg.getVmUuid());
            if (enabled == null) {
                finish(done, null, "KSM_CONFIGURATION_UNSUPPORTED");
                return;
            }
            command.put("action", "set-ksm");
            command.put("ksmEnabled", enabled);
        }
        manager.call(host, "vm-efficiency", command, applied -> {
            boolean succeeded = MemoryResultRules.succeeded((String) command.get("operationUuid"), applied);
            if (msg.getAction() == APPLY_KSM && succeeded
                    && (applied.state == null || !Boolean.TRUE.equals(applied.state.get("applied")))) {
                finish(done, null, "KSM_RUNTIME_READBACK_UNKNOWN");
            } else if (succeeded) {
                finish(done, applied.state, null);
            } else {
                finish(done, null, MemoryOptimizationManager.failure(applied));
            }
        });
    }

    private static void finish(Consumer<MemoryVmConfigurationMsg.Reply> done, Map<String, Object> state, String error) {
        MemoryVmConfigurationMsg.Reply reply = new MemoryVmConfigurationMsg.Reply();
        reply.setState(state);
        if (error != null) { reply.setError(Platform.operr("%s", error)); }
        done.accept(reply);
    }
}
