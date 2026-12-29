package org.zstack.kvm.memory;

import org.junit.After;
import org.junit.Before;
import org.junit.Test;
import org.mockito.MockedStatic;
import org.mockito.MockMakers;
import org.zstack.core.cloudbus.EventFacade;
import org.zstack.resourceconfig.ResourceConfigFacade;
import org.zstack.core.componentloader.PluginRegistry;
import org.zstack.core.config.GlobalConfig;
import org.zstack.core.config.GlobalConfigFacade;
import org.zstack.core.db.Q;
import org.zstack.core.db.SQL;
import org.zstack.core.db.UpdateQuery;
import org.zstack.header.allocator.HostCapacityVO;
import org.zstack.header.host.HostVO;
import org.zstack.resourceconfig.ResourceConfigVO;

import javax.persistence.EntityManager;
import javax.persistence.Query;
import javax.persistence.Tuple;
import java.lang.reflect.Field;
import java.lang.reflect.Proxy;
import java.sql.Timestamp;
import java.util.*;
import java.util.function.Function;

import static org.junit.Assert.*;
import static org.mockito.Mockito.*;

/**
 * The repository rules that a running management node cannot be driven into: stored data that cannot be
 * read, a lost first insert and an event bus that fails. Database behavior is covered by the Groovy cases.
 */
public class MemoryRepositoryRulesTest {
    private MemoryStateVO stored;
    private HostMemoryStateVO publicState;
    private boolean failingFire;
    private boolean pauseOnLock;
    private final List<Object> fired = new ArrayList<>();
    private final List<MemoryTaskVO> waiting = new ArrayList<>();
    private final List<MemoryTaskVO> persistedTasks = new ArrayList<>();
    private MemoryRepository repository;
    private EntityManager em;
    private Object encryptAspect;
    private Field registryField;
    private Object previousRegistry;

    @Test public void onlyReusesWritebackWhenObservationNamesTheConfiguredActiveBackend() {
        MemoryStateVO state = new MemoryStateVO(); state.setHostUuid("host1");
        state.setState("{\"writeback\":{\"enabled\":true,\"backend\":{\"resource_uuid\":\"disk-1\"}}}");
        assertTrue(MemoryRepository.writebackAlreadyUsesConfiguredBackend(state, "disk-1"));
        assertFalse(MemoryRepository.writebackAlreadyUsesConfiguredBackend(state, "disk-2"));
        assertFalse(MemoryRepository.writebackAlreadyUsesConfiguredBackend(state, null));
        state.setState("{\"writeback\":{\"enabled\":false,\"backend\":{\"resource_uuid\":\"disk-1\"}}}");
        assertFalse(MemoryRepository.writebackAlreadyUsesConfiguredBackend(state, "disk-1"));
    }

    @Test public void aHostSwitchesReclaimBackendOnlyWithoutTheOtherOne() {
        long now = System.currentTimeMillis();
        MemoryStateVO state = new MemoryStateVO(); state.setHostUuid("host1"); state.setLastSampleTime(now);
        assertNull(MemoryRepository.backendSwitchRefusal("zram", "zram", null, now));
        state.setState("{\"zram\":{\"poolGeneration\":\"pool-1\"},\"reclaim\":{\"backend\":\"zram\"}}");
        assertTrue(MemoryRepository.backendSwitchRefusal("zram", "swap", state, now).startsWith("MEMORY_SERVICE_NOT_STOPPED"));
        state.setState("{\"zram\":{\"poolGeneration\":\"none\"},\"reclaim\":{\"backend\":\"zram\"}}");
        assertNull(MemoryRepository.backendSwitchRefusal("zram", "swap", state, now));
        // A drained pool is kept for a later rebuild but holds nothing.
        state.setState("{\"control\":\"drained\",\"zram\":{\"serviceState\":\"inactive\"}}");
        assertNull(MemoryRepository.backendSwitchRefusal("zram", "swap", state, now));
        state.setState("{\"control\":\"paused\",\"zram\":{\"serviceState\":\"active\",\"poolGeneration\":\"pool-1\"}}");
        assertTrue(MemoryRepository.backendSwitchRefusal("zram", "swap", state, now).startsWith("MEMORY_SERVICE_NOT_STOPPED"));
        state.setState("{\"control\":\"unknown\",\"zram\":{\"serviceState\":\"inactive\"}}");
        assertTrue(MemoryRepository.backendSwitchRefusal("zram", "swap", state, now).startsWith("MEMORY_SERVICE_NOT_STOPPED"));
        state.setState("{\"zram\":{\"poolGeneration\":\"none\"},\"reclaim\":{\"backend\":\"swap\",\"generation\":\"disk-1\"}}");
        assertTrue(MemoryRepository.backendSwitchRefusal("swap", "zram", state, now).startsWith("SWAP_DISK_ALREADY_CONFIGURED"));
        state.setState("{\"reclaim\":{\"reasons\":[\"SWAP_DISK_IO_ERROR\"]}}");
        assertTrue(MemoryRepository.backendSwitchRefusal("swap", "zram", state, now).startsWith("SWAP_DISK_ALREADY_CONFIGURED"));
        state.setState("{\"zram\":{\"poolGeneration\":\"none\"},\"reclaim\":{\"backend\":\"zram\"}}");
        assertNull(MemoryRepository.backendSwitchRefusal("swap", "zram", state, now));
        state.setState("{\"zram\":{\"poolGeneration\":\"none\"}}");
        assertNull(MemoryRepository.backendSwitchRefusal("swap", "zram", state, now));
        // Without a current observation neither side is proven.
        state.setLastSampleTime(now - java.util.concurrent.TimeUnit.DAYS.toMillis(1));
        assertNotNull(MemoryRepository.backendSwitchRefusal("swap", "zram", state, now));
        assertNotNull(MemoryRepository.backendSwitchRefusal("zram", "swap", null, now));
    }

