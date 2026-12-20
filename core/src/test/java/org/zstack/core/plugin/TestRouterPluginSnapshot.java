package org.zstack.core.plugin;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.nio.file.Files;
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
        return new RouterPluginSnapshot.Snapshot(receipt, cuts);
    }

    @Test
    public void theRouterGetsTheCutOfItsCpuType() throws Exception {
        Path cuts = folder.newFolder("vrouter").toPath();
        Files.write(cuts.resolve("router-probe-x86_64.tar.gz"), new byte[]{1});
        Files.write(cuts.resolve("fill-probe-noarch.tar.gz"), new byte[]{2});
        RouterPluginSnapshot.Snapshot s = snapshot(cuts, target("{\"binary\":\"agent/vrouter/{arch}/plugin\"}", ">=1.7"),
                target("{\"fillIns\":[\"dnsmasq\"]}", ">=1.7"));
        assertArrayEquals(new byte[]{1}, s.cut("router-probe", "x86_64"));
        assertArrayEquals(new byte[]{2}, s.cut("fill-probe", "aarch64"));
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
    public void aFillInOnlyPackageRunsOnEveryCpuType() {
        RouterPluginSnapshot.Snapshot s = snapshot(folder.getRoot().toPath(), target("{\"fillIns\":[\"dnsmasq\"]}", ">=1.7"));
        s.requireSupport("openEuler 22.03", "aarch64", 7);
        RouterPluginSnapshot.Snapshot program = snapshot(folder.getRoot().toPath(), target("{\"binary\":\"agent/vrouter/{arch}/plugin\"}", ">=1.7"));
        try {
            program.requireSupport("openEuler 22.03", "aarch64", 7);
            fail("a program without an executable for the CPU type was accepted");
        } catch (RouterPluginSnapshot.Refused expected) {
            assertEquals(RouterPluginSnapshot.Delivery.MissingExecutable, expected.delivery);
        }
        try {
            program.requireSupport("openEuler 22.03", "x86_64", 6);
            fail("a 1.6 router runtime was accepted");
        } catch (RouterPluginSnapshot.Refused expected) {
            assertEquals(RouterPluginSnapshot.Delivery.ContractMismatch, expected.delivery);
        }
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
