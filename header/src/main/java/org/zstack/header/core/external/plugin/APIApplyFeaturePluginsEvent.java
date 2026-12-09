package org.zstack.header.core.external.plugin;

import org.zstack.header.message.APIEvent;
import org.zstack.header.rest.RestResponse;

@RestResponse(fieldsTo = {"estimatedSeconds"})
public class APIApplyFeaturePluginsEvent extends APIEvent {
    // how long the restart of all management nodes is expected to take
    private int estimatedSeconds;

    public APIApplyFeaturePluginsEvent() { }

    public APIApplyFeaturePluginsEvent(String apiId) {
        super(apiId);
    }

    public int getEstimatedSeconds() {
        return estimatedSeconds;
    }

    public void setEstimatedSeconds(int estimatedSeconds) {
        this.estimatedSeconds = estimatedSeconds;
    }

    public static APIApplyFeaturePluginsEvent __example__() {
        APIApplyFeaturePluginsEvent event = new APIApplyFeaturePluginsEvent();
        event.setEstimatedSeconds(360);
        return event;
    }
}