    @Before public void setup() throws Exception {
        // The product's woven persist advice requires a registry even for entities
        // with no encrypted fields. Keep that advice active with an empty test registry.
        Class<?> aspect = Class.forName("org.zstack.core.aspect.EncryptColumnAspect");
        encryptAspect = aspect.getMethod("aspectOf").invoke(null);
        registryField = aspect.getDeclaredField("pluginRegistry"); registryField.setAccessible(true);
        previousRegistry = registryField.get(encryptAspect);
        registryField.set(encryptAspect, Proxy.newProxyInstance(PluginRegistry.class.getClassLoader(),
                new Class<?>[]{PluginRegistry.class}, (proxy, method, args) -> Collections.emptyList()));
        java.lang.reflect.Method metadataInit = org.zstack.core.db.EntityMetadata.class.getDeclaredMethod("staticInit");
        metadataInit.setAccessible(true); metadataInit.invoke(null);
        stored = new MemoryStateVO(); stored.setHostUuid("host1"); stored.setStatus(MemoryRepository.SUCCEEDED);
        stored.setDesiredRevision(3); stored.setAppliedRevision(3L); stored.setControl("active");
        stored.setDesired("{\"control\":\"active\",\"ksm\":{\"enabled\":true},\"zram\":{},\"writeback\":{}}");
        Query stateInsert = (Query) Proxy.newProxyInstance(Query.class.getClassLoader(), new Class<?>[]{Query.class},
                (proxy, method, args) -> "setParameter".equals(method.getName()) ? proxy
                        : "executeUpdate".equals(method.getName()) ? 1 : null);
        em = (EntityManager) Proxy.newProxyInstance(EntityManager.class.getClassLoader(),
                new Class<?>[]{EntityManager.class}, (proxy, method, args) -> {
                    if ("createNativeQuery".equals(method.getName())) {
                        return stateInsert;
                    }
                    if ("find".equals(method.getName())) {
                        if (args[0] == MemoryStateVO.class) {
                            if (args.length >= 3 && pauseOnLock) {
                                stored.setControl("paused");
                                pauseOnLock = false;
                            }
                            return stored;
                        }
                        return args[0] == HostMemoryStateVO.class ? publicState : null;
                    }
                    if ("persist".equals(method.getName())) {
                        if (args[0] instanceof HostMemoryStateVO) {
                            publicState = (HostMemoryStateVO) args[0];
                        } else if (args[0] instanceof MemoryTaskVO) {
                            persistedTasks.add((MemoryTaskVO) args[0]);
                        }
                    }
                    return null;
                });
        repository = new MemoryRepository() {
            @Override List<MemoryTaskVO> waitingTasks(String host, long throughRevision) { return waiting; }
            @Override protected <T> T transaction(Function<EntityManager, T> function) { return function.apply(em); }
        };
        Field evtf = MemoryRepository.class.getDeclaredField("evtf"); evtf.setAccessible(true);
        evtf.set(repository, Proxy.newProxyInstance(EventFacade.class.getClassLoader(), new Class<?>[]{EventFacade.class},
                (proxy, method, args) -> {
                    if ("fire".equals(method.getName())) {
                        if (failingFire) {
                            throw new IllegalStateException("event bus stopped");
                        }
                        fired.add(args[1]);
                    }
                    return null;
                }));
    }

    @Test public void batchConfigLookupMayConsumeResolvedVmIds() throws Exception {
        Field facade = MemoryRepository.class.getDeclaredField("rcf");
        facade.setAccessible(true);
        facade.set(repository, Proxy.newProxyInstance(ResourceConfigFacade.class.getClassLoader(),
                new Class<?>[]{ResourceConfigFacade.class}, (proxy, method, args) -> {
                    List<?> pending = (List<?>) args[1];
                    pending.removeAll(Arrays.asList("vm1", "vm2"));
                    Map<String, Boolean> values = new HashMap<>();
                    values.put("vm1", true);
                    values.put("vm2", false);
                    return values;
                }));
        List<String> requested = Collections.unmodifiableList(Arrays.asList("vm1", "vm2", "missing"));
        Map<String, String> modes = repository.vmReclaimModes(requested);
        assertEquals("auto", modes.get("vm1"));
        assertEquals("deny", modes.get("vm2"));
        assertFalse(modes.containsKey("missing"));
    }

    @After public void restore() throws Exception {
        registryField.set(encryptAspect, previousRegistry);
    }

    @Test public void anAgentAcknowledgementWithoutTheRequestedSwapBackendIsAFailedAttempt() {
        stored.setDesiredRevision(4);
        stored.setDesired("{\"control\":\"active\",\"reclaim\":{\"backend\":\"swap\"}}");
        repository.record("host1", 4, ksmSample(4, "active"));
        assertEquals(MemoryRepository.CONVERGING, stored.getStatus());
        assertEquals(Long.valueOf(3), stored.getAppliedRevision());
        assertEquals(1, stored.getFailures());
        assertEquals("SWAP_DISK_NOT_ENABLED", stored.getReason());
        for (int i = 1; i < MemoryRepository.FAILURES_BEFORE_FAILED; i++) {
            repository.record("host1", 4, ksmSample(4, "active"));
        }
        assertEquals("an older Agent that never enables the swap disk ends the tasks", MemoryRepository.FAILED, stored.getStatus());
    }

    @Test public void anApplyReplyOlderThanTheStoredSampleDoesNotConfirmTheGeneration() {
        stored.setDesiredRevision(4);
        MemoryAgentResponse reply = ksmSample(4, "active");
        long sampled = ((Number) reply.state.get("sampleTime")).longValue();
        stored.setState("{\"sampleTime\":" + (sampled + 1000) + "}");
        stored.setStatus(MemoryRepository.CONVERGING);
        repository.record("host1", 4, reply);
        assertEquals(Long.valueOf(3), stored.getAppliedRevision());
        assertEquals(MemoryRepository.CONVERGING, stored.getStatus());
    }

    private static MemoryAgentResponse ksmSample(long generation, String tunedState) {
        MemoryAgentResponse response = new MemoryAgentResponse();
        response.setSuccess(true); response.status = MemoryRepository.SUCCEEDED;
        Map<String, Object> state = new LinkedHashMap<>();
        state.put("sampleTime", System.currentTimeMillis()); state.put("control", "active");
        state.put("appliedGeneration", generation);
        Map<String, Object> ksm = new LinkedHashMap<>();
        ksm.put("enabled", "active".equals(tunedState) ? Boolean.TRUE : null);
        ksm.put("serviceState", "active"); ksm.put("tunedServiceState", tunedState);
        state.put("ksm", ksm);
        response.state = state;
        return response;
    }

    private void useDefaultGlobalConfigs() throws Exception {
        GlobalConfigFacade facade = mock(GlobalConfigFacade.class);
        Map<String, GlobalConfig> global = new HashMap<>();
        for (MemoryStandardField field : MemoryStandardField.values()) {
            if (!field.allows(MemoryStandardField.Scope.GLOBAL)) {
                continue;
            }
            String value = field.config().getDefaultValue();
            GlobalConfig config = mock(GlobalConfig.class);
            when(config.value()).thenReturn(value);
            when(config.getDefaultValue()).thenReturn(value);
            global.put(GlobalConfig.produceIdentity(field.category(), field.configName()), config);
        }
        when(facade.getAllConfig()).thenReturn(global);
        Field gcf = MemoryRepository.class.getDeclaredField("gcf");
        gcf.setAccessible(true);
        gcf.set(repository, facade);
    }

