package org.zstack.core.encrypt;

import org.zstack.header.core.encrypt.EncryptEntityState;
import org.zstack.header.core.encrypt.EncryptedFieldBundle;
import org.zstack.header.errorcode.ErrorableValue;

import java.util.List;
import java.util.function.BiFunction;

/**
 * Created by kayo on 2018/9/7.
 */
public interface EncryptFacade {
    String encrypt(String decryptString);

    String decrypt(String encryptString);

    ErrorableValue<String> encrypt(String data, String algType);

    ErrorableValue<String> decrypt(String data, String algType);

    BiFunction<String, String, ErrorableValue<String>> encryptorForDriver(String driverType);

    BiFunction<String, String, ErrorableValue<String>> decryptorForDriver(String driverType);

    void updateEncryptDataStateIfExists(String entity, String column, EncryptEntityState state);

    List<EncryptedFieldBundle> getIntegrityEncryptionBundle();

    List<EncryptedFieldBundle> getConfidentialityEncryptionBundle();
}