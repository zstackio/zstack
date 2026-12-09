package org.zstack.core.plugin;

import org.junit.Test;
import org.zstack.header.core.external.plugin.FeaturePluginInventory;

import java.util.Arrays;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

public class TestFeaturePlugins {
    private static final String SHA_A = "aa";
    private static final String SHA_B = "bb";

    private static FeaturePluginInventory plugin(String version, String sha256, String status, String error) {
        FeaturePluginInventory inv = new FeaturePluginInventory();
        inv.setId("p");
        inv.setVersion(version);
        inv.setSha256(sha256);
        inv.setStatus(status);
        inv.setError(error);
        return inv;
    }

    private static List<FeaturePluginInventory> listed(Object... nodeAndPlugin) {
        Map<String, List<FeaturePluginInventory>> nodes = new LinkedHashMap<>();
        for (int i = 0; i < nodeAndPlugin.length; i += 2) {
            FeaturePluginInventory inv = (FeaturePluginInventory) nodeAndPlugin[i + 1];
            nodes.put((String) nodeAndPlugin[i], inv == null ? Collections.emptyList() : Collections.singletonList(inv));
        }
        return FeaturePlugins.acrossNodes(nodes);
    }

    private static FeaturePluginInventory across(Object... nodeAndPlugin) {
        List<FeaturePluginInventory> ret = listed(nodeAndPlugin);
        assertEquals(1, ret.size());
        return ret.get(0);
    }

    @Test
    public void aPluginNoNodeHasAppliedYetIsNotListed() {
        // every node has written the record and is still loading the plugin
        assertTrue(listed("10.0.0.1", plugin("1.0.0", SHA_A, null, null),
                "10.0.0.2", plugin("1.0.0", SHA_A, null, null)).isEmpty());
        // a single management node
        assertTrue(listed("10.0.0.1", plugin("1.0.0", SHA_A, null, null)).isEmpty());
    }

    @Test
    public void nodesThatAgreeAreReportedAsTheAskingNodeReportsThePlugin() {
        FeaturePluginInventory inv = across("10.0.0.1", plugin("1.0.0", SHA_A, FeaturePluginInventory.STATUS_LOADED, null),
                "10.0.0.2", plugin("1.0.0", SHA_A, FeaturePluginInventory.STATUS_LOADED, null));
        assertEquals(FeaturePluginInventory.STATUS_LOADED, inv.getStatus());
        assertNull(inv.getAppliedNodes());
    }

    @Test
    public void aPeerWhereThePluginFailedIsShownThroughEveryNode() {
        FeaturePluginInventory loaded = plugin("1.0.0", SHA_A, FeaturePluginInventory.STATUS_LOADED, null);
        FeaturePluginInventory failed = plugin("1.0.0", SHA_A, FeaturePluginInventory.STATUS_FAILED, "failed to extract");
        // asked through the node where it runs
        FeaturePluginInventory inv = across("10.0.0.1", loaded, "10.0.0.2", failed);
        assertEquals(FeaturePluginInventory.STATUS_FAILED, inv.getStatus());
        assertEquals("10.0.0.2: failed to extract", inv.getError());
        assertEquals(Collections.singletonList("10.0.0.1"), inv.getAppliedNodes());

        // asked through the node where it failed
        inv = across("10.0.0.2", plugin("1.0.0", SHA_A, FeaturePluginInventory.STATUS_FAILED, "failed to extract"),
                "10.0.0.1", plugin("1.0.0", SHA_A, FeaturePluginInventory.STATUS_LOADED, null));
        assertEquals(FeaturePluginInventory.STATUS_FAILED, inv.getStatus());
        assertEquals("10.0.0.2: failed to extract", inv.getError());
        assertEquals(Collections.singletonList("10.0.0.1"), inv.getAppliedNodes());
    }

    @Test
    public void theWorstStateOfThreeNodesIsReported() {
        FeaturePluginInventory inv = across(
                "10.0.0.1", plugin("1.0.0", SHA_A, FeaturePluginInventory.STATUS_UNLICENSED, "no license"),
                "10.0.0.2", plugin("1.0.0", SHA_A, FeaturePluginInventory.STATUS_INCOMPATIBLE, "files already exist"),
                "10.0.0.3", plugin("1.0.0", SHA_A, FeaturePluginInventory.STATUS_LOADED, null));
        assertEquals(FeaturePluginInventory.STATUS_INCOMPATIBLE, inv.getStatus());
        assertEquals("10.0.0.2: files already exist", inv.getError());
        assertEquals(Collections.singletonList("10.0.0.3"), inv.getAppliedNodes());
    }

    @Test
    public void nodesRunningDifferentVersionsNameTheNodesOfTheReportedOne() {
        FeaturePluginInventory inv = across("10.0.0.1", plugin("1.0.0", SHA_A, FeaturePluginInventory.STATUS_LOADED, null),
                "10.0.0.2", plugin("1.0.1", SHA_B, FeaturePluginInventory.STATUS_LOADED, null));
        assertEquals("1.0.0", inv.getVersion());
        assertEquals(FeaturePluginInventory.STATUS_LOADED, inv.getStatus());
        assertEquals(Collections.singletonList("10.0.0.1"), inv.getAppliedNodes());
    }

    @Test
    public void aNodeWithoutThePluginIsNotNamed() {
        FeaturePluginInventory inv = across("10.0.0.1", plugin("1.0.0", SHA_A, FeaturePluginInventory.STATUS_LOADED, null),
                "10.0.0.2", null);
        assertEquals(FeaturePluginInventory.STATUS_LOADED, inv.getStatus());
        assertEquals(Collections.singletonList("10.0.0.1"), inv.getAppliedNodes());
    }

    @Test
    public void aNodeStillLoadingThePluginIsNotReportedAsItsState() {
        // a node reports no status from writing the record until its load returns
        FeaturePluginInventory inv = across("10.0.0.2", plugin("1.0.0", SHA_A, null, null),
                "10.0.0.1", plugin("1.0.0", SHA_A, FeaturePluginInventory.STATUS_LOADED, null));
        assertEquals(FeaturePluginInventory.STATUS_LOADED, inv.getStatus());
        assertEquals(Collections.singletonList("10.0.0.1"), inv.getAppliedNodes());
    }

    @Test
    public void aPendingRestartIsReportedAsBefore() {
        FeaturePluginInventory pending = plugin("1.0.1", SHA_B, FeaturePluginInventory.STATUS_PENDING_RESTART, null);
        pending.setPendingAction(FeaturePluginInventory.PENDING_UPGRADE);
        FeaturePluginInventory inv = across("10.0.0.1", pending,
                "10.0.0.2", plugin("1.0.1", SHA_B, FeaturePluginInventory.STATUS_LOADED, null));
        assertEquals(FeaturePluginInventory.STATUS_PENDING_RESTART, inv.getStatus());
        assertNull(inv.getError());
        assertEquals(Arrays.asList("10.0.0.2"), inv.getAppliedNodes());
    }
}