    @Test public void configurationPlanRechecksPauseAfterAcquiringHostLock() throws Exception {
        stored.setControl("drained");
        stored.setDesired("{\"control\":\"drained\",\"ksm\":{},\"zram\":{},\"writeback\":{}}");
        pauseOnLock = true;

        useDefaultGlobalConfigs();

        Q hostType = mock(Q.class, RETURNS_SELF);
        when(hostType.findValue()).thenReturn(org.zstack.kvm.KVMConstant.KVM_HYPERVISOR_TYPE);
        Q hostCluster = mock(Q.class, RETURNS_SELF);
        when(hostCluster.findValue()).thenReturn(null);
        Q overrides = mock(Q.class, RETURNS_SELF);
        when(overrides.list()).thenReturn(Collections.singletonList(
                resourceOverride("host1", MemoryStandardField.ZRAM_ENABLED, "true")));

        try (MockedStatic<Q> queries = mockStatic(Q.class, withSettings().mockMaker(MockMakers.INLINE))) {
            queries.when(() -> Q.New(HostVO.class)).thenReturn(hostType, hostCluster, hostCluster,
                    hostType, hostCluster, hostCluster);
            queries.when(() -> Q.New(ResourceConfigVO.class)).thenReturn(overrides);

            repository.planConfiguration("host1", MemoryStandardConfigurationCoordinator.ZramChange.REENABLED,
                    "system:standard-config", MemoryRepository.License.VALID);
            assertEquals("pause committed as the locked state is read", "paused", stored.getControl());
            assertEquals("configure", persistedTasks.get(0).getAction());
            Map<?, ?> pausedDesired = org.zstack.utils.gson.JSONObjectUtil.toObject(stored.getDesired(), LinkedHashMap.class);
            assertEquals("paused", pausedDesired.get("control"));

            // With no intervening pause, a still-drained Host resumes through the same path.
            stored.setControl("drained");
            stored.setDesired("{\"control\":\"drained\",\"ksm\":{},\"zram\":{},\"writeback\":{}}");
            repository.planConfiguration("host1", MemoryStandardConfigurationCoordinator.ZramChange.REENABLED,
                    "system:standard-config", MemoryRepository.License.VALID);
        }

        assertEquals("drained Host resumes when the locked state still allows it", "active", stored.getControl());
        assertEquals("resume", persistedTasks.get(1).getAction());
    }

    @Test public void theWritebackDiskOfAHostReclaimingToASwapDiskIsReleasedWhateverItsZramSettingsSay() throws Exception {
        useDefaultGlobalConfigs();
        ResourceConfigVO zram = resourceOverride("host1", MemoryStandardField.ZRAM_ENABLED, "true");
        ResourceConfigVO writeback = resourceOverride("host1", MemoryStandardField.WRITEBACK_ENABLED, "true");
        ResourceConfigVO swap = resourceOverride("host1", MemoryStandardField.RECLAIM_BACKEND, "swap");
        Q hostCluster = mock(Q.class, RETURNS_SELF);
        Q overrides = mock(Q.class, RETURNS_SELF);
        when(overrides.list()).thenReturn(Arrays.asList(zram, writeback), Arrays.asList(zram, writeback, swap));

        try (MockedStatic<Q> queries = mockStatic(Q.class, withSettings().mockMaker(MockMakers.INLINE))) {
            queries.when(() -> Q.New(HostVO.class)).thenReturn(hostCluster);
            queries.when(() -> Q.New(ResourceConfigVO.class)).thenReturn(overrides);

            assertEquals("ZRAM_ENABLED", repository.backendReleaseRefusal("host1"));
            assertNull(repository.backendReleaseRefusal("host1"));
        }
    }

    @Test public void aDrainThatLostDataFailsAtOnceAndAskingAgainIsANewRequest() throws Exception {
        useDefaultGlobalConfigs();
        Q hostType = mock(Q.class, RETURNS_SELF);
        when(hostType.findValue()).thenReturn(org.zstack.kvm.KVMConstant.KVM_HYPERVISOR_TYPE);
        Q hostCluster = mock(Q.class, RETURNS_SELF);
        when(hostCluster.findValue()).thenReturn(null);
        Q overrides = mock(Q.class, RETURNS_SELF);
        when(overrides.list()).thenReturn(Collections.emptyList());

        try (MockedStatic<Q> queries = mockStatic(Q.class, withSettings().mockMaker(MockMakers.INLINE))) {
            queries.when(() -> Q.New(HostVO.class)).thenReturn(hostType, hostCluster, hostType, hostCluster, hostType, hostCluster);
            queries.when(() -> Q.New(ResourceConfigVO.class)).thenReturn(overrides);

            assertEquals(4, drain());
            waiting.add(persistedTasks.get(0));
            repository.record("host1", 4, zramSample(MemoryRepository.FAILED, "DRAIN_BACKEND_READ_FAILED", "inactive", "drained"));
            assertEquals(MemoryRepository.FAILED, stored.getStatus());
            assertEquals(MemoryRepository.FAILED, waiting.remove(0).getStatus());
            assertEquals(1, fired.size());
            assertEquals("DRAIN_BACKEND_READ_FAILED", ((MemoryTaskFailureEvent) fired.get(0)).getReason());
            // The Host answers the same for the whole generation; it is drained for the next one.
            assertEquals(5, drain());

            // Any other failure is retried, and asking again sends the same generation.
            for (int i = 0; i < MemoryRepository.FAILURES_BEFORE_FAILED; i++) {
                assertEquals(MemoryRepository.CONVERGING, stored.getStatus());
                repository.record("host1", 5, zramSample(MemoryRepository.FAILED, "DRAIN_FAILED", "inactive", "stopped"));
            }
            assertEquals(MemoryRepository.FAILED, stored.getStatus());
            assertEquals(5, drain());
        }
    }

    private long drain() {
        return repository.plan("host1", "drained", "drain", "admin", MemoryRepository.License.VALID,
                MemoryRepository.Origin.OPERATOR).generation;
    }

    @Test public void aStoredCapacityPairAboveTheEnvelopeIsRefusedBeforeDelivery() {
        long memory = 16L << 30;
        // Values that each passed the API check alone, as a plan stores and pending() reads them back.
        Map<?, ?> invalid = org.zstack.utils.gson.JSONObjectUtil.toObject(
                "{\"zram\":{\"logicalCapacityBytes\":4294967296,\"ramLimitBytes\":5368709120}}", LinkedHashMap.class);
        String refusal = MemoryRepository.capacityRefusal(invalid, memory);
        assertNotNull(refusal);
        assertTrue(refusal, refusal.contains(MemoryStandardField.ZRAM_RAM_LIMIT.path()));
        Map<?, ?> valid = org.zstack.utils.gson.JSONObjectUtil.toObject(
                "{\"zram\":{\"logicalCapacityBytes\":12884901888,\"ramLimitBytes\":5368709120}}", LinkedHashMap.class);
        assertNull(MemoryRepository.capacityRefusal(valid, memory));
        assertNull("an unlicensed plan sends no capacity", MemoryRepository.capacityRefusal(
                Collections.singletonMap("zram", Collections.singletonMap("enabled", false)), memory));
    }

