package org.zstack.kvm.memory;

import org.zstack.header.longjob.LongJobInventory;
import org.zstack.header.message.APIEvent;
import org.zstack.header.rest.RestResponse;

@RestResponse(allTo = "inventory")
public class APIReleaseHostMemoryWritebackBackendEvent extends APIEvent {
    private LongJobInventory inventory;
    public LongJobInventory getInventory() { return inventory; }
    public void setInventory(LongJobInventory value) { inventory = value; }

    public APIReleaseHostMemoryWritebackBackendEvent() { }
    public APIReleaseHostMemoryWritebackBackendEvent(String apiId) { super(apiId); }

    public static APIReleaseHostMemoryWritebackBackendEvent __example__() {
        APIReleaseHostMemoryWritebackBackendEvent event = new APIReleaseHostMemoryWritebackBackendEvent();
        LongJobInventory inventory = new LongJobInventory();
        inventory.setUuid(uuid());
        event.setInventory(inventory);
        return event;
    }
}
