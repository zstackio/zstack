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
    CONSTRAINT `ukPluginSecretConfigVO` UNIQUE (`category`, `name`, `resourceKey`)
) ENGINE = InnoDB DEFAULT CHARSET = utf8;
ALTER TABLE PluginSecretConfigVO ADD CONSTRAINT fkPluginSecretConfigVOResourceVO FOREIGN KEY (`resourceUuid`) REFERENCES `ResourceVO` (uuid) ON DELETE CASCADE;
