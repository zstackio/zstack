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
        inject(hooks, "manager", manager);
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
        assertFalse(manager.bindCommand.containsKey("participation"));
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
        assertFalse(manager.bindCommand.containsKey("participation"));
        assertEquals("new-instance", manager.bindCommand.get("expectedInstanceGeneration"));
        manager.bindCommand = null;
        // The service reports a bound VM with these wire names; such a VM is not bound again.
        vm.put("binding_generation", "new-instance"); vm.put("binding_mode", "auto");
        hooks.reconcileObservedBindings("host-a", response);
        assertNull("a VM already bound at its instance generation is not bound again", manager.bindCommand);
        vm.remove("binding_generation"); state.put("inventoryComplete", false);
        hooks.reconcileObservedBindings("host-a", response);
        assertNull(manager.bindCommand);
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

    private static class FakeManager extends MemoryOptimizationManager {
        final List<String> calls = new ArrayList<>();
        Map<String, Object> bindCommand;
        Map<String, Object> revokeCommand;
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
        int failedMerges;
        int failedTransactions;
        int targetQueries;
        boolean failTargetQueries;
        private final EntityManager entityManager = (EntityManager) Proxy.newProxyInstance(
                EntityManager.class.getClassLoader(), new Class[]{EntityManager.class}, (proxy, method, args) -> {
                    if ("find".equals(method.getName()) && args != null && args.length >= 2
                            && args[0] == MemoryMigrationVO.class) {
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
            return listed && hold.sourceHostUuid.equals(sourceHost) ? Collections.singletonList(hold) : Collections.emptyList();
        }
        @Override public List<MemoryMigrationVO> settledHolds(String sourceHost) {
            boolean settled = hold != null && ("Preparing".equals(hold.status) || "Held".equals(hold.status))
                    && !vmDeleted && !"Migrating".equals(vmState);
            return settled && hold.sourceHostUuid.equals(sourceHost) ? Collections.singletonList(hold) : Collections.emptyList();
        }
        @Override protected <T> T transaction(java.util.function.Function<EntityManager, T> function) {
            if (failedTransactions > 0) {
                failedTransactions--;
                throw new MemoryOperationException(MemoryErrors.error("MEMORY_TEST_DATABASE_UNAVAILABLE", "database unavailable"));
            }
            return function.apply(entityManager);
        }
        final Set<String> hostsWithoutPool = new HashSet<>();
        String sourceState = "{\"zram\":{\"poolGeneration\":\"pool-1\"}}";
        @Override public MemoryStateVO state(String host) {
            MemoryStateVO state = new MemoryStateVO(); state.setHostUuid("host-a");
            state.setStatus("Succeeded"); state.setDesiredRevision(1L); state.setAppliedRevision(1L);
            state.setDesired("{\"control\":\"active\",\"ksm\":{\"enabled\":true},\"zram\":{\"enabled\":false}}");
            state.setState(hostsWithoutPool.contains(host) ? "{}" : sourceState);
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
}
