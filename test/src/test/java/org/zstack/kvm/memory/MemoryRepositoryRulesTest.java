package org.zstack.kvm.memory;

import org.junit.After;
import org.junit.Before;
import org.junit.Test;
import org.zstack.core.cloudbus.EventFacade;
import org.zstack.core.componentloader.PluginRegistry;

import javax.persistence.EntityManager;
import java.lang.reflect.Field;
import java.lang.reflect.Proxy;
import java.util.*;
import java.util.function.Function;

import static org.junit.Assert.*;

/**
 * The repository rules that a running management node cannot be driven into: stored data that cannot be
 * read, a lost first insert and an event bus that fails. Database behavior is covered by the Groovy cases.
 */
public class MemoryRepositoryRulesTest {
    private MemoryStateVO stored;
    private HostMemoryStateVO publicState;
    private boolean failingFire;
    private final List<Object> fired = new ArrayList<>();
    private final List<MemoryTaskVO> waiting = new ArrayList<>();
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
        em = (EntityManager) Proxy.newProxyInstance(EntityManager.class.getClassLoader(),
                new Class<?>[]{EntityManager.class}, (proxy, method, args) -> {
                    if ("find".equals(method.getName())) {
                        return args[0] == MemoryStateVO.class ? stored : args[0] == HostMemoryStateVO.class ? publicState : null;
                    }
                    if ("persist".equals(method.getName()) && args[0] instanceof HostMemoryStateVO) {
                        publicState = (HostMemoryStateVO) args[0];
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

    @After public void restore() throws Exception {
        registryField.set(encryptAspect, previousRegistry);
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
