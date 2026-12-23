package org.zstack.test.integration.db.schema

import groovy.sql.Sql
import org.apache.commons.io.FileUtils
import org.zstack.testlib.SubCase

import java.nio.file.Paths


/**
 * Created by Qi Le on 2022/6/6
 */
class CheckSchemaUpgradeCase extends SubCase {
    File neoSchema

    @Override
    void clean() {
        FileUtils.deleteQuietly(neoSchema)
    }

    @Override
    void setup() {
        String upgradeSchemaDir = Paths.get("../conf/db/upgrade").toAbsolutePath().normalize().toString()
        neoSchema = new File(upgradeSchemaDir + "/V100.100.100__schema.sql")
        FileUtils.deleteQuietly(neoSchema)
        FileUtils.touch(neoSchema)
        FileUtils.deleteQuietly(neoSchema)
    }

    @Override
    void environment() {
    }

    @Override
    void test() {
        testLoadBalancerListenerDataPlaneUpgradeSchema()
        testZnsSegmentOperationContextUpgradeSchema()
        testHistoricalAffinityGroupZoneUpgrade()
        testSharedLicenseStrategyUpgrade()
        testPluginPlatformUpgrade()
    }

    /**
     * The tables of the plugin platform come with one script. A database may have them already, all of them or up to any
     * statement, from an earlier build or an upgrade that was stopped: every statement must run again and leave the same
     * tables.
     */
    void testPluginPlatformUpgrade() {
        String script = Paths.get("../conf/db/upgrade/V5.7.0.1001__schema.sql").toFile().text
        List<String> tables = (script =~ /CREATE TABLE IF NOT EXISTS `zstack`.`(\w+)`/).collect { it[1] }
        assert tables.sort(false) == ["FeaturePluginRemovalVO", "FeaturePluginVO", "HaNetworkHealthWindowVO",
                                      "PluginSecretConfigVO", "RouterPluginRevisionVO"]
        // tables and keys of the same content under other names, so that the database's own stay as they are
        script = script.replaceAll(/\b(fk|uk)?(FeaturePlugin|PluginSecret|HaNetwork|RouterPlugin)/) { all, key, name ->
            (key ?: "") + "UpgradeTest" + name
        }
        tables = tables.collect { "UpgradeTest" + it }
        List<String> statements = script.readLines().findAll { !it.startsWith("--") }.join("\n")
                .split(";")*.trim().findAll { it }

        Properties properties = new Properties()
        getClass().classLoader.getResourceAsStream("zstack.properties").withCloseable {
            properties.load(it)
        }
        Sql db = Sql.newInstance(
                System.getProperty("DB.url", properties.getProperty("DB.url")),
                System.getProperty("DB.user", properties.getProperty("DB.user")),
                System.getProperty("DB.password", properties.getProperty("DB.password")),
                "com.mysql.jdbc.Driver")
        def drop = { tables.each { db.execute("DROP TABLE IF EXISTS zstack.${it}".toString()) } }
        def run = { List<String> some -> some.each { db.execute(it) } }
        def shown = { List<String> names -> names.collect { db.firstRow("SHOW CREATE TABLE zstack.${it}".toString())[1] } }
        def created = { shown(tables) }
        try {
            db.execute("USE zstack")
            drop()
            run(statements)
            List<String> wanted = created()
            assert shown(tables*.minus("UpgradeTest")) == wanted*.replace("UpgradeTest", ""): "the migration made other tables"
            (1..statements.size()).each { int done ->
                drop()
                run(statements.take(done))
                run(statements)
                assert created() == wanted: "the script does not finish after a stop behind statement ${done}"
            }

            // the revision table as an earlier build made it
            db.execute("ALTER TABLE zstack.UpgradeTestRouterPluginRevisionVO DROP COLUMN fillInGeneration, DROP COLUMN sent")
            run(statements)
            assert created() == wanted
        } finally {
            drop()
            db.close()
        }
    }

