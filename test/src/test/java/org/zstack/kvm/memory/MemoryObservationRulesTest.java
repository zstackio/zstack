package org.zstack.kvm.memory;

import org.junit.Test;
import org.zstack.utils.gson.JSONObjectUtil;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;
import java.time.OffsetDateTime;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNull;

public class MemoryObservationRulesTest {
    private static MemoryStateVO desired(String json) {
        MemoryStateVO state = new MemoryStateVO(); state.setHostUuid("host"); state.setDesired(json); return state;
    }

    private static final String KSM_ENABLED = "{\"control\":\"active\",\"ksm\":{\"enabled\":true}}";
    private static final String FAILED_KSM = "{\"ksm\":{\"serviceState\":\"failed\",\"tunedServiceState\":\"active\"}}";

    @Test public void serviceEventsReportChangesNotEverySample() {
        long now = System.currentTimeMillis();
        MemoryStateVO policy = desired(KSM_ENABLED);
        MemoryAgentResponse response = serviceObservation(now);
        Map<String, Object> ksm = new LinkedHashMap<>();
        ksm.put("serviceState", "failed"); ksm.put("tunedServiceState", "active");
        response.state.put("ksm", ksm);
        // Every 30 seconds the same sample arrives again; only the change is an event.
        assertEquals(0, MemoryObservationRules.serviceEvents("host", response, policy, FAILED_KSM, now).size());
        ksm.put("serviceState", "active");
        assertEquals(0, MemoryObservationRules.serviceEvents("host", response, policy,
                "{\"ksm\":{\"serviceState\":\"active\",\"tunedServiceState\":\"active\"}}", now).size());
    }

    @Test public void aFailedHotMemoryObserverIsAServiceEventOnlyWhereItIsEnabled() {
        long now = System.currentTimeMillis();
        MemoryAgentResponse response = serviceObservation(now);
        Map<String, Object> observer = new LinkedHashMap<>();
        observer.put("serviceState", "failed");
        response.state.put("hotMemory", observer);
        MemoryStateVO enabled = desired("{\"control\":\"active\",\"hotMemory\":{\"enabled\":true}}");
        assertEquals("hot-memory", MemoryObservationRules.serviceEvents("host", response, enabled, null, now).get(0).getService());
        assertEquals("Failed", MemoryObservationRules.serviceEvents("host", response, enabled, null, now).get(0).getStatus());
        assertEquals(0, MemoryObservationRules.serviceEvents("host", response, enabled,
                "{\"hotMemory\":{\"serviceState\":\"failed\"}}", now).size());
        observer.put("serviceState", "active");
        assertEquals("Recovered", MemoryObservationRules.serviceEvents("host", response, enabled,
                "{\"hotMemory\":{\"serviceState\":\"failed\"}}", now).get(0).getStatus());
        // Seen starting before it runs again, it has recovered all the same.
        assertEquals("Recovered", MemoryObservationRules.serviceEvents("host", response, enabled,
                "{\"hotMemory\":{\"serviceState\":\"activating\"}}", now).get(0).getStatus());
        // A Host without the observer, or with the statistics off, reports nothing.
        observer.put("serviceState", "absent");
        assertEquals(0, MemoryObservationRules.serviceEvents("host", response, enabled, null, now).size());
        observer.put("serviceState", "failed");
        assertEquals(0, MemoryObservationRules.serviceEvents("host", response,
                desired("{\"control\":\"active\",\"hotMemory\":{\"enabled\":false}}"), null, now).size());
    }

    private static String swapEvents(MemoryAgentResponse response, MemoryStateVO policy, String previous, long now) {
        return MemoryObservationRules.serviceEvents("host", response, policy, previous, now).stream()
                .map(event -> event.getService() + " " + event.getStatus() + " " + event.getReason())
                .collect(java.util.stream.Collectors.joining(";"));
    }

