package org.zstack.sdk.iam2.api;



public class Permission  {

    public boolean allow;
    public void setAllow(boolean allow) {
        this.allow = allow;
    }
    public boolean getAllow() {
        return this.allow;
    }

    public java.lang.String featurePluginId;
    public void setFeaturePluginId(java.lang.String featurePluginId) {
        this.featurePluginId = featurePluginId;
    }
    public java.lang.String getFeaturePluginId() {
        return this.featurePluginId;
    }

}