    @Test public void globalCapacityChangeDoesNotValidateAnUnchangedHostButStillValidatesInheritors() throws Exception {
        GlobalConfigFacade facade = mock(GlobalConfigFacade.class);
        GlobalConfig ramLimit = mock(GlobalConfig.class);
        when(ramLimit.value()).thenReturn("5368709120");
        when(facade.getAllConfig()).thenReturn(Collections.singletonMap(
                MemoryStandardField.ZRAM_RAM_LIMIT.config().getIdentity(), ramLimit));
        Field gcf = MemoryRepository.class.getDeclaredField("gcf");
        gcf.setAccessible(true);
        gcf.set(repository, facade);

        Q hostTargets = mock(Q.class, RETURNS_SELF);
        when(hostTargets.listValues()).thenReturn(Arrays.asList("host-a", "host-b"));
        Q hostRows = mock(Q.class, RETURNS_SELF);
        List<Tuple> members = Arrays.asList(hostRow("host-a", "cluster"), hostRow("host-b", "cluster"));
        when(hostRows.listTuple()).thenReturn(members);
        Q capacities = mock(Q.class, RETURNS_SELF);
        Q overrides = mock(Q.class, RETURNS_SELF);
        ResourceConfigVO hostLogical = resourceOverride("host-a", MemoryStandardField.ZRAM_LOGICAL_CAPACITY, "4294967296");
        ResourceConfigVO hostRamLimit = resourceOverride("host-a", MemoryStandardField.ZRAM_RAM_LIMIT, "5368709120");
        when(overrides.list()).thenReturn(Arrays.asList(hostLogical, hostRamLimit));

        try (MockedStatic<Q> queries = mockStatic(Q.class, withSettings().mockMaker(MockMakers.INLINE))) {
            queries.when(() -> Q.New(HostVO.class)).thenReturn(hostTargets, hostRows, hostTargets, hostRows);
            queries.when(() -> Q.New(HostCapacityVO.class)).thenReturn(capacities);
            queries.when(() -> Q.New(ResourceConfigVO.class)).thenReturn(overrides);

            assertNull(repository.standardChangeRefusal(MemoryStandardField.ZRAM_LOGICAL_CAPACITY,
                    null, "10737418240"));
            assertTrue(repository.standardChangeRefusal(MemoryStandardField.ZRAM_LOGICAL_CAPACITY,
                    null, "2147483648").contains("on Host host-b"));
        }
    }

    @Test public void failingRunningTasksRefreshesLastOperationTimeInTheBulkUpdate() {
        UpdateQuery query = mock(UpdateQuery.class, RETURNS_SELF);
        long before = System.currentTimeMillis();

        try (MockedStatic<SQL> sql = mockStatic(SQL.class, withSettings().mockMaker(MockMakers.INLINE))) {
            sql.when(() -> SQL.New(MemoryTaskVO.class)).thenReturn(query);
            repository.failRunningTasks(Collections.singletonList("task1"), "failure");
        }

        long after = System.currentTimeMillis();
        verify(query).in(MemoryTaskVO_.uuid, Collections.singletonList("task1"));
        verify(query).eq(MemoryTaskVO_.status, MemoryRepository.RUNNING);
        verify(query).set(MemoryTaskVO_.status, MemoryRepository.FAILED);
        verify(query).set(MemoryTaskVO_.reason, "failure");
        verify(query).set(eq(MemoryTaskVO_.lastOpDate), argThat(value -> value instanceof Timestamp
                && ((Timestamp) value).getTime() >= before && ((Timestamp) value).getTime() <= after));
        verify(query).update();
    }

    @Test public void aFutureObservationIsNotFreshOrOfferedForDrain() {
        stored.setDesired("{\"control\":\"active\",\"ksm\":{\"enabled\":false},\"zram\":{\"enabled\":true}}");
        stored.setLastSampleTime(System.currentTimeMillis() + 60000);
        stored.setState("{\"control\":\"active\",\"zram\":{\"serviceState\":\"active\","
                + "\"poolGeneration\":\"pool-1\",\"efficiencyEnabled\":true}}");

        assertTrue(repository.refreshHostState(em, stored, null));

        assertEquals("Unknown", publicState.getFeatureState());
        assertFalse(publicState.getAllowedActions().contains("drain"));
    }

    @Test public void aLostWritebackDiskIsTheReasonOfAnAppliedHost() {
        stored.setDesired("{\"control\":\"active\",\"ksm\":{\"enabled\":false},\"zram\":{\"enabled\":true},"
                + "\"writeback\":{\"enabled\":true}}");
        stored.setLastSampleTime(System.currentTimeMillis());
        String sample = "{\"control\":\"active\",\"zram\":{\"serviceState\":\"active\",\"poolGeneration\":\"pool-1\","
                + "\"efficiencyEnabled\":true,\"mode\":\"reclaim\",\"status\":{\"backend_resource\":{"
                + "\"resource_uuid\":\"0123456789abcdef0123456789abcdef\",\"state\":\"%s\"%s}}}}";
        stored.setState(String.format(sample, "ACTIVE", ""));
        assertTrue(repository.refreshHostState(em, stored, null));
        assertNull(publicState.getReason());

        stored.setState(String.format(sample, "UNKNOWN", ",\"reason\":\"BACKEND_IDENTITY_NOT_CONFIRMED\""));
        assertTrue(repository.refreshHostState(em, stored, publicState));
        assertEquals("Applied", publicState.getStatus());
        assertEquals("BACKEND_IDENTITY_NOT_CONFIRMED", publicState.getReason());

        // Turning writeback off does not bring back the pages on the lost disk.
        stored.setDesired(stored.getDesired().replace("\"writeback\":{\"enabled\":true}", "\"writeback\":{\"enabled\":false}"));
        assertTrue(repository.refreshHostState(em, stored, publicState));
        assertEquals("BACKEND_IDENTITY_NOT_CONFIRMED", publicState.getReason());
    }

    @Test public void theHostStateShowsWhatColdPageDirectMigrationTheHostCanDo() {
        stored.setDesired("{\"control\":\"active\",\"ksm\":{\"enabled\":false},\"zram\":{\"enabled\":true}}");
        stored.setLastSampleTime(System.currentTimeMillis());
        stored.setState("{\"control\":\"active\",\"zram\":{\"serviceState\":\"active\",\"poolGeneration\":\"pool-1\","
                + "\"efficiencyEnabled\":true,\"mode\":\"reclaim\"},\"capabilities\":{\"swapDirect\":{\"supported\":false,"
                + "\"sourceRead\":true,\"targetInstall\":false,\"targetReasonCode\":\"SWAP_DIRECT_KERNEL_ABI_UNSUPPORTED\","
                + "\"backend\":\"zram\",\"protocol\":2,\"bootId\":\"boot\",\"poolGeneration\":\"pool-1\"}}}");

        assertTrue(repository.refreshHostState(em, stored, null));

        Map<?, ?> capability = HostMemoryStateInventory.valueOf(publicState).getSwapDirectCapability();
        assertEquals(Boolean.TRUE, capability.get("sourceRead"));
        assertEquals(Boolean.FALSE, capability.get("targetInstall"));
        assertEquals("SWAP_DIRECT_KERNEL_ABI_UNSUPPORTED", capability.get("targetReasonCode"));
        assertEquals("zram", capability.get("backend"));
        assertEquals("the protocol version stays an integer", "2", String.valueOf(capability.get("protocol")));
        assertFalse("only the summary is shown, not the Agent's identities", capability.containsKey("poolGeneration"));

        stored.setState("{\"control\":\"active\"}");
        assertTrue(repository.refreshHostState(em, stored, null));
        assertNull("an Agent that reports no capability shows it as unknown",
                HostMemoryStateInventory.valueOf(publicState).getSwapDirectCapability());
    }

