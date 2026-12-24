package org.zstack.header.core.external.plugin;

import org.springframework.http.HttpMethod;
import org.zstack.header.message.APIEvent;
import org.zstack.header.message.APIMessage;
import org.zstack.header.message.APIParam;
import org.zstack.header.other.APIAuditor;
import org.zstack.header.other.APIMultiAuditor;
import org.zstack.header.rest.RestRequest;

import java.util.Collections;
import java.util.List;
import java.util.stream.Collectors;

/**
 * disabled plugins are unloaded on every management node without restarting and stay installed, with their data and
 * settings, until they are enabled again; the state outlives a restart of the nodes and an upgrade of the platform
 */
@RestRequest(
        path = "/feature-plugins/actions",
        isAction = true,
        method = HttpMethod.PUT,
        responseClass = APIChangeFeaturePluginStateEvent.class
)
public class APIChangeFeaturePluginStateMsg extends APIMessage implements APIMultiAuditor {
    @APIParam(nonempty = true)
    private List<String> pluginIds;
    @APIParam(validValues = {"enable", "disable"})
    private String stateEvent;

    public List<String> getPluginIds() {
        return pluginIds;
    }

    public void setPluginIds(List<String> pluginIds) {
        this.pluginIds = pluginIds;
    }

    public String getStateEvent() {
        return stateEvent;
    }

    public void setStateEvent(String stateEvent) {
        this.stateEvent = stateEvent;
    }

    @Override
    public List<APIAuditor.Result> multiAudit(APIMessage msg, APIEvent rsp) {
        return ((APIChangeFeaturePluginStateMsg) msg).pluginIds.stream().map(FeaturePluginVO::audited)
                .collect(Collectors.toList());
    }

    public static APIChangeFeaturePluginStateMsg __example__() {
        APIChangeFeaturePluginStateMsg msg = new APIChangeFeaturePluginStateMsg();
        msg.setPluginIds(Collections.singletonList("flow-meter"));
        msg.setStateEvent("disable");
        return msg;
    }
}
