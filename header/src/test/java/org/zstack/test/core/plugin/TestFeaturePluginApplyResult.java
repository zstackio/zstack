package org.zstack.test.core.plugin;

import org.junit.Test;
import org.zstack.header.core.external.plugin.FeaturePluginApplyResult;

import java.time.OffsetDateTime;

import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

public class TestFeaturePluginApplyResult {
    private static final long STARTED = OffsetDateTime.parse("2026-11-13T11:28:41+08:00").toInstant().toEpochMilli();

    private static FeaturePluginApplyResult record(String finishedAt, String step) {
        FeaturePluginApplyResult r = new FeaturePluginApplyResult();
        r.setStartedAt("2026-11-13T11:28:41+0800");
        r.setFinishedAt(finishedAt);
        r.setStep(step);
        return r;
    }

    @Test
    public void runsUntilItFinishes() {
        long now = STARTED + 4 * 60 * 1000;
        assertTrue(record(null, "peer").isRunning(now, 1800));
        assertFalse(record("2026-11-13T11:47:00+0800", null).isRunning(now, 1800));
        assertFalse(record(null, "done").isRunning(now, 1800));
        assertFalse(new FeaturePluginApplyResult().isRunning(now, 1800));
    }

    @Test
    public void aRecordThatNeverFinishedDoesNotBlockForever() {
        assertFalse(record(null, "local").isRunning(STARTED + 31 * 60 * 1000, 1800));
        FeaturePluginApplyResult unreadable = record(null, "peer");
        unreadable.setStartedAt("yesterday");
        assertFalse(unreadable.isRunning(STARTED, 1800));
    }
}
