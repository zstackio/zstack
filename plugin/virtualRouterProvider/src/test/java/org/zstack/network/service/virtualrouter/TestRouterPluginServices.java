package org.zstack.network.service.virtualrouter;

import com.google.gson.JsonObject;
import org.junit.Test;
import org.zstack.header.core.Completion;
import org.zstack.header.core.ReturnValueCompletion;
import org.zstack.header.errorcode.ErrorCode;
import org.zstack.header.plugin.contract.RouterFillInSet;

import java.util.HashMap;
import java.util.Map;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;

public class TestRouterPluginServices {
    private static final String ROUTER = "0123456789abcdef0123456789abcdef";
    private static final String PEER = "fedcba9876543210fedcba9876543210";

    static class Fixture extends RouterPluginServices {
        final Map<String, TestRouterPluginChannel.FakePoster> posters = new HashMap<>();
        String plugin = "router-probe";

        Fixture() {
            runner = Runnable::run;
            for (String r : new String[]{ROUTER, PEER}) {
                TestRouterPluginChannel.FakePoster p = new TestRouterPluginChannel.FakePoster();
                p.replies.put("/plugin/router-probe/echo", "{\"success\":true,\"reply\":{\"from\":\"" + r + "\"}}");
                p.replies.put("/pluginruntime/fillins", "{\"success\":true}");
                posters.put(r, p);
            }
        }

        @Override
        ErrorCode error(String fmt, Object... args) {
            ErrorCode e = new ErrorCode();
            e.setCode("TEST");
            e.setDetails(String.format(fmt, args));
            return e;
        }

        @Override
        String pluginOf(Object caller) {
            if (caller == null) {
                throw new IllegalArgumentException("not a feature plugin's object");
            }
            return plugin;
        }

        @Override
        RouterPluginChannel.Poster posterFor(String routerUuid) {
            RouterPluginChannel.Poster p = posters.get(routerUuid);
            if (p == null) {
                throw new IllegalStateException("router not reachable");
            }
            return p;
        }

        @Override
        String peerOf(String routerUuid) {
            return ROUTER.equals(routerUuid) ? PEER : null;
        }
    }

    private static <T> ReturnValueCompletion<T> capture(AtomicReference<T> ok, AtomicReference<ErrorCode> failed) {
        return new ReturnValueCompletion<T>(null) {
            @Override
            public void success(T returnValue) {
                ok.set(returnValue);
            }

            @Override
            public void fail(ErrorCode errorCode) {
                failed.set(errorCode);
            }
        };
    }

    @Test
    public void aCommandReachesOnlyTheCallersOwnProgramOnBothHaRouters() {
        Fixture f = new Fixture();
        AtomicReference<Map<String, String>> ok = new AtomicReference<>();
        AtomicReference<ErrorCode> failed = new AtomicReference<>();
        f.postWithPeer(this, ROUTER, "echo", "{}", capture(ok, failed));
        assertEquals(null, failed.get());
        assertEquals("{\"from\":\"" + PEER + "\"}", ok.get().get(PEER));
        assertEquals("/plugin/router-probe/echo", f.posters.get(ROUTER).paths.get(0));

        AtomicReference<String> one = new AtomicReference<>();
        f.post(this, ROUTER, "../pluginruntime/fillins", "{}", capture(one, failed));
        assertNotNull("a path outside the plugin's own was posted", failed.get());
        failed.set(null);
        f.post(null, ROUTER, "echo", "{}", capture(one, failed));
        assertNotNull("a caller that is no plugin was served", failed.get());
    }

    @Test
    public void aPeerFailureIsReported() {
        Fixture f = new Fixture();
        f.posters.get(PEER).replies.put("/plugin/router-probe/echo", "{\"success\":false,\"error\":\"router plugin router-probe is not running on this router\"}");
        AtomicReference<Map<String, String>> ok = new AtomicReference<>();
        AtomicReference<ErrorCode> failed = new AtomicReference<>();
        f.postWithPeer(this, ROUTER, "echo", "{}", capture(ok, failed));
        assertNotNull(failed.get());
        assertTrue(failed.get().getDetails().contains(PEER));
    }

    @Test
    public void aFillInSetGoesWithThePluginIdOfTheCaller() {
        Fixture f = new Fixture();
        RouterFillInSet set = new RouterFillInSet().haproxyServer("*", "*", "ssl verify none").dnsmasq("address=/a.local/192.0.2.1")
                .file("ca.pem", new byte[]{1, 2}).firewallChain6("ZSP0123abcdo6", "-j RETURN")
                .firewallJump("observe", "in", "*", "ZSP0123abcdo6", "ipv6");
        AtomicReference<ErrorCode> failed = new AtomicReference<>();
        boolean[] done = {false};
        f.setWithPeer(this, ROUTER, set, new Completion(null) {
            @Override
            public void success() {
                done[0] = true;
            }

            @Override
            public void fail(ErrorCode errorCode) {
                failed.set(errorCode);
            }
        });
        assertTrue(failed.get() == null && done[0]);
        JsonObject body = f.posters.get(PEER).bodies.get(0);
        assertEquals("/pluginruntime/fillins", f.posters.get(PEER).paths.get(0));
        assertEquals(PEER, body.get("routerUuid").getAsString());
        assertEquals("router-probe", body.get("pluginId").getAsString());
        assertTrue(body.get("complete").getAsBoolean() && body.get("generation").getAsLong() > 0);
        assertEquals("ssl verify none", body.getAsJsonObject("haproxy").getAsJsonObject("*").getAsJsonObject("server").get("*").getAsString());
        assertEquals("AQI=", body.getAsJsonObject("files").get("ca.pem").getAsString());
        assertEquals("ipv6", body.getAsJsonObject("firewall").getAsJsonArray("jumps").get(0).getAsJsonObject().get("family").getAsString());
        assertTrue(!f.posters.get(PEER).logged.get(0).contains("AQI="));
        long first = body.get("generation").getAsLong();
        f.set(this, ROUTER, new RouterFillInSet(), new Completion(null) {
            @Override
            public void success() {
            }

            @Override
            public void fail(ErrorCode errorCode) {
                failed.set(errorCode);
            }
        });
        assertTrue(f.posters.get(ROUTER).bodies.get(1).get("generation").getAsLong() > first);
    }
}
