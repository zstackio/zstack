CREATE TABLE IF NOT EXISTS `zstack`.`FeaturePluginRemovalVO` (
    `id` varchar(64) NOT NULL,
    `version` varchar(64) NOT NULL,
    `sha256` char(64) NOT NULL,
    `createDate` timestamp NOT NULL DEFAULT CURRENT_TIMESTAMP,
    PRIMARY KEY (`id`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8;