    @Test public void aHostWithItsReclaimBackendOffShowsNoColdPageDirectMigration() {
        stored.setDesired("{\"control\":\"active\",\"ksm\":{\"enabled\":false},\"zram\":{\"enabled\":false}}");
        stored.setLastSampleTime(System.currentTimeMillis());
        stored.setState("{\"control\":\"active\",\"zram\":{\"serviceState\":\"active\",\"poolGeneration\":\"pool-1\","
                + "\"efficiencyEnabled\":true,\"mode\":\"reclaim\"},"
                + "\"capabilities\":{\"swapDirect\":{\"sourceRead\":true,\"targetInstall\":true,"
                + "\"backend\":\"zram\",\"protocol\":2,\"bootId\":\"boot\",\"poolGeneration\":\"pool-1\"}}}");

        assertTrue(repository.refreshHostState(em, stored, null));

        Map<?, ?> capability = HostMemoryStateInventory.valueOf(publicState).getSwapDirectCapability();
        assertEquals("the pool kept after ZRAM was turned off is not a backend in use",
                Boolean.FALSE, capability.get("sourceRead"));
        assertEquals(MemoryLifecycleHooks.RECLAIM_BACKEND_UNAVAILABLE, capability.get("sourceReasonCode"));
        assertEquals(Boolean.FALSE, capability.get("targetInstall"));
        assertEquals(MemoryLifecycleHooks.RECLAIM_BACKEND_UNAVAILABLE, capability.get("targetReasonCode"));
    }

    @Test public void aHostSetToASwapDiskItDoesNotUseShowsTheSwapBackendAsUnavailable() {
        stored.setDesired("{\"reclaim\":{\"backend\":\"swap\"},\"control\":\"active\",\"ksm\":{\"enabled\":true},\"zram\":{}}");
        stored.setLastSampleTime(System.currentTimeMillis());
        // Its swap disk was released: the Agent reports the ZRAM pool, which the Host does not have either.
        stored.setState("{\"control\":\"drained\",\"zram\":{\"serviceState\":\"inactive\",\"poolGeneration\":\"none\"},"
                + "\"capabilities\":{\"swapDirect\":{\"supported\":false,\"sourceRead\":false,\"targetInstall\":false,"
                + "\"reasonCode\":\"SWAP_DIRECT_POOL_IDENTITY_CHANGED\",\"sourceReasonCode\":\"SWAP_DIRECT_POOL_IDENTITY_CHANGED\","
                + "\"targetReasonCode\":\"SWAP_DIRECT_POOL_IDENTITY_CHANGED\",\"backend\":\"zram\",\"bootId\":\"boot\","
                + "\"poolGeneration\":\"none\"}}}");

        assertTrue(repository.refreshHostState(em, stored, null));

        Map<?, ?> capability = HostMemoryStateInventory.valueOf(publicState).getSwapDirectCapability();
        assertEquals("swap", capability.get("backend"));
        assertEquals(Boolean.FALSE, capability.get("sourceRead"));
        assertEquals(Boolean.FALSE, capability.get("targetInstall"));
        for (String reason : Arrays.asList("reasonCode", "sourceReasonCode", "targetReasonCode")) {
            assertEquals(MemoryLifecycleHooks.RECLAIM_BACKEND_UNAVAILABLE, capability.get(reason));
        }

        stored.setState("{\"control\":\"drained\",\"reclaim\":{\"backend\":\"swap\",\"generation\":\"disk-1\"},"
                + "\"capabilities\":{\"swapDirect\":{\"sourceRead\":true,\"targetInstall\":true,\"backend\":\"swap\","
                + "\"protocol\":2,\"bootId\":\"boot\",\"backendGeneration\":\"disk-1\"}}}");
        assertTrue(repository.refreshHostState(em, stored, publicState));
        capability = HostMemoryStateInventory.valueOf(publicState).getSwapDirectCapability();
        assertEquals("the swap disk in use is shown as the Agent reports it", Boolean.TRUE, capability.get("sourceRead"));
        assertEquals(Boolean.TRUE, capability.get("targetInstall"));
        assertFalse(capability.containsKey("reasonCode"));
    }

    @Test public void aHostUsingItsSwapDiskIsNotShownDrainedWhileTheLicenseIsMissing() {
        // A configuration made without a license names no reclaim backend.
        stored.setDesired("{\"control\":\"active\",\"ksm\":{\"enabled\":false},\"zram\":{\"enabled\":false}}");
        stored.setLastSampleTime(System.currentTimeMillis());
        String sample = "{\"control\":\"drained\",\"ksm\":{\"enabled\":false},\"reclaim\":%s,"
                + "\"zram\":{\"serviceState\":\"inactive\",\"poolGeneration\":\"none\"}}";
        stored.setState(String.format(sample, "{\"backend\":\"swap\",\"generation\":\"disk-1\"}"));

        assertTrue(repository.refreshHostState(em, stored, null));

        assertEquals("Active", publicState.getFeatureState());
        assertEquals("Disabled", publicState.getZramState());
        assertEquals(Collections.singletonList("query"), publicState.getAllowedActions());

        stored.setState(String.format(sample, "{\"reasons\":[\"SWAP_DISK_IO_ERROR\"]}"));
        assertTrue(repository.refreshHostState(em, stored, publicState));
        assertEquals("a faulty disk does not make the Host a drained one", "Disabled", publicState.getFeatureState());

        // The same Host without a swap disk was drained.
        stored.setState(String.format(sample, "{\"backend\":\"zram\"}"));
        assertTrue(repository.refreshHostState(em, stored, publicState));
        assertEquals("Drained", publicState.getFeatureState());
        assertEquals(Arrays.asList("query", "resume"), publicState.getAllowedActions());
    }

    @Test public void aPausedHostWithASwapDiskIsNotShownDrained() {
        String desired = "{\"control\":\"%s\",\"ksm\":{\"enabled\":true},\"reclaim\":{\"backend\":\"swap\"},\"zram\":{}}";
        String observed = "{\"control\":\"drained\",\"ksm\":{\"enabled\":false},\"reclaim\":%s,"
                + "\"zram\":{\"serviceState\":\"inactive\",\"poolGeneration\":\"none\"}}";
        stored.setLastSampleTime(System.currentTimeMillis());
        stored.setControl("paused");
        stored.setDesired(String.format(desired, "paused"));
        // In use, or with a fault: its data is still there.
        for (String disk : Arrays.asList("{\"backend\":\"swap\",\"generation\":\"disk-1\"}", "{\"reasons\":[\"SWAP_DISK_MISSING\"]}")) {
            stored.setState(String.format(observed, disk));
            repository.refreshHostState(em, stored, publicState);
            assertEquals(disk, "Paused", publicState.getFeatureState());
            assertEquals(Arrays.asList("query", "resume"), publicState.getAllowedActions());
        }

        // The Agent reports ZRAM once the swap disk is disabled: nothing is left.
        stored.setState(String.format(observed, "{\"backend\":\"zram\"}"));
        repository.refreshHostState(em, stored, publicState);
        assertEquals("Drained", publicState.getFeatureState());

        stored.setControl("drained");
        stored.setDesired(String.format(desired, "drained"));
        stored.setState(String.format(observed, "{\"backend\":\"swap\",\"generation\":\"disk-1\"}"));
        repository.refreshHostState(em, stored, publicState);
        assertEquals("Drained", publicState.getFeatureState());
    }

