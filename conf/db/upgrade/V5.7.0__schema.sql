-- Feature: vTPM & Secure Boot | ZSPHER-1, ZSPHER-14

CREATE TABLE IF NOT EXISTS `zstack`.`TpmVO` (
    `uuid` char(32) NOT NULL UNIQUE,
    `vmInstanceUuid` char(32) NOT NULL,
    `lastOpDate` timestamp NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP,
    `createDate` timestamp NOT NULL DEFAULT '1999-12-31 23:59:59',
    PRIMARY KEY (`uuid`),
    CONSTRAINT `fkTpmVOVmInstanceVO` FOREIGN KEY (`vmInstanceUuid`) REFERENCES `VmInstanceEO` (`uuid`) ON UPDATE RESTRICT ON DELETE CASCADE
) ENGINE=InnoDB DEFAULT CHARSET=utf8;

CREATE TABLE IF NOT EXISTS `zstack`.`VmHostFileVO` (
    `uuid` char(32) NOT NULL UNIQUE,
    `vmInstanceUuid` char(32) NOT NULL,
    `hostUuid` char(32) NOT NULL,
    `type` varchar(64) NOT NULL COMMENT 'NvRam, TpmState',
    `path` varchar(1024) NOT NULL COMMENT 'Absolute path of the file on the host',
    `lastSyncReason` varchar(255) DEFAULT NULL COMMENT 'The reason for the last sync operation',
    `changeDate` timestamp NULL DEFAULT NULL COMMENT 'Timestamp when file was reported changed, null after sync',
    `lastSyncDate` timestamp NULL DEFAULT NULL COMMENT 'Timestamp of the last successful sync',
    `lastOpDate` timestamp NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP,
    `createDate` timestamp NOT NULL DEFAULT '1999-12-31 23:59:59',
    PRIMARY KEY (`uuid`),
    INDEX `idxVmHostFileVOVmInstanceUuid` (`vmInstanceUuid`),
    INDEX `idxVmHostFileVOHostUuid` (`hostUuid`),
    UNIQUE KEY `ukVmHostFileVO` (`vmInstanceUuid`, `hostUuid`, `type`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8;

CREATE TABLE IF NOT EXISTS `zstack`.`VmHostBackupFileVO` (
    `uuid` char(32) NOT NULL UNIQUE,
    `resourceUuid` char(32) NOT NULL,
    `type` varchar(64) NOT NULL COMMENT 'NvRam, TpmState',
    `lastOpDate` timestamp NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP,
    `createDate` timestamp NOT NULL DEFAULT '1999-12-31 23:59:59',
    PRIMARY KEY (`uuid`),
    UNIQUE KEY `ukVmHostBackupFileVO` (`resourceUuid`, `type`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8;

CREATE TABLE IF NOT EXISTS `zstack`.`VmHostFileContentVO` (
    `uuid` char(32) NOT NULL UNIQUE COMMENT 'VmHostFileVO.uuid or VmHostBackupFileVO.uuid',
    `content` MEDIUMBLOB DEFAULT NULL,
    `format` varchar(64) NOT NULL COMMENT 'Raw, TarballGzip',
    `lastOpDate` timestamp NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP,
    `createDate` timestamp NOT NULL DEFAULT '1999-12-31 23:59:59',
    PRIMARY KEY (`uuid`),
    CONSTRAINT `fkVmHostFileContentVOResourceVO` FOREIGN KEY (`uuid`) REFERENCES `ResourceVO` (`uuid`) ON DELETE CASCADE
) ENGINE=InnoDB DEFAULT CHARSET=utf8;

-- Preserve the pre-5.7 firmware and NVRAM path until the first vTPM or Secure Boot upgrade.
INSERT INTO zstack.SystemTagVO
    (uuid, resourceUuid, resourceType, inherent, type, tag, createDate, lastOpDate)
SELECT REPLACE(UUID(), '-', ''), vm.uuid, 'VmInstanceVO',
       1, 'System', 'vm::ovmf::legacy', NOW(), NOW()
FROM zstack.VmInstanceEO vm
WHERE vm.deleted IS NULL
  AND vm.architecture = 'x86_64'
  AND vm.state <> 'Created'
  AND vm.type <> 'baremetal2'
  AND EXISTS (
      SELECT 1 FROM zstack.SystemTagVO boot
      WHERE boot.resourceUuid = vm.uuid
        AND boot.resourceType = 'VmInstanceVO'
        AND boot.type = 'System'
        AND boot.tag = 'bootMode::UEFI'
  )
  AND NOT EXISTS (
      SELECT 1 FROM zstack.SystemTagVO legacy
      WHERE legacy.resourceUuid = vm.uuid
        AND legacy.resourceType = 'VmInstanceVO'
        AND legacy.type = 'System'
        AND legacy.tag = 'vm::ovmf::legacy'
  );

-- Feature: KMS | ZSPHER-46, ZSPHER-60, ZSPHER-61, ZSPHER-62

CREATE TABLE IF NOT EXISTS `zstack`.`KeyProviderVO` (
    `uuid` varchar(32) NOT NULL UNIQUE,
    `name` varchar(255) NOT NULL,
    `description` varchar(2048) DEFAULT NULL,
    `type` varchar(32) NOT NULL,
    `connected` boolean NOT NULL DEFAULT FALSE,
    `lastOpDate` timestamp NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP,
    `createDate` timestamp NOT NULL DEFAULT '1999-12-31 23:59:59',
    PRIMARY KEY (`uuid`),
    UNIQUE KEY `ukKeyProviderVOName` (`name`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8;

CREATE TABLE IF NOT EXISTS `zstack`.`KmsVO` (
    `uuid` varchar(32) NOT NULL UNIQUE,
    `endpoint` varchar(255) NOT NULL,
    `port` int unsigned NOT NULL,
    `kmipVersion` varchar(32) DEFAULT NULL,
    `username` varchar(255) DEFAULT NULL,
    `password` varchar(255) DEFAULT NULL,
    `trustState` varchar(32) NOT NULL DEFAULT 'MUTUAL_UNTRUSTED',
    `activeIdentityUuid` varchar(32) DEFAULT NULL,
    `serverCertExpiredDate` timestamp NULL DEFAULT NULL,
    `serverCertPem` text DEFAULT NULL,
    PRIMARY KEY (`uuid`),
    INDEX `idxKmsVOActiveIdentityUuid` (`activeIdentityUuid`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8;

CREATE TABLE IF NOT EXISTS `zstack`.`KmsIdentityVO` (
    `uuid` varchar(32) NOT NULL UNIQUE,
    `kmsUuid` varchar(32) NOT NULL,
    `identityType` varchar(32) NOT NULL,
    `clientCertPem` text DEFAULT NULL,
    `clientKeyPem` text DEFAULT NULL,
    `csrPem` text DEFAULT NULL,
    `certExpiredDate` timestamp NULL DEFAULT NULL,
    `lastOpDate` timestamp NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP,
    `createDate` timestamp NOT NULL DEFAULT '1999-12-31 23:59:59',
    PRIMARY KEY (`uuid`),
    UNIQUE KEY `ukKmsIdentityVOKmsUuidType` (`kmsUuid`, `identityType`),
    INDEX `idxKmsIdentityVOKmsUuid` (`kmsUuid`),
    CONSTRAINT `fkKmsIdentityVOKmsVO` FOREIGN KEY (`kmsUuid`) REFERENCES `KmsVO` (`uuid`) ON DELETE CASCADE
) ENGINE=InnoDB DEFAULT CHARSET=utf8;

CREATE TABLE IF NOT EXISTS `zstack`.`NkpVO` (
    `uuid` varchar(32) NOT NULL UNIQUE,
    `kdf` varchar(64) NOT NULL,
    `saltPolicy` varchar(64) NOT NULL,
    `backedUp` boolean NOT NULL DEFAULT FALSE,
    `currentVersion` int unsigned DEFAULT NULL,
    PRIMARY KEY (`uuid`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8;

CREATE TABLE IF NOT EXISTS `zstack`.`HostKeyIdentityVO` (
    `hostUuid` varchar(32) NOT NULL UNIQUE,
    `publicKey` text NOT NULL,
    `fingerprint` varchar(128) NOT NULL,
    `verified` boolean NOT NULL DEFAULT FALSE,
    `lastOpDate` timestamp NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP,
    `createDate` timestamp NOT NULL DEFAULT '1999-12-31 23:59:59',
    PRIMARY KEY (`hostUuid`),
    CONSTRAINT `fkHostKeyIdentityVOHostEO` FOREIGN KEY (`hostUuid`) REFERENCES `HostEO` (`uuid`) ON DELETE CASCADE
) ENGINE=InnoDB DEFAULT CHARSET=utf8;

CREATE TABLE IF NOT EXISTS `zstack`.`TpmKeyBackupVO` (
    `uuid` char(32) NOT NULL UNIQUE,
    `lastOpDate` timestamp NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP,
    `createDate` timestamp NOT NULL DEFAULT '1999-12-31 23:59:59',
    PRIMARY KEY (`uuid`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8;

CREATE TABLE IF NOT EXISTS `zstack`.`EncryptedResourceKeyRefVO` (
    `id` bigint unsigned NOT NULL UNIQUE AUTO_INCREMENT,
    `resourceType` varchar(255) NOT NULL,
    `resourceUuid` varchar(32) NOT NULL,
    `providerUuid` varchar(32) DEFAULT NULL,
    `providerName` varchar(255) NOT NULL,
    `keyVersion` int unsigned DEFAULT NULL,
    `kekRef` varchar(255) DEFAULT NULL,
    `wrappedDek` text NOT NULL,
    `algorithm` varchar(64) DEFAULT NULL,
    `lastOpDate` timestamp NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP,
    `createDate` timestamp NOT NULL DEFAULT '1999-12-31 23:59:59',
    PRIMARY KEY (`id`),
    INDEX `idxEncryptedResourceKeyRefVOResource` (`resourceType`, `resourceUuid`),
    INDEX `idxEncryptedResourceKeyRefVOProviderUuid` (`providerUuid`),
    INDEX `idxEncryptedResourceKeyRefVOProviderName` (`providerName`),
    CONSTRAINT `fkEncryptedResourceKeyRefVOProviderUuid` FOREIGN KEY (`providerUuid`) REFERENCES `KeyProviderVO` (`uuid`) ON DELETE SET NULL
) ENGINE=InnoDB DEFAULT CHARSET=utf8;

DELETE FROM `EncryptedResourceKeyRefVO`
       WHERE `resourceUuid` NOT IN (SELECT `uuid` FROM `ResourceVO`);
ALTER TABLE `EncryptedResourceKeyRefVO`
        ADD CONSTRAINT `fkEncryptedResourceKeyRefResourceVO` FOREIGN KEY (`resourceUuid`) REFERENCES `ResourceVO`(`uuid`)
        ON DELETE CASCADE;

-- IB devices retain the existing PCI UUID, VM binding and account references.
-- PCI classification arrives from a host synchronization, never from upgrade-time guesses.
CREATE TABLE IF NOT EXISTS `zstack`.`IbDeviceVO` (
    `uuid` varchar(32) NOT NULL,
    `displayName` varchar(255) DEFAULT NULL,
    `allocateStatus` varchar(32) NOT NULL DEFAULT 'Unknown',
    `bindingSource` varchar(32) NOT NULL DEFAULT 'Unknown',
    `collectionStatus` varchar(32) NOT NULL DEFAULT 'Unknown',
    `lastCollectedAt` timestamp NULL DEFAULT NULL,
    `reservedAt` timestamp NULL DEFAULT NULL,
    `collectionError` text DEFAULT NULL,
    `hostDriver` varchar(255) DEFAULT NULL,
    `hostRecoveryError` mediumtext DEFAULT NULL,
    PRIMARY KEY (`uuid`),
    CONSTRAINT `fkIbDeviceVOPciDeviceVO` FOREIGN KEY (`uuid`)
        REFERENCES `zstack`.`PciDeviceVO` (`uuid`) ON UPDATE RESTRICT ON DELETE CASCADE
) ENGINE=InnoDB DEFAULT CHARSET=utf8;

-- UserVM guest bond state survives NIC removal and VM recycle-bin deletion.
CREATE TABLE IF NOT EXISTS `zstack`.`VmGuestBondVO` (
  `uuid` varchar(32) NOT NULL,
  `vmInstanceUuid` varchar(32) NOT NULL,
  `vmNicUuid` varchar(32) NOT NULL,
  `state` varchar(32) NOT NULL DEFAULT 'Checking',
  `reason` varchar(2048) DEFAULT NULL,
  `operationId` varchar(32) DEFAULT NULL,
  `target` varchar(8192) DEFAULT NULL,
  `diagnostics` longtext DEFAULT NULL,
  `createDate` timestamp NOT NULL DEFAULT '2000-01-01 00:00:00',
  `lastOpDate` timestamp NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP,
  PRIMARY KEY (`uuid`),
  KEY `idxVmGuestBondVm` (`vmInstanceUuid`),
  CONSTRAINT `fkVmGuestBondVmEO` FOREIGN KEY (`vmInstanceUuid`) REFERENCES `VmInstanceEO` (`uuid`) ON DELETE CASCADE
) ENGINE=InnoDB DEFAULT CHARSET=utf8;

CREATE TABLE IF NOT EXISTS `zstack`.`VmVfL2ReservationVO` (
  `vmUuid` varchar(32) NOT NULL,
  `operationId` varchar(32) NOT NULL,
  `hostUuid` varchar(32) NOT NULL,
  `sourceHostUuid` varchar(32) DEFAULT NULL,
  `operation` varchar(32) DEFAULT NULL,
  `ownerNodeUuid` varchar(32) DEFAULT NULL,
  `networks` longtext NOT NULL,
  `lifecycleSettled` tinyint(1) NOT NULL DEFAULT 0,
  PRIMARY KEY (`vmUuid`),
  KEY `idxVfL2Host` (`hostUuid`),
  KEY `idxVfL2SourceHost` (`sourceHostUuid`),
  CONSTRAINT `fkVfL2Vm` FOREIGN KEY (`vmUuid`) REFERENCES `VmInstanceEO` (`uuid`) ON DELETE CASCADE
) ENGINE=InnoDB DEFAULT CHARSET=utf8;

-- Memory optimization final schema (four tables from the verified phase-one final schema).
CREATE TABLE IF NOT EXISTS `zstack`.`HostMemoryStateVO` (
  `hostUuid` varchar(32) NOT NULL,
  `status` varchar(32) NOT NULL,
  `featureState` varchar(32) NOT NULL,
  `reason` varchar(2048) DEFAULT NULL,
  `allowedActions` text,
  `activeJobUuid` varchar(32) DEFAULT NULL,
  `lastObservedAt` bigint(20) DEFAULT NULL,
  `createDate` timestamp NOT NULL DEFAULT '2000-01-01 00:00:00',
  `lastOpDate` timestamp NOT NULL DEFAULT CURRENT_TIMESTAMP,
  `zramState` varchar(32) DEFAULT NULL,
  PRIMARY KEY (`hostUuid`),
  CONSTRAINT `fkHostMemoryStateVOHostEO` FOREIGN KEY (`hostUuid`) REFERENCES `HostEO` (`uuid`) ON DELETE CASCADE
) ENGINE=InnoDB DEFAULT CHARSET=utf8;
CREATE TABLE IF NOT EXISTS `zstack`.`MemoryMigrationVO` (
  `vmUuid` varchar(32) NOT NULL,
  `operationUuid` varchar(32) NOT NULL,
  `sourceHostUuid` varchar(32) NOT NULL,
  `targetHostUuid` varchar(32) NOT NULL,
  `poolGeneration` varchar(128) DEFAULT NULL,
  `sourceInstanceGeneration` varchar(128) DEFAULT NULL,
  `targetInstanceGeneration` varchar(128) DEFAULT NULL,
  `status` varchar(32) NOT NULL,
  `reason` varchar(2048) DEFAULT NULL,
  PRIMARY KEY (`vmUuid`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8;
CREATE TABLE IF NOT EXISTS `zstack`.`MemoryStateVO` (
  `hostUuid` varchar(32) NOT NULL,
  `desiredRevision` bigint(20) NOT NULL DEFAULT '0',
  `appliedRevision` bigint(20) DEFAULT NULL,
  `status` varchar(32) NOT NULL,
  `reason` varchar(2048) DEFAULT NULL,
  `capabilities` text,
  `state` mediumtext,
  `lastSampleTime` bigint(20) DEFAULT NULL,
  `createDate` timestamp NOT NULL DEFAULT '2000-01-01 00:00:00',
  `lastOpDate` timestamp NOT NULL DEFAULT CURRENT_TIMESTAMP,
  `control` varchar(16) NOT NULL DEFAULT 'active',
  `desired` text,
  `failures` int(11) NOT NULL DEFAULT '0',
  `nextAttemptAt` bigint(20) DEFAULT NULL,
  PRIMARY KEY (`hostUuid`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8;
CREATE TABLE IF NOT EXISTS `zstack`.`MemoryTaskVO` (
  `uuid` varchar(32) NOT NULL,
  `hostUuid` varchar(32) DEFAULT NULL,
  `actorUuid` varchar(80) NOT NULL,
  `action` varchar(32) NOT NULL,
  `status` varchar(32) NOT NULL,
  `reason` varchar(2048) DEFAULT NULL,
  `desiredRevision` bigint(20) NOT NULL,
  `createDate` timestamp NOT NULL DEFAULT '2000-01-01 00:00:00',
  `lastOpDate` timestamp NOT NULL DEFAULT CURRENT_TIMESTAMP,
  PRIMARY KEY (`uuid`),
  KEY `memory_task_host_status` (`hostUuid`,`status`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8;
