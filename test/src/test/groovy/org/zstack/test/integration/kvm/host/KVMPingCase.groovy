package org.zstack.test.integration.kvm.host

import org.springframework.http.HttpEntity
import org.springframework.web.util.UriComponentsBuilder
import org.zstack.compute.host.HostGlobalConfig
import org.zstack.compute.host.HostManagerImpl
import org.zstack.compute.host.HostReconnectTask
import org.zstack.compute.host.HostTrackImpl
import org.zstack.core.cloudbus.CloudBus
import org.zstack.core.cloudbus.EventCallback
import org.zstack.core.cloudbus.EventFacade
import org.zstack.core.config.GlobalConfigFacadeImpl
import org.zstack.core.db.DatabaseFacade
import org.zstack.core.db.Q
import org.zstack.core.db.SQL
import org.zstack.core.upgrade.AgentVersionVO
import org.zstack.core.upgrade.AgentVersionVO_
import org.zstack.core.upgrade.UpgradeGlobalConfig
import org.zstack.header.core.NoErrorCompletion
import org.zstack.header.errorcode.SysErrors
import org.zstack.header.host.*
import org.zstack.header.rest.RESTConstant
import org.zstack.header.rest.RESTFacade
import org.zstack.kvm.KVMAgentCommands
import org.zstack.kvm.KVMConstant
import org.zstack.kvm.KVMGlobalConfig
import org.zstack.kvm.KVMHostAsyncHttpCallMsg
import org.zstack.kvm.KVMHostFactory
import org.zstack.kvm.KVMReconnectHostTask
import org.zstack.sdk.ClusterInventory
import org.zstack.sdk.HostInventory
import org.zstack.test.integration.kvm.KvmTest
import org.zstack.testlib.EnvSpec
import org.zstack.testlib.SubCase
import org.zstack.utils.FieldUtils
import org.zstack.utils.gson.JSONObjectUtil

import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

import static org.zstack.utils.CollectionDSL.e
import static org.zstack.utils.CollectionDSL.map

class KVMPingCase extends SubCase {
    EnvSpec env
    CloudBus bus
    GlobalConfigFacadeImpl gcf

    @Override
    void clean() {
        env.delete()
    }

    static Closure<HostReconnectTask.CanDoAnswer> canDoReconnectFunc

    @Override
    void setup() {
        useSpring(KvmTest.springSpec)
    }

    @Override
    void environment() {
        env = makeEnv {
            zone {
                name = "zone"

                cluster {
                    name = "cluster"

                    kvm {
                        name = "kvm1"
                        managementIp = "127.0.0.1"
                        username = "root"
                        password = "password"
                    }

                    kvm {
                        name = "kvm2"
                        managementIp = "127.0.0.2"
                        username = "root"
                        password = "password"
                    }
                }
            }
        }
    }

    void waitHostStateChange(String hostUuid, HostState state) {
        retryInSecs {
            assert Q.New(HostVO.class).select(HostVO_.state).eq(HostVO_.uuid, hostUuid).findValue() == state
        }
    }

    void waitHostDisconnected(String hostUuid) {
        retryInSecs {
            assert Q.New(HostVO.class).select(HostVO_.status).eq(HostVO_.uuid, hostUuid).findValue() == HostStatus.Disconnected
        }
    }

    void waitHostConnected(String hostUuid) {
        retryInSecs {
            assert Q.New(HostVO.class).select(HostVO_.status).eq(HostVO_.uuid, hostUuid).findValue() == HostStatus.Connected
        }
    }

    void recoverHostToConnected(String hostUuid) {
        env.cleanSimulatorHandlers()
        canDoReconnectFunc = {  HostReconnectTask.CanDoAnswer.Ready }
        waitHostConnected(hostUuid)
    }

