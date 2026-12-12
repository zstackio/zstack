package org.zstack.core.encrypt;

import org.junit.Test;
import org.zstack.header.plugin.sdk.PlatformEncryptionQuery;

import java.util.concurrent.atomic.AtomicReference;

import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

public class TestPlatformEncryptionQuery {
    private static PlatformEncryptionQuery queryOf(String setting) {
        return new PlatformEncryptionQueryImpl(() -> setting);
    }

    @Test
    public void answersNoWhileTheSettingIsNone() {
        assertFalse(queryOf("None").storesSecretsEncrypted());
    }

    @Test
    public void answersYesForLocalEncryption() {
        assertTrue(queryOf("LocalEncryption").storesSecretsEncrypted());
    }

    @Test
    public void answersYesForSecurityResourceEncryption() {
        assertTrue(queryOf("SecurityResourceEncryption").storesSecretsEncrypted());
    }

    @Test
    public void answersEachTimeAsTheSettingChanges() {
        AtomicReference<String> setting = new AtomicReference<>("None");
        PlatformEncryptionQuery query = new PlatformEncryptionQueryImpl(setting::get);

        assertFalse(query.storesSecretsEncrypted());
        setting.set("LocalEncryption");
        assertTrue(query.storesSecretsEncrypted());
        setting.set("None");
        assertFalse(query.storesSecretsEncrypted());
    }
}
