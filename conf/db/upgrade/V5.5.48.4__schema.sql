CREATE TABLE IF NOT EXISTS `zstack`.`AgentClusterCaVO` (
    `id` int NOT NULL,
    `caKey` text NOT NULL,
    `caCert` text NOT NULL,
    PRIMARY KEY (`id`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8;
