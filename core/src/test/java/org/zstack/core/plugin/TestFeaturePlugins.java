package org.zstack.core.plugin;

import org.junit.Test;
import org.zstack.header.core.external.plugin.APIGetFeaturePluginsReply;
import org.zstack.header.core.external.plugin.FeaturePluginInventory;
import org.zstack.header.core.external.plugin.FeaturePluginUninstallCheck;
import org.zstack.utils.gson.JSONObjectUtil;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;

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
    public void aHookThatHangsOnOneNodeIsShownThroughEveryNode() {
        FeaturePluginInventory inv = across("10.0.0.1", plugin("1.0.0", SHA_A, FeaturePluginInventory.STATUS_LOADED, null),
                "10.0.0.2", plugin("1.0.0", SHA_A, FeaturePluginInventory.STATUS_LOADED, "OperationCheck did not finish in 30 s"));
        assertEquals(FeaturePluginInventory.STATUS_LOADED, inv.getStatus());
        assertEquals("10.0.0.2: OperationCheck did not finish in 30 s", inv.getError());
        assertNull(inv.getAppliedNodes());

        // a single management node
        inv = across("10.0.0.1", plugin("1.0.0", SHA_A, FeaturePluginInventory.STATUS_LOADED, "HostConnectHook did not finish in 30 s"));
        assertEquals("10.0.0.1: HostConnectHook did not finish in 30 s", inv.getError());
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

    private static Map<String, String> host(String uuid, String name, String state, String version, String reason) {
        Map<String, String> ret = new HashMap<>();
        ret.put("hostUuid", uuid);
        ret.put("hostName", name);
        ret.put("state", state);
        if (version != null) {
            ret.put("version", version);
        }
        if (reason != null) {
            ret.put("reason", reason);
        }
        return ret;
    }

    @Test
    public void theHostsAreThoseOfTheDatabaseWhicheverNodeIsAsked() {
        // the marks are read where the list is built, after the nodes' answers are merged
        Map<String, List<Map<String, String>>> hosts = new HashMap<>();
        hosts.put("p", new ArrayList<>(Arrays.asList(host("h2", "kvm-2", "Waiting", null, null),
                host("h1", "kvm-1", "Refused", "1.0.0", "the plugin contract 1.0 of the platform does not satisfy >=1.1"))));
        // an uninstalled plugin's marks
        hosts.put("gone", new ArrayList<>(Collections.singletonList(host("h1", "kvm-1", "Failed", null, "boom"))));

        List<List<Map<String, String>>> seen = new ArrayList<>();
        for (List<String> order : Arrays.asList(Arrays.asList("10.0.0.1", "10.0.0.2"), Arrays.asList("10.0.0.2", "10.0.0.1"))) {
            List<FeaturePluginInventory> invs = listed(order.get(0), plugin("1.1.0", SHA_B, FeaturePluginInventory.STATUS_LOADED, null),
                    order.get(1), plugin("1.1.0", SHA_B, FeaturePluginInventory.STATUS_LOADED, null));
            FeaturePlugins.setHosts(invs, hosts);
            assertEquals(1, invs.size());
            FeaturePluginInventory inv = invs.get(0);
            assertEquals(Integer.valueOf(2), inv.getDeployingHosts());
            // a host that refused or failed first
            assertEquals(Arrays.asList("h1", "h2"), inv.getHostStates().stream().map(h -> h.get("hostUuid")).collect(Collectors.toList()));
            assertEquals("1.0.0", inv.getHostStates().get(0).get("version"));
            seen.add(inv.getHostStates());
        }
        assertEquals(seen.get(0), seen.get(1));
    }

    @Test
    public void aPluginEveryHostRunsHasNoHosts() {
        List<FeaturePluginInventory> invs = listed("10.0.0.1", plugin("1.0.0", SHA_A, FeaturePluginInventory.STATUS_LOADED, null));
        FeaturePlugins.setHosts(invs, Collections.emptyMap());
        assertNull(invs.get(0).getDeployingHosts());
        assertNull(invs.get(0).getHostStates());
    }

    @Test
    public void routerStatusTracksCurrentDigestAndPreservesPendingRowsSeparatelyFromHosts() {
        List<FeaturePluginInventory> invs = listed("10.0.0.1", plugin("1.0.0", SHA_A, FeaturePluginInventory.STATUS_LOADED, null));
        FeaturePluginInventory inv = invs.get(0);
        FeaturePlugins.setHosts(invs, Collections.singletonMap("p",
                Collections.singletonList(host("h", "kvm", "Failed", null, "failed"))));
        List<Map<String, String>> rows = new ArrayList<>();
        int count = FeaturePlugins.MAX_LISTED_HOSTS + 2;
        for (int i = 0; i <= count; i++) {
            Map<String, String> row = new HashMap<>();
            row.put("routerUuid", "r" + i);
            row.put("pluginSha", i == 0 ? SHA_B : SHA_A);
            row.put("state", i == count ? "Waiting" : "Refused");
            rows.add(row);
        }
        FeaturePlugins.setRouters(invs, Collections.singletonMap("p", rows));
        assertEquals(Integer.valueOf(count), inv.getDeployingRouters());
        assertEquals(FeaturePlugins.MAX_LISTED_HOSTS, inv.getRouterStates().size());
        assertTrue(inv.getRouterStates().stream().anyMatch(row -> "Waiting".equals(row.get("state"))));
        assertTrue(inv.getRouterStates().stream().noneMatch(row -> row.containsKey("pluginSha") || "r0".equals(row.get("routerUuid"))));
        FeaturePlugins.setRouters(invs, Collections.emptyMap());
        assertNull(inv.getDeployingRouters());
        assertNull(inv.getRouterStates());
        assertEquals(Integer.valueOf(1), inv.getDeployingHosts());
        assertEquals("h", inv.getHostStates().get(0).get("hostUuid"));
    }

    @Test
    public void lastRouterRemovalsAreBoundedAndSeparateFromInstallations() {
        APIGetFeaturePluginsReply reply = new APIGetFeaturePluginsReply();
        Map<String, List<Map<String, String>>> pending = new HashMap<>();
        int count = FeaturePlugins.MAX_LISTED_HOSTS + 1;
        for (int i = 0; i <= count; i++) {
            Map<String, String> row = new HashMap<>();
            row.put("routerUuid", "r");
            row.put("state", i == count ? "Waiting" : "Failed");
            row.put(i == 0 ? "pluginSha" : "pluginId", "p" + i);
            pending.put("p" + i, Collections.singletonList(row));
        }
        FeaturePlugins.setRouterRemovals(reply, pending);
        assertEquals(Integer.valueOf(count), reply.getRouterRemovalCount());
        assertEquals(FeaturePlugins.MAX_LISTED_HOSTS, reply.getRouterRemovals().size());
        assertTrue(reply.getRouterRemovals().stream().anyMatch(row -> "Waiting".equals(row.get("state"))));
        assertTrue(reply.getRouterRemovals().stream().noneMatch(row -> row.containsKey("pluginSha")));
    }

    @Test
    public void manyHostsAreCountedAndTheListIsCut() {
        List<Map<String, String>> marks = new ArrayList<>();
        for (int i = 0; i < 100; i++) {
            marks.add(host(String.format("h%03d", i), String.format("kvm-%03d", i), i % 2 == 0 ? "Waiting" : "Failed", null, i % 2 == 0 ? null : "boom"));
        }
        List<FeaturePluginInventory> invs = listed("10.0.0.1", plugin("1.0.0", SHA_A, FeaturePluginInventory.STATUS_LOADED, null));
        FeaturePlugins.setHosts(invs, Collections.singletonMap("p", marks));
        assertEquals(Integer.valueOf(100), invs.get(0).getDeployingHosts());
        List<Map<String, String>> listed = invs.get(0).getHostStates();
        assertEquals(FeaturePlugins.MAX_LISTED_HOSTS, listed.size());
        // failed first, and a waiting host is kept: the page polls while one waits
        assertTrue(listed.subList(0, FeaturePlugins.MAX_LISTED_HOSTS - 1).stream().allMatch(h -> "Failed".equals(h.get("state"))));
        assertEquals("kvm-001", listed.get(0).get("hostName"));
        assertEquals("Waiting", listed.get(FeaturePlugins.MAX_LISTED_HOSTS - 1).get("state"));
        assertEquals("kvm-000", listed.get(FeaturePlugins.MAX_LISTED_HOSTS - 1).get("hostName"));
    }

    private static List<Map<String, String>> refused(int n) {
        List<Map<String, String>> ret = new ArrayList<>();
        for (int i = 0; i < n; i++) {
            ret.add(host(String.format("r%03d", i), String.format("kvm-r%03d", i), "Refused", null, "contract"));
        }
        return ret;
    }

    @Test
    public void aCutListShowsWhetherAHostWaits() {
        for (int n : new int[]{0, 1, 25}) {
            for (boolean waiting : new boolean[]{false, true}) {
                List<Map<String, String>> marks = refused(n);
                if (waiting) {
                    marks.add(host("w", "kvm-w", "Waiting", null, null));
                }
                List<FeaturePluginInventory> invs = listed("10.0.0.1", plugin("1.0.0", SHA_A, FeaturePluginInventory.STATUS_LOADED, null));
                FeaturePlugins.setHosts(invs, marks.isEmpty() ? Collections.emptyMap() : Collections.singletonMap("p", marks));
                List<Map<String, String>> listed = invs.get(0).getHostStates();
                boolean listedWaiting = listed != null && listed.stream().anyMatch(h -> "Waiting".equals(h.get("state")));
                assertEquals(n + " refused, waiting " + waiting, waiting, listedWaiting);
                if (listed != null) {
                    assertTrue(listed.size() <= FeaturePlugins.MAX_LISTED_HOSTS);
                }
            }
        }
    }

    @Test
    public void theUninstallCheckReplyCarriesBothMessages() {
        // the last line of zstack-ctl uninstall --check --json, read as the coordinator reads it
        Map<String, Object> ret = JSONObjectUtil.toObject("{\"refusals\": [], \"checks\": ["
                + "{\"message\": \"以下云主机尚未结束：vm-1\", \"messages\": {\"zh-CN\": \"以下云主机尚未结束：vm-1\","
                + " \"en-US\": \"these VMs have not ended: vm-1\"}, \"rows\": [\"vm-1\"]},"
                + "{\"message\": \"change the policy first: p-1\", \"rows\": [\"p-1\"]}]}", LinkedHashMap.class);

        List<FeaturePluginUninstallCheck> checks = PluginManagerImpl.uninstallChecks(ret.get("checks"));
        assertEquals(2, checks.size());
        assertEquals("以下云主机尚未结束：vm-1", checks.get(0).getMessage());
        Map<String, String> messages = new LinkedHashMap<>();
        messages.put("zh-CN", "以下云主机尚未结束：vm-1");
        messages.put("en-US", "these VMs have not ended: vm-1");
        assertEquals(messages, checks.get(0).getMessages());
        assertEquals(Collections.singletonList("vm-1"), checks.get(0).getRows());
        // a check whose message is one text has no map
        assertEquals("change the policy first: p-1", checks.get(1).getMessage());
        assertNull(checks.get(1).getMessages());
    }

    private static Map<String, String> health(String hostUuid, String health, String checkedAt) {
        Map<String, String> row = new LinkedHashMap<>();
        row.put("hostUuid", hostUuid);
        row.put("hostName", hostUuid);
        row.put("health", health);
        row.put("version", "1.0.0");
        row.put("checkedAt", checkedAt);
        return row;
    }

    @Test
    public void hostHealthMergesOnlyMatchingPackageAndKeepsNewestHostSnapshot() {
        FeaturePluginInventory first = plugin("1.0.0", SHA_A, FeaturePluginInventory.STATUS_LOADED, null);
        first.setHostHealth(Arrays.asList(health("host-a", "Healthy", "100"), health("host-b", "Healthy", "110")));
        FeaturePluginInventory peer = plugin("1.0.0", SHA_A, FeaturePluginInventory.STATUS_LOADED, null);
        peer.setHostHealth(Arrays.asList(health("host-a", "Unhealthy", "200"), health("host-c", "Unhealthy", "120")));
        FeaturePluginInventory differentPackage = plugin("1.0.0", SHA_B, FeaturePluginInventory.STATUS_LOADED, null);
        differentPackage.setHostHealth(Collections.singletonList(health("stale", "Unhealthy", "300")));

        FeaturePluginInventory result = across("node-a", first, "node-b", peer, "node-c", differentPackage);
        assertEquals(3, result.getHostHealth().size());
        assertEquals("Unhealthy", result.getHostHealth().get(0).get("health"));
        assertEquals("host-a", result.getHostHealth().get(0).get("hostUuid"));
        assertEquals("200", result.getHostHealth().get(0).get("checkedAt"));
        assertTrue(result.getHostHealth().stream().noneMatch(h -> "stale".equals(h.get("hostUuid"))));
    }

    @Test
    public void hostHealthListsUnhealthyFirstAndCapsAtTwenty() {
        FeaturePluginInventory inv = plugin("1.0.0", SHA_A, FeaturePluginInventory.STATUS_LOADED, null);
        List<Map<String, String>> rows = new ArrayList<>();
        for (int i = 0; i < 22; i++) {
            rows.add(health(String.format("host-%02d", i), i == 21 ? "Unhealthy" : "Healthy", String.valueOf(i)));
        }
        inv.setHostHealth(rows);
        FeaturePluginInventory result = across("node-a", inv);
        assertEquals(20, result.getHostHealth().size());
        assertEquals("Unhealthy", result.getHostHealth().get(0).get("health"));
    }


    @Test
    public void localHostHealthRequiresExactPackageAndOmitsInternalDigests() {
        FeaturePluginInventory inv = plugin("1.0.0", SHA_A, FeaturePluginInventory.STATUS_LOADED, null);
        Map<String, String> current = health("host-a", "Healthy", "100");
        current.put("pluginSha", SHA_A);
        Map<String, String> stale = health("host-b", "Unhealthy", "200");
        stale.put("pluginSha", SHA_B);
        Map<String, String> oldVersion = health("host-c", "Unhealthy", "110");
        oldVersion.put("pluginSha", SHA_A);
        oldVersion.put("version", "0.9.0");
        FeaturePlugins.setHostHealth(Collections.singletonList(inv),
                Collections.singletonMap("p", Arrays.asList(current, stale, oldVersion)));

        assertEquals(1, inv.getHostHealth().size());
        assertEquals(5, inv.getHostHealth().get(0).size());
        assertEquals("host-a", inv.getHostHealth().get(0).get("hostUuid"));
    }

}