    @Test public void aSwapDiskFaultIsReportedOnceAndRecoversWhenTheDiskServesAgain() {
        long now = System.currentTimeMillis();
        MemoryAgentResponse response = serviceObservation(now);
        MemoryStateVO swap = desired("{\"control\":\"active\",\"reclaim\":{\"backend\":\"swap\"}}");
        String active = "{\"reclaim\":{\"backend\":\"swap\"}}";
        String fault = "{\"reclaim\":{\"reasons\":[\"SWAP_DISK_IO_ERROR\"]}}";
        response.state.put("reclaim", JSONObjectUtil.toObject("{\"reasons\":[\"SWAP_DISK_IO_ERROR\"]}", LinkedHashMap.class));
        assertEquals("swap-disk Failed SWAP_DISK_IO_ERROR", swapEvents(response, swap, active, now));
        assertEquals("", swapEvents(response, swap, fault, now));
        assertEquals("", swapEvents(response, desired("{\"control\":\"active\",\"reclaim\":{\"backend\":\"zram\"}}"), active, now));
        for (String switching : new String[]{"{\"reasons\":[\"OTHER_SWAP_ACTIVE\"]}", "{\"reasons\":[\"MEMORY_SERVICE_NOT_STOPPED\"]}",
                "{\"reason\":\"SWAP_DISK_OPERATION_IN_PROGRESS\"}"}) {
            response.state.put("reclaim", JSONObjectUtil.toObject(switching, LinkedHashMap.class));
            assertEquals("", swapEvents(response, swap, active, now));
        }
        response.state.put("reclaim", Collections.singletonMap("backend", "swap"));
        assertEquals("swap-disk Recovered SWAP_DISK_ACTIVE", swapEvents(response, swap, fault, now));
        // Replacing the disk is seen between the fault and the recovery.
        assertEquals("swap-disk Recovered SWAP_DISK_ACTIVE", swapEvents(response, swap,
                "{\"reclaim\":{\"reason\":\"SWAP_DISK_OPERATION_IN_PROGRESS\"}}", now));
        assertEquals("", swapEvents(response, swap, active, now));
        // The new disk is enabled while its Host is still drained, where a fault is not reported.
        MemoryStateVO drained = desired("{\"control\":\"drained\",\"reclaim\":{\"backend\":\"swap\"}}");
        assertEquals("swap-disk Recovered SWAP_DISK_ACTIVE", swapEvents(response, drained, "{\"reclaim\":{\"backend\":\"zram\"}}", now));
        response.state.put("reclaim", JSONObjectUtil.toObject("{\"reasons\":[\"SWAP_DISK_IO_ERROR\"]}", LinkedHashMap.class));
        assertEquals("", swapEvents(response, drained, active, now));
    }

    @Test public void aHostReclaimingToItsSwapDiskReportsItsFaultsWhileTheZramServiceIsDrained() {
        long now = System.currentTimeMillis();
        MemoryAgentResponse response = serviceObservation(now);
        response.state.put("control", "drained");
        MemoryStateVO swap = desired("{\"control\":\"active\",\"reclaim\":{\"backend\":\"swap\"},\"zram\":{\"enabled\":false}}");
        String active = "{\"control\":\"drained\",\"reclaim\":{\"backend\":\"swap\"},\"bootId\":\"boot-1\",\"oomKilledVms\":[]}";
        response.state.put("reclaim", JSONObjectUtil.toObject("{\"reasons\":[\"SWAP_DISK_IO_ERROR\"]}", LinkedHashMap.class));
        assertEquals("swap-disk Failed SWAP_DISK_IO_ERROR", swapEvents(response, swap, active, now));
        // A reboot starts the ZRAM service paused; the disk missing since is not reported by a later sample.
        response.state.put("control", "paused");
        assertEquals("swap-disk Failed SWAP_DISK_IO_ERROR", swapEvents(response, swap, active, now));
        response.state.put("control", "drained");
        response.state.put("reclaim", Collections.singletonMap("backend", "swap"));
        response.state.put("bootId", "boot-1");
        response.state.put("oomKilledVms", JSONObjectUtil.toObject("[{\"vmUuid\":\"vm-1\",\"time\":\"10.5\"}]", java.util.ArrayList.class));
        assertEquals("vm-oom Failed VM_KILLED_OUT_OF_MEMORY:vm-1", swapEvents(response, swap, active, now));
        response.state.remove("oomKilledVms");
        response.state.put("reclaim", JSONObjectUtil.toObject("{\"reasons\":[\"SWAP_DISK_IO_ERROR\"]}", LinkedHashMap.class));
        // Without a license the configuration names no backend; the disk still in use is watched as before.
        assertEquals("swap-disk Failed SWAP_DISK_IO_ERROR",
                swapEvents(response, desired("{\"control\":\"active\",\"zram\":{\"enabled\":false}}"), active, now));
        // A paused or drained Host reclaiming to the ZRAM pool stopped its services on purpose.
        response.state.put("ksm", Collections.singletonMap("serviceState", "failed"));
        for (String control : new String[]{"paused", "drained"}) {
            response.state.put("control", control);
            assertEquals("", swapEvents(response,
                    desired("{\"control\":\"active\",\"reclaim\":{\"backend\":\"zram\"},\"ksm\":{\"enabled\":true}}"), active, now));
        }
    }