    @Test public void onlyAPausedOrDrainedHostWhoseKsmTheAgentManagesHasItsKsmHeldStopped() {
        stored.setCapabilities("{\"supported\":true,\"ksm\":true}");
        assertFalse("an active Host runs the KSM its configuration asks for", MemoryRepository.ksmHeldStopped(stored));
        for (String control : Arrays.asList("paused", "drained")) {
            stored.setControl(control);
            assertTrue(control, MemoryRepository.ksmHeldStopped(stored));
        }
        stored.setCapabilities("{\"supported\":false,\"reasonCode\":\"UNSUPPORTED_OS_RELEASE\"}");
        assertFalse("the Agent leaves the KSM of such a Host as the platform set it", MemoryRepository.ksmHeldStopped(stored));
        stored.setCapabilities(null);
        assertFalse("a Host not observed yet", MemoryRepository.ksmHeldStopped(stored));
        assertFalse("a Host without memory state", MemoryRepository.ksmHeldStopped(null));
    }

    private static Tuple hostRow(String host, String cluster) {
        Tuple row = mock(Tuple.class);
        when(row.get(0, String.class)).thenReturn(host);
        when(row.get(1, String.class)).thenReturn(cluster);
        return row;
    }

    private static ResourceConfigVO resourceOverride(String host, MemoryStandardField field, String value) {
        ResourceConfigVO row = new ResourceConfigVO();
        row.setResourceUuid(host);
        row.setCategory(field.category());
        row.setName(field.configName());
        row.setValue(value);
        return row;
    }

    @Test public void aTaskRenumberedAfterHostRejoinStillEmitsItsFailure() {
        MemoryTaskVO task = new MemoryTaskVO();
        task.setUuid("task1"); task.setHostUuid("host1"); task.setAction("Configure");
        task.setStatus(MemoryRepository.CONVERGING); task.setDesiredRevision(3);
        waiting.add(task);
        MemoryAgentResponse stale = new MemoryAgentResponse();
        stale.reasonCode = "STALE_GENERATION"; stale.acceptedGeneration = 8L;
        repository.record("host1", 3, stale);
        assertEquals(9, stored.getDesiredRevision());
        assertEquals(9, task.getDesiredRevision());
        for (int i = 0; i < 4; i++) {
            repository.record("host1", 9, null);
        }
        assertTrue(fired.isEmpty());
        repository.record("host1", 9, null);
        assertEquals(MemoryRepository.FAILED, task.getStatus());
        assertEquals(1, fired.size());
        MemoryTaskFailureEvent event = (MemoryTaskFailureEvent) fired.get(0);
        assertEquals(task.getUuid(), event.getTaskUuid());
        assertEquals("AGENT_UNREACHABLE", event.getReason());
    }

    @Test public void retryDelayIsCappedAtTenMinutes() {
        assertEquals(30000, MemoryRepository.retryDelay(1));
        assertEquals(60000, MemoryRepository.retryDelay(2));
        assertEquals(480000, MemoryRepository.retryDelay(5));
        assertEquals(600000, MemoryRepository.retryDelay(6));
        assertEquals(600000, MemoryRepository.retryDelay(40));
    }

    @Test public void backendPreparationDoesNotReplaceAnExplicitPause() {
        assertFalse(MemoryRepository.shouldResumeAfterBackendPreparation("paused", MemoryRepository.ZramExpectation.RUNNING));
        assertFalse(MemoryRepository.shouldResumeAfterBackendPreparation("drained", MemoryRepository.ZramExpectation.NONE));
        assertTrue(MemoryRepository.shouldResumeAfterBackendPreparation("drained", MemoryRepository.ZramExpectation.RUNNING));
    }

    @Test public void anEnabledSwapDiskResumesOnlyADrainedHostThatReclaimsToIt() {
        assertTrue(MemoryRepository.shouldResumeAfterSwapDiskPreparation("drained", "swap"));
        assertFalse(MemoryRepository.shouldResumeAfterSwapDiskPreparation("paused", "swap"));
        assertFalse(MemoryRepository.shouldResumeAfterSwapDiskPreparation("active", "swap"));
        assertFalse(MemoryRepository.shouldResumeAfterSwapDiskPreparation("drained", "zram"));
        assertFalse(MemoryRepository.shouldResumeAfterSwapDiskPreparation("drained", null));
    }

    @Test public void aDrainedHostWithoutAPoolHeldPausedHasNotDrifted() {
        Map<String, Object> desired = Collections.singletonMap("control", "drained");
        Map<String, Object> observed = new LinkedHashMap<>();
        observed.put("control", "paused");
        observed.put("zram", Collections.singletonMap("status",
                Collections.singletonMap("host_zram", Collections.singletonMap("pool_generation", ""))));
        assertFalse("a Host without a pool is held paused; there is nothing to drain",
                MemoryRepository.drifted(desired, observed));
        observed.put("zram", Collections.singletonMap("status",
                Collections.singletonMap("host_zram", Collections.singletonMap("pool_generation", "pool"))));
        assertTrue("a paused Host with a pool has not drained it", MemoryRepository.drifted(desired, observed));
        observed.put("control", "active");
        observed.remove("zram");
        assertTrue(MemoryRepository.drifted(desired, observed));
    }

    @Test public void anUnreadableStoredConfigurationIsShownAndPlannedAgain() {
        assertEquals(Collections.emptyMap(), MemoryRepository.storedDesired(new MemoryStateVO()));
        stored.setDesired("{broken");
        assertNull("an unreadable configuration is not read as an empty one", MemoryRepository.storedDesired(stored));
        assertFalse("the caller plans the Host again", repository.refreshHostState(em, stored, null));
        assertEquals(MemoryRepository.CONVERGING, publicState.getStatus());
        assertEquals(MemoryRepository.CONFIGURATION_UNREADABLE, publicState.getReason());
    }

    @Test public void aBatchRefreshLocksTheHostStatesBeforeItReadsThePublicRows() {
        List<String> calls = new ArrayList<>();
        EntityManager batch = (EntityManager) Proxy.newProxyInstance(EntityManager.class.getClassLoader(),
                new Class<?>[]{EntityManager.class}, (proxy, method, args) -> {
                    if ("persist".equals(method.getName()) && args[0] instanceof HostMemoryStateVO) {
                        publicState = (HostMemoryStateVO) args[0];
                        return null;
                    }
                    if (!"createQuery".equals(method.getName())) {
                        return null;
                    }
                    String jpql = (String) args[0];
                    Class<?> entity = (Class<?>) args[1];
                    return Proxy.newProxyInstance(javax.persistence.TypedQuery.class.getClassLoader(),
                            new Class<?>[]{javax.persistence.TypedQuery.class}, (query, call, values) -> {
                                if ("setLockMode".equals(call.getName())) {
                                    calls.add("lock " + entity.getSimpleName() + " " + values[0]);
                                } else if ("getResultList".equals(call.getName())) {
                                    calls.add("read " + entity.getSimpleName()
                                            + (jpql.contains("order by s.hostUuid") ? " in Host order" : ""));
                                    // A result committed while the batch waited for the lock is what the batch reads.
                                    return entity == MemoryStateVO.class ? Collections.singletonList(stored)
                                            : Collections.emptyList();
                                }
                                return query;
                            });
                });

        assertEquals(Collections.emptyList(), repository.refreshHostStates(batch, Collections.singletonList("host1")));
        assertEquals(Arrays.asList("lock MemoryStateVO PESSIMISTIC_WRITE", "read MemoryStateVO in Host order",
                "read HostMemoryStateVO"), calls);
        assertEquals("Applied", publicState.getStatus());
    }

