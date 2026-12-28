package org.zstack.compute.vm;

import org.junit.Test;
import org.zstack.header.network.l3.L3NetworkInventory;
import org.zstack.header.vm.VmNicInventory;
import org.zstack.header.vm.VmNicSpec;

import java.util.Arrays;
import java.util.Collections;
import java.util.List;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertSame;
import static org.junit.Assert.assertThrows;
import static org.junit.Assert.assertTrue;

public class VmAllocateNicIpFlowTest {
    private static VmNicInventory nic(String uuid, String l3Uuid) {
        VmNicInventory nic = new VmNicInventory();
        nic.setUuid(uuid);
        nic.setL3NetworkUuid(l3Uuid);
        return nic;
    }

    private static VmNicSpec spec(String l3Uuid) {
        L3NetworkInventory l3 = new L3NetworkInventory();
        l3.setUuid(l3Uuid);
        return new VmNicSpec(Collections.singletonList(l3));
    }

    @Test
    public void bindsEachClonedNicOnTheSameL3ToItsOwnAddressRequest() {
        VmNicSpec first = spec("l3");
        VmNicSpec second = spec("l3");
        List<VmAllocateNicIpFlow.NicAllocation> allocations = VmAllocateNicIpFlow.bindNics(
                Arrays.asList(nic("nic-1", "l3"), nic("nic-2", "l3")), Arrays.asList(first, second));

        assertEquals(2, allocations.size());
        assertEquals("nic-1", allocations.get(0).nicUuid);
        assertSame(first.getL3Invs().get(0), allocations.get(0).network);
        assertEquals("nic-2", allocations.get(1).nicUuid);
        assertSame(second.getL3Invs().get(0), allocations.get(1).network);
    }

    @Test
    public void skipsEmptySpecsAndPreservesRepeatedAndInterleavedNetworks() {
        VmNicSpec repeated = spec("a");
        VmNicSpec empty = new VmNicSpec(Collections.emptyList());
        List<VmAllocateNicIpFlow.NicAllocation> allocations = VmAllocateNicIpFlow.bindNics(
                Arrays.asList(nic("nic-1", "a"), nic("nic-2", "b"), nic("nic-3", "a")),
                Arrays.asList(empty, repeated, spec("b"), empty, repeated));

        assertEquals(3, allocations.size());
        assertEquals("nic-1", allocations.get(0).nicUuid);
        assertEquals("nic-2", allocations.get(1).nicUuid);
        assertEquals("b", allocations.get(1).network.getUuid());
        assertEquals("nic-3", allocations.get(2).nicUuid);
        assertEquals("a", allocations.get(2).network.getUuid());
    }

    @Test
    public void acceptsAnEmptyNicListWhenThereIsNothingToAllocate() {
        assertTrue(VmAllocateNicIpFlow.bindNics(Collections.emptyList(), Collections.emptyList()).isEmpty());
    }

    @Test
    public void rejectsMissingNicsInsteadOfReusingAnExistingNic() {
        assertThrows(IllegalStateException.class, () -> VmAllocateNicIpFlow.bindNics(
                Collections.singletonList(nic("nic-1", "l3")), Arrays.asList(spec("l3"), spec("l3"))));
    }

    @Test
    public void rejectsAnUnrelatedL3BeforeAllocatingAddresses() {
        assertThrows(IllegalStateException.class, () -> VmAllocateNicIpFlow.bindNics(
                Collections.singletonList(nic("nic-1", "a")), Collections.singletonList(spec("b"))));
    }
}
