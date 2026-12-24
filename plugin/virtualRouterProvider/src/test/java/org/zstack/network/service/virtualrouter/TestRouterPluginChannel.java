package org.zstack.network.service.virtualrouter;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import org.apache.commons.codec.digest.DigestUtils;
import org.junit.Test;
import org.zstack.core.plugin.RouterPluginSnapshot;

import java.io.IOException;
import java.util.ArrayList;
import java.util.Base64;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

public class TestRouterPluginChannel {
    private static final String ROUTER = "0123456789abcdef0123456789abcdef";

    static class FakePoster implements RouterPluginChannel.Poster {
        final List<String> paths = new ArrayList<>();
        final List<JsonObject> bodies = new ArrayList<>();
        final Map<String, String> replies = new LinkedHashMap<>();
        final List<String> logged = new ArrayList<>();

        @Override
        public String post(String path, String body, String logBody, long timeoutMillis) throws IOException {
            paths.add(path);
            bodies.add(new JsonParser().parse(body).getAsJsonObject());
            logged.add(logBody);
            String reply = replies.get(path);
            if (reply == null) {
                // what the REST facade reports for a command zvr does not have
                throw RouterPluginChannel.failure(notFound());
            }
            return reply;
        }
    }

    private static org.zstack.header.errorcode.ErrorCode notFound() {
        org.zstack.header.errorcode.ErrorCode e = new org.zstack.header.errorcode.ErrorCode();
        e.setDetails("404 Not Found");
        return e;
    }

    static class FakeSet implements RouterPluginChannel.RouterSet {
        int minorSeen;
        final Set<String> ids = new TreeSet<>(Collections.singleton("router-probe"));
        final Map<String, String> unsupported = new TreeMap<>();
        final Set<String> unverified = new TreeSet<>();
        final List<Map<String, String>> sent = new ArrayList<>();
        boolean keysUnavailable;

        @Override
        public long revisionFor(Map<String, String> desired, long above) {
            sent.add(new TreeMap<>(desired));
            return Math.max(3, above + 1);
        }

        @Override
        public Set<String> ids() {
            return ids;
        }

        @Override
        public byte[] cut(String id, String architecture) {
            if (keysUnavailable) {
                throw new IllegalStateException("Feature plugin publisher keys unavailable");
            }
            if (unverified.contains(id)) {
                throw new RouterPluginSnapshot.Refused(RouterPluginSnapshot.Delivery.UnverifiedCut);
            }
            return ("cut-" + id + "-" + architecture).getBytes();
        }

        @Override
        public Map<String, String> unsupported(String os, String architecture, int minor) {
            minorSeen = minor;
            return unsupported;
        }
    }

    private static String echo(String router) {
        return echo(router, "openEuler 22.03");
    }

    private static String echo(String router, String os) {
        return "{\"success\":true,\"routerUuid\":\"" + router + "\",\"guestOsType\":\"" + os + "\",\"architecture\":\"x86_64\",\"contract\":\"1.7\"}";
    }

    @Test
    public void aReconcileSendsTheSetThenOnlyWhatTheRouterLacks() throws Exception {
        FakePoster poster = new FakePoster();
        poster.replies.put("/pluginruntime/echo", echo(ROUTER));
        poster.replies.put("/pluginruntime/reconcile", "{\"success\":true,\"missing\":[\"router-probe\"],\"states\":{}}");
        poster.replies.put("/pluginruntime/apply", "{\"success\":true,\"state\":\"Running\"}");
        poster.replies.put("/pluginruntime/status", "{\"success\":true,\"states\":{\"router-probe\":{\"sha256\":\"x\",\"state\":\"Running\",\"fillInDigest\":\"d\"}}}");
        FakeSet set = new FakeSet();
        Map<String, Map<String, String>> states = new RouterPluginChannel.Sender(poster).reconcile(ROUTER, set, true);
        assertNull("after a delivery each plugin sends its fill-ins once more", states.get("router-probe").get("fillInDigest"));
        assertEquals("d", new RouterPluginChannel.Sender(poster).status(ROUTER).get("router-probe").get("fillInDigest"));
        assertEquals(Collections.singletonList("/pluginruntime/echo"), poster.paths.subList(0, 1));
        assertEquals(7, set.minorSeen);
        JsonObject reconcile = poster.bodies.get(1);
        byte[] cut = "cut-router-probe-x86_64".getBytes();
        assertEquals(ROUTER, reconcile.get("routerUuid").getAsString());
        assertEquals(3, reconcile.get("revision").getAsLong());
        assertTrue(reconcile.get("complete").getAsBoolean() && reconcile.get("lifecycle").getAsBoolean());
        assertEquals(DigestUtils.sha256Hex(cut), reconcile.getAsJsonObject("desired").get("router-probe").getAsString());
        JsonObject apply = poster.bodies.get(2);
        assertEquals("/pluginruntime/apply", poster.paths.get(2));
        assertEquals(Base64.getEncoder().encodeToString(cut), apply.get("cut").getAsString());
        assertEquals(DigestUtils.sha256Hex(cut), apply.get("sha256").getAsString());
        assertTrue("the archive must not be logged", !poster.logged.get(2).contains(apply.get("cut").getAsString()));
        assertEquals("Running", states.get("router-probe").get("state"));
    }

