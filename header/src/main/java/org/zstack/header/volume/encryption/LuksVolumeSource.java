package org.zstack.header.volume.encryption;

import java.io.Serializable;
import java.util.List;

public class LuksVolumeSource implements Serializable {
    private String resourceType;
    private String resourceUuid;
    private String activePath;
    private String format;
    private String backupStorageHostname;
    private String imageInstallPath;
    private Integer backupStorageNbdPort;
    private List<String> backupStorageNbdExportNames;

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

    public String getBackupStorageHostname() {
        return backupStorageHostname;
    }

    public void setBackupStorageHostname(String backupStorageHostname) {
        this.backupStorageHostname = backupStorageHostname;
    }

    public String getImageInstallPath() {
        return imageInstallPath;
    }

    public void setImageInstallPath(String imageInstallPath) {
        this.imageInstallPath = imageInstallPath;
    }

    public Integer getBackupStorageNbdPort() {
        return backupStorageNbdPort;
    }

    public void setBackupStorageNbdPort(Integer backupStorageNbdPort) {
        this.backupStorageNbdPort = backupStorageNbdPort;
    }

    public List<String> getBackupStorageNbdExportNames() {
        return backupStorageNbdExportNames;
    }

    public void setBackupStorageNbdExportNames(List<String> backupStorageNbdExportNames) {
        this.backupStorageNbdExportNames = backupStorageNbdExportNames;
    }
}
