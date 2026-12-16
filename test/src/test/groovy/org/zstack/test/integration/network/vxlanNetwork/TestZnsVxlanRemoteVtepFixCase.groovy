package org.zstack.test.integration.network.vxlanNetwork

import org.springframework.http.HttpEntity
import org.zstack.core.cloudbus.CloudBus
import org.zstack.core.db.Q
import org.zstack.header.Constants
import org.zstack.header.message.BeforeDeliveryMessageInterceptor
import org.zstack.header.message.Message
import org.zstack.kvm.KVMAgentCommands
import org.zstack.kvm.KVMConstant
import org.zstack.network.l2.vxlan.vtep.PopulateVtepPeersMsg
import org.zstack.network.l2.vxlan.vtep.RemoteVtepVO
import org.zstack.network.l2.vxlan.vtep.RemoteVtepVO_
import org.zstack.network.l2.vxlan.vtep.VtepVO
import org.zstack.network.l2.vxlan.vtep.VtepVO_
import org.zstack.network.l2.vxlan.vxlanNetworkPool.VxlanKvmAgentCommands
import org.zstack.network.l2.vxlan.vxlanNetworkPool.VxlanNetworkPoolConstant
import org.zstack.sdk.*
import org.zstack.test.integration.network.NetworkTest
import org.zstack.testlib.EnvSpec
import org.zstack.testlib.SubCase
import org.zstack.utils.data.SizeUnit
import org.zstack.utils.gson.JSONObjectUtil

import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference

/**
 * Business scenarios covered (ZCF-7322 / CP-01: T-C701, T-C702):
 * 1. [T-C701] Single-host VxlanNetworkPool ReconnectHost still populates RemoteVtepVO FDB via populatefdbs.
 * 2. [T-C701] ChangeL2NetworkVlanId (updateVni) and realize include RemoteVtepVO peers (deduplicated with VtepVO peers, excluding self VTEP IP).
 * 3. [T-C702] DeleteVxlanPoolRemoteVtep preserves RemoteVtepVO in DB when KVM deletefdbs fails (retryable).
 * 4. [T-C702] DeleteVxlanPoolRemoteVtep strictly waits for async KVM deletefdbs completion before removing RemoteVtepVO from DB and completing API event.
 * 5. [T-C702] DeleteVxlanPoolRemoteVtep and ReconnectHost PopulateVtepPeersMsg are serialized per pool so populate cannot write back a peer being deleted.
 */
class TestZnsVxlanRemoteVtepFixCase extends SubCase {
    private static final String HOST1_VTEP_IP = "192.168.100.10"
    private static final String HOST2_VTEP_IP = "192.168.200.10"
    private static final String REMOTE_VTEP_VIP = "172.20.20.250"
    private static final int INITIAL_VNI = 100
    private static final int UPDATED_VNI_SINGLE_HOST = 150
    private static final int UPDATED_VNI_MULTI_HOST = 151
    private static final int REALIZE_CHECK_VNI = 152

    EnvSpec env
    ZoneInventory zone
    ClusterInventory cluster1
    ClusterInventory cluster2
    KVMHostInventory host1
    KVMHostInventory host2
    L2VxlanNetworkPoolInventory pool
    L2VxlanNetworkInventory vxlan1

    final List<Map<String, Object>> populateFdbsRecords = new CopyOnWriteArrayList<>()
    final List<Map<String, Object>> createBridgeRecords = new CopyOnWriteArrayList<>()
    final Map<String, KVMAgentCommands.UpdateL2NetworkCmd> updateBridgeCmdByHost = new ConcurrentHashMap<>()

    @Override
    void setup() {
        useSpring(NetworkTest.springSpec)
    }

    @Override
    void environment() {
        env = env {
            zone {
                name = "zone"
                description = "zns-vxlan-remote-vtep-fix-test"

                cluster {
                    name = "cluster1"
                    hypervisorType = "KVM"

                    kvm {
                        name = "kvm1"
                        managementIp = "127.0.0.1"
                        username = "root"
                        password = "password"
                        totalCpu = 8
                        totalMem = SizeUnit.GIGABYTE.toByte(16)
                    }
                }

                cluster {
                    name = "cluster2"
                    hypervisorType = "KVM"

                    kvm {
                        name = "kvm2"
                        managementIp = "127.0.0.2"
                        username = "root"
                        password = "password"
                        totalCpu = 8
                        totalMem = SizeUnit.GIGABYTE.toByte(16)
                    }
                }
            }
        }
    }

