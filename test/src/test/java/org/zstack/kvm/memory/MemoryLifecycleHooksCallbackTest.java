package org.zstack.kvm.memory;

import org.junit.Test;
import org.junit.Before;
import org.junit.After;
import org.junit.BeforeClass;
import org.junit.AfterClass;
import org.zstack.core.componentloader.PluginRegistry;
import org.zstack.header.core.NoErrorCompletion;
import org.zstack.header.host.HostInventory;
import org.zstack.header.vm.VmInstanceInventory;
import org.zstack.kvm.KVMAgentCommands.MigrateVmCmd;

import javax.persistence.EntityManager;
import javax.persistence.LockModeType;
import java.lang.reflect.Field;
import java.lang.reflect.Proxy;
import java.util.*;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;

import static org.junit.Assert.*;

/** Exercises the migration callback chain with the same request payloads used by the Agent adapter. */
public class MemoryLifecycleHooksCallbackTest {
    // Lifecycle failures now use the platform's declared memory error metadata.
    // Reuse the real metadata/i18n fixture, not a hand-built ErrorCode or the
    // incidental static state left by another test class.
    @BeforeClass public static void initializePlatformErrors() throws Exception {
        MemoryOperationExceptionI18nTest.initializePlatformErrorServices();
    }
    @AfterClass public static void restorePlatformErrors() throws Exception {
        MemoryOperationExceptionI18nTest.restorePlatformStatics();
    }
    private Object encryptAspect;
    private Field registryField;
    private Object previousRegistry;
    @Before public void initializeWovenPersistenceAdvice() throws Exception {
        Class<?> aspect = Class.forName("org.zstack.core.aspect.EncryptColumnAspect");
        encryptAspect = aspect.getMethod("aspectOf").invoke(null);
        registryField = aspect.getDeclaredField("pluginRegistry"); registryField.setAccessible(true);
        previousRegistry = registryField.get(encryptAspect);
        registryField.set(encryptAspect, Proxy.newProxyInstance(PluginRegistry.class.getClassLoader(),
                new Class<?>[]{PluginRegistry.class}, (proxy, method, args) -> Collections.emptyList()));
        java.lang.reflect.Method init = org.zstack.core.db.EntityMetadata.class.getDeclaredMethod("staticInit");
        init.setAccessible(true); init.invoke(null);
    }
    @After public void restoreWovenPersistenceAdvice() throws Exception {
        if (registryField != null) {
            registryField.set(encryptAspect, previousRegistry);
        }
    }

    @Test
    public void onlyAnExplicitNoneGenerationProvesThatTheHostHasNoPool() {
        assertTrue(MemoryLifecycleHooks.hasProvenNoPoolGeneration("{\"zram\":{\"poolGeneration\":\"none\"}}"));
        assertFalse(MemoryLifecycleHooks.hasProvenNoPoolGeneration("{\"zram\":{\"poolGeneration\":\"unknown\"}}"));
        assertFalse(MemoryLifecycleHooks.hasProvenNoPoolGeneration("{\"zram\":{}}"));
        assertFalse(MemoryLifecycleHooks.hasProvenNoPoolGeneration(null));
        assertFalse(MemoryLifecycleHooks.hasProvenNoPoolGeneration("not-json"));
    }

    @Test
    public void migratedVmUsesTargetHostAndDifferentTargetGeneration() throws Exception {
        FakeRepository repository = new FakeRepository();
        MemoryMigrationVO hold = new MemoryMigrationVO();
        hold.vmUuid = "vm-1"; hold.operationUuid = "op-1"; hold.sourceHostUuid = "host-a";
        hold.targetHostUuid = "host-b"; hold.poolGeneration = "pool-1";
        hold.sourceInstanceGeneration = "instance-source"; hold.status = "Held";
        repository.hold = hold;

        FakeManager manager = new FakeManager();
        MemoryLifecycleHooks hooks = new MemoryLifecycleHooks();
        inject(hooks, "repository", repository);
        inject(hooks, "manager", manager);

        VmInstanceInventory vm = new VmInstanceInventory();
        vm.setUuid("vm-1");
        AtomicDone done = new AtomicDone();
        hooks.afterMigrateVm(vm, "host-a", done);

        assertTrue(done.done);
        assertEquals("host-b", manager.bindCommand.get("hostUuid"));
        assertEquals("instance-target", manager.bindCommand.get("expectedInstanceGeneration"));
        assertNull("migration does not issue a VM revoke", manager.revokeCommand);
        assertEquals("Released", repository.hold.status);
    }

    @Test
    public void laterMigrationDoesNotUseAStaleRecordedTargetAsTheCurrentHost() throws Exception {
        FakeRepository repository = heldMigration();
        repository.hold.status = "Unknown";
        repository.vmHost = "host-c";
        FakeManager manager = new FakeManager() {
            @Override void call(String host, String action, Map<String, Object> command,
                                Consumer<MemoryAgentResponse> callback) {
                calls.add(host + ":" + action);
                if (!"state".equals(action)) {
                    fail("the stale recorded target must not authorize a bind or release");
                }
                MemoryAgentResponse answer = response(host,
                        "host-b".equals(host) ? "instance-target" : null);
                answer.state.put("hostUuid", host);
                answer.state.put("poolGeneration", "pool-1");
                callback.accept(answer);
            }
        };
        MemoryLifecycleHooks hooks = new MemoryLifecycleHooks();
        inject(hooks, "repository", repository); inject(hooks, "manager", manager);
        VmInstanceInventory vm = new VmInstanceInventory(); vm.setUuid("vm-1");
        AtomicDone done = new AtomicDone();

        hooks.afterMigrateVm(vm, "host-b", done);

        assertEquals("the migration completion callback is answered once", 1, done.calls);
        assertEquals("a stale B inventory leaves the old hold unknown", "Unknown", repository.hold.status);
        assertTrue("only the original source and target are inspected", manager.calls.contains("host-a:state"));
        assertTrue(manager.calls.contains("host-b:state"));
        assertEquals("no bind or release is authorized by B while the platform places the VM on C",
                2, manager.calls.size());
    }

    @Test public void laterMigrationCallbackAndObservationShareTheSameHoldClaim() throws Exception {
        FakeRepository repository = heldMigration();
        repository.hold.status = "Unknown";
        repository.vmHost = "host-c";
        AtomicReference<Consumer<MemoryAgentResponse>> delayedSource = new AtomicReference<>();
        PlacementManager manager = new PlacementManager() {
            @Override void call(String host, String action, Map<String, Object> command,
                                Consumer<MemoryAgentResponse> callback) {
                if ("host-a".equals(host) && "state".equals(action) && delayedSource.get() == null) {
                    stateCalls.add(host);
                    delayedSource.set(callback);
                    return;
                }
                super.call(host, action, command, callback);
            }
        };
        manager.instances.put("host-c", "instance-c");
        manager.throwingHosts.add("host-b");
        MemoryLifecycleHooks hooks = new MemoryLifecycleHooks();
        inject(hooks, "repository", repository); inject(hooks, "manager", manager);
        VmInstanceInventory vm = new VmInstanceInventory(); vm.setUuid("vm-1");
        AtomicDone done = new AtomicDone();

        hooks.afterMigrateVm(vm, "host-b", done);
        assertNotNull("the migration callback should own the claim while Agent state is pending", delayedSource.get());
        List<String> readsBeforeObservation = new ArrayList<>(manager.stateCalls);
        hooks.reconcileUnknownMigrationHolds("host-a");
        assertEquals("periodic recovery must not start a second query while callback owns the claim",
                readsBeforeObservation, manager.stateCalls);

        delayedSource.get().accept(response("host-a", null));

        assertEquals(1, done.calls);
        assertEquals("only the claim owner binds C", 1, manager.calls.stream()
                .filter(call -> call.equals("host-c:bind")).count());
        assertEquals("only the claim owner releases A", 1, manager.releaseCalls);
        assertTrue("the claim is released after the callback finishes",
                !((Set<?>) privateField(hooks, "reconcilingHolds")).contains(repository.hold.operationUuid));
        assertEquals("Released", repository.hold.status);
    }

    @Test public void sameHopMigrationCallbackAndObservationShareTheSameHoldClaim() throws Exception {
        FakeRepository repository = heldMigration();
        repository.hold.status = "Unknown";
        repository.vmHost = "host-b";
        AtomicReference<Consumer<MemoryAgentResponse>> delayedSource = new AtomicReference<>();
        PlacementManager manager = new PlacementManager() {
            @Override void call(String host, String action, Map<String, Object> command,
                                Consumer<MemoryAgentResponse> callback) {
                if ("host-a".equals(host) && "state".equals(action) && delayedSource.get() == null) {
                    stateCalls.add(host);
                    delayedSource.set(callback);
                    return;
                }
                super.call(host, action, command, callback);
            }
        };
        manager.instances.put("host-b", "instance-target");
        MemoryLifecycleHooks hooks = new MemoryLifecycleHooks();
        inject(hooks, "repository", repository); inject(hooks, "manager", manager);
        VmInstanceInventory vm = new VmInstanceInventory(); vm.setUuid("vm-1");
        AtomicDone done = new AtomicDone();

        hooks.afterMigrateVm(vm, "host-a", done);
        assertNotNull(delayedSource.get());
        List<String> readsBeforeObservation = new ArrayList<>(manager.stateCalls);
        hooks.reconcileUnknownMigrationHolds("host-a");
        assertEquals("periodic recovery must share the same-hop callback claim",
                readsBeforeObservation, manager.stateCalls);

        delayedSource.get().accept(response("host-a", null));

        assertEquals(1, done.calls);
        assertEquals("release calls=" + manager.calls + ", bind=" + manager.bindCommand + ", state=" + manager.stateCalls
                + ", hold=" + repository.hold.status + "/" + repository.hold.reason,
                1, manager.releaseCalls);
        assertEquals("Released", repository.hold.status);
        assertFalse(((Set<?>) privateField(hooks, "reconcilingHolds")).contains(repository.hold.operationUuid));
    }

    @Test public void targetIdentityConsumerIsNotRetriedAfterItsOwnFailure() throws Exception {
        FakeRepository repository = heldMigration();
        FakeManager manager = new FakeManager();
        MemoryLifecycleHooks hooks = new MemoryLifecycleHooks();
        inject(hooks, "repository", repository); inject(hooks, "manager", manager);
        Class<?> policy = Class.forName(MemoryLifecycleHooks.class.getName() + "$TargetReplyPolicy");
        java.lang.reflect.Method inspect = MemoryLifecycleHooks.class.getDeclaredMethod("inspectMigrationIdentities",
                MemoryMigrationVO.class, policy, java.util.function.BiConsumer.class, Runnable.class);
        inspect.setAccessible(true);
        AtomicInteger calls = new AtomicInteger();

        Object allowUnknown = java.util.Arrays.stream(policy.getEnumConstants())
                .filter(constant -> "ALLOW_UNKNOWN".equals(((Enum<?>) constant).name())).findFirst().get();
        inspect.invoke(hooks, repository.hold, allowUnknown, (java.util.function.BiConsumer<MemoryLifecycleHooks.VmIdentity,
                MemoryLifecycleHooks.VmIdentity>) (source, target) -> {
            calls.incrementAndGet();
            throw new IllegalStateException("simulated consumer failure");
        }, (Runnable) () -> fail("a valid target response must reach the consumer"));

        assertEquals("a target-result exception must not call the business consumer again", 1, calls.get());
    }

    @Test public void reconcileConsumerFailureCompletesAndReleasesItsClaim() throws Exception {
        FakeRepository repository = heldMigration();
        repository.hold.status = "Unknown";
        repository.hold.poolGeneration = null;
        repository.hold.sourceInstanceGeneration = null;
        repository.failTargetQueries = true;
        FakeManager manager = new FakeManager() {
            @Override void call(String host, String action, Map<String, Object> command,
                                Consumer<MemoryAgentResponse> callback) {
                if ("state".equals(action)) {
                    callback.accept("host-a".equals(host) ? response(host, "instance-source") : response(host, null));
                } else {
                    super.call(host, action, command, callback);
                }
            }
        };
        MemoryLifecycleHooks hooks = new MemoryLifecycleHooks();
        inject(hooks, "repository", repository); inject(hooks, "manager", manager);

        hooks.reconcileUnknownMigrationHolds("host-a");

        assertEquals("the failing reconciliation lookup ran once", 1, repository.targetQueries);
        assertEquals("Unknown", repository.hold.status);
        assertFalse("the completion fallback must release the periodic claim",
                ((Set<?>) privateField(hooks, "reconcilingHolds")).contains(repository.hold.operationUuid));
    }

    @Test public void incompleteLifecycleInventoryCannotAuthorizeVmBinding() throws Exception {
        FakeRepository repository = new FakeRepository() {
            @Override public MemoryStateVO state(String host) {
                MemoryStateVO state = new MemoryStateVO();
                state.setHostUuid(host);
                state.setDesired("{\"control\":\"active\",\"ksm\":{\"enabled\":false},\"zram\":{\"enabled\":true}}");
                state.setState("{\"capabilities\":{\"supported\":true,\"zram\":true}}");
                return state;
            }
        };
        boolean[] partialInventory = {true};
        FakeManager manager = new FakeManager() {
            @Override void call(String host, String action, Map<String, Object> command,
                                Consumer<MemoryAgentResponse> callback) {
                if ("state".equals(action)) {
                    calls.add(host + ":" + action);
                    MemoryAgentResponse inventory = response(host, "instance-1");
                    if (partialInventory[0]) {
                        inventory.state.put("inventoryComplete", false);
                    }
                    callback.accept(inventory);
                } else {
                    super.call(host, action, command, callback);
                }
            }
        };
        MemoryLifecycleHooks hooks = new MemoryLifecycleHooks();
        inject(hooks, "repository", repository); inject(hooks, "manager", manager);
        VmInstanceInventory vm = new VmInstanceInventory(); vm.setUuid("vm-1"); vm.setHostUuid("host-a");

        hooks.afterStartVm(vm);

        assertEquals("the hook reads the Host's partial inventory exactly once", 1,
                Collections.frequency(manager.calls, "host-a:state"));
        assertFalse("a generation from a partial inventory cannot authorize a VM bind",
                manager.calls.contains("host-a:vm-efficiency"));
        assertNull(manager.bindCommand);

        partialInventory[0] = false;
        hooks.afterStartVm(vm);

        assertEquals("the same Host is read once for each inventory response", 2,
                Collections.frequency(manager.calls, "host-a:state"));
        assertEquals("only the subsequent complete inventory authorizes one binding", 1,
                Collections.frequency(manager.calls, "host-a:vm-efficiency"));
        assertEquals("instance-1", manager.bindCommand.get("expectedInstanceGeneration"));
    }

    @Test public void partialRecordedTargetPresenceBlocksLaterCurrentHostRecovery() throws Exception {
        FakeRepository repository = heldMigration();
        repository.hold.status = "Unknown"; repository.vmHost = "host-c";
        PlacementManager manager = new PlacementManager();
        manager.instances.put("host-c", "instance-c");
        manager.instances.put("host-b", "instance-target"); manager.incompleteHosts.add("host-b");
        MemoryLifecycleHooks hooks = new MemoryLifecycleHooks();
        inject(hooks, "repository", repository); inject(hooks, "manager", manager);
        String[] failure = {null};

        assertFalse("a partial inventory's positive VM entry contradicts recovery on C",
                recover(hooks, "host-c", failure));

        assertNotNull(failure[0]);
        assertEquals("Unknown", repository.hold.status);
        assertTrue(manager.stateCalls.toString(), manager.stateCalls.contains("host-a"));
        assertTrue(manager.stateCalls.toString(), manager.stateCalls.contains("host-b"));
        assertFalse(manager.calls.toString(), manager.calls.contains("host-c:bind"));
        assertFalse(manager.calls.toString(), manager.calls.contains("host-a:release"));
    }

    @Test
    public void targetRebindUsesFreshGenerationWhenTheHoldDidNotRecordOne() throws Exception {
        MemoryMigrationVO hold = new MemoryMigrationVO();
        hold.vmUuid = "vm-1"; hold.operationUuid = "op-1"; hold.sourceHostUuid = "host-a";
        hold.targetHostUuid = "host-b"; hold.poolGeneration = "pool-1";
        hold.sourceInstanceGeneration = "instance-source";
        FakeManager manager = new FakeManager();
        MemoryLifecycleHooks hooks = new MemoryLifecycleHooks();
        inject(hooks, "repository", new FakeRepository()); inject(hooks, "manager", manager);
        Class<?> sideType = Class.forName(MemoryLifecycleHooks.class.getName() + "$Side");
        Object targetSide = Enum.valueOf((Class<Enum>) sideType, "TARGET");
        java.lang.reflect.Method rebind = MemoryLifecycleHooks.class.getDeclaredMethod(
                "rebind", MemoryMigrationVO.class, sideType, java.util.function.Consumer.class);
        rebind.setAccessible(true);
        final boolean[] rebound = {false};

        rebind.invoke(hooks, hold, targetSide, (java.util.function.Consumer<Boolean>) value -> rebound[0] = value);

        assertTrue(rebound[0]);
        assertEquals("fresh target inventory replaces the source-generation fallback",
                "instance-target", manager.bindCommand.get("expectedInstanceGeneration"));
    }

    @Test public void cachedNoPoolObservationAllowsOrdinaryMigrationWithoutASecondAgentRequest() throws Exception {
        FakeRepository repository = new FakeRepository();
        repository.sourceState = "{\"zram\":{\"poolGeneration\":\"none\"}}";
        FakeManager manager = new FakeManager() {
        };
        MemoryLifecycleHooks hooks = new MemoryLifecycleHooks();
        inject(hooks, "repository", repository); inject(hooks, "manager", manager);
        VmInstanceInventory vm = new VmInstanceInventory(); vm.setUuid("vm-1"); vm.setHostUuid("host-a");
        AtomicInteger successes = new AtomicInteger();

        hooks.preMigrateVm(vm, "host-b", new org.zstack.header.core.Completion(
                new org.zstack.header.core.AsyncBackup() {}) {
            @Override public void success() { successes.incrementAndGet(); }
            @Override public void fail(org.zstack.header.errorcode.ErrorCode errorCode) {
                org.junit.Assert.fail(errorCode.getDetails());
            }
        });

        assertTrue("cached no-pool state preserves the existing direct-migration path", manager.calls.isEmpty());
        assertEquals(1, successes.get());
        assertNull("no migration hold is created for the cached no-pool state", repository.hold);
    }

    private static void inject(Object target, String name, Object value) throws Exception {
        Field field = MemoryLifecycleHooks.class.getDeclaredField(name);
        field.setAccessible(true); field.set(target, value);
    }

    private static Object privateField(Object target, String name) throws Exception {
        Field field = MemoryLifecycleHooks.class.getDeclaredField(name);
        field.setAccessible(true); return field.get(target);
    }

    @Test public void expiredLicenseDoesNotPreventConfirmedMigrationRebind() throws Exception {
        FakeRepository repository = heldMigration();
        FakeManager manager = new FakeManager();
        migrate(repository, manager);
        assertEquals("allow", manager.bindCommand.get("participation"));
        assertFalse(manager.bindCommand.containsKey("licensePermit"));
        assertEquals("Released", repository.hold.status);
    }

    @Test public void confirmedUnmanagedDestinationDoesNotNeedOptimizerBinding() throws Exception {
        FakeRepository repository = heldMigration();
        FakeManager manager = new FakeManager() {
            @Override void call(String host, String action, Map<String, Object> command,
                                Consumer<MemoryAgentResponse> callback) {
                if ("host-b".equals(host) && "state".equals(action)) {
                    MemoryAgentResponse answer = response(host, "instance-target");
                    answer.state.put("capabilities", Collections.singletonMap("service", false));
                    answer.state.put("managed", false);
                    callback.accept(answer);
                } else {
                    super.call(host, action, command, callback);
                }
            }
        };
        migrate(repository, manager);
        assertNull(manager.bindCommand);
        assertNull(manager.revokeCommand);
        assertEquals("Released", repository.hold.status);
    }

    @Test public void targetVmMustStillBePresentWhenTheFreshReadProvesThereIsNoPool() throws Exception {
        FakeRepository repository = heldMigration();
        AtomicInteger targetReads = new AtomicInteger();
        FakeManager manager = new FakeManager() {
            @Override void call(String host, String action, Map<String, Object> command,
                                Consumer<MemoryAgentResponse> callback) {
                if ("host-b".equals(host) && "state".equals(action)) {
                    MemoryAgentResponse answer = targetReads.incrementAndGet() == 1
                            ? response(host, "instance-target") : response(host, null);
                    answer.state.put("managed", false);
                    answer.state.put("capabilities", Collections.singletonMap("service", false));
                    callback.accept(answer);
                } else {
                    super.call(host, action, command, callback);
                }
            }
        };

        migrate(repository, manager);

        assertEquals(2, targetReads.get());
        assertNull("a vanished target VM is not treated as an unmanaged success", manager.bindCommand);
        assertEquals("the source hold remains until the VM identity is proven", "Held", repository.hold.status);
    }

    @Test public void completeKsmOnlyDestinationSkipsZramBindingWithoutNativeGeneration() throws Exception {
        FakeRepository repository = heldMigration();
        FakeManager manager = new FakeManager() {
            @Override void call(String host, String action, Map<String, Object> command,
                                Consumer<MemoryAgentResponse> callback) {
                if ("host-b".equals(host) && "state".equals(action)) {
                    MemoryAgentResponse answer = response(host, null);
                    answer.state.put("managed", true);
                    answer.state.put("vms", Collections.singletonMap("vm-1", Collections.emptyMap()));
                    Map<String, Object> capabilities = new HashMap<>(); capabilities.put("service", true);
                    capabilities.put("zram", false); answer.state.put("capabilities", capabilities);
                    capabilities.put("zramReasonCode", "UNSUPPORTED_RECLAIM_KERNEL");
                    callback.accept(answer);
                } else {
                    super.call(host, action, command, callback);
                }
            }
        };
        migrate(repository, manager);
        assertNull(manager.bindCommand);
        assertNull(manager.revokeCommand);
        assertEquals("Released", repository.hold.status);
    }

    @Test public void unreadableActivePoolOnTheSecondTargetReadDoesNotReleaseTheSourceHold() throws Exception {
        FakeRepository repository = heldMigration();
        AtomicInteger targetReads = new AtomicInteger();
        FakeManager manager = new FakeManager() {
            @Override void call(String host, String action, Map<String, Object> command,
                                Consumer<MemoryAgentResponse> callback) {
                if ("host-b".equals(host) && "state".equals(action)) {
                    if (targetReads.incrementAndGet() == 1) {
                        MemoryAgentResponse answer = response(host, "instance-target");
                        answer.state.put("poolGeneration", "pool-target");
                        callback.accept(answer);
                        return;
                    }
                    MemoryAgentResponse answer = response(host, "instance-target");
                    answer.state.put("zram", Collections.singletonMap("serviceState", "active"));
                    Map<String, Object> capabilities = new HashMap<>();
                    capabilities.put("service", true); capabilities.put("zram", false);
                    capabilities.put("zramReasonCode", "UNSUPPORTED_RECLAIM_KERNEL");
                    answer.state.put("capabilities", capabilities);
                    callback.accept(answer);
                    return;
                }
                super.call(host, action, command, callback);
            }
        };

        migrate(repository, manager);

        assertEquals("identity verification and bind each read the target", 2, targetReads.get());
        assertNull("the unreadable active pool must not be accepted as an unsupported no-pool target",
                manager.bindCommand);
        assertNull("the source hold remains until the current target pool is proven", manager.revokeCommand);
        assertNotEquals("the hold must not be released from a contradictory second sample", "Released",
                repository.hold.status);
    }

    @Test public void completeZramServiceWithoutGenerationRemainsUnknown() throws Exception {
        FakeRepository repository = heldMigration();
        FakeManager manager = new FakeManager() {
            @Override void call(String host, String action, Map<String, Object> command,
                                Consumer<MemoryAgentResponse> callback) {
                if ("host-b".equals(host) && "state".equals(action)) {
                    MemoryAgentResponse answer = response(host, null);
                    answer.state.put("managed", true);
                    answer.state.put("vms", Collections.singletonMap("vm-1", Collections.emptyMap()));
                    Map<String, Object> capabilities = new HashMap<>(); capabilities.put("service", true);
                    capabilities.put("zram", false); answer.state.put("capabilities", capabilities);
                    capabilities.put("zramReasonCode", "SERVICE_RECLAIM_CAPABILITY_UNKNOWN");
                    callback.accept(answer);
                } else {
                    super.call(host, action, command, callback);
                }
            }
        };
        migrate(repository, manager);
        assertNull(manager.bindCommand);
        assertNull(manager.revokeCommand);
        assertEquals("Unknown", repository.hold.status);
    }

    @Test public void incompleteDestinationInventoryCannotReleaseSourceHold() throws Exception {
        FakeRepository repository = heldMigration();
        FakeManager manager = new FakeManager() {
            @Override void call(String host, String action, Map<String, Object> command,
                                Consumer<MemoryAgentResponse> callback) {
                if ("host-b".equals(host) && "state".equals(action)) {
                    MemoryAgentResponse answer = response(host, "instance-target");
                    answer.state.put("inventoryComplete", false);
                    callback.accept(answer);
                } else {
                    super.call(host, action, command, callback);
                }
            }
        };
        migrate(repository, manager);
        assertNull(manager.bindCommand);
        assertNull(manager.revokeCommand);
        assertEquals("Unknown", repository.hold.status);
    }

    @Test public void preflightFailureBeforeAcquireCanReconcileOnSourceWithoutNativeRelease() throws Exception {
        FakeRepository repository = new FakeRepository() {
            @Override public List<String> targets(String scope, String resource) {
                return Collections.singletonList("host-a");
            }
        };
        MemoryMigrationVO hold = new MemoryMigrationVO();
        hold.vmUuid = "vm-1"; hold.operationUuid = "op-1"; hold.sourceHostUuid = "host-a";
        hold.targetHostUuid = "host-b"; hold.status = "Unknown";
        hold.reason = "Source pool identity cannot be confirmed";
        repository.hold = hold;
        FakeManager manager = new FakeManager() {
            @Override void call(String host, String action, Map<String, Object> command,
                                Consumer<MemoryAgentResponse> callback) {
                if ("state".equals(action)) {
                    callback.accept(response(host, "host-a".equals(host) ? "instance-source" : null));
                } else {
                    fail("No native release/revoke is allowed before acquire: " + action);
                }
            }
        };
        MemoryLifecycleHooks hooks = new MemoryLifecycleHooks();
        inject(hooks, "repository", repository); inject(hooks, "manager", manager);
        final boolean[] success = {false};
        hooks.reconcileMigrationHold("vm-1", "op-1", new org.zstack.header.core.Completion(new org.zstack.header.core.AsyncBackup() {}) {
            @Override public void success() { success[0] = true; }
            @Override public void fail(org.zstack.header.errorcode.ErrorCode errorCode) { org.junit.Assert.fail(errorCode.getDetails()); }
        });
        assertTrue(success[0]);
        assertEquals("Released", repository.hold.status);
    }

