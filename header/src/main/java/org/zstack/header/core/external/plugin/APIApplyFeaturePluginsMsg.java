package org.zstack.header.core.external.plugin;

import org.springframework.http.HttpMethod;
import org.zstack.header.message.APIMessage;
import org.zstack.header.rest.RestRequest;

/**
 * restarts all management nodes so that the feature plugins waiting for a restart take effect; the event comes back
 * when the restart has been started, the API is unavailable until the nodes are up again
 */
@RestRequest(
        path = "/feature-plugins/actions",
        isAction = true,
        method = HttpMethod.PUT,
        responseClass = APIApplyFeaturePluginsEvent.class
)
public class APIApplyFeaturePluginsMsg extends APIMessage {
    public static APIApplyFeaturePluginsMsg __example__() {
        return new APIApplyFeaturePluginsMsg();
    }
}
