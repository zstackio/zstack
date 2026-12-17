package org.zstack.test.integration.networkservice.provider.virtualrouter.eip

import org.zstack.appliancevm.ApplianceVmGlobalConfig
import org.zstack.appliancevm.ApplianceVmStatus
import org.zstack.appliancevm.ApplianceVmVO
import org.zstack.core.cloudbus.CloudBus
import org.zstack.core.cloudbus.CloudBusCallBack
import org.zstack.core.db.DatabaseFacade
import org.springframework.http.HttpEntity
import org.zstack.header.message.MessageReply
import org.zstack.header.vm.VmInstanceConstant
import org.zstack.header.vm.VmInstanceState
import org.zstack.header.vm.VmNicVO
import org.zstack.sdk.ApplianceVmInventory
import org.zstack.core.db.Q
import org.zstack.network.service.virtualrouter.PingVirtualRouterVmMsg
import org.zstack.network.service.virtualrouter.VirtualRouterCommands
import org.zstack.network.service.virtualrouter.VirtualRouterConstant
import org.zstack.network.service.virtualrouter.VirtualRouterGlobalConfig
import org.zstack.network.service.virtualrouter.VirtualRouterVmVO
import org.zstack.network.service.virtualrouter.VirtualRouterVmVO_
import org.zstack.sdk.EipInventory
import org.zstack.sdk.ImageInventory
import org.zstack.sdk.L3NetworkInventory
import org.zstack.sdk.VmInstanceInventory
import org.zstack.sdk.VmNicInventory
import org.zstack.test.integration.networkservice.provider.NetworkServiceProviderTest
import org.zstack.test.integration.networkservice.provider.virtualrouter.VirtualRouterNetworkServiceEnv
import org.zstack.testlib.EipSpec
import org.zstack.testlib.EnvSpec
import org.zstack.testlib.L3NetworkSpec
import org.zstack.testlib.SubCase
import org.zstack.testlib.VmSpec
import org.zstack.utils.gson.JSONObjectUtil

import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference

/**
 * Created by Camile on 2017/3/24.
 */

class VirtualRouterOperationCase extends SubCase {
    EnvSpec env

    VmInstanceInventory vm
    L3NetworkInventory publicL3
    EipInventory eip

    @Override
    void test() {
        env.create {
            vm = (env.specByName("vm") as VmSpec).inventory
            eip = (env.specByName("eip") as EipSpec).inventory
            publicL3 = (env.specByName("pubL3") as L3NetworkSpec).inventory

            testVirtualRouterReconnect()
            testUpdateGlobalConfigAndPingVirtualRouter()
            testPingTimeoutDoesNotBlockReboot()
            testQueryVirtualRouterVm()
            testQueryVRImage()
        }
    }

    void testQueryVRImage() {
        ImageInventory vr = env.inventoryByName("vr")

        List<ImageInventory> images = queryImage {
            conditions = ["system=true"]
        }

        assert images.size() == 1
        assert images[0].uuid == vr.uuid
        assert images[0].system

        images = queryImage {
            conditions = ["system=false"]
        }

        assert !images.any { it.system }
    }

    @Override
    void clean() {
        env.delete()
    }

    @Override
    void setup() {
        useSpring(NetworkServiceProviderTest.springSpec)
    }

    @Override
    void environment() {
        env = VirtualRouterNetworkServiceEnv.oneVmOneHostVyosOnEipEnv()
    }

    void testQueryVirtualRouterVm() {
        ApplianceVmVO vo = Q.New(ApplianceVmVO.class).list()[0]
        assert vo

        VmNicVO nic = vo.getVmNics()[0]
        List lst = queryApplianceVm { conditions=["vmNics.l3NetworkUuid=${nic.l3NetworkUuid}"] }
        assert !lst.isEmpty()
    }

    void testVirtualRouterReconnect() {
        DatabaseFacade dbf = bean(DatabaseFacade.class)
        ApplianceVmVO vr = dbf.listAll(ApplianceVmVO.class).get(0)
        VmInstanceInventory vm = env.inventoryByName("vm")
        EipInventory eip = env.inventoryByName("eip")

        VmNicInventory nic1 = vm.getVmNics().get(0)
        attachEip {
            eipUuid = eip.uuid
            vmNicUuid = nic1.uuid
        }

        VirtualRouterCommands.CreateVipCmd vipCmd = null
        env.afterSimulator(VirtualRouterConstant.VR_CREATE_VIP) { rsp, HttpEntity<String> entity ->
            vipCmd = JSONObjectUtil.toObject(entity.body, VirtualRouterCommands.CreateVipCmd.class)
            assert vipCmd.vips.size() == 2
            assert vipCmd.vips.get(0).vipUuid == eip.vipUuid || vipCmd.vips.get(1).vipUuid
            return rsp
        }

        ApplianceVmInventory inv = reconnectVirtualRouter {
            vmInstanceUuid = vr.uuid
            sessionId = adminSession()
        }
    }