    @Test public void acquiredUnknownHoldDoesNotUsePreflightShortcut() throws Exception {
        FakeRepository repository = heldMigration();
        repository.hold.status = "Unknown";
        repository.hold.reason = "Migration hold result must be reconciled";
        FakeManager manager = new FakeManager() {
            @Override void call(String host, String action, Map<String, Object> command,
                                Consumer<MemoryAgentResponse> callback) {
                if ("state".equals(action)) {
                    MemoryAgentResponse answer = response(host, "host-b".equals(host) ? "instance-target" : null);
                    answer.state.put("inventoryComplete", false);
                    callback.accept(answer);
                } else {
                    super.call(host, action, command, callback);
                }
            }
        };
        MemoryLifecycleHooks hooks = new MemoryLifecycleHooks();
        inject(hooks, "repository", repository); inject(hooks, "manager", manager);
        final boolean[] success = {false};
        final org.zstack.header.errorcode.ErrorCode[] failure = {null};
        hooks.reconcileMigrationHold("vm-1", "op-1", new org.zstack.header.core.Completion(new org.zstack.header.core.AsyncBackup() {}) {
            @Override public void success() { success[0] = true; }
            @Override public void fail(org.zstack.header.errorcode.ErrorCode errorCode) { failure[0] = errorCode; }
        });
        assertFalse(success[0]);
        assertNotNull("unresolved identities must return a failure callback", failure[0]);
        assertEquals("MEMORY_RESULT_UNKNOWN", failure[0].getCode());
        assertEquals("ORG_ZSTACK_MEMORY_" + MemoryErrors.fromBusinessCode("MEMORY_RESULT_UNKNOWN").getId(),
                failure[0].getGlobalErrorCode());
        assertEquals("Unknown", repository.hold.status);
    }

    @Test public void observedSourceRetriesAnUnknownHoldUntilItIsProven() throws Exception {
        FakeRepository repository = heldMigration();
        repository.hold.status = "Unknown";
        List<String> inspected = new ArrayList<>();
        FakeManager manager = new FakeManager() {
            @Override void call(String host, String action, Map<String, Object> command,
                                Consumer<MemoryAgentResponse> callback) {
                if ("state".equals(action)) {
                    inspected.add(host);
                    MemoryAgentResponse answer = response(host, "host-b".equals(host) ? "instance-target" : null);
                    answer.state.put("inventoryComplete", false);
                    callback.accept(answer);
                } else {
                    super.call(host, action, command, callback);
                }
            }
        };
        MemoryLifecycleHooks hooks = new MemoryLifecycleHooks();
        inject(hooks, "repository", repository); inject(hooks, "manager", manager);
        hooks.reconcileUnknownMigrationHolds("host-b");
        assertTrue("only the hold's source observation reconciles it", inspected.isEmpty());
        hooks.reconcileUnknownMigrationHolds("host-a");
        assertFalse("the Unknown hold is inspected after its source is observed", inspected.isEmpty());
        assertEquals("unresolved identities keep the hold Unknown", "Unknown", repository.hold.status);
        int afterFirst = inspected.size();
        hooks.reconcileUnknownMigrationHolds("host-a");
        assertEquals("an unproven hold is tried again at the next observation", 2 * afterFirst, inspected.size());
    }

    @Test public void theHoldScanLeavesANewerHoldOfTheSameVmUntouched() throws Exception {
        // The scan listed hold op-1; before its locked re-read the VM reserved a new hold op-2.
        MemoryMigrationVO listed = new MemoryMigrationVO();
        listed.vmUuid = "vm-1"; listed.operationUuid = "op-1"; listed.sourceHostUuid = "host-a";
        listed.targetHostUuid = "host-b"; listed.status = "Unknown";
        FakeRepository repository = new FakeRepository() {
            @Override public List<MemoryMigrationVO> unknownOrOrphanedHolds(String sourceHost) {
                return Collections.singletonList(listed);
            }
            @Override public List<String> targets(String scope, String resource) {
                return Collections.singletonList("host-a");
            }
        };
        MemoryMigrationVO newer = new MemoryMigrationVO();
        newer.vmUuid = "vm-1"; newer.operationUuid = "op-2"; newer.sourceHostUuid = "host-a";
        newer.targetHostUuid = "host-b"; newer.status = "Preparing";
        repository.hold = newer;
        repository.vmState = "Migrating";
        FakeManager manager = new FakeManager() {
            @Override void call(String host, String action, Map<String, Object> command,
                                Consumer<MemoryAgentResponse> callback) {
                calls.add(host + ":" + action);
                callback.accept(response(host, "host-a".equals(host) ? "instance-source" : null));
            }
        };
        MemoryLifecycleHooks hooks = new MemoryLifecycleHooks();
        inject(hooks, "repository", repository); inject(hooks, "manager", manager);
        hooks.reconcileUnknownMigrationHolds("host-a");
        assertTrue("the newer hold is not inspected: " + manager.calls, manager.calls.isEmpty());
        assertSame(newer, repository.hold);
        assertEquals("Preparing", repository.hold.status);
        assertFalse("the claim of the listed hold ends",
                ((Set<?>) privateField(hooks, "reconcilingHolds")).contains("op-1"));
    }

    @Test public void theHoldOfADeletedVmIsReleased() throws Exception {
        FakeRepository repository = heldMigration();
        repository.vmDeleted = true;
        PlacementManager manager = new PlacementManager();
        MemoryLifecycleHooks hooks = new MemoryLifecycleHooks();
        inject(hooks, "repository", repository); inject(hooks, "manager", manager);
        // The VM went away mid-migration; its hold would keep the source's reclaim paused for good.
        hooks.reconcileUnknownMigrationHolds("host-a");
        assertEquals(Collections.singletonList("host-a:release"), manager.calls);
        assertEquals("Released", repository.hold.status);
    }

    @Test public void aHoldLeftByARestartedManagementNodeIsReconciledOnceItsVmSettles() throws Exception {
        FakeRepository repository = heldMigration();
        PlacementManager manager = new PlacementManager();
        manager.instances.put("host-a", "instance-source");
        MemoryLifecycleHooks hooks = new MemoryLifecycleHooks();
        inject(hooks, "repository", repository); inject(hooks, "manager", manager);
        repository.vmState = "Migrating";
        hooks.reconcileUnknownMigrationHolds("host-a");
        assertEquals("a migration in progress keeps its hold", "Held", repository.hold.status);
        repository.vmState = "Running";
        hooks.reconcileUnknownMigrationHolds("host-a");
        assertEquals("the migration callback may still release it", "Held", repository.hold.status);
        inject(hooks, "settledHoldGraceMillis", 0L);
        hooks.reconcileUnknownMigrationHolds("host-a");
        assertEquals("Released", repository.hold.status);
        assertTrue(manager.calls.toString(), manager.calls.contains("host-a:release"));
    }

    @Test public void aHoldWhoseVmRestartedOnTheSourceIsReleasedOnceThePlatformPlacesItThere() throws Exception {
        FakeRepository repository = heldMigration();
        repository.hold.status = "Unknown";
        PlacementManager manager = new PlacementManager();
        // The source restarted the VM (its Host rebooted during the migration): another instance generation.
        manager.instances.put("host-a", "instance-restarted");
        MemoryLifecycleHooks hooks = new MemoryLifecycleHooks();
        inject(hooks, "repository", repository); inject(hooks, "manager", manager);

        repository.vmState = "Stopped";
        hooks.reconcileUnknownMigrationHolds("host-a");
        assertTrue("an instance the platform does not place on the source is not bound", manager.calls.isEmpty());
        assertEquals("Unknown", repository.hold.status);
        repository.vmState = "Running"; repository.vmHost = "host-b";
        hooks.reconcileUnknownMigrationHolds("host-a");
        assertTrue(manager.calls.isEmpty());
        assertEquals("Unknown", repository.hold.status);

        repository.vmHost = "host-a";
        hooks.reconcileUnknownMigrationHolds("host-a");
        assertEquals(Arrays.asList("host-a:bind", "host-a:release"), manager.calls);
        assertEquals("the restarted source instance is bound", "instance-restarted",
                manager.bindCommand.get("expectedInstanceGeneration"));
        assertEquals("release uses the pool the hold was taken on", "pool-1", manager.releaseCommand.get("poolGeneration"));
        assertEquals("Released", repository.hold.status);
        assertEquals("the hold keeps its acquire identity", "instance-source", repository.hold.sourceInstanceGeneration);
    }

    @Test public void aHoldIsNotReleasedForARestartedSourceInstanceWhileTheTargetAlsoHasTheVm() throws Exception {
        FakeRepository repository = heldMigration();
        repository.hold.status = "Unknown";
        PlacementManager manager = new PlacementManager();
        manager.instances.put("host-a", "instance-restarted"); manager.instances.put("host-b", "instance-target");
        MemoryLifecycleHooks hooks = new MemoryLifecycleHooks();
        inject(hooks, "repository", repository); inject(hooks, "manager", manager);

        hooks.reconcileUnknownMigrationHolds("host-a");

        assertTrue(manager.calls.isEmpty());
        assertEquals("Unknown", repository.hold.status);
    }

    @Test public void automaticReconcileTreatsADeletedHostAsNotHavingTheVm() throws Exception {
        // The target was deleted after the migration failed: the VM still runs on the source.
        FakeRepository targetDeleted = heldMigration();
        targetDeleted.hold.status = "Unknown"; targetDeleted.deletedHosts.add("host-b");
        PlacementManager sourceOnly = new PlacementManager();
        sourceOnly.instances.put("host-a", "instance-source");
        MemoryLifecycleHooks hooks = new MemoryLifecycleHooks();
        inject(hooks, "repository", targetDeleted); inject(hooks, "manager", sourceOnly);
        hooks.reconcileUnknownMigrationHolds("host-a");
        assertEquals(Arrays.asList("host-a:bind", "host-a:release"), sourceOnly.calls);
        assertEquals("a deleted Host is not asked", Collections.singletonList("host-a"), sourceOnly.stateCalls);
        assertEquals("Released", targetDeleted.hold.status);

        // The source was deleted after the VM migrated: nothing is left to release there.
        FakeRepository sourceDeleted = heldMigration();
        sourceDeleted.hold.status = "Unknown"; sourceDeleted.deletedHosts.add("host-a"); sourceDeleted.vmHost = "host-b";
        PlacementManager targetOnly = new PlacementManager();
        targetOnly.instances.put("host-b", "instance-target");
        inject(hooks, "repository", sourceDeleted); inject(hooks, "manager", targetOnly);
        final int[] completions = {0};
        hooks.reconcileMigrationHold("vm-1", "op-1", new org.zstack.header.core.Completion(
                new org.zstack.header.core.AsyncBackup() {}) {
            @Override public void success() { completions[0]++; }
            @Override public void fail(org.zstack.header.errorcode.ErrorCode errorCode) {
                org.junit.Assert.fail(errorCode.getDetails());
            }
        });
        assertEquals(Collections.singletonList("host-b:bind"), targetOnly.calls);
        assertEquals(0, targetOnly.releaseCalls);
        assertEquals(1, completions[0]);
        assertEquals("Released", sourceDeleted.hold.status);

        // The VM was deleted and its migration target too: the source only needs its hold released.
        FakeRepository vmAndTargetDeleted = heldMigration();
        vmAndTargetDeleted.vmDeleted = true; vmAndTargetDeleted.deletedHosts.add("host-b");
        PlacementManager none = new PlacementManager();
        inject(hooks, "repository", vmAndTargetDeleted); inject(hooks, "manager", none);
        hooks.reconcileUnknownMigrationHolds("host-a");
        assertEquals(Collections.singletonList("host-a:release"), none.calls);
        assertEquals("Released", vmAndTargetDeleted.hold.status);
    }

    @Test public void aFailedMigrationRebindsTheSourceInstanceAndReleasesItsHold() throws Exception {
        FakeRepository repository = heldMigration();
        PlacementManager manager = new PlacementManager();
        manager.instances.put("host-a", "instance-source");
        MemoryLifecycleHooks hooks = new MemoryLifecycleHooks();
        inject(hooks, "repository", repository); inject(hooks, "manager", manager);
        VmInstanceInventory vm = new VmInstanceInventory(); vm.setUuid("vm-1");
        AtomicDone done = new AtomicDone();

        hooks.failedToMigrateVm(vm, "host-b", null, done);

        assertEquals("the migration failure callback is answered once", 1, done.calls);
        assertEquals(Arrays.asList("host-a:bind", "host-a:release"), manager.calls);
        assertEquals("instance-source", manager.bindCommand.get("expectedInstanceGeneration"));
        assertEquals("host-a", manager.bindCommand.get("hostUuid"));
        assertEquals("op-1", manager.releaseCommand.get("operationUuid"));
        assertEquals("Released", repository.hold.status);
        assertFalse("the callback frees its claim on the hold",
                ((Set<String>) privateField(hooks, "reconcilingHolds")).contains("op-1"));
    }

    @Test public void aFailedMigrationFromASourceWithoutAPoolReleasesItsHoldWithoutABind() throws Exception {
        FakeRepository repository = heldMigration();
        PlacementManager manager = new PlacementManager();
        manager.instances.put("host-a", "instance-source"); manager.noPoolHosts.add("host-a");
        MemoryLifecycleHooks hooks = new MemoryLifecycleHooks();
        inject(hooks, "repository", repository); inject(hooks, "manager", manager);
        VmInstanceInventory vm = new VmInstanceInventory(); vm.setUuid("vm-1");
        AtomicDone done = new AtomicDone();

        hooks.failedToMigrateVm(vm, "host-b", null, done);

        assertEquals("the migration failure callback is answered once", 1, done.calls);
        assertEquals("a source that reclaims to a swap disk runs no service to bind the VM to",
                Collections.singletonList("host-a:release"), manager.calls);
        assertEquals("Released", repository.hold.status);
    }

    @Test public void aFailedMigrationKeepsTheHoldUnlessTheSourceAloneStillRunsTheHeldInstance() throws Exception {
        for (String obstacle : Arrays.asList("target-has-it", "source-restarted", "target-unreachable")) {
            FakeRepository repository = heldMigration();
            PlacementManager manager = new PlacementManager();
            manager.instances.put("host-a", "source-restarted".equals(obstacle) ? "instance-restarted" : "instance-source");
            if ("target-has-it".equals(obstacle)) {
                manager.instances.put("host-b", "instance-target");
            } else if ("target-unreachable".equals(obstacle)) {
                manager.unreachableHosts.add("host-b");
            }
            MemoryLifecycleHooks hooks = new MemoryLifecycleHooks();
            inject(hooks, "repository", repository); inject(hooks, "manager", manager);
            VmInstanceInventory vm = new VmInstanceInventory(); vm.setUuid("vm-1");
            AtomicDone done = new AtomicDone();

            hooks.failedToMigrateVm(vm, "host-b", null, done);

            assertEquals(obstacle, 1, done.calls);
            assertTrue(obstacle, manager.calls.isEmpty());
            assertEquals("the hold is left for the reconcile: " + obstacle, "Unknown", repository.hold.status);
            assertFalse(obstacle, ((Set<String>) privateField(hooks, "reconcilingHolds")).contains("op-1"));
        }
    }

    /** Agent replies by Host: the VM instance each Host reports, and the bind, revoke and hold calls made. */
    private static class PlacementManager extends FakeManager {
        final Map<String, String> instances = new HashMap<>();
        final Map<String, String> poolGenerations = new HashMap<>();
        final Set<String> listedWithoutGeneration = new HashSet<>();
        final Set<String> incompleteHosts = new HashSet<>();
        final Set<String> unreachableHosts = new HashSet<>();
        final Set<String> throwingHosts = new HashSet<>();
        final Set<String> noPoolHosts = new HashSet<>();
        final Set<String> unreadPoolHosts = new HashSet<>();
        final List<String> calls = new ArrayList<>();
        final List<String> stateCalls = new ArrayList<>();
        Map<String, Object> releaseCommand;
        int releaseCalls;
        boolean duplicateBindCallback;
        boolean duplicateHoldCallback;
        @Override void call(String host, String action, Map<String, Object> command, Consumer<MemoryAgentResponse> callback) {
            if ("state".equals(action)) {
                stateCalls.add(host);
                if (throwingHosts.contains(host)) {
                    throw new RuntimeException("simulated Host unavailable");
                }
                if (unreachableHosts.contains(host)) {
                    callback.accept(new MemoryAgentResponse());
                    return;
                }
                MemoryAgentResponse answer = response(host, instances.get(host));
                answer.state.put("poolGeneration", poolGenerations.getOrDefault(host, "pool-" + host));
                if (incompleteHosts.contains(host)) {
                    answer.state.put("inventoryComplete", false);
                }
                if (noPoolHosts.contains(host)) {
                    answer.state.put("poolGeneration", "none"); answer.state.put("managed", false);
                    Map<String, Object> capabilities = new HashMap<>();
                    capabilities.put("service", false); capabilities.put("zram", false);
                    capabilities.put("zramReasonCode", "UNSUPPORTED_ARCHITECTURE");
                    answer.state.put("capabilities", capabilities);
                }
                if (listedWithoutGeneration.contains(host)) {
                    ((Map<String, Object>) answer.state.get("vms")).put("vm-1", new HashMap<>());
                }
                if (unreadPoolHosts.contains(host)) {
                    answer.state.put("zram", Collections.singletonMap("serviceState", "active"));
                }
                callback.accept(answer);
                return;
            }
            if (!("migration-hold".equals(action) && "release".equals(command.get("holdAction")))) {
                calls.add(host + ":" + ("migration-hold".equals(action) ? command.get("holdAction") : command.get("action")));
            }
            if ("vm-efficiency".equals(action)) {
                // The Agent journals each operation UUID; the hold's UUID was already used by the migration's bind.
                MemoryAgentResponse answer = response(host, null);
                answer.operationUuid = String.valueOf(command.get("operationUuid"));
                if ("op-1".equals(answer.operationUuid)) {
                    answer.status = "Failed"; answer.setSuccess(false); answer.reasonCode = "OPERATION_UUID_REUSE";
                }
                if ("bind".equals(command.get("action"))) {
                    bindCommand = new HashMap<>(command);
                }
                callback.accept(answer);
                if (duplicateBindCallback && "bind".equals(command.get("action"))) {
                    callback.accept(answer);
                }
                return;
            }
            if ("migration-hold".equals(action) && "release".equals(command.get("holdAction"))) {
                releaseCalls++; releaseCommand = new HashMap<>(command);
                calls.add(host + ":release");
                MemoryAgentResponse answer = response(host, null);
                answer.operationUuid = String.valueOf(command.get("operationUuid"));
                callback.accept(answer);
                if (duplicateHoldCallback) {
                    callback.accept(answer);
                }
                return;
            }
            super.call(host, action, command, callback);
        }
    }

    private static boolean recover(MemoryLifecycleHooks hooks, String host, String[] failure) {
        final boolean[] success = {false};
        hooks.recoverMigrationHold("vm-1", host, new org.zstack.header.core.Completion(new org.zstack.header.core.AsyncBackup() {}) {
            @Override public void success() { success[0] = true; }
            @Override public void fail(org.zstack.header.errorcode.ErrorCode errorCode) { failure[0] = errorCode.getDetails(); }
        });
        return success[0];
    }

    @Test public void automaticRecoveryFollowsCurrentHostAfterMultipleMigrationsAndHostRestart() throws Exception {
        FakeRepository repository = heldMigration();
        repository.hold.status = "Unknown";
        repository.hold.targetInstanceGeneration = "instance-before-c-restart";
        repository.vmHost = "host-c";
        PlacementManager manager = new PlacementManager();
        manager.instances.put("host-c", "instance-after-c-restart");
        manager.poolGenerations.put("host-c", "pool-c-after-restart");
        manager.throwingHosts.add("host-b");
        MemoryLifecycleHooks hooks = new MemoryLifecycleHooks();
        inject(hooks, "repository", repository); inject(hooks, "manager", manager);
        final int[] completions = {0};

        hooks.reconcileMigrationHold("vm-1", "op-1", new org.zstack.header.core.Completion(
                new org.zstack.header.core.AsyncBackup() {}) {
            @Override public void success() { completions[0]++; }
            @Override public void fail(org.zstack.header.errorcode.ErrorCode errorCode) {
                org.junit.Assert.fail(errorCode.getDetails());
            }
        });

        assertEquals(Arrays.asList("host-c:bind", "host-a:release"), manager.calls);
        assertEquals("the live generation from C is bound after the restart", "instance-after-c-restart",
                manager.bindCommand.get("expectedInstanceGeneration"));
        assertEquals("host-c", manager.bindCommand.get("hostUuid"));
        assertEquals("release uses the original source operation", "op-1", manager.releaseCommand.get("operationUuid"));
        assertEquals("release uses the original source pool", "pool-1", manager.releaseCommand.get("poolGeneration"));
        assertEquals(1, completions[0]);
        assertEquals("Released", repository.hold.status);
    }

    @Test public void manualRecoveryAcceptsOnlyTheVerifiedCurrentHostBeyondTheRecordedPair() throws Exception {
        FakeRepository repository = heldMigration();
        repository.hold.status = "Unknown";
        repository.vmHost = "host-c";
        PlacementManager manager = new PlacementManager();
        manager.instances.put("host-c", "instance-c");
        MemoryLifecycleHooks hooks = new MemoryLifecycleHooks();
        inject(hooks, "repository", repository); inject(hooks, "manager", manager);
        String[] failure = {null};

        assertTrue(failure[0], recover(hooks, "host-c", failure));

        assertEquals(Arrays.asList("host-c:bind", "host-a:release"), manager.calls);
        assertEquals("instance-c", manager.bindCommand.get("expectedInstanceGeneration"));
        assertEquals("Released", repository.hold.status);
    }

    @Test public void currentHostRecoveryKeepsHoldWhenSourceIsUnreachableOrCurrentInventoryIsIncomplete() throws Exception {
        FakeRepository unreachableRepository = heldMigration();
        unreachableRepository.hold.status = "Unknown"; unreachableRepository.vmHost = "host-c";
        PlacementManager unreachable = new PlacementManager();
        unreachable.instances.put("host-c", "instance-c"); unreachable.unreachableHosts.add("host-a");
        MemoryLifecycleHooks hooks = new MemoryLifecycleHooks();
        inject(hooks, "repository", unreachableRepository); inject(hooks, "manager", unreachable);
        String[] failure = {null};
        assertFalse(recover(hooks, "host-c", failure));
        assertTrue(unreachable.calls.isEmpty());
        assertEquals("Unknown", unreachableRepository.hold.status);

        FakeRepository incompleteRepository = heldMigration();
        incompleteRepository.hold.status = "Unknown"; incompleteRepository.vmHost = "host-c";
        PlacementManager incomplete = new PlacementManager();
        incomplete.instances.put("host-c", "instance-c"); incomplete.incompleteHosts.add("host-c");
        inject(hooks, "repository", incompleteRepository); inject(hooks, "manager", incomplete);
        failure[0] = null;
        assertFalse(recover(hooks, "host-c", failure));
        assertTrue(incomplete.calls.isEmpty());
        assertEquals("Unknown", incompleteRepository.hold.status);

        FakeRepository unreadPoolRepository = heldMigration();
        unreadPoolRepository.hold.status = "Unknown"; unreadPoolRepository.vmHost = "host-c";
        PlacementManager unreadPool = new PlacementManager();
        unreadPool.instances.put("host-c", "instance-c"); unreadPool.unreadPoolHosts.add("host-c");
        inject(hooks, "repository", unreadPoolRepository); inject(hooks, "manager", unreadPool);
        failure[0] = null;
        assertFalse("a running ZRAM service whose pool is unread may still need the C bind",
                recover(hooks, "host-c", failure));
        assertTrue(unreadPool.calls.isEmpty());
        assertEquals("Unknown", unreadPoolRepository.hold.status);
    }

    @Test public void currentHostWithoutAPoolReleasesTheSourceHoldWithoutABind() throws Exception {
        FakeRepository repository = heldMigration();
        repository.hold.status = "Unknown"; repository.vmHost = "host-c";
        PlacementManager manager = new PlacementManager();
        manager.instances.put("host-c", "instance-c"); manager.noPoolHosts.add("host-c");
        MemoryLifecycleHooks hooks = new MemoryLifecycleHooks();
        inject(hooks, "repository", repository); inject(hooks, "manager", manager);
        String[] failure = {null};

        assertTrue(failure[0], recover(hooks, "host-c", failure));

        assertEquals("like a recorded target without a pool, C has nothing to bind",
                Collections.singletonList("host-a:release"), manager.calls);
        assertEquals("Released", repository.hold.status);
    }

    @Test public void currentHostRecoveryReleasesLocallyOnlyWhenAcquireWasProvenUnsent() throws Exception {
        FakeRepository preflightRepository = heldMigration();
        preflightRepository.hold.status = "Unknown";
        preflightRepository.hold.poolGeneration = null; preflightRepository.hold.sourceInstanceGeneration = null;
        preflightRepository.vmHost = "host-c";
        PlacementManager preflight = new PlacementManager();
        preflight.instances.put("host-c", "instance-c");
        MemoryLifecycleHooks hooks = new MemoryLifecycleHooks();
        inject(hooks, "repository", preflightRepository); inject(hooks, "manager", preflight);
        String[] failure = {null};

        assertTrue(failure[0], recover(hooks, "host-c", failure));

        assertEquals(Collections.singletonList("host-c:bind"), preflight.calls);
        assertEquals("the preflight hold was closed locally without a native release", 0, preflight.releaseCalls);
        assertEquals("Released", preflightRepository.hold.status);

        for (boolean missingPoolGeneration : Arrays.asList(true, false)) {
            FakeRepository partialRepository = heldMigration();
            partialRepository.hold.status = "Unknown"; partialRepository.vmHost = "host-c";
            partialRepository.hold.poolGeneration = missingPoolGeneration ? null : "pool-1";
            partialRepository.hold.sourceInstanceGeneration = missingPoolGeneration ? "instance-source" : null;
            PlacementManager partial = new PlacementManager();
            partial.instances.put("host-c", "instance-c");
            inject(hooks, "repository", partialRepository); inject(hooks, "manager", partial);
            failure[0] = null;

            assertFalse("a single missing identity cannot prove the source acquire was not sent",
                    recover(hooks, "host-c", failure));

            assertEquals(Collections.singletonList("host-c:bind"), partial.calls);
            assertEquals("an incomplete source hold identity is never sent to the Agent", 0, partial.releaseCalls);
            assertEquals("Unknown", partialRepository.hold.status);
        }
    }

