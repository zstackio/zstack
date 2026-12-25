package org.zstack.header.core.external.plugin;

import org.springframework.http.HttpMethod;
import org.zstack.header.message.APIEvent;
import org.zstack.header.message.APIMessage;
import org.zstack.header.message.APIParam;
import org.zstack.header.other.APIAuditor;
import org.zstack.header.rest.RestRequest;

/**
 * every management node loads the plugin without restarting; the install is undone if any of them cannot
 */
@RestRequest(
        path = "/feature-plugins",
        method = HttpMethod.POST,
        responseClass = APIInstallFeaturePluginEvent.class,
        parameterName = "params"
)
public class APIInstallFeaturePluginMsg extends APIMessage implements APIAuditor {
    @APIParam(maxLength = 1024)
    private String packagePath;
    /** the installed plugin may also go back to a lower version, its data and settings stay */
    @APIParam(required = false)
    private boolean allowLowerVersion;

    public String getPackagePath() {
        return packagePath;
    }

    public void setPackagePath(String packagePath) {
        this.packagePath = packagePath;
    }

    public boolean isAllowLowerVersion() {
        return allowLowerVersion;
    }

    public void setAllowLowerVersion(boolean allowLowerVersion) {
        this.allowLowerVersion = allowLowerVersion;
    }

    @Override
    public Result audit(APIMessage msg, APIEvent rsp) {
        // a call the API portal refuses is answered with a plain APIEvent
        FeaturePluginPackageInventory pkg = rsp instanceof APIInstallFeaturePluginEvent
                ? ((APIInstallFeaturePluginEvent) rsp).getInventory() : null;
        return FeaturePluginVO.audited(pkg == null ? null : pkg.getId());
    }

    public static APIInstallFeaturePluginMsg __example__() {
        APIInstallFeaturePluginMsg msg = new APIInstallFeaturePluginMsg();
        msg.setPackagePath(FeaturePluginPackageInventory.__example__().getPath());
        return msg;
    }
}
