package org.zstack.kvm.memory;

import com.google.gson.JsonObject;
import com.google.gson.Gson;
import org.apache.logging.log4j.ThreadContext;
import org.springframework.beans.factory.annotation.Autowired;
import org.zstack.core.Platform;
import org.zstack.core.defer.Defer;
import org.zstack.core.defer.Deferred;
import org.zstack.core.progress.ProgressReportService;
import org.zstack.header.Constants;
import org.zstack.header.core.Completion;
import org.zstack.header.core.ExceptionSafe;
import org.zstack.header.core.NoErrorCompletion;
import org.zstack.header.errorcode.ErrorCode;
import org.zstack.header.host.*;
import org.zstack.header.vm.*;
import org.zstack.kvm.KVMAgentCommands.MigrateVmCmd;
import org.zstack.resourceconfig.ResourceConfigFacade;
import org.zstack.utils.Utils;
import org.zstack.utils.logging.CLogger;
import javax.persistence.LockModeType;
import java.nio.charset.StandardCharsets;
import java.util.*;
import java.util.function.BiConsumer;
import java.util.function.Consumer;
import java.util.function.Function;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

/** Protects service-owned pools across the platform's existing migration lifecycle. */
public class MemoryLifecycleHooks implements VmInstanceMigrateExtensionPoint, HostDeleteExtensionPoint,
        VmInstanceStartExtensionPoint, VmInstanceStopExtensionPoint, VmInstanceDestroyExtensionPoint,
        VmJustAfterDeleteFromDbExtensionPoint {
    private static final CLogger logger = Utils.getLogger(MemoryLifecycleHooks.class);
    /** VMs bound per Host in one round. */
    private static final int VM_BIND_BATCH = 32;
    @Autowired private MemoryRepository repository;
    @Autowired private MemoryOptimizationManager manager;
    @Autowired private ResourceConfigFacade rcf;
    private final MemoryBatchCursor bindingCursor = new MemoryBatchCursor();
    /** VMs whose binding request is still waiting in the VM's queue or at the Agent. */
    private final Set<String> reconcilingBindings = ConcurrentHashMap.newKeySet();
    /** The source hold each VM's current migration confirmed; only that hold may be taken for a direct migration. */
    private final Map<String, String> confirmedHolds = new ConcurrentHashMap<>();

    private MemoryStateVO state(String host) { return repository.state(host); }

    /** Whether the stopped KSM of the Host is held so by memory optimization: no reason to deploy the Host again. */
    public boolean ksmHeldStopped(String host) { return MemoryRepository.ksmHeldStopped(state(host)); }

    /**
     * The first half of the VM's migration hold operation, derived from the API, else the task, that migrates it,
     * the way WorkFlowChain derives its uuid; each reservation adds a random second half. The management node
     * choosing the method runs in the same API and task and so recognizes a hold confirmed on another node, while
     * a hold of an earlier operation, or an earlier reservation of a retry in the same API, never has this id.
     * The VM is part of it because one API may migrate several VMs. Null outside any API or task.
     */
    static String migrationOperation(String vm) {
        String id = ThreadContext.get(Constants.THREAD_CONTEXT_API);
        if (id == null) {
            id = ThreadContext.get(Constants.THREAD_CONTEXT_TASK);
        }
        return id == null ? null : UUID.nameUUIDFromBytes((id + "/" + vm).getBytes(StandardCharsets.UTF_8))
                .toString().replace("-", "").substring(0, 16);
    }

    private static Map<?, ?> capabilities(MemoryAgentResponse response) {
        Object value = response == null || response.state == null ? null : response.state.get("capabilities");
        return value instanceof Map ? (Map<?, ?>) value : null;
    }

    /** Only a service-owned ZRAM pool creates a migration hold. KSM-only state does not. */
    /** A service-owned ZRAM pool or the disk-swap backend's swap disk: either is held while a VM migrates. */
    private boolean managedBackend(String host) {
        MemoryStateVO state = state(host);
        if (state == null) {
            return false;
        }
        Map<?, ?> observed = state.getState() == null ? null
                : MemoryObservationRules.readJson(state.getState(), LinkedHashMap.class, "memory backend is unreadable");
        return swapGeneration(observed) != null || hasPoolGeneration(state.getState());
    }

    /**
     * The generation of the disk-swap backend's swap disk, or null when the Host does not reclaim to one. It
     * stands for the pool generation of a ZRAM pool: the holds and preflights of that Host name it.
     */
    static String swapGeneration(Map<?, ?> observed) {
        Object reclaim = observed == null ? null : observed.get("reclaim");
        if (!(reclaim instanceof Map) || !"swap".equals(((Map<?, ?>) reclaim).get("backend"))) {
            return null;
        }
        Object generation = ((Map<?, ?>) reclaim).get("generation");
        return generation instanceof String && !((String) generation).trim().isEmpty() ? (String) generation : null;
    }

    /** The backend generation a fresh state reply names: the swap disk's, else the ZRAM pool's. */
    private static String backendGeneration(MemoryAgentResponse response) {
        if (!inventoryComplete(response)) {
            return null;
        }
        String swap = swapGeneration(response.state);
        return swap != null ? swap : stateString(response, "poolGeneration", "pool_generation");
    }

    private void record(MemoryMigrationVO hold) {
        record(hold, null);
    }

    private void record(MemoryMigrationVO hold, Side confirmedSide) {
        repository.transaction(em -> {
            MemoryMigrationVO existing = em.find(MemoryMigrationVO.class, hold.vmUuid, LockModeType.PESSIMISTIC_WRITE);
            if (existing != null && !Objects.equals(existing.operationUuid, hold.operationUuid)) {
                return null;
            }
            mergeDirectRecord(hold, existing, confirmedSide);
            em.merge(hold); em.flush(); return null;
        });
    }

    /**
     * The two Hosts of a cold-page direct migration answer independently, and result collection may finish after
     * either of them: one side's write never overwrites the other side's hold, a released side or newer counters.
     */
    private static void mergeDirectRecord(MemoryMigrationVO hold, MemoryMigrationVO existing, Side confirmedSide) {
        if (existing == null || !hold.swapDirect) {
            return;
        }
        if (existing.swapDirectState != null) {
            Map<String, Object> current = new Gson().fromJson(existing.swapDirectState, Map.class);
            if (hold.swapDirectState != null) {
                Map<String, Object> candidate = new Gson().fromJson(hold.swapDirectState, Map.class);
                candidate.putAll(current);
                current = candidate;
            }
            hold.swapDirectState = new Gson().toJson(current);
        }
        if (confirmedSide != Side.SOURCE || "Released".equals(existing.sourceHoldStatus)) {
            hold.sourceHoldStatus = existing.sourceHoldStatus;
        }
        if (confirmedSide != Side.TARGET || "Released".equals(existing.targetHoldStatus)) {
            hold.targetHoldStatus = existing.targetHoldStatus;
        }
        if ("Released".equals(existing.status)
                || "Released".equals(hold.sourceHoldStatus) && "Released".equals(hold.targetHoldStatus)) {
            hold.status = "Released";
            hold.reason = null;
        } else if (confirmedSide != null) {
            if ("Unknown".equals(hold.sourceHoldStatus) || "Unknown".equals(hold.targetHoldStatus)) {
                hold.status = "Unknown";
                // The side statuses tell which Host is to be reconciled; the reason keeps the Agent's own.
                if (hold.reason == null) {
                    hold.reason = "Migration hold result must be reconciled on both Hosts";
                }
            } else if (!Objects.equals(hold.sourceHoldStatus, hold.targetHoldStatus)) {
                hold.status = "Preparing";
                hold.reason = null;
            } else if ("Held".equals(hold.sourceHoldStatus)) {
                hold.status = "Held";
                hold.reason = null;
            }
        } else if ("Unknown".equals(existing.status)) {
            hold.status = "Unknown";
            if (hold.reason == null) {
                hold.reason = existing.reason;
            }
        } else if ("Held".equals(hold.status) && !Objects.equals(hold.sourceHoldStatus, hold.targetHoldStatus)) {
            hold.status = "Preparing";
        }
    }

    /** The hold takes the status only once it is recorded; a failed write leaves it as it was. */
    @Deferred
    private void record(MemoryMigrationVO hold, String status, String reason) {
        String priorStatus = hold.status, priorReason = hold.reason;
        Defer.guard(() -> {
            hold.status = priorStatus;
            hold.reason = priorReason;
        });
        hold.status = status; hold.reason = reason;
        record(hold);
    }

    private boolean reserve(MemoryMigrationVO hold) {
        return repository.transaction(em -> {
            // Lock the host policy/state first. A row-level lock on a missing
            // migration record cannot serialize two first-time reservations.
            em.find(MemoryStateVO.class, hold.sourceHostUuid, LockModeType.PESSIMISTIC_WRITE);
            MemoryMigrationVO existing = em.find(MemoryMigrationVO.class, hold.vmUuid, LockModeType.PESSIMISTIC_WRITE);
            if (existing != null && !"Released".equals(existing.status)) {
                return false;
            }
            em.merge(hold); em.flush(); return true;
        });
    }

    static boolean hasPoolGeneration(String raw) {
        if (raw == null || raw.trim().isEmpty()) {
            return false;
        }
        com.google.gson.JsonElement element = MemoryObservationRules.readJson(raw, com.google.gson.JsonElement.class,
                "memory pool generation is unreadable");
        return element != null && hasPoolGeneration(element);
    }

    static boolean hasProvenNoPoolGeneration(String raw) {
        if (raw == null || raw.trim().isEmpty()) {
            return false;
        }
        Map<String, Object> observed = MemoryObservationRules.readJson(raw, LinkedHashMap.class,
                "memory pool generation is unreadable");
        if (observed == null) {
            return false;
        }
        Object zram = observed.get("zram");
        if (!(zram instanceof Map)) {
            return false;
        }
        return "none".equals(((Map<?, ?>) zram).get("poolGeneration"));
    }

    private static boolean hasPoolGeneration(com.google.gson.JsonElement element) {
        if (element == null || element.isJsonNull()) {
            return false;
        }
        if (element.isJsonObject()) {
            for (Map.Entry<String, com.google.gson.JsonElement> entry : element.getAsJsonObject().entrySet()) {
                String key = entry.getKey();
                if (("poolGeneration".equals(key) || "pool_generation".equals(key))
                        && entry.getValue().isJsonPrimitive() && entry.getValue().getAsJsonPrimitive().isString()
                        && !entry.getValue().getAsString().trim().isEmpty()
                        && !"none".equals(entry.getValue().getAsString().trim())) {
                    return true;
                }
                if (hasPoolGeneration(entry.getValue())) {
                    return true;
                }
            }
        } else if (element.isJsonArray()) {
            for (com.google.gson.JsonElement child : element.getAsJsonArray()) {
                if (hasPoolGeneration(child)) {
                    return true;
                }
            }
        }
        return false;
    }

    @Override public void preMigrateVm(VmInstanceInventory vm, String target, Completion completion) {
        confirmedHolds.remove(vm.getUuid());
        // Read here: the Agent's answers arrive on other threads.
        String operation = migrationOperation(vm.getUuid());
        AtomicBoolean answered = new AtomicBoolean();
        Runnable allowMigration = () -> {
            if (answered.compareAndSet(false, true)) {
                completion.success();
            }
        };
        safely(vm.getUuid(), String.format("source Host[%s] memory state read before migration", vm.getHostUuid()), () -> {
            if (!managedBackend(vm.getHostUuid())) {
                allowMigration.run();
                return;
            }
            // After a prior hold is recovered this migration takes its own hold once; meeting a hold again allows it.
            Runnable reserveAgain = () -> reserveAndHold(vm, target, operation, allowMigration, allowMigration);
            reserveAndHold(vm, target, operation,
                    () -> recoverPriorHoldBeforeMigration(vm, target, reserveAgain, allowMigration), allowMigration);
        }, allowMigration);
    }

    private void reserveAndHold(VmInstanceInventory vm, String target, String operation, Runnable onPriorHold,
                                Runnable allowMigration) {
        MemoryMigrationVO hold = new MemoryMigrationVO();
        hold.vmUuid = vm.getUuid();
        hold.operationUuid = operation != null ? operation + Platform.getUuid().substring(16) : Platform.getUuid();
        hold.sourceHostUuid = vm.getHostUuid(); hold.targetHostUuid = target; hold.status = "Preparing";
        String what = String.format("migration hold %s on source Host[%s] for target Host[%s]",
                hold.operationUuid, hold.sourceHostUuid, target);
        safely(vm.getUuid(), what + " reservation", () -> {
            if (!reserve(hold)) {
                onPriorHold.run();
                return;
            }
            // A reserved hold that no later step settled is left Unknown for the reconcile.
            Function<String, Runnable> unresolved = stage -> () -> {
                if ("Preparing".equals(hold.status)) {
                    recordUnknown(hold, "Migration preflight failed after the hold was reserved");
                }
                allowWithoutHold(vm, target, hold.operationUuid, stage, "the step failed", allowMigration);
            };
            safely(vm.getUuid(), what + " source state request", () -> manager.call(hold.sourceHostUuid, "state",
                    command(hold), response -> safely(vm.getUuid(), what + " source state preflight", () -> {
                String pool = backendGeneration(response);
                String instance = instanceGeneration(response, hold.vmUuid);
                boolean swap = inventoryComplete(response) && swapGeneration(response.state) != null;
                if (!swap && (targetHasNoZram(response) || (inventoryComplete(response) && targetHasNoPool(response))
                        || "none".equals(pool))) {
                    record(hold, "Released", "Fresh source state has no service-owned ZRAM pool");
                    allowMigration.run();
                    return;
                }
                if (pool == null || instance == null) {
                    String reason = "Source pool identity cannot be confirmed";
                    recordUnknown(hold, reason);
                    allowWithoutHold(vm, target, hold.operationUuid, "source state preflight", reason, allowMigration);
                    return;
                }
                hold.poolGeneration = pool; hold.sourceInstanceGeneration = instance; record(hold);
                hold(hold, "acquire", result -> {
                    if (result == HoldResult.CONFIRMED) {
                        confirmedHolds.put(hold.vmUuid, hold.operationUuid);
                        allowMigration.run();
                        return;
                    }
                    // The acquire recorded the Agent's reason; one it could not record is recorded here.
                    if (!"Unknown".equals(hold.status)) {
                        recordUnknown(hold, "Migration hold result must be reconciled");
                    }
                    allowWithoutHold(vm, target, hold.operationUuid, "source hold acquire",
                            hold.reason == null ? "Migration hold result must be reconciled" : hold.reason, allowMigration);
                });
            }, unresolved.apply("source state preflight"))), unresolved.apply("source state request"));
        }, allowMigration);
    }

    /** A hold whose Unknown cannot be recorded stays Preparing; the settled-hold reconcile takes it later. */
    private void recordUnknown(MemoryMigrationVO hold, String reason) {
        safely(hold.vmUuid, String.format("migration hold %s Unknown recording", hold.operationUuid),
                () -> record(hold, "Unknown", reason), () -> { });
    }

    /** The owner-approved fail-open: the ordinary migration continues without a confirmed memory hold. */
    private void allowWithoutHold(VmInstanceInventory vm, String target, String holdOperation, String stage,
                                  String reason, Runnable allowMigration) {
        logger.error(String.format("VM[%s] migrates from source Host[%s] to target Host[%s] without a memory hold"
                + " (hold operation %s, stage %s): %s", vm.getUuid(), vm.getHostUuid(), target, holdOperation, stage, reason));
        allowMigration.run();
    }

    /** Runs reserveAgain once the prior hold is gone or released; otherwise the migration proceeds without a hold. */
    private void recoverPriorHoldBeforeMigration(VmInstanceInventory vm, String target, Runnable reserveAgain,
                                                 Runnable allowMigration) {
        String vmUuid = vm.getUuid();
        safely(vmUuid, "prior memory hold read before migration", () -> {
            MemoryMigrationVO existing = repository.transaction(em -> em.find(MemoryMigrationVO.class, vmUuid,
                    LockModeType.PESSIMISTIC_WRITE));
            if (existing == null || "Released".equals(existing.status)) {
                reserveAgain.run();
                return;
            }
            // A hold on a deleted source protects no migration, and no observation of that Host will reconcile it.
            if (!"Unknown".equals(existing.status) && !leftBehind(existing) && hostExists(existing.sourceHostUuid)) {
                allowWithoutHold(vm, target, existing.operationUuid, "prior hold check",
                        String.format("the prior %s hold is left untouched", existing.status), allowMigration);
                return;
            }
            if (!reconcilingHolds.add(existing.operationUuid)) {
                allowWithoutHold(vm, target, existing.operationUuid, "prior hold check",
                        "the prior Unknown hold is already being reconciled", allowMigration);
                return;
            }
            Runnable releaseClaim = () -> reconcilingHolds.remove(existing.operationUuid);
            safely(vmUuid, String.format("prior memory hold %s recovery before migration", existing.operationUuid),
                    () -> reconcileMigrationHold(vmUuid, existing.operationUuid, new Completion(null) {
                @Override public void success() {
                    releaseClaim.run();
                    reserveAgain.run();
                }
                @Override public void fail(ErrorCode errorCode) {
                    releaseClaim.run();
                    allowWithoutHold(vm, target, existing.operationUuid, "prior hold recovery",
                            errorCode == null ? "the prior hold remains unresolved" : errorCode.getDetails(), allowMigration);
                }
            }), () -> {
                releaseClaim.run();
                allowWithoutHold(vm, target, existing.operationUuid, "prior hold recovery", "the step failed",
                        allowMigration);
            });
        }, allowMigration);
    }

    /**
     * The source's written-back pages. Only a complete scan, or a pool without a writeback
     * disk, counts them exactly; a partial or refused scan is replaced by its upper bound:
     * every page the source has swapped out.
     */
    static Object writebackPages(Map<?, ?> sourceState) {
        if (sourceState == null) {
            return null;
        }
        Object pages = sourceState.get("backingPages");
        Object quality = sourceState.get("backingEstimate");
        if (!"native_get_pagemap".equals(quality) && !"no_backing_device".equals(quality)) {
            // A state read back from the database holds JSON numbers as Double.
            Object cold = sourceState.get("coldBytes");
            if (cold instanceof Number) {
                pages = String.valueOf(((Number) cold).longValue() / 4096);
            } else {
                try {
                    pages = String.valueOf(Long.parseLong(String.valueOf(cold)) / 4096);
                } catch (NumberFormatException unknown) {
                    // keep the estimate
                }
            }
        }
        return pages;
    }

    /** How a migration moves its cold pages: the methods recorded in the task progress. */
    static final String METHOD_ORDINARY = "ordinary";
    static final String METHOD_DIRECT = "cold-page-direct";
    static final String METHOD_SOURCE_READ = "source-direct-read";
    /** Task progress of the chosen method; its arguments are the method and the reason code ("" when none). */
    static final String MIGRATION_METHOD_PROGRESS = "Memory migration method: %s, reason: %s";
    /** The Host's reclaim backend is not enabled or not working, whatever pool it keeps. */
    static final String RECLAIM_BACKEND_UNAVAILABLE = "RECLAIM_BACKEND_UNAVAILABLE";

    /** What a Host's latest observation proves about cold-page direct migration. */
    static final class DirectCapability {
        /** Why the observation proves nothing at all, or null. */
        final String unknown;
        /** An Agent before source-direct read: it reports only the full direct support. */
        final boolean legacy;
        /** The Host can read its cold pages back and send them as ordinary pages. */
        final boolean sourceRead;
        /** The Host can move cold pages as cold pages, to or from another such Host. */
        final boolean targetInstall;
        final String sourceReason;
        final String targetReason;
        final Object backend;
        final Object protocol;
        /** The reclaim backend is enabled and working: a swap disk in use, or an active or paused ZRAM. */
        final boolean reclaiming;

        DirectCapability(String unknown) {
            this(unknown, false, false, false, unknown, unknown, null, null, false);
        }

        DirectCapability(String unknown, boolean legacy, boolean sourceRead, boolean targetInstall,
                         String sourceReason, String targetReason, Object backend, Object protocol, boolean reclaiming) {
            this.unknown = unknown; this.legacy = legacy; this.sourceRead = sourceRead; this.targetInstall = targetInstall;
            this.sourceReason = sourceReason; this.targetReason = targetReason;
            this.backend = backend; this.protocol = protocol; this.reclaiming = reclaiming;
        }
    }

    /** The reclaim backend is enabled and working: a swap disk in use, or an active or paused ZRAM. */
    static boolean reclaiming(Map<?, ?> observed, String zramState) {
        return swapGeneration(observed) != null || "Active".equals(zramState) || "Paused".equals(zramState);
    }

    /** Read only the latest Host observation; an absent or mismatched cache cannot grant support. */
    private DirectCapability directCapability(String host) {
        final MemoryStateVO observed;
        try {
            observed = state(host);
        } catch (RuntimeException unreadable) {
            logger.warn(String.format("Cannot read optional direct-migration capability for Host[%s]", host), unreadable);
            return new DirectCapability("HOST_CAPABILITY_UNAVAILABLE");
        }
        if (observed == null || observed.getState() == null) {
            return new DirectCapability("HOST_CAPABILITY_UNKNOWN");
        }
        try {
            Map<?, ?> raw = new Gson().fromJson(observed.getState(), Map.class);
            Map<?, ?> caps = raw != null && raw.get("capabilities") instanceof Map ? (Map<?, ?>) raw.get("capabilities") : null;
            Map<?, ?> direct = caps != null && caps.get("swapDirect") instanceof Map ? (Map<?, ?>) caps.get("swapDirect") : null;
            Map<?, ?> zram = raw != null && raw.get("zram") instanceof Map ? (Map<?, ?>) raw.get("zram") : null;
            Object boot = raw == null ? null : raw.get("bootId");
            // A disk-swap Host proves its swap disk; a ZRAM Host its pool.
            String swap = swapGeneration(raw);
            Object pool = swap != null ? swap : zram == null ? null : zram.get("poolGeneration");
            Object proven = direct == null ? null : swap != null && "swap".equals(direct.get("backend"))
                    ? direct.get("backendGeneration") : direct.get("poolGeneration");
            if (direct == null || !(boot instanceof String) || ((String) boot).isEmpty()
                    || !Objects.equals(boot, direct.get("bootId")) || !Objects.equals(pool, proven)) {
                return new DirectCapability("HOST_CAPABILITY_IDENTITY_UNKNOWN");
            }
            boolean pooled = pool instanceof String && !((String) pool).isEmpty() && !"none".equals(pool);
            // A pool kept after ZRAM was turned off is not a backend in use: the Agent reports a swap disk only
            // while it is in use without a fault, and ZRAM's state is the one the Host's memory state shows.
            String zramState = swap != null ? null : MemoryRepository.zramState((Map<String, Object>) raw,
                    observed.getDesired() == null ? null : new Gson().fromJson(observed.getDesired(), Map.class),
                    observed.getStatus());
            boolean reclaiming = reclaiming(raw, zramState);
            String reason = direct.get("reasonCode") instanceof String ? (String) direct.get("reasonCode") : "HOST_CAPABILITY_UNCONFIRMED";
            if (!direct.containsKey("sourceRead")) {
                boolean supported = pooled && Boolean.TRUE.equals(direct.get("supported"));
                return new DirectCapability(null, true, false, supported, reason, reason, null, null, reclaiming);
            }
            boolean sourceRead = pooled && Boolean.TRUE.equals(direct.get("sourceRead"));
            boolean targetInstall = sourceRead && Boolean.TRUE.equals(direct.get("targetInstall"));
            return new DirectCapability(null, false, sourceRead, targetInstall,
                    direct.get("sourceReasonCode") instanceof String ? (String) direct.get("sourceReasonCode") : reason,
                    direct.get("targetReasonCode") instanceof String ? (String) direct.get("targetReasonCode") : reason,
                    direct.get("backend"), direct.get("protocol"), reclaiming);
        } catch (RuntimeException unreadable) {
            return new DirectCapability("HOST_CAPABILITY_UNREADABLE");
        }
    }

    /** An operator may turn cold-page direct migration off for a cluster or a host. */
    private boolean directDisabled(String host) {
        return !Boolean.TRUE.equals(rcf.getResourceConfigValue(MemoryStandardGlobalConfig.SWAP_DIRECT_ENABLED, host, Boolean.class));
    }

    /** The method chosen from the cached observations, and why it is not the full direct one. */
    static final class Selection {
        final String method;
        final String reason;
        /** The source can read its cold pages back, should the full direct preparation fail. */
        final boolean sourceRead;

        Selection(String method, String reason, boolean sourceRead) {
            this.method = method; this.reason = reason; this.sourceRead = sourceRead;
        }
    }

    private static Selection ordinarySelection(String reason) {
        return new Selection(METHOD_ORDINARY, reason, false);
    }

    /**
     * Chooses from the cached observations only, without an Agent call. Source-direct read needs nothing from the
     * destination: an unknown, older or unqualified destination still gets it when the source qualifies.
     */
    private Selection selectMethod(MigrateVmCmd cmd, String source, String target) {
        // The PRD selection order: the emergency switch of either Host first, then the kind of migration.
        try {
            if (directDisabled(source)) {
                return ordinarySelection("SOURCE SWAP_DIRECT_DISABLED");
            }
            if (directDisabled(target)) {
                return ordinarySelection("TARGET SWAP_DIRECT_DISABLED");
            }
        } catch (RuntimeException failure) {
            logger.warn(String.format("Cannot read optional direct-migration configuration for VM[%s]; "
                    + "continue with ordinary migration", cmd.getVmUuid()), failure);
            return ordinarySelection("SWAP_DIRECT_CONFIGURATION_UNAVAILABLE");
        }
        boolean directCommand = !cmd.isMigrateFromDestination()
                && (cmd.getDisks() == null || cmd.getDisks().isEmpty())
                && !"FullCopy".equals(cmd.getStorageMigrationPolicy())
                && !"IncCopy".equals(cmd.getStorageMigrationPolicy());
        if (!directCommand) {
            return ordinarySelection("SOURCE_DRIVEN_SHARED_STORAGE_PRECOPY_REQUIRED");
        }
        DirectCapability from = directCapability(source);
        if (from.unknown != null) {
            return ordinarySelection("SOURCE " + from.unknown);
        }
        DirectCapability to = directCapability(target);
        if (from.legacy) {
            // An older source Agent: the full direct migration with an equally old destination, or none.
            if (!from.targetInstall) {
                return ordinarySelection("SOURCE " + from.targetReason);
            }
            if (!from.reclaiming) {
                return ordinarySelection("SOURCE " + RECLAIM_BACKEND_UNAVAILABLE);
            }
            if (to.unknown != null) {
                return ordinarySelection("TARGET " + to.unknown);
            }
            if (!to.legacy) {
                return ordinarySelection("SWAP_DIRECT_PROTOCOL_MISMATCH");
            }
            return !to.targetInstall ? ordinarySelection("TARGET " + to.targetReason)
                    : !to.reclaiming ? ordinarySelection("TARGET " + RECLAIM_BACKEND_UNAVAILABLE)
                    : new Selection(METHOD_DIRECT, null, false);
        }
        if (!from.sourceRead) {
            return ordinarySelection("SOURCE " + from.sourceReason);
        }
        // A source whose backend is off or faulty migrates the ordinary way, before any destination capability.
        if (!from.reclaiming) {
            return ordinarySelection("SOURCE " + RECLAIM_BACKEND_UNAVAILABLE);
        }
        // The destination's direct capability (item 6) before the backends (item 7).
        String reason = to.unknown != null ? "TARGET " + to.unknown
                : to.legacy ? (to.targetInstall ? "SWAP_DIRECT_PROTOCOL_MISMATCH" : "TARGET " + to.targetReason)
                : !from.targetInstall ? "SOURCE " + from.targetReason
                : !to.targetInstall ? "TARGET " + to.targetReason
                : !sameProtocol(from.protocol, to.protocol) ? "SWAP_DIRECT_PROTOCOL_MISMATCH"
                : !Objects.equals(from.backend, to.backend) ? "SWAP_DIRECT_BACKEND_MISMATCH"
                : !to.reclaiming ? "TARGET " + RECLAIM_BACKEND_UNAVAILABLE
                : null;
        return reason == null ? new Selection(METHOD_DIRECT, null, true) : new Selection(METHOD_SOURCE_READ, reason, true);
    }

    /** JSON numbers come back as doubles: 2 and 2.0 are the same protocol. */
    private static boolean sameProtocol(Object one, Object other) {
        return one instanceof Number && other instanceof Number && ((Number) one).intValue() == ((Number) other).intValue();
    }

    /**
     * Chooses the migration method once the actual storage and direction parameters are known, before the
     * migrate command is sent. A full direct migration needs a confirmed hold on both Hosts; source-direct read
     * only the source hold. Any other outcome, a failure included, sends the ordinary migration, like the source
     * hold's owner-approved fail-open. A full direct preparation that fails after the destination hold is
     * released still reads the cold pages back when the source can.
     */
    public void prepareMigrationCommand(MigrateVmCmd cmd, String source, String target, Completion completion) {
        final long started = System.nanoTime();
        String vm = cmd.getVmUuid();
        // An earlier migration of this VM that failed leaves its choice behind.
        selections.remove(vm);
        AtomicBoolean answered = new AtomicBoolean();
        // The direct path holds the answer as a Runnable, not the Completion: a lambda that captures a Completion
        // is woven by AsyncSafeAspect, which would fail the migration instead of letting safely() go ordinary.
        Runnable answerDirect = completion::success;
        Consumer<String> ordinary = reason -> {
            if (answered.compareAndSet(false, true)) {
                cmd.setSwapDirect(null);
                migrationSelection(vm, METHOD_ORDINARY, reason, started);
                completion.success();
            }
        };
        BiConsumer<Map<String, Object>, String> sendDirect = (direct, reason) -> {
            if (!answered.compareAndSet(false, true)) {
                return;
            }
            cmd.setSwapDirect(direct);
            // Preserve the global XBZRLE setting; only this command changes.
            cmd.setXbzrle(false);
            migrationSelection(vm, "source".equals(direct.get("mode")) ? METHOD_SOURCE_READ : METHOD_DIRECT, reason, started);
            answerDirect.run();
        };
        // A prior hold left untouched by this migration's preflight is never taken over. A hold confirmed on
        // another management node is recognized by the operation this migration's API derives.
        String confirmed = confirmedHolds.remove(vm);
        String derived = confirmed != null ? null : migrationOperation(vm);
        safely(vm, "cold-page direct migration selection", () -> {
            Selection selection = selectMethod(cmd, source, target);
            MemoryMigrationVO hold = repository.transaction(em -> em.find(MemoryMigrationVO.class, vm));
            boolean sourceHeld = hold != null && hold.operationUuid != null
                    && (confirmed != null ? hold.operationUuid.equals(confirmed)
                            : derived != null && hold.operationUuid.startsWith(derived))
                    && !hold.swapDirect && "Held".equals(hold.status)
                    && "Held".equals(hold.sourceHoldStatus)
                    && source.equals(hold.sourceHostUuid) && target.equals(hold.targetHostUuid);
            if (METHOD_ORDINARY.equals(selection.method)) {
                if (sourceHeld) {
                    // Shown with the hold: why this migration was not a direct one.
                    safely(vm, "direct migration rejection recording", () -> {
                        hold.reason = selection.reason;
                        record(hold);
                    }, () -> { });
                }
                ordinary.accept(selection.reason);
                return;
            }
            if (!sourceHeld) {
                ordinary.accept("SOURCE_MIGRATION_HOLD_UNCONFIRMED");
                return;
            }
            if (METHOD_SOURCE_READ.equals(selection.method)) {
                sourceRead(hold, selection.reason, ordinary, sendDirect);
                return;
            }
            hold.swapDirect = true;
            record(hold);
            prepareDirectTarget(hold, new Completion(null) {
                @Override public void success() {
                    safely(vm, "cold-page direct migration command", () -> {
                        Map<String, Object> direct = directMigrationCommand(vm, source, target);
                        if (direct == null) {
                            fail(error("MEMORY_MIGRATION_HOLD_PENDING", "Direct migration protection is no longer available"));
                            return;
                        }
                        sendDirect.accept(direct, null);
                    }, () -> fail(error("MEMORY_MIGRATION_HOLD_PENDING", "Cannot prepare the direct migration command")));
                }
                @Override public void fail(ErrorCode errorCode) {
                    // The migration method tells the Host's own reason; only the hold itself is to be reconciled.
                    String reason = hold.reason != null ? hold.reason.replace(HOLD_UNCONFIRMED, "")
                            : errorCode == null ? null : errorCode.getDetails();
                    // A source that refused its own preflight cannot read its cold pages back either.
                    boolean readBack = selection.sourceRead && reason != null && !reason.startsWith("SOURCE ");
                    returnToOrdinary(hold, reason, ordinary, readBack ? released -> sourceRead(hold, released, ordinary, sendDirect) : ordinary);
                }
            });
        }, () -> ordinary.accept("SWAP_DIRECT_SELECTION_FAILED"));
    }

    /**
     * Source-direct read: the source reads its cold pages back and sends them as ordinary pages, so only its hold
     * is kept and the destination takes an ordinary stream. The source's own last check decides.
     */
    private void sourceRead(MemoryMigrationVO hold, String reason, Consumer<String> ordinary,
                            BiConsumer<Map<String, Object>, String> sendDirect) {
        String what = "source-direct read preparation";
        safely(hold.vmUuid, what, () -> directPreflight(hold, Side.SOURCE, null, true, sourceState ->
                safely(hold.vmUuid, what + " recording", () -> {
            if (sourceState == null) {
                String refused = hold.reason == null ? reason : hold.reason;
                repository.transaction(em -> {
                    MemoryMigrationVO current = em.find(MemoryMigrationVO.class, hold.vmUuid, LockModeType.PESSIMISTIC_WRITE);
                    if (current != null && hold.operationUuid.equals(current.operationUuid)) {
                        current.reason = MemoryRepository.trim(refused);
                        em.merge(current); em.flush();
                    }
                    return null;
                });
                ordinary.accept(refused);
                return;
            }
            Map<String, Object> command = issueSourceRead(hold, sourceState, reason);
            if (command == null) {
                ordinary.accept(reason);
                return;
            }
            sendDirect.accept(command, reason);
        }, () -> ordinary.accept(reason))), () -> ordinary.accept(reason));
    }

    /**
     * Records the source-direct read command before it leaves. swapDirect stays false on purpose: it means a
     * destination hold and cold pages to bind there, and source-direct read has neither.
     */
    private Map<String, Object> issueSourceRead(MemoryMigrationVO hold, Map<?, ?> sourceState, String reason) {
        return repository.transaction(em -> {
            MemoryMigrationVO current = em.find(MemoryMigrationVO.class, hold.vmUuid, LockModeType.PESSIMISTIC_WRITE);
            if (current == null || !hold.operationUuid.equals(current.operationUuid) || current.swapDirect
                    || !"Held".equals(current.status) || !"Held".equals(current.sourceHoldStatus)) {
                return null;
            }
            Map<String, Object> command = new LinkedHashMap<>();
            command.put("operationUuid", hold.operationUuid);
            command.put("mode", "source");
            command.put("source", sourceState);
            Map<String, Object> issued = new LinkedHashMap<>(command);
            issued.put(DIRECT_COMMAND_ISSUED, true);
            current.swapDirectState = new Gson().toJson(issued);
            current.reason = MemoryRepository.trim(reason);
            em.merge(current); em.flush();
            hold.swapDirect = false; hold.swapDirectState = current.swapDirectState; hold.reason = current.reason;
            return command;
        });
    }

    /**
     * No migrate command has been sent. Release only the target's extra hold and budget; the migration keeps its
     * source hold. Once the release is confirmed {@code released} goes on; a target release that is not confirmed
     * is left for the reconcile and the migration goes the ordinary way.
     */
    private void returnToOrdinary(MemoryMigrationVO hold, String reason, Consumer<String> ordinary, Consumer<String> released) {
        holdSide(hold, Side.TARGET, "release", result -> safely(hold.vmUuid, "return to ordinary migration", () -> {
            if (result != HoldResult.CONFIRMED) {
                logger.error(String.format("VM[%s] cold-page direct hold %s on target Host[%s] was not confirmed"
                        + " released; the migration goes on the ordinary way and the reconcile releases it",
                        hold.vmUuid, hold.operationUuid, hold.targetHostUuid));
                ordinary.accept(reason);
                return;
            }
            boolean[] recorded = {false};
            repository.transaction(em -> {
                MemoryMigrationVO current = em.find(MemoryMigrationVO.class, hold.vmUuid, LockModeType.PESSIMISTIC_WRITE);
                if (current == null || !hold.operationUuid.equals(current.operationUuid)
                        || !"Held".equals(current.sourceHoldStatus) || !"Released".equals(current.targetHoldStatus)) {
                    return null;
                }
                current.swapDirect = false; current.swapDirectState = null;
                current.status = "Held"; current.reason = MemoryRepository.trim(reason);
                em.merge(current); em.flush(); recorded[0] = true; return null;
            });
            if (recorded[0]) {
                hold.swapDirect = false; hold.swapDirectState = null;
                released.accept(reason);
            } else {
                ordinary.accept(reason);
            }
        }, () -> ordinary.accept(reason)));
    }

    /** Writes the platform task progress of the current migration. */
    void taskProgress(String fmt, Object... args) {
        ProgressReportService.taskProgress(fmt, args);
    }

    /** The method chosen for each VM's migration in flight and why it is not cold-page direct. */
    private final Map<String, String[]> selections = new ConcurrentHashMap<>();

    /**
     * The memory migration method a successful migration used and why it is not cold-page direct, or null when no
     * method was chosen. The Agent may still fall back to the ordinary way after a direct method was chosen.
     */
    public String[] migrationOutcome(String vm, Map<String, Object> sent, Map<String, Object> answered) {
        return migrationOutcome(selections.remove(vm), sent, answered);
    }

    /**
     * The outcome of a migration the Agent finished without its answer: only the ordinary way is certain, a direct
     * method may still have fallen back.
     */
    public String[] recoveredMigrationOutcome(String vm) {
        String[] selected = selections.remove(vm);
        return selected != null && METHOD_ORDINARY.equals(selected[0]) ? selected : null;
    }

    static String[] migrationOutcome(String[] selected, Map<String, Object> sent, Map<String, Object> answered) {
        if (selected == null) {
            return null;
        }
        Object fallback = answered == null ? null : answered.get("fallback");
        return sent != null && fallback != null ? new String[]{METHOD_ORDINARY, String.valueOf(fallback)} : selected;
    }

    /** Whether the direct transfer failed and left the VM at the source. When QEMU ended there, the VM is gone. */
    public static boolean directMigrationFailed(Map<String, Object> sent, Map<String, Object> answered, String error) {
        return sent != null && (answered == null || answered.get("fallback") == null)
                && !String.valueOf(error).contains("domain is not running");
    }

    /**
     * Whether the source's disk could not give back memory of the VM. The ordinary way would touch that memory, which
     * ends the VM.
     */
    public static boolean sourceMemoryUnreadable(String error) {
        return String.valueOf(error).contains("cannot give back the page");
    }

    private void migrationSelection(String vm, String method, String reason, long started) {
        selections.put(vm, new String[]{method, reason});
        long elapsed = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started);
        String detail = String.format("VM[%s] migration method=%s, direct eligibility elapsed=%d ms%s", vm,
                method, elapsed, reason == null ? "" : ", reason=" + reason);
        logger.info(detail);
        try {
            taskProgress(MIGRATION_METHOD_PROGRESS, method, reason == null ? "" : reason);
        } catch (RuntimeException unavailable) {
            logger.debug("Migration selection remains in the management-node log", unavailable);
        }
    }

    private void prepareDirectTarget(MemoryMigrationVO hold, Completion completion) {
        Runnable unrecorded = () -> completion.fail(error("MEMORY_RESULT_UNKNOWN",
                "Cold-page direct preparation could not be recorded"));
        safely(hold.vmUuid, "target state request for direct migration", () -> manager.call(hold.targetHostUuid, "state",
                command(hold, hold.targetHostUuid), response -> safely(hold.vmUuid, "target state for direct migration", () -> {
            String pool = backendGeneration(response);
            VmIdentity target = vmIdentity(response, hold.vmUuid);
            if (pool == null || "none".equals(pool) || !target.authoritative || target.present) {
                // Destination pool or VM absence cannot be confirmed.
                completion.fail(error("MEMORY_RESULT_UNKNOWN", "TARGET HOST_CAPABILITY_UNCONFIRMED"));
                return;
            }
            // Persist the destination intent before sending acquire: a lost response
            // must still be recoverable after a management-node restart.
            hold.targetPoolGeneration = pool;
            record(hold);
            holdSide(hold, Side.TARGET, "acquire", acquired -> {
                if (acquired != HoldResult.CONFIRMED) {
                    // Destination active operations were not confirmed held.
                    completion.fail(error("MEMORY_MIGRATION_HOLD_PENDING", "TARGET HOST_CAPABILITY_UNCONFIRMED"));
                    return;
                }
                directPreflight(hold, Side.SOURCE, null, false, sourceState -> directPreflight(hold, Side.TARGET, sourceState, false,
                        targetState -> safely(hold.vmUuid, "cold-page direct preparation recording", () -> {
                    String mismatch = sourceState == null || targetState == null ? null : directMismatch(sourceState, targetState);
                    if (sourceState == null || targetState == null || mismatch != null) {
                        if (mismatch != null) {
                            hold.reason = mismatch;
                        }
                        completion.fail(error("MEMORY_INVALID_REQUEST",
                                hold.reason == null ? "TARGET HOST_CAPABILITY_UNCONFIRMED" : hold.reason));
                        return;
                    }
                    Map<String, Object> prepared = new LinkedHashMap<>();
                    prepared.put("operationUuid", hold.operationUuid);
                    prepared.put("source", sourceState);
                    prepared.put("destination", targetState);
                    hold.swapDirectState = new Gson().toJson(prepared);
                    record(hold);
                    // The first target hold quiesces native writeback. Grant its
                    // temporary quota only after the source estimate is durable.
                    holdSide(hold, Side.TARGET, "acquire", budget -> {
                        if (budget == HoldResult.CONFIRMED) {
                            completion.success();
                        } else {
                            completion.fail(error("MEMORY_MIGRATION_HOLD_PENDING", "Destination writeback budget was not confirmed"));
                        }
                    });
                }, unrecorded)));
            });
        }, unrecorded)), unrecorded);
    }

    /** Why the two prepared ends cannot move cold pages as cold pages, or null. */
    private static String directMismatch(Map<?, ?> source, Map<?, ?> target) {
        if (!Objects.equals(source.get("backend"), target.get("backend"))) {
            return "SWAP_DIRECT_BACKEND_MISMATCH";
        }
        if (!sameProtocol(source.get("protocol"), target.get("protocol"))) {
            return "SWAP_DIRECT_PROTOCOL_MISMATCH";
        }
        return Objects.equals(source.get("compressor"), target.get("compressor")) ? null : "SWAP_DIRECT_COMPRESSOR_MISMATCH";
    }

    /** {@code sourceRead}: the source alone is asked whether it can read its cold pages back. */
    private void directPreflight(MemoryMigrationVO hold, Side side, Map<?, ?> sourceInfo, boolean sourceRead,
                                 Consumer<Map<?, ?>> completion) {
        boolean source = side == Side.SOURCE;
        if (!source && sourceInfo == null) {
            completion.accept(null);
            return;
        }
        String host = source ? hold.sourceHostUuid : hold.targetHostUuid;
        Map<String, Object> query = command(hold, host);
        if (!source) {
            query.put("swapDirectMemoryBytes", sourceInfo.get("memoryBytes"));
            query.put("swapDirectColdBytes", sourceInfo.get("coldBytes"));
            if (sourceInfo.get("coldPoolBytes") != null) {
                query.put("swapDirectColdPoolBytes", sourceInfo.get("coldPoolBytes"));
            }
            Object pages = writebackPages(sourceInfo);
            if (pages != null) {
                query.put("swapDirectWritebackPages", pages);
            }
        }
        query.put("swapDirectPreflight", true); query.put("swapDirectSource", source);
        query.put("swapDirectMode", sourceRead ? "source" : "full");
        query.put("poolGeneration", source ? hold.poolGeneration : hold.targetPoolGeneration);
        query.put("expectedInstanceGeneration", source ? hold.sourceInstanceGeneration : null);
        Runnable unready = () -> completion.accept(null);
        safely(hold.vmUuid, side + " cold-page preflight request", () -> manager.call(host, "state", query, response -> {
            Map<?, ?>[] ready = new Map<?, ?>[1];
            safely(hold.vmUuid, side + " cold-page preflight", () -> {
                Object raw = response != null && response.isSuccess() && response.state != null
                        ? response.state.get("swapDirect") : null;
                Map<?, ?> info = raw instanceof Map ? (Map<?, ?>) raw : null;
                if (info != null && Boolean.TRUE.equals(info.get("supported")) && info.get("protocol") instanceof Number
                        && host.equals(info.get("hostUuid"))
                        && Objects.equals(query.get("poolGeneration"), info.get("poolGeneration"))) {
                    ready[0] = info;
                } else {
                    hold.reason = side + " cold-page preflight: " + (info != null && info.get("reasonCode") != null
                            ? info.get("reasonCode") : MemoryOptimizationManager.failure(response));
                }
            }, () -> { });
            completion.accept(ready[0]);
        }), unready);
    }

    /** Only a persisted, fully held operation may reach the hypervisor command. */
    public Map<String, Object> directMigrationCommand(String vm, String source, String target) {
        return repository.transaction(em -> {
            MemoryMigrationVO hold = em.find(MemoryMigrationVO.class, vm, LockModeType.PESSIMISTIC_WRITE);
            if (hold == null || !hold.swapDirect || "Released".equals(hold.status)) {
                return null;
            }
            if (!"Held".equals(hold.status) || !"Held".equals(hold.sourceHoldStatus) || !"Held".equals(hold.targetHoldStatus)
                    || !source.equals(hold.sourceHostUuid) || !target.equals(hold.targetHostUuid) || hold.swapDirectState == null) {
                throw new MemoryOperationException(error("MEMORY_MIGRATION_HOLD_PENDING",
                        "Cold-page direct migration is not prepared on both Hosts"));
            }
            Map<String, Object> command = new Gson().fromJson(hold.swapDirectState, Map.class);
            // Recorded before the command leaves; a failed write sends the migration the ordinary way.
            Map<String, Object> issued = new LinkedHashMap<>(command);
            issued.put(DIRECT_COMMAND_ISSUED, true);
            hold.swapDirectState = new Gson().toJson(issued); em.merge(hold); em.flush();
            return command;
        });
    }

    public void recordDirectMigrationResult(String vm, Map<String, Object> request, Map<String, Object> result, boolean source) {
        if (request == null || result == null) {
            return;
        }
        try {
            repository.transaction(em -> {
                MemoryMigrationVO hold = em.find(MemoryMigrationVO.class, vm, LockModeType.PESSIMISTIC_WRITE);
                // A full direct migration or a source-direct read issued for this operation.
                if (hold == null || hold.swapDirectState == null || !hold.operationUuid.equals(request.get("operationUuid"))) {
                    return null;
                }
                Map<String, Object> recorded = new Gson().fromJson(hold.swapDirectState, Map.class);
                if (recorded == null) {
                    recorded = new LinkedHashMap<>();
                }
                recorded.put(source ? "sourceResult" : "destinationResult", result);
                hold.swapDirectState = new Gson().toJson(recorded); em.merge(hold); em.flush(); return null;
            });
        } catch (RuntimeException failure) {
            // The task progress below still tells what the migration did.
            logger.warn(String.format("Cannot record cold-page migration result for VM[%s]", vm), failure);
        }
        try {
            if (source && result.get("fallback") != null) {
                // The source Agent's last check, or QEMU before it sent any memory, refused
                // the direct path and the Agent went on with an ordinary migration.
                logger.info(String.format("VM[%s] migration method=ordinary, reason=%s", vm, result.get("fallback")));
                taskProgress(MIGRATION_METHOD_PROGRESS, METHOD_ORDINARY, String.valueOf(result.get("fallback")));
            }
            // Both ends report the counters under QEMU's names: the Agent drops libvirt's prefix.
            if (source && Boolean.TRUE.equals(result.get("source-only"))) {
                taskProgress(
                        "Cold-page migration: source-direct read, swapped-in pages sent %s, cached pages sent %s",
                        result.get("swapin-pages-sent"), result.get("cached-pages-sent"));
            } else if (source && Boolean.TRUE.equals(result.get("managed"))) {
                taskProgress(
                        "Cold-page migration: compressed objects %s, compressed payload bytes %s, backing pages sent %s, cached pages sent %s",
                        result.get("compressed-objects-sent"), result.get("compressed-bytes-sent"),
                        result.get("backing-pages-sent"), result.get("cached-pages-sent"));
            }
        } catch (RuntimeException failure) {
            // Accounting must not turn a completed hypervisor migration into a
            // failed VM placement callback or prevent its hold reconciliation.
            logger.warn(String.format("Cannot report cold-page migration counters for VM[%s]", vm), failure);
        }
    }

    private Map<String, Object> command(MemoryMigrationVO hold) {
        return command(hold, hold.sourceHostUuid);
    }

    private Map<String, Object> command(MemoryMigrationVO hold, String host) {
        Map<String, Object> command = new LinkedHashMap<>();
        command.put("hostUuid", host); command.put("operationUuid", hold.operationUuid);
        command.put("resourceUuid", hold.vmUuid); return command;
    }

    /** Attempts at a hold while the Host answers that another change is still in progress. */
    private static final int HOLD_ATTEMPTS = 6;
    /** Seconds a busy destination is waited for before its migration goes another way. */
    private static final int TARGET_HOLD_WAIT_SECONDS = 3;

    /** Recorded with an unconfirmed side before the Host's own reason. */
    private static final String HOLD_UNCONFIRMED = "Migration hold result must be reconciled: ";

    /** Whether the source Agent confirmed a hold action. */
    private enum HoldResult { CONFIRMED, UNCONFIRMED }

    /** A cold-page direct migration holds both Hosts; every other migration holds only its source. */
    private void hold(MemoryMigrationVO hold, String action, Consumer<HoldResult> completion) {
        holdSide(hold, Side.SOURCE, action, source -> {
            if (!hold.swapDirect) {
                completion.accept(source);
                return;
            }
            holdSide(hold, Side.TARGET, action, target -> completion.accept(
                    source == HoldResult.CONFIRMED && target == HoldResult.CONFIRMED
                            ? HoldResult.CONFIRMED : HoldResult.UNCONFIRMED));
        });
    }

    private void holdSide(MemoryMigrationVO hold, Side side, String action, Consumer<HoldResult> completion) {
        holdSide(hold, side, action, 1, completion, new AtomicBoolean());
    }

    private void holdSide(MemoryMigrationVO hold, Side side, String action, int attempt, Consumer<HoldResult> completion,
                          AtomicBoolean completed) {
        boolean source = side == Side.SOURCE;
        String host = source ? hold.sourceHostUuid : hold.targetHostUuid;
        String pool = source ? hold.poolGeneration : hold.targetPoolGeneration;
        String status = source ? hold.sourceHoldStatus : hold.targetHoldStatus;
        String what = String.format("migration hold %s %s on %s Host[%s]", action, hold.operationUuid,
                source ? "source" : "target", host);
        Runnable unconfirmed = () -> finishHold(completed, completion, HoldResult.UNCONFIRMED);
        // A retry runs outside the migration callback: a failed Host lookup there, like any other step,
        // leaves the side unconfirmed for the reconcile and lets the migration go on.
        safely(hold.vmUuid, what + " request", () -> {
            if ("release".equals(action) && ("Released".equals(status) || pool == null || !hostExists(host))) {
                // The side was already released, its acquire was never sent, or its Host is gone.
                recordHoldResult(hold, side, "Released", null);
                finishHold(completed, completion, HoldResult.CONFIRMED);
                return;
            }
            Map<String, Object> command = command(hold, host);
            command.put("holdAction", action); command.put("poolGeneration", pool);
            if (!source && "acquire".equals(action) && hold.swapDirectState != null) {
                Map<?, ?> prepared = new Gson().fromJson(hold.swapDirectState, Map.class);
                Object pages = writebackPages((Map<?, ?>) prepared.get("source"));
                if (pages != null) {
                    command.put("writebackPages", pages);
                }
            }
            manager.call(host, "migration-hold", command, response -> {
                long wait = response == null || response.retryAfterSeconds == null ? 5 : Math.max(1, response.retryAfterSeconds);
                boolean again = source || "release".equals(action)
                        ? attempt < HOLD_ATTEMPTS : attempt * wait <= TARGET_HOLD_WAIT_SECONDS;
                if (response != null && response.isSuccess() && "Converging".equals(response.status) && again) {
                    safely(hold.vmUuid, what + " retry scheduling", () -> manager.later(
                            () -> holdSide(hold, side, action, attempt + 1, completion, completed), wait), unconfirmed);
                    return;
                }
                boolean confirmed = MemoryResultRules.succeeded(hold.operationUuid, response);
                safely(hold.vmUuid, what + " result recording", () -> {
                    recordHoldResult(hold, side, confirmed ? ("acquire".equals(action) ? "Held" : "Released") : "Unknown",
                            confirmed ? null : MemoryRepository.trim(HOLD_UNCONFIRMED
                                    + MemoryOptimizationManager.failure(response)));
                    finishHold(completed, completion, confirmed ? HoldResult.CONFIRMED : HoldResult.UNCONFIRMED);
                }, unconfirmed);
            });
        }, unconfirmed);
    }

    /** Without cold-page direct migration the source side's result is the hold's own. */
    private void recordHoldResult(MemoryMigrationVO hold, Side side, String status, String reason) {
        if (side == Side.SOURCE) {
            hold.sourceHoldStatus = status;
        } else {
            hold.targetHoldStatus = status;
        }
        if (hold.swapDirect) {
            if (reason != null) {
                hold.reason = MemoryRepository.trim(side + " " + reason);
            }
            record(hold, side);
        } else {
            record(hold, status, reason);
        }
    }

    private void finishHold(AtomicBoolean completed, Consumer<HoldResult> completion, HoldResult result) {
        if (completed.compareAndSet(false, true)) {
            completion.accept(result);
        }
    }

    @Override public void beforeMigrateVm(VmInstanceInventory vm, String target) { }

    @Override public void afterMigrateVm(VmInstanceInventory vm, String source, NoErrorCompletion completion) {
        AtomicBoolean completed = new AtomicBoolean();
        Runnable finish = () -> {
            if (completed.compareAndSet(false, true)) {
                completion.done();
            }
        };
        safely(vm.getUuid(), "migration completion bookkeeping", () -> {
            MemoryMigrationVO hold = repository.transaction(em ->
                    em.find(MemoryMigrationVO.class, vm.getUuid(), LockModeType.PESSIMISTIC_WRITE));
            if (hold == null || source == null || source.equals(hold.sourceHostUuid)) {
                releaseAfterIdentityCheck(vm.getUuid(), MigrationResult.MIGRATED, new NoErrorCompletion() {
                    @Override public void done() { finish.run(); }
                });
                return;
            }
            // The platform callback may describe a later hop than the source/target stored in an older hold.
            // Reconcile against VmPlacement and the recorded hosts instead of treating the callback source as
            // that old hold's source.
            if (!reconcilingHolds.add(hold.operationUuid)) {
                // A periodic or operator recovery already owns this hold and will finish its reconciliation.
                finish.run();
                return;
            }
            Runnable releaseClaim = () -> {
                reconcilingHolds.remove(hold.operationUuid);
                finish.run();
            };
            safely(vm.getUuid(), "later migration hold reconciliation", () -> reconcileMigrationHold(vm.getUuid(), hold.operationUuid, new Completion(null) {
                @Override public void success() { releaseClaim.run(); }
                @Override public void fail(ErrorCode errorCode) {
                    logger.warn(String.format("VM[%s] prior migration hold remains unknown after a later migration%s",
                            vm.getUuid(), errorCode == null ? "" : ": " + errorCode.getDetails()));
                    releaseClaim.run();
                }
            }), releaseClaim);
        }, finish);
    }

    @Override public void failedToMigrateVm(VmInstanceInventory vm, String target, ErrorCode error, NoErrorCompletion completion) {
        releaseAfterIdentityCheck(vm.getUuid(), MigrationResult.FAILED, completion);
    }

    /** Where the platform's migration left the VM: on the target, or still on the source. */
    private enum MigrationResult { MIGRATED, FAILED }

    /** The source or target Host of a migration hold. */
    private enum Side { SOURCE, TARGET }

    /** Whether a target with no service-owned pool can be treated as a completed bind. */
    private enum BindingRequirement { ALLOW_NO_POOL, REQUIRE_BINDING }

    /** Whether an unanswered target identity query fails the inspection or counts as an Unknown target. */
    private enum TargetReplyPolicy { REQUIRED, ALLOW_UNKNOWN }

    private void releaseAfterIdentityCheck(String vm, MigrationResult result, NoErrorCompletion completion) {
        AtomicBoolean completed = new AtomicBoolean();
        AtomicReference<String> claimedOperation = new AtomicReference<>();
        Runnable finish = () -> {
            if (completed.compareAndSet(false, true)) {
                String operation = claimedOperation.getAndSet(null);
                if (operation != null) {
                    reconcilingHolds.remove(operation);
                }
                completion.done();
            }
        };
        safely(vm, "migration completion bookkeeping", () -> {
            MemoryMigrationVO hold = repository.transaction(em ->
                    em.find(MemoryMigrationVO.class, vm, LockModeType.PESSIMISTIC_WRITE));
            if (hold == null || "Released".equals(hold.status)) {
                finish.run();
                return;
            }
            if (hold.operationUuid == null || !reconcilingHolds.add(hold.operationUuid)) {
                // Another callback, observation, or operator recovery owns this hold.
                finish.run(); return;
            }
            claimedOperation.set(hold.operationUuid);
            verifyMigrationIdentities(hold, result, (safe, source) -> safely(vm, "migration identity verification", () -> {
                    if (!safe) {
                        finish.run();
                        return;
                    }
                    if (result == MigrationResult.MIGRATED) {
                        rebind(recoveryOperation(hold), Side.TARGET, rebound -> safely(vm, "target VM rebinding", () -> {
                                if (!rebound) {
                                    finish.run();
                                    return;
                                }
                                releaseRecoveredHold(hold, releaseThenFinish(hold, "after migration", finish));
                        }, finish));
                    } else {
                        // The source VM is still the verified instance after a failed
                        // migration. Restore its VM binding; revoking it here would
                        // silently drop optimization for the still-running VM.
                        rebindSource(recoveryOperation(hold), source, rebound -> safely(vm, "source VM rebinding", () -> {
                                if (rebound) {
                                    releaseRecoveredHold(hold, releaseThenFinish(hold, "after failed migration", finish));
                                } else {
                                    finish.run();
                                }
                        }, finish));
                    }
            }, finish));
        }, finish);
    }

    /** A hold that cannot be released stays recorded for the periodic reconciliation; the callback still completes. */
    private Completion releaseThenFinish(MemoryMigrationVO hold, String stage, Runnable finish) {
        return new Completion(null) {
            @Override public void success() { finish.run(); }
            @Override public void fail(ErrorCode errorCode) {
                logger.error(String.format("VM[%s] migration hold %s from source Host[%s] to target Host[%s] was not"
                        + " released %s; the periodic reconciliation releases it: %s", hold.vmUuid, hold.operationUuid,
                        hold.sourceHostUuid, hold.targetHostUuid, stage, errorCode == null ? "" : errorCode.getDetails()));
                finish.run();
            }
        };
    }

    private void verifyMigrationIdentities(MemoryMigrationVO hold, MigrationResult result,
                                           BiConsumer<Boolean, VmIdentity> completion) {
        Runnable onFailure = () -> completion.accept(false, null);
        safely(hold.vmUuid, "migration identity query", () -> inspectMigrationIdentities(hold, TargetReplyPolicy.ALLOW_UNKNOWN, (source, target) -> {
            safely(hold.vmUuid, "migration identity result", () -> {
                    if (target.authoritative && target.present) {
                        hold.targetInstanceGeneration = target.generation;
                        record(hold);
                    }
                    boolean sourceExpected = source.authoritative && source.present && hold.sourceInstanceGeneration != null
                            && hold.sourceInstanceGeneration.equals(source.generation);
                    boolean targetExpected = targetExpected(hold, target);
                    boolean sourceAbsent = source.authoritative && !source.present;
                    boolean targetAbsent = target.authoritative && !target.present;
                    boolean safe = result == MigrationResult.MIGRATED
                            ? targetExpected && sourceAbsent : sourceExpected && targetAbsent;
                    if (!safe) {
                        hold.status = "Unknown";
                        hold.reason = "Source/target VM instance identity was not conclusively verified";
                        record(hold);
                    }
                    completion.accept(safe, source);
            }, onFailure);
        }, onFailure), onFailure);
    }

    /**
     * The migrated instance is on the target. Its generation, given by the target's
     * ZRAM service, is needed only to bind it; a target without a service-owned pool
     * has nothing to bind, even when its service is not running. A running service
     * whose pool could not be read may still own one, so it proves nothing.
     * A cold-page direct migration always needs the target instance generation.
     */
    private boolean targetExpected(MemoryMigrationVO hold, VmIdentity target) {
        return target.authoritative && target.present && !target.poolUnread
                && (target.generation != null || !directCommandIssued(hold) && (target.featureAbsent || target.poolAbsent));
    }

    /** Marks a direct row whose command was handed to the hypervisor; it is never sent to an Agent. */
    private static final String DIRECT_COMMAND_ISSUED = "commandIssued";

    /**
     * Only a migration whose direct command was issued, and not turned back to ordinary by the source Agent, puts
     * cold pages in the target pool. Any other direct row follows the ordinary identity and binding rules;
     * its target hold is still released.
     */
    private static boolean directCommandIssued(MemoryMigrationVO hold) {
        if (!hold.swapDirect || hold.swapDirectState == null) {
            return false;
        }
        Map<?, ?> state = new Gson().fromJson(hold.swapDirectState, Map.class);
        if (state == null || !Boolean.TRUE.equals(state.get(DIRECT_COMMAND_ISSUED))) {
            return false;
        }
        Object source = state.get("sourceResult");
        return !(source instanceof Map && ((Map<?, ?>) source).get("fallback") != null);
    }

    /** What a Host's VM inventory proves about one VM: nothing, its absence or its presence. */
    private enum Presence { UNKNOWN, ABSENT, PRESENT }

    /**
     * Why a lifecycle binding found no generation to send, or null when there is nothing to do:
     * only a VM proven absent, with no generation left, has nothing to revoke.
     */
    static String lifecycleFailure(VmIdentity identity, MemoryAgentResponse response) {
        return identity.authoritative && !identity.present ? "VM_INSTANCE_NOT_FOUND"
                : "VM_IDENTITY_UNKNOWN: " + MemoryOptimizationManager.failure(response);
    }

    static final class VmIdentity {
        final boolean authoritative;
        final boolean present;
        final String generation;
        /** The inventory says the Host has no ZRAM to bind the VM to. */
        final boolean featureAbsent;
        /** The Host's ZRAM service is running but the Agent could not read its pool. */
        final boolean poolUnread;
        /** A fresh Agent response explicitly shows no service-owned pool on this Host. */
        final boolean poolAbsent;
        VmIdentity(Presence presence, String generation, MemoryAgentResponse inventory) {
            this.authoritative = presence != Presence.UNKNOWN
                    && (inventory == null || Boolean.TRUE.equals(inventory.state.get("inventoryComplete")));
            this.present = presence == Presence.PRESENT;
            this.generation = generation;
            this.featureAbsent = inventory != null && targetHasNoZram(inventory);
            Object zram = inventory == null ? null : inventory.state.get("zram");
            this.poolUnread = zram instanceof Map && "active".equals(((Map<?, ?>) zram).get("serviceState"))
                    && !(((Map<?, ?>) zram).get("pool") instanceof Map);
            this.poolAbsent = inventory != null && !poolUnread && targetHasNoPool(inventory);
        }
    }

    private void inspectMigrationIdentities(MemoryMigrationVO hold, TargetReplyPolicy targetReply,
                                            BiConsumer<VmIdentity, VmIdentity> completion, Runnable onFailure) {
        AtomicBoolean delivered = new AtomicBoolean();
        BiConsumer<VmIdentity, VmIdentity> deliver = (source, target) -> {
            if (delivered.compareAndSet(false, true)) {
                completion.accept(source, target);
            }
        };
        Runnable fail = () -> {
            if (delivered.compareAndSet(false, true)) {
                onFailure.run();
            }
        };
        // Automatic reconciliation can still verify a VM that moved beyond the recorded target.
        safely(hold.vmUuid, "source VM identity request", () -> identityOn(hold, hold.sourceHostUuid,
                sourceIdentity -> safely(hold.vmUuid, "source VM identity query", () -> {
                Runnable targetFailure = targetReply == TargetReplyPolicy.REQUIRED ? fail : () ->
                        deliver.accept(sourceIdentity, new VmIdentity(Presence.UNKNOWN, null, null));
                safely(hold.vmUuid, "target VM identity request", () ->
                        targetIdentityOn(hold, targetIdentity -> safely(hold.vmUuid,
                                "target VM identity query", () -> deliver.accept(sourceIdentity, targetIdentity),
                                targetFailure)), targetFailure);
        }, fail)), fail);
    }

    private void rebind(MemoryMigrationVO hold, Side side, Consumer<Boolean> completion) {
        rebind(hold, side, BindingRequirement.ALLOW_NO_POOL, completion);
    }

    /**
     * A source Host that its fresh state shows without a service-owned pool, like one that reclaims to a swap
     * disk, has no VM binding to restore: its ZRAM service is not running and would fail the bind.
     */
    private void rebindSource(MemoryMigrationVO hold, VmIdentity source, Consumer<Boolean> completion) {
        if (!source.poolUnread && (source.featureAbsent || source.poolAbsent)) {
            completion.accept(true);
            return;
        }
        rebind(hold, Side.SOURCE, completion);
    }

    private void rebind(MemoryMigrationVO hold, Side side, BindingRequirement requirement, Consumer<Boolean> completion) {
        AtomicBoolean completed = new AtomicBoolean();
        Consumer<Boolean> finish = rebound -> {
            if (completed.compareAndSet(false, true)) {
                completion.accept(rebound);
            }
        };
        Runnable onFailure = () -> finish.accept(false);
        boolean target = side == Side.TARGET;
        Map<String, Object> command = command(hold, target ? hold.targetHostUuid : hold.sourceHostUuid);
        command.put("action", "bind"); command.put("scope", "VM");
        command.put("expectedInstanceGeneration", target && hold.targetInstanceGeneration != null
                ? hold.targetInstanceGeneration : hold.sourceInstanceGeneration);
        String host = target ? hold.targetHostUuid : hold.sourceHostUuid;
        if (target) {
            safely(hold.vmUuid, "target VM state query for rebinding", () -> manager.call(host, "state", command(hold, host), response ->
                    safely(hold.vmUuid, "target VM rebind", () -> {
                VmIdentity identity = vmIdentity(response, hold.vmUuid);
                if (!identity.authoritative || !identity.present) {
                    finish.accept(false);
                } else if (!identity.poolUnread && (identity.featureAbsent || identity.poolAbsent)) {
                    // Only fresh Agent state can prove that no target ZRAM binding is needed. The cold pages
                    // of a direct migration are in the target pool, so its target must be bound.
                    // A disk-swap target keeps them in kernel swap, where no service binding exists.
                    finish.accept(requirement == BindingRequirement.ALLOW_NO_POOL
                            && (!hold.swapDirect || swapGeneration(response.state) != null));
                } else if (identity.generation == null || identity.poolUnread
                        || (requirement == BindingRequirement.REQUIRE_BINDING
                        && !identity.generation.equals(hold.targetInstanceGeneration))) {
                    finish.accept(false);
                } else {
                    if (hold.targetInstanceGeneration == null) {
                        command.put("expectedInstanceGeneration", identity.generation);
                    }
                    sendVmBinding(hold, host, command, "target VM bind", finish, onFailure);
                }
            }, onFailure)), onFailure);
            return;
        }
        sendVmBinding(hold, host, command, "source VM bind", finish, onFailure);
    }

    /** A bind carries the VM's current reclaim participation, so a migration keeps the VM's opt-out. */
    private void sendVmBinding(MemoryMigrationVO hold, String host, Map<String, Object> command, String what,
                               Consumer<Boolean> finish, Runnable onFailure) {
        safely(hold.vmUuid, what + " request", () -> {
            command.put("participation", participation(hold.vmUuid));
            manager.call(host, "vm-efficiency", command, result -> safely(hold.vmUuid, what + " result",
                    () -> finish.accept(MemoryResultRules.succeeded(hold.operationUuid, result)), onFailure));
        }, onFailure);
    }

    private String participation(String vmUuid) {
        return "deny".equals(repository.vmReclaimMode(vmUuid)) ? "deny" : "allow";
    }

    /** Bind existing/rerun VMs only after a confirmed Host policy and fresh inventory. */
    void reconcileObservedBindings(String host, MemoryAgentResponse response) {
        MemoryStateVO state = state(host);
        if (state == null || state.getAppliedRevision() == null
                || state.getAppliedRevision() != state.getDesiredRevision()
                || !"Succeeded".equals(state.getStatus())
                || response == null || !response.isSuccess() || response.state == null
                || !Boolean.TRUE.equals(response.state.get("inventoryComplete"))
                || !(response.state.get("vms") instanceof Map)
                // A disk-swap Host runs no ZRAM service to bind its VMs to.
                || swapGeneration(response.state) != null) {
            return;
        }
        Map<?, ?> vms = (Map<?, ?>) response.state.get("vms");
        List<String> vmUuids = new ArrayList<>();
        for (Map.Entry<?, ?> item : vms.entrySet()) {
            if (item.getKey() instanceof String && item.getValue() instanceof Map) {
                vmUuids.add((String) item.getKey());
            }
        }
        Map<String, String> modes;
        try {
            modes = repository.vmReclaimModes(vmUuids);
        } catch (RuntimeException e) {
            logger.warn("VM memory configuration is unknown on Host " + host, e);
            return;
        }
        Set<String> candidates = new LinkedHashSet<>();
        for (Map.Entry<?, ?> item : vms.entrySet()) {
            if (!(item.getKey() instanceof String) || !(item.getValue() instanceof Map)) {
                continue;
            }
            String uuid = (String) item.getKey();
            String generation = instanceGeneration(response, uuid);
            if (generation == null) {
                continue;
            }
            Map<?, ?> vm = (Map<?, ?>) item.getValue();
            String mode = modes.get(uuid);
            if (mode == null) {
                logger.warn("VM memory configuration is unknown: " + uuid);
                continue;
            }
            // The service reports its binding as binding_generation and binding_mode.
            if (generation.equals(vm.get("binding_generation")) && mode.equals(vm.get("binding_mode"))) {
                continue;
            }
            candidates.add(uuid);
        }
        List<String> batch = new ArrayList<>(bindingCursor.next(host, candidates, VM_BIND_BATCH));
        Round round = new Round(String.format("Host[%s] VM memory optimization bindings", host), batch.size());
        for (String uuid : batch) {
            // One binding per VM at a time: a VM busy with a long operation would otherwise
            // collect the same request again at every observation.
            if (!reconcilingBindings.add(uuid)) {
                round.finished(uuid, null);
                continue;
            }
            // Route to the VM owner and reread placement/generation/config inside its lifecycle queue.
            AtomicBoolean done = new AtomicBoolean();
            try {
                manager.reconcileVmConfiguration(uuid, reply -> {
                    if (done.compareAndSet(false, true)) {
                        reconcilingBindings.remove(uuid);
                        round.finished(uuid, reply != null && reply.isSuccess() ? null : MemoryOptimizationManager.failure(reply));
                    }
                });
            } catch (RuntimeException failure) {
                // A request that could not be sent releases the VM for the next observation.
                if (done.compareAndSet(false, true)) {
                    reconcilingBindings.remove(uuid);
                    round.finished(uuid, String.valueOf(failure.getMessage()));
                }
            }
        }
    }

    /** One round of Agent calls; its failures are logged once, as an error, when the last call returns. */
    static final class Round {
        private final String what;
        private final AtomicInteger pending;
        private final Map<String, String> failures = new ConcurrentHashMap<>();
        private final Consumer<String> errors;

        Round(String what, int calls) { this(what, calls, logger::error); }

        Round(String what, int calls, Consumer<String> errors) {
            this.what = what; this.pending = new AtomicInteger(calls); this.errors = errors;
        }

        void finished(String resource, String failure) {
            if (failure != null) {
                failures.put(resource, failure);
            }
            if (pending.decrementAndGet() == 0 && !failures.isEmpty()) {
                errors.accept(String.format("%s: %d failed and are tried again: %s",
                        what, failures.size(), new TreeMap<>(failures)));
            }
        }
    }

    private static String stateString(MemoryAgentResponse response, String... keys) {
        if (response == null || response.state == null) {
            return null;
        }
        for (String key : keys) {
            String value = findString(response.state, key);
            if (value != null) {
                return value;
            }
        }
        return null;
    }

    private static String findString(Object value, String key) {
        if (value instanceof Map) {
            for (Map.Entry<?, ?> entry : ((Map<?, ?>) value).entrySet()) {
                if (key.equals(entry.getKey()) && entry.getValue() instanceof String
                        && !((String) entry.getValue()).trim().isEmpty()) {
                    return (String) entry.getValue();
                }
                String nested = findString(entry.getValue(), key);
                if (nested != null) {
                    return nested;
                }
            }
        } else if (value instanceof Iterable) {
            for (Object item : (Iterable<?>) value) {
                String nested = findString(item, key);
                if (nested != null) {
                    return nested;
                }
            }
        }
        return null;
    }

    static String instanceGeneration(MemoryAgentResponse response, String vm) {
        if (response == null || response.state == null || !(response.state.get("vms") instanceof Map)) {
            return null;
        }
        Object value = ((Map<?, ?>) response.state.get("vms")).get(vm);
        if (!(value instanceof Map)) {
            return null;
        }
        Object generation = ((Map<?, ?>) value).get("instanceGeneration");
        if (generation == null) {
            generation = ((Map<?, ?>) value).get("instance_generation");
        }
        return generation instanceof String && !((String) generation).trim().isEmpty() ? (String) generation : null;
    }

    static boolean inventoryComplete(MemoryAgentResponse response) {
        return response != null && response.isSuccess() && response.state != null
                && Boolean.TRUE.equals(response.state.get("inventoryComplete"))
                && response.state.get("vms") instanceof Map;
    }

    static VmIdentity vmIdentity(MemoryAgentResponse response, String vm) {
        // Only a successful reply is evidence about the VM; a failed one stays Unknown whatever it carries.
        if (response == null || !response.isSuccess() || response.state == null) {
            return new VmIdentity(Presence.UNKNOWN, null, null);
        }
        Object raw = response.state.get("vms");
        // An empty vms map is only proof of absence when the Agent explicitly
        // declares that the inventory is complete. A partial/failed snapshot
        // must remain Unknown.
        if (!(raw instanceof Map)) {
            return new VmIdentity(Presence.UNKNOWN, null, null);
        }
        Object value = ((Map<?, ?>) raw).get(vm);
        if (!(value instanceof Map)) {
            return Boolean.TRUE.equals(response.state.get("inventoryComplete"))
                    ? new VmIdentity(Presence.ABSENT, null, response)
                    : new VmIdentity(Presence.UNKNOWN, null, response);
        }
        Object generation = ((Map<?, ?>) value).get("instanceGeneration");
        if (generation == null) {
            generation = ((Map<?, ?>) value).get("instance_generation");
        }
        return new VmIdentity(Presence.PRESENT, generation instanceof String && !((String) generation).trim().isEmpty()
                ? (String) generation : null, response);
    }

    private static boolean targetHasNoZram(MemoryAgentResponse response) {
        Map<?, ?> capabilities = capabilities(response);
        if (capabilities == null || !Boolean.FALSE.equals(capabilities.get("zram"))) {
            return false;
        }
        // Agent discover_capabilities reports zram=false for both a known
        // unsupported platform and an unavailable/old service. Only the
        // former is an authoritative no-ZRAM result. In particular,
        // SERVICE_RECLAIM_CAPABILITY_UNKNOWN must remain Unknown when the
        // target still has a configured ZRAM service.
        Object rawReason = capabilities.get("zramReasonCode");
        if (!(rawReason instanceof String)) {
            return false;
        }
        String reason = (String) rawReason;
        return "UNSUPPORTED_ARCHITECTURE".equals(reason)
                || "UNSUPPORTED_OS_RELEASE".equals(reason)
                || "UNSUPPORTED_PAGE_SIZE".equals(reason)
                || "UNSUPPORTED_RECLAIM_KERNEL".equals(reason)
                || "ABI_INCOMPLETE".equals(reason);
    }

    private static boolean targetHasNoPool(MemoryAgentResponse response) {
        if (response == null || response.state == null) {
            return false;
        }
        String generation = stateString(response, "poolGeneration", "pool_generation");
        if ("none".equals(generation)) {
            return true;
        }
        Map<?, ?> caps = capabilities(response);
        return caps != null && Boolean.FALSE.equals(caps.get("service"))
                && Boolean.FALSE.equals(response.state.get("managed"));
    }

    /** Host removal is never blocked: an offline Host or state-query failure cannot prove a drain. */
    @Override public void preDeleteHost(HostInventory host) throws HostException {
        warnOfRemainingPool(host.getUuid());
    }

    /** A failed state read only loses this warning; the deletion goes on. */
    @ExceptionSafe @Deferred
    private void warnOfRemainingPool(String host) {
        Defer.guard(() -> logger.error(String.format("failed to read memory optimization state of Host[%s] before"
                + " deletion; the deletion continues", host)));
        MemoryStateVO state = state(host);
        if (state != null && hasPoolGeneration(state.getState())) {
            logger.warn(String.format("deleting Host[%s] with memory optimization state %s; its local ZRAM pool and"
                    + " service state remain on the Host until it is drained or reinstalled", host, state.getStatus()));
        }
    }
    @Override public void beforeDeleteHost(HostInventory host) { }
    // HostBase calls this before HostCascadeExtension removes HostVO. Cleanup
    // belongs to the cascade CLEANUP phase, not this misleadingly named hook.
    @Override public void afterDeleteHost(HostInventory host) { }

    @Override public void vmJustAfterDeleteFromDbExtensionPoint(VmInstanceInventory vm, String accountUuid) {
        repository.cleanupDeletedResources();
    }

    /* VM starts bind to the current instance; ordinary VM lifecycle operations do not revoke it. */
    @Override public String preStartVm(VmInstanceInventory inv) { return null; }
    @Override public void beforeStartVm(VmInstanceInventory inv) { }
    @Override public void afterStartVm(VmInstanceInventory inv) { safely(inv, () -> lifecycleBinding(inv)); }
    @Override public void failedToStartVm(VmInstanceInventory inv, ErrorCode reason) { }
    @Override public String preStopVm(VmInstanceInventory inv) { return null; }
    @Override public void beforeStopVm(VmInstanceInventory inv) { }
    @Override public void afterStopVm(VmInstanceInventory inv) { }
    @Override public void failedToStopVm(VmInstanceInventory inv, ErrorCode reason) { }
    @Override public void afterFailedToStopVm(VmInstanceInventory inv, ErrorCode reason) { }
    @Override public boolean needStopBeforeDestroy(VmInstanceInventory inv) { return false; }
    @Override public String preDestroyVm(VmInstanceInventory inv) { return null; }
    @Override public void beforeDestroyVm(VmInstanceInventory inv) { }
    @Override public void afterDestroyVm(VmInstanceInventory inv) { }
    @Override public void failedToDestroyVm(VmInstanceInventory inv, ErrorCode reason) { }

    /** The VM operation does not depend on its memory binding; the next observation binds it again. */
    @ExceptionSafe @Deferred
    static void safely(VmInstanceInventory inv, Runnable binding) {
        Defer.guard(() -> logger.error(String.format(
                "VM[%s] memory optimization binding was not updated; the next observation binds it again", inv.getUuid())));
        binding.run();
    }

    @ExceptionSafe @Deferred
    private void safely(String vmUuid, String what, Runnable action, Runnable onFailure) {
        Defer.guard(() -> {
            logger.error(String.format("VM[%s] %s failed; the migration callback was completed", vmUuid, what));
            onFailure.run();
        });
        action.run();
    }

    private void lifecycleBinding(VmInstanceInventory inv) {
        String host = inv.getHostUuid() == null ? inv.getLastHostUuid() : inv.getHostUuid();
        if (host == null || !lifecycleOptimizationEnabled(host)) {
            return;
        }
        String operation = "vm-lifecycle-bind-" + inv.getUuid();
        Map<String, Object> query = new LinkedHashMap<>();
        query.put("hostUuid", host); query.put("operationUuid", operation);
        query.put("resourceUuid", inv.getUuid());
        // A failed notification is logged with its VM, Host and operation; the next observation binds again.
        Round round = new Round(String.format("VM memory optimization %s on Host[%s] (operation %s)",
                "bind", host, operation), 1);
        manager.call(host, "state", query, response -> {
            // VM-scoped Agent mutations are generation guarded; never bind a replacement
            // instance using a stale VM UUID alone.
            VmIdentity identity = vmIdentity(response, inv.getUuid());
            String generation = identity.authoritative && identity.present ? identity.generation : null;
            if (generation == null) {
                round.finished(inv.getUuid(), lifecycleFailure(identity, response));
                return;
            }
            Map<String, Object> command = new LinkedHashMap<>();
            command.put("hostUuid", host); command.put("operationUuid", operation);
            command.put("resourceUuid", inv.getUuid()); command.put("scope", "VM");
            command.put("action", "bind"); command.put("expectedInstanceGeneration", generation);
            try {
                command.put("participation", participation(inv.getUuid()));
            } catch (RuntimeException e) {
                round.finished(inv.getUuid(), "VM_CONFIGURATION_UNKNOWN");
                return;
            }
            manager.call(host, "vm-efficiency", command, reply -> {
                boolean succeeded = MemoryResultRules.succeeded(operation, reply);
                round.finished(inv.getUuid(), succeeded ? null : MemoryOptimizationManager.failure(reply));
            });
        });
    }

    /**
     * VM lifecycle notifications are only relevant while a configured memory feature can run.
     * Missing rows/configuration and explicit unsupported verdicts are safe to skip; unknown
     * capability fields retain the legacy notification behavior for older Agents.
     */
    private boolean lifecycleOptimizationEnabled(String host) {
        MemoryStateVO hostState = state(host);
        if (hostState == null) {
            return false;
        }
        Map<String, Object> observed = hostState.getState() == null ? null
                : MemoryObservationRules.readJson(hostState.getState(), Map.class,
                String.format("Host[%s] stored memory observation is unreadable", host));
        return MemoryRepository.lifecycleOptimizationEnabled(hostState,
                observed == null ? Collections.emptyMap() : observed);
    }

    /** Unknown holds being reconciled on this management node, by hold operation. */
    private final Set<String> reconcilingHolds = ConcurrentHashMap.newKeySet();
    /** Preparing or Held holds whose VM is not migrating: when this node first saw each so, by source and operation. */
    private final Map<String, Long> settledHolds = new ConcurrentHashMap<>();
    /** The migration callback releases a hold seconds after its VM settles; one still held later was left behind. */
    private long settledHoldGraceMillis = TimeUnit.MINUTES.toMillis(5);

    /**
     * After a fresh observation of a migration source, reconcile each of its
     * Unknown holds; an unresolved hold otherwise keeps reclaim paused on its source.
     * A hold that cannot be proven yet is tried again at the next observation.
     */
    void reconcileUnknownMigrationHolds(String sourceHost) {
        // Also the hold of a deleted VM: no migration callback will ever release it.
        List<MemoryMigrationVO> holds = new ArrayList<>(repository.unknownOrOrphanedHolds(sourceHost));
        holds.addAll(settledHoldsLeftBehind(sourceHost));
        List<MemoryMigrationVO> started = new ArrayList<>();
        for (MemoryMigrationVO hold : holds) {
            if (reconcilingHolds.add(hold.operationUuid)) {
                started.add(hold);
            }
        }
        Round round = new Round(String.format("Host[%s] migration holds", sourceHost), started.size());
        for (MemoryMigrationVO hold : started) {
            reconcileMigrationHold(hold.vmUuid, hold.operationUuid, new Completion(null) {
                @Override public void success() {
                    reconcilingHolds.remove(hold.operationUuid);
                    settledHolds.remove(sourceHost + "/" + hold.operationUuid);
                    logger.info(String.format("VM[%s] migration hold reconciled", hold.vmUuid));
                    round.finished(hold.vmUuid, null);
                }
                @Override public void fail(ErrorCode errorCode) {
                    reconcilingHolds.remove(hold.operationUuid);
                    round.finished(hold.vmUuid, String.format("hold %s unresolved: %s", hold.operationUuid, errorCode.getDetails()));
                }
            });
        }
    }

    /** Whether the observations of its source have seen the hold settled for the grace period. */
    private boolean leftBehind(MemoryMigrationVO hold) {
        Long seen = settledHolds.get(hold.sourceHostUuid + "/" + hold.operationUuid);
        return seen != null && System.currentTimeMillis() - seen >= settledHoldGraceMillis;
    }

    /**
     * A management node that restarts during a migration leaves its Preparing or Held hold with no
     * callback to release it. The VM is Migrating for as long as any node migrates it, so a hold whose
     * VM has been out of Migrating for the grace period is reconciled like an Unknown one.
     */
    private List<MemoryMigrationVO> settledHoldsLeftBehind(String sourceHost) {
        List<MemoryMigrationVO> settled = repository.settledHolds(sourceHost);
        long now = System.currentTimeMillis();
        Set<String> current = new HashSet<>();
        List<MemoryMigrationVO> leftBehind = new ArrayList<>();
        for (MemoryMigrationVO hold : settled) {
            String key = sourceHost + "/" + hold.operationUuid;
            current.add(key);
            if (now - settledHolds.computeIfAbsent(key, ignored -> now) >= settledHoldGraceMillis) {
                leftBehind.add(hold);
            }
        }
        settledHolds.keySet().removeIf(key -> key.startsWith(sourceHost + "/") && !current.contains(key));
        return leftBehind;
    }

    private boolean vmStoppedOrDeleted(String vmUuid) {
        MemoryRepository.VmPlacement vm = repository.vmPlacement(vmUuid);
        return vm == null || vm.state == VmInstanceState.Stopped || vm.state == VmInstanceState.Destroyed;
    }

    /**
     * The operator's exit for a hold the automatic reconcile cannot prove: the VM
     * runs on its confirmed current Host, or is stopped when it is null. The platform
     * and recorded Hosts must agree before the hold is released.
     */
    void recoverMigrationHold(String vmUuid, String confirmedHost, Completion completion) {
        MemoryMigrationVO hold = repository.transaction(em -> em.find(MemoryMigrationVO.class, vmUuid));
        if (hold == null || "Released".equals(hold.status)) {
            completion.fail(error("MEMORY_INVALID_REQUEST", "VM has no unresolved memory migration hold")); return;
        }
        MemoryRepository.VmPlacement vm = repository.vmPlacement(vmUuid);
        VmInstanceState vmState = vm == null ? null : vm.state;
        String vmHost = vm == null ? null : vm.hostUuid;
        boolean running = confirmedHost != null;
        if (running && (vmState != VmInstanceState.Running || !confirmedHost.equals(vmHost))
                || !running && vmState != VmInstanceState.Stopped) {
            completion.fail(error("MEMORY_INVALID_REQUEST", String.format("VM is %s on Host[%s]; confirm the migration"
                    + " current Host it runs on, or none for a stopped VM", vmState, vmHost))); return;
        }
        if (!reconcilingHolds.add(hold.operationUuid)) {
            completion.fail(error("MEMORY_MIGRATION_HOLD_PENDING", "The hold is being reconciled; try again")); return;
        }
        Completion done = new Completion(completion) {
            @Override public void success() { reconcilingHolds.remove(hold.operationUuid); completion.success(); }
            @Override public void fail(ErrorCode errorCode) { reconcilingHolds.remove(hold.operationUuid); completion.fail(errorCode); }
        };
        startRecovery(hold, confirmedHost, done);
    }

    /*
     * Each recovery step takes the recovery's Completion: an exception in a step fails it
     * (AsyncSafeAspect), which frees the hold for a retry.
     */
    private void startRecovery(MemoryMigrationVO hold, String confirmedHost, Completion done) {
        inspectMigrationIdentities(hold, TargetReplyPolicy.REQUIRED,
                (source, target) -> recoverLocated(hold, confirmedHost, source, target, done),
                () -> done.fail(unknown("Migration identity query")));
    }

    /** No confirmed Host means the operator confirms a stopped VM. */
    private void recoverLocated(MemoryMigrationVO hold, String confirmedHost,
                                VmIdentity source, VmIdentity target, Completion done) {
        boolean running = confirmedHost != null;
        if (running && !Arrays.asList(hold.sourceHostUuid, hold.targetHostUuid).contains(confirmedHost)) {
            recoverOnCurrentHost(hold, confirmedHost, source, target, done);
            return;
        }
        // The side that is bound needs its instance generation; a target without a pool needs none.
        boolean onSource = source.authoritative && source.present && source.generation != null
                && target.authoritative && !target.present;
        boolean onTarget = targetExpected(hold, target) && source.authoritative && !source.present;
        boolean nowhere = source.authoritative && !source.present && target.authoritative && !target.present;
        boolean confirmed = !running ? nowhere : confirmedHost.equals(hold.sourceHostUuid) ? onSource : onTarget;
        if (!confirmed) {
            done.fail(error("MEMORY_INVALID_REQUEST", String.format("Hosts do not show the VM only %s: source %s,"
                    + " target %s", running ? "on Host[" + confirmedHost + "]" : "stopped",
                    describe(source), describe(target))));
            return;
        }
        if (!running) {
            releaseRecoveredHold(hold, done);
            return;
        }
        if (confirmedHost.equals(hold.sourceHostUuid)) {
            // The hold keeps its acquire identity, which tells whether the acquire was sent.
            MemoryMigrationVO operation = recoveryOperation(hold);
            operation.sourceInstanceGeneration = source.generation;
            rebindSource(operation, source, rebound -> {
                if (rebound) {
                    releaseRecoveredHold(hold, done);
                } else {
                    done.fail(unknown("Source VM rebinding"));
                }
            });
            return;
        }
        if (target.generation != null) {
            hold.targetInstanceGeneration = target.generation;
            record(hold);
        }
        // A target without a service-owned pool has nothing to bind; a direct migration's target always has one.
        if (directCommandIssued(hold) || target.generation != null && !target.featureAbsent && !target.poolAbsent && !target.poolUnread) {
            rebind(recoveryOperation(hold), Side.TARGET, rebound -> {
                if (rebound) {
                    releaseRecoveredHold(hold, done);
                } else {
                    done.fail(unknown("Target VM binding"));
                }
            });
        } else {
            releaseRecoveredHold(hold, done);
        }
    }

    /**
     * A later ordinary migration may move a VM beyond the two Hosts recorded by an older hold.
     * Only use the platform's current placement when the original source authoritatively shows
     * absence and the recorded target does not contradict it. Bind the verified current instance,
     * unless its Host has no service-owned pool, before releasing the original source hold.
     */
    private void recoverOnCurrentHost(MemoryMigrationVO hold, String currentHost,
                                      VmIdentity source, VmIdentity target, Completion completion) {
        AtomicBoolean answered = new AtomicBoolean();
        Completion once = new Completion(completion) {
            @Override public void success() {
                if (answered.compareAndSet(false, true)) {
                    completion.success();
                }
            }
            @Override public void fail(ErrorCode errorCode) {
                if (!answered.compareAndSet(false, true)) {
                    return;
                }
                String reason = errorCode == null ? "Current-host migration hold recovery remains unknown"
                        : MemoryRepository.trim(errorCode.getDetails());
                safely(hold.vmUuid, "unresolved current-host hold recording", () -> record(hold, "Unknown", reason), () -> { });
                completion.fail(errorCode);
            }
        };
        if (!source.authoritative || source.present || target.present) {
            once.fail(error("MEMORY_RESULT_UNKNOWN", "Source absence or the current VM location cannot be proven"));
            return;
        }
        Runnable unverified = () -> once.fail(error("MEMORY_RESULT_UNKNOWN", "Current VM placement cannot be verified"));
        safely(hold.vmUuid, String.format("current placement check on Host[%s]", currentHost), () -> {
            if (!currentPlacement(repository.vmPlacement(hold.vmUuid), currentHost)) {
                once.fail(error("MEMORY_RESULT_UNKNOWN", "Current VM placement changed during migration hold recovery"));
                return;
            }
            MemoryMigrationVO operation = recoveryOperation(hold);
            operation.targetHostUuid = currentHost;
            // The VM reached this Host by a later ordinary migration: its pool proves its binding, not the old
            // direct migration. The original hold is still released on both of its Hosts.
            operation.swapDirect = false;
            AtomicBoolean releaseStarted = new AtomicBoolean();
            identityOn(operation, currentHost, identity -> {
                if (!identity.present || !targetExpected(operation, identity)) {
                    once.fail(error("MEMORY_RESULT_UNKNOWN", "Current VM identity or memory pool cannot be verified"));
                    return;
                }
                Runnable release = () -> safely(hold.vmUuid, String.format(
                        "current placement check on Host[%s] before source hold release", currentHost), () -> {
                    if (!currentPlacement(repository.vmPlacement(hold.vmUuid), currentHost)) {
                        once.fail(error("MEMORY_RESULT_UNKNOWN", "Current VM placement changed before source hold release"));
                        return;
                    }
                    if (!releaseStarted.compareAndSet(false, true)) {
                        return;
                    }
                    releaseRecoveredHold(hold, once);
                }, () -> once.fail(error("MEMORY_RESULT_UNKNOWN", "Current VM placement cannot be verified before source hold release")));
                // Like the recorded target, a current Host proven to have no service-owned pool has nothing to bind.
                if (identity.featureAbsent || identity.poolAbsent) {
                    release.run();
                    return;
                }
                safely(hold.vmUuid, String.format("current placement check on Host[%s] before binding", currentHost), () -> {
                    if (!currentPlacement(repository.vmPlacement(hold.vmUuid), currentHost)) {
                        once.fail(error("MEMORY_RESULT_UNKNOWN", "Current VM placement changed during migration hold recovery"));
                        return;
                    }
                    operation.targetInstanceGeneration = identity.generation;
                    rebind(operation, Side.TARGET, BindingRequirement.REQUIRE_BINDING, rebound -> {
                        if (!rebound) {
                            once.fail(error("MEMORY_RESULT_UNKNOWN", "Current VM binding remains unknown"));
                            return;
                        }
                        release.run();
                    });
                }, unverified);
            });
        }, unverified);
    }

    private static boolean currentPlacement(MemoryRepository.VmPlacement placement, String host) {
        return placement != null && placement.state == VmInstanceState.Running && host.equals(placement.hostUuid);
    }

    private ErrorCode unknown(String step) {
        return error("MEMORY_RESULT_UNKNOWN", step + " remains unknown");
    }

    /**
     * A recovery/reconcile bind is a new Agent operation: the hold's UUID may already
     * be journaled for the migration's bind. Only the release uses it.
     */
    private static MemoryMigrationVO recoveryOperation(MemoryMigrationVO hold) {
        MemoryMigrationVO operation = new MemoryMigrationVO();
        operation.vmUuid = hold.vmUuid; operation.operationUuid = Platform.getUuid();
        operation.sourceHostUuid = hold.sourceHostUuid; operation.targetHostUuid = hold.targetHostUuid;
        operation.poolGeneration = hold.poolGeneration;
        operation.sourceInstanceGeneration = hold.sourceInstanceGeneration;
        operation.targetInstanceGeneration = hold.targetInstanceGeneration;
        // Binding follows the migration actually made; releasing still uses the hold's own row.
        operation.swapDirect = directCommandIssued(hold);
        operation.status = hold.status;
        return operation;
    }

    private void identityOn(MemoryMigrationVO hold, String host, Consumer<VmIdentity> completion) {
        identityOn(hold, host, command(hold, host), completion);
    }

    private void identityOn(MemoryMigrationVO hold, String host, Map<String, Object> query, Consumer<VmIdentity> completion) {
        if (!hostExists(host)) {
            completion.accept(new VmIdentity(Presence.ABSENT, null, null));
            return;
        }
        manager.call(host, "state", query, response -> {
            // An answer that cannot be read proves nothing about the VM; the caller is answered either way.
            VmIdentity[] identity = {new VmIdentity(Presence.UNKNOWN, null, null)};
            safely(hold.vmUuid, String.format("VM identity read on Host[%s]", host),
                    () -> identity[0] = vmIdentity(response, hold.vmUuid), () -> { });
            if (hold.swapDirectState != null && response != null && response.state != null
                    && response.state.get("swapDirectResult") instanceof Map) {
                recordDirectMigrationResult(hold.vmUuid, command(hold),
                        (Map<String, Object>) response.state.get("swapDirectResult"), false);
            }
            completion.accept(identity[0]);
        });
    }

    /** The target of a cold-page direct migration also reports the migration's result counters. */
    private void targetIdentityOn(MemoryMigrationVO hold, Consumer<VmIdentity> completion) {
        Map<String, Object> query = command(hold, hold.targetHostUuid);
        if (hold.swapDirect) {
            query.put("swapDirectResult", true);
        }
        identityOn(hold, hold.targetHostUuid, query, completion);
    }

    private boolean hostExists(String host) {
        return repository.hostExists(host);
    }

    private static String describe(VmIdentity identity) {
        return !identity.authoritative ? "unknown" : identity.present ? "has it" : "does not have it";
    }

    /** Close locally only when both identities prove acquire was never sent; a partial identity remains Unknown. */
    private void releaseRecoveredHold(MemoryMigrationVO hold, Completion completion) {
        boolean acquireNotSent = hold.poolGeneration == null && hold.sourceInstanceGeneration == null;
        if (hold.swapDirect && hold.poolGeneration != null && hold.sourceInstanceGeneration != null) {
            // Each Host releases its own hold; a deleted Host's side is closed locally.
            hold(hold, "release", result -> {
                if (result == HoldResult.CONFIRMED) {
                    completion.success();
                } else {
                    completion.fail(error("MEMORY_RESULT_UNKNOWN", "Migration hold release remains unknown"));
                }
            });
            return;
        }
        if (acquireNotSent) {
            hold.status = "Released"; hold.reason = "Migration preflight failed before native hold acquire"; record(hold);
            completion.success();
            return;
        }
        if (!hostExists(hold.sourceHostUuid)) {
            // A deleted source Host has no release endpoint, so close the hold locally after placement is proven.
            hold.status = "Released"; hold.reason = "Source Host no longer exists"; record(hold);
            completion.success();
            return;
        }
        if (hold.poolGeneration == null || hold.sourceInstanceGeneration == null) {
            hold.status = "Unknown";
            hold.reason = "Migration hold identity is incomplete; source release cannot be proven safe";
            record(hold);
            completion.fail(error("MEMORY_RESULT_UNKNOWN", hold.reason));
            return;
        }
        hold(hold, "release", result -> {
            if (result == HoldResult.CONFIRMED) {
                completion.success();
            } else {
                completion.fail(error("MEMORY_RESULT_UNKNOWN", "Source migration hold release remains unknown"));
            }
        });
    }

    /** Never retries a hold without identity evidence. */
    void reconcileMigrationHold(String vmUuid, String operationUuid, Completion completion) {
        AtomicBoolean completed = new AtomicBoolean();
        Completion once = new Completion(null) {
            @Override public void success() {
                if (completed.compareAndSet(false, true)) {
                    completion.success();
                }
            }
            @Override public void fail(ErrorCode errorCode) {
                if (completed.compareAndSet(false, true)) {
                    completion.fail(errorCode);
                }
            }
        };
        safely(vmUuid, "migration hold read", () -> {
            MemoryMigrationVO hold = repository.transaction(em -> em.find(MemoryMigrationVO.class, vmUuid,
                    LockModeType.PESSIMISTIC_WRITE));
            // A newer hold of the VM is not the claimed one; its own migration owns it.
            if (hold == null || "Released".equals(hold.status) || !operationUuid.equals(hold.operationUuid)) {
                once.success();
                return;
            }
            // No pool/instance identity means preflight failed before native
            // acquire was sent. It is safe to close only when authoritative
            // inventories and the platform still place the VM on the source.
            final boolean acquireNotSent = hold.poolGeneration == null && hold.sourceInstanceGeneration == null;
            inspectMigrationIdentities(hold, TargetReplyPolicy.ALLOW_UNKNOWN, (source, target) -> safely(vmUuid, "migration hold reconciliation", () -> {
                MemoryRepository.VmPlacement placement = repository.vmPlacement(vmUuid);
                if (placement != null && placement.state == VmInstanceState.Running && placement.hostUuid != null
                        && !Arrays.asList(hold.sourceHostUuid, hold.targetHostUuid).contains(placement.hostUuid)) {
                    recoverOnCurrentHost(hold, placement.hostUuid, source, target, once);
                    return;
                }
                boolean sourceExpected = source.authoritative && source.present && hold.sourceInstanceGeneration != null
                        && hold.sourceInstanceGeneration.equals(source.generation);
                boolean targetExpected = targetExpected(hold, target);
                boolean sourceAbsent = source.authoritative && !source.present;
                boolean targetAbsent = target.authoritative && !target.present;
                if (acquireNotSent && source.present && targetAbsent) {
                    List<String> currentHosts = repository.targets("VM", vmUuid);
                    if (currentHosts.size() == 1 && hold.sourceHostUuid.equals(currentHosts.get(0))) {
                        hold.status = "Released";
                        hold.reason = "Migration preflight failed before native hold acquire";
                        record(hold);
                        once.success();
                        return;
                    }
                }
                if (target.authoritative && target.present) {
                    hold.targetInstanceGeneration = target.generation;
                    record(hold);
                }
                // The source still runs the instance the hold was taken for, or the platform places the running VM
                // there as another instance (it restarted on the source, like a VM found on a third Host).
                boolean onSource = sourceExpected || source.authoritative && source.present && source.generation != null
                        && currentPlacement(placement, hold.sourceHostUuid);
                if (onSource && targetAbsent) {
                    // Restore the binding of the instance that runs there rather than revoking the VM that must
                    // continue to be optimized. The hold keeps its acquire identity for the release.
                    MemoryMigrationVO operation = recoveryOperation(hold);
                    operation.sourceInstanceGeneration = source.generation;
                    rebindSource(operation, source, rebound -> {
                        if (!rebound) {
                            once.fail(error("MEMORY_RESULT_UNKNOWN", "Source VM rebinding remains unknown"));
                            return;
                        }
                        releaseRecoveredHold(hold, once);
                    });
                } else if (targetExpected && sourceAbsent) {
                    // The target is the only VM instance. Rebind it before removing
                    // the source hold; an unknown/both-present state stays held.
                    MemoryMigrationVO operation = recoveryOperation(hold);
                    rebind(operation, Side.TARGET, rebound -> {
                        if (!rebound) {
                            once.fail(error("MEMORY_RESULT_UNKNOWN", "Target VM binding remains unknown"));
                            return;
                        }
                        releaseRecoveredHold(hold, once);
                    });
                } else if (sourceAbsent && targetAbsent && vmStoppedOrDeleted(vmUuid)) {
                    // No instance is left to protect; the source only needs its hold released.
                    releaseRecoveredHold(hold, once);
                } else {
                    hold.status = "Unknown";
                    hold.reason = "Migration reconcile found zero or multiple VM identities";
                    record(hold);
                    once.fail(error("MEMORY_RESULT_UNKNOWN", hold.reason));
                }
            }, () -> once.fail(error("MEMORY_RESULT_UNKNOWN", "Migration hold reconciliation failed"))),
                    () -> once.fail(error("MEMORY_RESULT_UNKNOWN", "Migration identity query failed")));
        }, () -> once.fail(error("MEMORY_RESULT_UNKNOWN", "Migration hold could not be read")));
    }

    private ErrorCode error(String code, String message) { return MemoryErrors.error(code, message); }
}
