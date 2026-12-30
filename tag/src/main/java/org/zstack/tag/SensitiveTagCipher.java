package org.zstack.tag;

import org.zstack.core.encrypt.EncryptFacade;
import org.zstack.core.encrypt.EncryptGlobalConfig;
import org.zstack.core.encrypt.EncryptType;
import org.zstack.header.errorcode.ErrorableValue;
import org.zstack.header.errorcode.OperationFailureException;

import org.zstack.header.core.encrypt.PasswordEncryptType;

import java.util.Map;
import java.util.function.BiFunction;

import static org.zstack.core.Platform.operr;
import static org.zstack.utils.clouderrorcode.CloudOperationsErrorCode.*;

class SensitiveTagCipher {
    static final String CIPHERTEXT_PREFIX = "ENC:";
    private final String algorithm;
    private final BiFunction<String, String, ErrorableValue<String>> encrypt;
    private final BiFunction<String, String, ErrorableValue<String>> decrypt;

    private SensitiveTagCipher(String algorithm, BiFunction<String, String, ErrorableValue<String>> encrypt,
                               BiFunction<String, String, ErrorableValue<String>> decrypt) {
        this.algorithm = algorithm;
        this.encrypt = encrypt;
        this.decrypt = decrypt;
    }

    static SensitiveTagCipher current(EncryptFacade facade) {
        return forDriver(EncryptGlobalConfig.ENCRYPT_DRIVER.value(), EncryptGlobalConfig.ENCRYPT_ALGORITHM.value(),
                facade);
    }

    static SensitiveTagCipher forStorageIfEnabled(Map<String, String> settings, EncryptFacade facade) {
        if (PasswordEncryptType.None.toString().equals(settings.get(EncryptGlobalConfig.ENABLE_PASSWORD_ENCRYPT.getName()))) {
            return null;
        }
        return forDriver(settings.get(EncryptGlobalConfig.ENCRYPT_DRIVER.getName()),
                settings.get(EncryptGlobalConfig.ENCRYPT_ALGORITHM.getName()), facade);
    }

    static SensitiveTagCipher forDriver(String type, String key, EncryptFacade facade) {
        return new SensitiveTagCipher(algorithm(type, key), facade.encryptorForDriver(type), facade.decryptorForDriver(type));
    }

    private static String algorithm(String type, String key) {
        return EncryptGlobalConfig.DEFAULT_DRIVER_VALUE.equals(type) ? key : EncryptType.SM4.toString();
    }

    String tryDecrypt(String value) {
        String ciphertext = value.substring(CIPHERTEXT_PREFIX.length());
        try {
            ErrorableValue<String> result = decrypt.apply(ciphertext, algorithm);
            return result.isSuccess() && !ciphertext.equals(result.result) ? result.result : null;
        } catch (RuntimeException driverFailure) {
            return null;
        }
    }

    String decryptIfEncrypted(String value) {
        if (!value.startsWith(CIPHERTEXT_PREFIX)) {
            return value;
        }
        String result = tryDecrypt(value);
        if (result == null) {
            throw decryptFailure();
        }
        return result;
    }

    static OperationFailureException decryptFailure() {
        return new OperationFailureException(operr(SENSITIVE_CONFIG_DECRYPT_FAILED, "Cannot decrypt sensitive configuration"));
    }

    String encrypt(String plaintext) {
        ErrorableValue<String> encrypted = encrypt.apply(plaintext, algorithm);
        if (encrypted.isSuccess() && encrypted.result != null) {
            String stored = CIPHERTEXT_PREFIX + encrypted.result;
            if (plaintext.equals(tryDecrypt(stored))) {
                return stored;
            }
        }
        throw new OperationFailureException(operr(SENSITIVE_CONFIG_ENCRYPT_FAILED, "Cannot encrypt sensitive configuration"));
    }
}