    @Test public void anUnreadableObservationIsShownAsUnknownWithItsReason() {
        stored.setState("{broken"); stored.setLastSampleTime(System.currentTimeMillis());
        assertTrue(repository.refreshHostState(em, stored, null));
        assertEquals("Unknown", publicState.getFeatureState());
        assertEquals(MemoryRepository.OBSERVATION_UNREADABLE, publicState.getReason());
    }

    @Test public void anApplyReplyWithoutASampleKeepsTheLastSampleAndItsTime() {
        repository.observe("host1", ksmSample(3, "active"));
        String sample = stored.getState();
        Long sampledAt = stored.getLastSampleTime();
        MemoryAgentResponse reply = new MemoryAgentResponse();
        reply.setSuccess(true); reply.status = MemoryRepository.CONVERGING; reply.reasonCode = "APPLYING";
        // The Agent could not observe the Host after applying; its reply names only why.
        reply.state = new LinkedHashMap<>(Collections.singletonMap("reason", "service status unavailable"));
        repository.record("host1", 3, reply);
        assertEquals("a reply without a sample keeps the last one", sample, stored.getState());
        assertEquals("and the time it was taken", sampledAt, stored.getLastSampleTime());
        assertEquals("the reply still counts for the configuration", MemoryRepository.CONVERGING, stored.getStatus());
    }

    @Test public void aHostClockTenSecondsAheadDoesNotSuppressServiceAlertsOrMakeTheStateUnknown() {
        long receiveTime = System.currentTimeMillis();
        MemoryAgentResponse response = ksmSample(3, "failed");
        response.state.put("sampleTime", receiveTime + 10000);
        ((Map<String, Object>) response.state.get("ksm")).put("enabled", true);

        repository.observe("host1", response);

        assertEquals(1, fired.size());
        assertEquals(Long.valueOf(receiveTime + 10000), MemoryObservationRules.exactLong(
                MemoryObservationRules.readJson(stored.getState(), LinkedHashMap.class, "test observation").get("sampleTime")));
        assertNotNull(stored.getLastSampleTime());
        assertTrue(Math.abs(stored.getLastSampleTime() - receiveTime) < 5000);
        assertEquals(stored.getLastSampleTime(), publicState.getLastObservedAt());
        assertEquals("Active", publicState.getFeatureState());
    }

    @Test public void aHostClockTwoMinutesBehindDoesNotSuppressServiceAlertsOrMakeTheStateUnknown() {
        long receiveTime = System.currentTimeMillis();
        MemoryAgentResponse response = ksmSample(3, "failed");
        response.state.put("sampleTime", receiveTime - 120000);
        ((Map<String, Object>) response.state.get("ksm")).put("enabled", true);

        repository.observe("host1", response);

        assertEquals(1, fired.size());
        assertTrue(Math.abs(stored.getLastSampleTime() - receiveTime) < 5000);
        assertEquals(stored.getLastSampleTime(), publicState.getLastObservedAt());
        assertEquals("Active", publicState.getFeatureState());
    }

    @Test public void aVmKilledWhileTheHostWasOutOfMemoryIsReportedOnce() {
        List<?> kill = Collections.singletonList(Collections.singletonMap("vmUuid", "vm-1"));
        // Out of memory the Host first reads neither its kernel log nor its control, then only the log.
        Object[][] samples = {{"active", new ArrayList<>()}, {"unknown", null}, {"unknown", kill}, {"active", kill}};
        for (Object[] sample : samples) {
            MemoryAgentResponse response = ksmSample(3, "active");
            response.state.put("bootId", "boot-1");
            response.state.put("control", sample[0]);
            response.state.put("oomKilledVms", sample[1]);
            repository.observe("host1", response);
        }
        assertEquals(1, fired.size());
    }

    private static final String ZRAM_WANTED =
            "{\"control\":\"active\",\"ksm\":{},\"zram\":{\"enabled\":true},\"writeback\":{\"enabled\":true}}";

    private static MemoryAgentResponse zramSample(String status, String reason, String unit, String control) {
        MemoryAgentResponse response = ksmSample(3, "active");
        response.setSuccess(!MemoryRepository.FAILED.equals(status)); response.status = status; response.reasonCode = reason;
        response.state.put("control", control);
        response.state.put("zram", Collections.singletonMap("serviceState", unit));
        return response;
    }

    @Test public void aZramServiceThatDoesNotStartAfterARebootIsReportedOnce() {
        stored.setDesired(ZRAM_WANTED);
        // Until its writeback disk is prepared the service refuses to start at this boot: not a failure.
        repository.observe("host1", zramSample(MemoryRepository.SUCCEEDED, null, "failed", "unknown"));
        repository.record("host1", 3, zramSample(MemoryRepository.CONVERGING, "BACKEND_PREPARING", "inactive", "stopped"));
        assertEquals(0, fired.size());
        repository.record("host1", 3, zramSample(MemoryRepository.FAILED, "MEMORY_SERVICE_START_FAILED", "failed", "stopped"));
        repository.observe("host1", zramSample(MemoryRepository.SUCCEEDED, null, "failed", "stopped"));
        assertEquals(1, fired.size());
    }

    @Test public void aHostGivenUpWithoutTheZramServiceItWantsIsReportedWithTheReason() {
        // The service runs; a Host that reclaims to a swap disk keeps it stopped; a writeback disk is missing after a reboot.
        String[][] hosts = {{ZRAM_WANTED, "active"}, {ZRAM_WANTED.replace("\"ksm\"", "\"reclaim\":{\"backend\":\"swap\"},\"ksm\""),
                "inactive"}, {ZRAM_WANTED, "failed"}};
        for (String[] host : hosts) {
            stored.setDesired(host[0]); stored.setFailures(0);
            for (int i = 0; i < MemoryRepository.FAILURES_BEFORE_FAILED; i++) {
                assertEquals(0, fired.size());
                repository.record("host1", 3, zramSample(MemoryRepository.FAILED, "REBOOT_BACKEND_NOT_ELIGIBLE", host[1], "unknown"));
            }
            assertEquals(MemoryRepository.FAILED, stored.getStatus());
        }
        assertEquals(1, fired.size());
        assertEquals("REBOOT_BACKEND_NOT_ELIGIBLE",
                ((MemoryCanonicalEvents.HostMemoryOptimizationServiceStateChangedData) fired.get(0)).getReason());
    }

    @Test public void theFirstNewSampleReplacesAlegacyHostClockValueWithManagementReceiveTime() {
        long oldHostSample = System.currentTimeMillis() - 120000;
        stored.setState("{\"bootId\":\"same-boot\",\"sampleTime\":" + oldHostSample + "}");
        stored.setLastSampleTime(oldHostSample);
        MemoryAgentResponse response = ksmSample(3, "active");
        response.state.put("bootId", "same-boot");
        response.state.put("sampleTime", oldHostSample + 1);
        long receiveTime = System.currentTimeMillis();

        repository.observe("host1", response);

        assertTrue(stored.getLastSampleTime() >= receiveTime);
        assertEquals(Long.valueOf(oldHostSample + 1),
                MemoryObservationRules.exactLong(MemoryObservationRules.readJson(
                        stored.getState(), LinkedHashMap.class, "test observation").get("sampleTime")));
        assertEquals(stored.getLastSampleTime(), publicState.getLastObservedAt());
    }