    @Test
    public void aRouterWithoutTheRuntimeIsRefused() throws Exception {
        FakePoster poster = new FakePoster();
        try {
            new RouterPluginChannel.Sender(poster).reconcile(ROUTER, new FakeSet(), false);
            fail("a router without the runtime was not refused");
        } catch (RouterPluginSnapshot.Refused expected) {
            assertEquals(RouterPluginSnapshot.Delivery.IncompatibleTarget, expected.delivery);
            assertTrue("no poll brings the runtime", expected.permanent);
        }
        poster.replies.put("/pluginruntime/echo", echo("ffffffffffffffffffffffffffffffff"));
        try {
            new RouterPluginChannel.Sender(poster).reconcile(ROUTER, new FakeSet(), false);
            fail("another router's answer was accepted");
        } catch (RouterPluginSnapshot.Refused expected) {
            assertEquals(RouterPluginSnapshot.Delivery.IncompatibleTarget, expected.delivery);
            assertFalse("it says nothing about this router", expected.permanent);
        }
    }

    @Test
    public void onlyASystemThatNeverTakesPluginsIsRefusedForGood() throws Exception {
        for (String os : new String[]{"VyOS 1.1.7", "unknown", ""}) {
            FakePoster poster = new FakePoster();
            poster.replies.put("/pluginruntime/echo", echo(ROUTER, os));
            try {
                new RouterPluginChannel.Sender(poster).reconcile(ROUTER, new FakeSet(), true);
                fail("a router with the system '" + os + "' was not refused");
            } catch (RouterPluginSnapshot.Refused expected) {
                assertEquals(RouterPluginSnapshot.Delivery.IncompatibleTarget, expected.delivery);
                // an agent that could not read its system may name it the next time
                assertEquals(os, "VyOS 1.1.7".equals(os), expected.permanent);
            }
            assertEquals("no set was offered", Collections.singletonList("/pluginruntime/echo"), poster.paths);
        }
    }

    @Test
    public void aPluginARouterCannotTakeStaysOutWithoutBlockingTheRest() throws Exception {
        FakePoster poster = new FakePoster();
        poster.replies.put("/pluginruntime/echo", echo(ROUTER));
        poster.replies.put("/pluginruntime/reconcile", "{\"success\":true,\"missing\":[\"router-probe\",\"revoked\"]}");
        poster.replies.put("/pluginruntime/apply", "{\"success\":false,\"refused\":true,\"error\":\"the package publisher key is revoked\"}");
        poster.replies.put("/pluginruntime/status", "{\"success\":true,\"states\":{}}");
        FakeSet set = new FakeSet();
        set.ids.add("revoked");
        set.ids.add("euler-only");
        set.ids.add("tampered");
        set.unsupported.put("euler-only", RouterPluginSnapshot.Delivery.UnsupportedOS.reason());
        set.unverified.add("tampered");
        Map<String, Map<String, String>> states = new RouterPluginChannel.Sender(poster).reconcile(ROUTER, set, true);
        JsonObject desired = poster.bodies.get(poster.paths.indexOf("/pluginruntime/reconcile")).getAsJsonObject("desired");
        assertEquals(new TreeSet<>(java.util.Arrays.asList("revoked", "router-probe")), desired.keySet());
        assertEquals("both missing packages were offered", 2,
                poster.paths.stream().filter("/pluginruntime/apply"::equals).count());
        assertEquals("Refused", states.get("euler-only").get("state"));
        assertEquals(RouterPluginSnapshot.Delivery.UnsupportedOS.reason(), states.get("euler-only").get("reason"));
        assertEquals(RouterPluginSnapshot.Delivery.UnverifiedCut.reason(), states.get("tampered").get("reason"));
        assertEquals("the package publisher key is revoked", states.get("revoked").get("reason"));

        // an empty set still goes: removals are never held back by a plugin the router cannot take
        FakePoster empty = new FakePoster();
        empty.replies.putAll(poster.replies);
        empty.replies.put("/pluginruntime/reconcile", "{\"success\":true,\"missing\":[]}");
        FakeSet only = new FakeSet();
        only.unsupported.put("router-probe", RouterPluginSnapshot.Delivery.MissingExecutable.reason());
        new RouterPluginChannel.Sender(empty).reconcile(ROUTER, only, true);
        assertEquals(0, empty.bodies.get(empty.paths.indexOf("/pluginruntime/reconcile")).getAsJsonObject("desired").size());
    }

