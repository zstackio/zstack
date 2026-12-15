package org.zstack.header.volume.encryption;

import java.io.Serializable;

public class LuksVolumeConvertSource implements Serializable, LuksVolumeWriteMsg.Source {
    private String resourceType;
    private String resourceUuid;
    private String activePath;
    private String format;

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

    public String getActivePath() {
        return activePath;
    }

    public void setActivePath(String activePath) {
        this.activePath = activePath;
    }

    public String getFormat() {
        return format;
    }

    public void setFormat(String format) {
        this.format = format;
    }
}