    void testHostReconnectAfterPingFailure() {
        canDoReconnectFunc = {  HostReconnectTask.CanDoAnswer.Ready }

        HostInventory kvm1 = env.inventoryByName("kvm1")

        boolean pingSuccess = false

        env.afterSimulator(KVMConstant.KVM_PING_PATH) { KVMAgentCommands.PingResponse rsp, HttpEntity<String> e ->
            KVMAgentCommands.PingCmd cmd = JSONObjectUtil.toObject(e.getBody(), KVMAgentCommands.PingCmd.class)
            assert cmd.kvmagentPhysicalMemoryUsageAlarmThreshold == gcf.getConfigValue(KVMGlobalConfig.CATEGORY, KVMGlobalConfig.KVMAGENT_PHYSICAL_MEMORY_USAGE_ALARM_THRESHOLD.getName(), Long.class);
            assert cmd.kvmagentPhysicalMemoryUsageHardLimit == gcf.getConfigValue(KVMGlobalConfig.CATEGORY, KVMGlobalConfig.KVMAGENT_PHYSICAL_MEMORY_USAGE_HARD_LIMIT.getName(), Long.class);

            if (cmd.hostUuid == kvm1.uuid && !pingSuccess) {
                throw new RuntimeException("failure on purpose")
            } else {
                rsp.hostUuid = cmd.hostUuid
            }

            return rsp
        }

        updateGlobalConfig {
            category = "configurableTimeout"
            name = ReconnectHostMsg.class.name
            value = "1234567"
        }

        long timeoutVal = 0

        def cleanup = notifyWhenReceivedMessage(ReconnectHostMsg.class) { ReconnectHostMsg msg ->
            if (msg.hostUuid == kvm1.uuid) {
                timeoutVal = msg.getTimeout()
            }
        }

        waitHostDisconnected(kvm1.uuid)
        pingSuccess = true
        waitHostConnected(kvm1.uuid)
        assert timeoutVal == 1234567

        cleanup()
    }

    void testNoPingWhenHostMaintainedAndPingAfterEnabled() {
        canDoReconnectFunc = {  HostReconnectTask.CanDoAnswer.Ready }
        HostInventory kvm1 = env.inventoryByName("kvm1")

        waitHostConnected(kvm1.uuid)

        changeHostState {
            uuid = kvm1.uuid
            stateEvent = HostStateEvent.maintain
        }

        waitHostStateChange(kvm1.uuid, HostState.Maintenance)

        int count = 0

        def cleanup = notifyWhenReceivedMessage(PingHostMsg.class) { PingHostMsg msg ->
            if (msg.hostUuid == kvm1.uuid) {
                count ++
            }
        }

        TimeUnit.SECONDS.sleep(3L)
        assert count == 0

        changeHostState {
            uuid = kvm1.uuid
            stateEvent = HostStateEvent.enable
        }

        waitHostStateChange(kvm1.uuid, HostState.Enabled)

        count = 0

        retryInSecs {
            assert count > 0
        }

        cleanup()
        recoverHostToConnected(kvm1.uuid)
    }

    void testNoPingIfAutoReconnectIsFalse() {
        canDoReconnectFunc = {  HostReconnectTask.CanDoAnswer.Ready }

        boolean pingSuccess = false

        HostInventory kvm1 = env.inventoryByName("kvm1")

        env.simulator(KVMConstant.KVM_PING_PATH) { HttpEntity<String> e, EnvSpec espec ->
            KVMAgentCommands.PingCmd cmd = JSONObjectUtil.toObject(e.getBody(), KVMAgentCommands.PingCmd.class)

            def rsp = new KVMAgentCommands.PingResponse()
            if (cmd.hostUuid == kvm1.uuid && !pingSuccess) {
                throw new RuntimeException("failure on purpose")
            } else {
                rsp.hostUuid = cmd.hostUuid
            }

            return rsp
        }

        HostGlobalConfig.AUTO_RECONNECT_ON_ERROR.updateValue(false)
        waitHostDisconnected(kvm1.uuid)

        retryInSecs {
            assert Q.New(HostVO.class).select(HostVO_.status).eq(HostVO_.uuid, kvm1.uuid).findValue() == HostStatus.Disconnected
        }
        
        TimeUnit.SECONDS.sleep(2L)

        int count = 0

        def cleanup = notifyWhenReceivedMessage(PingHostMsg.class) { PingHostMsg msg ->
            if (msg.hostUuid == kvm1.uuid) {
                count ++
            }
        }

        TimeUnit.SECONDS.sleep(2L)
        assert count == 0

        HostGlobalConfig.AUTO_RECONNECT_ON_ERROR.updateValue(true)
        pingSuccess = true
        waitHostConnected(kvm1.uuid)

        cleanup()
        recoverHostToConnected(kvm1.uuid)
    }