    @Test public void deletedSourceHostDoesNotReceiveRecoveryReleaseAfterCurrentHostBind() throws Exception {
        FakeRepository repository = heldMigration();
        repository.hold.status = "Unknown"; repository.vmHost = "host-c";
        repository.deletedHosts.add("host-a");
        PlacementManager manager = new PlacementManager(); manager.instances.put("host-c", "instance-c");
        MemoryLifecycleHooks hooks = new MemoryLifecycleHooks();
        inject(hooks, "repository", repository); inject(hooks, "manager", manager);
        String[] failure = {null};

        assertTrue(failure[0], recover(hooks, "host-c", failure));

        assertEquals(Collections.singletonList("host-c:bind"), manager.calls);
        assertEquals(0, manager.releaseCalls);
        assertEquals("Released", repository.hold.status);
    }

    @Test public void successfulMigrationClosesNeverSentAcquireWithoutNullGenerationRelease() throws Exception {
        FakeRepository repository = heldMigration();
        repository.hold.status = "Unknown";
        repository.hold.poolGeneration = null; repository.hold.sourceInstanceGeneration = null;
        FakeManager manager = new FakeManager();
        MemoryLifecycleHooks hooks = new MemoryLifecycleHooks();
        inject(hooks, "repository", repository); inject(hooks, "manager", manager);
        VmInstanceInventory vm = new VmInstanceInventory(); vm.setUuid("vm-1");
        AtomicDone done = new AtomicDone();

        hooks.afterMigrateVm(vm, "host-a", done);

        assertEquals(1, done.calls);
        assertEquals("the unissued acquire is closed locally", "Released", repository.hold.status);
        assertFalse("never-sent acquire must not trigger a native release", manager.calls.contains("host-a:migration-hold"));
    }

    @Test public void targetRebindFailureCompletesUnknownRecoveryAndReleasesItsClaim() throws Exception {
        FakeRepository repository = heldMigration();
        repository.hold.status = "Unknown"; repository.vmHost = "host-c";
        List<String> bindCalls = new ArrayList<>();
        FakeManager manager = new FakeManager() {
            @Override void call(String host, String action, Map<String, Object> command,
                                Consumer<MemoryAgentResponse> callback) {
                if ("vm-efficiency".equals(action)) {
                    if ("bind".equals(command.get("action"))) {
                        bindCalls.add(host);
                    }
                    throw new RuntimeException("simulated bind dispatch failure");
                }
                if ("state".equals(action)) {
                    callback.accept(response(host, "host-c".equals(host) ? "instance-c" : null));
                } else {
                    super.call(host, action, command, callback);
                }
            }
        };
        MemoryLifecycleHooks hooks = new MemoryLifecycleHooks();
        inject(hooks, "repository", repository); inject(hooks, "manager", manager);
        String[] failure = {null};

        assertFalse(recover(hooks, "host-c", failure));

        assertNotNull(failure[0]);
        assertEquals("the VM is absent from source and recorded target, then found on C", Collections.singletonList("host-c"), bindCalls);
        assertEquals("Unknown", repository.hold.status);
        assertFalse("the failed asynchronous bind frees the reconciliation claim",
                ((Set<String>) privateField(hooks, "reconcilingHolds")).contains(repository.hold.operationUuid));
    }

    @Test public void repeatedAgentCallbacksBindAndReleaseTheOriginalHoldOnlyOnce() throws Exception {
        FakeRepository repository = heldMigration();
        repository.hold.status = "Unknown"; repository.vmHost = "host-c";
        PlacementManager manager = new PlacementManager();
        manager.instances.put("host-c", "instance-c");
        manager.duplicateBindCallback = true; manager.duplicateHoldCallback = true;
        MemoryLifecycleHooks hooks = new MemoryLifecycleHooks();
        inject(hooks, "repository", repository); inject(hooks, "manager", manager);
        final int[] completions = {0};

        hooks.reconcileMigrationHold("vm-1", "op-1", new org.zstack.header.core.Completion(
                new org.zstack.header.core.AsyncBackup() {}) {
            @Override public void success() { completions[0]++; }
            @Override public void fail(org.zstack.header.errorcode.ErrorCode errorCode) {
                org.junit.Assert.fail(errorCode.getDetails());
            }
        });

        assertEquals("duplicate bind replies do not send duplicate releases", 1, manager.releaseCalls);
        assertEquals("duplicate Agent replies complete the caller once", 1, completions[0]);
        assertEquals("Released", repository.hold.status);
    }

    @Test public void operatorRecoversAHoldWhoseVmRestartedOnTheSource() throws Exception {
        FakeRepository repository = heldMigration();
        repository.hold.status = "Unknown";
        PlacementManager manager = new PlacementManager();
        manager.instances.put("host-a", "instance-restarted");
        MemoryLifecycleHooks hooks = new MemoryLifecycleHooks();
        inject(hooks, "repository", repository); inject(hooks, "manager", manager);
        String[] failure = {null};
        assertTrue(failure[0], recover(hooks, "host-a", failure));
        assertEquals(Arrays.asList("host-a:bind", "host-a:release"), manager.calls);
        assertEquals("the restarted source instance is bound", "instance-restarted", manager.bindCommand.get("expectedInstanceGeneration"));
        assertEquals("Released", repository.hold.status);
    }

    @Test public void operatorRecoveryOnTheSourceKeepsTheHoldsAcquireIdentity() throws Exception {
        for (boolean poolRecorded : Arrays.asList(false, true)) {
            FakeRepository repository = heldMigration();
            repository.hold.status = "Unknown"; repository.hold.sourceInstanceGeneration = null;
            repository.hold.poolGeneration = poolRecorded ? "pool-1" : null;
            PlacementManager manager = new PlacementManager();
            manager.instances.put("host-a", "instance-source");
            MemoryLifecycleHooks hooks = new MemoryLifecycleHooks();
            inject(hooks, "repository", repository); inject(hooks, "manager", manager);
            String[] failure = {null};

            assertEquals(failure[0], !poolRecorded, recover(hooks, "host-a", failure));

            assertEquals("the running source instance is bound", "instance-source",
                    manager.bindCommand.get("expectedInstanceGeneration"));
            assertNull("the current generation is not written into the hold", repository.hold.sourceInstanceGeneration);
            assertEquals(0, manager.releaseCalls);
            assertEquals(poolRecorded ? "Unknown" : "Released", repository.hold.status);
        }
    }

    @Test public void aRecoveryStepThatFailsAnswersTheOperationAndFreesTheHoldForARetry() throws Exception {
        FakeRepository repository = heldMigration();
        repository.hold.status = "Unknown";
        PlacementManager manager = new PlacementManager();
        manager.instances.put("host-a", "instance-restarted");
        MemoryLifecycleHooks hooks = new MemoryLifecycleHooks();
        inject(hooks, "repository", repository); inject(hooks, "manager", manager);
        repository.failedMerges = 1;
        String[] failure = {null};
        assertFalse("a recovery whose step failed is not a success", recover(hooks, "host-a", failure));
        assertNotNull("the operation is answered with the failure", failure[0]);
        failure[0] = null;
        assertTrue("the hold is not left as being reconciled: " + failure[0], recover(hooks, "host-a", failure));
        assertEquals("Released", repository.hold.status);
    }

    @Test public void manualRecoveryFailsAndFreesItsClaimWhenTheSecondIdentityQueryThrows() throws Exception {
        FakeRepository repository = heldMigration();
        repository.hold.status = "Unknown";
        repository.vmHost = "host-c";
        AtomicReference<Consumer<MemoryAgentResponse>> delayedSource = new AtomicReference<>();
        PlacementManager manager = new PlacementManager() {
            @Override void call(String host, String action, Map<String, Object> command,
                                Consumer<MemoryAgentResponse> callback) {
                if ("state".equals(action) && "host-a".equals(host) && delayedSource.compareAndSet(null, callback)) {
                    return;
                }
                super.call(host, action, command, callback);
            }
        };
        manager.instances.put("host-c", "current-instance");
        manager.throwingHosts.add("host-b");
        MemoryLifecycleHooks hooks = new MemoryLifecycleHooks();
        inject(hooks, "repository", repository); inject(hooks, "manager", manager);

        String[] failure = {null};
        recover(hooks, "host-c", failure);
        assertNull(failure[0]);
        delayedSource.get().accept(response("host-a", null));
        assertNotNull("a target query exception must fail the recovery task", failure[0]);
        assertEquals("Unknown", repository.hold.status);
        assertTrue(manager.calls.isEmpty());

        manager.throwingHosts.clear();
        failure[0] = null;
        assertTrue("the claim is released so a retry can finish", recover(hooks, "host-c", failure));
        assertNull(failure[0]);
        assertEquals("Released", repository.hold.status);
    }

    @Test public void operatorRecoversAMigratedVmAndAStoppedVm() throws Exception {
        FakeRepository repository = heldMigration();
        repository.hold.status = "Unknown"; repository.vmHost = "host-b";
        PlacementManager manager = new PlacementManager();
        manager.instances.put("host-b", "instance-target");
        MemoryLifecycleHooks hooks = new MemoryLifecycleHooks();
        inject(hooks, "repository", repository); inject(hooks, "manager", manager);
        String[] failure = {null};
        assertTrue(failure[0], recover(hooks, "host-b", failure));
        assertEquals(Arrays.asList("host-b:bind", "host-a:release"), manager.calls);
        assertEquals("Released", repository.hold.status);

        FakeRepository stopped = heldMigration();
        stopped.hold.status = "Unknown"; stopped.vmState = "Stopped"; stopped.vmHost = null;
        PlacementManager none = new PlacementManager();
        inject(hooks, "repository", stopped); inject(hooks, "manager", none);
        assertTrue(failure[0], recover(hooks, null, failure));
        assertEquals("a stopped VM only needs the source hold released", Collections.singletonList("host-a:release"), none.calls);
        assertEquals("Released", stopped.hold.status);
    }

    @Test public void operatorRecoveryTreatsADeletedHostAsNotHavingTheVm() throws Exception {
        FakeRepository repository = heldMigration();
        repository.hold.status = "Unknown"; repository.deletedHosts.add("host-b");
        PlacementManager manager = new PlacementManager();
        manager.instances.put("host-a", "instance-source");
        MemoryLifecycleHooks hooks = new MemoryLifecycleHooks();
        inject(hooks, "repository", repository); inject(hooks, "manager", manager);
        String[] failure = {null};
        assertTrue(failure[0], recover(hooks, "host-a", failure));
        assertEquals("Released", repository.hold.status);
    }

    @Test public void operatorRecoveryNeedsTheGenerationOfTheInstanceItBinds() throws Exception {
        FakeRepository repository = heldMigration();
        repository.hold.status = "Unknown";
        PlacementManager manager = new PlacementManager();
        manager.listedWithoutGeneration.add("host-a");
        MemoryLifecycleHooks hooks = new MemoryLifecycleHooks();
        inject(hooks, "repository", repository); inject(hooks, "manager", manager);
        String[] failure = {null};
        assertFalse(recover(hooks, "host-a", failure));
        assertEquals("the recorded generation is kept", "instance-source", repository.hold.sourceInstanceGeneration);
        assertTrue("nothing is bound without a generation", manager.calls.isEmpty());
    }

    @Test public void operatorRecoveryChangesNothingUnlessThePlatformAndBothHostsAgree() throws Exception {
        FakeRepository repository = heldMigration();
        repository.hold.status = "Unknown";
        PlacementManager manager = new PlacementManager();
        manager.instances.put("host-a", "instance-source"); manager.instances.put("host-b", "instance-target");
        MemoryLifecycleHooks hooks = new MemoryLifecycleHooks();
        inject(hooks, "repository", repository); inject(hooks, "manager", manager);
        String[] failure = {null};
        assertFalse("both Hosts still have the VM", recover(hooks, "host-a", failure));
        assertTrue(failure[0], failure[0].contains("target has it"));
        assertFalse("the platform places the VM on the source", recover(hooks, "host-b", failure));
        assertFalse("a running VM needs its Host", recover(hooks, null, failure));
        assertTrue("nothing is bound, revoked or released", manager.calls.isEmpty());
        assertEquals("Unknown", repository.hold.status);

        repository.hold.status = "Released";
        assertFalse(recover(hooks, "host-a", failure));
        assertTrue(failure[0], failure[0].contains("no unresolved memory migration hold"));
    }

    @Test public void incompleteSourceInventoryAllowsOrdinaryMigrationAndLeavesUnknownHold() throws Exception {
        FakeRepository repository = new FakeRepository();
        FakeManager manager = new FakeManager() {
            @Override void call(String host, String action, Map<String, Object> command,
                                Consumer<MemoryAgentResponse> callback) {
                if ("state".equals(action)) {
                    MemoryAgentResponse answer = response(host, "instance-source");
                    answer.state.put("poolGeneration", "pool-1");
                    answer.state.put("inventoryComplete", false);
                    callback.accept(answer);
                    return;
                }
                fail("incomplete source inventory must not acquire a native hold: " + action);
            }
        };
        MemoryLifecycleHooks hooks = new MemoryLifecycleHooks();
        inject(hooks, "repository", repository); inject(hooks, "manager", manager);
        VmInstanceInventory vm = new VmInstanceInventory(); vm.setUuid("vm-1"); vm.setHostUuid("host-a");
        final boolean[] completed = {false};
        hooks.preMigrateVm(vm, "host-b", new org.zstack.header.core.Completion(new org.zstack.header.core.AsyncBackup() {}) {
            @Override public void success() { completed[0] = true; }
            @Override public void fail(org.zstack.header.errorcode.ErrorCode errorCode) {
                org.junit.Assert.fail("memory preflight must not block ordinary migration: " + errorCode.getDetails());
            }
        });
        assertTrue(completed[0]);
        assertEquals("Unknown", repository.hold.status);
    }

    @Test public void aFailureAfterTheReservationLeavesTheReservedHoldUnknownAndAllowsMigration() throws Exception {
        FakeRepository repository = new FakeRepository();
        FakeManager manager = new FakeManager() {
            @Override void call(String host, String action, Map<String, Object> command,
                                Consumer<MemoryAgentResponse> callback) {
                throw new RuntimeException("simulated source state request failure");
            }
        };
        MemoryLifecycleHooks hooks = new MemoryLifecycleHooks();
        inject(hooks, "repository", repository); inject(hooks, "manager", manager);
        VmInstanceInventory vm = new VmInstanceInventory(); vm.setUuid("vm-1"); vm.setHostUuid("host-a");
        final int[] completions = {0};

        hooks.preMigrateVm(vm, "host-b", new org.zstack.header.core.Completion(new org.zstack.header.core.AsyncBackup() {}) {
            @Override public void success() { completions[0]++; }
            @Override public void fail(org.zstack.header.errorcode.ErrorCode errorCode) {
                org.junit.Assert.fail("memory preflight must not block ordinary migration: " + errorCode.getDetails());
            }
        });

        assertEquals(1, completions[0]);
        assertEquals("the reserved hold is left for the reconcile", "Unknown", repository.hold.status);
        assertEquals("Migration preflight failed after the hold was reserved", repository.hold.reason);
    }

    @Test public void aNoPoolReleaseThatCannotBeRecordedLeavesTheReservedHoldUnknown() throws Exception {
        FakeRepository repository = new FakeRepository();
        FakeManager manager = new FakeManager() {
            @Override void call(String host, String action, Map<String, Object> command,
                                Consumer<MemoryAgentResponse> callback) {
                calls.add(host + ":" + action);
                // The reservation is recorded; recording its release fails once.
                repository.failedMerges = 1;
                MemoryAgentResponse answer = response(host, "instance-source");
                answer.state.put("poolGeneration", "none");
                callback.accept(answer);
            }
        };
        MemoryLifecycleHooks hooks = new MemoryLifecycleHooks();
        inject(hooks, "repository", repository); inject(hooks, "manager", manager);
        VmInstanceInventory vm = new VmInstanceInventory(); vm.setUuid("vm-1"); vm.setHostUuid("host-a");
        final int[] completions = {0};

        hooks.preMigrateVm(vm, "host-b", new org.zstack.header.core.Completion(new org.zstack.header.core.AsyncBackup() {}) {
            @Override public void success() { completions[0]++; }
            @Override public void fail(org.zstack.header.errorcode.ErrorCode errorCode) {
                org.junit.Assert.fail("memory preflight must not block ordinary migration: " + errorCode.getDetails());
            }
        });

        assertEquals(1, completions[0]);
        assertEquals(Collections.singletonList("host-a:state"), manager.calls);
        assertEquals("the unrecorded release leaves the hold for the reconcile", "Unknown", repository.hold.status);
        assertEquals("Migration preflight failed after the hold was reserved", repository.hold.reason);
    }

    @Test public void aSourceStateDatabaseReadFailureDoesNotBlockOrdinaryMigration() throws Exception {
        FakeRepository repository = new FakeRepository() {
            @Override public MemoryStateVO state(String host) {
                throw new MemoryOperationException(MemoryErrors.error("MEMORY_TEST_DATABASE_UNAVAILABLE", "database unavailable"));
            }
        };
        FakeManager manager = new FakeManager();
        MemoryLifecycleHooks hooks = new MemoryLifecycleHooks();
        inject(hooks, "repository", repository); inject(hooks, "manager", manager);
        VmInstanceInventory vm = new VmInstanceInventory(); vm.setUuid("vm-1"); vm.setHostUuid("host-a");
        final int[] completions = {0};

        hooks.preMigrateVm(vm, "host-b", new org.zstack.header.core.Completion(new org.zstack.header.core.AsyncBackup() {}) {
            @Override public void success() { completions[0]++; }
            @Override public void fail(org.zstack.header.errorcode.ErrorCode errorCode) {
                org.junit.Assert.fail("state read failure must fail open: " + errorCode.getDetails());
            }
        });

        assertEquals(1, completions[0]);
        assertTrue(manager.calls.isEmpty());
    }

    @Test public void aMigrationWithAnActivePriorHoldLeavesItUntouched() throws Exception {
        FakeRepository repository = heldMigration();
        repository.hold.status = "Held";
        FakeManager manager = new FakeManager();
        MemoryLifecycleHooks hooks = new MemoryLifecycleHooks();
        inject(hooks, "repository", repository); inject(hooks, "manager", manager);
        VmInstanceInventory vm = new VmInstanceInventory(); vm.setUuid("vm-1"); vm.setHostUuid("host-a");
        AtomicDone done = new AtomicDone();

        hooks.preMigrateVm(vm, "host-c", new org.zstack.header.core.Completion(new org.zstack.header.core.AsyncBackup() {}) {
            @Override public void success() { done.done(); }
            @Override public void fail(org.zstack.header.errorcode.ErrorCode errorCode) {
                org.junit.Assert.fail("ordinary migration must proceed: " + errorCode.getDetails());
            }
        });

        assertTrue(done.done);
        assertEquals("Held", repository.hold.status);
        assertEquals("op-1", repository.hold.operationUuid);
        assertTrue("a rejected reservation must not touch the active Agent hold", manager.calls.isEmpty());
    }

    @Test public void aMigrationTakesItsOwnHoldAfterThePriorUnknownHoldIsRecovered() throws Exception {
        FakeRepository repository = heldMigration();
        repository.hold.status = "Unknown";
        assertTakesItsOwnHoldAfterRecoveringThePriorOne(repository, hooks -> { });
    }

    @Test public void aPreparingHoldLeftBehindIsRecoveredLikeAnUnknownOneBeforeTheNextMigration() throws Exception {
        FakeRepository repository = heldMigration();
        repository.hold.status = "Preparing";
        assertTakesItsOwnHoldAfterRecoveringThePriorOne(repository, hooks -> {
            // The observations of the source saw the hold settled for the grace period.
            hooks.reconcileUnknownMigrationHolds("host-a");
            assertEquals("Preparing", repository.hold.status);
            inject(hooks, "settledHoldGraceMillis", 0L);
        });
    }

    @Test public void aHeldHoldWhoseSourceHostWasDeletedIsRecoveredBeforeTheNextMigration() throws Exception {
        FakeRepository repository = heldMigration();
        // The callback of the migration to host-b was lost and its source was deleted: no observation reconciles it.
        repository.deletedHosts.add("host-a"); repository.vmHost = "host-b";
        PlacementManager manager = new PlacementManager() {
            @Override void call(String host, String action, Map<String, Object> command,
                                Consumer<MemoryAgentResponse> callback) {
                if ("migration-hold".equals(action) && "acquire".equals(command.get("holdAction"))) {
                    calls.add(host + ":acquire");
                    MemoryAgentResponse answer = response(host, null);
                    answer.operationUuid = String.valueOf(command.get("operationUuid"));
                    callback.accept(answer);
                    return;
                }
                super.call(host, action, command, callback);
            }
        };
        manager.instances.put("host-b", "instance-target");
        MemoryLifecycleHooks hooks = new MemoryLifecycleHooks();
        inject(hooks, "repository", repository); inject(hooks, "manager", manager);
        VmInstanceInventory vm = new VmInstanceInventory(); vm.setUuid("vm-1"); vm.setHostUuid("host-b");
        AtomicDone done = new AtomicDone();

        hooks.preMigrateVm(vm, "host-c", new org.zstack.header.core.Completion(new org.zstack.header.core.AsyncBackup() {}) {
            @Override public void success() { done.done(); }
            @Override public void fail(org.zstack.header.errorcode.ErrorCode errorCode) {
                org.junit.Assert.fail("ordinary migration must proceed: " + errorCode.getDetails());
            }
        });

        assertEquals(1, done.calls);
        assertEquals("the prior hold is closed without its deleted source, then this migration takes its own",
                Arrays.asList("host-b:bind", "host-b:acquire"), manager.calls);
        assertNotEquals("op-1", repository.hold.operationUuid);
        assertEquals("host-b", repository.hold.sourceHostUuid);
        assertEquals("host-c", repository.hold.targetHostUuid);
        assertEquals("Held", repository.hold.status);
    }

    @Test public void anAgentAnswerThatCannotBeReadLeavesTheVmUnknownAndTheMigrationStillProceeds() throws Exception {
        FakeRepository repository = heldMigration();
        repository.hold.status = "Unknown";
        FakeManager manager = new FakeManager() {
            @Override void call(String host, String action, Map<String, Object> command,
                                Consumer<MemoryAgentResponse> callback) {
                MemoryAgentResponse answer = response(host, null);
                answer.state = new HashMap<String, Object>() {
                    @Override public Object get(Object key) { throw new IllegalStateException("unreadable state"); }
                };
                // Like the message bus, the caller of an Agent callback does not see what the callback throws.
                try {
                    callback.accept(answer);
                } catch (RuntimeException ignored) {
                    calls.add(host + ":callback-failed");
                }
            }
        };
        MemoryLifecycleHooks hooks = new MemoryLifecycleHooks();
        inject(hooks, "repository", repository); inject(hooks, "manager", manager);
        VmInstanceInventory vm = new VmInstanceInventory(); vm.setUuid("vm-1"); vm.setHostUuid("host-a");
        AtomicDone done = new AtomicDone();

        hooks.preMigrateVm(vm, "host-c", new org.zstack.header.core.Completion(new org.zstack.header.core.AsyncBackup() {}) {
            @Override public void success() { done.done(); }
            @Override public void fail(org.zstack.header.errorcode.ErrorCode errorCode) {
                org.junit.Assert.fail("ordinary migration must proceed: " + errorCode.getDetails());
            }
        });

        assertEquals("the prior hold's reconcile ends, so the migration is answered", 1, done.calls);
        assertTrue(manager.calls.toString(), manager.calls.isEmpty());
        assertEquals("Unknown", repository.hold.status);
        assertFalse(((Set<String>) privateField(hooks, "reconcilingHolds")).contains("op-1"));
    }

    private interface HooksStep {
        void run(MemoryLifecycleHooks hooks) throws Exception;
    }

    private static void assertTakesItsOwnHoldAfterRecoveringThePriorOne(FakeRepository repository, HooksStep before)
            throws Exception {
        List<String> requests = new ArrayList<>();
        FakeManager manager = new FakeManager() {
            @Override void call(String host, String action, Map<String, Object> command,
                                Consumer<MemoryAgentResponse> callback) {
                if (!"state".equals(action) && !"migration-hold".equals(action)) {
                    super.call(host, action, command, callback);
                    return;
                }
                calls.add(host + ":" + action);
                MemoryAgentResponse answer = response(host, "host-a".equals(host) ? "instance-source" : null);
                answer.operationUuid = String.valueOf(command.get("operationUuid"));
                if ("state".equals(action)) {
                    answer.state.put("poolGeneration", "pool-1");
                } else {
                    requests.add(command.get("holdAction") + ":" + command.get("operationUuid"));
                }
                callback.accept(answer);
            }
        };
        MemoryLifecycleHooks hooks = new MemoryLifecycleHooks();
        inject(hooks, "repository", repository); inject(hooks, "manager", manager);
        before.run(hooks);
        VmInstanceInventory vm = new VmInstanceInventory(); vm.setUuid("vm-1"); vm.setHostUuid("host-a");
        List<String> holdsAtSuccess = new ArrayList<>();

        hooks.preMigrateVm(vm, "host-c", new org.zstack.header.core.Completion(new org.zstack.header.core.AsyncBackup() {}) {
            @Override public void success() {
                holdsAtSuccess.addAll(requests);
            }
            @Override public void fail(org.zstack.header.errorcode.ErrorCode errorCode) {
                org.junit.Assert.fail("ordinary migration must proceed: " + errorCode.getDetails());
            }
        });

        assertEquals(2, holdsAtSuccess.size());
        assertEquals("release:op-1", holdsAtSuccess.get(0));
        assertTrue(holdsAtSuccess.get(1), holdsAtSuccess.get(1).startsWith("acquire:"));
        assertNotEquals("acquire:op-1", holdsAtSuccess.get(1));
        assertEquals("acquire:" + repository.hold.operationUuid, holdsAtSuccess.get(1));
        assertEquals("Held", repository.hold.status);
        assertEquals("host-c", repository.hold.targetHostUuid);
    }

    @Test public void migrationCompletionIsAnsweredOnceWhenHoldReadFails() throws Exception {
        FakeRepository repository = heldMigration();
        repository.failedTransactions = 1;
        MemoryLifecycleHooks hooks = new MemoryLifecycleHooks();
        inject(hooks, "repository", repository); inject(hooks, "manager", new FakeManager());
        VmInstanceInventory vm = new VmInstanceInventory(); vm.setUuid("vm-1");
        AtomicDone done = new AtomicDone();

        hooks.afterMigrateVm(vm, "host-a", done);

        assertEquals(1, done.calls);
    }

