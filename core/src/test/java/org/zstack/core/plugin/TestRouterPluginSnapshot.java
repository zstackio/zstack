package org.zstack.core.plugin;

import com.google.common.collect.ImmutableMap;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import org.apache.commons.codec.digest.DigestUtils;
import org.zstack.core.cloudbus.ResourceDestinationMaker;
import org.zstack.core.db.DatabaseFacade;
import org.zstack.header.core.external.plugin.FeaturePluginInventory;
import org.zstack.header.core.external.plugin.FeaturePluginPackageInventory;
import org.zstack.header.errorcode.ErrorCode;
import org.zstack.header.plugin.sdk.LicenseCheckPoint;
import org.zstack.header.plugin.sdk.PluginDescriptor;

import javax.sql.DataSource;
import java.io.ByteArrayOutputStream;
import java.lang.reflect.Proxy;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.Signature;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.util.LinkedHashMap;
import java.util.zip.GZIPOutputStream;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.function.Supplier;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.fail;

public class TestRouterPluginSnapshot {
    private static final String SHA = "0123456789abcdef0123456789abcdef0123456789abcdef0123456789abcdef";

    @Rule
    public TemporaryFolder folder = new TemporaryFolder();

    private static RouterPluginSnapshot.Target target(String vrouter, String contract) {
        return target(vrouter, contract, SHA);
    }

    private static RouterPluginSnapshot.Target target(String vrouter, String contract, String sha) {
        String text = "{\"id\":\"router-probe\",\"version\":\"1.0.0\",\"requires\":{\"contract\":\"" + contract + "\"},\"vrouter\":" + vrouter + "}";
        JsonObject desc = new JsonParser().parse(text).getAsJsonObject();
        return new RouterPluginSnapshot.Target(text, "1.0.0", sha, desc);
    }

    private static void refused(Runnable r, String what) {
        try {
            r.run();
            fail(what);
        } catch (IllegalStateException expected) {
        }
    }

    @Test
    public void aRouterPartNeedsContractOneSevenAndAProgramOrFillIns() {
        assertEquals(true, target("{\"binary\":\"agent/vrouter/{arch}/plugin\"}", ">=1.7").binary);
        assertEquals(false, target("{\"fillIns\":[\"haproxy\"]}", ">=1.7").binary);
        refused(() -> target("{\"binary\":\"agent/vrouter/{arch}/plugin\"}", ">=1.6"), "a 1.6 router part was accepted");
        refused(() -> target("{\"runOn\":\"both\"}", ">=1.7"), "neither a program nor fill-ins was accepted");
        refused(() -> target("{\"binary\":\"other\"}", ">=1.7"), "another program path was accepted");
    }

    private RouterPluginSnapshot.Snapshot snapshot(Path cuts, RouterPluginSnapshot.Target... targets) {
        Map<String, RouterPluginSnapshot.Target> map = new TreeMap<>();
        String[] ids = {"router-probe", "fill-probe"};
        for (int i = 0; i < targets.length; i++) {
            targets[i].architectures = new HashSet<>(Arrays.asList("x86_64"));
            targets[i].guestOsTypes = new HashSet<>(Arrays.asList("openEuler 22.03"));
            map.put(ids[i], targets[i]);
        }
        RouterPluginSnapshot.Receipt receipt = new RouterPluginSnapshot.Receipt("r", "o", 1, 1, map,
                Collections.emptySet(), new JsonObject(), "{}");
        return new RouterPluginSnapshot.Snapshot(receipt, cuts, () -> Collections.singletonList(PUBLISHER.getPublic()));
    }

    private static final KeyPair PUBLISHER = keys();
    private static final KeyPair OTHER = keys();