    void testUpdateGlobalConfigAndPingVirtualRouter() {
        assert (Q.New(VirtualRouterVmVO.class).select(VirtualRouterVmVO_.uuid).listValues().get(0)) != null
        updateGlobalConfig {
            name = "ping.interval"
            category = "virtualRouter"
            value = 1
            sessionId = adminSession()
        }

        VirtualRouterCommands.PingCmd cmd = null
        env.afterSimulator(VirtualRouterConstant.VR_PING) { rsp, HttpEntity<String> e ->
            cmd = JSONObjectUtil.toObject(e.body, VirtualRouterCommands.PingCmd.class)
            return rsp
        }

        env.simulator(VirtualRouterConstant.VR_PING) { HttpEntity<String> e, EnvSpec spec ->
            def rsp = new VirtualRouterCommands.PingRsp()
            rsp.success = true
            return rsp
        }
        VirtualRouterCommands.InitCommand icmd = null
        env.afterSimulator(VirtualRouterConstant.VR_INIT) { rsp, HttpEntity<String> e ->
            icmd = JSONObjectUtil.toObject(e.body, VirtualRouterCommands.InitCommand.class)
            return rsp
        }

        retryInSecs(10, 1) {
            assert cmd != null
        }

        retryInSecs(10, 1) {
            assert icmd != null
        }
    }

    void testPingTimeoutDoesNotBlockReboot() {
        String vrUuid = Q.New(VirtualRouterVmVO.class).select(VirtualRouterVmVO_.uuid).listValues().get(0)
        assert vrUuid != null

        assert VirtualRouterGlobalConfig.PING_TIMEOUT.value(Integer.class) == 15
        assert ApplianceVmGlobalConfig.CONNECT_TIMEOUT.value(Integer.class) == 300

        expect(AssertionError.class) {
            updateGlobalConfig {
                name = VirtualRouterGlobalConfig.PING_TIMEOUT.name
                category = VirtualRouterGlobalConfig.CATEGORY
                value = 0
                sessionId = adminSession()
            }
        }

        try {
            updateGlobalConfig {
                name = VirtualRouterGlobalConfig.PING_INTERVAL.name
                category = VirtualRouterGlobalConfig.CATEGORY
                value = 600
                sessionId = adminSession()
            }
            updateGlobalConfig {
                name = VirtualRouterGlobalConfig.PING_TIMEOUT.name
                category = VirtualRouterGlobalConfig.CATEGORY
                value = 1
                sessionId = adminSession()
            }

            retryInSecs(10, 1) {
                VirtualRouterVmVO vo = dbFindByUuid(vrUuid, VirtualRouterVmVO.class)
                assert vo.state == VmInstanceState.Running
                assert vo.status == ApplianceVmStatus.Connected
            }

            AtomicInteger pingAttempts = new AtomicInteger(0)
            CountDownLatch firstPingStarted = new CountDownLatch(1)
            CountDownLatch releaseHungPings = new CountDownLatch(1)
            CountDownLatch pingDone = new CountDownLatch(1)
            AtomicReference<MessageReply> pingReplyRef = new AtomicReference<>()

            env.simulator(VirtualRouterConstant.VR_PING) { HttpEntity<String> e, EnvSpec spec ->
                int attempt = pingAttempts.incrementAndGet()
                if (attempt == 1) {
                    firstPingStarted.countDown()
                }
                releaseHungPings.await(10, TimeUnit.SECONDS)
                def rsp = new VirtualRouterCommands.PingRsp()
                rsp.success = true
                rsp.uuid = vrUuid
                return rsp
            }

            CloudBus bus = bean(CloudBus.class)
            PingVirtualRouterVmMsg pmsg = new PingVirtualRouterVmMsg()
            pmsg.setVirtualRouterVmUuid(vrUuid)
            bus.makeTargetServiceIdByResourceUuid(pmsg, VmInstanceConstant.SERVICE_ID, vrUuid)
            bus.send(pmsg, new CloudBusCallBack(null) {
                @Override
                void run(MessageReply reply) {
                    pingReplyRef.set(reply)
                    pingDone.countDown()
                }
            })

            assert firstPingStarted.await(5, TimeUnit.SECONDS)

            long startMs = System.currentTimeMillis()
            rebootVmInstance {
                uuid = vrUuid
            }
            long elapsedMs = System.currentTimeMillis() - startMs
            releaseHungPings.countDown()

            assert pingDone.await(5, TimeUnit.SECONDS)
            assert pingReplyRef.get() != null
            assert !pingReplyRef.get().isSuccess()
            assert pingAttempts.get() == 3
            assert elapsedMs < 20000L

            VirtualRouterVmVO vo = dbFindByUuid(vrUuid, VirtualRouterVmVO.class)
            assert vo.state == VmInstanceState.Running
            assert vo.status == ApplianceVmStatus.Connected
        } finally {
            env.cleanSimulatorAndMessageHandlers()
            updateGlobalConfig {
                name = VirtualRouterGlobalConfig.PING_TIMEOUT.name
                category = VirtualRouterGlobalConfig.CATEGORY
                value = 15
                sessionId = adminSession()
            }
            updateGlobalConfig {
                name = VirtualRouterGlobalConfig.PING_INTERVAL.name
                category = VirtualRouterGlobalConfig.CATEGORY
                value = 15
                sessionId = adminSession()
            }
        }
    }
}