    @Test public void aDiskMissingFromAnArrayInUseIsReportedOnceUntilTheArrayIsComplete() {
        long now = System.currentTimeMillis();
        MemoryAgentResponse response = serviceObservation(now);
        String complete = "{\"raid1\":{\"degraded\":[]}}", degraded = "{\"raid1\":{\"degraded\":[\"md127\"]}}";
        // The array stays in use on a paused or drained Host.
        for (String control : new String[]{"active", "paused", "drained"}) {
            MemoryStateVO policy = desired("{\"control\":\"" + control + "\"}");
            response.state.put("control", control);
            response.state.put("raid1", JSONObjectUtil.toObject("{\"degraded\":[\"md127\"]}", LinkedHashMap.class));
            assertEquals("disk-raid1 Failed RAID1_DEGRADED:md127", swapEvents(response, policy, complete, now));
            assertEquals("disk-raid1 Failed RAID1_DEGRADED:md127", swapEvents(response, policy, null, now));
            assertEquals("", swapEvents(response, policy, degraded, now));
            response.state.put("raid1", JSONObjectUtil.toObject("{\"degraded\":[]}", LinkedHashMap.class));
            assertEquals("disk-raid1 Recovered RAID1_COMPLETE", swapEvents(response, policy, degraded, now));
            // An array that could not be read in between has recovered all the same.
            assertEquals("disk-raid1 Recovered RAID1_COMPLETE", swapEvents(response, policy, "{}", now));
            assertEquals("", swapEvents(response, policy, complete, now));
            response.state.remove("raid1");
            assertEquals("", swapEvents(response, policy, degraded, now));
        }
    }

    @Test public void eachVmTheKernelKilledIsReportedOnce() {
        long now = System.currentTimeMillis();
        MemoryAgentResponse response = serviceObservation(now);
        MemoryStateVO policy = desired("{\"control\":\"active\"}");
        String first = "{\"vmUuid\":\"vm-1\",\"time\":\"10.5\"}", second = "{\"vmUuid\":\"vm-1\",\"time\":\"99.5\"}";
        response.state.put("bootId", "boot-1");
        response.state.put("oomKilledVms", JSONObjectUtil.toObject("[" + first + "," + second + "]", java.util.ArrayList.class));
        String previous = "{\"bootId\":\"%s\",\"oomKilledVms\":[%s]}";
        assertEquals("vm-oom Failed VM_KILLED_OUT_OF_MEMORY:vm-1",
                swapEvents(response, policy, String.format(previous, "boot-1", first), now));
        assertEquals("", swapEvents(response, policy, String.format(previous, "boot-1", first + "," + second), now));
        assertEquals(2, swapEvents(response, policy, String.format(previous, "boot-0", first), now).split(";").length);
        // A Host out of memory cannot tell its control, but it names the VM.
        response.state.put("control", "unknown");
        assertEquals("vm-oom Failed VM_KILLED_OUT_OF_MEMORY:vm-1",
                swapEvents(response, policy, String.format(previous, "boot-1", first), now));
        // Kills from before the Agent reported them are not new.
        assertEquals("", swapEvents(response, policy, "{\"bootId\":\"boot-1\"}", now));
        assertEquals("", swapEvents(response, policy, null, now));
    }

