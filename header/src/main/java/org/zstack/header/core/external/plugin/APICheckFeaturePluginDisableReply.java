package org.zstack.header.core.external.plugin;

import org.zstack.header.message.APIReply;
import org.zstack.header.rest.RestResponse;

import java.util.Collections;
import java.util.List;

@RestResponse(fieldsTo = {"all"})
public class APICheckFeaturePluginDisableReply extends APIReply {
    // one entry for each type of object a plugin looks for; none for a plugin that does not say what uses it
    private List<FeaturePluginUsage> usages;

    public List<FeaturePluginUsage> getUsages() {
        return usages;
    }

    public void setUsages(List<FeaturePluginUsage> usages) {
        this.usages = usages;
    }

    public static APICheckFeaturePluginDisableReply __example__() {
        APICheckFeaturePluginDisableReply reply = new APICheckFeaturePluginDisableReply();
        reply.setUsages(Collections.singletonList(FeaturePluginUsage.__example__()));
        return reply;
    }
}
