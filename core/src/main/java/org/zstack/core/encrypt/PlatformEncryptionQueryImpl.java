package org.zstack.core.encrypt;

import org.zstack.header.core.encrypt.PasswordEncryptType;
import org.zstack.header.plugin.sdk.PlatformEncryptionQuery;

import java.util.function.Supplier;

/**
 * Answers a feature plugin's question whether the platform stores secrets encrypted with the test the column
 * converters make at each call: the global config enable.password.encrypt is not None. The config itself is not
 * given to plugins.
 */
public class PlatformEncryptionQueryImpl implements PlatformEncryptionQuery {
    private final Supplier<String> setting;

    public PlatformEncryptionQueryImpl() {
        this(() -> EncryptGlobalConfig.ENABLE_PASSWORD_ENCRYPT.value(String.class));
    }

    PlatformEncryptionQueryImpl(Supplier<String> setting) {
        this.setting = setting;
    }

    @Override
    public boolean storesSecretsEncrypted() {
        return !PasswordEncryptType.None.toString().equals(setting.get());
    }
}