    void testSharedLicenseStrategyUpgrade() {
        Properties properties = new Properties()
        getClass().classLoader.getResourceAsStream("zstack.properties").withCloseable {
            properties.load(it)
        }
        Sql db = Sql.newInstance(
                System.getProperty("DB.url", properties.getProperty("DB.url")),
                System.getProperty("DB.user", properties.getProperty("DB.user")),
                System.getProperty("DB.password", properties.getProperty("DB.password")),
                "com.mysql.jdbc.Driver")
        def tables = [
                LicenseAuthorizedNodeVO: "LicenseStrategyUpgradeTestNodeVO",
                SystemTagVO: "LicenseStrategyUpgradeTestTagVO",
                GlobalConfigVO: "LicenseStrategyUpgradeTestConfigVO"
        ]
        def created = []
        try {
            db.execute("CREATE TABLE zstack.${tables.LicenseAuthorizedNodeVO} (uuid varchar(32), type varchar(64))".toString())
            created.add(tables.LicenseAuthorizedNodeVO)
            db.execute("CREATE TABLE zstack.${tables.SystemTagVO} (resourceUuid varchar(32), resourceType varchar(64), tag text)".toString())
            created.add(tables.SystemTagVO)
            db.execute("""CREATE TABLE zstack.${tables.GlobalConfigVO}
                (category varchar(64), name varchar(255), description varchar(1024), defaultValue text, value text)""".toString())
            created.add(tables.GlobalConfigVO)
            File schema = Paths.get("../conf/db/upgrade/V5.6.0__schema.sql").toFile()
            String migration = schema.text.split(';').find {
                it.contains('INSERT INTO `zstack`.`GlobalConfigVO`') && it.contains("'license.strategy'")
            }
            assert migration != null: "The shared V5.6.0 migration must initialize the license strategy"
            tables.each { name, table -> migration = migration.replace("`${name}`".toString(), "`${table}`".toString()) }

            db.execute("INSERT INTO zstack.LicenseStrategyUpgradeTestNodeVO VALUES ('self', 'Self'), ('target', 'Target')")
            db.execute(migration)
            assert db.rows("SELECT value FROM zstack.LicenseStrategyUpgradeTestConfigVO").isEmpty():
                "A shared license server must keep its default local strategy"

            db.execute("DELETE FROM zstack.LicenseStrategyUpgradeTestNodeVO WHERE type = 'Target'")
            db.execute("INSERT INTO zstack.LicenseStrategyUpgradeTestNodeVO VALUES ('source', 'Source')")
            db.execute(migration)
            assert db.rows("SELECT value FROM zstack.LicenseStrategyUpgradeTestConfigVO").isEmpty():
                "A Source left by an incomplete unregister must keep the default strategy"

            db.execute("INSERT INTO zstack.LicenseStrategyUpgradeTestTagVO VALUES " +
                    "('source', 'LicenseAuthorizedNodeVO', 'authorizedAccess::test-id::'), " +
                    "('other', 'LicenseAuthorizedNodeVO', 'authorizedAccess::test-id::test-secret')")
            db.execute(migration)
            assert db.rows("SELECT value FROM zstack.LicenseStrategyUpgradeTestConfigVO").isEmpty()
            db.execute("UPDATE zstack.LicenseStrategyUpgradeTestTagVO SET tag = 'authorizedAccess::test-id::test-secret' " +
                    "WHERE resourceUuid = 'source'")

            db.execute("INSERT INTO zstack.LicenseStrategyUpgradeTestNodeVO VALUES ('extra', 'Source')")
            db.execute(migration)
            assert db.rows("SELECT value FROM zstack.LicenseStrategyUpgradeTestConfigVO").isEmpty()
            db.execute("DELETE FROM zstack.LicenseStrategyUpgradeTestNodeVO WHERE uuid = 'extra'")

            db.execute("DELETE FROM zstack.LicenseStrategyUpgradeTestNodeVO WHERE type = 'Self'")
            db.execute(migration)
            assert db.rows("SELECT value FROM zstack.LicenseStrategyUpgradeTestConfigVO").isEmpty()
            db.execute("INSERT INTO zstack.LicenseStrategyUpgradeTestNodeVO VALUES ('self', 'Self')")

            db.execute("INSERT INTO zstack.LicenseStrategyUpgradeTestConfigVO VALUES " +
                    "('mevoco', 'other.name', '', '', 'other-name'), ('other', 'license.strategy', '', '', 'other-category')")
            2.times { db.execute(migration) }
            String strategyCondition = "category = 'mevoco' AND name = 'license.strategy'"
            def strategies = db.rows("SELECT category, name, defaultValue, value FROM zstack.LicenseStrategyUpgradeTestConfigVO WHERE " + strategyCondition)
            assert strategies.collect { [it.category, it.name, it.defaultValue, it.value] } ==
                    [['mevoco', 'license.strategy', 'local', 'shareServer']]:
                "A legacy client must get one shareServer strategy with local as the default, got ${strategies}"

            ['local', 'lsclient'].each { String existingStrategy ->
                db.executeUpdate("UPDATE zstack.LicenseStrategyUpgradeTestConfigVO SET value = ? WHERE " + strategyCondition, [existingStrategy])
                db.execute(migration)
                def values = db.rows("SELECT value FROM zstack.LicenseStrategyUpgradeTestConfigVO WHERE " + strategyCondition)*.value
                assert values == [existingStrategy]:
                    "An existing ${existingStrategy} strategy must be preserved, got ${values}"
            }
            assert db.rows("SELECT value FROM zstack.LicenseStrategyUpgradeTestConfigVO WHERE NOT (" + strategyCondition + ")")*.value.sort() ==
                    ['other-category', 'other-name']
        } finally {
            try {
                created.reverseEach { table -> db.execute("DROP TABLE zstack.${table}".toString()) }
            } finally {
                db.close()
            }
        }
    }

