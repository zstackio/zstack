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