    @Test public void nativeServiceEventsRequireExplicitFailedOrActiveNotScanningOrUnknown() {
        long now = System.currentTimeMillis();
        MemoryStateVO policy = desired(KSM_ENABLED);
        MemoryAgentResponse response = serviceObservation(now);
        Map<String, Object> ksm = new LinkedHashMap<>();
        response.state.put("ksm", ksm);
        ksm.put("enabled", null); ksm.put("scanning", false);
        ksm.put("serviceState", "failed"); ksm.put("tunedServiceState", "activating");
        assertEquals(1, MemoryObservationRules.serviceEvents("host", response, policy, null, now).size());
        assertEquals("Failed", MemoryObservationRules.serviceEvents("host", response, policy, null, now).get(0).getStatus());
        ksm.put("serviceState", "active");
        assertEquals("Recovered", MemoryObservationRules.serviceEvents("host", response, policy, FAILED_KSM, now).get(0).getStatus());
        for (Object state : new Object[]{null, "inactive", "activating", "deactivating", "unknown"}) {
            ksm.put("serviceState", state);
            assertEquals(0, MemoryObservationRules.serviceEvents("host", response, policy, null, now).size());
        }
        ksm.put("tunedServiceState", "failed");
        assertEquals("ksmtuned", MemoryObservationRules.serviceEvents("host", response, policy, null, now).get(0).getService());
        // The reply to a refused apply tells what its services do as well.
        response.setSuccess(false);
        assertEquals(1, MemoryObservationRules.serviceEvents("host", response, policy, null, now).size());
        response.setSuccess(true);
        for (String json : new String[]{"{\"control\":\"active\",\"ksm\":{\"enabled\":false}}",
                "{\"control\":\"active\",\"ksm\":{}}", "{\"control\":\"paused\",\"ksm\":{\"enabled\":true}}"}) {
            assertEquals(json, 0, MemoryObservationRules.serviceEvents("host", response, desired(json), null, now).size());
        }
        assertEquals(0, MemoryObservationRules.serviceEvents("host", response, null, null, now).size());
    }

    @Test public void serviceEventsUseReceiveTimeAndRejectMissingForeignAndPausedSamples() {
        long now = System.currentTimeMillis();
        MemoryStateVO policy = desired(KSM_ENABLED);
        MemoryAgentResponse response = serviceObservation(now);
        response.state.put("ksm", Collections.singletonMap("serviceState", "failed"));
        assertEquals(1, MemoryObservationRules.serviceEvents("host", response, policy, null, now).size());
        response.state.put("sampleTime", now - MemoryMetricsPresentation.DISPLAY_TTL_MILLIS);
        assertEquals("a slow Host clock does not suppress an alert received now", 1,
                MemoryObservationRules.serviceEvents("host", response, policy, null, now).size());
        response.state.put("sampleTime", now + 6000);
        assertEquals("a fast Host clock does not suppress an alert received now", 1,
                MemoryObservationRules.serviceEvents("host", response, policy, null, now).size());
        response.state.remove("sampleTime");
        assertEquals(0, MemoryObservationRules.serviceEvents("host", response, policy, null, now).size());
        response.state.put("sampleTime", now);
        response.hostUuid = "other-host";
        assertEquals(0, MemoryObservationRules.serviceEvents("host", response, policy, null, now).size());
        response.hostUuid = "host"; response.state.put("control", "paused");
        assertEquals(0, MemoryObservationRules.serviceEvents("host", response, policy, null, now).size());
    }

