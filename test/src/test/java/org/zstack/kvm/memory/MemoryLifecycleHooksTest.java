package org.zstack.kvm.memory;

import org.junit.Test;

import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static org.junit.Assert.*;

public class MemoryLifecycleHooksTest {
    @Test
    public void ksmOnlyStateDoesNotCreateMigrationPoolHold() {
        assertFalse(MemoryLifecycleHooks.hasPoolGeneration("{\"ksm\":{\"pagesSharing\":100}}"));
        assertFalse(MemoryLifecycleHooks.hasPoolGeneration("{\"managed\":true,\"zram\":{\"enabled\":false}}"));
    }

    @Test
    public void vmAccountingCounterIsNotAPoolIdentity() {
        assertFalse(MemoryLifecycleHooks.hasPoolGeneration(
                "{\"host_zram\":{\"pool_generation\":\"\"},\"vm_accounting\":{\"inventory\":{\"pool_generation\":0}}}"));
    }

    @Test
    public void nestedZramPoolGenerationIsRecognized() {
        assertTrue(MemoryLifecycleHooks.hasPoolGeneration(
                "{\"host_zram\":{\"pool_generation\":\"pool-1\"}}"));
        assertTrue(MemoryLifecycleHooks.hasPoolGeneration(
                "{\"zram\":{\"poolGeneration\":\"pool-2\"}}"));
    }

    @Test
    public void vmGenerationSupportsAgentNamingAndMissingIdentityFailsClosed() {
        MemoryAgentResponse response = new MemoryAgentResponse();
        Map<String, Object> vm = new HashMap<>();
        vm.put("instance_generation", "instance-7");
        response.state = Collections.singletonMap("vms", Collections.singletonMap("vm-1", vm));
        assertEquals("instance-7", MemoryLifecycleHooks.instanceGeneration(response, "vm-1"));
        assertNull(MemoryLifecycleHooks.instanceGeneration(response, "vm-2"));
    }

    @Test public void aMigrationReportsTheMethodItUsedAndWhyItWentTheOrdinaryWay() {
        Map<String, Object> direct = Collections.singletonMap("mode", "full");
        assertArrayEquals(new String[]{"cold-page-direct", null},
                MemoryLifecycleHooks.migrationOutcome(new String[]{"cold-page-direct", null}, direct, Collections.emptyMap()));
        assertArrayEquals(new String[]{"ordinary", "SOURCE_MIGRATION_HOLD_UNCONFIRMED"}, MemoryLifecycleHooks.migrationOutcome(
                new String[]{"ordinary", "SOURCE_MIGRATION_HOLD_UNCONFIRMED"}, null, null));
        // The Agent fell back after a direct method was chosen.
        assertArrayEquals(new String[]{"ordinary", "TARGET_SWAP_DISK_CHANGED"}, MemoryLifecycleHooks.migrationOutcome(
                new String[]{"cold-page-direct", null}, direct, Collections.singletonMap("fallback", "TARGET_SWAP_DISK_CHANGED")));
        assertNull(MemoryLifecycleHooks.migrationOutcome((String[]) null, direct, null));
    }

    @Test public void aFailedDirectMigrationIsNamedOnlyWhileTheVmIsLeftAtTheSource() {
        Map<String, Object> direct = Collections.singletonMap("mode", "full");
        String unreadable = "operation failed: migration out job: x-swap-direct: "
                + "the swap device cannot give back the page at 0x7f000 of pc.ram";
        assertTrue(MemoryLifecycleHooks.directMigrationFailed(direct, null, unreadable));
        assertTrue(MemoryLifecycleHooks.sourceMemoryUnreadable(unreadable));
        String refused = "operation failed: migration out job: unexpectedly failed";
        assertTrue(MemoryLifecycleHooks.directMigrationFailed(direct, Collections.emptyMap(), refused));
        assertFalse(MemoryLifecycleHooks.sourceMemoryUnreadable(refused));
        assertFalse(MemoryLifecycleHooks.sourceMemoryUnreadable(null));
        // QEMU ended at the source: the VM no longer runs there.
        assertFalse(MemoryLifecycleHooks.directMigrationFailed(direct, null, "operation failed: domain is not running"));
        // The ordinary way, chosen from the start or by the Agent.
        assertFalse(MemoryLifecycleHooks.directMigrationFailed(null, null, refused));
        assertFalse(MemoryLifecycleHooks.directMigrationFailed(direct,
                Collections.singletonMap("fallback", "TARGET_SWAP_DISK_CHANGED"), refused));
    }

    @Test public void aRoundOfAgentCallsReportsItsFailuresOnceWhenTheLastOneReturns() {
        List<String> errors = new ArrayList<>();
        MemoryLifecycleHooks.Round round = new MemoryLifecycleHooks.Round("Host[host-a] VM bindings", 3, errors::add);
        round.finished("vm-1", null);
        round.finished("vm-2", "AGENT_UNREACHABLE");
        assertTrue("the round is not over yet", errors.isEmpty());
        round.finished("vm-3", "VM_NOT_FOUND");
        assertEquals(1, errors.size());
        assertTrue(errors.get(0), errors.get(0).contains("vm-2") && errors.get(0).contains("vm-3") && !errors.get(0).contains("vm-1"));
        List<String> quiet = new ArrayList<>();
        new MemoryLifecycleHooks.Round("Host[host-a] VM bindings", 1, quiet::add).finished("vm-1", null);
        assertTrue(quiet.isEmpty());
    }

    @Test
    public void writebackPagesReadsColdBytesStoredAsJsonNumbers() {
        Map<String, Object> state = new HashMap<>();
        state.put("backingPages", "1");
        state.put("backingEstimate", "partial");
        state.put("coldBytes", 4294967296.0);
        assertEquals("1048576", MemoryLifecycleHooks.writebackPages(state));
        state.put("coldBytes", "8192");
        assertEquals("2", MemoryLifecycleHooks.writebackPages(state));
        state.put("coldBytes", null);
        assertEquals("1", MemoryLifecycleHooks.writebackPages(state));
    }
}