    private static KeyPair keys() {
        try {
            KeyPairGenerator g = KeyPairGenerator.getInstance("RSA");
            g.initialize(2048);
            return g.generateKeyPair();
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    private static void entry(ByteArrayOutputStream tar, String name, byte[] data) {
        byte[] h = new byte[512];
        byte[] n = name.getBytes(StandardCharsets.US_ASCII);
        System.arraycopy(n, 0, h, 0, n.length);
        byte[] size = String.format("%011o", data.length).getBytes(StandardCharsets.US_ASCII);
        System.arraycopy(size, 0, h, 124, size.length);
        h[156] = '0';
        tar.write(h, 0, 512);
        tar.write(data, 0, data.length);
        tar.write(new byte[(512 - data.length % 512) % 512], 0, (512 - data.length % 512) % 512);
    }

    /** A cut as zstack-ctl writes it: the descriptor, the full signed manifest, the signature, and the program. */
    private static byte[] cut(String id, String version, String arch, KeyPair signer, Map<String, byte[]> extra) throws Exception {
        Map<String, byte[]> files = new TreeMap<>();
        files.put("plugin.yaml", ("id: " + id + "\nversion: " + version + "\n").getBytes(StandardCharsets.UTF_8));
        if (arch != null) {
            files.put("agent/vrouter/" + arch + "/plugin", ("program for " + arch).getBytes(StandardCharsets.UTF_8));
        }
        StringBuilder manifest = new StringBuilder();
        // the manifest lists the files the cut leaves out too
        manifest.append(DigestUtils.sha256Hex("jar")).append("  lib/probe.jar\n");
        files.forEach((name, data) -> manifest.append(DigestUtils.sha256Hex(data)).append("  ").append(name).append("\n"));
        byte[] m = manifest.toString().getBytes(StandardCharsets.UTF_8);
        Signature signature = Signature.getInstance("SHA256withRSA");
        signature.initSign(signer.getPrivate());
        signature.update(m);
        files.put("META-INF/MANIFEST.sha256", m);
        files.put("META-INF/zpkg.sig", signature.sign());
        files.putAll(extra);
        ByteArrayOutputStream tar = new ByteArrayOutputStream();
        files.forEach((name, data) -> entry(tar, name, data));
        tar.write(new byte[1024], 0, 1024);
        ByteArrayOutputStream gz = new ByteArrayOutputStream();
        try (GZIPOutputStream out = new GZIPOutputStream(gz)) {
            out.write(tar.toByteArray());
        }
        return gz.toByteArray();
    }

    @Test
    public void theRouterGetsTheVerifiedCutOfItsCpuType() throws Exception {
        Path cuts = folder.newFolder("vrouter").toPath();
        byte[] program = cut("router-probe", "1.0.0", "x86_64", PUBLISHER, Collections.emptyMap());
        byte[] fillIns = cut("fill-probe", "1.0.0", null, PUBLISHER, Collections.emptyMap());
        Files.write(cuts.resolve("router-probe-x86_64.tar.gz"), program);
        Files.write(cuts.resolve("fill-probe-noarch.tar.gz"), fillIns);
        RouterPluginSnapshot.Snapshot s = snapshot(cuts, target("{\"binary\":\"agent/vrouter/{arch}/plugin\"}", ">=1.7"),
                target("{\"fillIns\":[\"dnsmasq\"]}", ">=1.7"));
        assertArrayEquals(program, s.cut("router-probe", "x86_64"));
        assertArrayEquals(fillIns, s.cut("fill-probe", "aarch64"));

        Map<String, byte[]> invalid = new LinkedHashMap<>();
        invalid.put("another publisher", cut("router-probe", "1.0.0", "x86_64", OTHER, Collections.emptyMap()));
        invalid.put("an older version", cut("router-probe", "0.9.0", "x86_64", PUBLISHER, Collections.emptyMap()));
        invalid.put("another plugin", cut("fill-probe", "1.0.0", "x86_64", PUBLISHER, Collections.emptyMap()));
        invalid.put("another CPU type", cut("router-probe", "1.0.0", "aarch64", PUBLISHER, Collections.emptyMap()));
        invalid.put("an unlisted file", cut("router-probe", "1.0.0", "x86_64", PUBLISHER,
                Collections.singletonMap("agent/vrouter/x86_64/extra", new byte[]{1})));
        invalid.put("a changed file", cut("router-probe", "1.0.0", "x86_64", PUBLISHER,
                Collections.singletonMap("agent/vrouter/x86_64/plugin", new byte[]{1})));
        invalid.put("not a cut", new byte[]{1});
        for (Map.Entry<String, byte[]> e : invalid.entrySet()) {
            Files.write(cuts.resolve("router-probe-x86_64.tar.gz"), e.getValue());
            try {
                s.cut("router-probe", "x86_64");
                fail("a cut of " + e.getKey() + " was sent");
            } catch (RouterPluginSnapshot.Refused expected) {
                assertEquals(RouterPluginSnapshot.Delivery.UnverifiedCut, expected.delivery);
            } catch (java.io.IOException expected) {
                // not gzip at all
            }
        }
        try {
            s.cut("router-probe", "aarch64");
            fail("a missing cut was not refused");
        } catch (RouterPluginSnapshot.Refused expected) {
            assertEquals(RouterPluginSnapshot.Delivery.MissingExecutable, expected.delivery);
        }
        refused(() -> {
            try {
                s.cut("router-probe", "../x");
            } catch (java.io.IOException e) {
                throw new RuntimeException(e);
            }
        }, "an unknown CPU type was accepted");
    }

    @Test
    public void noKeysVerifyNothingAndRefuseNoSinglePlugin() throws Exception {
        Path cuts = folder.newFolder("keys").toPath();
        Files.write(cuts.resolve("router-probe-x86_64.tar.gz"), cut("router-probe", "1.0.0", "x86_64", PUBLISHER, Collections.emptyMap()));
        Map<String, RouterPluginSnapshot.Target> map = new TreeMap<>();
        map.put("router-probe", target("{\"binary\":\"agent/vrouter/{arch}/plugin\"}", ">=1.7"));
        RouterPluginSnapshot.Snapshot s = new RouterPluginSnapshot.Snapshot(new RouterPluginSnapshot.Receipt("r", "o", 1, 1,
                map, Collections.emptySet(), new JsonObject(), "{}"), cuts, Collections::emptyList);
        try {
            s.cut("router-probe", "x86_64");
            fail("a cut was checked without keys");
        } catch (RouterPluginSnapshot.Refused unexpected) {
            fail("no keys refused one plugin instead of the delivery");
        } catch (IllegalStateException expected) {
        }
        // a cut that expands beyond what a router takes is not read to the end
        byte[] bomb;
        java.io.ByteArrayOutputStream gz = new java.io.ByteArrayOutputStream();
        try (GZIPOutputStream out = new GZIPOutputStream(gz)) {
            out.write(new byte[(int) RouterPluginSnapshot.MAX_EXPANDED_CUT + 1]);
        }
        bomb = gz.toByteArray();
        assertNull(RouterPluginSnapshot.tarFiles(bomb));
    }

    @Test
    public void eachPluginARouterCannotTakeIsNamedAlone() {
        RouterPluginSnapshot.Snapshot s = snapshot(folder.getRoot().toPath(),
                target("{\"binary\":\"agent/vrouter/{arch}/plugin\"}", ">=1.7"), target("{\"fillIns\":[\"dnsmasq\"]}", ">=1.7"));
        assertEquals(Collections.emptyMap(), s.unsupported("openEuler 22.03", "x86_64", 7));
        assertEquals(Collections.singletonMap("router-probe", RouterPluginSnapshot.Delivery.MissingExecutable.reason()),
                s.unsupported("openEuler 22.03", "aarch64", 7));
        Map<String, String> old = s.unsupported("openEuler 22.03", "x86_64", 6);
        assertEquals(RouterPluginSnapshot.Delivery.ContractMismatch.reason(), old.get("fill-probe"));
        assertEquals(RouterPluginSnapshot.Delivery.UnsupportedOS.reason(),
                s.unsupported("VyOS 1.2.0", "x86_64", 7).get("fill-probe"));
    }

    @Test
    public void onlyFailedAndRefusedPluginsShowUp() {
        Map<String, Map<String, String>> states = new HashMap<>();
        states.put("a", state("Running", ""));
        states.put("b", state("Stopped", "runs on the HA master only"));
        states.put("c", state("Failed", "exited 4 times"));
        states.put("d", state("Refused", "the package publisher key is revoked"));
        assertNull(RouterPluginSnapshot.runtimeProblem(states, "a"));
        assertNull(RouterPluginSnapshot.runtimeProblem(states, "b"));
        assertNull(RouterPluginSnapshot.runtimeProblem(states, "missing"));
        assertEquals("exited 4 times", RouterPluginSnapshot.runtimeProblem(states, "c").get("reason"));
        assertEquals("Refused", RouterPluginSnapshot.runtimeProblem(states, "d").get("state"));
    }

    private RouterPluginSnapshot onNode(String node) {
        return onNode(node, null);
    }

    // the owner of a router is the node that the first part of its uuid names
    private RouterPluginSnapshot onNode(String node, DatabaseFacade dbf) {
        return new RouterPluginSnapshot(dbf, null, (ResourceDestinationMaker) Proxy.newProxyInstance(
                getClass().getClassLoader(), new Class[]{ResourceDestinationMaker.class}, (proxy, method, args) -> {
                    String owner = ((String) args[0]).split("-")[0];
                    return "isManagedByUs".equals(method.getName()) ? (Object) node.equals(owner) : owner;
                }), folder.getRoot().toPath(), Collections::emptyList);
    }

    /** An interface whose methods answer by name: a value, or the next interface on the way to the row. */
    private static <T> T answering(Class<T> type, Map<String, Supplier<Object>> answers) {
        return type.cast(Proxy.newProxyInstance(type.getClassLoader(), new Class[]{type},
                (proxy, method, args) -> answers.containsKey(method.getName()) ? answers.get(method.getName()).get() : null));
    }

    @Test
    public void whatARouterSaysOfItsFillInsCountsUntilAnySetIsSent() throws Exception {
        String[] generation = {"7"}; // the router's row; every send through any node raises it
        ResultSet row = answering(ResultSet.class, ImmutableMap.of("next", () -> true, "getString", () -> generation[0]));
        PreparedStatement select = answering(PreparedStatement.class, ImmutableMap.of("executeQuery", () -> row));
        Connection connection = answering(Connection.class, ImmutableMap.of("prepareStatement", () -> select));
        DataSource source = answering(DataSource.class, ImmutableMap.of("getConnection", () -> connection));
        RouterPluginSnapshot two = onNode("n2", answering(DatabaseFacade.class, ImmutableMap.of("getDataSource", () -> source)));
        Map<String, String> state = state("Running", "");
        state.put("fillInDigest", "d");
        state.put("fillInGeneration", "7");
        two.recordRuntime("n2-router", Collections.singletonMap("a", state));
        two.recordRuntime("n1-given-away", Collections.singletonMap("a", state));
        assertEquals(state, two.reportedFillIns("n2-router", "a", "d"));
        assertNull("another set", two.reportedFillIns("n2-router", "a", "e"));
        assertNull("another plugin", two.reportedFillIns("n2-router", "b", "d"));
        assertNull("no report", two.reportedFillIns("n2-silent", "a", "d"));
        assertNull("another node polls it", two.reportedFillIns("n1-given-away", "a", "d"));
        generation[0] = "8";
        assertNull("a set was sent since", two.reportedFillIns("n2-router", "a", "d"));
    }

    private static Map<String, String> delivered(String router, String desired) {
        Map<String, String> row = new HashMap<>();
        row.put("routerUuid", router);
        row.put("name", "name of " + router);
        row.put("desired", desired);
        return row;
    }

    @Test
    public void aNodeAnswersForEachRouterItManagesAndHasHeardFrom() {
        Map<String, Map<String, String>> states = new HashMap<>();
        states.put("a", state("Running", ""));
        states.put("c", state("Failed", "exited 4 times"));
        RouterPluginSnapshot two = onNode("n2");
        two.recordRuntime("n2-sick", states);
        two.recordRuntime("n2-well", Collections.singletonMap("a", state("Running", "")));
        two.recordRuntime("n1-given-away", states);
        Map<String, Object> expected = new HashMap<>();
        expected.put("n2-sick", Collections.singletonMap("c", state("Failed", "exited 4 times")));
        expected.put("n2-well", Collections.emptyMap());
        assertEquals(expected, two.routerProblems());
    }

    @Test
    public void theListShowsWhatTheOwnerOfARouterReportsWhicheverNodeIsAsked() {
        Map<String, RouterPluginSnapshot.Target> targets = Collections.singletonMap("router-probe",
                target("{\"binary\":\"agent/vrouter/{arch}/plugin\"}", ">=1.7"));
        String set = "{\"router-probe\":\"" + SHA + "\"}";
        Map<String, Map<String, Map<String, Map<String, String>>>> reports = new HashMap<>();
        reports.put("n1", new HashMap<>());
        reports.put("n2", new HashMap<>());
        Map<String, Map<String, String>> failed = Collections.singletonMap("router-probe", state("Failed", "exited 4 times"));
        // its owner says it is well; the node that had it before still holds an old failure, and the other way round
        reports.get("n1").put("n1-well", Collections.emptyMap());
        reports.get("n2").put("n1-well", failed);
        reports.get("n1").put("n2-sick", Collections.emptyMap());
        reports.get("n2").put("n2-sick", failed);
        // its owner n3 is down
        reports.get("n1").put("n3-unknown", Collections.emptyMap());
        List<Map<String, String>> routers = Arrays.asList(delivered("n1-well", set), delivered("n2-sick", set), delivered("n3-unknown", set));
        for (String asked : Arrays.asList("n1", "n2")) {
            Map<String, List<Map<String, String>>> listed = onNode(asked).deployingRouters(targets, routers, reports);
            assertEquals(Collections.singleton("router-probe"), listed.keySet());
            List<String> rows = new ArrayList<>();
            for (Map<String, String> row : listed.get("router-probe")) {
                assertEquals(SHA, row.get("pluginSha"));
                rows.add(row.get("routerName") + ": " + row.get("state") + ", " + row.get("reason"));
            }
            assertEquals(Arrays.asList("name of n2-sick: Failed, exited 4 times",
                    "name of n3-unknown: Waiting, " + RouterPluginSnapshot.Delivery.Unreported.reason()), rows);
        }
        // without router plugins there is nothing to know
        assertEquals(Collections.emptyMap(), onNode("n1").deployingRouters(Collections.emptyMap(),
                Collections.singletonList(delivered("n3-unknown", "{}")), reports));
    }

    @Test
    public void aPluginIsToldOfEveryRouterAskedForOnWhichItDoesNotRun() {
        Map<String, RouterPluginSnapshot.Target> targets = Collections.singletonMap("router-probe",
                target("{\"binary\":\"agent/vrouter/{arch}/plugin\"}", ">=1.7"));
        String set = "{\"router-probe\":\"" + SHA + "\"}";
        Map<String, Map<String, Map<String, String>>> reports = new HashMap<>();
        List<Map<String, String>> routers = new ArrayList<>();
        List<String> asked = new ArrayList<>(), expected = new ArrayList<>();
        for (String well : Arrays.asList("n1-runs", "n1-stopped-backup-or-kept-version")) {
            routers.add(delivered(well, set));
            reports.put(well, Collections.emptyMap());
            asked.add(well);
        }
        for (int i = 0; i < 25; i++) {
            routers.add(delivered("n1-sick" + i, set));
            reports.put("n1-sick" + i, Collections.singletonMap("router-probe", state("Failed", "exited 4 times")));
            asked.add("n1-sick" + i);
            expected.add("n1-sick" + i + ", name of n1-sick" + i + ", Failed, exited 4 times");
        }
        routers.add(delivered("n1-behind", "{\"router-probe\":\"" + SHA.replace('0', '1') + "\"}"));
        expected.add("n1-behind, name of n1-behind, Waiting, " + RouterPluginSnapshot.Delivery.Waiting.reason());
        routers.add(delivered("n1-old-agent", set));
        routers.get(routers.size() - 1).put("delivery", RouterPluginSnapshot.Delivery.IncompatibleTarget.name());
        expected.add("n1-old-agent, name of n1-old-agent, Refused, " + RouterPluginSnapshot.Delivery.IncompatibleTarget.reason());
        routers.add(delivered("n1-never-reached", "{}"));
        routers.get(routers.size() - 1).put("delivery", RouterPluginSnapshot.Delivery.Unbound.name());
        expected.add("n1-never-reached, name of n1-never-reached, Unbound, " + RouterPluginSnapshot.Delivery.Unbound.reason());
        routers.add(delivered("n3-node-is-silent", set));
        expected.add("n3-node-is-silent, name of n3-node-is-silent, Waiting, " + RouterPluginSnapshot.Delivery.Unreported.reason());
        expected.add("no-such-router, null, Unbound, " + RouterPluginSnapshot.Delivery.Unbound.reason());
        asked.addAll(Arrays.asList("n1-behind", "n1-old-agent", "n1-never-reached", "n3-node-is-silent", "no-such-router"));
        routers.add(delivered("n1-not-asked-for", set));
        reports.put("n1-not-asked-for", reports.get("n1-sick0"));

        List<String> rows = new ArrayList<>();
        for (Map<String, String> row : onNode("n2").notRunning("router-probe", asked, targets, routers, Collections.singletonMap("n1", reports))) {
            rows.add(String.join(", ", row.get("uuid"), String.valueOf(row.get("name")), row.get("state"), row.get("reason")));
            assertEquals(row.get("name") == null ? 3 : 4, row.size());
        }
        assertEquals(expected, rows);
        assertNull("a plugin without a part for routers", onNode("n2").notRunning("a", asked, targets, routers, Collections.emptyMap()));
    }

    private static FeaturePluginPackageInventory listed(String sha) {
        FeaturePluginPackageInventory pkg = new FeaturePluginPackageInventory();
        pkg.setId("router-probe");
        pkg.setVersion("1.0.0");
        pkg.setSha256(sha);
        pkg.setDesired(true);
        pkg.setActivation(FeaturePluginInventory.ACTIVATION_HOT);
        pkg.setRouterContract(">=1.7");
        pkg.setRouterArchitectures(Collections.singletonList("x86_64"));
        pkg.setRouterGuestOsTypes(Collections.singletonList("openEuler 22.03"));
        return pkg;
    }

    // zstack-ctl is a program of its own, and every router gets its complete set again every few minutes
    @Test
    public void zstackCtlListsThePackagesOnlyForOneItHasNotListedYet() {
        List<FeaturePluginPackageInventory> packages = new ArrayList<>();
        int[] lists = {0};
        RouterPluginSnapshot snapshots = new RouterPluginSnapshot(null, new FeaturePluginCoordinator() {
            @Override
            List<FeaturePluginPackageInventory> packages() {
                lists[0]++;
                return new ArrayList<>(packages);
            }

            @Override
            ErrorCode licenseError(PluginDescriptor plugin, LicenseCheckPoint point) {
                return null;
            }
        }, null, folder.getRoot().toPath(), Collections::emptyList);
        String vrouter = "{\"binary\":\"agent/vrouter/{arch}/plugin\"}";

        packages.add(listed(SHA));
        for (int delivery = 0; delivery < 3; delivery++) {
            RouterPluginSnapshot.Target target = target(vrouter, ">=1.7");
            snapshots.materialize(Collections.singletonMap("router-probe", target));
            assertEquals(Collections.singleton("x86_64"), target.architectures);
            assertEquals(Collections.singleton("openEuler 22.03"), target.guestOsTypes);
        }
        assertEquals(1, lists[0]);

        // another build of the plugin is another package; one zstack-ctl reports an error of is asked for again
        String other = SHA.replace('0', 'f');
        FeaturePluginPackageInventory broken = listed(other);
        broken.setError("unreadable");
        packages.set(0, broken);
        refused(() -> snapshots.materialize(Collections.singletonMap("router-probe", target(vrouter, ">=1.7", other))), "a broken package was taken");
        packages.set(0, listed(other));
        snapshots.materialize(Collections.singletonMap("router-probe", target(vrouter, ">=1.7", other)));
        snapshots.materialize(Collections.singletonMap("router-probe", target(vrouter, ">=1.7", other)));
        assertEquals(3, lists[0]);
    }

    private static Map<String, String> state(String state, String reason) {
        Map<String, String> m = new HashMap<>();
        m.put("state", state);
        m.put("reason", reason);
        return m;
    }
}
