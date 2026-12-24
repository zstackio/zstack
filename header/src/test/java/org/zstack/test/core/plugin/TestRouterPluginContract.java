package org.zstack.test.core.plugin;

import org.junit.Test;
import org.zstack.header.plugin.contract.ContractVersion;
import org.zstack.header.plugin.contract.RouterFillInSet;
import org.zstack.header.plugin.sdk.PluginSdk;
import org.zstack.header.plugin.contract.RouterFillIns;
import org.zstack.header.plugin.contract.RouterPluginCommands;

import java.util.Collections;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

public class TestRouterPluginContract {
    @Test
    public void theRouterRuntimeIsContractOneSeven() {
        assertEquals(7, ContractVersion.requiredMinor(Collections.singletonMap("contract", ">=1.7")));
        try {
            ContractVersion.requiredMinor(Collections.singletonMap("contract", ">=1.10"));
            fail("a contract this platform does not provide was accepted");
        } catch (IllegalArgumentException expected) {
        }
        assertEquals("1.7", RouterPluginCommands.class.getAnnotation(PluginSdk.class).since());
        assertEquals("1.7", RouterFillIns.class.getAnnotation(PluginSdk.class).since());
    }

    @Test
    public void aFillInSetHoldsWhatTheRouterTakes() {
        RouterFillInSet set = new RouterFillInSet()
                .haproxyServer("*", "*", "ssl verify none")
                .haproxyFrontend("0123456789abcdef0123456789abcdef", "acl a hdr(host) -i a.example.com")
                .firewallChain("ZSP0123abcdobs", "-j RETURN")
                .firewallJump("observe", "in", "*", "ZSP0123abcdobs", "ipv4")
                .dnsmasq("address=/a.local/192.0.2.1")
                .file("ca.pem", new byte[]{1, 2, 3});
        assertEquals("ssl verify none", set.getHaproxy().get("*").getServer().get("*"));
        assertEquals(1, set.getHaproxy().get("0123456789abcdef0123456789abcdef").getFrontend().size());
        assertEquals(1, set.getFirewallJumps().size());
        assertEquals(3, set.getFiles().get("ca.pem").length);
        assertTrue(new RouterFillInSet().isEmpty());
    }

    @Test
    public void aFillInSetRefusesWhatCannotBeSent() {
        Runnable[] bad = {
                () -> new RouterFillInSet().haproxyGlobal("", "x"),
                () -> new RouterFillInSet().haproxyGlobal("not-a-listener", "x"),
                () -> new RouterFillInSet().haproxyGlobal("*", "a\nb"),
                () -> new RouterFillInSet().haproxyGlobal("*", new String(new char[513]).replace('\0', 'x')),
                () -> new RouterFillInSet().firewallJump("first", "in", "*", "ZSPx", "ipv4"),
                () -> new RouterFillInSet().firewallJump("observe", "in", "*", "ZSPx", "ipx"),
                () -> new RouterFillInSet().file("../x", new byte[1]),
                () -> new RouterFillInSet().file("a", new byte[64 * 1024 + 1]),
                () -> new RouterFillInSet().dnsmasq(""),
        };
        for (Runnable r : bad) {
            try {
                r.run();
                fail("accepted");
            } catch (IllegalArgumentException expected) {
            }
        }
    }

    @Test
    public void aFillInSetTakesTheRoutersFileCeilings() {
        assertEquals(128, RouterFillInSet.MAX_FILES);
        assertEquals(64 * 1024, RouterFillInSet.MAX_FILE);
        assertEquals(4 * 1024 * 1024, RouterFillInSet.MAX_FILE_BYTES);
        RouterFillInSet many = new RouterFillInSet();
        for (int i = 0; i < RouterFillInSet.MAX_FILES; i++) {
            many.file("f" + i, new byte[16]);
        }
        many.file("f0", new byte[32]);
        try {
            many.file("one-more", new byte[1]);
            fail("a file past the count was accepted");
        } catch (IllegalArgumentException expected) {
        }
        RouterFillInSet big = new RouterFillInSet();
        for (int i = 0; i < RouterFillInSet.MAX_FILE_BYTES / RouterFillInSet.MAX_FILE; i++) {
            big.file("f" + i, new byte[RouterFillInSet.MAX_FILE]);
        }
        try {
            big.file("over", new byte[1]);
            fail("more than 4 MiB of files was accepted");
        } catch (IllegalArgumentException expected) {
        }
        big.file("f0", new byte[RouterFillInSet.MAX_FILE]);
    }
}
