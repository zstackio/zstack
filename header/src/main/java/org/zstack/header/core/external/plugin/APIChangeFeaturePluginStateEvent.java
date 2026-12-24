package org.zstack.header.core.external.plugin;

import org.zstack.header.message.APIEvent;
import org.zstack.header.rest.RestResponse;

import java.util.Collections;
import java.util.List;

@RestResponse(fieldsTo = {"inventories"})
public class APIChangeFeaturePluginStateEvent extends APIEvent {
    private List<FeaturePluginInventory> inventories;

    public APIChangeFeaturePluginStateEvent() { }

    public APIChangeFeaturePluginStateEvent(String apiId) {
        super(apiId);
    }

    public List<FeaturePluginInventory> getInventories() {
        return inventories;
    }

    public void setInventories(List<FeaturePluginInventory> inventories) {
        this.inventories = inventories;
    }

    public static APIChangeFeaturePluginStateEvent __example__() {
        FeaturePluginInventory inv = new FeaturePluginInventory();
        inv.setId("flow-meter");
        inv.setName("Flow meter");
        inv.setVersion("1.2.0");
        inv.setStatus(FeaturePluginInventory.STATUS_DISABLED);
        APIChangeFeaturePluginStateEvent event = new APIChangeFeaturePluginStateEvent();
        event.setInventories(Collections.singletonList(inv));
        return event;
    }
}
