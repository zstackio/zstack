package org.zstack.kvm.memory;

import org.junit.Test;
import static org.junit.Assert.*;

public class MemoryRuntimeSettingsTest {
    @Test public void everyHostIsObservedWithinTheDisplaySampleLifetime() {
        // 100 Hosts every 30 seconds left the Hosts beyond 300 per management node Unknown.
        assertEquals(100, MemoryOptimizationManager.observationBatch(40));
        assertEquals(500, MemoryOptimizationManager.observationBatch(1000));
        assertTrue(2 * 30 * 1000L < MemoryMetricsPresentation.DISPLAY_TTL_MILLIS);
    }
}