    @Test public void aCrashedZramServiceIsReportedAlthoughTheHostReportsItStopped() {
        long now = System.currentTimeMillis();
        MemoryStateVO policy = desired("{\"control\":\"active\",\"zram\":{\"enabled\":true}}");
        MemoryAgentResponse response = serviceObservation(now);
        // A crashed service is not drained, so the Host reports its control as stopped.
        response.state.put("control", "stopped");
        response.state.put("zram", Collections.singletonMap("serviceState", "failed"));
        String running = "{\"zram\":{\"serviceState\":\"active\"}}";
        assertEquals(1, MemoryObservationRules.serviceEvents("host", response, policy, running, now).size());
        MemoryCanonicalEvents.HostMemoryOptimizationServiceStateChangedData event =
                MemoryObservationRules.serviceEvents("host", response, policy, running, now).get(0);
        assertEquals("zram", event.getService());
        assertEquals("Failed", event.getStatus());
        // After a reboot with a claimed backend the service stays down until the Agent reclaims the backend;
        // the Host reports its control as unknown, so no failure is reported.
        response.state.put("control", "unknown");
        assertEquals(0, MemoryObservationRules.serviceEvents("host", response, policy, running, now).size());
        response.state.put("control", "stopped");
        // A Host stopped on purpose reports no failure.
        assertEquals(0, MemoryObservationRules.serviceEvents("host", response,
                desired("{\"control\":\"drained\",\"zram\":{\"enabled\":true}}"), running, now).size());
        // The restarted service is recovered as before.
        response.state.put("control", "active");
        response.state.put("zram", Collections.singletonMap("serviceState", "active"));
        assertEquals("Recovered", MemoryObservationRules.serviceEvents("host", response, policy,
                "{\"zram\":{\"serviceState\":\"failed\"}}", now).get(0).getStatus());
    }

    @Test public void writebackFailureDoesNotTreatUnknownFenceOrHistoricalBaselineAsIoFailure() {
        long now = OffsetDateTime.parse("2026-10-13T00:00:00Z").toInstant().toEpochMilli();
        MemoryAgentResponse response = writebackObservation(now);
        MemoryStateVO policy = desired("{\"control\":\"active\",\"zram\":{\"enabled\":true},\"writeback\":{\"enabled\":true}}");
        Map<String, Object> health = new LinkedHashMap<>();
        health.put("state", "DEGRADED"); health.put("reason", "NATIVE_BACKEND_IO_ERROR_BACKOFF");
        health.put("new_io_permitted_by_backend_health", false); status(response).put("backend_health", health);
        assertEquals("Failed", MemoryObservationRules.serviceEvents("host", response, policy, null, now).get(0).getStatus());
        String failed = JSONObjectUtil.toJsonString(response.state);
        // Each further error moves the backoff; the backend is still the same failure.
        health.put("backoff_until", "2026-10-13T00:01:00Z");
        assertEquals(0, MemoryObservationRules.serviceEvents("host", response, policy, failed, now).size());
        health.remove("backoff_until");
        for (String reason : new String[]{"UNKNOWN_OPERATION_NO_REPLAY", "NATIVE_ERROR_BASELINE_RECORDED", "NO_BACKEND"}) {
            health.put("reason", reason);
            assertEquals(0, MemoryObservationRules.serviceEvents("host", response, policy, null, now).size());
        }
        health.put("reason", "NATIVE_BACKEND_IO_ERROR_BACKOFF");
        status(response).put("observed_at", "2020-01-01T00:00:00Z");
        assertEquals(0, MemoryObservationRules.serviceEvents("host", response, policy, null, now).size());
        status(response).put("observed_at", "2026-10-13T00:00:00Z"); status(response).put("resource_authorized", false);
        assertEquals(0, MemoryObservationRules.serviceEvents("host", response, policy, null, now).size());
    }

