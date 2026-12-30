package org.zstack.core.encrypt;

import org.zstack.core.config.GlobalConfig;
import org.zstack.core.config.GlobalConfigDef;
import org.zstack.core.config.GlobalConfigDefinition;
import org.zstack.core.config.GlobalConfigValidation;
import org.zstack.core.config.GlobalConfigVO;
import org.zstack.core.db.DatabaseFacade;

import javax.persistence.LockModeType;
import java.util.Map;
import java.util.stream.Collectors;

/**
 * Created by mingjian.deng on 16/12/26.
 */
@GlobalConfigDefinition
public class EncryptGlobalConfig {
    public static final String CATEGORY = "encrypt";

    public static final String SERVICE_ID = "encrypt";

    public static final String DEFAULT_DRIVER_VALUE = "default";

    @GlobalConfigValidation
    public static GlobalConfig ENCRYPT_ALGORITHM = new GlobalConfig(CATEGORY, "encrypt.algorithm");


    @GlobalConfigValidation(validValues = { "None", "LocalEncryption", "SecurityResourceEncryption"})
    @GlobalConfigDef(defaultValue = "None", type = String.class, description = "Encrypt host passwords and sensitive VM configuration in the database")
    public static GlobalConfig ENABLE_PASSWORD_ENCRYPT = new GlobalConfig(CATEGORY, "enable.password.encrypt");

    //@GlobalConfigValidation(validValues = {"default"})
    public static GlobalConfig ENCRYPT_DRIVER = new GlobalConfig(CATEGORY, "encrypt.driver");

    public static Map<String, String> lockAndReadSettings(DatabaseFacade dbf, LockModeType lock) {
        return dbf.getEntityManager().createQuery(
                "select g from GlobalConfigVO g where g.category = :category order by g.id", GlobalConfigVO.class)
                .setParameter("category", CATEGORY).setLockMode(lock).getResultList().stream()
                .collect(Collectors.toMap(GlobalConfigVO::getName, GlobalConfigVO::getValue));
    }
}