    @Test public void aHoldTheBusyHostIsStillDecidingIsAskedAgain() throws Exception {
        FakeRepository repository = heldMigration();
        List<String> holds = new ArrayList<>();
        FakeManager manager = new FakeManager() {
            @Override void call(String host, String action, Map<String, Object> command, Consumer<MemoryAgentResponse> callback) {
                if (!"migration-hold".equals(action)) {
                    super.call(host, action, command, callback);
                    return;
                }
                holds.add(String.valueOf(command.get("holdAction")));
                MemoryAgentResponse answer = response(host, null);
                if (holds.size() == 1) {
                    answer.status = "Converging";
                    answer.reasonCode = "HOST_OPERATION_IN_PROGRESS";
                }
                callback.accept(answer);
            }
        };
        migrate(repository, manager);
        assertEquals(Arrays.asList("release", "release"), holds);
        assertEquals("Released", repository.hold.status);
    }

    @Test public void vmStopDestroyAndFailedStartDoNotIssueMemoryAgentCalls() throws Exception {
        FakeManager manager = new FakeManager();
        MemoryLifecycleHooks hooks = new MemoryLifecycleHooks();
        inject(hooks, "repository", new FakeRepository() {
            @Override public MemoryStateVO state(String host) {
                return hostState("{\"control\":\"active\",\"ksm\":{\"enabled\":true},\"zram\":{\"enabled\":false}}",
                        "{\"capabilities\":{\"supported\":true,\"ksm\":true,\"zram\":true}}");
            }
        });
        inject(hooks, "manager", manager);
        VmInstanceInventory vm = new VmInstanceInventory(); vm.setUuid("vm-1"); vm.setHostUuid("host-a");

        hooks.failedToStartVm(vm, null);
        hooks.beforeStopVm(vm);
        hooks.afterStopVm(vm);
        hooks.afterDestroyVm(vm);

        assertTrue("only start binds; stop/destroy and failed start do not revoke", manager.calls.isEmpty());
    }

    @Test public void lifecycleNotificationsSkipHostsWithoutAnEnabledSupportedFeature() throws Exception {
        assertNoLifecycleRequests(null);
        assertNoLifecycleRequests(hostState(
                "{\"control\":\"active\",\"ksm\":{\"enabled\":false},\"zram\":{\"enabled\":false}}",
                "{\"capabilities\":{\"supported\":true,\"ksm\":true,\"zram\":true}}"));
        assertNoLifecycleRequests(hostState(
                "{\"control\":\"active\",\"ksm\":{\"enabled\":true},\"zram\":{\"enabled\":false}}",
                "{\"capabilities\":{\"supported\":false,\"ksm\":false,\"zram\":false}}"));
        assertNoLifecycleRequests(hostState(
                "{\"control\":\"active\",\"ksm\":{\"enabled\":true},\"zram\":{\"enabled\":false}}",
                "{\"capabilities\":{\"supported\":true,\"ksm\":false,\"zram\":true}}"));
    }

    @Test public void lifecycleNotificationsKeepKsmOnlyAndUnknownZramCapabilityBehavior() throws Exception {
        assertLifecycleRequest(
                "{\"control\":\"active\",\"ksm\":{\"enabled\":true},\"zram\":{\"enabled\":false}}",
                "{\"capabilities\":{\"supported\":true,\"ksm\":true,\"zram\":false}}");
        assertLifecycleRequest(
                "{\"control\":\"active\",\"ksm\":{\"enabled\":false},\"zram\":{\"enabled\":true}}",
                "{\"capabilities\":{\"supported\":true,\"ksm\":false,\"zram\":false,\"zramReasonCode\":\"SERVICE_RECLAIM_CAPABILITY_UNKNOWN\"}}");
    }

    private static void assertLifecycleRequest(String desired, String observed) throws Exception {
        FakeRepository repository = new FakeRepository() {
            @Override public MemoryStateVO state(String host) { return hostState(desired, observed); }
        };
        FakeManager manager = new FakeManager() {
            @Override void call(String host, String action, Map<String, Object> command,
                                Consumer<MemoryAgentResponse> callback) {
                if ("state".equals(action)) {
                    calls.add(host + ":" + action);
                    callback.accept(response(host, "instance-1"));
                } else {
                    super.call(host, action, command, callback);
                }
            }
        };
        MemoryLifecycleHooks hooks = new MemoryLifecycleHooks();
        inject(hooks, "repository", repository); inject(hooks, "manager", manager);
        VmInstanceInventory vm = new VmInstanceInventory(); vm.setUuid("vm-1"); vm.setHostUuid("host-a");
        hooks.afterStartVm(vm);
        assertEquals(Arrays.asList("host-a:state", "host-a:vm-efficiency"), manager.calls);
    }

    private static void assertNoLifecycleRequests(MemoryStateVO hostState) throws Exception {
        FakeRepository repository = new FakeRepository() {
            @Override public MemoryStateVO state(String host) { return hostState; }
        };
        FakeManager manager = new FakeManager();
        MemoryLifecycleHooks hooks = new MemoryLifecycleHooks();
        inject(hooks, "repository", repository); inject(hooks, "manager", manager);
        VmInstanceInventory vm = new VmInstanceInventory(); vm.setUuid("vm-1"); vm.setHostUuid("host-a");

        hooks.afterStartVm(vm);
        hooks.failedToStartVm(vm, null);
        hooks.beforeStopVm(vm);
        hooks.afterStopVm(vm);
        hooks.afterDestroyVm(vm);

        assertTrue("VM lifecycle does not call the memory Agent for a host without an active supported feature",
                manager.calls.isEmpty());
    }

    private static MemoryStateVO hostState(String desired, String observed) {
        MemoryStateVO state = new MemoryStateVO();
        state.setHostUuid("host-a"); state.setDesired(desired); state.setState(observed);
        return state;
    }

    /** A direct migration whose command was handed to the hypervisor. */
    private static void issuedDirect(MemoryMigrationVO hold) {
        hold.swapDirect = true; hold.swapDirectState = "{\"commandIssued\":true}";
    }

    /** A separate row, as the database returns: changing it leaves a caller's earlier snapshot as it was. */
    private static MemoryMigrationVO storedCopy(MemoryMigrationVO hold) {
        MemoryMigrationVO copy = new MemoryMigrationVO();
        copy.vmUuid = hold.vmUuid; copy.operationUuid = hold.operationUuid;
        copy.sourceHostUuid = hold.sourceHostUuid; copy.targetHostUuid = hold.targetHostUuid;
        copy.poolGeneration = hold.poolGeneration; copy.targetPoolGeneration = hold.targetPoolGeneration;
        copy.sourceHoldStatus = hold.sourceHoldStatus; copy.targetHoldStatus = hold.targetHoldStatus;
        copy.swapDirect = hold.swapDirect; copy.swapDirectState = hold.swapDirectState;
        copy.sourceInstanceGeneration = hold.sourceInstanceGeneration;
        copy.targetInstanceGeneration = hold.targetInstanceGeneration;
        copy.status = hold.status; copy.reason = hold.reason;
        return copy;
    }

    @Test public void aFailedHostLookupWhenAskingABusyHostAgainLeavesTheHoldForTheReconcile() throws Exception {
        boolean[] lookupFails = {false};
        FakeRepository repository = new FakeRepository() {
            @Override public boolean hostExists(String host) {
                if (lookupFails[0]) {
                    throw new IllegalStateException("simulated Host lookup failure");
                }
                return super.hostExists(host);
            }
        };
        repository.hold = heldMigration().hold;
        List<Runnable> retries = new ArrayList<>();
        List<String> holds = new ArrayList<>();
        FakeManager manager = new FakeManager() {
            @Override void later(Runnable task, long seconds) { retries.add(task); }
            @Override void call(String host, String action, Map<String, Object> command, Consumer<MemoryAgentResponse> callback) {
                if (!"migration-hold".equals(action)) {
                    super.call(host, action, command, callback);
                    return;
                }
                holds.add(String.valueOf(command.get("holdAction")));
                MemoryAgentResponse answer = response(host, null);
                answer.status = "Converging"; answer.reasonCode = "HOST_OPERATION_IN_PROGRESS";
                callback.accept(answer);
            }
        };
        MemoryLifecycleHooks hooks = new MemoryLifecycleHooks();
        inject(hooks, "repository", repository); inject(hooks, "manager", manager);
        VmInstanceInventory vm = new VmInstanceInventory(); vm.setUuid("vm-1");
        AtomicDone done = new AtomicDone();
        hooks.afterMigrateVm(vm, "host-a", done);
        assertEquals(1, retries.size());

        // The retry runs later, outside the migration callback.
        lookupFails[0] = true;
        retries.get(0).run();

        assertEquals(1, done.calls);
        assertEquals(Collections.singletonList("release"), holds);
        assertNotEquals("the reconcile still releases the hold", "Released", repository.hold.status);
    }

    @Test public void aDirectRowThatWentTheOrdinaryWayFollowsTheOrdinaryTargetRules() throws Exception {
        // The return to ordinary was not recorded: the row is still direct, but its command was never issued.
        FakeRepository repository = heldMigration();
        repository.hold.swapDirect = true; repository.hold.swapDirectState = "{}";
        repository.hold.sourceHoldStatus = "Held"; repository.hold.targetHoldStatus = "Unknown";
        repository.hostsWithoutPool.add("host-b");
        FakeManager manager = new FakeManager() {
            @Override void call(String host, String action, Map<String, Object> command,
                                Consumer<MemoryAgentResponse> callback) {
                if ("state".equals(action) && "host-b".equals(host)) {
                    MemoryAgentResponse answer = response(host, null);
                    ((Map<String, Object>) answer.state.get("vms")).put("vm-1", new HashMap<>());
                    answer.state.put("managed", false);
                    Map<String, Object> capabilities = new HashMap<>(); answer.state.put("capabilities", capabilities);
                    capabilities.put("service", false);
                    callback.accept(answer);
                } else {
                    super.call(host, action, command, callback);
                }
            }
        };
        migrate(repository, manager);
        assertEquals("an ordinary migration to a Host without a pool needs no target generation",
                "Released", repository.hold.status);
        assertNull(manager.bindCommand);
    }

    @Test public void anOldDirectHoldIsReleasedWhenTheVmMovedOnToAHostWithoutAPool() throws Exception {
        FakeRepository repository = heldMigration();
        issuedDirect(repository.hold);
        repository.hold.status = "Unknown"; repository.vmHost = "host-c";
        repository.hold.sourceHoldStatus = "Held"; repository.hold.targetHoldStatus = "Held";
        repository.hold.targetPoolGeneration = "pool-target";
        PlacementManager manager = new PlacementManager();
        manager.instances.put("host-c", "instance-c"); manager.noPoolHosts.add("host-c");
        MemoryLifecycleHooks hooks = new MemoryLifecycleHooks();
        inject(hooks, "repository", repository); inject(hooks, "manager", manager);
        String[] failure = {null};

        assertTrue(failure[0], recover(hooks, "host-c", failure));

        assertFalse("C was reached the ordinary way and has nothing to bind", manager.calls.contains("host-c:bind"));
        assertTrue("both Hosts of the old direct hold release it",
                manager.calls.contains("host-a:release") && manager.calls.contains("host-b:release"));
        assertEquals("Released", repository.hold.status);
    }

    private static FakeRepository heldMigration() {
        FakeRepository repository = new FakeRepository();
        MemoryMigrationVO hold = new MemoryMigrationVO();
        hold.vmUuid = "vm-1"; hold.operationUuid = "op-1"; hold.sourceHostUuid = "host-a";
        hold.targetHostUuid = "host-b"; hold.poolGeneration = "pool-1";
        hold.sourceInstanceGeneration = "instance-source"; hold.status = "Held";
        repository.hold = hold;
        return repository;
    }

    private static void migrate(FakeRepository repository, FakeManager manager) throws Exception {
        MemoryLifecycleHooks hooks = new MemoryLifecycleHooks();
        inject(hooks, "repository", repository); inject(hooks, "manager", manager);
        VmInstanceInventory vm = new VmInstanceInventory(); vm.setUuid("vm-1");
        AtomicDone done = new AtomicDone();
        hooks.afterMigrateVm(vm, "host-a", done);
        assertTrue(done.done);
    }

    @Test public void migrationToATargetWithoutAZramPoolReleasesWithoutATargetInstanceGeneration() throws Exception {
        FakeRepository repository = heldMigration();
        repository.hostsWithoutPool.add("host-b");
        FakeManager manager = new FakeManager() {
            @Override void call(String host, String action, Map<String, Object> command,
                                Consumer<MemoryAgentResponse> callback) {
                if ("state".equals(action) && "host-b".equals(host)) {
                    // The target lists the VM from libvirt; its stopped ZRAM service gives no generation.
                    MemoryAgentResponse answer = response(host, null);
                    ((Map<String, Object>) answer.state.get("vms")).put("vm-1", new HashMap<>());
                    answer.state.put("managed", false);
                    Map<String, Object> capabilities = new HashMap<>(); answer.state.put("capabilities", capabilities);
                    capabilities.put("service", false);
                    callback.accept(answer);
                } else {
                    super.call(host, action, command, callback);
                }
            }
        };
        migrate(repository, manager);
        assertEquals("Released", repository.hold.status);
        assertNull("nothing is bound on a target without a pool", manager.bindCommand);
        assertNull("migration does not issue a VM revoke", manager.revokeCommand);
    }

    @Test public void targetPoolIsCheckedFreshWhenManagementNodeHasNoCachedPool() throws Exception {
        FakeRepository repository = heldMigration();
        repository.hostsWithoutPool.add("host-b");
        FakeManager manager = new FakeManager() {
            @Override void call(String host, String action, Map<String, Object> command,
                                Consumer<MemoryAgentResponse> callback) {
                if ("host-b".equals(host) && "state".equals(action)) {
                    MemoryAgentResponse answer = response(host, "instance-target");
                    answer.state.put("managed", true);
                    Map<String, Object> zram = new HashMap<>();
                    zram.put("serviceState", "active"); zram.put("poolGeneration", "pool-target");
                    zram.put("pool", Collections.singletonMap("pool_generation", "pool-target"));
                    answer.state.put("zram", zram);
                    answer.state.put("capabilities", Collections.singletonMap("service", true));
                    callback.accept(answer);
                } else {
                    super.call(host, action, command, callback);
                }
            }
        };
        migrate(repository, manager);
        assertNotNull("the fresh target pool requires a VM bind", manager.bindCommand);
        assertEquals("host-b", manager.bindCommand.get("hostUuid"));
        assertEquals("Released", repository.hold.status);
    }

    @Test public void anUnreadTargetPoolIsNotAcceptedDuringManualRecovery() throws Exception {
        FakeRepository repository = heldMigration();
        repository.hold.status = "Unknown";
        repository.vmHost = "host-b";
        PlacementManager manager = new PlacementManager() {
            @Override void call(String host, String action, Map<String, Object> command,
                                Consumer<MemoryAgentResponse> callback) {
                if ("state".equals(action) && "host-b".equals(host)) {
                    MemoryAgentResponse answer = response(host, "instance-target");
                    answer.state.put("managed", true);
                    answer.state.put("zram", Collections.singletonMap("serviceState", "active"));
                    callback.accept(answer);
                } else if ("state".equals(action) && "host-a".equals(host)) {
                    callback.accept(response(host, null));
                } else {
                    super.call(host, action, command, callback);
                }
            }
        };
        MemoryLifecycleHooks hooks = new MemoryLifecycleHooks();
        inject(hooks, "repository", repository); inject(hooks, "manager", manager);
        String[] failure = {null};
        assertFalse(recover(hooks, "host-b", failure));
        assertNotNull(failure[0]);
        assertTrue(manager.calls.isEmpty());
        assertEquals("Unknown", repository.hold.status);
    }

    @Test public void aTargetWhoseRunningServiceCannotBeReadKeepsTheHold() throws Exception {
        FakeRepository repository = heldMigration();
        // The target's last observation could not read its running service, so it recorded no pool.
        repository.hostsWithoutPool.add("host-b");
        FakeManager manager = new FakeManager() {
            @Override void call(String host, String action, Map<String, Object> command,
                                Consumer<MemoryAgentResponse> callback) {
                if ("state".equals(action) && "host-b".equals(host)) {
                    MemoryAgentResponse answer = response(host, null);
                    ((Map<String, Object>) answer.state.get("vms")).put("vm-1",
                            Collections.singletonMap("identityReason", "VM_IDENTITY_UNAVAILABLE"));
                    answer.state.put("managed", true);
                    answer.state.put("zram", Collections.singletonMap("serviceState", "active"));
                    Map<String, Object> capabilities = new HashMap<>(); answer.state.put("capabilities", capabilities);
                    capabilities.put("service", false); capabilities.put("zram", false);
                    capabilities.put("zramReasonCode", "SERVICE_RECLAIM_CAPABILITY_UNKNOWN");
                    callback.accept(answer);
                } else {
                    super.call(host, action, command, callback);
                }
            }
        };
        MemoryLifecycleHooks hooks = new MemoryLifecycleHooks();
        inject(hooks, "repository", repository); inject(hooks, "manager", manager);
        VmInstanceInventory vm = new VmInstanceInventory(); vm.setUuid("vm-1");
        hooks.afterMigrateVm(vm, "host-a", new AtomicDone());
        hooks.reconcileUnknownMigrationHolds("host-a");
        assertEquals("Unknown", repository.hold.status);
        assertNull(manager.bindCommand);
        assertNull("management-node migration hooks never issue VM revoke", manager.revokeCommand);
    }

    @Test public void preDeleteHostContinuesWhenMemoryStateLookupFails() throws Exception {
        MemoryLifecycleHooks hooks = new MemoryLifecycleHooks();
        inject(hooks, "repository", new FakeRepository() {
            @Override public MemoryStateVO state(String host) {
                throw new IllegalStateException("simulated database read failure");
            }
        });
        HostInventory host = new HostInventory();
        host.setUuid("host-a");

        hooks.preDeleteHost(host);
    }

    @Test public void manualRecoveryCompletesAndReleasesClaimWhenTargetGenerationWriteFails() throws Exception {
        FakeRepository repository = heldMigration();
        repository.vmHost = "host-b";
        repository.failedMerges = 1;
        AtomicReference<Consumer<MemoryAgentResponse>> pendingTargetState = new AtomicReference<>();
        FakeManager manager = new FakeManager() {
            @Override void call(String host, String action, Map<String, Object> command,
                                Consumer<MemoryAgentResponse> callback) {
                if ("state".equals(action)) {
                    calls.add(host + ":" + action);
                    if ("host-b".equals(host) && pendingTargetState.get() == null) {
                        pendingTargetState.set(callback);
                    } else {
                        callback.accept(response(host, "host-b".equals(host) ? "instance-target" : null));
                    }
                } else {
                    super.call(host, action, command, callback);
                }
            }
        };
        MemoryLifecycleHooks hooks = new MemoryLifecycleHooks();
        inject(hooks, "repository", repository); inject(hooks, "manager", manager);
        AtomicInteger successes = new AtomicInteger();
        AtomicInteger failures = new AtomicInteger();
        String[] failureCode = {null};
        org.zstack.header.core.Completion completion = new org.zstack.header.core.Completion(
                new org.zstack.header.core.AsyncBackup() {}) {
            @Override public void success() { successes.incrementAndGet(); }
            @Override public void fail(org.zstack.header.errorcode.ErrorCode errorCode) {
                failures.incrementAndGet(); failureCode[0] = errorCode.getCode();
            }
        };

        hooks.recoverMigrationHold("vm-1", "host-b", completion);
        assertNotNull("target identity response is pending after source identity was checked", pendingTargetState.get());
        pendingTargetState.get().accept(response("host-b", "instance-target"));

        assertEquals("the failed generation write completes recovery with an error", 1, failures.get());
        assertEquals(0, successes.get());
        assertEquals("the existing persistence error is preserved", "MEMORY_TEST_DATABASE_UNAVAILABLE", failureCode[0]);
        assertFalse("the failed recovery releases its claim for retry",
                ((Set<?>) privateField(hooks, "reconcilingHolds")).contains(repository.hold.operationUuid));
        assertFalse("the failed attempt must not bind the target", manager.calls.contains("host-b:vm-efficiency"));
        assertFalse("the failed attempt must not release the source hold", manager.calls.contains("host-a:migration-hold"));

        hooks.recoverMigrationHold("vm-1", "host-b", completion);

        assertEquals("the same hold is retryable after persistence recovers", 1, successes.get());
        assertEquals(1, failures.get());
        assertEquals("Released", repository.hold.status);
        assertFalse(((Set<?>) privateField(hooks, "reconcilingHolds")).contains(repository.hold.operationUuid));
        int targetBind = manager.calls.indexOf("host-b:vm-efficiency");
        int sourceRelease = manager.calls.indexOf("host-a:migration-hold");
        assertTrue("retry binds the verified target: " + manager.calls, targetBind >= 0);
        assertTrue("retry releases the source hold: " + manager.calls, sourceRelease >= 0);
        assertTrue("retry binds B before releasing A: " + manager.calls, targetBind < sourceRelease);
    }

    @Test public void existingVmBindingsSkipAlreadyBoundInstances() throws Exception {
        MemoryLifecycleHooks hooks = new MemoryLifecycleHooks();
        FakeManager manager = new FakeManager();
        inject(hooks, "manager", manager);
        inject(hooks, "repository", new FakeRepository() {
            @Override public MemoryStateVO state(String host) {
                MemoryStateVO state = new MemoryStateVO();
                state.setStatus("Succeeded"); state.setDesiredRevision(1L); state.setAppliedRevision(1L);
                return state;
            }
        });
        MemoryAgentResponse response = new MemoryAgentResponse();
        Map<String, Object> vm = new HashMap<>(); vm.put("instanceGeneration", "new-instance");
        Map<String, Object> state = new HashMap<>(); state.put("inventoryComplete", true);
        state.put("vms", Collections.singletonMap("vm-1", vm)); response.state = state;
        hooks.reconcileObservedBindings("host-a", response);
        assertEquals("vm-1", manager.reconciledVm);
        manager.reconciledVm = null;
        // The service reports a bound VM with these wire names; such a VM is not bound again.
        vm.put("binding_generation", "new-instance"); vm.put("binding_mode", "auto");
        hooks.reconcileObservedBindings("host-a", response);
        assertNull("a VM already bound at its instance generation is not bound again", manager.reconciledVm);
        vm.remove("binding_generation"); state.put("inventoryComplete", false);
        hooks.reconcileObservedBindings("host-a", response);
        assertNull("an incomplete inventory must not trigger VM configuration reconciliation", manager.reconciledVm);
    }

    private static MemoryAgentResponse response(String host, String generation) {
        MemoryAgentResponse response = new MemoryAgentResponse();
        response.operationUuid = "op-1"; response.status = "Succeeded";
        Map<String, Object> vms = new HashMap<>();
        if (generation != null) {
            vms.put("vm-1", Collections.singletonMap("instanceGeneration", generation));
        }
        Map<String, Object> state = new HashMap<>();
        state.put("vms", vms); state.put("inventoryComplete", true);
        response.state = state;
        return response;
    }

    @Test public void directMigrationWithoutTargetGenerationKeepsHoldsUnknown() throws Exception {
        FakeRepository repository = heldMigration();
        issuedDirect(repository.hold);
        FakeManager manager = new FakeManager() {
            @Override void call(String host, String action, Map<String, Object> command,
                                Consumer<MemoryAgentResponse> callback) {
                if ("host-b".equals(host) && "state".equals(action)) {
                    MemoryAgentResponse answer = response(host, null);
                    answer.state.put("managed", true);
                    answer.state.put("vms", Collections.singletonMap("vm-1", Collections.emptyMap()));
                    Map<String, Object> capabilities = new HashMap<>(); capabilities.put("service", true);
                    capabilities.put("zram", false); answer.state.put("capabilities", capabilities);
                    capabilities.put("zramReasonCode", "UNSUPPORTED_RECLAIM_KERNEL");
                    callback.accept(answer);
                } else {
                    super.call(host, action, command, callback);
                }
            }
        };
        migrate(repository, manager);
        assertNull(manager.bindCommand);
        assertNull(manager.revokeCommand);
        assertEquals("Unknown", repository.hold.status);
    }

    private static boolean reconcile(MemoryLifecycleHooks hooks, String[] failure) {
        final boolean[] success = {false};
        hooks.reconcileMigrationHold("vm-1", "op-1", new org.zstack.header.core.Completion(new org.zstack.header.core.AsyncBackup() {}) {
            @Override public void success() { success[0] = true; }
            @Override public void fail(org.zstack.header.errorcode.ErrorCode errorCode) { failure[0] = errorCode.getDetails(); }
        });
        return success[0];
    }

    @Test public void directOperatorRecoveryKeepsHoldWhenTargetGenerationIsUnknown() throws Exception {
        FakeRepository repository = heldMigration();
        repository.hold.status = "Unknown"; issuedDirect(repository.hold);
        repository.hold.sourceHoldStatus = "Held"; repository.hold.targetHoldStatus = "Held";
        repository.hold.targetPoolGeneration = "pool-target";
        repository.hostsWithoutPool.add("host-b"); repository.vmHost = "host-b";
        PlacementManager manager = new PlacementManager();
        manager.listedWithoutGeneration.add("host-b");
        MemoryLifecycleHooks hooks = new MemoryLifecycleHooks();
        inject(hooks, "repository", repository); inject(hooks, "manager", manager);
        String[] failure = {null};
        assertFalse(recover(hooks, "host-b", failure));
        assertNotNull("missing target identity must return a recovery failure", failure[0]);
        assertTrue("the direct target must not fall back to the source generation", manager.calls.isEmpty());
        assertEquals("Unknown", repository.hold.status);
        assertEquals("Held", repository.hold.sourceHoldStatus);
        assertEquals("Held", repository.hold.targetHoldStatus);
    }

    @Test public void deletedSourceHostIsAbsentDuringAutomaticDirectHoldRecovery() throws Exception {
        FakeRepository repository = heldMigration();
        issuedDirect(repository.hold);
        repository.hold.status = "Unknown";
        repository.hold.sourceHoldStatus = "Held"; repository.hold.targetHoldStatus = "Held";
        repository.hold.poolGeneration = "pool-source"; repository.hold.targetPoolGeneration = "pool-target";
        repository.vmDeleted = true; repository.deletedHosts.add("host-a");
        PlacementManager manager = new PlacementManager();
        MemoryLifecycleHooks hooks = new MemoryLifecycleHooks();
        inject(hooks, "repository", repository); inject(hooks, "manager", manager);
        hooks.reconcileUnknownMigrationHolds("host-b");
        assertEquals("Released", repository.hold.status);
        assertTrue("the live target Host is still queried", manager.stateCalls.contains("host-b"));
        assertFalse("the deleted source Host is not queried", manager.stateCalls.contains("host-a"));
        assertTrue("the live target hold is released", manager.calls.contains("host-b:release"));
        assertFalse("the deleted source Host receives no release", manager.calls.contains("host-a:release"));
    }

