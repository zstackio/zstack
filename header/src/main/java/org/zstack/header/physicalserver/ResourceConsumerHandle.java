package org.zstack.header.physicalserver;

public class ResourceConsumerHandle {
    public static final String SYSTEMD_UNIT = "SYSTEMD_UNIT";

    private String handleType;
    private String value;
    private String serviceName;
    private boolean optional;
    private boolean restartable;
    private Long memoryMin;
    private Boolean disableSwap;
    private Integer oomScoreAdjust;

    public ResourceConsumerHandle() {
    }

    public String getHandleType() {
        return handleType;
    }

    public void setHandleType(String handleType) {
        this.handleType = handleType;
    }

    public String getValue() {
        return value;
    }

    public void setValue(String value) {
        this.value = value;
    }

    public String getServiceName() {
        return serviceName;
    }

    public void setServiceName(String serviceName) {
        this.serviceName = serviceName;
    }

    public boolean isOptional() {
        return optional;
    }

    public void setOptional(boolean optional) {
        this.optional = optional;
    }

    public boolean isRestartable() {
        return restartable;
    }

    public void setRestartable(boolean restartable) {
        this.restartable = restartable;
    }

    public Long getMemoryMin() {
        return memoryMin;
    }

    public void setMemoryMin(Long memoryMin) {
        this.memoryMin = memoryMin;
    }

    public Boolean getDisableSwap() {
        return disableSwap;
    }

    public void setDisableSwap(Boolean disableSwap) {
        this.disableSwap = disableSwap;
    }

    public Integer getOomScoreAdjust() {
        return oomScoreAdjust;
    }

    public void setOomScoreAdjust(Integer oomScoreAdjust) {
        this.oomScoreAdjust = oomScoreAdjust;
    }

}
