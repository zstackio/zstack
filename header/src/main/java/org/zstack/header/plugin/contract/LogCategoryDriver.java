package org.zstack.header.plugin.contract;

import org.zstack.header.plugin.sdk.PluginSdk;

import java.util.Map;

/**
 * One Spring singleton per log category. The platform supplies the owning plugin id.
 * Keep the same key across upgrades. Never include credentials or raw requests in a record.
 */
@PluginSdk(since = "1.5")
public final class LogCategoryDriver {
    public final String key;
    public final String zhCN;
    public final String enUS;

    public LogCategoryDriver(String key, String zhCN, String enUS) {
        if (key == null || !key.matches("[a-z][a-z0-9-]{0,47}")) {
            throw new IllegalArgumentException("invalid plugin log category key");
        }
        this.key = key;
        this.zhCN = label(zhCN);
        this.enUS = label(enUS);
    }

    private static String label(String value) {
        if (value == null || value.trim().isEmpty() || value.length() > 128 || value.chars().anyMatch(Character::isISOControl)) {
            throw new IllegalArgumentException("invalid plugin log category label");
        }
        return value.trim();
    }

    public interface Publisher {
        /** True means accepted locally, not that a remote target received the message. */
        boolean publish(LogCategoryDriver source, Map<String, String> fields);
    }
}
