CREATE TABLE IF NOT EXISTS `zstack`.`RouterPluginRevisionVO` (
    `routerUuid` varchar(32) NOT NULL,
    `revision` bigint NOT NULL,
    `ownerUuid` varchar(32) NOT NULL,
    `desired` text NOT NULL,
    `attempt` bigint NOT NULL DEFAULT 0,
    `removals` mediumtext DEFAULT NULL,
    `delivery` varchar(32) DEFAULT NULL,
    `fillInGeneration` bigint NOT NULL DEFAULT 0,
    `sent` mediumtext DEFAULT NULL,
    PRIMARY KEY (`routerUuid`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8;