    @Test
    public void aPluginTheManagementNodeCannotVerifyKeepsItsInstalledVersion() throws Exception {
        String installed = DigestUtils.sha256Hex("old cut");
        FakePoster poster = new FakePoster();
        poster.replies.put("/pluginruntime/echo", echo(ROUTER));
        poster.replies.put("/pluginruntime/reconcile", "{\"success\":true,\"missing\":[\"router-probe\"]}");
        poster.replies.put("/pluginruntime/apply", "{\"success\":true}");
        poster.replies.put("/pluginruntime/status", "{\"success\":true,\"states\":{\"tampered\":{\"sha256\":\""
                + installed + "\",\"state\":\"Running\"}}}");
        FakeSet set = new FakeSet();
        set.ids.add("tampered");
        set.unverified.add("tampered");
        Map<String, Map<String, String>> states = new RouterPluginChannel.Sender(poster).reconcile(ROUTER, set, true);
        JsonObject desired = poster.bodies.get(poster.paths.indexOf("/pluginruntime/reconcile")).getAsJsonObject("desired");
        assertEquals("it stays installed: its installed version is in the set", installed, desired.get("tampered").getAsString());
        assertTrue("the others still apply", poster.paths.contains("/pluginruntime/apply"));
        assertEquals(installed, set.sent.get(0).get("tampered"));
        assertTrue(states.get("tampered").get("reason").contains("keeps its installed version"));
        assertEquals("it runs on", installed, states.get("tampered").get("runs"));

        // a version the router refused or never started is missing there too
        poster.replies.put("/pluginruntime/reconcile", "{\"success\":true,\"missing\":[\"router-probe\",\"tampered\"]}");
        poster.replies.put("/pluginruntime/status", "{\"success\":true,\"states\":{\"tampered\":{\"sha256\":\""
                + installed + "\",\"state\":\"Refused\"}}}");
        poster.paths.clear();
        states = new RouterPluginChannel.Sender(poster).reconcile(ROUTER, set, true);
        assertEquals("the others still apply", 1, poster.paths.stream().filter("/pluginruntime/apply"::equals).count());
        assertFalse("it does not run", states.get("tampered").containsKey("runs"));
    }

    @Test
    public void noSetGoesWhenThePublisherKeysCannotBeRead() throws Exception {
        FakePoster poster = new FakePoster();
        poster.replies.put("/pluginruntime/echo", echo(ROUTER));
        poster.replies.put("/pluginruntime/reconcile", "{\"success\":true,\"missing\":[]}");
        FakeSet set = new FakeSet();
        set.keysUnavailable = true;
        try {
            new RouterPluginChannel.Sender(poster).reconcile(ROUTER, set, true);
            fail("a set was prepared without publisher keys");
        } catch (IllegalStateException expected) {
        }
        assertTrue("the router was sent a set", !poster.paths.contains("/pluginruntime/reconcile"));
        assertTrue(set.sent.isEmpty());
    }

    @Test
    public void aRefusedReconcileFails() throws Exception {
        FakePoster poster = new FakePoster();
        poster.replies.put("/pluginruntime/echo", echo(ROUTER));
        poster.replies.put("/pluginruntime/reconcile", "{\"success\":false,\"error\":\"stale router plugin revision\"}");
        try {
            new RouterPluginChannel.Sender(poster).reconcile(ROUTER, new FakeSet(), true);
            fail("a refused reconcile was not reported");
        } catch (IllegalStateException expected) {
            assertTrue(expected.getMessage().contains("stale"));
        }
    }

    /** A router that holds this revision, with the set zvr's answers name, and refuses what zvr refuses. */
    private static FakePoster routerAt(long held, String others) {
        FakePoster poster = new FakePoster() {
            @Override
            public String post(String path, String body, String logBody, long timeoutMillis) throws IOException {
                String reply = super.post(path, body, logBody, timeoutMillis);
                if (!path.equals("/pluginruntime/reconcile")) {
                    return reply;
                }
                long revision = new JsonParser().parse(body).getAsJsonObject().get("revision").getAsLong();
                return revision > held ? reply : "{\"success\":false,\"error\":\"" + (revision < held
                        ? "stale router plugin revision " + revision + ", the router has " + held
                        : others) + "\"}";
            }
        };
        poster.replies.put("/pluginruntime/echo", echo(ROUTER));
        poster.replies.put("/pluginruntime/reconcile", "{\"success\":true,\"missing\":[\"router-probe\"]}");
        poster.replies.put("/pluginruntime/apply", "{\"success\":true,\"state\":\"Running\"}");
        poster.replies.put("/pluginruntime/status", "{\"success\":true,\"revision\":" + held + ",\"states\":{}}");
        return poster;
    }

