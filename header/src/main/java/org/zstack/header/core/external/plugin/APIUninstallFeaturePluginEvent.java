package org.zstack.header.core.external.plugin;

import org.zstack.header.message.APIEvent;
import org.zstack.header.rest.RestResponse;

@RestResponse(fieldsTo = {"backupPath"})
public class APIUninstallFeaturePluginEvent extends APIEvent {
    // the backup of the plugin's tables and config values on the management node that uninstalled it, null when
    // the plugin left no data or its data goes when the management nodes restart
    private String backupPath;

    public APIUninstallFeaturePluginEvent() { }

    public APIUninstallFeaturePluginEvent(String apiId) {
        super(apiId);
    }

    public String getBackupPath() {
        return backupPath;
    }

    public void setBackupPath(String backupPath) {
        this.backupPath = backupPath;
    }

    public static APIUninstallFeaturePluginEvent __example__() {
        APIUninstallFeaturePluginEvent event = new APIUninstallFeaturePluginEvent();
        event.setBackupPath("/var/lib/zstack/mysql-backup/feature-plugins/net-probe-1.1.0-2026-12-10_08-30-00.sql.gz");
        return event;
    }
}