    @Override
    void test() {
        env.create {
            setupSingleHostPoolWithRemoteVtep()
            testSingleHostReconnectPopulatesRemoteVtepFdb()
            testUpdateVniAndRealizeIncludeRemoteVtepPeers()
            testDeleteRemoteVtepFailurePreservesDb()
            testDeleteRemoteVtepWaitsForAsyncDeleteFdbs()
            testDeleteRemoteVtepSerializesWithReconnectPopulate()
        }
    }

    @Override
    void clean() {
        env.delete()
    }

    void setupSingleHostPoolWithRemoteVtep() {
        zone = env.inventoryByName("zone") as ZoneInventory
        cluster1 = env.inventoryByName("cluster1") as ClusterInventory
        cluster2 = env.inventoryByName("cluster2") as ClusterInventory
        host1 = env.inventoryByName("kvm1") as KVMHostInventory
        host2 = env.inventoryByName("kvm2") as KVMHostInventory

        env.simulator(VxlanNetworkPoolConstant.VXLAN_KVM_CHECK_L2VXLAN_NETWORK_PATH) { HttpEntity<String> entity, EnvSpec spec ->
            def hostUuid = entity.getHeaders().getFirst(Constants.AGENT_HTTP_HEADER_RESOURCE_UUID)
            def resp = new VxlanKvmAgentCommands.CheckVxlanCidrResponse()
            resp.vtepIp = (hostUuid == host1.uuid) ? HOST1_VTEP_IP : HOST2_VTEP_IP
            resp.physicalInterfaceName = "eth0"
            resp.success = true
            return resp
        }

        env.simulator(VxlanNetworkPoolConstant.VXLAN_KVM_REALIZE_L2VXLAN_NETWORK_PATH) { HttpEntity<String> entity, EnvSpec spec ->
            def hostUuid = entity.getHeaders().getFirst(Constants.AGENT_HTTP_HEADER_RESOURCE_UUID)
            def cmd = JSONObjectUtil.toObject(entity.body, VxlanKvmAgentCommands.CreateVxlanBridgeCmd.class)
            createBridgeRecords.add([hostUuid: hostUuid, cmd: cmd])
            return new VxlanKvmAgentCommands.CreateVxlanBridgeResponse()
        }

        env.simulator(VxlanNetworkPoolConstant.VXLAN_KVM_REALIZE_L2VXLAN_NETWORKS_PATH) { HttpEntity<String> entity, EnvSpec spec ->
            return new VxlanKvmAgentCommands.CreateVxlanBridgesResponse()
        }

        env.simulator(VxlanNetworkPoolConstant.VXLAN_KVM_POPULATE_FDB_L2VXLAN_NETWORK_PATH) { HttpEntity<String> entity, EnvSpec spec ->
            return new VxlanKvmAgentCommands.PopulateVxlanFdbResponse()
        }

        env.simulator(VxlanNetworkPoolConstant.VXLAN_KVM_POPULATE_FDB_L2VXLAN_NETWORKS_PATH) { HttpEntity<String> entity, EnvSpec spec ->
            def hostUuid = entity.getHeaders().getFirst(Constants.AGENT_HTTP_HEADER_RESOURCE_UUID)
            def cmd = JSONObjectUtil.toObject(entity.body, VxlanKvmAgentCommands.PopulateVxlanNetworksFdbCmd.class)
            populateFdbsRecords.add([hostUuid: hostUuid, cmd: cmd])
            return new VxlanKvmAgentCommands.PopulateVxlanNetworksFdbResponse()
        }

        env.simulator(KVMConstant.KVM_UPDATE_L2VXLAN_NETWORK_PATH) { HttpEntity<String> entity, EnvSpec spec ->
            def hostUuid = entity.getHeaders().getFirst(Constants.AGENT_HTTP_HEADER_RESOURCE_UUID)
            def cmd = JSONObjectUtil.toObject(entity.body, KVMAgentCommands.UpdateL2NetworkCmd.class)
            updateBridgeCmdByHost.put(hostUuid, cmd)
            return new KVMAgentCommands.UpdateL2NetworkResponse()
        }

        pool = createL2VxlanNetworkPool {
            name = "zns-interop-vxlan-pool"
            zoneUuid = zone.uuid
        } as L2VxlanNetworkPoolInventory

        createVniRange {
            name = "zns-interop-vni-range"
            l2NetworkUuid = pool.uuid
            startVni = 100
            endVni = 200
        }

        attachL2NetworkToCluster {
            l2NetworkUuid = pool.uuid
            clusterUuid = cluster1.uuid
            systemTags = ["l2NetworkUuid::${pool.uuid}::clusterUuid::${cluster1.uuid}::cidr::{192.168.100.0/24}".toString()]
        }

        assert Q.New(VtepVO.class).eq(VtepVO_.poolUuid, pool.uuid).count() == 1L

        vxlan1 = createL2VxlanNetwork {
            poolUuid = pool.uuid
            name = "vxlan-net-1"
            zoneUuid = zone.uuid
            vni = INITIAL_VNI
        } as L2VxlanNetworkInventory

        populateFdbsRecords.clear()
        createVxlanPoolRemoteVtep {
            l2NetworkUuid = pool.uuid
            clusterUuid = cluster1.uuid
            remoteVtepIp = REMOTE_VTEP_VIP
        }

        assert Q.New(RemoteVtepVO.class)
                .eq(RemoteVtepVO_.poolUuid, pool.uuid)
                .eq(RemoteVtepVO_.clusterUuid, cluster1.uuid)
                .eq(RemoteVtepVO_.vtepIp, REMOTE_VTEP_VIP)
                .isExists()
        assert populateFdbsRecords.size() == 1
        assert populateFdbsRecords[0].hostUuid == host1.uuid
        assert (populateFdbsRecords[0].cmd as VxlanKvmAgentCommands.PopulateVxlanNetworksFdbCmd).peers == [REMOTE_VTEP_VIP]
    }

