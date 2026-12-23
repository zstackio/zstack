package org.zstack.test.integration.longjob

import org.zstack.core.Platform
import org.zstack.core.db.DatabaseFacade
import org.zstack.core.db.SQL
import org.zstack.header.identity.AccountConstant
import org.zstack.header.longjob.LongJobState
import org.zstack.header.longjob.LongJobVO
import org.zstack.header.longjob.LongJobVO_
import org.zstack.test.integration.ZStackTest
import org.zstack.testlib.EnvSpec
import org.zstack.testlib.SubCase
import org.zstack.zql.ZQL

class LongJobPublicQuerySecurityCase extends SubCase {
    EnvSpec env
    String name = "public-query-security-" + UUID.randomUUID()
    String raw = '{"session":{"uuid":"fixture-query-owner"},"password":"fixture-password","name":"visible"}'

    void setup() { useSpring(ZStackTest.springSpec) }
    void environment() { env = env {} }
    void clean() {
        SQL.New(LongJobVO.class).eq(LongJobVO_.name, name).delete()
        env.delete()
    }

    void rejected(Closure action) {
        boolean denied = false
        try {
            action.call()
        } catch (Exception | AssertionError e) {
            assert e.toString().contains("LongJob field[jobData] cannot be used"): e.toString()
            denied = true
        }
        assert denied: "raw jobData must not be usable as a query oracle"
    }

    void test() {
        env.create {
            [4L, 7L].each { duration ->
                def vo = new LongJobVO()
                vo.uuid = Platform.getUuid()
                vo.apiId = Platform.getUuid()
                vo.accountUuid = AccountConstant.INITIAL_SYSTEM_ADMIN_UUID
                vo.name = name
                vo.jobName = "fixture"
                vo.jobData = raw
                vo.state = LongJobState.Suspended
                vo.executeTime = duration
                bean(DatabaseFacade.class).persist(vo)
            }
            assert queryLongJob { conditions = ["name=$name"] }.size() == 2
            rejected { queryLongJob { conditions = ["jobData~=%fixture-query-owner%"] } }
            rejected { queryLongJob { conditions = ["jobData=$raw"]; count = true } }
            rejected { queryLongJob { sortBy = "jobData" } }
            rejected { queryLongJob { sortBy = "longjob.jobData" } }
            ["query longjob.uuid where longjob.jobData = longjob.name",
             "query vminstance inner join longjob on vminstance.name = longjob.jobData",
             "query longjob.uuid where name in (query longjob.jobData)",
             "query longjob.uuid order by longjob.jobData asc",
             "count longjob order by hex(longjob.jobData) desc",
             "query longjob.uuid order by (longjob.jobData) asc",
             "query max(longjob.jobData)",
             "query lower(LongJob.jobData)",
             "query distinct(lower(longjob.jobData))",
             "query min(longjob.jobData)",
             "query longjob.uuid where jobData like '%fixture-query-owner%'",
             "count longjob where jobData like '%fixture-query-owner%'",
             "sum longjob.executeTime by name where jobData like '%fixture-query-owner%'",
             "query longjob.uuid order by jobData asc",
             "count longjob order by jobData asc",
             "sum longjob.executeTime by name order by jobData asc",
             "query longjob.uuid restrict by (longjob.jobData like '%fixture-query-owner%')",
             "query longjob.uuid where uuid in (query longjob.uuid where jobData like '%fixture-query-owner%')"].each { text ->
                rejected { zQLQuery { zql = text } }
            }
            def projected = queryLongJob { conditions = ["name=$name"]; fields = ["uuid", "jobData"] }
            assert projected.size() == 2
            projected.each { assert !it.jobData.contains("fixture-"); assert it.jobData.contains("visible") }
            def scalar = ZQL.fromString("query longjob.jobData where name='$name'").singleResult.inventories
            assert scalar.size() == 2
            assert !scalar.toString().contains("fixture-")
            def counts = ZQL.fromString("count longjob where name='$name' group by jobData").singleResult
            assert counts.total == 2
            assert !counts.inventoryCounts.toString().contains("fixture-")
            def sums = ZQL.fromString("sum longjob.executeTime by jobData where name='$name'").singleResult.inventories
            assert sums.size() == 1
            assert !sums[0][0].toString().contains("fixture-")
            assert sums[0][0].toString().contains("visible")
            assert sums[0][1] == 11L
            assert queryLongJob { conditions = ["name=$name"]; sortBy = "executeTime" }.size() == 2
        }
    }
}
