package org.zstack.test.unittest.kvm

import org.junit.Before
import org.junit.Test
import org.zstack.core.cloudbus.CloudBus
import org.zstack.core.config.GlobalConfigFacade
import org.zstack.core.thread.ThreadFacade
import org.zstack.header.errorcode.ErrorCode
import org.zstack.kvm.KVMAgentCommands
import org.zstack.kvm.KVMHostFactory
import org.zstack.kvm.RestartKvmAgentMsg
import org.zstack.kvm.RestartKvmAgentReply
import org.zstack.utils.data.SizeUnit

import static org.zstack.utils.clouderrorcode.CloudOperationsErrorCode.ORG_ZSTACK_KVM_10015
import static org.zstack.utils.clouderrorcode.CloudOperationsErrorCode.ORG_ZSTACK_KVM_10016
import static org.zstack.utils.clouderrorcode.CloudOperationsErrorCode.ORG_ZSTACK_KVM_10017

/**
 * What the management node does with a kvmagent's report of being over the hard memory limit when the restart is
 * refused. The bus and the timer are stand-ins: a restart gets the answer set here, a waiting try runs when the test
 * says so.
 */
class KvmAgentRestartRetryCase {
    KVMHostFactory factory
    List<Runnable> waiting
    int restarts
    long waitedSeconds
    String refusal

    @Before
    void setUp() {
        factory = new KVMHostFactory()
        waiting = []
        restarts = 0
        waitedSeconds = 0
        refusal = ORG_ZSTACK_KVM_10016

        factory.bus = [
                makeTargetServiceIdByResourceUuid: { Object... args -> },
                send                             : { Object... args ->
                    assert (args[0] as RestartKvmAgentMsg).hostUuid == "host1"
                    restarts++
                    if (args.length > 1) {
                        args[1].run(restartReply())
                    }
                }] as CloudBus
        factory.thdf = [
                submitTimeoutTask: { Runnable task, unit, long time ->
                    waitedSeconds += unit.toSeconds(time)
                    waiting.add(task)
                    return null
                }] as ThreadFacade
        factory.gcf = [getConfigValue: { Object... args -> SizeUnit.GIGABYTE.toByte(5) }] as GlobalConfigFacade
    }

    private RestartKvmAgentReply restartReply() {
        RestartKvmAgentReply reply = new RestartKvmAgentReply()
        if (refusal != null) {
            ErrorCode error = new ErrorCode("SYS.1006", "An operation failed", refusal)
            error.globalErrorCode = refusal
            reply.error = error
        }
        return reply
    }

    private void report(long memoryUsage) {
        factory.processKvmagentPhysicalMemUsageAbnormal(new KVMAgentCommands.HostProcessPhysicalMemoryUsageAlarmCmd(
                hostUuid: "host1", pid: "1", processName: "zstack-kvmagent", memoryUsage: memoryUsage))
    }

    private void waitForAll() {
        while (!waiting.isEmpty()) {
            waiting.remove(0).run()
        }
    }

    @Test
    void aRestartRefusedForRunningTasksIsTriedAgain() {
        report(SizeUnit.GIGABYTE.toByte(6))
        assert restarts == 1
        assert waiting.size() == 1

        refusal = null
        waitForAll()
        assert restarts == 2
        assert waitedSeconds == 10
    }

    @Test
    void afterAMinuteOfRunningTasksItGivesUp() {
        report(SizeUnit.GIGABYTE.toByte(6))
        waitForAll()
        assert restarts == 7
        assert waitedSeconds == 60
    }

    @Test
    void anyOtherAnswerIsFinal() {
        [ORG_ZSTACK_KVM_10015, ORG_ZSTACK_KVM_10017, null].each {
            refusal = it
            restarts = 0
            report(SizeUnit.GIGABYTE.toByte(6))
            waitForAll()
            assert restarts == 1: it
        }
    }

    @Test
    void belowTheHardLimitNothingIsRestarted() {
        report(SizeUnit.GIGABYTE.toByte(5))
        assert restarts == 0
    }
}
