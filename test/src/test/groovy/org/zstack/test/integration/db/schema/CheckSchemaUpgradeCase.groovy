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
        testRouterPluginRevisionColumnsUpgrade()
    }

    /**
     * V5.7.0.2 is the content trial environments ran; the columns added later come with V5.7.0.3, which must apply to
     * a table V5.7.0.2 created and apply again without a change.
     */
    void testRouterPluginRevisionColumnsUpgrade() {
        File shipped = Paths.get("../conf/db/upgrade/V5.7.0.2__schema.sql").toFile()
        assert org.apache.commons.codec.digest.DigestUtils.sha256Hex(shipped.bytes) ==
                "2f04302d0f9625ec09a4b3008442116929d591e0537f1690a5019c26f4c621ab": "V5.7.0.2 changed after it shipped"
        String upgrade = Paths.get("../conf/db/upgrade/V5.7.0.3__schema.sql").toFile().text

        Properties properties = new Properties()
        getClass().classLoader.getResourceAsStream("zstack.properties").withCloseable {
            properties.load(it)
        }
        Sql db = Sql.newInstance(
                System.getProperty("DB.url", properties.getProperty("DB.url")),
                System.getProperty("DB.user", properties.getProperty("DB.user")),
                System.getProperty("DB.password", properties.getProperty("DB.password")),
                "com.mysql.jdbc.Driver")
        String table = "RouterPluginRevisionUpgradeTestVO"
        try {
            db.execute("DROP TABLE IF EXISTS zstack.${table}".toString())
            db.execute(shipped.text.replace("`RouterPluginRevisionVO`", "`${table}`".toString()))
            List<String> calls = upgrade.readLines().findAll { it.startsWith("CALL ADD_COLUMN") }
            assert calls.size() == 2
            2.times {
                calls.each { db.execute(it.replace("'RouterPluginRevisionVO'", "'${table}'".toString()).replace(";", "")) }
            }
            def columns = db.rows("SELECT column_name AS name, column_default AS def, is_nullable AS nullable " +
                    "FROM INFORMATION_SCHEMA.COLUMNS WHERE table_schema = 'zstack' AND table_name = ?", [table])
                    .collectEntries { [(it.name): it] }
            assert columns.fillInGeneration.nullable == "NO" && columns.fillInGeneration.def.toString() == "0"
            assert columns.sent.nullable == "YES"
            assert columns.size() == 9
            // the platform's own table has them after the migrations ran
            assert db.rows("SELECT column_name FROM INFORMATION_SCHEMA.COLUMNS WHERE table_schema = 'zstack' " +
                    "AND table_name = 'RouterPluginRevisionVO' AND column_name IN ('fillInGeneration', 'sent')").size() == 2
        } finally {
            db.execute("DROP TABLE IF EXISTS zstack.${table}".toString())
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