    void testNoPingIfConnectFailTooManyTimes() {
        canDoReconnectFunc = {  HostReconnectTask.CanDoAnswer.Ready }
        def kvm1 = env.inventoryByName("kvm1") as HostInventory
        int connectCount  = 0

        env.afterSimulator(KVMConstant.KVM_PING_PATH) { rsp, HttpEntity<String> e->
            KVMAgentCommands.PingCmd cmd = JSONObjectUtil.toObject(e.getBody(), KVMAgentCommands.PingCmd.class)

            if (cmd.hostUuid == kvm1.uuid && new Random().nextBoolean()) {
                throw new RuntimeException("failure on purpose")
            } else {
                rsp.hostUuid = cmd.hostUuid
            }

            return rsp
        }

        boolean limitAttemtpsThisTime = new Random().nextBoolean()
        logger.debug(String.format("limit this time: %s", limitAttemtpsThisTime))

        if (limitAttemtpsThisTime) {
            HostGlobalConfig.AUTO_RECONNECT_ON_ERROR_MAX_ATTEMPT_NUM.updateValue(1)
        }
        env.afterSimulator(KVMConstant.KVM_CONNECT_PATH) { rsp, HttpEntity<String> entity ->
            rsp.success = true
            def cmd = json(entity.getBody(),KVMAgentCommands.ConnectCmd.class)
            if (cmd.hostUuid == kvm1.uuid) {
                connectCount++
                rsp.success = false
                rsp.error = "on purpose"
            }

            return rsp
        }

        SQL.New(HostVO.class).eq(HostVO_.uuid, kvm1.uuid).set(HostVO_.status, HostStatus.Disconnected).update()
        sleep(3000)

        if (limitAttemtpsThisTime) {
            assert connectCount == 1
            assert Q.New(HostVO.class).eq(HostVO_.uuid, kvm1.uuid).select(HostVO_.status).findValue() == HostStatus.Disconnected
        } else {
            assert retryInSecs { return connectCount > 1 }
            assert Q.New(HostVO.class).eq(HostVO_.uuid, kvm1.uuid).select(HostVO_.status).findValue() != HostStatus.Connected
        }

        env.cleanSimulatorHandlers()
        env.cleanAfterSimulatorHandlers()
        canDoReconnectFunc = {  HostReconnectTask.CanDoAnswer.Ready }
        reconnectHost {
            uuid = kvm1.uuid
        }
    }

    void testContinuePingIfHostNoReconnect() {
        canDoReconnectFunc = {  HostReconnectTask.CanDoAnswer.NoReconnect }

        HostInventory kvm1 = env.inventoryByName("kvm1")

        env.simulator(KVMConstant.KVM_PING_PATH) { HttpEntity<String> e, EnvSpec espec ->
            KVMAgentCommands.PingCmd cmd = JSONObjectUtil.toObject(e.getBody(), KVMAgentCommands.PingCmd.class)

            def rsp = new KVMAgentCommands.PingResponse()
            if (cmd.hostUuid == kvm1.uuid) {
                rsp.success = false
                rsp.error = "on purpose"
            } else {
                rsp.hostUuid = cmd.hostUuid
            }

            return rsp
        }

        waitHostDisconnected(kvm1.uuid)

        int count = 0

        def cleanup = notifyWhenReceivedMessage(PingHostMsg.class) { PingHostMsg msg ->
            if (msg.hostUuid == kvm1.uuid) {
                count ++
            }
        }

        retryInSecs {
            assert count > 0
        }

        cleanup()
        recoverHostToConnected(kvm1.uuid)
    }

    void testNoPingAfterHostDeleted() {
        ClusterInventory cluster = env.inventoryByName("cluster")

        HostInventory kvm = addKVMHost {
            clusterUuid = cluster.uuid
            managementIp = "127.0.0.3"
            name = "kvm3"
            username = "root"
            password = "password"
        }

        int count = 0
        def cleanup = notifyWhenReceivedMessage(PingHostMsg.class) { PingHostMsg msg ->
            if (msg.hostUuid == kvm.uuid) {
                count ++
            }
        }

        retryInSecs {
            assert count > 0
        }

        deleteHost { uuid = kvm.uuid }

        count = 0

        TimeUnit.SECONDS.sleep(3L)

        assert count == 0

        cleanup()
    }