    void testLoadBalancerListenerDataPlaneUpgradeSchema() {
        String upgradeSchemaDir = Paths.get("../conf/db/upgrade").toAbsolutePath().normalize().toString()
        File schema = new File(upgradeSchemaDir + "/V5.5.31__schema.sql")
        assert schema.exists()

        String sql = schema.text
        assert sql.contains("CALL ADD_COLUMN('LoadBalancerListenerVO', 'data_plane', 'VARCHAR(32)', 1, NULL)")
        assert sql.contains("CALL ADD_COLUMN('LoadBalancerListenerVO', 'forward_mode', 'VARCHAR(32)', 1, NULL)")
        assert sql.contains("WHERE protocol = 'udp' AND data_plane IS NULL")
        assert sql.contains("SET data_plane = 'haproxy'")
        assert sql.contains("WHERE data_plane IS NULL")
    }

    void testZnsSegmentOperationContextUpgradeSchema() {
        String upgradeSchemaDir = Paths.get("../conf/db/upgrade").toAbsolutePath().normalize().toString()
        File schema = new File(upgradeSchemaDir + "/V5.5.38__schema.sql")
        assert schema.exists()

        String sql = schema.text
        [
                "operationCapabilityName": "VARCHAR(64)",
                "operationCapabilityContract": "VARCHAR(32)",
                "operationCapabilityEpoch": "BIGINT",
                "operationProviderIdentity": "VARCHAR(128)",
                "operationProfileIdentity": "VARCHAR(128)",
                "operationAdapterIdentity": "VARCHAR(128)"
        ].each { String column, String type ->
            assert sql.contains("CALL ADD_COLUMN('ZnsSegmentRefVO', '${column}', '${type}', 1, NULL)")
        }
    }