    @SuppressWarnings("unchecked")
    @Test public void aLostWritebackDiskIsAWritebackFailureReportedOnceAndRecoversWhenServedAgain() {
        long now = OffsetDateTime.parse("2026-10-13T00:00:00Z").toInstant().toEpochMilli();
        MemoryAgentResponse response = writebackObservation(now);
        MemoryStateVO policy = desired("{\"control\":\"active\",\"zram\":{\"enabled\":true},\"writeback\":{\"enabled\":true}}");
        ((Map<String, Object>) response.state.get("zram")).put("serviceState", "active");
        Map<String, Object> backend = new LinkedHashMap<>();
        backend.put("resource_uuid", "0123456789abcdef0123456789abcdef"); backend.put("state", "ACTIVE"); backend.put("active", true);
        status(response).put("backend_resource", backend);
        String active = JSONObjectUtil.toJsonString(response.state);
        assertEquals("", swapEvents(response, policy, active, now));
        // Detached with pages still written back to it: the service can no longer confirm the disk it owns.
        backend.put("state", "UNKNOWN"); backend.put("active", false); backend.put("reason", "BACKEND_IDENTITY_NOT_CONFIRMED");
        assertEquals("zram-writeback Failed BACKEND_IDENTITY_NOT_CONFIRMED", swapEvents(response, policy, active, now));
        String lost = JSONObjectUtil.toJsonString(response.state);
        assertEquals("", swapEvents(response, policy, lost, now));
        assertEquals("", swapEvents(response, desired("{\"control\":\"active\",\"zram\":{\"enabled\":true},"
                + "\"writeback\":{\"enabled\":false}}"), active, now));
        // The same disk serves the pool again.
        backend.put("state", "ACTIVE"); backend.put("active", true); backend.put("reason", null);
        assertEquals("zram-writeback Recovered WRITEBACK_BACKEND_ACTIVE", swapEvents(response, policy, lost, now));
        assertEquals("", swapEvents(response, policy, active, now));
        // Drained and prepared again: recovered once, when the new disk serves the pool.
        response.state.put("control", "drained"); backend.put("state", "PREPARED"); backend.put("active", false);
        assertEquals("", swapEvents(response, policy, lost, now));
        String drained = JSONObjectUtil.toJsonString(response.state);
        response.state.put("control", "active");
        assertEquals("", swapEvents(response, policy, drained, now));
        String prepared = JSONObjectUtil.toJsonString(response.state);
        backend.put("state", "ACTIVE"); backend.put("active", true);
        assertEquals("zram-writeback Recovered WRITEBACK_BACKEND_ACTIVE", swapEvents(response, policy, prepared, now));
        assertEquals("zram-writeback Recovered WRITEBACK_BACKEND_ACTIVE", swapEvents(response, desired(
                "{\"control\":\"active\",\"zram\":{\"enabled\":true},\"writeback\":{\"enabled\":false}}"), prepared, now));
        // A first activation is reported the same way; with no open alarm it clears nothing.
        backend.put("state", "NOT_CONFIGURED"); backend.put("active", false);
        String notConfigured = JSONObjectUtil.toJsonString(response.state);
        assertEquals("a disk not prepared yet is not lost", "", swapEvents(response, policy, active, now));
        backend.put("state", "ACTIVE"); backend.put("active", true);
        assertEquals("zram-writeback Recovered WRITEBACK_BACKEND_ACTIVE", swapEvents(response, policy, notConfigured, now));
    }

    @Test public void writebackAlertsUseHostRelativeNativeAgeUnderFastAndSlowHostClocks() {
        long receiveTime = OffsetDateTime.parse("2026-10-13T00:00:00Z").toInstant().toEpochMilli();
        MemoryStateVO policy = desired("{\"control\":\"active\",\"zram\":{\"enabled\":true},\"writeback\":{\"enabled\":true}}");
        for (long skew : new long[]{10000L, -120000L}) {
            long hostSample = receiveTime + skew;
            MemoryAgentResponse response = writebackObservation(hostSample);
            Map<String, Object> health = new LinkedHashMap<>();
            health.put("state", "DEGRADED"); health.put("reason", "NATIVE_BACKEND_IO_ERROR_BACKOFF");
            health.put("new_io_permitted_by_backend_health", false);
            status(response).put("backend_health", health);
            assertEquals("host skew " + skew + " must not suppress a newly received failure", 1,
                    MemoryObservationRules.serviceEvents("host", response, policy, null, receiveTime).size());
            status(response).put("observed_at", timestamp(hostSample - MemoryMetricsPresentation.DISPLAY_TTL_MILLIS - 1));
            assertEquals("a genuinely stale native sample is still rejected", 0,
                    MemoryObservationRules.serviceEvents("host", response, policy, null, receiveTime).size());
        }
    }

