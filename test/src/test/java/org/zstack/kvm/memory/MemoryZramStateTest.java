package org.zstack.kvm.memory;

import org.junit.Test;

import java.util.*;

import static org.junit.Assert.*;

/** The Host's ZRAM state on its own, apart from KSM and from configuration delivery. */
public class MemoryZramStateTest {
    private static Map<String, Object> zramWanted() {
        return desired(Collections.singletonMap("enabled", true));
    }

    private static Map<String, Object> zramOff() {
        return desired(Collections.singletonMap("enabled", false));
    }

    private static Map<String, Object> desired(Map<String, Object> zram) {
        Map<String, Object> desired = new LinkedHashMap<>();
        desired.put("zram", zram);
        desired.put("ksm", Collections.singletonMap("enabled", true));
        return desired;
    }

    /** A Host reclaiming with ZRAM: service active, pool built, reclaim mode, reclaim on, KSM merging. */
    private static Map<String, Object> reclaiming() {
        Map<String, Object> zram = new LinkedHashMap<>();
        zram.put("serviceState", "active");
        zram.put("poolGeneration", "pool");
        zram.put("mode", "reclaim");
        zram.put("efficiencyEnabled", true);
        Map<String, Object> observed = new LinkedHashMap<>();
        observed.put("control", "active");
        observed.put("capabilities", new LinkedHashMap<>(Collections.singletonMap("zram", true)));
        observed.put("ksm", Collections.singletonMap("enabled", true));
        observed.put("zram", zram);
        return observed;
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> zram(Map<String, Object> observed) { return (Map<String, Object>) observed.get("zram"); }

    private static String state(Map<String, Object> observed, Map<String, Object> desired, String status) {
        return MemoryRepository.zramState(observed, desired, status);
    }

    @Test public void aHostReclaimingWithZramIsActive() {
        assertEquals("Active", state(reclaiming(), zramWanted(), "Applied"));
    }

    @Test public void aHostReclaimingToASwapDiskHasZramDisabled() {
        Map<String, Object> disk = zramWanted();
        disk.put("reclaim", Collections.singletonMap("backend", "swap"));
        assertEquals("Disabled", state(reclaiming(), disk, "Applied"));
        Map<String, Object> noZram = reclaiming();
        ((Map<String, Object>) noZram.get("capabilities")).put("zram", false);
        assertEquals("a swap-disk Host does not use ZRAM, even where ZRAM cannot run", "Disabled",
                state(noZram, disk, "Applied"));
        noZram.put("reclaim", Collections.singletonMap("backend", "swap"));
        assertEquals("without a license only the observation names the swap disk", "Disabled",
                state(noZram, zramOff(), "Applied"));
    }

    @Test public void onlyKsmWorkingIsNotZramActive() {
        // KSM keeps the Host's overall feature state Active while ZRAM is off.
        Map<String, Object> observed = reclaiming();
        zram(observed).put("efficiencyEnabled", false);
        assertEquals("Active", MemoryRepository.featureState(observed, MemoryRepository.ZramExpectation.NONE, false));
        assertEquals("Disabled", state(observed, zramOff(), "Applied"));
    }

    @Test public void aHostThatCannotRunZramIsUnsupportedWhateverItsConfiguration() {
        Map<String, Object> observed = reclaiming();
        ((Map<String, Object>) observed.get("capabilities")).put("zram", false);
        assertEquals("Unsupported", state(observed, zramWanted(), "Applied"));
        assertEquals("Unsupported", state(observed, zramOff(), "Applied"));
        Map<String, Object> whole = new LinkedHashMap<>(Collections.singletonMap("capabilities",
                Collections.singletonMap("supported", false)));
        assertEquals("a Host unsupported as a whole", "Unsupported", state(whole, zramWanted(), "Applied"));
    }

    @Test public void aFailedDeliveryOfAWantedZramIsFailed() {
        assertEquals("Failed", state(reclaiming(), zramWanted(), "Failed"));
        assertEquals("a failure does not concern a ZRAM that is off", "Disabled", state(reclaiming(), zramOff(), "Failed"));
    }

    @Test public void withoutAnObservationOrAConfigurationTheStateIsUnknown() {
        assertEquals("Unknown", state(Collections.emptyMap(), zramWanted(), "Applied"));
        assertEquals("Unknown", state(reclaiming(), null, "Converging"));
        Map<String, Object> stopped = reclaiming();
        zram(stopped).put("serviceState", "inactive");
        assertEquals("a wanted ZRAM whose service is not running", "Unknown", state(stopped, zramWanted(), "Applied"));
    }

    @Test public void drainedAndPausedFollowTheObservedControl() {
        Map<String, Object> observed = reclaiming();
        observed.put("control", "drained");
        zram(observed).put("serviceState", "inactive");
        assertEquals("Drained", state(observed, zramWanted(), "Applied"));
        observed = reclaiming();
        observed.put("control", "paused");
        assertEquals("Paused", state(observed, zramWanted(), "Applied"));
    }

    @Test public void aWantedZramWaitingForItsPoolIsPreparing() {
        Map<String, Object> observed = reclaiming();
        zram(observed).put("poolGeneration", null);
        assertEquals("Preparing", state(observed, zramWanted(), "Converging"));
        zram(observed).put("poolGeneration", "none");
        assertEquals("Preparing", state(observed, zramWanted(), "Converging"));
    }

    @Test public void aPoolThatDoesNotReclaimIsInactive() {
        Map<String, Object> observed = reclaiming();
        zram(observed).put("mode", "observe");
        assertEquals("Inactive", state(observed, zramWanted(), "Applied"));
        observed = reclaiming();
        zram(observed).put("efficiencyEnabled", false);
        assertEquals("Inactive", state(observed, zramWanted(), "Applied"));
    }
}
