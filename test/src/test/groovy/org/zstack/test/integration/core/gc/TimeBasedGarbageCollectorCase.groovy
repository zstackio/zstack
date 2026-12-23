package org.zstack.test.integration.core.gc

import static org.zstack.utils.clouderrorcode.CloudOperationsErrorCode.*;

import org.zstack.core.Platform
import org.zstack.core.cloudbus.EventFacade
import org.zstack.core.db.DatabaseFacade
import org.zstack.core.db.SQL
import org.zstack.core.gc.GCCompletion
import org.zstack.core.gc.GCGlobalConfig
import org.zstack.core.gc.GCStatus
import org.zstack.core.gc.GarbageCollector
import org.zstack.core.gc.GarbageCollectorVO
import org.zstack.core.gc.GarbageCollectorManagerImpl
import org.zstack.core.gc.TimeBasedGarbageCollector
import org.zstack.core.plugin.FeaturePluginLoader
import org.zstack.sdk.GarbageCollectorInventory
import org.zstack.testlib.SubCase
import org.zstack.utils.TaskContext

import javax.tools.ToolProvider
import java.nio.file.Files
import java.util.concurrent.TimeUnit
import java.util.jar.JarEntry
import java.util.jar.JarOutputStream
import static org.zstack.core.Platform.operr

/**
 * Created by xing5 on 2017/3/2.
 */
class TimeBasedGarbageCollectorCase extends SubCase {
    DatabaseFacade dbf
    GarbageCollectorManagerImpl gcMgr
    String adminSessionUuid

    static enum Behavior {
        SUCCESS,
        FAILURE,
        CANCEL
    }

    class TimeBasedGC1 extends TimeBasedGarbageCollector {
        Closure triggerNowLogic

        void doCancel() {
            cancel()
        }

        @Override
        protected void triggerNow(GCCompletion completion) {
            def ret = triggerNowLogic()
            if (ret == Behavior.SUCCESS) {
                completion.success()
            } else if (ret == Behavior.FAILURE) {
                completion.fail(org.zstack.core.Platform.operr(ORG_ZSTACK_TEST_INTEGRATION_CORE_GC_10012, "failure"))
            } else if (ret == Behavior.CANCEL) {
                completion.cancel()
            } else {
                assert false: "unknown behavior $ret"
            }
        }
    }

    static Closure<Behavior> triggerNowLogicInDb

    static class TimeBasedGCInDb extends TimeBasedGarbageCollector {
        @Override
        protected void triggerNow(GCCompletion completion) {
            def ret = triggerNowLogicInDb()
            if (ret == Behavior.SUCCESS) {
                completion.success()
            } else if (ret == Behavior.FAILURE) {
                completion.fail(org.zstack.core.Platform.operr(ORG_ZSTACK_TEST_INTEGRATION_CORE_GC_10013, "failure"))
            } else if (ret == Behavior.CANCEL) {
                completion.cancel()
            } else {
                assert false: "unknown behavior $ret"
            }
        }

        void save() {
            saveToDb()
        }
    }

    static List<String> probeRuns = Collections.synchronizedList([])
    static Map<String, GCCompletion> heldRuns = Collections.synchronizedMap([:])

    // the jobs of the probe plugin end up here, each version of the plugin with its own classes of the same names
    static void probeRan(String version, GarbageCollector gc, GCCompletion completion) {
        probeRuns.add("${version} ${gc.uuid}".toString())
        if (gc.NAME == "held") {
            heldRuns[gc.uuid] = completion
        } else {
            completion.success()
        }
    }

    private static File probePlugin(String version) {
        File dir = Files.createTempDirectory("gc-probe").toFile()
        File classes = new File(dir, "build")
        [classes, new File(dir, "lib")].each { it.mkdirs() }
        def types = [TimerJob: "TimeBasedGarbageCollector {",
                     EventJob: "EventBasedGarbageCollector { protected void setup() { onEvent(\"/test/gc-probe\", (tokens, data) -> true); }"]
        def options = ["-proc:none", "-cp", System.getProperty("java.class.path"), "-d", classes.path]
        types.each { type, body ->
            File source = new File(dir, "${type}.java")
            source.text = "package org.zstack.plugin.gcprobe; import org.zstack.core.gc.*; public class ${type} extends ${body}" +
                    " protected void triggerNow(GCCompletion completion) { ${TimeBasedGarbageCollectorCase.name}.probeRan(\"${version}\", this, completion); } }"
            options.add(source.path)
        }
        assert ToolProvider.systemJavaCompiler.run(null, null, null, options as String[]) == 0
        new JarOutputStream(new FileOutputStream(new File(dir, "lib/gc-probe.jar"))).withStream { jar ->
            types.keySet().each {
                String entry = "org/zstack/plugin/gcprobe/${it}.class"
                jar.putNextEntry(new JarEntry(entry))
                jar.write(new File(classes, entry).bytes)
            }
        }
        new File(dir, "plugin.yaml").text = "id: gc-probe\nrequires: {contract: '>=1.5'}\nmn:\n  jars: [lib/gc-probe.jar]\n" +
                "  gc: [org.zstack.plugin.gcprobe.TimerJob, org.zstack.plugin.gcprobe.EventJob]\n"
        return dir
    }

