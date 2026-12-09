package org.zstack.plugin.netprobe;

import org.junit.Test;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

public class TestInUseReason {
    @Test
    public void namesTheTasksAndCountsTheRest() {
        assertEquals("the probe tasks a, b exist; delete them first",
                NetProbeManager.inUseReason(Arrays.asList("a", "b"), 2));

        List<String> names = new ArrayList<>();
        for (int i = 0; i < 10; i++) {
            names.add("t" + i);
        }
        String reason = NetProbeManager.inUseReason(names, 12);
        assertTrue(reason, reason.endsWith("t9 and 2 more exist; delete them first"));
    }
}
