package org.zstack.kvm.memory;

import org.zstack.utils.gson.JSONObjectUtil;

import javax.persistence.*;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;

/** Public Host memory state for QueryHostMemoryState, refreshed from MemoryStateVO by the presentation rules. */
@Entity
@Table
public class HostMemoryStateVO {
    @Id @Column(length = 32)
    private String hostUuid;
    public String getHostUuid() { return hostUuid; }
    public void setHostUuid(String value) { hostUuid = value; }

    @Column(nullable = false, length = 32)
    private String status;
    public String getStatus() { return status; }
    public void setStatus(String value) { status = value; }

    @Column(nullable = false, length = 32)
    private String featureState;
    public String getFeatureState() { return featureState; }
    public void setFeatureState(String value) { featureState = value; }

    @Column(length = 32)
    private String zramState;
    public String getZramState() { return zramState; }
    public void setZramState(String value) { zramState = value; }

    @Column(length = 2048)
    private String reason;
    public String getReason() { return reason; }
    public void setReason(String value) { reason = value; }

    @Column(columnDefinition = "TEXT")
    @Convert(converter = ActionsConverter.class)
    private List<String> allowedActions;
    public List<String> getAllowedActions() { return allowedActions; }
    public void setAllowedActions(List<String> value) { allowedActions = value; }

    @Column(length = 32)
    private String activeJobUuid;
    public String getActiveJobUuid() { return activeJobUuid; }
    public void setActiveJobUuid(String value) { activeJobUuid = value; }

    @Column
    private Long lastObservedAt;
    public Long getLastObservedAt() { return lastObservedAt; }
    public void setLastObservedAt(Long value) { lastObservedAt = value; }

    @Column(columnDefinition = "TEXT")
    @Convert(converter = CapabilityConverter.class)
    private LinkedHashMap swapDirectCapability;
    public LinkedHashMap getSwapDirectCapability() { return swapDirectCapability; }
    public void setSwapDirectCapability(LinkedHashMap value) { swapDirectCapability = value; }

    @Column(nullable = false)
    private java.sql.Timestamp createDate;
    public java.sql.Timestamp getCreateDate() { return createDate; }
    public void setCreateDate(java.sql.Timestamp value) { createDate = value; }

    @Column(nullable = false)
    private java.sql.Timestamp lastOpDate;
    public java.sql.Timestamp getLastOpDate() { return lastOpDate; }
    public void setLastOpDate(java.sql.Timestamp value) { lastOpDate = value; }

    @PrePersist
    private void onCreate() {
        java.sql.Timestamp now = new java.sql.Timestamp(System.currentTimeMillis());
        if (createDate == null) {
            createDate = now;
        }
        lastOpDate = now;
    }

    @PreUpdate
    private void onUpdate() { lastOpDate = new java.sql.Timestamp(System.currentTimeMillis()); }

    // The columns hold JSON; a query that names its fields reads them without HostMemoryStateInventory.valueOf.
    @Converter
    public static class ActionsConverter implements AttributeConverter<List<String>, String> {
        @Override public String convertToDatabaseColumn(List<String> value) {
            return value == null ? null : JSONObjectUtil.toJsonString(value);
        }
        @Override public List<String> convertToEntityAttribute(String json) {
            return json == null ? null : JSONObjectUtil.toObject(json, ArrayList.class);
        }
    }

    @Converter
    public static class CapabilityConverter implements AttributeConverter<LinkedHashMap, String> {
        @Override public String convertToDatabaseColumn(LinkedHashMap value) {
            return value == null ? null : JSONObjectUtil.toJsonString(value);
        }
        @Override public LinkedHashMap convertToEntityAttribute(String json) {
            return json == null ? null : JSONObjectUtil.toObject(json, LinkedHashMap.class);
        }
    }
}