    void testPingAfterRescanHost() {
        canDoReconnectFunc = {  HostReconnectTask.CanDoAnswer.Ready }

        HostInventory kvm1 = env.inventoryByName("kvm1")
        HostTrackImpl tracker = bean(HostTrackImpl.class)
        tracker.reScanHost()

        int count = 0

        def cleanup = notifyWhenReceivedMessage(PingHostMsg.class) { PingHostMsg msg ->
            if (msg.hostUuid == kvm1.uuid) {
                count ++
            }
        }

        retryInSecs {
            assert count > 0
        }

        cleanup()
    }

    void testNoPingIfHostNotReadyToReconnect() {
        canDoReconnectFunc = {  HostReconnectTask.CanDoAnswer.NotReady }

        HostInventory kvm1 = env.inventoryByName("kvm1")

        env.simulator(KVMConstant.KVM_PING_PATH) { HttpEntity<String> e, EnvSpec espec ->
            KVMAgentCommands.PingCmd cmd = JSONObjectUtil.toObject(e.getBody(), KVMAgentCommands.PingCmd.class)

            def rsp = new KVMAgentCommands.PingResponse()
            if (cmd.hostUuid == kvm1.uuid) {
                rsp.success = false
                rsp.error = "on purpose"
            } else {
                rsp.hostUuid = cmd.hostUuid
            }

            return rsp
        }

        waitHostDisconnected(kvm1.uuid)

        int count = 0

        def cleanup = notifyWhenReceivedMessage(PingHostMsg.class) { PingHostMsg msg ->
            if (msg.hostUuid == kvm1.uuid) {
                count ++
            }
        }

        TimeUnit.SECONDS.sleep(3L)
        assert count == 0

        cleanup()
        recoverHostToConnected(kvm1.uuid)
    }

    void testManagementNodeReadyConnectAllHost() {
        HostManagerImpl hostManager = bean(HostManagerImpl.class)

        def count = 0
        def cleanup = notifyWhenReceivedMessage(ConnectHostMsg.class) { ConnectHostMsg msg ->
            count++
        }

        hostManager.managementNodeReady()

        retryInSecs {
            assert count == 0
            assert Q.New(HostVO.class).eq(HostVO_.status, HostStatus.Connected).count() == 2
        }

        cleanup()
    }