    @Test public void directMigrationReleasesEachPoolUsingItsOwnGeneration() throws Exception {
        FakeRepository repository = heldMigration();
        issuedDirect(repository.hold);
        repository.hold.targetPoolGeneration = "pool-destination";
        repository.hold.sourceHoldStatus = "Held"; repository.hold.targetHoldStatus = "Held";
        Map<String, Map<String, Object>> releases = new LinkedHashMap<>();
        FakeManager manager = new FakeManager() {
            @Override void call(String host, String action, Map<String, Object> command, Consumer<MemoryAgentResponse> callback) {
                if ("migration-hold".equals(action)) {
                    releases.put(host, new LinkedHashMap<>(command));
                }
                super.call(host, action, command, callback);
            }
        };
        migrate(repository, manager);
        assertEquals("release", releases.get("host-a").get("holdAction"));
        assertEquals("host-a", releases.get("host-a").get("hostUuid"));
        assertEquals("pool-1", releases.get("host-a").get("poolGeneration"));
        assertEquals("release", releases.get("host-b").get("holdAction"));
        assertEquals("host-b", releases.get("host-b").get("hostUuid"));
        assertEquals("pool-destination", releases.get("host-b").get("poolGeneration"));
        assertEquals("Released", repository.hold.sourceHoldStatus);
        assertEquals("Released", repository.hold.targetHoldStatus);
        assertEquals("Released", repository.hold.status);
    }

    @Test public void lostDestinationReleaseCannotBeReportedAsReleased() throws Exception {
        FakeRepository repository = heldMigration();
        issuedDirect(repository.hold);
        repository.hold.targetPoolGeneration = "pool-destination";
        repository.hold.sourceHoldStatus = "Held"; repository.hold.targetHoldStatus = "Held";
        FakeManager manager = new FakeManager() {
            @Override void call(String host, String action, Map<String, Object> command, Consumer<MemoryAgentResponse> callback) {
                if ("host-b".equals(host) && "migration-hold".equals(action)) {
                    callback.accept(null);
                } else {
                    super.call(host, action, command, callback);
                }
            }
        };
        migrate(repository, manager);
        assertEquals("Released", repository.hold.sourceHoldStatus);
        assertEquals("Unknown", repository.hold.targetHoldStatus);
        assertEquals("Unknown", repository.hold.status);
        // The same persisted intent is retried; its source release is already confirmed.
        List<String> retries = new ArrayList<>();
        migrate(repository, new FakeManager() {
            @Override void call(String host, String action, Map<String, Object> command, Consumer<MemoryAgentResponse> callback) {
                if ("migration-hold".equals(action)) {
                    retries.add(host);
                }
                super.call(host, action, command, callback);
            }
        });
        assertEquals(Collections.singletonList("host-b"), retries);
        assertEquals("Released", repository.hold.status);
    }

    @Test public void commandRequiresBothConfirmedHoldsAndMatchingPlacement() throws Exception {
        FakeRepository repository = heldMigration();
        repository.hold.swapDirect = true; repository.hold.swapDirectState = "{\"operationUuid\":\"op-1\"}";
        repository.hold.sourceHoldStatus = "Held"; repository.hold.targetHoldStatus = "Unknown";
        MemoryLifecycleHooks hooks = new MemoryLifecycleHooks(); inject(hooks, "repository", repository);
        try {
            hooks.directMigrationCommand("vm-1", "host-a", "host-b");
            fail("unknown target must reject");
        } catch (MemoryOperationException expected) {
            assertEquals("MEMORY_MIGRATION_HOLD_PENDING", expected.getCode());
        }
        repository.hold.targetHoldStatus = "Held";
        assertEquals("op-1", hooks.directMigrationCommand("vm-1", "host-a", "host-b").get("operationUuid"));
        try {
            hooks.directMigrationCommand("vm-1", "host-a", "another-host");
            fail("target changed");
        } catch (MemoryOperationException expected) {
            // the placement no longer matches the prepared holds
        }
        repository.hold.status = "Released";
        assertNull(hooks.directMigrationCommand("vm-1", "host-a", "host-b"));
    }

    @Test public void anOrdinaryMigrationChosenByTheSourceAgentKeepsBothHoldsForTheirRelease() throws Exception {
        FakeRepository repository = heldMigration();
        repository.hold.swapDirect = true; repository.hold.swapDirectState = "{}";
        repository.hold.sourceHoldStatus = "Held"; repository.hold.targetHoldStatus = "Held";
        MemoryLifecycleHooks hooks = new MemoryLifecycleHooks(); inject(hooks, "repository", repository);
        hooks.recordDirectMigrationResult("vm-1", Collections.singletonMap("operationUuid", "op-1"),
                Collections.singletonMap("fallback", "SWAP_DIRECT_GUEST_MEMORY_UNSUPPORTED"), true);
        assertTrue(repository.hold.swapDirectState.contains("SWAP_DIRECT_GUEST_MEMORY_UNSUPPORTED"));
        assertTrue("the destination hold and its writeback quota are still released after the migration",
                repository.hold.swapDirect);
        java.lang.reflect.Method issued = MemoryLifecycleHooks.class.getDeclaredMethod("directCommandIssued", MemoryMigrationVO.class);
        issued.setAccessible(true);
        repository.hold.swapDirectState = "{\"commandIssued\":true,\"sourceResult\":{\"fallback\":\"SWAP_DIRECT_GUEST_MEMORY_UNSUPPORTED\"}}";
        assertFalse("a migration the source Agent turned back follows the ordinary target rules",
                (Boolean) issued.invoke(null, repository.hold));
        repository.hold.swapDirectState = "{\"commandIssued\":true,\"sourceResult\":{\"managed\":true}}";
        assertTrue((Boolean) issued.invoke(null, repository.hold));
        assertEquals("Held", repository.hold.targetHoldStatus);
    }

    @Test public void shortcutHoldReleaseReportsDatabaseWriteFailure() throws Exception {
        FakeRepository repository = heldMigration();
        repository.hold.swapDirect = false; repository.hold.poolGeneration = null;
        repository.failedMerges = 1;
        MemoryLifecycleHooks hooks = new MemoryLifecycleHooks(); inject(hooks, "repository", repository);
        java.lang.reflect.Method release = MemoryLifecycleHooks.class.getDeclaredMethod(
                "hold", MemoryMigrationVO.class, String.class, Consumer.class);
        release.setAccessible(true);
        String[] result = {null};
        release.invoke(hooks, repository.hold, "release", (Consumer<Object>) value -> result[0] = String.valueOf(value));
        assertEquals("the no-RPC shortcut must report a failed write like the RPC branch", "UNCONFIRMED", result[0]);
        assertEquals(0, repository.failedMerges);
    }

    @Test public void failedCounterWriteDoesNotFailTheCompletedMigrationCallback() throws Exception {
        FakeRepository repository = heldMigration();
        repository.hold.swapDirect = true; repository.hold.swapDirectState = "{}";
        repository.failedMerges = 1;
        MemoryLifecycleHooks hooks = new MemoryLifecycleHooks(); inject(hooks, "repository", repository);
        hooks.recordDirectMigrationResult("vm-1", Collections.singletonMap("operationUuid", "op-1"),
                Collections.singletonMap("pages-received", 1025), false);
        assertEquals("Held", repository.hold.status);
        assertEquals(0, repository.failedMerges);
    }

    @Test public void holdResultMergePreservesAnUnknownOtherHostSide() throws Exception {
        FakeRepository repository = heldMigration();
        repository.hold.swapDirect = true;
        repository.hold.sourceHoldStatus = "Held";
        repository.hold.targetHoldStatus = "Unknown";
        repository.hold.status = "Unknown";

        MemoryMigrationVO stale = heldMigration().hold;
        stale.swapDirect = true;
        stale.sourceHoldStatus = "Held";
        stale.targetHoldStatus = "Held";
        stale.status = "Held";

        MemoryLifecycleHooks hooks = new MemoryLifecycleHooks(); inject(hooks, "repository", repository);
        Class<?> sideClass = Class.forName(MemoryLifecycleHooks.class.getName() + "$Side");
        Object source = Enum.valueOf((Class<Enum>) sideClass, "SOURCE");
        java.lang.reflect.Method result = MemoryLifecycleHooks.class.getDeclaredMethod(
                "recordHoldResult", MemoryMigrationVO.class, sideClass, String.class, String.class);
        result.setAccessible(true);
        result.invoke(hooks, stale, source, "Held", null);

        assertEquals("Held", repository.hold.sourceHoldStatus);
        assertEquals("Unknown", repository.hold.targetHoldStatus);
        assertEquals("Unknown", repository.hold.status);
        Object target = Enum.valueOf((Class<Enum>) sideClass, "TARGET");
        MemoryMigrationVO latest = heldMigration().hold;
        latest.swapDirect = true; latest.sourceHoldStatus = "Held"; latest.targetHoldStatus = "Held";
        latest.status = "Held"; latest.reason = "stale diagnostic";
        result.invoke(hooks, latest, target, "Held", null);
        assertEquals("Held", repository.hold.status);
        assertNull("a confirmed pair clears an old Unknown reason", repository.hold.reason);
    }

    @Test public void staleHoldCannotEraseCountersOrReacquireAReleasedSide() throws Exception {
        FakeRepository repository = heldMigration();
        repository.hold.swapDirect = true;
        repository.hold.sourceHoldStatus = "Released"; repository.hold.targetHoldStatus = "Unknown";
        repository.hold.status = "Unknown";
        repository.hold.swapDirectState = "{\"sourceResult\":{\"pages-sent\":1024}}";
        MemoryMigrationVO stale = heldMigration().hold;
        stale.swapDirect = true; stale.sourceHoldStatus = "Held"; stale.targetHoldStatus = "Held";
        stale.swapDirectState = "{\"operationUuid\":\"op-1\"}";
        MemoryLifecycleHooks hooks = new MemoryLifecycleHooks(); inject(hooks, "repository", repository);
        java.lang.reflect.Method record = MemoryLifecycleHooks.class.getDeclaredMethod("record", MemoryMigrationVO.class);
        record.setAccessible(true); record.invoke(hooks, stale);
        assertEquals("Released", repository.hold.sourceHoldStatus);
        assertEquals("Unknown", repository.hold.status);
        assertTrue(repository.hold.swapDirectState.contains("pages-sent"));
    }

    @Test public void rejectedOrdinaryMigrationStillCompletesWhenDiagnosticRecordFails() throws Exception {
        FakeRepository repository = heldMigration();
        repository.hold.sourceHoldStatus = "Held";
        repository.failedMerges = 1;
        MemoryLifecycleHooks hooks = new MemoryLifecycleHooks(); inject(hooks, "repository", repository);
        inject(hooks, "rcf", Proxy.newProxyInstance(org.zstack.resourceconfig.ResourceConfigFacade.class.getClassLoader(),
                new Class<?>[]{org.zstack.resourceconfig.ResourceConfigFacade.class},
                (proxy, method, args) -> false));
        boolean[] completed = {false};
        MigrateVmCmd command = migrationCommand(true);
        ownHold(hooks);
        hooks.prepareMigrationCommand(command, "host-a", "host-b", new org.zstack.header.core.Completion(null) {
            @Override public void success() { completed[0] = true; }
            @Override public void fail(org.zstack.header.errorcode.ErrorCode error) { org.junit.Assert.fail(error.getDetails()); }
        });
        assertTrue("a diagnostic persistence failure cannot hold up ordinary migration", completed[0]);
        assertEquals(0, repository.failedMerges);
    }

    @Test public void deletedSourceIsNotRevokedAfterTargetOnlyRecovery() throws Exception {
        FakeRepository repository = heldMigration();
        issuedDirect(repository.hold); repository.hold.status = "Unknown";
        repository.hold.sourceHoldStatus = "Held"; repository.hold.targetHoldStatus = "Held";
        repository.hold.targetInstanceGeneration = "instance-target";
        repository.hold.targetPoolGeneration = "pool-target";
        repository.deletedHosts.add("host-a"); repository.vmHost = "host-b";
        PlacementManager manager = new PlacementManager(); manager.instances.put("host-b", "instance-target");
        MemoryLifecycleHooks hooks = new MemoryLifecycleHooks();
        inject(hooks, "repository", repository); inject(hooks, "manager", manager);
        String[] failure = {null};
        assertTrue(failure[0], reconcile(hooks, failure));
        assertFalse("the deleted source cannot be revoked", manager.calls.contains("host-a:revoke"));
        assertTrue(manager.calls.contains("host-b:bind"));
        assertTrue(manager.calls.contains("host-b:release"));
        assertEquals("Released", repository.hold.status);
    }

    @Test public void directRecoveryStillBindsTargetWhenItsCachedZramPoolIsAbsent() throws Exception {
        FakeRepository repository = heldMigration();
        issuedDirect(repository.hold); repository.hold.status = "Unknown";
        repository.hold.sourceHoldStatus = "Held"; repository.hold.targetHoldStatus = "Held";
        repository.hold.poolGeneration = "pool-source"; repository.hold.targetPoolGeneration = "pool-target";
        repository.hold.targetInstanceGeneration = "instance-target";
        repository.hostsWithoutPool.add("host-b"); repository.vmHost = "host-b";
        PlacementManager manager = new PlacementManager(); manager.instances.put("host-b", "instance-target");
        MemoryLifecycleHooks hooks = new MemoryLifecycleHooks();
        inject(hooks, "repository", repository); inject(hooks, "manager", manager);
        String[] failure = {null};
        assertTrue(failure[0], reconcile(hooks, failure));
        assertTrue("the direct target binding is required even when its cached ZRAM pool is absent",
                manager.calls.contains("host-b:bind"));
    }

    @Test public void directRecoveryKeepsHoldWhenFreshTargetConfirmsNoZram() throws Exception {
        FakeRepository repository = heldMigration();
        issuedDirect(repository.hold);
        repository.hold.sourceHoldStatus = "Held"; repository.hold.targetHoldStatus = "Held";
        repository.hold.poolGeneration = "pool-source"; repository.hold.targetPoolGeneration = "pool-target";
        repository.hold.targetInstanceGeneration = "instance-target";
        repository.hostsWithoutPool.add("host-b"); repository.vmHost = "host-b";
        PlacementManager manager = new PlacementManager() {
            @Override void call(String host, String action, Map<String, Object> command,
                                Consumer<MemoryAgentResponse> callback) {
                if ("state".equals(action) && "host-b".equals(host)) {
                    stateCalls.add(host);
                    MemoryAgentResponse answer = response(host, instances.get(host));
                    Map<String, Object> capabilities = new HashMap<>();
                    capabilities.put("zram", false); capabilities.put("zramReasonCode", "UNSUPPORTED_OS_RELEASE");
                    answer.state.put("capabilities", capabilities);
                    callback.accept(answer);
                    return;
                }
                super.call(host, action, command, callback);
            }
        };
        manager.instances.put("host-b", "instance-target");
        MemoryLifecycleHooks hooks = new MemoryLifecycleHooks();
        inject(hooks, "repository", repository); inject(hooks, "manager", manager);
        String[] failure = {null};
        assertFalse(reconcile(hooks, failure));
        assertNotNull("an unsafe direct target must complete recovery with an error", failure[0]);
        assertTrue(failure[0], failure[0].contains("Target VM binding"));
        assertFalse("a confirmed no-ZRAM target must not receive an invalid bind", manager.calls.contains("host-b:bind"));
        assertFalse("the source hold is kept until the target binding is safe", manager.calls.contains("host-a:release"));
        assertEquals("Held", repository.hold.sourceHoldStatus);
        assertEquals("Held", repository.hold.targetHoldStatus);
    }

    @Test public void directPreparationGrantsQuotaAfterBothPreflightsAndWaitsForItsResult() throws Exception {
        // A complete scan is used as counted, and so is a pool without a writeback disk;
        // a partial scan is replaced by all swapped-out pages.
        String[][] estimates = {{"native_get_pagemap", "625004"}, {"native_get_pagemap_partial", "1048576"},
                {"no_backing_device", "0"}};
        for (int round = 0; round < 6; round++) {
            boolean acceptBudget = round < 3;
            String[] estimate = estimates[round % 3];
            FakeRepository repository = heldMigration();
            repository.hold.swapDirect = true;
            repository.hold.sourceHoldStatus = "Held";
            List<String> steps = new ArrayList<>();
            FakeManager manager = new FakeManager() {
                @Override void call(String host, String action, Map<String, Object> command, Consumer<MemoryAgentResponse> callback) {
                    MemoryAgentResponse answer = response(host, null);
                    if ("state".equals(action)) {
                        answer.state.put("poolGeneration", "pool-target");
                        if (Boolean.TRUE.equals(command.get("swapDirectPreflight"))) {
                            steps.add("preflight-" + host);
                            Map<String, Object> info = new HashMap<>();
                            info.put("supported", true); info.put("protocol", 1); info.put("hostUuid", host);
                            info.put("poolGeneration", command.get("poolGeneration")); info.put("compressor", "lzo-rle");
                            info.put("memoryBytes", "8589934592"); info.put("coldBytes", "4294967296");
                            if ("host-a".equals(host)) {
                                info.put("backingPages", "no_backing_device".equals(estimate[0]) ? "0" : "625004");
                                info.put("backingEstimate", estimate[0]);
                            } else {
                                // the destination check is told how many written-back pages are coming
                                assertEquals(estimate[1], command.get("swapDirectWritebackPages"));
                            }
                            answer.state.put("swapDirect", info);
                        }
                    } else if ("migration-hold".equals(action)) {
                        assertEquals("host-b", host);
                        if (command.containsKey("writebackPages")) {
                            steps.add("quota");
                            assertNotNull(repository.hold.swapDirectState);
                            assertEquals(estimate[1], command.get("writebackPages"));
                            if (!acceptBudget) {
                                callback.accept(null);
                                return;
                            }
                        } else {
                            steps.add("hold");
                        }
                    }
                    callback.accept(answer);
                }
            };
            MemoryLifecycleHooks hooks = new MemoryLifecycleHooks();
            inject(hooks, "repository", repository); inject(hooks, "manager", manager);
            boolean[] result = new boolean[2];
            org.zstack.header.core.Completion completion = new org.zstack.header.core.Completion(null) {
                @Override public void success() { result[0] = true; }
                @Override public void fail(org.zstack.header.errorcode.ErrorCode error) { result[1] = true; }
            };
            java.lang.reflect.Method prepare = MemoryLifecycleHooks.class.getDeclaredMethod("prepareDirectTarget",
                    MemoryMigrationVO.class, org.zstack.header.core.Completion.class);
            prepare.setAccessible(true); prepare.invoke(hooks, repository.hold, completion);
            assertEquals(Arrays.asList("hold", "preflight-host-a", "preflight-host-b", "quota"), steps);
            assertEquals(acceptBudget, result[0]); assertEquals(!acceptBudget, result[1]);
            assertEquals(acceptBudget ? "Held" : "Unknown", repository.hold.targetHoldStatus);
        }
    }

    /** A ZRAM pool whose service is running and reclaiming. */
    private static Map<String, Object> reclaimingZram(String pool) {
        Map<String, Object> zram = new HashMap<>();
        zram.put("poolGeneration", pool); zram.put("serviceState", "active"); zram.put("efficiencyEnabled", true);
        return zram;
    }

    private static String directHostObservation(String boot, String pool, boolean supported) {
        Map<String, Object> proof = new HashMap<>();
        proof.put("bootId", boot); proof.put("poolGeneration", pool); proof.put("supported", supported);
        proof.put("reasonCode", "SWAP_DIRECT_LIBVIRT_CAPABILITY_UNCONFIRMED");
        Map<String, Object> raw = new HashMap<>();
        raw.put("bootId", "boot"); raw.put("zram", reclaimingZram("pool-1"));
        raw.put("capabilities", Collections.singletonMap("swapDirect", proof));
        return new com.google.gson.Gson().toJson(raw);
    }

    /** Marks heldMigration's hold as the one this migration's preflight confirmed. */
    @SuppressWarnings("unchecked")
    private static void ownHold(MemoryLifecycleHooks hooks) throws Exception {
        java.lang.reflect.Field field = MemoryLifecycleHooks.class.getDeclaredField("confirmedHolds");
        field.setAccessible(true);
        ((Map<String, String>) field.get(hooks)).put("vm-1", "op-1");
    }

    @Test public void aPriorHoldThisMigrationDidNotConfirmIsNotTakenForADirectMigration() throws Exception {
        FakeRepository repository = heldMigration(); repository.hold.sourceHoldStatus = "Held";
        repository.hold.reason = "prior";
        for (String host : Arrays.asList("host-a", "host-b")) {
            repository.hostObservations.put(host, directHostObservation("boot", "pool-1", true));
        }
        MemoryLifecycleHooks hooks = new MemoryLifecycleHooks(); inject(hooks, "repository", repository);
        inject(hooks, "manager", new FakeManager() {
            @Override void call(String host, String action, Map<String, Object> command, Consumer<MemoryAgentResponse> callback) {
                fail("a hold of an earlier migration must not be prepared for this one: " + action);
            }
        });
        inject(hooks, "rcf", Proxy.newProxyInstance(org.zstack.resourceconfig.ResourceConfigFacade.class.getClassLoader(),
                new Class<?>[]{org.zstack.resourceconfig.ResourceConfigFacade.class}, (proxy, method, args) -> true));
        MigrateVmCmd cmd = migrationCommand(true); boolean[] result = new boolean[2];
        hooks.prepareMigrationCommand(cmd, "host-a", "host-b", new org.zstack.header.core.Completion(null) {
            @Override public void success() { result[0] = true; }
            @Override public void fail(org.zstack.header.errorcode.ErrorCode error) { result[1] = true; }
        });
        assertArrayEquals(new boolean[]{true, false}, result);
        assertNull(cmd.getSwapDirect());
        assertFalse(repository.hold.swapDirect);
        assertEquals("the earlier hold is left as it was", "prior", repository.hold.reason);
    }

    /** Chooses the method on a management node that did not confirm the hold itself; returns the method and reason. */
    private static List<Object> selectOnAnotherNode(FakeRepository repository, List<String> steps) throws Exception {
        List<Object> progress = new ArrayList<>();
        MemoryLifecycleHooks hooks = new MemoryLifecycleHooks() {
            @Override void taskProgress(String fmt, Object... args) { progress.addAll(Arrays.asList(args)); }
        };
        inject(hooks, "repository", repository); inject(hooks, "manager", swapManager(steps, new ArrayList<>()));
        inject(hooks, "rcf", Proxy.newProxyInstance(org.zstack.resourceconfig.ResourceConfigFacade.class.getClassLoader(),
                new Class<?>[]{org.zstack.resourceconfig.ResourceConfigFacade.class}, (proxy, method, args) -> true));
        boolean[] result = new boolean[2];
        hooks.prepareMigrationCommand(migrationCommand(true), "host-a", "host-b", new org.zstack.header.core.Completion(null) {
            @Override public void success() { result[0] = true; }
            @Override public void fail(org.zstack.header.errorcode.ErrorCode error) { result[1] = true; }
        });
        assertArrayEquals(new boolean[]{true, false}, result);
        return progress;
    }

    /**
     * ZSTAC-94932: the hold is confirmed on the management node that runs the VM's preflight and the method is
     * chosen on the node of the source Host. Both run in the migration's API, which names the hold's operation.
     */
    @Test public void aHoldConfirmedOnAnotherManagementNodeIsRecognizedByTheMigrationsApi() throws Exception {
        try {
            org.apache.logging.log4j.ThreadContext.put(org.zstack.header.Constants.THREAD_CONTEXT_API, "api-1");
            FakeRepository repository = new FakeRepository();
            repository.sourceState = swapObservation("swap-host-a", true);
            List<String> steps = new ArrayList<>();
            FakeManager swap = swapManager(steps, new ArrayList<>());
            MemoryLifecycleHooks preflight = new MemoryLifecycleHooks();
            inject(preflight, "repository", repository); inject(preflight, "manager", new FakeManager() {
                @Override void call(String host, String action, Map<String, Object> command, Consumer<MemoryAgentResponse> callback) {
                    swap.call(host, action, command, answer -> {
                        if ("state".equals(action)) {
                            answer.state.put("vms", Collections.singletonMap("vm-1",
                                    Collections.singletonMap("instanceGeneration", "instance-source")));
                        }
                        callback.accept(answer);
                    });
                }
            });
            VmInstanceInventory vm = new VmInstanceInventory(); vm.setUuid("vm-1"); vm.setHostUuid("host-a");
            AtomicInteger successes = new AtomicInteger();
            preflight.preMigrateVm(vm, "host-b", new org.zstack.header.core.Completion(new org.zstack.header.core.AsyncBackup() {}) {
                @Override public void success() { successes.incrementAndGet(); }
                @Override public void fail(org.zstack.header.errorcode.ErrorCode errorCode) { org.junit.Assert.fail(errorCode.getDetails()); }
            });
            assertEquals(1, successes.get());
            assertEquals("Held", repository.hold.status);
            // Derived first half, random second half: an earlier reservation of a retry never has this id.
            assertTrue(repository.hold.operationUuid.startsWith(MemoryLifecycleHooks.migrationOperation("vm-1")));
            assertEquals(32, repository.hold.operationUuid.length());

            repository.hostObservations.put("host-a", swapObservation("swap-host-a", true));
            repository.hostObservations.put("host-b", sourceReadObservation(true, true, null, 2, "zram"));
            steps.clear();
            assertEquals(Arrays.asList(MemoryLifecycleHooks.METHOD_SOURCE_READ, "SWAP_DIRECT_BACKEND_MISMATCH"),
                    selectOnAnotherNode(repository, steps));
            assertEquals(Collections.singletonList("preflight-host-a-source"), steps);
        } finally {
            org.apache.logging.log4j.ThreadContext.remove(org.zstack.header.Constants.THREAD_CONTEXT_API);
        }
    }

    /** A Held hold of another API, or of an earlier hold with a random operation, is never taken over. */
    @Test public void aHoldOfAnotherOperationIsNotTakenOverOnAnotherManagementNode() throws Exception {
        try {
            org.apache.logging.log4j.ThreadContext.put(org.zstack.header.Constants.THREAD_CONTEXT_API, "api-earlier");
            String earlier = MemoryLifecycleHooks.migrationOperation("vm-1") + "0123456789abcdef";
            org.apache.logging.log4j.ThreadContext.put(org.zstack.header.Constants.THREAD_CONTEXT_API, "api-1");
            for (String operation : Arrays.asList(earlier, "op-1")) {
                FakeRepository repository = heldMigration(); repository.hold.sourceHoldStatus = "Held";
                repository.hold.operationUuid = operation; repository.hold.poolGeneration = "swap-host-a";
                repository.hostObservations.put("host-a", swapObservation("swap-host-a", true));
                repository.hostObservations.put("host-b", sourceReadObservation(true, true, null, 2, "zram"));
                List<String> steps = new ArrayList<>();
                assertEquals(operation, Arrays.asList(MemoryLifecycleHooks.METHOD_ORDINARY, "SOURCE_MIGRATION_HOLD_UNCONFIRMED"),
                        selectOnAnotherNode(repository, steps));
                assertTrue(operation, steps.isEmpty());
                assertEquals(operation, repository.hold.operationUuid); assertNull(repository.hold.swapDirectState);
            }
        } finally {
            org.apache.logging.log4j.ThreadContext.remove(org.zstack.header.Constants.THREAD_CONTEXT_API);
        }
    }