    void testHistoricalAffinityGroupZoneUpgrade() {
        Properties properties = new Properties()
        getClass().classLoader.getResourceAsStream("zstack.properties").withCloseable {
            properties.load(it)
        }
        Sql db = Sql.newInstance(
                System.getProperty("DB.url", properties.getProperty("DB.url")),
                System.getProperty("DB.user", properties.getProperty("DB.user")),
                System.getProperty("DB.password", properties.getProperty("DB.password")),
                "com.mysql.jdbc.Driver")
        try {
            [
                    ZoneVO: "uuid varchar(32) PRIMARY KEY",
                    VmInstanceVO: "uuid varchar(32) PRIMARY KEY, zoneUuid varchar(32)",
                    AffinityGroupVO: "uuid varchar(32) PRIMARY KEY, zoneUuid varchar(32)",
                    AffinityGroupUsageVO: "affinityGroupUuid varchar(32), resourceUuid varchar(32)",
                    VmSchedulingRuleGroupVO: "uuid varchar(32) PRIMARY KEY, srcUuid varchar(32), zoneUuid varchar(32)"
            ].each { String table, String columns ->
                db.execute("CREATE TEMPORARY TABLE zstack.${table} (${columns})".toString())
            }
            db.execute("INSERT INTO zstack.ZoneVO VALUES ('zone-a'), ('zone-b')")
            db.execute("INSERT INTO zstack.VmInstanceVO VALUES ('vm-a', 'zone-a'), ('vm-b', 'zone-b')")
            db.execute("INSERT INTO zstack.AffinityGroupVO VALUES ('empty', NULL), ('a', NULL), ('b', NULL), ('mixed', NULL), ('preserved', 'zone-b')")
            db.execute("INSERT INTO zstack.AffinityGroupUsageVO VALUES ('a', 'vm-a'), ('b', 'vm-b'), ('mixed', 'vm-a'), ('mixed', 'vm-b'), ('preserved', 'vm-a')")
            db.execute("INSERT INTO zstack.VmSchedulingRuleGroupVO VALUES ('group-a', 'a', NULL), ('group-b', 'b', NULL), ('group-mixed', 'mixed', NULL), ('group-empty', 'empty', NULL), ('group-preserved', 'preserved', NULL), ('group-own-zone', 'a', 'zone-b')")

            File schema = Paths.get("../conf/db/upgrade/V5.6.0__schema.sql").toFile()
            List<String> upgrades = schema.text.split(';').findAll {
                it.contains('UPDATE `zstack`.`AffinityGroupVO`') ||
                        it.contains('UPDATE `zstack`.`VmSchedulingRuleGroupVO`')
            }
            2.times {
                upgrades.each { db.execute(it) }
                def affinityZones = db.rows("SELECT uuid, zoneUuid FROM zstack.AffinityGroupVO").collectEntries { [(it.uuid): it.zoneUuid] }
                def groupZones = db.rows("SELECT uuid, zoneUuid FROM zstack.VmSchedulingRuleGroupVO").collectEntries { [(it.uuid): it.zoneUuid] }
                assert affinityZones == [empty: null, a: 'zone-a', b: 'zone-b', mixed: null, preserved: 'zone-b'] :
                        "Historical affinity zones must follow unambiguous members and preserve existing values: actual=${affinityZones}"
                assert groupZones == ['group-a': 'zone-a', 'group-b': 'zone-b', 'group-mixed': null, 'group-empty': null, 'group-preserved': 'zone-b', 'group-own-zone': 'zone-b'] :
                        "Historical scheduling groups must inherit only missing zones: actual=${groupZones}"
            }

            db.execute("DELETE FROM zstack.ZoneVO WHERE uuid = 'zone-b'")
            upgrades.each { db.execute(it) }
            assert db.firstRow("SELECT zoneUuid FROM zstack.AffinityGroupVO WHERE uuid = 'empty'").zoneUuid == 'zone-a' :
                    "An empty historical group must use the sole zone"
            assert db.firstRow("SELECT zoneUuid FROM zstack.VmSchedulingRuleGroupVO WHERE uuid = 'group-empty'").zoneUuid == 'zone-a' :
                    "The scheduling group must also receive the sole zone"
        } finally {
            db.close()
        }
    }
}
