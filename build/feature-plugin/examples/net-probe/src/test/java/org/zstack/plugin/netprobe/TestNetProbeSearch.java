package org.zstack.plugin.netprobe;

import org.junit.Test;
import org.zstack.header.host.HostVO;

import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static org.junit.Assert.assertEquals;

public class TestNetProbeSearch {
    private static NetProbeTaskVO task(String uuid, String name, String hostUuid) {
        NetProbeTaskVO task = new NetProbeTaskVO();
        task.setUuid(uuid);
        task.setName(name);
        task.setHostUuid(hostUuid);
        return task;
    }

    private static HostVO host(String uuid, String zoneUuid) {
        HostVO host = new HostVO();
        host.setUuid(uuid);
        host.setZoneUuid(zoneUuid);
        return host;
    }

    @Test
    public void filtersByOwningHostZoneBeforeApplyingLimit() {
        List<NetProbeTaskVO> tasks = Arrays.asList(
                task("a", "Database backup", "east-host"),
                task("b", "Database monitor", "west-host"),
                task("c", "database probe", "east-host"),
                task("d", "Database orphan", "missing-host"),
                task("e", "unrelated", "east-host"),
                task("f", "Database x", "east-host"),
                task("g", "Database z", "east-host"));
        Map<String, String> zones = new HashMap<>();
        zones.put("east-host", "zone-east");
        zones.put("west-host", "zone-west");

        List<NetProbeSearchInventory> east = NetProbeManager.searchInventories(tasks, zones, " DATA ", "zone-east", 1);
        assertEquals(1, east.size());
        assertEquals("a", east.get(0).getUuid());
        assertEquals("Database backup", east.get(0).getName());
        assertEquals("zone-east", east.get(0).getZoneUuid());

        List<NetProbeSearchInventory> allZones = NetProbeManager.searchInventories(tasks, zones, "database", null, 10);
        assertEquals(5, allZones.size());
        assertEquals(Arrays.asList("a", "b", "c", "f", "g"), Arrays.asList(
                allZones.get(0).getUuid(), allZones.get(1).getUuid(), allZones.get(2).getUuid(),
                allZones.get(3).getUuid(), allZones.get(4).getUuid()));
        assertEquals(0, NetProbeManager.searchInventories(tasks, zones, "database", "zone-east", 0).size());
    }
}
