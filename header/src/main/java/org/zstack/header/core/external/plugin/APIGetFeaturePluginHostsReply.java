package org.zstack.header.core.external.plugin;

import org.zstack.header.message.APIReply;
import org.zstack.header.rest.RestResponse;

import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

@RestResponse(fieldsTo = {"all"})
public class APIGetFeaturePluginHostsReply extends APIReply {
    // [{uuid, name, state, version, wantedVersion, reason}] of every host, see PluginDeploymentQuery.hostVersions
    private List<Map<String, String>> hosts;

    public List<Map<String, String>> getHosts() {
        return hosts;
    }

    public void setHosts(List<Map<String, String>> hosts) {
        this.hosts = hosts;
    }

    public static APIGetFeaturePluginHostsReply __example__() {
        Map<String, String> host = new HashMap<>();
        host.put("uuid", uuid());
        host.put("name", "host-1");
        host.put("state", "Loaded");
        host.put("version", "1.0.0");
        host.put("wantedVersion", "1.0.0");
        APIGetFeaturePluginHostsReply reply = new APIGetFeaturePluginHostsReply();
        reply.setHosts(Collections.singletonList(host));
        return reply;
    }
}
