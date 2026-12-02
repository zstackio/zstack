package org.zstack.header.volume.encryption;

import org.zstack.header.log.NoLogging;

import java.io.Serializable;

public class VolumeKeyRollbackInfo implements Serializable {
    private String resourceType;
    private String resourceUuid;
    private boolean copiedBinding;
    private boolean createdNewKey;
    private String keyProviderUuid;
    @NoLogging
    private String secretRef;

    public String getResourceType() {
        return resourceType;
    }

    public void setResourceType(String resourceType) {
        this.resourceType = resourceType;
    }

    public String getResourceUuid() {
        return resourceUuid;
    }

    public void setResourceUuid(String resourceUuid) {
        this.resourceUuid = resourceUuid;
    }

    public boolean isCopiedBinding() {
        return copiedBinding;
    }

    public void setCopiedBinding(boolean copiedBinding) {
        this.copiedBinding = copiedBinding;
    }

    public boolean isCreatedNewKey() {
        return createdNewKey;
    }

    public void setCreatedNewKey(boolean createdNewKey) {
        this.createdNewKey = createdNewKey;
    }

    public String getKeyProviderUuid() {
        return keyProviderUuid;
    }

    public void setKeyProviderUuid(String keyProviderUuid) {
        this.keyProviderUuid = keyProviderUuid;
    }

    public String getSecretRef() {
        return secretRef;
    }

    public void setSecretRef(String secretRef) {
        this.secretRef = secretRef;
    }
}