    @Test public void aReplyFromTheBootBeforeARebootDoesNotReplaceTheNewBootsSample() {
        // Generation 4 was being applied when the Host rebooted; the new boot has not applied it.
        stored.setDesiredRevision(4); stored.setStatus(MemoryRepository.CONVERGING);
        MemoryAgentResponse newBoot = ksmSample(3, "active");
        newBoot.state.put("bootId", "new-boot");
        repository.observe("host1", newBoot);
        String sample = stored.getState();
        Long sampledAt = stored.getLastSampleTime();
        MemoryAgentResponse late = ksmSample(4, "active");
        late.state.put("bootId", "old-boot"); late.state.put("sampleTime", sampledAt - 205229);
        repository.record("host1", 4, late);
        assertEquals("the new boot's sample stays", sample, stored.getState());
        assertEquals("its time does not go back", sampledAt, stored.getLastSampleTime());
        assertEquals("generation 4 is sent to the new boot again", MemoryRepository.CONVERGING, stored.getStatus());
        assertEquals(Long.valueOf(3), stored.getAppliedRevision());
    }

    @Test public void anOldBootsReplyStampedAfterTheNewBootsSampleIsStillDropped() {
        stored.setDesiredRevision(4); stored.setStatus(MemoryRepository.CONVERGING);
        MemoryAgentResponse oldBoot = ksmSample(3, "active");
        oldBoot.state.put("bootId", "old-boot"); oldBoot.state.put("sampleTime", 200L);
        repository.observe("host1", oldBoot);
        MemoryAgentResponse newBoot = ksmSample(3, "active");
        newBoot.state.put("bootId", "new-boot"); newBoot.state.put("sampleTime", 100L);
        repository.observe("host1", newBoot);
        String sample = stored.getState();

        // Generation 4 finished in the old boot; its reply arrives last with the old boot's later clock.
        MemoryAgentResponse late = ksmSample(4, "active");
        late.state.put("bootId", "old-boot"); late.state.put("sampleTime", 300L);
        repository.record("host1", 4, late);

        assertEquals("the new boot's sample stays", sample, stored.getState());
        assertEquals("generation 4 is sent to the new boot again", MemoryRepository.CONVERGING, stored.getStatus());
        assertEquals(Long.valueOf(3), stored.getAppliedRevision());
    }

    @Test public void aNewBootWhoseClockWentBackReplacesTheOldBootsSample() {
        MemoryAgentResponse oldBoot = ksmSample(3, "active");
        oldBoot.state.put("bootId", "old-boot");
        repository.observe("host1", oldBoot);
        long oldSampleTime = (Long) oldBoot.state.get("sampleTime");
        stored.setDesiredRevision(4); stored.setStatus(MemoryRepository.CONVERGING);

        MemoryAgentResponse newBoot = ksmSample(3, "active");
        newBoot.state.put("bootId", "new-boot"); newBoot.state.put("sampleTime", oldSampleTime - 3600000);
        assertTrue("the read-only sample of the new boot is not ordered by the reset clock",
                repository.observe("host1", newBoot));
        assertEquals("new-boot", MemoryObservationRules.readJson(stored.getState(), LinkedHashMap.class,
                "test observation").get("bootId"));

        MemoryAgentResponse applying = ksmSample(4, "active");
        applying.status = MemoryRepository.CONVERGING; applying.reasonCode = "APPLYING";
        applying.state.put("bootId", "new-boot"); applying.state.put("sampleTime", oldSampleTime - 3500000);
        repository.record("host1", 4, applying);
        assertEquals("the new boot's apply reply is not taken for the old boot's", "APPLYING", stored.getReason());
        assertEquals(Long.valueOf(oldSampleTime - 3500000), MemoryObservationRules.exactLong(MemoryObservationRules.readJson(
                stored.getState(), LinkedHashMap.class, "test observation").get("sampleTime")));

        MemoryAgentResponse sameBootStale = ksmSample(4, "active");
        sameBootStale.state.put("bootId", "new-boot"); sameBootStale.state.put("sampleTime", oldSampleTime - 3550000);
        assertFalse("samples of one boot are still ordered by its clock", repository.observe("host1", sameBootStale));
    }

    @Test public void aStaleSampleCannotDriftAnAlreadyAppliedHost() {
        stored.setDesired("{\"control\":\"active\",\"ksm\":{\"enabled\":true},\"zram\":{\"enabled\":true}}");
        MemoryAgentResponse current = ksmSample(3, "active");
        current.state.put("sampleTime", 200L);
        Map<String, Object> currentZram = new LinkedHashMap<>();
        currentZram.put("serviceState", "active"); currentZram.put("efficiencyEnabled", true);
        current.state.put("zram", currentZram);
        assertTrue("an ordered current sample may refresh capabilities", repository.observe("host1", current));
        assertEquals(MemoryRepository.SUCCEEDED, stored.getStatus());
        String state = stored.getState();
        Long sampledAt = stored.getLastSampleTime();

        MemoryAgentResponse stale = ksmSample(3, "active");
        stale.state.put("sampleTime", 100L);
        Map<String, Object> oldZram = new LinkedHashMap<>();
        oldZram.put("serviceState", "stopped"); oldZram.put("efficiencyEnabled", false);
        stale.state.put("zram", oldZram);
        assertFalse("a rejected old sample must not refresh capability tags", repository.observe("host1", stale));

        assertEquals("the late sample is not stored", state, stored.getState());
        assertEquals("the sample clock does not move backward", sampledAt, stored.getLastSampleTime());
        assertEquals("an old stopped-service sample cannot schedule a resend", MemoryRepository.SUCCEEDED, stored.getStatus());
    }

    @Test public void aLegacySuccessfulObservationWithoutSampleTimeMayStillRefreshCapabilities() {
        MemoryAgentResponse response = new MemoryAgentResponse();
        response.setSuccess(true); response.status = MemoryRepository.SUCCEEDED;
        Map<String, Object> capabilities = new LinkedHashMap<>();
        capabilities.put("supported", true); capabilities.put("zram", true);
        response.state = new LinkedHashMap<>(); response.state.put("capabilities", capabilities);

        assertTrue("the legacy response has no ordering token but remains valid for capability tags",
                repository.observe("host1", response));
        assertNull("a legacy response does not replace the ordered observation", stored.getState());
    }

    @Test public void anEventThatCannotBeFiredReachesTheCallerAndKeepsTheSample() {
        repository.observe("host1", ksmSample(3, "active"));
        failingFire = true;
        try {
            repository.observe("host1", ksmSample(3, "failed"));
            fail("an event that cannot be fired is an error for the caller");
        } catch (IllegalStateException expected) {
            assertTrue(stored.getState().contains("\"tunedServiceState\":\"failed\""));
        }
    }
}