    @Override
    void setup() {
    }

    @Override
    void environment() {
        adminSessionUuid = loginAsAdmin().uuid
    }

    void testGCSuccess() {
        int count = 0

        def gc = new TimeBasedGC1()
        gc.NAME = "testGCSuccess"
        gc.triggerNowLogic = {
            count ++
            return Behavior.SUCCESS
        }
        gc.submit(500, TimeUnit.MILLISECONDS)

        retryInSecs {
            assert count == 1
            assert dbFindByUuid(gc.uuid, GarbageCollectorVO.class).status == GCStatus.Done
        }

        // confirm the GC is not called anymore
        TimeUnit.SECONDS.sleep(1)
        assert count == 1
    }

    void testGCFail() {
        int count = 0

        def gc = new TimeBasedGC1()
        gc.NAME = "testGCFail"
        gc.triggerNowLogic = {
            count ++
            return Behavior.FAILURE
        }
        gc.submit(500, TimeUnit.MILLISECONDS)

        retryInSecs {
            GarbageCollectorVO vo = dbFindByUuid(gc.uuid, GarbageCollectorVO.class)
            assert vo != null
            assert count > 1
        }

        gc.doCancel()
    }

    void testGCCancel() {
        boolean called = false

        def gc = new TimeBasedGC1()
        gc.NAME = "testGCCancel"
        gc.triggerNowLogic = {
            called = true
            return Behavior.CANCEL
        }
        gc.submit(500, TimeUnit.MILLISECONDS)


        retryInSecs {
            assert called
            assert dbFindByUuid(gc.uuid, GarbageCollectorVO.class).status == GCStatus.Done
        }
    }

    void testGCException() {
        int count = 0
        def gc = new TimeBasedGC1()
        gc.NAME = "testGCException"
        gc.triggerNowLogic = {
            count ++
            throw new Exception("on purpose")
        }
        gc.submit(500, TimeUnit.MILLISECONDS)

        retryInSecs {
            // confirm the job is still there
            GarbageCollectorVO vo = dbFindByUuid(gc.uuid, GarbageCollectorVO.class)
            assert count > 1
            assert vo != null
        }

        gc.doCancel()
    }


    void testGCLoadedFromDbSuccess() {
        boolean called = false
        def gc = new TimeBasedGCInDb()
        gc.NEXT_TIME = 500
        gc.NEXT_TIME_UNIT = TimeUnit.MILLISECONDS
        gc.NAME = "testGCLoadedFromDbSuccess"
        gc.save()

        GarbageCollectorVO vo = dbFindByUuid(gc.uuid, GarbageCollectorVO.class)
        vo.setManagementNodeUuid(null)
        dbf.update(vo)

        triggerNowLogicInDb = {
            called = true
            return Behavior.SUCCESS
        }

        gcMgr.managementNodeReady()

        retryInSecs {
            assert called
            assert dbFindByUuid(gc.uuid, GarbageCollectorVO.class).status == GCStatus.Done
        }
    }

    void testGCLoadedFromDbFailure() {
        def gc = new TimeBasedGCInDb()
        gc.NEXT_TIME = 500
        gc.NAME = "testGCLoadedFromDbFailure"
        gc.NEXT_TIME_UNIT = TimeUnit.MILLISECONDS
        gc.save()

        GarbageCollectorVO vo = dbFindByUuid(gc.uuid, GarbageCollectorVO.class)
        vo.setManagementNodeUuid(null)
        dbf.update(vo)

        triggerNowLogicInDb = {
            return Behavior.FAILURE
        }

        gcMgr.managementNodeReady()

        retryInSecs {
            vo = dbFindByUuid(gc.uuid, GarbageCollectorVO.class)
            assert vo != null
            assert vo.status == GCStatus.Idle
        }
    }

