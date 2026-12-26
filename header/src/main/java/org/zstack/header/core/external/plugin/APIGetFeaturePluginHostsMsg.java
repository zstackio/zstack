package org.zstack.header.core.external.plugin;

import org.springframework.http.HttpMethod;
import org.zstack.header.message.APIParam;
import org.zstack.header.message.APISyncCallMessage;
import org.zstack.header.rest.RestRequest;

/**
 * the version of an installed plugin each host runs, and the one it should run
 */
@RestRequest(
        path = "/feature-plugins/{pluginId}/hosts",
        method = HttpMethod.GET,
        responseClass = APIGetFeaturePluginHostsReply.class
)
public class APIGetFeaturePluginHostsMsg extends APISyncCallMessage {
    @APIParam(maxLength = 48, validRegexValues = "^[a-z][a-z0-9-]{1,47}$")
    private String pluginId;

    public String getPluginId() {
        return pluginId;
    }

    public void setPluginId(String pluginId) {
        this.pluginId = pluginId;
    }

    public static APIGetFeaturePluginHostsMsg __example__() {
        APIGetFeaturePluginHostsMsg msg = new APIGetFeaturePluginHostsMsg();
        msg.setPluginId("disk-latency");
        return msg;
    }
}