    void testSingleHostReconnectPopulatesRemoteVtepFdb() {
        populateFdbsRecords.clear()

        reconnectHost {
            uuid = host1.uuid
        }

        assert Q.New(VtepVO.class).eq(VtepVO_.poolUuid, pool.uuid).count() == 1L
        assert populateFdbsRecords.size() == 1
        assert populateFdbsRecords[0].hostUuid == host1.uuid
        def fdbCmd = populateFdbsRecords[0].cmd as VxlanKvmAgentCommands.PopulateVxlanNetworksFdbCmd
        assert fdbCmd.networkUuids == [vxlan1.uuid]
        assert fdbCmd.peers == [REMOTE_VTEP_VIP]
    }

    void testUpdateVniAndRealizeIncludeRemoteVtepPeers() {
        updateBridgeCmdByHost.clear()

        def updatedSingle = changeL2NetworkVlanId {
            uuid = vxlan1.uuid
            vlan = UPDATED_VNI_SINGLE_HOST
        } as L2NetworkInventory
        assert updatedSingle.virtualNetworkId == UPDATED_VNI_SINGLE_HOST

        def singleHostUpdateCmd = updateBridgeCmdByHost.get(host1.uuid)
        assert singleHostUpdateCmd != null
        assert singleHostUpdateCmd.oldVlan == String.valueOf(INITIAL_VNI)
        assert singleHostUpdateCmd.newVlan == String.valueOf(UPDATED_VNI_SINGLE_HOST)
        assert singleHostUpdateCmd.peers == [REMOTE_VTEP_VIP]

        // Attach second cluster with host2 so the pool has both local VtepVO peer and RemoteVtepVO peer
        attachL2NetworkToCluster {
            l2NetworkUuid = pool.uuid
            clusterUuid = cluster2.uuid
            systemTags = ["l2NetworkUuid::${pool.uuid}::clusterUuid::${cluster2.uuid}::cidr::{192.168.200.0/24}".toString()]
        }
        createVxlanPoolRemoteVtep {
            l2NetworkUuid = pool.uuid
            clusterUuid = cluster2.uuid
            remoteVtepIp = REMOTE_VTEP_VIP
        }

        updateBridgeCmdByHost.clear()
        def updatedMulti = changeL2NetworkVlanId {
            uuid = vxlan1.uuid
            vlan = UPDATED_VNI_MULTI_HOST
        } as L2NetworkInventory
        assert updatedMulti.virtualNetworkId == UPDATED_VNI_MULTI_HOST

        def host1Cmd = updateBridgeCmdByHost.get(host1.uuid)
        def host2Cmd = updateBridgeCmdByHost.get(host2.uuid)
        assert host1Cmd != null
        assert host2Cmd != null
        assert host1Cmd.peers.size() == 2
        assert host1Cmd.peers as Set == [HOST2_VTEP_IP, REMOTE_VTEP_VIP] as Set
        assert !host1Cmd.peers.contains(HOST1_VTEP_IP)
        assert host2Cmd.peers.size() == 2
        assert host2Cmd.peers as Set == [HOST1_VTEP_IP, REMOTE_VTEP_VIP] as Set
        assert !host2Cmd.peers.contains(HOST2_VTEP_IP)

        createBridgeRecords.clear()
        def vxlan2 = createL2VxlanNetwork {
            poolUuid = pool.uuid
            name = "vxlan-net-2"
            zoneUuid = zone.uuid
            vni = REALIZE_CHECK_VNI
        } as L2VxlanNetworkInventory

        assert createBridgeRecords.size() == 2
        def host1Realize = createBridgeRecords.find { it.hostUuid == host1.uuid }?.cmd as VxlanKvmAgentCommands.CreateVxlanBridgeCmd
        assert host1Realize != null
        assert host1Realize.peers.size() == 2
        assert host1Realize.peers as Set == [HOST2_VTEP_IP, REMOTE_VTEP_VIP] as Set
        assert !host1Realize.peers.contains(HOST1_VTEP_IP)

        deleteL2Network {
            uuid = vxlan2.uuid
        }
    }