    void testGCLoadedFromDbCancel() {
        boolean called = false
        def gc = new TimeBasedGCInDb()
        gc.NAME = "testGCLoadedFromDbCancel"
        gc.NEXT_TIME = 500
        gc.NEXT_TIME_UNIT = TimeUnit.MILLISECONDS
        gc.save()

        GarbageCollectorVO vo = dbFindByUuid(gc.uuid, GarbageCollectorVO.class)
        vo.setManagementNodeUuid(null)
        dbf.update(vo)

        triggerNowLogicInDb = {
            called = true
            return Behavior.CANCEL
        }

        gcMgr.managementNodeReady()

        retryInSecs {
            assert called
            assert dbFindByUuid(gc.uuid, GarbageCollectorVO.class).status == GCStatus.Done
        }
    }

    void testGCScanOrphan() {
        boolean called = false
        def gc = new TimeBasedGCInDb()
        gc.NEXT_TIME = 500
        gc.NEXT_TIME_UNIT = TimeUnit.MILLISECONDS
        gc.NAME = "testGCScanOrphan"
        gc.save()

        GarbageCollectorVO vo = dbFindByUuid(gc.uuid, GarbageCollectorVO.class)
        vo.setManagementNodeUuid(null)
        dbf.update(vo)

        GCGlobalConfig.SCAN_ORPHAN_JOB_INTERVAL.updateValue(1)
        gcMgr.start()

        triggerNowLogicInDb = {
            called = true
            return Behavior.SUCCESS
        }

        retryInSecs {
            assert called
            assert dbFindByUuid(gc.uuid, GarbageCollectorVO.class).status == GCStatus.Done
        }
    }

    void testGCInDBTriggeredByApiWithMgmtUuidNull() {
        boolean called = false
        def gc = new TimeBasedGCInDb()
        gc.NEXT_TIME = 500
        gc.NEXT_TIME_UNIT = TimeUnit.MILLISECONDS
        gc.NAME = "testGCInDBTriggeredByApi"
        gc.save()

        GarbageCollectorVO vo = dbFindByUuid(gc.uuid, GarbageCollectorVO.class)
        vo.setManagementNodeUuid(null)
        dbf.update(vo)

        triggerNowLogicInDb = {
            called = true
            return Behavior.SUCCESS
        }

        triggerGCJob {
            uuid = gc.uuid
            sessionId = adminSessionUuid
        }

        retryInSecs {
            assert called
            assert dbFindByUuid(gc.uuid, GarbageCollectorVO.class).status == GCStatus.Done
        }
    }

    void testGCInDBTriggeredByApiWithMgmtUuidNotNull() {
        boolean called = false
        def gc = new TimeBasedGCInDb()
        gc.NEXT_TIME = 500
        gc.NEXT_TIME_UNIT = TimeUnit.MILLISECONDS
        gc.NAME = "testGCInDBTriggeredByApi"
        gc.save()

        triggerNowLogicInDb = {
            called = true
            return Behavior.SUCCESS
        }

        triggerGCJob {
            uuid = gc.uuid
            sessionId = adminSessionUuid
        }

        retryInSecs {
            assert called
            assert dbFindByUuid(gc.uuid, GarbageCollectorVO.class).status == GCStatus.Done
        }
    }

    void testQueryGCJob() {
        int count = 0

        def gc = new TimeBasedGC1()
        gc.NAME = "testQueryGCJob"
        gc.triggerNowLogic = {
            count ++
            return Behavior.SUCCESS
        }
        gc.submit(500, TimeUnit.DAYS)

        GarbageCollectorInventory inv = queryGCJob {
            conditions = ["name=${gc.NAME}".toString()]
            sessionId = adminSessionUuid
        }[0]

        assert inv.uuid == gc.uuid
        assert inv.status == GCStatus.Idle.toString()
    }

    void testTimeBasedGCJobContext() {
        int count = 0

        TaskContext.putTaskContextItem("test", "test trigger")
        def contextInGC1 = null
        def contextInGC2 = null
        def gc = new TimeBasedGC1()
        gc.NAME = "testTimeBasedGCJobContext"
        gc.triggerNowLogic = {
            if (count == 0) {
                contextInGC1 = TaskContext.getTaskContextItem("test")
                TaskContext.putTaskContextItem("test", "test trigger")
                count ++
                return Behavior.FAILURE
            } else if (count == 1) {
                contextInGC2 = TaskContext.getTaskContextItem("test")
                count ++
                return Behavior.FAILURE
            }

            count ++
            return Behavior.SUCCESS
        }
        gc.submit(500, TimeUnit.MILLISECONDS)

        retryInSecs {
            assert count == 3
            assert dbFindByUuid(gc.uuid, GarbageCollectorVO.class).status == GCStatus.Done
            assert contextInGC1 == null
            assert contextInGC2 == null
        }

        TaskContext.removeTaskContext()
    }

