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

    private static String repeat(char c, int n) {
        StringBuilder b = new StringBuilder();
        for (int i = 0; i < n; i++) {
            b.append(c);
        }
        return b.toString();
    }

    private static boolean storable(String text) {
        // what a utf8 (three-byte) column under STRICT_TRANS_TABLES takes, and no control character
        return text.codePoints().noneMatch(c -> Character.isSupplementaryCodePoint(c) || Character.isISOControl(c)
                || Character.isSurrogate((char) c));
    }

    @Test
    public void aReasonIsStoredAsTheColumnAndTheTagTakeIt() {
        // a plugin's exception text: an emoji and a supplementary CJK character, line breaks, a tab, the separator
        String reason = "RuntimeError('\ud83d\ude42 boom \ud840\udc0b')\nline 2\r\n\tat :: x {version}";
        String tag = KvmFeaturePluginAgentDeployer.markTag("p", "Failed", "1.0.0", reason);
        assertTrue(tag, storable(tag));
        Map<String, String> mark = KvmFeaturePluginAgentDeployer.readMark(tag);
        assertEquals("Failed", mark.get("state"));
        assertEquals("1.0.0", mark.get("version"));
        assertEquals("RuntimeError('\ufffd boom \ufffd') line 2   at :: x {version}", mark.get("reason"));
    }

    @Test
    public void aLongReasonIsCutAfterItIsMadeStorable() {
        String reason = repeat('x', 300) + new String(Character.toChars(0x1F642)) + repeat('y', 4700);
        String tag = KvmFeaturePluginAgentDeployer.markTag("p", "Refused", null, reason);
        assertTrue(storable(tag));
        String read = KvmFeaturePluginAgentDeployer.readMark(tag).get("reason");
        assertEquals(KvmFeaturePluginAgentDeployer.MAX_REASON, read.length());
        assertEquals(repeat('x', 300) + "\ufffd", read.substring(0, 301));
    }

    @Test
    public void aVersionKeepsOnlyTheCharactersOfAVersion() {
        // the version is not the last token: a separator in it would move the reason
        Map<String, String> mark = KvmFeaturePluginAgentDeployer.readMark(
                KvmFeaturePluginAgentDeployer.markTag("p", "Refused", "1.0.0::x\n" + new String(Character.toChars(0x1F642)), "why"));
        assertEquals("1.0.0x", mark.get("version"));
        assertEquals("why", mark.get("reason"));
    }

    @Test
    public void aVersionIsCut() {
        Map<String, String> mark = KvmFeaturePluginAgentDeployer.readMark(
                KvmFeaturePluginAgentDeployer.markTag("p", "Refused", repeat('1', 100), "why"));
        assertEquals(repeat('1', KvmFeaturePluginAgentDeployer.MAX_VERSION), mark.get("version"));
    }
}
