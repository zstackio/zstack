package org.zstack.header.volume.encryption;

import java.nio.charset.StandardCharsets;
import java.util.UUID;

public interface VolumeEncryptionConstant {
    long LUKS_PAYLOAD_OFFSET = 8L * 1024 * 1024;
    String SERVICE_ID = "volumeEncryption";
    String ADDON_KEY = "volumeEncryption";
    String SECRET_PURPOSE = "volume";

    static String secretUsageInstance(String volumeUuid) {
        return "volume-" + volumeUuid;
    }

    static String deriveSecretUuid(String volumeUuid, int keyVersion) {
        return UUID.nameUUIDFromBytes(("zstack-volume-luks-secret:" + volumeUuid + ":" + keyVersion)
                .getBytes(StandardCharsets.UTF_8)).toString();
    }
}
