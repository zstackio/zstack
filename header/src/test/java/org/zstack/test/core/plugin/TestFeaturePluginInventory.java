package org.zstack.test.core.plugin;

import org.junit.Test;
import org.zstack.header.core.external.plugin.FeaturePluginInventory;

import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

public class TestFeaturePluginInventory {
    private static FeaturePluginInventory record(String status) {
        FeaturePluginInventory r = new FeaturePluginInventory();
        r.setStatus(status);
        return r;
    }

    @Test
    public void aRecordTheNodeCouldNotLayOutIsAFailure() {
        assertTrue(record(FeaturePluginInventory.STATUS_FAILED).notLaidOut());
        assertTrue(record(FeaturePluginInventory.STATUS_INCOMPATIBLE).notLaidOut());
        assertFalse(record(null).notLaidOut());
        assertFalse(record(FeaturePluginInventory.STATUS_LOADED).notLaidOut());
        // fetched from another management node when this one starts
        assertFalse(record(FeaturePluginInventory.STATUS_PACKAGE_MISSING).notLaidOut());
        assertFalse(record(FeaturePluginInventory.STATUS_PENDING_RESTART).notLaidOut());
        assertFalse(record(FeaturePluginInventory.STATUS_UNLICENSED).notLaidOut());
    }
}