    /** One API, a Host maintenance for example, migrates several VMs: each has its own hold operation. */
    @Test public void theVmsOfOneApiHoldWithTheirOwnOperations() {
        assertNull(MemoryLifecycleHooks.migrationOperation("vm-1"));
        try {
            org.apache.logging.log4j.ThreadContext.put(org.zstack.header.Constants.THREAD_CONTEXT_TASK, "task-1");
            String byTask = MemoryLifecycleHooks.migrationOperation("vm-1");
            org.apache.logging.log4j.ThreadContext.put(org.zstack.header.Constants.THREAD_CONTEXT_API, "api-1");
            String one = MemoryLifecycleHooks.migrationOperation("vm-1");
            assertNotNull(byTask); assertNotEquals(byTask, one);
            assertEquals(16, one.length());
            assertEquals(one, MemoryLifecycleHooks.migrationOperation("vm-1"));
            assertNotEquals(one, MemoryLifecycleHooks.migrationOperation("vm-2"));
        } finally {
            org.apache.logging.log4j.ThreadContext.remove(org.zstack.header.Constants.THREAD_CONTEXT_API);
            org.apache.logging.log4j.ThreadContext.remove(org.zstack.header.Constants.THREAD_CONTEXT_TASK);
        }
    }

    @Test public void aBindingRequestThatCannotBeSentReleasesTheVmForTheNextObservation() throws Exception {
        MemoryLifecycleHooks hooks = new MemoryLifecycleHooks();
        int[] sent = {0};
        inject(hooks, "manager", new FakeManager() {
            @Override void reconcileVmConfiguration(String vm, Consumer<MemoryAgentResponse> callback) {
                sent[0]++;
                throw new IllegalStateException("no route to the VM owner");
            }
        });
        inject(hooks, "repository", new FakeRepository() {
            @Override public MemoryStateVO state(String host) {
                MemoryStateVO state = new MemoryStateVO();
                state.setStatus("Succeeded"); state.setDesiredRevision(1L); state.setAppliedRevision(1L);
                return state;
            }
        });
        MemoryAgentResponse response = new MemoryAgentResponse();
        Map<String, Object> state = new HashMap<>(); state.put("inventoryComplete", true);
        state.put("vms", Collections.singletonMap("vm-1", Collections.singletonMap("instanceGeneration", "new-instance")));
        response.state = state;
        hooks.reconcileObservedBindings("host-a", response);
        hooks.reconcileObservedBindings("host-a", response);
        assertEquals("a failed send leaves no claim behind", 2, sent[0]);
    }

    private static MigrateVmCmd migrationCommand(boolean xbzrle) {
        MigrateVmCmd cmd = new MigrateVmCmd(); cmd.setVmUuid("vm-1"); cmd.setXbzrle(xbzrle); return cmd;
    }

    private static boolean[] selectMigration(MemoryLifecycleHooks hooks, MigrateVmCmd cmd) throws Exception {
        return selectMigration(hooks, cmd, Collections.emptySet());
    }

    /** Hosts in {@code directOff} have cold-page direct migration turned off, through their cluster or themselves. */
    private static boolean[] selectMigration(MemoryLifecycleHooks hooks, MigrateVmCmd cmd, Set<String> directOff) throws Exception {
        inject(hooks, "rcf", Proxy.newProxyInstance(org.zstack.resourceconfig.ResourceConfigFacade.class.getClassLoader(),
                new Class<?>[]{org.zstack.resourceconfig.ResourceConfigFacade.class}, (proxy, method, args) -> {
                    assertEquals("getResourceConfigValue", method.getName());
                    assertSame(MemoryStandardGlobalConfig.SWAP_DIRECT_ENABLED, args[0]);
                    return !directOff.contains((String) args[1]);
                }));
        boolean[] result = new boolean[2];
        ownHold(hooks);
        hooks.prepareMigrationCommand(cmd, "host-a", "host-b", new org.zstack.header.core.Completion(null) {
            @Override public void success() { result[0] = true; }
            @Override public void fail(org.zstack.header.errorcode.ErrorCode error) { result[1] = true; }
        });
        return result;
    }

    @Test public void unprovenOrStaleHostCacheAddsNoRpcOrHoldAndPreservesOrdinaryXbzrle() throws Exception {
        List<String> observations = Arrays.asList("{}", "not-json", directHostObservation("boot", "pool-1", false),
                directHostObservation("old-boot", "pool-1", true), directHostObservation("boot", "old-pool", true));
        for (String rejectedHost : Arrays.asList("host-a", "host-b")) {
            for (String observation : observations) {
                for (boolean xbzrle : new boolean[]{false, true}) {
                    FakeRepository repository = heldMigration(); repository.hold.sourceHoldStatus = "Held";
                    repository.hostObservations.put("host-a", directHostObservation("boot", "pool-1", true));
                    repository.hostObservations.put("host-b", directHostObservation("boot", "pool-1", true));
                    repository.hostObservations.put(rejectedHost, observation);
                    MemoryLifecycleHooks hooks = new MemoryLifecycleHooks(); inject(hooks, "repository", repository);
                    inject(hooks, "manager", new FakeManager() {
                        @Override void call(String host, String action, Map<String, Object> command, Consumer<MemoryAgentResponse> callback) {
                            fail("cache rejection must not issue an Agent RPC: " + action);
                        }
                    });
                    MigrateVmCmd cmd = migrationCommand(xbzrle);
                    assertArrayEquals(new boolean[]{true, false}, selectMigration(hooks, cmd));
                    assertNull(cmd.getSwapDirect()); assertEquals(xbzrle, cmd.isXbzrle());
                    assertFalse(repository.hold.swapDirect); assertEquals("Held", repository.hold.sourceHoldStatus);
                    assertNull(repository.hold.targetPoolGeneration); assertNull(repository.hold.targetHoldStatus);
                    assertTrue(repository.hold.reason, repository.hold.reason.startsWith("host-a".equals(rejectedHost) ? "SOURCE " : "TARGET "));
                }
            }
        }
    }

    @Test public void unreadableOptionalCapabilityCacheUsesOrdinaryMigration() throws Exception {
        FakeRepository repository = new FakeRepository() {
            @Override public MemoryStateVO state(String host) {
                if ("host-b".equals(host)) {
                    throw new IllegalStateException("optional Host observation unavailable");
                }
                return super.state(host);
            }
        };
        repository.hold = heldMigration().hold;
        repository.hold.sourceHoldStatus = "Held";
        repository.hostObservations.put("host-a", directHostObservation("boot", "pool-1", true));
        MemoryLifecycleHooks hooks = new MemoryLifecycleHooks();
        inject(hooks, "repository", repository);
        inject(hooks, "manager", new FakeManager() {
            @Override void call(String host, String action, Map<String, Object> command,
                                Consumer<MemoryAgentResponse> callback) {
                fail("optional capability read failure must not block the ordinary migration: " + action);
            }
        });
        MigrateVmCmd cmd = migrationCommand(true);
        assertArrayEquals(new boolean[]{true, false}, selectMigration(hooks, cmd));
        assertNull(cmd.getSwapDirect()); assertTrue(cmd.isXbzrle());
        assertFalse(repository.hold.swapDirect);
        assertTrue(repository.hold.reason, repository.hold.reason.contains("TARGET HOST_CAPABILITY_UNAVAILABLE"));
    }

    @Test public void directMigrationTurnedOffOnEitherHostMigratesTheOrdinaryWayWithoutAgentCalls() throws Exception {
        for (String off : Arrays.asList("host-a", "host-b")) {
            FakeRepository repository = heldMigration(); repository.hold.sourceHoldStatus = "Held";
            for (String host : Arrays.asList("host-a", "host-b")) {
                repository.hostObservations.put(host, directHostObservation("boot", "pool-1", true));
            }
            MemoryLifecycleHooks hooks = new MemoryLifecycleHooks(); inject(hooks, "repository", repository);
            inject(hooks, "manager", new FakeManager() {
                @Override void call(String host, String action, Map<String, Object> command, Consumer<MemoryAgentResponse> callback) {
                    fail("a migration with direct migration turned off must not issue an Agent RPC: " + action);
                }
            });
            MigrateVmCmd cmd = migrationCommand(true);
            assertArrayEquals(new boolean[]{true, false}, selectMigration(hooks, cmd, Collections.singleton(off)));
            assertNull(cmd.getSwapDirect()); assertTrue(cmd.isXbzrle());
            assertFalse(repository.hold.swapDirect); assertEquals("Held", repository.hold.sourceHoldStatus);
            assertNull(repository.hold.targetHoldStatus);
            // The record names the Host whose setting turned it off.
            assertEquals(("host-a".equals(off) ? "SOURCE" : "TARGET") + " SWAP_DIRECT_DISABLED", repository.hold.reason);
        }
    }

    @Test public void cachedSupportStillRejectsNonSharedOrDestinationDrivenCommandsBeforeExtraHolds() throws Exception {
        for (int mode = 0; mode < 4; mode++) {
            FakeRepository repository = heldMigration(); repository.hold.sourceHoldStatus = "Held";
            for (String host : Arrays.asList("host-a", "host-b")) {
                repository.hostObservations.put(host, directHostObservation("boot", "pool-1", true));
            }
            MemoryLifecycleHooks hooks = new MemoryLifecycleHooks(); inject(hooks, "repository", repository);
            inject(hooks, "manager", new FakeManager() {
                @Override void call(String host, String action, Map<String, Object> command, Consumer<MemoryAgentResponse> callback) {
                    fail("incompatible command must not acquire extra holds");
                }
            });
            MigrateVmCmd cmd = migrationCommand(true);
            if (mode == 0) {
                cmd.setMigrateFromDestination(true);
            } else if (mode == 1) {
                cmd.setDisks(Collections.singletonMap("disk", null));
            } else if (mode == 2) {
                cmd.setStorageMigrationPolicy("FullCopy");
            } else {
                cmd.setStorageMigrationPolicy("IncCopy");
            }
            assertArrayEquals(new boolean[]{true, false}, selectMigration(hooks, cmd));
            assertNull(cmd.getSwapDirect()); assertTrue(cmd.isXbzrle());
            assertEquals("SOURCE_DRIVEN_SHARED_STORAGE_PRECOPY_REQUIRED", repository.hold.reason);
            // ZSTAC-94942: a Host with direct migration turned off is named first (PRD item 1).
            for (String off : Arrays.asList("host-a", "host-b")) {
                repository.hold.reason = null;
                assertArrayEquals(new boolean[]{true, false}, selectMigration(hooks, cmd, Collections.singleton(off)));
                assertEquals(("host-a".equals(off) ? "SOURCE" : "TARGET") + " SWAP_DIRECT_DISABLED", repository.hold.reason);
            }
        }
    }

    @Test public void optionalDirectConfigurationFailureKeepsOrdinaryMigrationAvailable() throws Exception {
        FakeRepository repository = heldMigration(); repository.hold.sourceHoldStatus = "Held";
        for (String host : Arrays.asList("host-a", "host-b")) {
            repository.hostObservations.put(host, directHostObservation("boot", "pool-1", true));
        }
        MemoryLifecycleHooks hooks = new MemoryLifecycleHooks(); inject(hooks, "repository", repository);
        int[] configReads = {0};
        inject(hooks, "rcf", Proxy.newProxyInstance(org.zstack.resourceconfig.ResourceConfigFacade.class.getClassLoader(),
                new Class<?>[]{org.zstack.resourceconfig.ResourceConfigFacade.class}, (proxy, method, args) -> {
                    configReads[0]++;
                    throw new IllegalStateException("resource config store unavailable");
                }));
        MigrateVmCmd ordinary = migrationCommand(true); boolean[] result = new boolean[2];
        ownHold(hooks);
        hooks.prepareMigrationCommand(ordinary, "host-a", "host-b", new org.zstack.header.core.Completion(null) {
            @Override public void success() { result[0] = true; }
            @Override public void fail(org.zstack.header.errorcode.ErrorCode error) { result[1] = true; }
        });
        assertEquals(1, configReads[0]); assertArrayEquals(new boolean[]{true, false}, result);
        assertNull(ordinary.getSwapDirect()); assertTrue(ordinary.isXbzrle());
        assertEquals("Held", repository.hold.sourceHoldStatus);
        assertEquals("SWAP_DIRECT_CONFIGURATION_UNAVAILABLE", repository.hold.reason);
    }

    /** The emergency switch is read first even for a migration that cannot go direct; a failed read still fails open. */
    @Test public void unsupportedMigrationShapeStillMigratesWhenOptionalDirectConfigurationCannotBeRead() throws Exception {
        FakeRepository repository = heldMigration(); repository.hold.sourceHoldStatus = "Held";
        MemoryLifecycleHooks hooks = new MemoryLifecycleHooks(); inject(hooks, "repository", repository);
        int[] configReads = {0};
        inject(hooks, "rcf", Proxy.newProxyInstance(org.zstack.resourceconfig.ResourceConfigFacade.class.getClassLoader(),
                new Class<?>[]{org.zstack.resourceconfig.ResourceConfigFacade.class}, (proxy, method, args) -> {
                    configReads[0]++;
                    throw new IllegalStateException("optional config unavailable");
                }));
        MigrateVmCmd command = migrationCommand(true); command.setMigrateFromDestination(true); boolean[] result = new boolean[2];
        ownHold(hooks);
        hooks.prepareMigrationCommand(command, "host-a", "host-b", new org.zstack.header.core.Completion(null) {
            @Override public void success() { result[0] = true; }
            @Override public void fail(org.zstack.header.errorcode.ErrorCode error) { result[1] = true; }
        });
        assertEquals(1, configReads[0]); assertArrayEquals(new boolean[]{true, false}, result);
        assertNull(command.getSwapDirect());
        assertEquals("SWAP_DIRECT_CONFIGURATION_UNAVAILABLE", repository.hold.reason);
    }

    /** Every failed preparation migrates the ordinary way and keeps the source hold; only a confirmed pair goes direct. */
    @Test public void automaticDirectSelectionAndPreflightFallbackKeepTheOrdinarySourceHold() throws Exception {
        for (String failure : Arrays.asList("none", "source-protocol", "target-protocol", "compressor", "target-identity",
                "budget", "cleanup", "source-released", "direct-command-read")) {
            FakeRepository repository = heldMigration(); repository.hold.sourceHoldStatus = "Held";
            for (String host : Arrays.asList("host-a", "host-b")) {
                repository.hostObservations.put(host, directHostObservation("boot", "pool-1", true));
            }
            List<String> steps = new ArrayList<>();
            MemoryLifecycleHooks hooks = new MemoryLifecycleHooks();
            inject(hooks, "repository", repository);
            inject(hooks, "manager", new FakeManager() {
                @Override void call(String host, String action, Map<String, Object> command, Consumer<MemoryAgentResponse> callback) {
                    MemoryAgentResponse answer = response(host, null);
                    if ("state".equals(action)) {
                        answer.state.put("poolGeneration", "pool-target");
                        if ("target-identity".equals(failure)) {
                            answer.state.put("inventoryComplete", false);
                        }
                        if (Boolean.TRUE.equals(command.get("swapDirectPreflight"))) {
                            steps.add("preflight-" + host);
                            Map<String, Object> info = new HashMap<>();
                            boolean supported = !("source-protocol".equals(failure) && "host-a".equals(host)
                                    || ("target-protocol".equals(failure) || "cleanup".equals(failure)
                                    || "source-released".equals(failure)) && "host-b".equals(host));
                            info.put("supported", supported); info.put("reasonCode", "RUNNING_PROTOCOL_UNCONFIRMED");
                            info.put("protocol", 1); info.put("hostUuid", host); info.put("poolGeneration", command.get("poolGeneration"));
                            info.put("compressor", "compressor".equals(failure) && "host-b".equals(host) ? "zstd" : "lzo-rle");
                            info.put("memoryBytes", "8589934592"); info.put("coldBytes", "4096"); info.put("backingPages", "1");
                            answer.state.put("swapDirect", info);
                        }
                    } else if ("migration-hold".equals(action)) {
                        assertEquals("ordinary source hold must stay untouched", "host-b", host);
                        if ("source-released".equals(failure) && "release".equals(command.get("holdAction"))) {
                            // Only the stored row changes: the callback still holds its earlier snapshot with Held.
                            MemoryMigrationVO stored = storedCopy(repository.hold);
                            stored.sourceHoldStatus = "Released";
                            repository.hold = stored;
                        }
                        steps.add(command.containsKey("writebackPages") ? "budget" : (String) command.get("holdAction"));
                        if ("direct-command-read".equals(failure) && command.containsKey("writebackPages")) {
                            // The budget result is recorded; the read of the prepared command then fails once.
                            repository.findsBeforeFailure = 1;
                        }
                        if ("budget".equals(failure) && command.containsKey("writebackPages")
                                || "cleanup".equals(failure) && "release".equals(command.get("holdAction"))) {
                            callback.accept(null);
                            return;
                        }
                    } else {
                        fail("unexpected action " + action);
                    }
                    callback.accept(answer);
                }
            });
            MigrateVmCmd cmd = migrationCommand(true);
            boolean[] result = selectMigration(hooks, cmd);
            assertArrayEquals(failure, new boolean[]{true, false}, result);
            assertEquals("source-released".equals(failure) ? "Released" : "Held", repository.hold.sourceHoldStatus);
            if ("none".equals(failure)) {
                assertNotNull(cmd.getSwapDirect()); assertFalse(cmd.isXbzrle());
                assertEquals(Arrays.asList("acquire", "preflight-host-a", "preflight-host-b", "budget"), steps);
                assertEquals("Held", repository.hold.targetHoldStatus); assertTrue(repository.hold.swapDirect);
                continue;
            }
            assertNull(failure, cmd.getSwapDirect()); assertTrue(cmd.isXbzrle());
            if ("cleanup".equals(failure) || "source-released".equals(failure)) {
                // The direct row stays for the reconcile to release; the migration still goes on the ordinary way.
                assertTrue(repository.hold.swapDirect);
                assertEquals("cleanup".equals(failure) ? "Unknown" : "Released", repository.hold.targetHoldStatus);
            } else {
                assertFalse(failure, repository.hold.swapDirect); assertEquals("Held", repository.hold.status);
                assertEquals("Released", repository.hold.targetHoldStatus); assertNull(repository.hold.swapDirectState);
                assertNotNull(repository.hold.reason);
                if (failure.endsWith("protocol")) {
                    assertTrue(repository.hold.reason.contains("RUNNING_PROTOCOL_UNCONFIRMED"));
                }
                if (!"target-identity".equals(failure)) {
                    assertEquals("release", steps.get(steps.size() - 1));
                }
            }
        }
    }

    /** A disk-swap backend Host: the ZRAM service is stopped, the swap disk names the backend. */
    private static Map<String, Object> swapReclaim(String generation) {
        Map<String, Object> reclaim = new HashMap<>();
        reclaim.put("backend", "swap"); reclaim.put("generation", generation);
        return reclaim;
    }

    private static String swapObservation(String generation, boolean targetInstall) {
        Map<String, Object> proof = new HashMap<>();
        proof.put("bootId", "boot"); proof.put("poolGeneration", null);
        proof.put("backend", "swap"); proof.put("backendGeneration", generation);
        proof.put("supported", targetInstall); proof.put("sourceRead", true); proof.put("targetInstall", targetInstall);
        if (!targetInstall) {
            proof.put("targetReasonCode", "SWAP_DIRECT_KERNEL_ABI_UNSUPPORTED");
        }
        proof.put("protocol", 2);
        Map<String, Object> raw = new HashMap<>();
        raw.put("bootId", "boot"); raw.put("zram", Collections.singletonMap("poolGeneration", "none"));
        raw.put("reclaim", swapReclaim(generation));
        raw.put("capabilities", Collections.singletonMap("swapDirect", proof));
        return new com.google.gson.Gson().toJson(raw);
    }

    /** Disk-swap Hosts answering the preflights: the swap disk's generation stands for the pool. */
    private static FakeManager swapManager(List<String> steps, List<Map<String, Object>> holds) {
        return new FakeManager() {
            @Override void call(String host, String action, Map<String, Object> command, Consumer<MemoryAgentResponse> callback) {
                MemoryAgentResponse answer = response(host, null);
                answer.operationUuid = String.valueOf(command.get("operationUuid"));
                if ("state".equals(action)) {
                    answer.state.put("zram", Collections.singletonMap("poolGeneration", "none"));
                    answer.state.put("reclaim", swapReclaim("swap-" + host));
                    if (Boolean.TRUE.equals(command.get("swapDirectPreflight"))) {
                        steps.add("preflight-" + host + "-" + command.get("swapDirectMode"));
                        Map<String, Object> info = new HashMap<>();
                        info.put("supported", true); info.put("protocol", 2); info.put("backend", "swap");
                        info.put("hostUuid", host); info.put("poolGeneration", command.get("poolGeneration"));
                        info.put("backendGeneration", command.get("poolGeneration")); info.put("swapType", 1);
                        info.put("memoryBytes", "8589934592"); info.put("coldBytes", "8192");
                        answer.state.put("swapDirect", info);
                    }
                } else if ("migration-hold".equals(action)) {
                    holds.add(new HashMap<>(command));
                    steps.add(command.containsKey("writebackPages") ? "budget" : (String) command.get("holdAction"));
                } else {
                    fail("unexpected action " + action);
                }
                callback.accept(answer);
            }
        };
    }

    @Test public void aDiskSwapSourceHoldsItsSwapDiskBeforeMigration() throws Exception {
        FakeRepository repository = new FakeRepository();
        repository.sourceState = swapObservation("swap-host-a", true);
        List<String> steps = new ArrayList<>();
        List<Map<String, Object>> holds = new ArrayList<>();
        FakeManager swap = swapManager(steps, holds);
        FakeManager manager = new FakeManager() {
            @Override void call(String host, String action, Map<String, Object> command, Consumer<MemoryAgentResponse> callback) {
                swap.call(host, action, command, answer -> {
                    if ("state".equals(action)) {
                        answer.state.put("vms", Collections.singletonMap("vm-1",
                                Collections.singletonMap("instanceGeneration", "instance-source")));
                    }
                    callback.accept(answer);
                });
            }
        };
        MemoryLifecycleHooks hooks = new MemoryLifecycleHooks();
        inject(hooks, "repository", repository); inject(hooks, "manager", manager);
        VmInstanceInventory vm = new VmInstanceInventory(); vm.setUuid("vm-1"); vm.setHostUuid("host-a");
        AtomicInteger successes = new AtomicInteger();
        hooks.preMigrateVm(vm, "host-b", new org.zstack.header.core.Completion(new org.zstack.header.core.AsyncBackup() {}) {
            @Override public void success() { successes.incrementAndGet(); }
            @Override public void fail(org.zstack.header.errorcode.ErrorCode errorCode) {
                org.junit.Assert.fail(errorCode.getDetails());
            }
        });
        assertEquals(1, successes.get());
        assertEquals(Collections.singletonList("acquire"), steps);
        assertEquals("the swap disk is held, not a ZRAM pool", "swap-host-a", holds.get(0).get("poolGeneration"));
        assertEquals("swap-host-a", repository.hold.poolGeneration);
        assertEquals("Held", repository.hold.status);
    }

    @Test public void twoDiskSwapHostsMoveColdPagesDirectlyAndReserveTheDestinationSwap() throws Exception {
        FakeRepository repository = heldMigration(); repository.hold.sourceHoldStatus = "Held";
        repository.hold.poolGeneration = "swap-host-a";
        repository.hostObservations.put("host-a", swapObservation("swap-host-a", true));
        repository.hostObservations.put("host-b", swapObservation("swap-host-b", true));
        List<String> steps = new ArrayList<>();
        List<Map<String, Object>> holds = new ArrayList<>();
        MemoryLifecycleHooks hooks = new MemoryLifecycleHooks();
        inject(hooks, "repository", repository); inject(hooks, "manager", swapManager(steps, holds));
        MigrateVmCmd cmd = migrationCommand(true);
        assertArrayEquals(new boolean[]{true, false}, selectMigration(hooks, cmd));
        assertEquals(Arrays.asList("acquire", "preflight-host-a-full", "preflight-host-b-full", "budget"), steps);
        assertNotNull(cmd.getSwapDirect()); assertFalse(cmd.isXbzrle());
        assertNull("the Agent takes the swap mode from both prepared ends", cmd.getSwapDirect().get("mode"));
        assertEquals("swap", ((Map<?, ?>) cmd.getSwapDirect().get("destination")).get("backend"));
        assertTrue(repository.hold.swapDirect); assertEquals("Held", repository.hold.targetHoldStatus);
        assertEquals("swap-host-b", repository.hold.targetPoolGeneration);
        // The destination reserves its swap disk for every swapped page of the source.
        assertEquals("swap-host-b", holds.get(holds.size() - 1).get("poolGeneration"));
        assertEquals("2", String.valueOf(holds.get(holds.size() - 1).get("writebackPages")));
    }

    @Test public void aDiskSwapSourceReadsItsColdPagesBackForAZramDestination() throws Exception {
        FakeRepository repository = heldMigration(); repository.hold.sourceHoldStatus = "Held";
        repository.hold.poolGeneration = "swap-host-a";
        repository.hostObservations.put("host-a", swapObservation("swap-host-a", true));
        repository.hostObservations.put("host-b", sourceReadObservation(true, true, null, 2, "zram"));
        List<String> steps = new ArrayList<>();
        MemoryLifecycleHooks hooks = new MemoryLifecycleHooks();
        inject(hooks, "repository", repository);
        inject(hooks, "manager", swapManager(steps, new ArrayList<>()));
        MigrateVmCmd cmd = migrationCommand(true);
        assertArrayEquals(new boolean[]{true, false}, selectMigration(hooks, cmd));
        assertEquals(Collections.singletonList("preflight-host-a-source"), steps);
        assertEquals("source", cmd.getSwapDirect().get("mode"));
        assertEquals("SWAP_DIRECT_BACKEND_MISMATCH", repository.hold.reason);
    }

