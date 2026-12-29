package org.zstack.tag;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.transaction.annotation.Transactional;
import org.zstack.core.CoreGlobalProperty;
import org.zstack.header.Component;
import org.zstack.header.core.encrypt.PasswordEncryptType;
import org.zstack.header.tag.SystemTagVO;
import org.zstack.utils.TagUtils;

import javax.persistence.EntityManager;
import javax.persistence.LockModeType;
import java.util.Comparator;
import java.util.List;
import java.util.Map;

import static org.zstack.core.encrypt.EncryptGlobalConfig.*;

public class SensitiveTagEncryptionMigration implements Component {
    @Autowired
    private TagManagerImpl tagMgr;

    @Override
    public boolean start() {
        ENABLE_PASSWORD_ENCRYPT.installLocalBeforeUpdateExtension((old, mode) -> applyEncryptionMode(mode));
        ENCRYPT_DRIVER.installLocalBeforeUpdateExtension((old, driver) -> {
            Map<String, String> settings = lockSettingsForUpdate();
            SensitiveTagCipher source = SensitiveTagCipher.forStorageIfEnabled(settings, tagMgr.encryptFacade);
            if (source != null) {
                convertStoredTags(source, SensitiveTagCipher.forDriver(driver, settings.get(ENCRYPT_ALGORITHM.getName()), tagMgr.encryptFacade));
            }
        });
        ENCRYPT_ALGORITHM.installLocalBeforeUpdateExtension((old, key) -> {
            Map<String, String> settings = lockSettingsForUpdate();
            if (DEFAULT_DRIVER_VALUE.equals(settings.get(ENCRYPT_DRIVER.getName()))) {
                SensitiveTagCipher source = SensitiveTagCipher.forStorageIfEnabled(settings, tagMgr.encryptFacade);
                if (source != null) {
                    convertStoredTags(source, SensitiveTagCipher.forDriver(DEFAULT_DRIVER_VALUE, key, tagMgr.encryptFacade));
                }
            }
        });
        backfillUnencryptedTags();
        return true;
    }

    private Map<String, String> lockSettingsForUpdate() {
        return lockAndReadSettings(tagMgr.dbf, LockModeType.PESSIMISTIC_WRITE);
    }

    @Transactional
    public void backfillUnencryptedTags() {
        if (!CoreGlobalProperty.UPGRADE_VM_CONFIG_ENCRYPTION
                || PasswordEncryptType.None.toString().equals(ENABLE_PASSWORD_ENCRYPT.value())
                || tagMgr.encryptableTags().noneMatch(this::hasUnencryptedTags)) {
            return;
        }
        SensitiveTagCipher cipher = SensitiveTagCipher.forStorageIfEnabled(lockSettingsForUpdate(), tagMgr.encryptFacade);
        if (cipher != null) {
            convertStoredTags(cipher, cipher);
        }
    }

    private boolean hasUnencryptedTags(PatternedSystemTag pattern) {
        String encrypted = pattern.getTagFormat();
        for (String token : pattern.annotation.tokens()) {
            String placeholder = "{" + token + "}";
            encrypted = encrypted.replace(placeholder, SensitiveTagCipher.CIPHERTEXT_PREFIX + placeholder);
        }
        // Match the case-sensitive storage marker even on case-insensitive database collations.
        return !tagMgr.dbf.getEntityManager().createNativeQuery("select 1 from SystemTagVO where resourceType = :type " +
                        "and tag like :pattern and binary tag not like :encrypted")
                .setParameter("type", pattern.getResourceClass().getSimpleName())
                .setParameter("pattern", pattern.useTagFormat())
                .setParameter("encrypted", TagUtils.tagPatternToSqlPattern(encrypted))
                .setMaxResults(1).getResultList().isEmpty();
    }

    private void applyEncryptionMode(String mode) {
        Map<String, String> settings = lockSettingsForUpdate();
        SensitiveTagCipher cipher = SensitiveTagCipher.forDriver(settings.get(ENCRYPT_DRIVER.getName()),
                settings.get(ENCRYPT_ALGORITHM.getName()), tagMgr.encryptFacade);
        convertStoredTags(cipher, PasswordEncryptType.None.toString().equals(mode) ? null : cipher);
    }

    private void convertStoredTags(SensitiveTagCipher source, SensitiveTagCipher target) {
        tagMgr.encryptableTags().sorted(Comparator.comparing(SystemTag::getTagFormat)).forEach(pattern -> {
            String type = pattern.getResourceClass().getSimpleName();
            EntityManager em = tagMgr.dbf.getEntityManager();
            String cursor = "";
            while (true) {
                List<SystemTagVO> rows = em.createQuery("select t from SystemTagVO t where t.resourceType = :type " +
                                "and t.tag like :pattern and t.uuid > :cursor order by t.uuid", SystemTagVO.class)
                        .setParameter("type", type).setParameter("pattern", pattern.useTagFormat())
                        .setParameter("cursor", cursor).setMaxResults(500)
                        .setLockMode(LockModeType.PESSIMISTIC_WRITE).getResultList();
                if (rows.isEmpty()) {
                    break;
                }
                for (SystemTagVO row : rows) {
                    cursor = row.getUuid();
                    if (pattern.isMatch(row.getTag())) {
                        row.setTag(pattern.convertStoredTokens(row.getTag(), source, target));
                    }
                }
                em.flush();
                rows.forEach(em::detach);
            }
        });
    }

    @Override
    public boolean stop() {
        return true;
    }
}
