package org.zstack.kvm.memory;

import org.zstack.header.query.Unqueryable;
import org.zstack.header.search.Inventory;
import org.zstack.utils.gson.JSONObjectUtil;

import java.sql.Timestamp;
import java.util.*;

/** Public Host memory state; no savings, which come from GetMemorySummary. */
@Inventory(mappingVOClass = HostMemoryStateVO.class)
public class HostMemoryStateInventory {
    private String hostUuid;
    private String status;
    private String featureState;
    private String zramState;
    private String reason;
    private List<String> allowedActions;
    private String activeJobUuid;
    private Long lastObservedAt;
    @Unqueryable
    private LinkedHashMap swapDirectCapability;
    private Timestamp createDate;
    private Timestamp lastOpDate;

    public static HostMemoryStateInventory valueOf(HostMemoryStateVO vo) {
        HostMemoryStateInventory inventory = new HostMemoryStateInventory();
        inventory.hostUuid = vo.getHostUuid();
        inventory.status = vo.getStatus();
        inventory.featureState = vo.getFeatureState();
        inventory.zramState = vo.getZramState();
        inventory.reason = vo.getReason();
        inventory.allowedActions = vo.getAllowedActions() == null ? Collections.emptyList()
                : JSONObjectUtil.toObject(vo.getAllowedActions(), ArrayList.class);
        inventory.activeJobUuid = vo.getActiveJobUuid();
        inventory.lastObservedAt = vo.getLastObservedAt();
        inventory.swapDirectCapability = vo.getSwapDirectCapability() == null ? null
                : JSONObjectUtil.toObject(vo.getSwapDirectCapability(), LinkedHashMap.class);
        inventory.createDate = vo.getCreateDate();
        inventory.lastOpDate = vo.getLastOpDate();
        return inventory;
    }

    public static List<HostMemoryStateInventory> valueOf(Collection<HostMemoryStateVO> vos) {
        List<HostMemoryStateInventory> inventories = new ArrayList<>(vos.size());
        for (HostMemoryStateVO vo : vos) { inventories.add(valueOf(vo)); }
        return inventories;
    }

    public static HostMemoryStateInventory __example__() {
        HostMemoryStateInventory inventory = new HostMemoryStateInventory();
        inventory.setHostUuid("1234567890abcdef1234567890abcdef");
        inventory.setStatus("Applied");
        inventory.setFeatureState("Active");
        inventory.setZramState("Active");
        inventory.setAllowedActions(Arrays.asList("query", "pause", "drain"));
        inventory.setLastObservedAt(1791583200000L);
        return inventory;
    }

    public String getHostUuid() { return hostUuid; }
    public void setHostUuid(String value) { hostUuid = value; }
    public String getStatus() { return status; }
    public void setStatus(String value) { status = value; }
    public String getFeatureState() { return featureState; }
    public void setFeatureState(String value) { featureState = value; }
    public String getZramState() { return zramState; }
    public void setZramState(String value) { zramState = value; }
    public String getReason() { return reason; }
    public void setReason(String value) { reason = value; }
    public List<String> getAllowedActions() { return allowedActions; }
    public void setAllowedActions(List<String> value) { allowedActions = value; }
    public String getActiveJobUuid() { return activeJobUuid; }
    public void setActiveJobUuid(String value) { activeJobUuid = value; }
    public Long getLastObservedAt() { return lastObservedAt; }
    public void setLastObservedAt(Long value) { lastObservedAt = value; }
    public LinkedHashMap getSwapDirectCapability() { return swapDirectCapability; }
    public void setSwapDirectCapability(LinkedHashMap value) { swapDirectCapability = value; }
    public Timestamp getCreateDate() { return createDate; }
    public void setCreateDate(Timestamp value) { createDate = value; }
    public Timestamp getLastOpDate() { return lastOpDate; }
    public void setLastOpDate(Timestamp value) { lastOpDate = value; }
}
