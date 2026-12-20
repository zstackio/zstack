package org.zstack.plugin.netprobe;

public class NetProbeSearchInventory {
    private String uuid;
    private String name;
    private String zoneUuid;

    public static NetProbeSearchInventory valueOf(NetProbeTaskVO task, String zoneUuid) {
        NetProbeSearchInventory inventory = new NetProbeSearchInventory();
        inventory.uuid = task.getUuid();
        inventory.name = task.getName();
        inventory.zoneUuid = zoneUuid;
        return inventory;
    }

    public String getUuid() { return uuid; }
    public String getName() { return name; }
    public String getZoneUuid() { return zoneUuid; }
}