    void testDeleteRemoteVtepFailurePreservesDb() {
        env.simulator(VxlanNetworkPoolConstant.VXLAN_KVM_DELETE_FDB_L2VXLAN_NETWORKS_PATH) { HttpEntity<String> entity, EnvSpec spec ->
            def rsp = new VxlanKvmAgentCommands.DeleteVxlanNetworksFdbResponse()
            rsp.success = false
            rsp.error = "simulated kvmagent deletefdbs failure"
            return rsp
        }

        expect(AssertionError.class) {
            deleteVxlanPoolRemoteVtep {
                l2NetworkUuid = pool.uuid
                clusterUuid = cluster1.uuid
                remoteVtepIp = REMOTE_VTEP_VIP
            }
        }

        assert Q.New(RemoteVtepVO.class)
                .eq(RemoteVtepVO_.poolUuid, pool.uuid)
                .eq(RemoteVtepVO_.clusterUuid, cluster1.uuid)
                .eq(RemoteVtepVO_.vtepIp, REMOTE_VTEP_VIP)
                .isExists()
    }

    void testDeleteRemoteVtepWaitsForAsyncDeleteFdbs() {
        CountDownLatch deleteFdbEntered = new CountDownLatch(1)
        CountDownLatch releaseDeleteFdb = new CountDownLatch(1)
        CountDownLatch apiCompleted = new CountDownLatch(1)
        AtomicBoolean dbExistsDuringDeleteFdb = new AtomicBoolean(false)
        AtomicBoolean dbExistsAtApiComplete = new AtomicBoolean(true)
        AtomicInteger orderSeq = new AtomicInteger(0)
        AtomicInteger deleteFdbDoneOrder = new AtomicInteger(0)
        AtomicInteger apiCompleteOrder = new AtomicInteger(0)
        AtomicReference<DeleteVxlanPoolRemoteVtepAction.Result> actionResultRef = new AtomicReference<>()
        List<VxlanKvmAgentCommands.DeleteVxlanNetworksFdbCmd> deleteFdbCmds = new CopyOnWriteArrayList<>()

        env.simulator(VxlanNetworkPoolConstant.VXLAN_KVM_DELETE_FDB_L2VXLAN_NETWORKS_PATH) { HttpEntity<String> entity, EnvSpec spec ->
            def cmd = JSONObjectUtil.toObject(entity.body, VxlanKvmAgentCommands.DeleteVxlanNetworksFdbCmd.class)
            deleteFdbCmds.add(cmd)
            dbExistsDuringDeleteFdb.set(
                    Q.New(RemoteVtepVO.class)
                            .eq(RemoteVtepVO_.poolUuid, pool.uuid)
                            .eq(RemoteVtepVO_.clusterUuid, cluster1.uuid)
                            .eq(RemoteVtepVO_.vtepIp, REMOTE_VTEP_VIP)
                            .isExists()
            )
            deleteFdbEntered.countDown()
            assert releaseDeleteFdb.await(10, TimeUnit.SECONDS)
            deleteFdbDoneOrder.set(orderSeq.incrementAndGet())
            return new VxlanKvmAgentCommands.DeleteVxlanNetworksFdbResponse()
        }

        DeleteVxlanPoolRemoteVtepAction action = new DeleteVxlanPoolRemoteVtepAction()
        action.l2NetworkUuid = pool.uuid
        action.clusterUuid = cluster1.uuid
        action.remoteVtepIp = REMOTE_VTEP_VIP
        action.sessionId = adminSession()
        action.pollingInterval = 50L

        try {
            action.call(new Completion<DeleteVxlanPoolRemoteVtepAction.Result>() {
                @Override
                void complete(DeleteVxlanPoolRemoteVtepAction.Result ret) {
                    apiCompleteOrder.set(orderSeq.incrementAndGet())
                    dbExistsAtApiComplete.set(
                            Q.New(RemoteVtepVO.class)
                                    .eq(RemoteVtepVO_.poolUuid, pool.uuid)
                                    .eq(RemoteVtepVO_.clusterUuid, cluster1.uuid)
                                    .eq(RemoteVtepVO_.vtepIp, REMOTE_VTEP_VIP)
                                    .isExists()
                    )
                    actionResultRef.set(ret)
                    apiCompleted.countDown()
                }
            })

            assert deleteFdbEntered.await(10, TimeUnit.SECONDS)
            boolean completedBeforeDeleteFdbRelease = (apiCompleted.getCount() == 0L)
            assert dbExistsDuringDeleteFdb.get()
            assert !completedBeforeDeleteFdbRelease
        } finally {
            releaseDeleteFdb.countDown()
        }

        assert apiCompleted.await(10, TimeUnit.SECONDS)
        assert actionResultRef.get() != null
        assert actionResultRef.get().error == null
        assert deleteFdbCmds.size() == 1
        assert deleteFdbCmds[0].peers == [REMOTE_VTEP_VIP]
        assert deleteFdbCmds[0].networkUuids == [vxlan1.uuid]
        assert deleteFdbDoneOrder.get() > 0
        assert deleteFdbDoneOrder.get() < apiCompleteOrder.get()
        assert !dbExistsAtApiComplete.get()
        assert !Q.New(RemoteVtepVO.class)
                .eq(RemoteVtepVO_.poolUuid, pool.uuid)
                .eq(RemoteVtepVO_.clusterUuid, cluster1.uuid)
                .eq(RemoteVtepVO_.vtepIp, REMOTE_VTEP_VIP)
                .isExists()
        assert Q.New(RemoteVtepVO.class)
                .eq(RemoteVtepVO_.poolUuid, pool.uuid)
                .eq(RemoteVtepVO_.clusterUuid, cluster2.uuid)
                .eq(RemoteVtepVO_.vtepIp, REMOTE_VTEP_VIP)
                .isExists()
    }