    private static List<Long> revisions(FakePoster poster, String path) {
        List<Long> found = new ArrayList<>();
        for (int i = 0; i < poster.paths.size(); i++) {
            if (poster.paths.get(i).equals(path)) {
                found.add(poster.bodies.get(i).get("revision").getAsLong());
            }
        }
        return found;
    }

    @Test
    public void aRouterAheadOfThePlatformGetsTheSetAboveItsRevision() throws Exception {
        // the platform's database was restored to an earlier state, or a changed message reached the router
        String conflict = "router plugin revision 3 conflicts with the set the router has";
        for (long held : new long[]{9, 3}) {
            FakePoster poster = routerAt(held, conflict);
            new RouterPluginChannel.Sender(poster).reconcile(ROUTER, new FakeSet(), true);
            assertEquals(java.util.Arrays.asList(3L, held + 1), revisions(poster, "/pluginruntime/reconcile"));
            assertEquals("the package goes with the set the router took", Collections.singletonList(held + 1),
                    revisions(poster, "/pluginruntime/apply"));
        }
    }

    @Test
    public void aSetRefusedForAnotherReasonIsNotSentAgain() throws Exception {
        FakePoster poster = routerAt(3, "cannot remove router plugin router-probe: device busy");
        try {
            new RouterPluginChannel.Sender(poster).reconcile(ROUTER, new FakeSet(), true);
            fail("a refused reconcile was not reported");
        } catch (IllegalStateException expected) {
            assertTrue(expected.getMessage().contains("device busy"));
        }
        assertEquals(Collections.singletonList(3L), revisions(poster, "/pluginruntime/reconcile"));
    }

    @Test
    public void onlyTheRouterPluginServicesReachRuntimeAndProgramPaths() {
        for (String path : new String[]{"/pluginruntime/fillins", "pluginruntime/reconcile", "//pluginruntime/fillins",
                "/plugin/other/op", "/x/../pluginruntime/fillins", "/./plugin/other", "/%70luginruntime/fillins",
                "/plugin", "../plugin/a", null}) {
            assertTrue(path + " is not reserved", RouterPluginChannel.reservedPath(path));
        }
        for (String path : new String[]{"/init", "/configurenic", "/pluginsx", "/haproxy/plugin", "/eip/create"}) {
            assertTrue(path + " is reserved", !RouterPluginChannel.reservedPath(path));
        }
        assertTrue(RouterPluginChannel.failure(notFound()) instanceof RouterPluginChannel.NotFound);
        org.zstack.header.errorcode.ErrorCode timeout = new org.zstack.header.errorcode.ErrorCode();
        timeout.setDetails("timeout after 4040 ms");
        assertTrue(!(RouterPluginChannel.failure(timeout) instanceof RouterPluginChannel.NotFound));
    }

    @Test
    public void aPluginCommandGoesToItsOwnPathOnly() {
        FakePoster poster = new FakePoster();
        poster.replies.put("/plugin/router-probe/echo", "{\"success\":true,\"error\":\"\",\"reply\":{\"a\":1}}");
        RouterPluginChannel channel = new RouterPluginChannel(ROUTER, "router-probe", poster);
        assertEquals("{\"a\":1}", channel.apply("echo", "{\"a\":1}"));
        assertEquals("{\"a\":1}", poster.bodies.get(0).toString());
        for (String op : new String[]{"../x", "a/b", "", null}) {
            try {
                channel.apply(op, "{}");
                fail("operation " + op + " accepted");
            } catch (IllegalArgumentException expected) {
            }
        }
        try {
            channel.apply("echo", "not json");
            fail("a body that is not JSON was sent");
        } catch (IllegalArgumentException expected) {
        }
        poster.replies.put("/plugin/router-probe/broken", "{\"success\":false,\"error\":\"router plugin router-probe is not running on this router\"}");
        try {
            channel.apply("broken", "{}");
            fail("a failed command succeeded");
        } catch (IllegalStateException expected) {
            assertTrue(expected.getMessage().contains("not running"));
        }
    }
}
