DROP PROCEDURE IF EXISTS checkVmSensitiveTagPrefix;
DELIMITER $$
CREATE PROCEDURE checkVmSensitiveTagPrefix()
BEGIN
    IF EXISTS (SELECT 1 FROM SystemTagVO WHERE resourceType = 'VmInstanceVO'
            AND (BINARY tag LIKE 'consolePassword::ENC:%' OR BINARY tag LIKE 'sshkey::ENC:%'
                OR BINARY tag LIKE 'userdata::ENC:%')) THEN
        SIGNAL SQLSTATE '45000' SET MESSAGE_TEXT = 'VM configuration uses the reserved ENC: prefix. Update affected system tags before upgrading.';
    END IF;
END $$
DELIMITER ;
CALL checkVmSensitiveTagPrefix();
DROP PROCEDURE IF EXISTS checkVmSensitiveTagPrefix;

DELETE duplicateRef FROM `zstack`.`EncryptedResourceKeyRefVO` duplicateRef
        JOIN `zstack`.`EncryptedResourceKeyRefVO` retainedRef
            ON duplicateRef.`resourceType` = retainedRef.`resourceType`
            AND duplicateRef.`resourceUuid` = retainedRef.`resourceUuid`
            AND duplicateRef.`id` > retainedRef.`id`;

DROP PROCEDURE IF EXISTS addEncryptedResourceKeyRefUniqueKey;
DELIMITER $$
CREATE PROCEDURE addEncryptedResourceKeyRefUniqueKey()
BEGIN
    IF NOT EXISTS (
        SELECT 1 FROM information_schema.statistics
        WHERE table_schema = 'zstack'
          AND table_name = 'EncryptedResourceKeyRefVO'
          AND index_name = 'ukEncryptedResourceKeyRefVOResource'
    ) THEN
        ALTER TABLE `zstack`.`EncryptedResourceKeyRefVO`
            ADD UNIQUE KEY `ukEncryptedResourceKeyRefVOResource` (`resourceType`, `resourceUuid`);
    END IF;
END $$
DELIMITER ;
CALL addEncryptedResourceKeyRefUniqueKey();
DROP PROCEDURE IF EXISTS addEncryptedResourceKeyRefUniqueKey;

CALL DELETE_INDEX('EncryptedResourceKeyRefVO', 'idxEncryptedResourceKeyRefVOResource');

CALL ADD_COLUMN('EncryptedResourceKeyRefVO', 'keyUpdateDate', 'DATETIME(3)', 1, NULL);