    void testDeleteRemoteVtepSerializesWithReconnectPopulate() {
        CountDownLatch deleteFdbEntered = new CountDownLatch(1)
        CountDownLatch releaseDeleteFdb = new CountDownLatch(1)
        CountDownLatch populateMsgDelivered = new CountDownLatch(1)
        CountDownLatch populateFdbEntered = new CountDownLatch(1)
        CountDownLatch deleteCompleted = new CountDownLatch(1)
        CountDownLatch reconnectCompleted = new CountDownLatch(1)
        AtomicInteger orderSeq = new AtomicInteger(0)
        AtomicInteger deleteFdbDoneOrder = new AtomicInteger(0)
        AtomicInteger populateFdbStartOrder = new AtomicInteger(0)
        AtomicReference<DeleteVxlanPoolRemoteVtepAction.Result> deleteResultRef = new AtomicReference<>()
        AtomicReference<ReconnectHostAction.Result> reconnectResultRef = new AtomicReference<>()

        populateFdbsRecords.clear()

        CloudBus bus = bean(CloudBus.class)
        AtomicBoolean interceptorActive = new AtomicBoolean(true)
        BeforeDeliveryMessageInterceptor populateInterceptor = new BeforeDeliveryMessageInterceptor() {
            @Override
            int orderOfBeforeDeliveryMessageInterceptor() {
                return 0
            }

            @Override
            void beforeDeliveryMessage(Message msg) {
                if (interceptorActive.get() && msg instanceof PopulateVtepPeersMsg && ((PopulateVtepPeersMsg) msg).poolUuid == pool.uuid) {
                    populateMsgDelivered.countDown()
                }
            }
        }
        bus.installBeforeDeliveryMessageInterceptor(populateInterceptor, PopulateVtepPeersMsg.class)

        env.simulator(VxlanNetworkPoolConstant.VXLAN_KVM_DELETE_FDB_L2VXLAN_NETWORKS_PATH) { HttpEntity<String> entity, EnvSpec spec ->
            deleteFdbEntered.countDown()
            assert releaseDeleteFdb.await(10, TimeUnit.SECONDS)
            deleteFdbDoneOrder.set(orderSeq.incrementAndGet())
            return new VxlanKvmAgentCommands.DeleteVxlanNetworksFdbResponse()
        }

        env.simulator(VxlanNetworkPoolConstant.VXLAN_KVM_POPULATE_FDB_L2VXLAN_NETWORKS_PATH) { HttpEntity<String> entity, EnvSpec spec ->
            def hostUuid = entity.getHeaders().getFirst(Constants.AGENT_HTTP_HEADER_RESOURCE_UUID)
            def cmd = JSONObjectUtil.toObject(entity.body, VxlanKvmAgentCommands.PopulateVxlanNetworksFdbCmd.class)
            populateFdbStartOrder.compareAndSet(0, orderSeq.incrementAndGet())
            populateFdbEntered.countDown()
            populateFdbsRecords.add([hostUuid: hostUuid, cmd: cmd])
            return new VxlanKvmAgentCommands.PopulateVxlanNetworksFdbResponse()
        }

        DeleteVxlanPoolRemoteVtepAction deleteAction = new DeleteVxlanPoolRemoteVtepAction()
        deleteAction.l2NetworkUuid = pool.uuid
        deleteAction.clusterUuid = cluster2.uuid
        deleteAction.remoteVtepIp = REMOTE_VTEP_VIP
        deleteAction.sessionId = adminSession()
        deleteAction.pollingInterval = 50L

        ReconnectHostAction reconnectAction = new ReconnectHostAction()
        reconnectAction.uuid = host2.uuid
        reconnectAction.sessionId = adminSession()
        reconnectAction.pollingInterval = 50L

        try {
            deleteAction.call(new Completion<DeleteVxlanPoolRemoteVtepAction.Result>() {
                @Override
                void complete(DeleteVxlanPoolRemoteVtepAction.Result ret) {
                    deleteResultRef.set(ret)
                    deleteCompleted.countDown()
                }
            })

            assert deleteFdbEntered.await(10, TimeUnit.SECONDS)

            reconnectAction.call(new Completion<ReconnectHostAction.Result>() {
                @Override
                void complete(ReconnectHostAction.Result ret) {
                    reconnectResultRef.set(ret)
                    reconnectCompleted.countDown()
                }
            })

            assert populateMsgDelivered.await(10, TimeUnit.SECONDS)
            assert !populateFdbEntered.await(300, TimeUnit.MILLISECONDS)
        } finally {
            interceptorActive.set(false)
            releaseDeleteFdb.countDown()
        }

        assert deleteCompleted.await(10, TimeUnit.SECONDS)
        assert reconnectCompleted.await(10, TimeUnit.SECONDS)
        assert deleteResultRef.get() != null
        assert deleteResultRef.get().error == null
        assert reconnectResultRef.get() != null
        assert reconnectResultRef.get().error == null
        assert deleteFdbDoneOrder.get() > 0
        assert populateFdbStartOrder.get() > deleteFdbDoneOrder.get()

        def host2Populate = populateFdbsRecords.findAll { it.hostUuid == host2.uuid }
        assert !host2Populate.isEmpty()
        host2Populate.each { rec ->
            def cmd = rec.cmd as VxlanKvmAgentCommands.PopulateVxlanNetworksFdbCmd
            assert cmd.peers == [HOST1_VTEP_IP]
            assert !cmd.peers.contains(REMOTE_VTEP_VIP)
        }
        assert !Q.New(RemoteVtepVO.class)
                .eq(RemoteVtepVO_.poolUuid, pool.uuid)
                .eq(RemoteVtepVO_.clusterUuid, cluster2.uuid)
                .eq(RemoteVtepVO_.vtepIp, REMOTE_VTEP_VIP)
                .isExists()
    }
}
