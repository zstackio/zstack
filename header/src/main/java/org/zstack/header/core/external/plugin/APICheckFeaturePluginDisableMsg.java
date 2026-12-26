package org.zstack.header.core.external.plugin;

import org.springframework.http.HttpMethod;
import org.zstack.header.message.APIParam;
import org.zstack.header.message.APISyncCallMessage;
import org.zstack.header.rest.RestRequest;

import java.util.Collections;
import java.util.List;

/**
 * what still uses installed plugins, to be shown before they are disabled; it keeps none from being disabled
 */
@RestRequest(
        path = "/feature-plugins/disable-check",
        method = HttpMethod.GET,
        responseClass = APICheckFeaturePluginDisableReply.class
)
public class APICheckFeaturePluginDisableMsg extends APISyncCallMessage {
    @APIParam(nonempty = true)
    private List<String> pluginIds;

    public List<String> getPluginIds() {
        return pluginIds;
    }

    public void setPluginIds(List<String> pluginIds) {
        this.pluginIds = pluginIds;
    }

    public static APICheckFeaturePluginDisableMsg __example__() {
        APICheckFeaturePluginDisableMsg msg = new APICheckFeaturePluginDisableMsg();
        msg.setPluginIds(Collections.singletonList("flow-meter"));
        return msg;
    }
}
