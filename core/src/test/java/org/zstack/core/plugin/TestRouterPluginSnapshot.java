package org.zstack.core.plugin;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import org.apache.commons.codec.digest.DigestUtils;

import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.Signature;
import java.util.LinkedHashMap;
import java.util.zip.GZIPOutputStream;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Map;
import java.util.TreeMap;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.fail;

public class TestRouterPluginSnapshot {
    private static final String SHA = "0123456789abcdef0123456789abcdef0123456789abcdef0123456789abcdef";

    @Rule
    public TemporaryFolder folder = new TemporaryFolder();

    private static RouterPluginSnapshot.Target target(String vrouter, String contract) {
        String text = "{\"id\":\"router-probe\",\"version\":\"1.0.0\",\"requires\":{\"contract\":\"" + contract + "\"},\"vrouter\":" + vrouter + "}";
        JsonObject desc = new JsonParser().parse(text).getAsJsonObject();
        return new RouterPluginSnapshot.Target(text, "1.0.0", SHA, desc);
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

    private static Map<String, String> state(String state, String reason) {
        Map<String, String> m = new HashMap<>();
        m.put("state", state);
        m.put("reason", reason);
        return m;
    }
}
