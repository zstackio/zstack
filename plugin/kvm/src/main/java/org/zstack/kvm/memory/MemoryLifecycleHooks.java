package org.zstack.kvm.memory;

import com.google.gson.JsonObject;
import com.google.gson.Gson;
import org.springframework.beans.factory.annotation.Autowired;
import org.zstack.core.Platform;
import org.zstack.core.defer.Defer;
import org.zstack.core.defer.Deferred;
import org.zstack.header.core.Completion;
import org.zstack.header.core.ExceptionSafe;
import org.zstack.header.core.NoErrorCompletion;
import org.zstack.header.errorcode.ErrorCode;
import org.zstack.header.host.*;
import org.zstack.header.vm.*;
import org.zstack.utils.Utils;
import org.zstack.utils.logging.CLogger;
import javax.persistence.LockModeType;
import java.util.*;
import java.util.function.BiConsumer;
import java.util.function.Consumer;
import java.util.function.Function;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

/** Never changes CPU controller, multipath, VM XML or the migration data path. */
public class MemoryLifecycleHooks implements VmInstanceMigrateExtensionPoint, HostDeleteExtensionPoint,
        VmInstanceStartExtensionPoint, VmInstanceStopExtensionPoint, VmInstanceDestroyExtensionPoint,
        VmJustAfterDeleteFromDbExtensionPoint {
    private static final CLogger logger = Utils.getLogger(MemoryLifecycleHooks.class);
    /** VMs bound per Host in one round. */
    private static final int VM_BIND_BATCH = 32;
    @Autowired private MemoryRepository repository;
    @Autowired private MemoryOptimizationManager manager;
    private final MemoryBatchCursor bindingCursor = new MemoryBatchCursor();

    private MemoryStateVO state(String host) { return repository.state(host); }

    private static Map<?, ?> capabilities(MemoryAgentResponse response) {
        Object value = response == null || response.state == null ? null : response.state.get("capabilities");
        return value instanceof Map ? (Map<?, ?>) value : null;
    }

    /** Only a service-owned ZRAM pool creates a migration hold. KSM-only state does not. */
    private boolean managedZram(String host) {
        MemoryStateVO state = state(host);
        return state != null && hasPoolGeneration(state.getState());
    }

    private void record(MemoryMigrationVO hold) {
        repository.transaction(em -> {
            MemoryMigrationVO existing = em.find(MemoryMigrationVO.class, hold.vmUuid, LockModeType.PESSIMISTIC_WRITE);
            if (existing != null && !Objects.equals(existing.operationUuid, hold.operationUuid)) {
                return null;
            }
            em.merge(hold); em.flush(); return null;
        });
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
        AtomicBoolean answered = new AtomicBoolean();
        Runnable allowMigration = () -> {
            if (answered.compareAndSet(false, true)) {
                completion.success();
            }
        };
        safely(vm.getUuid(), String.format("source Host[%s] memory state read before migration", vm.getHostUuid()), () -> {
            if (!managedZram(vm.getHostUuid())) {
                allowMigration.run();
                return;
            }
            // After a prior hold is recovered this migration takes its own hold once; meeting a hold again allows it.
            Runnable reserveAgain = () -> reserveAndHold(vm, target, allowMigration, allowMigration);
            reserveAndHold(vm, target, () -> recoverPriorHoldBeforeMigration(vm, target, reserveAgain, allowMigration),
                    allowMigration);
        }, allowMigration);
    }

    private void reserveAndHold(VmInstanceInventory vm, String target, Runnable onPriorHold, Runnable allowMigration) {
        MemoryMigrationVO hold = new MemoryMigrationVO();
        hold.vmUuid = vm.getUuid(); hold.operationUuid = Platform.getUuid();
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
                String pool = inventoryComplete(response)
                        ? stateString(response, "poolGeneration", "pool_generation") : null;
                String instance = instanceGeneration(response, hold.vmUuid);
                if (targetHasNoZram(response) || (inventoryComplete(response) && targetHasNoPool(response))
                        || "none".equals(pool)) {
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

    /** Whether the source Agent confirmed a hold action. */
    private enum HoldResult { CONFIRMED, UNCONFIRMED }

    private void hold(MemoryMigrationVO hold, String action, Consumer<HoldResult> completion) {
        hold(hold, action, 1, completion);
    }

    private void hold(MemoryMigrationVO hold, String action, int attempt, Consumer<HoldResult> completion) {
        AtomicBoolean completed = new AtomicBoolean();
        hold(hold, action, attempt, completion, completed);
    }

    private void hold(MemoryMigrationVO hold, String action, int attempt, Consumer<HoldResult> completion,
                      AtomicBoolean completed) {
        Map<String, Object> command = command(hold);
        command.put("holdAction", action); command.put("poolGeneration", hold.poolGeneration);
        String what = String.format("migration hold %s %s on source Host[%s]", action, hold.operationUuid,
                hold.sourceHostUuid);
        Runnable unconfirmed = () -> finishHold(completed, completion, HoldResult.UNCONFIRMED);
        safely(hold.vmUuid, what + " request", () -> manager.call(hold.sourceHostUuid, "migration-hold", command, response -> {
            if (response != null && response.isSuccess() && "Converging".equals(response.status) && attempt < HOLD_ATTEMPTS) {
                safely(hold.vmUuid, what + " retry scheduling", () -> manager.later(
                        () -> hold(hold, action, attempt + 1, completion, completed),
                        response.retryAfterSeconds == null ? 5 : Math.max(1, response.retryAfterSeconds)), unconfirmed);
                return;
            }
            boolean confirmed = MemoryResultRules.succeeded(hold.operationUuid, response);
            safely(hold.vmUuid, what + " result recording", () -> {
                record(hold, confirmed ? ("acquire".equals(action) ? "Held" : "Released") : "Unknown", confirmed ? null
                        : MemoryRepository.trim("Migration hold result must be reconciled: "
                        + MemoryOptimizationManager.failure(response)));
                finishHold(completed, completion, confirmed ? HoldResult.CONFIRMED : HoldResult.UNCONFIRMED);
            }, unconfirmed);
        }), unconfirmed);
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
            verifyMigrationIdentities(hold, result, safe -> safely(vm, "migration identity verification", () -> {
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
                        rebind(recoveryOperation(hold), Side.SOURCE, rebound -> safely(vm, "source VM rebinding", () -> {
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

    private void verifyMigrationIdentities(MemoryMigrationVO hold, MigrationResult result, Consumer<Boolean> completion) {
        Runnable onFailure = () -> completion.accept(false);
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
                    completion.accept(safe);
            }, onFailure);
        }, onFailure), onFailure);
    }

    /**
     * The migrated instance is on the target. Its generation, given by the target's
     * ZRAM service, is needed only to bind it; a target without a service-owned pool
     * has nothing to bind, even when its service is not running. A running service
     * whose pool could not be read may still own one, so it proves nothing.
     */
    private boolean targetExpected(MemoryMigrationVO hold, VmIdentity target) {
        return target.authoritative && target.present && !target.poolUnread
                && (target.generation != null || target.featureAbsent || target.poolAbsent);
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
                        identityOn(hold, hold.targetHostUuid, targetIdentity -> safely(hold.vmUuid,
                                "target VM identity query", () -> deliver.accept(sourceIdentity, targetIdentity),
                                targetFailure)), targetFailure);
        }, fail)), fail);
    }

    private void rebind(MemoryMigrationVO hold, Side side, Consumer<Boolean> completion) {
        rebind(hold, side, BindingRequirement.ALLOW_NO_POOL, completion);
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
                    // Only fresh Agent state can prove that no target ZRAM binding is needed.
                    finish.accept(requirement == BindingRequirement.ALLOW_NO_POOL);
                } else if (identity.generation == null || identity.poolUnread
                        || (requirement == BindingRequirement.REQUIRE_BINDING
                        && !identity.generation.equals(hold.targetInstanceGeneration))) {
                    finish.accept(false);
                } else {
                    if (hold.targetInstanceGeneration == null) {
                        command.put("expectedInstanceGeneration", identity.generation);
                    }
                    safely(hold.vmUuid, "target VM bind request", () -> manager.call(host, "vm-efficiency", command,
                            result -> safely(hold.vmUuid, "target VM bind result", () -> finish.accept(
                                    MemoryResultRules.succeeded(hold.operationUuid, result)), onFailure)), onFailure);
                }
            }, onFailure)), onFailure);
            return;
        }
        safely(hold.vmUuid, "source VM bind request", () -> manager.call(host, "vm-efficiency", command,
                response -> safely(hold.vmUuid, "source VM bind result", () -> finish.accept(
                        MemoryResultRules.succeeded(hold.operationUuid, response)), onFailure)), onFailure);
    }

    /** Bind existing/rerun VMs only after a confirmed Host policy and fresh inventory. */
    void reconcileObservedBindings(String host, MemoryAgentResponse response) {
        MemoryStateVO state = state(host);
        if (state == null || state.getAppliedRevision() == null
                || state.getAppliedRevision() != state.getDesiredRevision()
                || !"Succeeded".equals(state.getStatus())
                || response == null || !response.isSuccess() || response.state == null
                || !Boolean.TRUE.equals(response.state.get("inventoryComplete"))
                || !(response.state.get("vms") instanceof Map)) {
            return;
        }
        Map<?, ?> vms = (Map<?, ?>) response.state.get("vms");
        Map<String, Map<String, Object>> candidates = new LinkedHashMap<>();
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
            // The service reports its binding as binding_generation and binding_mode.
            if (generation.equals(vm.get("binding_generation")) && "auto".equals(vm.get("binding_mode"))) {
                continue;
            }
            Map<String, Object> command = new LinkedHashMap<>();
            command.put("hostUuid", host); command.put("operationUuid", UUID.randomUUID().toString().replace("-", ""));
            command.put("resourceUuid", uuid); command.put("scope", "VM"); command.put("action", "bind");
            command.put("expectedInstanceGeneration", generation);
            candidates.put(uuid, command);
        }
        List<String> batch = new ArrayList<>(bindingCursor.next(host, candidates.keySet(),
                VM_BIND_BATCH));
        Round round = new Round(String.format("Host[%s] VM memory optimization bindings", host), batch.size());
        for (String uuid : batch) {
            Map<String, Object> command = candidates.get(uuid);
            String operation = (String) command.get("operationUuid");
            // Advance even on a failure; the next authoritative sample binds it again.
            manager.call(host, "vm-efficiency", command, reply -> round.finished(uuid,
                    MemoryResultRules.succeeded(operation, reply) ? null : String.format("%s (operation %s)",
                            reply == null ? "AGENT_UNREACHABLE" : reply.reasonCode, operation)));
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
            rebind(operation, Side.SOURCE, rebound -> {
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
        // A target without a service-owned pool has nothing to bind.
        if (target.generation != null && !target.featureAbsent && !target.poolAbsent && !target.poolUnread) {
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
        operation.status = hold.status;
        return operation;
    }

    private void identityOn(MemoryMigrationVO hold, String host, Consumer<VmIdentity> completion) {
        if (!hostExists(host)) {
            completion.accept(new VmIdentity(Presence.ABSENT, null, null));
            return;
        }
        manager.call(host, "state", command(hold, host), response -> {
            // An answer that cannot be read proves nothing about the VM; the caller is answered either way.
            VmIdentity[] identity = {new VmIdentity(Presence.UNKNOWN, null, null)};
            safely(hold.vmUuid, String.format("VM identity read on Host[%s]", host),
                    () -> identity[0] = vmIdentity(response, hold.vmUuid), () -> { });
            completion.accept(identity[0]);
        });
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
                    rebind(operation, Side.SOURCE, rebound -> {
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
