package org.zstack.header.vm;

import org.zstack.header.message.NeedReplyMessage;

public class ChangeVmStateMsg extends NeedReplyMessage implements VmInstanceMessage {
    private String vmInstanceUuid;
    private String stateEvent;
    private boolean queuedInVm = true;

    public boolean isQueuedInVm() {
        return queuedInVm;
    }

    public void setQueuedInVm(boolean queuedInVm) {
        this.queuedInVm = queuedInVm;
    }

    @Override
    public String getVmInstanceUuid() {
        return vmInstanceUuid;
    }

    public String getStateEvent() {
        return stateEvent;
    }

    public void setStateEvent(String stateEvent) {
        this.stateEvent = stateEvent;
    }


    public void setVmInstanceUuid(String vmInstanceUuid) {
        this.vmInstanceUuid = vmInstanceUuid;
    }
}