    @Test public void writebackRecoveryRequiresSuccessfulIoAfterBackoffNotIdleOrElapsedTimeAlone() {
        long now = OffsetDateTime.parse("2026-10-13T00:00:00Z").toInstant().toEpochMilli();
        MemoryAgentResponse response = writebackObservation(now);
        MemoryStateVO policy = desired("{\"control\":\"active\",\"zram\":{\"enabled\":true},\"writeback\":{\"enabled\":true}}");
        Map<String, Object> health = new LinkedHashMap<>();
        health.put("state", "READY"); health.put("reason", "BACKOFF_ELAPSED_BOUNDED_IO_PERMITTED");
        health.put("new_io_permitted_by_backend_health", true); health.put("backoff_until", "2026-10-12T23:59:50Z");
        status(response).put("backend_health", health);
        assertEquals(0, MemoryObservationRules.serviceEvents("host", response, policy, null, now).size());
        Map<String, Object> schedule = new LinkedHashMap<>(); schedule.put("pool_generation", "pool-1");
        schedule.put("last_completed_id", "operation-1"); status(response).put("writeback_schedule", schedule);
        Map<String, Object> pool = new LinkedHashMap<>(); pool.put("pool_generation", "pool-1");
        pool.put("quality", "native_host_device"); status(response).put("host_zram", pool);
        Map<String, Object> before = new LinkedHashMap<>(); before.put("quality", "native_host_device");
        before.put("observed_at", "2026-10-12T23:59:51Z");
        before.put("committed_writeback_pages_total", 10L); before.put("read_errors", 1L); before.put("write_errors", 2L);
        Map<String, Object> after = new LinkedHashMap<>(before);
        Map<String, Object> returned = new LinkedHashMap<>(); returned.put("operation_id", "operation-1");
        returned.put("returned_at", "2026-10-12T23:59:52Z"); returned.put("kernel_called", true);
        returned.put("before", before); returned.put("after", after); status(response).put("last_writeback_return", returned);
        assertEquals("idle/no progress is not recovery", 0, MemoryObservationRules.serviceEvents("host", response, policy, null, now).size());
        String idle = JSONObjectUtil.toJsonString(response.state);
        after.put("committed_writeback_pages_total", 11L);
        assertEquals("Recovered", MemoryObservationRules.serviceEvents("host", response, policy, null, now).get(0).getStatus());
        // The backend health stays the same when the first writeback after the backoff succeeds.
        assertEquals("Recovered", MemoryObservationRules.serviceEvents("host", response, policy, idle, now).get(0).getStatus());
        assertEquals(0, MemoryObservationRules.serviceEvents("host", response, policy,
                JSONObjectUtil.toJsonString(response.state), now).size());
        after.put("write_errors", 3L);
        assertEquals(0, MemoryObservationRules.serviceEvents("host", response, policy, null, now).size());
        after.put("write_errors", 2L); returned.put("error", "failed");
        assertEquals(0, MemoryObservationRules.serviceEvents("host", response, policy, null, now).size());
        returned.remove("error"); returned.put("kernel_called", false);
        assertEquals(0, MemoryObservationRules.serviceEvents("host", response, policy, null, now).size());
        returned.put("kernel_called", true); health.put("backoff_until", "2026-10-12T23:59:59Z");
        assertEquals(0, MemoryObservationRules.serviceEvents("host", response, policy, null, now).size());
        health.put("backoff_until", "2026-10-12T23:59:50Z"); schedule.put("pool_generation", "old-pool");
        assertEquals(0, MemoryObservationRules.serviceEvents("host", response, policy, null, now).size());
    }

