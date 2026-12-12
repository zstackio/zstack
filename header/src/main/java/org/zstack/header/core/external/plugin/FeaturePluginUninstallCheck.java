package org.zstack.header.core.external.plugin;

import java.util.Collections;
import java.util.List;
import java.util.Map;

/**
 * Data an uninstall check of a plugin found, as zstack-ctl plugin uninstall --check reports it.
 */
public class FeaturePluginUninstallCheck {
    // what to do before uninstalling, naming the rows found
    private String message;
    // the message in each page locale (zh-CN, en-US) when the plugin gives both, absent for one text
    private Map<String, String> messages;
    // up to ten of the rows found
    private List<String> rows;

    public String getMessage() {
        return message;
    }

    public void setMessage(String message) {
        this.message = message;
    }

    public Map<String, String> getMessages() {
        return messages;
    }

    public void setMessages(Map<String, String> messages) {
        this.messages = messages;
    }

    public List<String> getRows() {
        return rows;
    }

    public void setRows(List<String> rows) {
        this.rows = rows;
    }

    public static FeaturePluginUninstallCheck __example__() {
        FeaturePluginUninstallCheck check = new FeaturePluginUninstallCheck();
        check.setMessage("change the retire policy of these projects first: project-a");
        check.setRows(Collections.singletonList("project-a"));
        return check;
    }
}