    /** A state reply as a disk-swap Host's Agent gives it: the ZRAM service is stopped and owns no pool. */
    private static void asDiskSwapHost(MemoryAgentResponse answer, String host) {
        answer.state.put("zram", Collections.singletonMap("poolGeneration", "none"));
        answer.state.put("reclaim", swapReclaim("swap-" + host));
        answer.state.put("capabilities", Collections.singletonMap("service", false));
        answer.state.put("managed", false);
    }

    @Test public void aDirectMigrationBetweenDiskSwapHostsReleasesBothHoldsWithoutABind() throws Exception {
        FakeRepository repository = heldMigration();
        issuedDirect(repository.hold);
        repository.hold.poolGeneration = "swap-host-a"; repository.hold.targetPoolGeneration = "swap-host-b";
        repository.hold.sourceHoldStatus = "Held"; repository.hold.targetHoldStatus = "Held";
        FakeManager manager = new FakeManager() {
            @Override void call(String host, String action, Map<String, Object> command, Consumer<MemoryAgentResponse> callback) {
                super.call(host, action, command, answer -> {
                    if ("state".equals(action)) {
                        asDiskSwapHost(answer, host);
                    }
                    callback.accept(answer);
                });
            }
        };
        migrate(repository, manager);
        assertFalse("a disk-swap destination has no ZRAM service to bind the VM to",
                manager.calls.contains("host-b:vm-efficiency"));
        assertEquals("Released", repository.hold.sourceHoldStatus);
        assertEquals("Released", repository.hold.targetHoldStatus);
        assertEquals("both swap disks are free again right after the migration", "Released", repository.hold.status);
    }

    @Test public void vmsOnADiskSwapHostAreNotBoundToTheStoppedService() throws Exception {
        MemoryLifecycleHooks hooks = new MemoryLifecycleHooks();
        FakeManager manager = new FakeManager();
        inject(hooks, "manager", manager);
        inject(hooks, "repository", new FakeRepository() {
            @Override public MemoryStateVO state(String host) {
                MemoryStateVO state = new MemoryStateVO();
                state.setStatus("Succeeded"); state.setDesiredRevision(1L); state.setAppliedRevision(1L);
                return state;
            }
        });
        MemoryAgentResponse response = response("host-a", "qemu:902:55");
        asDiskSwapHost(response, "host-a");
        hooks.reconcileObservedBindings("host-a", response);
        assertNull("the instance of a VM on a disk-swap Host is not a service binding", manager.reconciledVm);

        MemoryStateVO state = new MemoryStateVO();
        state.setDesired("{\"control\":\"active\",\"ksm\":{\"enabled\":true}}");
        Map<String, Object> observed = new HashMap<>(response.state);
        assertFalse("a VM starting on a disk-swap Host is not bound either",
                MemoryRepository.lifecycleOptimizationEnabled(state, observed));
        observed.remove("reclaim");
        assertTrue(MemoryRepository.lifecycleOptimizationEnabled(state, observed));
    }

    /** An Agent that reports source-direct read: what this Host can do as a source and as a destination. */
    private static String sourceReadObservation(boolean sourceRead, boolean targetInstall, String targetReason,
                                                int protocol, String backend) {
        Map<String, Object> proof = new HashMap<>();
        proof.put("bootId", "boot"); proof.put("poolGeneration", "pool-1");
        proof.put("supported", sourceRead && targetInstall);
        proof.put("sourceRead", sourceRead); proof.put("targetInstall", targetInstall);
        if (!sourceRead) {
            proof.put("sourceReasonCode", "SWAP_DIRECT_LIBVIRT_CAPABILITY_UNCONFIRMED");
        }
        if (!targetInstall) {
            proof.put("targetReasonCode", targetReason); proof.put("reasonCode", targetReason);
        }
        proof.put("protocol", protocol); proof.put("backend", backend); proof.put("backendGeneration", "pool-1");
        Map<String, Object> raw = new HashMap<>();
        raw.put("bootId", "boot"); raw.put("zram", reclaimingZram("pool-1"));
        raw.put("capabilities", Collections.singletonMap("swapDirect", proof));
        return new com.google.gson.Gson().toJson(raw);
    }

    /** A manager whose Hosts answer the preflights; {@code sourceReady} is the source's own last check. */
    private static FakeManager preflightManager(List<String> steps, boolean sourceReady, String targetCompressor) {
        return new FakeManager() {
            @Override void call(String host, String action, Map<String, Object> command, Consumer<MemoryAgentResponse> callback) {
                MemoryAgentResponse answer = response(host, null);
                if ("state".equals(action)) {
                    answer.state.put("poolGeneration", "pool-target");
                    if (Boolean.TRUE.equals(command.get("swapDirectPreflight"))) {
                        steps.add("preflight-" + host + "-" + command.get("swapDirectMode"));
                        Map<String, Object> info = new HashMap<>();
                        boolean ready = !"host-a".equals(host) || sourceReady;
                        info.put("supported", ready);
                        info.put("reasonCode", "SWAP_DIRECT_RUNNING_QEMU_PROTOCOL_UNCONFIRMED");
                        info.put("protocol", 2); info.put("backend", "zram"); info.put("hostUuid", host);
                        info.put("poolGeneration", command.get("poolGeneration")); info.put("swapType", 3);
                        info.put("compressor", "host-b".equals(host) ? targetCompressor : "lzo-rle");
                        info.put("memoryBytes", "8589934592"); info.put("coldBytes", "4096"); info.put("backingPages", "1");
                        answer.state.put("swapDirect", info);
                    }
                } else if ("migration-hold".equals(action)) {
                    assertEquals("the ordinary source hold stays untouched", "host-b", host);
                    steps.add(command.containsKey("writebackPages") ? "budget" : (String) command.get("holdAction"));
                } else {
                    fail("unexpected action " + action);
                }
                callback.accept(answer);
            }
        };
    }

    /** The method and its reason are task progress arguments, so the task detail can show them in any language. */
    @Test public void theMigrationMethodAndItsReasonAreTaskProgressArguments() throws Exception {
        FakeRepository repository = heldMigration(); repository.hold.sourceHoldStatus = "Held";
        repository.hostObservations.put("host-a", sourceReadObservation(true, true, null, 2, "zram"));
        repository.hostObservations.put("host-b", sourceReadObservation(true, true, null, 2, "swap"));
        List<List<Object>> progress = new ArrayList<>();
        MemoryLifecycleHooks hooks = new MemoryLifecycleHooks() {
            @Override void taskProgress(String fmt, Object... args) {
                List<Object> entry = new ArrayList<>(); entry.add(fmt); entry.addAll(Arrays.asList(args));
                progress.add(entry);
            }
        };
        inject(hooks, "repository", repository);
        inject(hooks, "manager", preflightManager(new ArrayList<>(), true, "lzo-rle"));
        assertArrayEquals(new boolean[]{true, false}, selectMigration(hooks, migrationCommand(true)));
        assertEquals(Collections.singletonList(Arrays.asList(MemoryLifecycleHooks.MIGRATION_METHOD_PROGRESS,
                MemoryLifecycleHooks.METHOD_SOURCE_READ, "SWAP_DIRECT_BACKEND_MISMATCH")), progress);
    }

    /** Source-direct read needs nothing from the destination: whatever it is, the source alone decides. */
    @Test public void aDestinationThatCannotTakeColdPagesGetsThemReadBackOnTheSource() throws Exception {
        String abi = "SWAP_DIRECT_KERNEL_ABI_UNSUPPORTED";
        String ready = sourceReadObservation(true, true, null, 2, "zram");
        String[][] cases = {
                {ready, sourceReadObservation(true, false, abi, 2, "zram"), "TARGET " + abi},
                {ready, "{}", "TARGET HOST_CAPABILITY_IDENTITY_UNKNOWN"},
                {ready, directHostObservation("boot", "pool-1", true), "SWAP_DIRECT_PROTOCOL_MISMATCH"},
                {ready, sourceReadObservation(true, true, null, 2, "swap"), "SWAP_DIRECT_BACKEND_MISMATCH"},
                // ZSTAC-94948: the destination's capability (PRD item 6) before the backends (item 7).
                {ready, sourceReadObservation(true, false, abi, 2, "swap"), "TARGET " + abi},
                {ready, sourceReadObservation(true, true, null, 3, "zram"), "SWAP_DIRECT_PROTOCOL_MISMATCH"},
                {sourceReadObservation(true, false, abi, 2, "zram"), ready, "SOURCE " + abi},
        };
        for (String[] c : cases) {
            FakeRepository repository = heldMigration(); repository.hold.sourceHoldStatus = "Held";
            repository.hostObservations.put("host-a", c[0]); repository.hostObservations.put("host-b", c[1]);
            List<String> steps = new ArrayList<>();
            MemoryLifecycleHooks hooks = new MemoryLifecycleHooks();
            inject(hooks, "repository", repository); inject(hooks, "manager", preflightManager(steps, true, "lzo-rle"));
            MigrateVmCmd cmd = migrationCommand(true);
            assertArrayEquals(c[2], new boolean[]{true, false}, selectMigration(hooks, cmd));
            assertEquals(c[2], Collections.singletonList("preflight-host-a-source"), steps);
            assertNotNull(c[2], cmd.getSwapDirect());
            assertEquals("source", cmd.getSwapDirect().get("mode"));
            assertEquals("op-1", cmd.getSwapDirect().get("operationUuid"));
            assertNotNull(cmd.getSwapDirect().get("source")); assertNull(cmd.getSwapDirect().get("destination"));
            assertFalse("only this command leaves XBZRLE off", cmd.isXbzrle());
            // Only the source is held: no destination hold, no cold pages to bind there.
            assertFalse(repository.hold.swapDirect); assertNull(repository.hold.targetHoldStatus);
            assertEquals(c[2], repository.hold.reason);
            assertTrue(repository.hold.swapDirectState, repository.hold.swapDirectState.contains("\"mode\":\"source\""));
        }
    }

    /**
     * ZSTAC-94939: a reclaim backend turned off or not working is checked before the destination: the source's
     * makes the migration ordinary, the destination's gets the cold pages read back on the source.
     */
    @Test public void aReclaimBackendThatIsOffOrNotWorkingDecidesBeforeTheDestinationCapability() throws Exception {
        String ready = sourceReadObservation(true, true, null, 2, "zram");
        String abi = sourceReadObservation(true, false, "SWAP_DIRECT_KERNEL_ABI_UNSUPPORTED", 2, "zram");
        Map<String, Object> raw = new com.google.gson.Gson().fromJson(ready, Map.class);
        ((Map<String, Object>) raw.get("zram")).put("efficiencyEnabled", false);
        String notReclaiming = new com.google.gson.Gson().toJson(raw);
        // source, destination, the Host whose ZRAM switch is off, method, reason
        String[][] cases = {
                {ready, abi, "host-a", MemoryLifecycleHooks.METHOD_ORDINARY, "SOURCE " + MemoryLifecycleHooks.RECLAIM_BACKEND_UNAVAILABLE},
                {ready, ready, "host-a", MemoryLifecycleHooks.METHOD_ORDINARY, "SOURCE " + MemoryLifecycleHooks.RECLAIM_BACKEND_UNAVAILABLE},
                {notReclaiming, ready, null, MemoryLifecycleHooks.METHOD_ORDINARY, "SOURCE " + MemoryLifecycleHooks.RECLAIM_BACKEND_UNAVAILABLE},
                {ready, ready, "host-b", MemoryLifecycleHooks.METHOD_SOURCE_READ, "TARGET " + MemoryLifecycleHooks.RECLAIM_BACKEND_UNAVAILABLE},
                {ready, notReclaiming, null, MemoryLifecycleHooks.METHOD_SOURCE_READ, "TARGET " + MemoryLifecycleHooks.RECLAIM_BACKEND_UNAVAILABLE},
                {ready, abi, "host-b", MemoryLifecycleHooks.METHOD_SOURCE_READ, "TARGET SWAP_DIRECT_KERNEL_ABI_UNSUPPORTED"},
                // The emergency switch of either Host decides before the source's backend (PRD item 1).
                {ready, ready, "host-a", MemoryLifecycleHooks.METHOD_ORDINARY, "TARGET SWAP_DIRECT_DISABLED", "host-b"},
        };
        for (String[] c : cases) {
            FakeRepository repository = heldMigration(); repository.hold.sourceHoldStatus = "Held";
            repository.hostObservations.put("host-a", c[0]); repository.hostObservations.put("host-b", c[1]);
            if (c[2] != null) {
                repository.zramOff.add(c[2]);
            }
            List<String> steps = new ArrayList<>();
            List<Object> progress = new ArrayList<>();
            MemoryLifecycleHooks hooks = new MemoryLifecycleHooks() {
                @Override void taskProgress(String fmt, Object... args) { progress.addAll(Arrays.asList(args)); }
            };
            inject(hooks, "repository", repository); inject(hooks, "manager", preflightManager(steps, true, "lzo-rle"));
            MigrateVmCmd cmd = migrationCommand(true);
            Set<String> directOff = c.length > 5 ? Collections.singleton(c[5]) : Collections.emptySet();
            assertArrayEquals(c[4], new boolean[]{true, false}, selectMigration(hooks, cmd, directOff));
            assertEquals(c[4], Arrays.asList(c[3], c[4]), progress);
            boolean ordinary = MemoryLifecycleHooks.METHOD_ORDINARY.equals(c[3]);
            assertEquals(c[4], ordinary ? Collections.emptyList() : Collections.singletonList("preflight-host-a-source"), steps);
            assertEquals(c[4], ordinary, cmd.getSwapDirect() == null);
            assertEquals(c[4], repository.hold.reason);
        }
    }

    @Test public void aSourceThatCannotReadItsColdPagesBackMigratesTheOrdinaryWay() throws Exception {
        // The cached observation already says no: no Agent call.
        FakeRepository repository = heldMigration(); repository.hold.sourceHoldStatus = "Held";
        repository.hostObservations.put("host-a", sourceReadObservation(false, false, "SWAP_DIRECT_LIBVIRT_CAPABILITY_UNCONFIRMED", 2, "zram"));
        repository.hostObservations.put("host-b", sourceReadObservation(true, true, null, 2, "zram"));
        List<String> steps = new ArrayList<>();
        MemoryLifecycleHooks hooks = new MemoryLifecycleHooks();
        inject(hooks, "repository", repository); inject(hooks, "manager", preflightManager(steps, true, "lzo-rle"));
        MigrateVmCmd cmd = migrationCommand(true);
        assertArrayEquals(new boolean[]{true, false}, selectMigration(hooks, cmd));
        assertTrue(steps.isEmpty()); assertNull(cmd.getSwapDirect()); assertTrue(cmd.isXbzrle());
        assertEquals("SOURCE SWAP_DIRECT_LIBVIRT_CAPABILITY_UNCONFIRMED", repository.hold.reason);
        // The source's last check refuses (a VM started before its QEMU was upgraded): ordinary.
        repository = heldMigration(); repository.hold.sourceHoldStatus = "Held";
        repository.hostObservations.put("host-a", sourceReadObservation(true, true, null, 2, "zram"));
        repository.hostObservations.put("host-b", "{}");
        hooks = new MemoryLifecycleHooks();
        FakeRepository stored = repository;
        FakeManager refusing = preflightManager(steps, false, "lzo-rle");
        inject(hooks, "repository", repository); inject(hooks, "manager", new FakeManager() {
            @Override void call(String host, String action, Map<String, Object> command, Consumer<MemoryAgentResponse> callback) {
                // The database row is separate from the selection's snapshot: the reason must be written to it.
                stored.hold = storedCopy(stored.hold);
                refusing.call(host, action, command, callback);
            }
        });
        cmd = migrationCommand(true);
        assertArrayEquals(new boolean[]{true, false}, selectMigration(hooks, cmd));
        assertEquals(Collections.singletonList("preflight-host-a-source"), steps);
        assertNull(cmd.getSwapDirect()); assertTrue(cmd.isXbzrle()); assertFalse(repository.hold.swapDirect);
        assertTrue(repository.hold.reason, repository.hold.reason.contains("SWAP_DIRECT_RUNNING_QEMU_PROTOCOL_UNCONFIRMED"));
    }

    @Test public void aFullDirectPreparationThatFailsReadsTheColdPagesBackOnceTheDestinationIsReleased() throws Exception {
        FakeRepository repository = heldMigration(); repository.hold.sourceHoldStatus = "Held";
        for (String host : Arrays.asList("host-a", "host-b")) {
            repository.hostObservations.put(host, sourceReadObservation(true, true, null, 2, "zram"));
        }
        List<String> steps = new ArrayList<>();
        MemoryLifecycleHooks hooks = new MemoryLifecycleHooks();
        inject(hooks, "repository", repository); inject(hooks, "manager", preflightManager(steps, true, "zstd"));
        MigrateVmCmd cmd = migrationCommand(true);
        assertArrayEquals(new boolean[]{true, false}, selectMigration(hooks, cmd));
        assertEquals(Arrays.asList("acquire", "preflight-host-a-full", "preflight-host-b-full", "release",
                "preflight-host-a-source"), steps);
        assertEquals("source", cmd.getSwapDirect().get("mode")); assertFalse(cmd.isXbzrle());
        assertFalse(repository.hold.swapDirect); assertEquals("Released", repository.hold.targetHoldStatus);
        assertEquals("SWAP_DIRECT_COMPRESSOR_MISMATCH", repository.hold.reason);
    }

    /** ZSTAC-94925: a destination that refuses its writeback budget keeps the Agent's reason with its side. */
    @Test public void aRefusedDestinationBudgetKeepsTheAgentReasonForTheSourceDirectRead() throws Exception {
        FakeRepository repository = heldMigration(); repository.hold.sourceHoldStatus = "Held";
        for (String host : Arrays.asList("host-a", "host-b")) {
            repository.hostObservations.put(host, sourceReadObservation(true, true, null, 2, "zram"));
        }
        List<String> steps = new ArrayList<>();
        List<String> unknownReasons = new ArrayList<>();
        FakeManager preflights = preflightManager(steps, true, "lzo-rle");
        MemoryLifecycleHooks hooks = new MemoryLifecycleHooks();
        inject(hooks, "repository", repository); inject(hooks, "manager", new FakeManager() {
            @Override void call(String host, String action, Map<String, Object> command, Consumer<MemoryAgentResponse> callback) {
                if ("Unknown".equals(repository.hold.status)) {
                    unknownReasons.add(repository.hold.targetHoldStatus + ": " + repository.hold.reason);
                }
                if (!"migration-hold".equals(action) || !command.containsKey("writebackPages")) {
                    preflights.call(host, action, command, callback);
                    return;
                }
                steps.add("budget");
                MemoryAgentResponse refused = response(host, null);
                refused.setSuccess(false); refused.status = "Failed"; refused.reasonCode = "MIGRATION_HOLD_POOL_CHANGED";
                callback.accept(refused);
            }
        });
        MigrateVmCmd cmd = migrationCommand(true);
        assertArrayEquals(new boolean[]{true, false}, selectMigration(hooks, cmd));
        assertEquals(Arrays.asList("acquire", "preflight-host-a-full", "preflight-host-b-full", "budget", "release",
                "preflight-host-a-source"), steps);
        // While the destination side was Unknown its status and the Agent's reason were recorded apart.
        assertEquals(Collections.singletonList(
                "Unknown: TARGET Migration hold result must be reconciled: MIGRATION_HOLD_POOL_CHANGED"), unknownReasons);
        assertEquals("source", cmd.getSwapDirect().get("mode"));
        assertEquals("Released", repository.hold.targetHoldStatus);
        assertEquals("TARGET MIGRATION_HOLD_POOL_CHANGED", repository.hold.reason);
    }

    /** Choosing the method may take five seconds when the destination turns out not to be ready. */
    @Test public void aBusyDestinationIsWaitedForThreeSecondsBeforeTheSourceDirectRead() throws Exception {
        for (long retryAfter : new long[]{1, 5}) {
            FakeRepository repository = heldMigration(); repository.hold.sourceHoldStatus = "Held";
            for (String host : Arrays.asList("host-a", "host-b")) {
                repository.hostObservations.put(host, sourceReadObservation(true, true, null, 2, "zram"));
            }
            List<String> steps = new ArrayList<>();
            List<Long> waits = new ArrayList<>();
            FakeManager others = preflightManager(steps, true, "lzo-rle");
            MemoryLifecycleHooks hooks = new MemoryLifecycleHooks();
            inject(hooks, "repository", repository); inject(hooks, "manager", new FakeManager() {
                @Override void later(Runnable task, long seconds) { waits.add(seconds); task.run(); }
                @Override void call(String host, String action, Map<String, Object> command, Consumer<MemoryAgentResponse> callback) {
                    if (!"acquire".equals(command.get("holdAction"))) {
                        others.call(host, action, command, callback);
                        return;
                    }
                    MemoryAgentResponse busy = response(host, null);
                    busy.status = "Converging"; busy.reasonCode = "MIGRATION_HOLD_WAITING_FOR_IN_FLIGHT";
                    busy.retryAfterSeconds = retryAfter;
                    callback.accept(busy);
                }
            });
            MigrateVmCmd cmd = migrationCommand(true);
            assertArrayEquals(new boolean[]{true, false}, selectMigration(hooks, cmd));
            assertEquals(retryAfter == 1 ? Arrays.asList(1L, 1L, 1L) : Collections.<Long>emptyList(), waits);
            assertEquals(Arrays.asList("release", "preflight-host-a-source"), steps);
            assertEquals("source", cmd.getSwapDirect().get("mode"));
            assertEquals("TARGET MIGRATION_HOLD_WAITING_FOR_IN_FLIGHT", repository.hold.reason);
        }
    }

    @Test public void theCountersOfASourceDirectReadAreRecordedWithItsHold() throws Exception {
        FakeRepository repository = heldMigration(); repository.hold.sourceHoldStatus = "Held";
        repository.hold.swapDirectState = "{\"operationUuid\":\"op-1\",\"mode\":\"source\",\"commandIssued\":true}";
        MemoryLifecycleHooks hooks = new MemoryLifecycleHooks(); inject(hooks, "repository", repository);
        Map<String, Object> request = new HashMap<>(); request.put("operationUuid", "op-1"); request.put("mode", "source");
        Map<String, Object> result = new HashMap<>(); result.put("source-only", true); result.put("swapin-pages-sent", 9);
        hooks.recordDirectMigrationResult("vm-1", request, result, true);
        assertTrue(repository.hold.swapDirectState, repository.hold.swapDirectState.contains("swapin-pages-sent"));
        assertFalse(repository.hold.swapDirect);
    }

    @Test public void aFallbackIsStillReportedWhenItsHoldCannotBeWritten() throws Exception {
        FakeRepository repository = heldMigration(); repository.hold.sourceHoldStatus = "Held";
        repository.hold.swapDirectState = "{\"operationUuid\":\"op-1\",\"mode\":\"source\",\"commandIssued\":true}";
        repository.failedTransactions = 1;
        List<List<Object>> progress = new ArrayList<>();
        MemoryLifecycleHooks hooks = new MemoryLifecycleHooks() {
            @Override void taskProgress(String fmt, Object... args) {
                List<Object> entry = new ArrayList<>(); entry.add(fmt); entry.addAll(Arrays.asList(args));
                progress.add(entry);
            }
        };
        inject(hooks, "repository", repository);
        Map<String, Object> result = new HashMap<>(); result.put("fallback", "SWAP_DIRECT_QEMU_REFUSED");
        hooks.recordDirectMigrationResult("vm-1", Collections.singletonMap("operationUuid", "op-1"), result, true);
        assertEquals(Collections.singletonList(Arrays.asList(MemoryLifecycleHooks.MIGRATION_METHOD_PROGRESS,
                MemoryLifecycleHooks.METHOD_ORDINARY, "SWAP_DIRECT_QEMU_REFUSED")), progress);
    }

    @Test public void migrationRebindRetainsTheCurrentVmReclaimOptOut() throws Exception {
        FakeRepository repository = heldMigration(); repository.reclaimMode = "deny";
        FakeManager manager = new FakeManager();
        migrate(repository, manager);
        assertEquals("deny", manager.bindCommand.get("participation"));
        assertEquals("Released", repository.hold.status);
    }

    @Test public void aBindingStillWaitingIsNotRequestedAgainByTheNextObservation() throws Exception {
        MemoryLifecycleHooks hooks = new MemoryLifecycleHooks();
        List<Consumer<MemoryAgentResponse>> waiting = new ArrayList<>();
        FakeManager manager = new FakeManager() {
            @Override void reconcileVmConfiguration(String vm, Consumer<MemoryAgentResponse> callback) { waiting.add(callback); }
        };
        inject(hooks, "manager", manager);
        inject(hooks, "repository", new FakeRepository() {
            @Override public MemoryStateVO state(String host) {
                MemoryStateVO state = new MemoryStateVO();
                state.setStatus("Succeeded"); state.setDesiredRevision(1L); state.setAppliedRevision(1L);
                return state;
            }
        });
        MemoryAgentResponse response = new MemoryAgentResponse();
        Map<String, Object> state = new HashMap<>(); state.put("inventoryComplete", true);
        state.put("vms", Collections.singletonMap("vm-1", Collections.singletonMap("instanceGeneration", "new-instance")));
        response.state = state;
        hooks.reconcileObservedBindings("host-a", response);
        hooks.reconcileObservedBindings("host-a", response);
        assertEquals("the VM is busy: its binding is requested once", 1, waiting.size());
        waiting.remove(0).accept(response("host-a", null));
        hooks.reconcileObservedBindings("host-a", response);
        assertEquals("an answered binding may be requested again", 1, waiting.size());
    }

    private static class FakeManager extends MemoryOptimizationManager {
        final List<String> calls = new ArrayList<>();
        Map<String, Object> bindCommand;
        Map<String, Object> revokeCommand;
        String reconciledVm;
        @Override void reconcileVmConfiguration(String vm, Consumer<MemoryAgentResponse> callback) {
            reconciledVm = vm; callback.accept(response("host-a", null));
        }
        @Override void later(Runnable task, long seconds) { task.run(); }
        @Override void call(String host, String action, Map<String, Object> command, Consumer<MemoryAgentResponse> callback) {
            calls.add(host + ":" + action);
            if ("state".equals(action)) {
                callback.accept(response(host, "host-b".equals(host) ? "instance-target" : null));
            } else if ("vm-efficiency".equals(action)) {
                if ("bind".equals(command.get("action"))) {
                    bindCommand = new HashMap<>(command);
                }
                if ("revoke".equals(command.get("action"))) {
                    revokeCommand = new HashMap<>(command);
                }
                MemoryAgentResponse answer = response(host, null);
                answer.operationUuid = String.valueOf(command.get("operationUuid"));
                callback.accept(answer);
            } else if ("migration-hold".equals(action)) {
                callback.accept(response(host, null));
            } else {
                callback.accept(null);
            }
        }
    }