    void testGrayscaleUpgradePingNullHostUuidOnUpgradedHost() {
        canDoReconnectFunc = { HostReconnectTask.CanDoAnswer.Ready }
        HostInventory kvm1 = env.inventoryByName("kvm1")
        DatabaseFacade dbf = bean(DatabaseFacade.class)
        EventFacade evtf = bean(EventFacade.class)
        String dbVersion = dbf.getDbVersion()

        AtomicBoolean agentRestarted = new AtomicBoolean(true)
        AtomicInteger disconnectedEvents = new AtomicInteger(0)
        AtomicInteger connectCount = new AtomicInteger(0)
        AtomicInteger vmSyncCount = new AtomicInteger(0)

        EventCallback disconnectedCb = new EventCallback() {
            @Override
            protected void run(Map tokens, Object data) {
                HostCanonicalEvents.HostDisconnectedData d = (HostCanonicalEvents.HostDisconnectedData) data
                if (d.hostUuid == kvm1.uuid) {
                    disconnectedEvents.incrementAndGet()
                }
            }
        }
        evtf.on(HostCanonicalEvents.HOST_DISCONNECTED_PATH, disconnectedCb)

        def vmSyncCleanup = notifyWhenReceivedMessage(KVMHostAsyncHttpCallMsg.class) { KVMHostAsyncHttpCallMsg msg ->
            if (msg.hostUuid == kvm1.uuid && msg.path == KVMConstant.KVM_VM_SYNC_PATH && !agentRestarted.get()) {
                vmSyncCount.incrementAndGet()
            }
        }

        try {
            updateGlobalConfig {
                category = UpgradeGlobalConfig.CATEGORY
                name = UpgradeGlobalConfig.GRAYSCALE_UPGRADE.name
                value = "true"
            }

            env.afterSimulator(KVMConstant.KVM_CONNECT_PATH) { rsp, HttpEntity<String> e ->
                KVMAgentCommands.ConnectCmd cmd = JSONObjectUtil.toObject(e.body, KVMAgentCommands.ConnectCmd.class)
                if (cmd.hostUuid == kvm1.uuid) {
                    connectCount.incrementAndGet()
                    agentRestarted.set(false)
                }
                return rsp
            }

            // Simulate restarted upgraded kvmagent: hostUuid is null in memory,
            // while version is read from /var/lib/zstack/kvmagent_version (non-null).
            env.afterSimulator(KVMConstant.KVM_PING_PATH) { KVMAgentCommands.PingResponse rsp, HttpEntity<String> e ->
                KVMAgentCommands.PingCmd cmd = JSONObjectUtil.toObject(e.body, KVMAgentCommands.PingCmd.class)
                if (cmd.hostUuid == kvm1.uuid && agentRestarted.get()) {
                    rsp.hostUuid = null
                    rsp.version = dbVersion
                }
                return rsp
            }

            retryInSecs {
                assert disconnectedEvents.get() >= 1
                assert connectCount.get() >= 1
                assert !agentRestarted.get()
                assert vmSyncCount.get() >= 1
                assert Q.New(HostVO.class).select(HostVO_.status).eq(HostVO_.uuid, kvm1.uuid).findValue() == HostStatus.Connected
            }
        } finally {
            vmSyncCleanup()
            evtf.off(disconnectedCb)
            updateGlobalConfig {
                category = UpgradeGlobalConfig.CATEGORY
                name = UpgradeGlobalConfig.GRAYSCALE_UPGRADE.name
                value = "false"
            }
            env.cleanAfterSimulatorHandlers()
            env.cleanSimulatorHandlers()
            waitHostConnected(kvm1.uuid)
        }
    }