    private static MemoryAgentResponse serviceObservation(long now) {
        MemoryAgentResponse response = new MemoryAgentResponse(); response.setSuccess(true); response.status = "Succeeded";
        response.state = new LinkedHashMap<>(); response.state.put("sampleTime", now); response.state.put("control", "active");
        return response;
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> status(MemoryAgentResponse response) {
        return (Map<String, Object>) ((Map<String, Object>) response.state.get("zram")).get("status");
    }

    private static MemoryAgentResponse writebackObservation(long now) {
        MemoryAgentResponse response = serviceObservation(now);
        Map<String, Object> status = new LinkedHashMap<>();
        status.put("resource_authorized", true); status.put("observed_at", timestamp(now));
        response.state.put("zram", new LinkedHashMap<>(Collections.singletonMap("status", status)));
        return response;
    }

    private static String timestamp(long value) {
        return OffsetDateTime.ofInstant(java.time.Instant.ofEpochMilli(value), java.time.ZoneOffset.UTC).toString();
    }

    @Test public void exactLongAcceptsOnlyExactIntegersWithoutThrowing() {
        assertEquals(Long.valueOf(-4096), MemoryObservationRules.exactLong(-4096d));
        assertEquals(Long.valueOf(7), MemoryObservationRules.exactLong(7));
        assertEquals(Long.valueOf(9007199254740993L), MemoryObservationRules.exactLong(new java.math.BigInteger("9007199254740993")));
        assertEquals(Long.valueOf(1200), MemoryObservationRules.exactLong(new java.math.BigDecimal("1.2E3")));
        for (Object invalid : java.util.Arrays.<Object>asList(null, "7", 1.5d, Double.NaN, 9007199254740992d,
                new java.math.BigDecimal("1E30"), new java.math.BigDecimal("0.5"))) {
            assertNull("not an exact long: " + invalid, MemoryObservationRules.exactLong(invalid));
        }
        assertNull("an exponent beyond any long", MemoryObservationRules.parseExactLong("1e99999999999"));
    }

    @Test public void epochMillisReadsRfc3339AndRejectsImpossibleTimesWithoutThrowing() {
        assertEquals(Long.valueOf(1791468260720L), MemoryObservationRules.epochMillis("2026-10-08T14:04:20.720910Z"));
        assertEquals(Long.valueOf(1791468260000L), MemoryObservationRules.epochMillis("2026-10-08T22:04:20+08:00"));
        assertEquals(Long.valueOf(1709164800000L), MemoryObservationRules.epochMillis("2024-02-29T00:00:00Z"));
        assertEquals("zero seconds may be left out", Long.valueOf(1800000900000L), MemoryObservationRules.epochMillis("2027-01-15T08:15Z"));
        for (String invalid : java.util.Arrays.asList("2026-02-29T00:00:00Z", "2026-13-01T00:00:00Z", "2026-10-08T24:00:00Z",
                "2026-10-08T14:04:20", "2026-10-08T14:04:20+19:00", "yesterday", "")) {
            assertNull("not an RFC 3339 time: " + invalid, MemoryObservationRules.epochMillis(invalid));
        }
        assertNull(MemoryObservationRules.epochMillis(1791468260720L));
    }

    @Test public void theZramServiceFailingOrRecoveringIsAnEvent() {
        long now = System.currentTimeMillis();
        MemoryStateVO policy = desired("{\"control\":\"active\",\"zram\":{\"enabled\":true}}");
        MemoryAgentResponse response = serviceObservation(now);
        Map<String, Object> zram = new LinkedHashMap<>();
        response.state.put("zram", zram);
        zram.put("serviceState", "failed");
        String active = "{\"zram\":{\"serviceState\":\"active\"}}", failed = "{\"zram\":{\"serviceState\":\"failed\"}}";
        assertEquals(1, MemoryObservationRules.serviceEvents("host", response, policy, active, now).size());
        MemoryCanonicalEvents.HostMemoryOptimizationServiceStateChangedData event =
                MemoryObservationRules.serviceEvents("host", response, policy, active, now).get(0);
        assertEquals("zram", event.getService());
        assertEquals("Failed", event.getStatus());
        assertEquals("SYSTEMD_FAILED", event.getReason());
        assertEquals("the same failed sample again is not another event",
                0, MemoryObservationRules.serviceEvents("host", response, policy, failed, now).size());
        zram.put("serviceState", "active");
        assertEquals("Recovered", MemoryObservationRules.serviceEvents("host", response, policy, failed, now).get(0).getStatus());
        // A service stopped on purpose (drain, ZRAM off) is not a failure.
        zram.put("serviceState", "inactive");
        assertEquals(0, MemoryObservationRules.serviceEvents("host", response, policy, active, now).size());
        zram.put("serviceState", "failed");
        assertEquals("ZRAM off in the configuration", 0, MemoryObservationRules.serviceEvents("host", response,
                desired("{\"control\":\"active\",\"zram\":{\"enabled\":false}}"), active, now).size());
    }

}
