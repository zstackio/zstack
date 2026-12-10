package org.zstack.kvm;

import org.junit.Test;

import java.util.Map;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

public class TestKvmFeaturePluginAgentDeployer {
    @Test
    public void aPushIsDoneOnlyWhenThePushedVersionRuns() {
        assertNull(KvmFeaturePluginAgentDeployer.stateOf(true, "Loaded"));
        // a removal answers no status
        assertNull(KvmFeaturePluginAgentDeployer.stateOf(true, null));
        assertEquals("Refused", KvmFeaturePluginAgentDeployer.stateOf(false, "Incompatible"));
        // an agent of the earlier behavior answered success for a refusal
        assertEquals("Refused", KvmFeaturePluginAgentDeployer.stateOf(true, "Incompatible"));
        assertEquals("Failed", KvmFeaturePluginAgentDeployer.stateOf(false, "Failed"));
        // not delivered: the host could not take the archive, or did not answer
        assertEquals("Waiting", KvmFeaturePluginAgentDeployer.stateOf(false, null));
    }

    @Test
    public void onlyAPushNotDeliveredReconnectsTheHost() {
        assertTrue(KvmFeaturePluginAgentDeployer.reconnects("Waiting"));
        // a reconnect cannot make the host accept the plugin, and its playbook replaces the version it still runs
        assertFalse(KvmFeaturePluginAgentDeployer.reconnects("Refused"));
        assertFalse(KvmFeaturePluginAgentDeployer.reconnects("Failed"));
        assertFalse(KvmFeaturePluginAgentDeployer.reconnects(null));
    }

    @Test
    public void marksOfBothFormsAreRead() {
        // the earlier form, still written for a host that waits for its connection
        Map<String, String> mark = KvmFeaturePluginAgentDeployer.readMark("featurePlugin::deploying::net-probe");
        assertEquals("net-probe", mark.get("pluginId"));
        assertEquals("Waiting", mark.get("state"));
        assertNull(mark.get("reason"));

        String tag = KvmFeaturePluginAgentDeployer.markTag("net-probe", "Refused", "1.0.0",
                "requires {contract} >=1.1 :: not 1.0");
        assertEquals("featurePlugin::deploying::net-probe::Refused::1.0.0::requires {contract} >=1.1 :: not 1.0", tag);
        mark = KvmFeaturePluginAgentDeployer.readMark(tag);
        assertEquals("net-probe", mark.get("pluginId"));
        assertEquals("Refused", mark.get("state"));
        assertEquals("1.0.0", mark.get("version"));
        assertEquals("requires {contract} >=1.1 :: not 1.0", mark.get("reason"));

        // a host that runs nothing of the plugin
        mark = KvmFeaturePluginAgentDeployer.readMark(KvmFeaturePluginAgentDeployer.markTag("p", "Failed", null, "boom"));
        assertEquals("p", mark.get("pluginId"));
        assertEquals("Failed", mark.get("state"));
        assertNull(mark.get("version"));
        assertEquals("boom", mark.get("reason"));

        assertNull(KvmFeaturePluginAgentDeployer.readMark("featurePlugin::other::p"));
    }

    @Test
    public void aLongReasonIsCut() {
        StringBuilder reason = new StringBuilder();
        for (int i = 0; i < 2000; i++) {
            reason.append('x');
        }
        Map<String, String> mark = KvmFeaturePluginAgentDeployer.readMark(
                KvmFeaturePluginAgentDeployer.markTag("p", "Failed", null, reason.toString()));
        assertEquals(KvmFeaturePluginAgentDeployer.MAX_REASON, mark.get("reason").length());
        assertTrue(mark.get("reason").endsWith("..."));
        // no reason given
        assertEquals("", KvmFeaturePluginAgentDeployer.readMark(
                KvmFeaturePluginAgentDeployer.markTag("p", "Refused", null, null)).get("reason"));
    }
}
