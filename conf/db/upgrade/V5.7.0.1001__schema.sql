-- The number stays clear of the row a customer line of 5.7.0 counts (V5.7.0.1, .2, ...): a number that is used twice
-- stops the upgrade. Every statement can run again.
CREATE TABLE IF NOT EXISTS `zstack`.`FeaturePluginVO` (
    `id` varchar(64) NOT NULL,
    `version` varchar(64) NOT NULL,
    `sha256` char(64) NOT NULL,
    `packageName` varchar(255) NOT NULL,
    `descriptor` text NOT NULL,
    `lastOpDate` timestamp NOT NULL DEFAULT '0000-00-00 00:00:00' ON UPDATE CURRENT_TIMESTAMP,
    `createDate` timestamp NOT NULL DEFAULT '0000-00-00 00:00:00',
    PRIMARY KEY (`id`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8;

CREATE TABLE IF NOT EXISTS `zstack`.`FeaturePluginRemovalVO` (
    `id` varchar(64) NOT NULL,
    `version` varchar(64) NOT NULL,
    `sha256` char(64) NOT NULL,
    `createDate` timestamp NOT NULL DEFAULT CURRENT_TIMESTAMP,
    PRIMARY KEY (`id`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8;

CREATE TABLE IF NOT EXISTS `zstack`.`PluginSecretConfigVO` (
    `uuid`         VARCHAR(32)  NOT NULL UNIQUE,
    `category`     VARCHAR(64)  NOT NULL,
    `name`         VARCHAR(255) NOT NULL,
    `resourceUuid` VARCHAR(32)  DEFAULT NULL,
    `resourceKey`  VARCHAR(32)  NOT NULL,
    `resourceType` VARCHAR(256) DEFAULT NULL,
    `value`        TEXT         DEFAULT NULL,
    `lastOpDate`   TIMESTAMP ON UPDATE CURRENT_TIMESTAMP,
    `createDate`   TIMESTAMP,
    PRIMARY KEY (`uuid`),
    CONSTRAINT `ukPluginSecretConfigVO` UNIQUE (`category`, `name`, `resourceKey`),
    CONSTRAINT `fkPluginSecretConfigVOResourceVO` FOREIGN KEY (`resourceUuid`) REFERENCES `zstack`.`ResourceVO` (`uuid`) ON DELETE CASCADE
) ENGINE = InnoDB DEFAULT CHARSET = utf8;

CREATE TABLE IF NOT EXISTS `zstack`.`HaNetworkHealthWindowVO` (
    `uuid` varchar(32) NOT NULL,
    `clusterUuid` varchar(32) NOT NULL,
    `hostUuid` varchar(32) NOT NULL,
    `vmUuid` varchar(32) NOT NULL,
    `observedUntil` bigint NOT NULL,
    `reservedUntil` bigint NOT NULL,
    PRIMARY KEY (`uuid`),
    CONSTRAINT `ukHaNetworkWindowTarget` UNIQUE (`clusterUuid`, `hostUuid`, `vmUuid`),
    CONSTRAINT `fkHaNetworkWindowCluster` FOREIGN KEY (`clusterUuid`) REFERENCES `zstack`.`ClusterEO`(`uuid`) ON DELETE CASCADE
) ENGINE=InnoDB DEFAULT CHARSET=utf8;

CREATE TABLE IF NOT EXISTS `zstack`.`RouterPluginRevisionVO` (
    `routerUuid` varchar(32) NOT NULL,
    `revision` bigint NOT NULL,
    `ownerUuid` varchar(32) NOT NULL,
    `desired` text NOT NULL,
    `attempt` bigint NOT NULL DEFAULT 0,
    `removals` mediumtext DEFAULT NULL,
    `delivery` varchar(32) DEFAULT NULL,
    PRIMARY KEY (`routerUuid`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8;

-- an earlier build made the table without these two
CALL ADD_COLUMN('RouterPluginRevisionVO', 'fillInGeneration', 'BIGINT', 0, '0');
CALL ADD_COLUMN('RouterPluginRevisionVO', 'sent', 'MEDIUMTEXT', 1, NULL);