    void testGrayscaleUpgradePingNullHostUuidOnUnupgradedHost() {
        canDoReconnectFunc = { HostReconnectTask.CanDoAnswer.Ready }
        HostInventory kvm2 = env.inventoryByName("kvm2")
        EventFacade evtf = bean(EventFacade.class)
        String oldVersion = "5.4.16"
        boolean originVmSyncOnHostPing = KVMGlobalConfig.VM_SYNC_ON_HOST_PING.value(Boolean.class)

        AtomicBoolean agentRestarted = new AtomicBoolean(false)
        AtomicInteger disconnectedEvents = new AtomicInteger(0)
        AtomicInteger connectCount = new AtomicInteger(0)
        AtomicInteger vmSyncCount = new AtomicInteger(0)

        EventCallback disconnectedCb = new EventCallback() {
            @Override
            protected void run(Map tokens, Object data) {
                HostCanonicalEvents.HostDisconnectedData d = (HostCanonicalEvents.HostDisconnectedData) data
                if (d.hostUuid == kvm2.uuid) {
                    disconnectedEvents.incrementAndGet()
                }
            }
        }
        evtf.on(HostCanonicalEvents.HOST_DISCONNECTED_PATH, disconnectedCb)

        def vmSyncCleanup = notifyWhenReceivedMessage(KVMHostAsyncHttpCallMsg.class) { KVMHostAsyncHttpCallMsg msg ->
            if (msg.hostUuid == kvm2.uuid && msg.path == KVMConstant.KVM_VM_SYNC_PATH) {
                vmSyncCount.incrementAndGet()
            }
        }

        try {
            KVMGlobalConfig.VM_SYNC_ON_HOST_PING.updateValue(true)
            updateGlobalConfig {
                category = UpgradeGlobalConfig.CATEGORY
                name = UpgradeGlobalConfig.GRAYSCALE_UPGRADE.name
                value = "true"
            }

            env.afterSimulator(KVMConstant.KVM_CONNECT_PATH) { rsp, HttpEntity<String> e ->
                KVMAgentCommands.ConnectCmd cmd = JSONObjectUtil.toObject(e.body, KVMAgentCommands.ConnectCmd.class)
                if (cmd.hostUuid == kvm2.uuid) {
                    connectCount.incrementAndGet()
                }
                return rsp
            }

            env.afterSimulator(KVMConstant.KVM_PING_PATH) { KVMAgentCommands.PingResponse rsp, HttpEntity<String> e ->
                KVMAgentCommands.PingCmd cmd = JSONObjectUtil.toObject(e.body, KVMAgentCommands.PingCmd.class)
                if (cmd.hostUuid == kvm2.uuid) {
                    rsp.version = oldVersion
                    if (agentRestarted.get()) {
                        rsp.hostUuid = null
                    }
                }
                return rsp
            }

            // 1. Healthy un-upgraded host: version differs but hostUuid matches -> stay Connected and keep vmsync.
            retryInSecs {
                assert Q.New(AgentVersionVO.class)
                        .select(AgentVersionVO_.currentVersion)
                        .eq(AgentVersionVO_.uuid, kvm2.uuid)
                        .findValue() == oldVersion
                assert vmSyncCount.get() >= 1
                assert Q.New(HostVO.class).select(HostVO_.status).eq(HostVO_.uuid, kvm2.uuid).findValue() == HostStatus.Connected
            }
            assert disconnectedEvents.get() == 0
            assert connectCount.get() == 0

            // 2. Un-upgraded host restarted: hostUuid=null with persisted oldVersion ->
            //    must fire Disconnected once and must NOT auto-reconnect/upgrade.
            agentRestarted.set(true)
            waitHostDisconnected(kvm2.uuid)
            TimeUnit.SECONDS.sleep(3L)

            assert disconnectedEvents.get() == 1
            assert connectCount.get() == 0
            assert Q.New(HostVO.class).select(HostVO_.status).eq(HostVO_.uuid, kvm2.uuid).findValue() == HostStatus.Disconnected

            // 3. Manual reconnect succeeds and restores Connected state.
            env.cleanAfterSimulatorHandlers()
            reconnectHost {
                uuid = kvm2.uuid
            }
            waitHostConnected(kvm2.uuid)
        } finally {
            vmSyncCleanup()
            evtf.off(disconnectedCb)
            KVMGlobalConfig.VM_SYNC_ON_HOST_PING.updateValue(originVmSyncOnHostPing)
            updateGlobalConfig {
                category = UpgradeGlobalConfig.CATEGORY
                name = UpgradeGlobalConfig.GRAYSCALE_UPGRADE.name
                value = "false"
            }
            env.cleanAfterSimulatorHandlers()
            env.cleanSimulatorHandlers()
            if (Q.New(HostVO.class).select(HostVO_.status).eq(HostVO_.uuid, kvm2.uuid).findValue() != HostStatus.Connected) {
                reconnectHost {
                    uuid = kvm2.uuid
                }
            }
            waitHostConnected(kvm2.uuid)
        }
    }

    void testClearSkipPingDeadlineWhenHostReconnected() {
        canDoReconnectFunc = { HostReconnectTask.CanDoAnswer.Ready }
        HostInventory kvm1 = env.inventoryByName("kvm1")
        RESTFacade restf = bean(RESTFacade.class)
        EventFacade evtf = bean(EventFacade.class)

        int originSkipSeconds = KVMHostFactory.skipHostPingTimeWhenKvmagentBusy
        AtomicBoolean skipEventReceived = new AtomicBoolean(false)
        AtomicInteger pingCount = new AtomicInteger(0)

        EventCallback skipCb = new EventCallback() {
            @Override
            protected void run(Map tokens, Object data) {
                HostCanonicalEvents.HostPingSkipData d = (HostCanonicalEvents.HostPingSkipData) data
                if (d.hostUuid == kvm1.uuid) {
                    skipEventReceived.set(true)
                }
            }
        }
        evtf.on(HostCanonicalEvents.HOST_PING_SKIP, skipCb)

        def cleanup = notifyWhenReceivedMessage(PingHostMsg.class) { PingHostMsg msg ->
            if (msg.hostUuid == kvm1.uuid) {
                pingCount.incrementAndGet()
            }
        }

        try {
            KVMHostFactory.skipHostPingTimeWhenKvmagentBusy = 60

            UriComponentsBuilder ub = UriComponentsBuilder.fromHttpUrl(restf.getBaseUrl())
            ub.path(RESTConstant.COMMAND_CHANNEL_PATH)
            String url = ub.build().toUriString()

            KVMAgentCommands.HostKvmagentStatusCmd dumpCmd = new KVMAgentCommands.HostKvmagentStatusCmd()
            dumpCmd.hostUuid = kvm1.uuid
            dumpCmd.status = "busy"
            Map<String, String> header = map(e(RESTConstant.COMMAND_PATH, KVMConstant.HOST_KVMAGENT_STATUS_PATH))
            restf.syncJsonPost(url, JSONObjectUtil.toJsonString(dumpCmd), header, Void.class)

            retryInSecs {
                assert skipEventReceived.get()
            }

            pingCount.set(0)
            TimeUnit.SECONDS.sleep(2L)
            assert pingCount.get() == 0

            // Reconnecting host transitions status to Connected and must clear stale skip-ping deadline.
            reconnectHost {
                uuid = kvm1.uuid
            }
            waitHostConnected(kvm1.uuid)

            pingCount.set(0)
            retryInSecs(5) {
                assert pingCount.get() > 0
            }
        } finally {
            KVMHostFactory.skipHostPingTimeWhenKvmagentBusy = originSkipSeconds
            evtf.off(skipCb)
            cleanup()
            env.cleanAfterSimulatorHandlers()
            env.cleanSimulatorHandlers()
        }
    }