    void testPluginJobsGoOnWithTheNextVersion() {
        def loader = bean(FeaturePluginLoader.class)
        def job = { type -> loader.classLoaders()["gc-probe"].loadClass("org.zstack.plugin.gcprobe.${type}").newInstance() }
        def versions = { gc -> probeRuns.findAll { it.endsWith(gc.uuid) }.collect { it[0] } }
        def row = { gc -> dbFindByUuid(gc.uuid, GarbageCollectorVO.class) }
        def managed = { gc -> gcMgr.managedGarbageCollectors[gc.uuid] }
        def dirs = ["1", "2"].collect { probePlugin(it) }
        GCGlobalConfig.SCAN_ORPHAN_JOB_INTERVAL.updateValue(3600)

        loader.load("gc-probe", dirs[0])
        def timer = job("TimerJob")
        timer.submit(3, TimeUnit.SECONDS)
        def event = job("EventJob")
        event.submit()
        // two runs in progress when the version changes
        def failing = job("TimerJob")
        failing.NAME = "held"
        failing.submit(1, TimeUnit.MILLISECONDS)
        def late = job("TimerJob")
        late.NAME = "held"
        late.submit(1, TimeUnit.DAYS)
        triggerGCJob {
            uuid = late.uuid
            sessionId = adminSessionUuid
        }
        int platformRuns = 0
        def platform = new TimeBasedGC1()
        platform.NAME = "testPluginJobsGoOnWithTheNextVersion"
        platform.triggerNowLogic = {
            platformRuns ++
            return Behavior.SUCCESS
        }
        platform.submit(5, TimeUnit.SECONDS)
        retryInSecs {
            assert heldRuns.keySet() == [failing.uuid, late.uuid] as Set
        }
        def platformRow = row(platform)

        loader.switchTo("gc-probe", dirs[1])
        [timer, event, failing, late].each {
            assert row(it).status == GCStatus.Idle
            assert row(it).managementNodeUuid == null
            assert managed(it) == null
        }
        heldRuns[failing.uuid].fail(operr(ORG_ZSTACK_TEST_INTEGRATION_CORE_GC_10012, "failure"))

        // a job of the platform goes on through the switch
        assert managed(platform).is(platform)
        assert row(platform).managementNodeUuid == Platform.managementServerId
        assert row(platform).lastOpDate == platformRow.lastOpDate

        gcMgr.managementNodeReady()
        retryInSecs(15) {
            assert versions(timer) == ["2"]
            assert versions(event) == ["2"]
            assert versions(failing) == ["1", "2"]
            assert [timer, event, failing, platform].every { row(it).status == GCStatus.Done }
            assert managed(late) != null
        }

        // the old run that succeeds only now ends the job, but leaves the one that took over to the next unload
        def next = managed(late)
        assert !next.is(late)
        heldRuns[late.uuid].success()
        assert row(late).status == GCStatus.Done
        assert managed(late).is(next)

        // neither a timer nor the event starts the old classes any more
        bean(EventFacade.class).fire("/test/gc-probe", "trigger it")
        TimeUnit.SECONDS.sleep(4)
        assert probeRuns.size() == 5
        assert platformRuns == 1

        loader.unload("gc-probe")
        assert managed(late) == null
        dirs.each { it.deleteDir() }
    }

    @Override
    void test() {
        dbf = bean(DatabaseFacade.class)
        gcMgr = bean(GarbageCollectorManagerImpl.class)

        testGCSuccess()
        testGCFail()
        testGCCancel()
        testGCException()
        testGCLoadedFromDbSuccess()
        testGCLoadedFromDbCancel()
        testGCLoadedFromDbFailure()
        testGCScanOrphan()
        testGCInDBTriggeredByApiWithMgmtUuidNull()
        testGCInDBTriggeredByApiWithMgmtUuidNotNull()
        testQueryGCJob()
        testTimeBasedGCJobContext()
        testPluginJobsGoOnWithTheNextVersion()
    }

    @Override
    void clean() {
        SQL.New(GarbageCollectorVO.class).delete()
    }
}
