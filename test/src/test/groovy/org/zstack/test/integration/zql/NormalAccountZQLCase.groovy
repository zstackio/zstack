package org.zstack.test.integration.zql

import org.zstack.core.config.GlobalConfigVO
import org.zstack.core.db.DatabaseFacade
import org.zstack.header.core.external.plugin.FeaturePluginVO
import org.zstack.sdk.SessionInventory
import org.zstack.test.integration.kvm.KvmTest
import org.zstack.test.integration.storage.Env
import org.zstack.testlib.EnvSpec
import org.zstack.testlib.SubCase

class NormalAccountZQLCase extends SubCase{
    EnvSpec env
    String batchQuery = """
def tmp = query("QueryZone")

tmp = zql("query vminstance")
put("vm", tmp)
"""

    @Override
    void setup() {
        useSpring(KvmTest.springSpec)
    }

    @Override
    void environment() {
        env = Env.localStorageOneVmEnv()
    }

    @Override
    void test() {
        env.create {
//            testAdminQuery()
//            testNormalAccountQuery()
            testPluginSettingsAreTheAdministrators()
        }
    }

    @Override
    void clean() {
        env.delete()
    }

    void testAdminQuery(){
        Map out = batchQuery { script = batchQuery }.result
        List vms = out["vm"].get(0)["inventories"]
        assert vms.size() == 2
    }

    void testNormalAccountQuery(){
        createAccount {
            name = "test"
            password = "password"
        }

        def normalSession = logInByAccount {
            accountName = "test"
            password = "password"
        } as SessionInventory

        Map out = batchQuery {
            script = batchQuery
            sessionId = normalSession.uuid
        }.result
        List vms = out["vm"].get(0)["inventories"]
        assert vms.size() == 0
    }

    void testPluginSettingsAreTheAdministrators() {
        DatabaseFacade dbf = bean(DatabaseFacade.class)
        String order = "list.defaultOrder.VmInstance"
        String endpoint = "query GlobalConfig.value where category = 'sample-plugin' and name = 'endpoint'"
        def settings = [
                new GlobalConfigVO(category: "sample-plugin", name: "endpoint", value: "zone"),
                new GlobalConfigVO(category: "sample-plugin", name: order, value: "name"),
                new GlobalConfigVO(category: "sample", name: "endpoint", defaultValue: "zone")
        ].collect { dbf.persistAndRefresh(it) }

        // the rows of the administrator, and those of an account while the plugin is installed
        def questions = [
                ["GlobalConfig where category like 'sample%'", 3, 2],
                ["GlobalConfig where category = 'sample-plugin'", 2, 1],
                ["GlobalConfig where category = 'sample' or category = 'sample-plugin'", 3, 2],
                ["GlobalConfig where category = 'sample' and defaultValue in (${endpoint})", 1, 0],
                ["Zone where name in (${endpoint})", 1, 0],
                ["Zone where name in (query GlobalConfig.value)", 1, 0],
                ["Zone where name = 'none' or name in (${endpoint})", 1, 0],
                ["Zone where uuid in (query Zone.uuid where name in (${endpoint}))", 1, 0],
                ["Zone inner join Cluster on (Zone.uuid = Cluster.zoneUuid and name in (${endpoint}))", 1, 0],
                ["Zone inner join GlobalConfig on Zone.name = GlobalConfig.value", 1, 0]
        ]
        createAccount {
            name = "reader"
            password = "password"
        }
        def account = logInByAccount {
            accountName = "reader"
            password = "password"
        } as SessionInventory
        def ask = { String session, int expected ->
            questions.each {
                String question = it[0]
                assert zQLQuery { zql = "count " + question; sessionId = session }.results[0].total == it[expected]: question
                assert zQLQuery { zql = "query " + question; sessionId = session }.results[0].inventories.size() == it[expected]: question
            }
        }

        ask(adminSession(), 1)
        ask(account.uuid, 1)

        def plugin = dbf.persistAndRefresh(new FeaturePluginVO(id: "sample-plugin", version: "1.0.0",
                sha256: "0" * 64, packageName: "sample-plugin-1.0.0.zpkg", descriptor: "{}"))
        ask(adminSession(), 1)
        ask(account.uuid, 2)
        assert queryGlobalConfig {
            conditions = ["category=sample-plugin"]
            sessionId = account.uuid
        }.name == [order]

        dbf.remove(plugin)
        dbf.removeCollection(settings, GlobalConfigVO.class)
    }
}