    void testPingConnectingHost() {
        HostInventory host = env.inventoryByName("kvm1")
        SQL.New(HostVO.class)
                .eq(HostVO_.uuid, host.uuid)
                .set(HostVO_.status, HostStatus.Connecting)
                .update()

        // ping when host status is Connecting
        CloudBus bus = bean(CloudBus.class)
        PingHostMsg msg = new PingHostMsg()
        msg.hostUuid = host.uuid
        bus.makeTargetServiceIdByResourceUuid(msg, HostConstant.SERVICE_ID, host.uuid)

        PingHostReply reply = (PingHostReply) bus.call(msg)
        assert !reply.isSuccess()
        assert !reply.isConnected()
        assert reply.getError().getCode() == SysErrors.OPERATION_ERROR.toString()
    }

    static class HostReconnectTaskForTest extends HostReconnectTask {
        @Override
        protected HostReconnectTask.CanDoAnswer canDoReconnect() {
            if (canDoReconnectFunc != null) {
                return (HostReconnectTask.CanDoAnswer) canDoReconnectFunc()
            }

            return  HostReconnectTask.CanDoAnswer.NoReconnect
        }

        HostReconnectTaskForTest(String uuid, NoErrorCompletion completion) {
            super(uuid, completion)
        }
    }

    @Override
    void test() {
        bus = bean(CloudBus.class)
        gcf = bean(GlobalConfigFacadeImpl.class)

        env.create {
            HostGlobalConfig.PING_HOST_INTERVAL.updateValue(1)
            HostGlobalConfig.MAXIMUM_PING_FAILURE.updateValue(1)
            HostGlobalConfig.SLEEP_TIME_AFTER_PING_FAILURE.updateValue(0)

            functionForMockTestObjectFactory[HostReconnectTask.class] = {
                if (it instanceof KVMReconnectHostTask) {
                    return new HostReconnectTaskForTest(it.uuid, FieldUtils.getFieldValue("completion", it))
                } else {
                    return it
                }
            }

            onCleanExecute {
                functionForMockTestObjectFactory.remove(HostReconnectTask.class)
            }

            testNoPingAfterHostDeleted()
            testPingAfterRescanHost()
            testNoPingWhenHostMaintainedAndPingAfterEnabled()
            testNoPingIfAutoReconnectIsFalse()
            testNoPingIfConnectFailTooManyTimes()
            testHostReconnectAfterPingFailure()
            testContinuePingIfHostNoReconnect()
            testNoPingIfHostNotReadyToReconnect()
            testManagementNodeReadyConnectAllHost()
            testGrayscaleUpgradePingNullHostUuidOnUpgradedHost()
            testGrayscaleUpgradePingNullHostUuidOnUnupgradedHost()
            testClearSkipPingDeadlineWhenHostReconnected()
            testPingConnectingHost()

            canDoReconnectFunc = null
        }
    }
}