    private static class FakeRepository extends MemoryRepository {
        MemoryMigrationVO hold;
        String reclaimMode = "auto";
        Boolean sharePages = true;
        boolean reclaimModeUnavailable;
        @Override public String vmReclaimMode(String vm) {
            if (reclaimModeUnavailable) {
                throw new MemoryOperationException(MemoryErrors.error("VM_CONFIGURATION_UNKNOWN", "configuration unavailable"));
            }
            return reclaimMode;
        }
        @Override public Map<String, String> vmReclaimModes(List<String> vms) {
            Map<String, String> modes = new HashMap<>();
            for (String vm : vms) {
                modes.put(vm, reclaimMode);
            }
            return modes;
        }
        @Override public Boolean vmSharePages(String vm) { return sharePages; }
        final org.zstack.core.config.GlobalConfig pageSharingGlobal =
                new org.zstack.core.config.GlobalConfig("vmMemory", "memory.backing.share.pages");
        final Map<String, List<String>> inheritingPageSharing = new LinkedHashMap<>();
        @Override org.zstack.resourceconfig.ResourceConfig vmPageSharingConfig() { return new org.zstack.resourceconfig.ResourceConfig(); }
        @Override org.zstack.core.config.GlobalConfig vmPageSharingGlobalConfig() { return pageSharingGlobal; }
        @Override public Map<String, List<String>> runningVmsInheritingPageSharing() { return inheritingPageSharing; }
        int failedMerges;
        int findsBeforeFailure = -1;
        int failedTransactions;
        int targetQueries;
        boolean failTargetQueries;
        private final EntityManager entityManager = (EntityManager) Proxy.newProxyInstance(
                EntityManager.class.getClassLoader(), new Class[]{EntityManager.class}, (proxy, method, args) -> {
                    if ("find".equals(method.getName()) && args != null && args.length >= 2
                            && args[0] == MemoryMigrationVO.class) {
                        if (findsBeforeFailure >= 0 && findsBeforeFailure-- == 0) {
                            throw new MemoryOperationException(MemoryErrors.error("MEMORY_TEST_DATABASE_UNAVAILABLE", "database unavailable"));
                        }
                        return hold;
                    }
                    if ("merge".equals(method.getName()) && failedMerges > 0) {
                        failedMerges--;
                        throw new MemoryOperationException(MemoryErrors.error("MEMORY_TEST_DATABASE_UNAVAILABLE", "database unavailable"));
                    }
                    if ("merge".equals(method.getName())) {
                        hold = (MemoryMigrationVO) args[0];
                        return hold;
                    }
                    if ("flush".equals(method.getName())) {
                        return null;
                    }
                    if (method.getReturnType().isPrimitive()) {
                        if (method.getReturnType() == boolean.class) {
                            return false;
                        }
                        if (method.getReturnType() == int.class) {
                            return 0;
                        }
                    }
                    return null;
                });
        String vmState = "Running";
        String vmHost = "host-a";
        boolean vmDeleted;
        final Set<String> deletedHosts = new HashSet<>();
        /** VM placement, Host existence and the source's holds, answered from the fixtures. */
        @Override public VmPlacement vmPlacement(String vmUuid) {
            return vmDeleted ? null : new VmPlacement(org.zstack.header.vm.VmInstanceState.valueOf(vmState), vmHost);
        }
        @Override public boolean hostExists(String host) { return !deletedHosts.contains(host); }
        @Override public List<String> targets(String scope, String resource) {
            targetQueries++;
            if (failTargetQueries) {
                throw new IllegalStateException("simulated target lookup failure");
            }
            return Collections.emptyList();
        }
        @Override public List<MemoryMigrationVO> unknownOrOrphanedHolds(String sourceHost) {
            boolean listed = hold != null && ("Unknown".equals(hold.status) || vmDeleted && !"Released".equals(hold.status));
            return listed && (hold.sourceHostUuid.equals(sourceHost) || hold.swapDirect && hold.targetHostUuid.equals(sourceHost))
                    ? Collections.singletonList(hold) : Collections.emptyList();
        }
        @Override public List<MemoryMigrationVO> settledHolds(String sourceHost) {
            boolean settled = hold != null && ("Preparing".equals(hold.status) || "Held".equals(hold.status))
                    && !vmDeleted && !"Migrating".equals(vmState);
            return settled && (hold.sourceHostUuid.equals(sourceHost) || hold.swapDirect && hold.targetHostUuid.equals(sourceHost))
                    ? Collections.singletonList(hold) : Collections.emptyList();
        }
        @Override protected <T> T transaction(java.util.function.Function<EntityManager, T> function) {
            if (failedTransactions > 0) {
                failedTransactions--;
                throw new MemoryOperationException(MemoryErrors.error("MEMORY_TEST_DATABASE_UNAVAILABLE", "database unavailable"));
            }
            return function.apply(entityManager);
        }
        final Map<String, String> hostObservations = new HashMap<>();
        final Set<String> hostsWithoutPool = new HashSet<>();
        long lastSampleTime = System.currentTimeMillis();
        String sourceState = "{\"zram\":{\"poolGeneration\":\"pool-1\"}}";
        /** Hosts whose ZRAM switch is off. */
        final Set<String> zramOff = new HashSet<>();
        @Override public MemoryStateVO state(String host) {
            MemoryStateVO state = new MemoryStateVO(); state.setHostUuid("host-a");
            state.setStatus("Succeeded"); state.setDesiredRevision(1L); state.setAppliedRevision(1L);
            state.setDesired("{\"control\":\"active\",\"ksm\":{\"enabled\":true},\"zram\":{\"enabled\":"
                    + !zramOff.contains(host) + "}}");
            state.setLastSampleTime(lastSampleTime);
            state.setState(hostObservations.getOrDefault(host, hostsWithoutPool.contains(host) ? "{}" : sourceState));
            return state;
        }
    }

    private static class AtomicDone extends NoErrorCompletion {
        boolean done;
        int calls;
        AtomicDone() { super(); }
        @Override public void done() { done = true; calls++; }
    }

    @Test public void aLifecycleBindingWithoutAGenerationIsAFailureUnlessTheVmIsProvenAbsent() {
        MemoryAgentResponse absent = response("host-a", null);
        assertEquals("VM_INSTANCE_NOT_FOUND",
                MemoryLifecycleHooks.lifecycleFailure(MemoryLifecycleHooks.vmIdentity(absent, "vm-1"), absent));
        // The complete inventory lists the VM but not its instance generation.
        MemoryAgentResponse listed = response("host-a", null);
        ((Map<String, Object>) listed.state.get("vms")).put("vm-1", new HashMap<>());
        String failure = MemoryLifecycleHooks.lifecycleFailure(MemoryLifecycleHooks.vmIdentity(listed, "vm-1"), listed);
        assertTrue("a present VM without a generation is unknown, got " + failure,
                failure.startsWith("VM_IDENTITY_UNKNOWN: "));
        MemoryAgentResponse partial = response("host-a", null);
        partial.state.put("inventoryComplete", false);
        assertTrue(MemoryLifecycleHooks.lifecycleFailure(MemoryLifecycleHooks.vmIdentity(partial, "vm-1"), partial)
                .startsWith("VM_IDENTITY_UNKNOWN: "));
    }

    @Test public void aFailedReplyIsNoEvidenceAboutTheVmWhateverItCarries() {
        MemoryAgentResponse answered = response("host-a", "instance-1");
        assertTrue(MemoryLifecycleHooks.inventoryComplete(answered));
        assertTrue(MemoryLifecycleHooks.vmIdentity(answered, "vm-1").authoritative);
        // The same complete inventory in a failed reply proves neither presence nor absence.
        MemoryAgentResponse failed = response("host-a", "instance-1");
        failed.setSuccess(false);
        assertFalse(MemoryLifecycleHooks.inventoryComplete(failed));
        assertFalse(MemoryLifecycleHooks.vmIdentity(failed, "vm-1").authoritative);
        MemoryAgentResponse failedWithoutVm = response("host-a", null);
        failedWithoutVm.setSuccess(false);
        assertFalse("a failed reply does not prove the VM left", MemoryLifecycleHooks.vmIdentity(failedWithoutVm, "vm-1").authoritative);
    }

    @Test public void aFailedAgentReplyAlwaysNamesAReason() {
        MemoryAgentResponse reply = new MemoryAgentResponse();
        reply.setSuccess(false);
        assertEquals("a failed reply without any reason is still a failure",
                "INVALID_AGENT_RESPONSE", MemoryOptimizationManager.failure(reply));
        reply.setError("connection reset");
        assertEquals("the Agent error names the failure", "connection reset", MemoryOptimizationManager.failure(reply));
        reply.reasonCode = "STALE_GENERATION";
        assertEquals("STALE_GENERATION", MemoryOptimizationManager.failure(reply));
        assertEquals("AGENT_UNREACHABLE", MemoryOptimizationManager.failure(null));
    }

    @Test public void vmConfigurationReadsLatestValueInsideTheVmLifecycleQueue() {
        VmConfigurationFixture f = new VmConfigurationFixture();
        f.coordinator.handle(f.message(MemoryVmConfigurationMsg.Action.RECONCILE));
        assertEquals("Vm-vm-1", f.queued.getSyncSignature());
        assertNull(f.manager.bindCommand);
        f.repository.reclaimMode = "deny";
        f.runQueued();
        assertTrue(f.reply.isSuccess());
        assertEquals("deny", f.manager.bindCommand.get("participation"));
        assertEquals("VM", f.manager.bindCommand.get("scope"));
        assertEquals("current-instance", f.manager.bindCommand.get("expectedInstanceGeneration"));
        assertEquals(1, f.completed);
        f.repository.reclaimMode = "auto";
        f.coordinator.handle(f.message(MemoryVmConfigurationMsg.Action.RECONCILE));
        f.runQueued();
        assertEquals("allow", f.manager.bindCommand.get("participation"));
    }

    @Test public void aBindingReadsOnlyTheVmIdentityAndPageSharingAppliesTheSavedValue() {
        VmConfigurationFixture f = new VmConfigurationFixture();
        f.handle(f.message(MemoryVmConfigurationMsg.Action.RECONCILE));
        assertEquals(Boolean.TRUE, f.stateCommand.get("vmIdentity"));
        assertFalse("a binding does not observe the whole Host", f.stateCommand.containsKey("vmMemoryState"));
        // The setting was saved before it is applied: the running VM gets the saved value.
        f.repository.sharePages = false;
        f.handle(f.message(MemoryVmConfigurationMsg.Action.APPLY_KSM));
        assertEquals(Boolean.TRUE, f.stateCommand.get("vmMemoryState"));
        assertEquals("set-ksm", f.ksmCommand.get("action"));
        assertEquals(Boolean.FALSE, f.ksmCommand.get("ksmEnabled"));
        assertFalse(f.ksmCommand.containsKey("vmIdentity"));
        assertTrue(f.reply.isSuccess());
        assertEquals(Boolean.TRUE, f.reply.getState().get("applied"));
    }

    @Test public void missingVmMemoryObservationLeavesTheSavedValueForTheNextStart() {
        VmConfigurationFixture f = new VmConfigurationFixture();
        f.repository.sharePages = false;
        f.omitVmMemoryState = true;
        f.handle(f.message(MemoryVmConfigurationMsg.Action.APPLY_KSM));
        assertFalse(f.reply.isSuccess());
        assertEquals("an old Agent is named", "MEMORY_COMPONENT_UPGRADE_REQUIRED", f.reply.getError().getDetails());
        assertNull("the old Agent did not prove a live change; nothing is applied", f.ksmCommand);
        assertEquals("the saved value is kept", Boolean.FALSE, f.repository.sharePages);
        // A current Agent that cannot read the VM is not an old one.
        f.omitVmMemoryState = false;
        f.proof.remove("supported");
        f.handle(f.message(MemoryVmConfigurationMsg.Action.APPLY_KSM));
        assertEquals("KSM_RUNTIME_STATE_UNKNOWN", f.reply.getError().getDetails());
        assertNull(f.ksmCommand);
    }

    @Test public void aFailedApplyKeepsTheSavedValueAndAResubmitAppliesIt() {
        VmConfigurationFixture f = new VmConfigurationFixture();
        f.repository.sharePages = false;
        f.proof.put("backends", Collections.singletonList(Collections.singletonMap("merge", true)));
        f.loseAgentReply = true;
        f.handle(f.message(MemoryVmConfigurationMsg.Action.APPLY_KSM));
        assertFalse(f.reply.isSuccess());
        assertEquals("one apply, and no inverse write", Collections.singletonList(false), f.writes);
        assertEquals(Boolean.FALSE, f.repository.sharePages);
        // Submitting the setting again applies it.
        f.loseAgentReply = false;
        f.handle(f.message(MemoryVmConfigurationMsg.Action.APPLY_KSM));
        assertTrue(f.reply.isSuccess());
        assertEquals(Arrays.asList(false, false), f.writes);
    }

    @Test public void aStoppedVmTakesTheSavedValueAtItsNextStart() {
        VmConfigurationFixture f = new VmConfigurationFixture();
        f.repository.vmState = "Stopped";
        f.handle(f.message(MemoryVmConfigurationMsg.Action.APPLY_KSM));
        assertTrue(f.reply.isSuccess());
        assertNull("no Agent call for a stopped VM", f.stateCommand);
    }

    @Test public void vmConfigurationFailureWithoutMessageStillReturnsAnError() {
        VmConfigurationFixture f = new VmConfigurationFixture();
        f.failObservationWithoutMessage = true;
        f.handle(f.message(MemoryVmConfigurationMsg.Action.APPLY_KSM));
        assertFalse(f.reply.isSuccess());
        assertNotNull(f.reply.getError());
        assertEquals("VM_MEMORY_OBSERVATION_UNAVAILABLE", f.reply.getError().getDetails());
    }

    @Test public void explicitlyUnsupportedVmMemoryTakesTheSavedValueAtTheNextStart() {
        VmConfigurationFixture f = new VmConfigurationFixture();
        f.repository.sharePages = false;
        f.proof.put("supported", false);
        f.proof.put("reasonCode", "NO_NVME_CONTROLLER");
        f.handle(f.message(MemoryVmConfigurationMsg.Action.APPLY_KSM));
        assertFalse(f.reply.isSuccess());
        assertEquals("KSM_RUNTIME_UNSUPPORTED_NEXT_START", f.reply.getError().getDetails());
        assertNull("no live QMP write is possible on this platform", f.ksmCommand);
        assertEquals("the value stays saved for the next start", Boolean.FALSE, f.repository.sharePages);
    }

    @Test public void runningVmWithMatchingSavedKsmValueStillReappliesRuntimeState() {
        VmConfigurationFixture f = new VmConfigurationFixture();
        f.repository.sharePages = false;
        f.proof.put("backends", Collections.singletonList(Collections.singletonMap("merge", true)));
        f.handle(f.message(MemoryVmConfigurationMsg.Action.APPLY_KSM));
        assertEquals("a running VM is checked and applied after every save", Collections.singletonList(false), f.writes);
        assertNull(f.reply.getError());
        assertEquals(Boolean.TRUE, f.reply.getState().get("applied"));
    }

    @Test public void aGlobalVmSwitchChangesWithoutALicenseOnlyBackToItsDefault() throws Exception {
        VmConfigurationFixture f = new VmConfigurationFixture();
        f.licenseExpired = true;
        java.lang.reflect.Field defaultValue = org.zstack.core.config.GlobalConfig.class.getDeclaredField("defaultValue");
        defaultValue.setAccessible(true);
        org.zstack.core.config.GlobalConfig reclaim = MemoryStandardGlobalConfig.VM_ZRAM_RECLAIM_ENABLED;
        Object previous = defaultValue.get(reclaim);
        int installedBefore = reclaim.getValidators().size();
        try {
            f.installVmConfiguration();
            for (org.zstack.core.config.GlobalConfig config : Arrays.asList(reclaim, f.repository.pageSharingGlobal)) {
                defaultValue.set(config, "true");
                org.zstack.core.config.GlobalConfigValidatorExtensionPoint license =
                        config.getValidators().get(config.getValidators().size() - 1);
                license.validateGlobalConfig(config.getCategory(), config.getName(), "false", "false");
                try {
                    license.validateGlobalConfig(config.getCategory(), config.getName(), "true", "false");
                    fail("a global change is refused without a License, as a VM-level one is");
                } catch (org.zstack.core.config.GlobalConfigException expected) {
                    assertEquals("expired", expected.getMessage());
                }
                license.validateGlobalConfig(config.getCategory(), config.getName(), "false", "true");
            }
        } finally {
            defaultValue.set(reclaim, previous);
            reclaim.getValidators().subList(installedBefore, reclaim.getValidators().size()).clear();
        }
    }

    @Test public void aGlobalPageSharingChangeReachesTheRunningVmsThatInheritIt() {
        VmConfigurationFixture f = new VmConfigurationFixture();
        List<?> reclaimValidators = MemoryStandardGlobalConfig.VM_ZRAM_RECLAIM_ENABLED.getValidators();
        int installedBefore = reclaimValidators.size();
        try {
            f.installVmConfiguration();
        } finally {
            reclaimValidators.subList(installedBefore, reclaimValidators.size()).clear();
        }
        // The global value is already saved as off: the VMs without a value of their own read it.
        f.repository.sharePages = false;
        f.repository.inheritingPageSharing.put("host-a", Arrays.asList("vm-1", "vm-2"));
        f.repository.inheritingPageSharing.put("host-b", Collections.singletonList("vm-3"));
        f.holdReplies = true;
        f.repository.pageSharingGlobal.getLocalUpdateExtensions().get(0).updateGlobalConfig(null, null);
        assertEquals("a Host splits the pages of one VM at a time; the Hosts do not wait for each other",
                Arrays.asList("vm-1", "vm-3"), f.ksmVms);
        f.heldReplies.remove().run();
        assertEquals("the next VM of the Host follows the reply of the first", Arrays.asList("vm-1", "vm-3", "vm-2"), f.ksmVms);
        assertEquals(Arrays.asList(false, false, false), f.writes);
        f.heldReplies.remove().run();
        f.heldReplies.remove().run();
        assertEquals("every inheriting VM is changed once", 3, f.ksmVms.size());
    }

    @Test public void aBusyHostIsAskedAgainAndAVmThatCannotChangeDoesNotHoldBackTheOthers() {
        VmConfigurationFixture f = new VmConfigurationFixture();
        f.repository.sharePages = false;
        f.repository.inheritingPageSharing.put("host-a", Arrays.asList("vm-1", "vm-2"));
        // The Host is still rebuilding the huge pages of another VM.
        f.busyReplies = 2;
        f.coordinator.applyGlobalKsmAfterSave();
        assertEquals(Arrays.asList("vm-1", "vm-1", "vm-1", "vm-2"), f.ksmVms);
        assertEquals("both VMs were changed", Arrays.asList(false, false), f.writes);
        // A Host that stays busy keeps the VM as it is, saved for its next start, and the other VMs go on.
        f.ksmVms.clear(); f.writes.clear();
        f.busyReplies = MemoryVmConfiguration.HOST_BUSY_ATTEMPTS;
        f.coordinator.applyGlobalKsmAfterSave();
        assertEquals(MemoryVmConfiguration.HOST_BUSY_ATTEMPTS + 1, f.ksmVms.size());
        assertEquals("vm-2", f.ksmVms.get(f.ksmVms.size() - 1));
        assertEquals("only the second VM was changed", Collections.singletonList(false), f.writes);
    }

    @Test public void aLaterGlobalPageSharingChangeReplacesTheOneStillBeingApplied() {
        VmConfigurationFixture f = new VmConfigurationFixture();
        f.repository.sharePages = false;
        f.repository.inheritingPageSharing.put("host-a", Arrays.asList("vm-1", "vm-2"));
        f.holdReplies = true;
        f.coordinator.applyGlobalKsmAfterSave();
        f.repository.sharePages = true;
        f.coordinator.applyGlobalKsmAfterSave();
        assertEquals(Arrays.asList("vm-1", "vm-1"), f.ksmVms);
        f.heldReplies.remove().run();
        assertEquals("the earlier change does not go on to the next VM", Arrays.asList("vm-1", "vm-1"), f.ksmVms);
        f.heldReplies.remove().run();
        assertEquals(Arrays.asList("vm-1", "vm-1", "vm-2"), f.ksmVms);
        assertEquals("each VM ends at the value saved last", Boolean.TRUE, f.ksmCommand.get("ksmEnabled"));
    }

    @Test public void vmConfigurationDoesNotModifyAnUnknownOrReplacedVm() {
        VmConfigurationFixture f = new VmConfigurationFixture();
        f.repository.vmState = "Unknown";
        f.handle(f.message(MemoryVmConfigurationMsg.Action.RECONCILE));
        assertFalse(f.reply.isSuccess()); assertNull(f.manager.bindCommand);
        f.repository.vmState = "Running"; f.vm.remove("instanceGeneration");
        f.handle(f.message(MemoryVmConfigurationMsg.Action.RECONCILE));
        assertFalse(f.reply.isSuccess()); assertNull(f.manager.bindCommand);
        assertEquals(2, f.completed);
    }

    private static class VmConfigurationFixture {
        final FakeRepository repository = new FakeRepository();
        final Map<String, Object> vm = new HashMap<>(), proof = new HashMap<>();
        final Deque<org.zstack.core.thread.ChainTask> pendingTasks = new ArrayDeque<>();
        org.zstack.core.thread.ChainTask queued;
        MemoryVmConfigurationMsg.Reply reply;
        int completed;
        boolean failObservationWithoutMessage;
        boolean omitVmMemoryState, loseAgentReply, holdReplies, licenseExpired;
        int busyReplies;
        final Deque<Runnable> heldReplies = new ArrayDeque<>();
        final List<String> ksmVms = new ArrayList<>();
        List<Boolean> writes = new ArrayList<>();
        Map<String, Object> stateCommand, ksmCommand;
        final FakeManager manager = new FakeManager() {
            @Override void checkConfigurationLicense() {
                if (licenseExpired) { throw new org.zstack.core.config.GlobalConfigException("expired"); }
            }
            @Override void call(String host, String action, Map<String, Object> command, Consumer<MemoryAgentResponse> callback) {
                if (!"state".equals(action)) {
                    if ("set-ksm".equals(command.get("action"))) {
                        ksmCommand = new HashMap<>(command);
                        ksmVms.add((String) command.get("resourceUuid"));
                        if (busyReplies > 0) {
                            busyReplies--;
                            MemoryAgentResponse busy = new MemoryAgentResponse();
                            busy.setSuccess(false);
                            busy.operationUuid = (String) command.get("operationUuid");
                            busy.status = "Failed"; busy.reasonCode = "KSM_RECOVERY_HOST_BUSY";
                            callback.accept(busy);
                            return;
                        }
                        boolean enabled = (Boolean) command.get("ksmEnabled");
                        writes.add(enabled);
                        if (loseAgentReply) {
                            callback.accept(null);
                            return;
                        }
                        proof.put("backends", Collections.singletonList(Collections.singletonMap("merge", enabled)));
                        MemoryAgentResponse answer = response(host, "current-instance");
                        answer.operationUuid = (String) command.get("operationUuid");
                        answer.state.put("applied", true);
                        callback.accept(answer);
                        return;
                    }
                    super.call(host, action, command, answer -> {
                        answer.operationUuid = (String) command.get("operationUuid");
                        callback.accept(answer);
                    });
                    return;
                }
                stateCommand = new HashMap<>(command);
                if (failObservationWithoutMessage) {
                    throw new IllegalStateException();
                }
                MemoryAgentResponse observed = response(host, "current-instance");
                observed.state.put("vms", Collections.singletonMap(command.get("resourceUuid"), vm));
                if (!omitVmMemoryState) {
                    observed.state.put("vmMemoryState", proof);
                }
                callback.accept(observed);
            }
        };
        MemoryVmConfiguration coordinator;
        VmConfigurationFixture() {
            repository.lastSampleTime = System.currentTimeMillis();
            vm.put("instanceGeneration", "current-instance");
            proof.put("instanceGeneration", "current-instance"); proof.put("supported", true);
            proof.put("backends", Collections.singletonList(Collections.singletonMap("merge", false)));
            coordinator = new MemoryVmConfiguration(bus(true), threads(true), repository, manager);
        }
        void installVmConfiguration() {
            coordinator.install((org.zstack.resourceconfig.ResourceConfigFacade) Proxy.newProxyInstance(getClass().getClassLoader(),
                    new Class[]{org.zstack.resourceconfig.ResourceConfigFacade.class},
                    (proxy, method, args) -> new org.zstack.resourceconfig.ResourceConfig()));
        }
        /** A CloudBus that delivers to this VM owner; the owner's queue is run by the test. */
        org.zstack.core.cloudbus.CloudBus bus(boolean owner) {
            return (org.zstack.core.cloudbus.CloudBus) Proxy.newProxyInstance(
                getClass().getClassLoader(), new Class[]{org.zstack.core.cloudbus.CloudBus.class}, (proxy, method, args) -> {
                    if (owner && "reply".equals(method.getName())) {
                        reply = (MemoryVmConfigurationMsg.Reply) args[1];
                    }
                    if ("send".equals(method.getName()) && args.length == 2
                            && args[1] instanceof org.zstack.core.cloudbus.CloudBusCallBack) {
                        MemoryVmConfigurationMsg msg = (MemoryVmConfigurationMsg) args[0];
                        handle(msg);
                        MemoryVmConfigurationMsg.Reply answer = reply;
                        Runnable deliver = () -> ((org.zstack.core.cloudbus.CloudBusCallBack) args[1]).run(answer);
                        if (holdReplies) {
                            heldReplies.add(deliver);
                        } else {
                            deliver.run();
                        }
                    }
                    return null;
                });
        }
        org.zstack.core.thread.ThreadFacade threads(boolean owner) {
            return (org.zstack.core.thread.ThreadFacade) Proxy.newProxyInstance(
                getClass().getClassLoader(), new Class[]{org.zstack.core.thread.ThreadFacade.class}, (proxy, method, args) -> {
                    if (owner && "chainSubmit".equals(method.getName())) {
                        pendingTasks.add((org.zstack.core.thread.ChainTask) args[0]); queued = pendingTasks.peek();
                    }
                    return null;
                });
        }
        MemoryVmConfigurationMsg message(MemoryVmConfigurationMsg.Action action) {
            MemoryVmConfigurationMsg msg = new MemoryVmConfigurationMsg();
            msg.setVmUuid("vm-1"); msg.setAction(action); return msg;
        }
        void handle(MemoryVmConfigurationMsg msg) {
            coordinator.handle(msg);
            if (queued != null) {
                runQueued();
            }
        }
        void runQueued() {
            org.zstack.core.thread.ChainTask task = pendingTasks.remove();
            queued = pendingTasks.peek();
            task.run(() -> completed++);
        }
        void runAllQueued() {
            while (!pendingTasks.isEmpty()) {
                runQueued();
            }
        }
    }
}
