package org.zstack.header.core.external.plugin;

import org.springframework.http.HttpMethod;
import org.zstack.header.message.APIParam;
import org.zstack.header.message.APISyncCallMessage;
import org.zstack.header.rest.RestRequest;

/**
 * what keeps an installed plugin from being uninstalled, changing nothing: the refusals, and the data its
 * uninstall checks find
 */
@RestRequest(
        path = "/feature-plugins/{pluginId}/uninstall-check",
        method = HttpMethod.GET,
        responseClass = APICheckFeaturePluginUninstallReply.class
)
public class APICheckFeaturePluginUninstallMsg extends APISyncCallMessage {
    @APIParam(maxLength = 48, validRegexValues = "^[a-z][a-z0-9-]{1,47}$")
    private String pluginId;

    public String getPluginId() {
        return pluginId;
    }

    public void setPluginId(String pluginId) {
        this.pluginId = pluginId;
    }

    public static APICheckFeaturePluginUninstallMsg __example__() {
        APICheckFeaturePluginUninstallMsg msg = new APICheckFeaturePluginUninstallMsg();
        msg.setPluginId("iam2-module");
        return msg;
    }
}
