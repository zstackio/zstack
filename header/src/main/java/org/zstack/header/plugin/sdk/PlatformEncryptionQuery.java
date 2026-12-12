package org.zstack.header.plugin.sdk;

/**
 * Asks the platform whether it stores secrets encrypted, read only; a feature plugin gets it by autowiring this
 * interface. A plugin that keeps a secret in an encrypted column asks here and, where its administrator types the
 * secret, says so when the platform does not encrypt stored passwords.
 */
@PluginSdk(since = "1.3")
public interface PlatformEncryptionQuery {
    /** whether the platform writes the values of encrypted columns encrypted at this moment (the platform's own
     *  secrets and a plugin's @EncryptColumn columns alike); can change while the platform runs: ask each time */
    boolean storesSecretsEncrypted();
}
