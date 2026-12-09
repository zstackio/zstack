package org.zstack.plugin.netprobe;

import org.junit.Test;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;

import static org.junit.Assert.assertEquals;

public class TestInUseReason {
    private static List<String> names(int n) {
        List<String> names = new ArrayList<>();
        for (int i = 0; i < n; i++) {
            names.add("t" + i);
        }
        return names;
    }

    private static final String TEN = "\"t0\", \"t1\", \"t2\", \"t3\", \"t4\", \"t5\", \"t6\", \"t7\", \"t8\", \"t9\"";

    @Test
    public void namesTheTasksAndCountsTheRest() {
        assertEquals("the probe tasks \"a\", \"b\" exist; delete them first",
                NetProbeManager.inUseReason(Arrays.asList("a", "b"), 2));
        assertEquals("the probe tasks " + TEN + " exist; delete them first",
                NetProbeManager.inUseReason(names(10), 10));
        assertEquals("the probe tasks " + TEN + " and 1 more exist; delete them first",
                NetProbeManager.inUseReason(names(10), 11));
        assertEquals("the probe tasks " + TEN + " and 2 more exist; delete them first",
                NetProbeManager.inUseReason(names(10), 12));
    }

    @Test
    public void countsWhatIsNotShown() {
        // the names and the count are two queries: tasks may be added or deleted in between
        assertEquals("the probe tasks \"a\", \"b\" and 3 more exist; delete them first",
                NetProbeManager.inUseReason(Arrays.asList("a", "b"), 5));
        assertEquals("the probe tasks " + TEN + " and 1 more exist; delete them first",
                NetProbeManager.inUseReason(names(12), 11));
    }

    @Test
    public void quotesAndShortensNames() {
        assertEquals("the probe tasks \"a, b\", \"c\" exist; delete them first",
                NetProbeManager.inUseReason(Arrays.asList("a, b", "c"), 2));
        String longName = String.join("", Collections.nCopies(255, "x"));
        String shown = String.join("", Collections.nCopies(64, "x")) + "...";
        assertEquals("the probe tasks \"" + shown + "\" exist; delete them first",
                NetProbeManager.inUseReason(Collections.singletonList(longName), 1));
    }
}
