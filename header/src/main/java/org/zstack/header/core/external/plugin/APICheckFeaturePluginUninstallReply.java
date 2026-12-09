package org.zstack.header.core.external.plugin;

import org.zstack.header.message.APIReply;
import org.zstack.header.rest.RestResponse;

import java.util.Collections;
import java.util.List;

@RestResponse(fieldsTo = {"all"})
public class APICheckFeaturePluginUninstallReply extends APIReply {
    // why the plugin cannot be uninstalled apart from its data: plugins requiring it, its policy, its use
    private List<String> refusals;
    // what its uninstall checks found; each keeps the plugin installed
    private List<FeaturePluginUninstallCheck> checks;

    public List<String> getRefusals() {
        return refusals;
    }

    public void setRefusals(List<String> refusals) {
        this.refusals = refusals;
    }

    public List<FeaturePluginUninstallCheck> getChecks() {
        return checks;
    }

    public void setChecks(List<FeaturePluginUninstallCheck> checks) {
        this.checks = checks;
    }

    public static APICheckFeaturePluginUninstallReply __example__() {
        APICheckFeaturePluginUninstallReply reply = new APICheckFeaturePluginUninstallReply();
        reply.setRefusals(Collections.emptyList());
        reply.setChecks(Collections.singletonList(FeaturePluginUninstallCheck.__example__()));
        return reply;
    }
}
