package org.zstack.test.integration.storage.primary.addon.zbs

import groovy.json.JsonOutput
import org.springframework.http.HttpEntity
import org.zstack.core.Platform
import org.zstack.core.cloudbus.CloudBus
import org.zstack.core.cloudbus.EventCallback
import org.zstack.core.cloudbus.EventFacade
import org.zstack.core.db.DatabaseFacade
import org.zstack.core.db.Q
import org.zstack.header.image.ImageVO
import org.zstack.header.image.ImageVO_
import org.zstack.header.storage.backup.UploadImageToRemoteTargetMsg
import org.zstack.header.storage.backup.UploadImageToRemoteTargetReply
import org.zstack.header.storage.primary.ImageCacheVO
import org.zstack.header.storage.primary.ImageCacheVO_
import org.zstack.header.storage.primary.ReInitRootVolumeFromTemplateOnPrimaryStorageMsg
import org.zstack.header.volume.VolumeVO
import org.zstack.storage.primary.ImageCacheUtil
import org.zstack.header.errorcode.ErrorCode
import org.zstack.header.errorcode.OperationFailureException
import org.zstack.header.core.ReturnValueCompletion
import org.zstack.header.storage.addon.primary.PingResult
import org.zstack.header.message.MessageReply
import org.zstack.header.host.HostStatus
import org.zstack.header.host.HostVO
import org.zstack.header.storage.addon.primary.ExternalPrimaryStorageHostProtocolRefVO
import org.zstack.header.storage.addon.primary.ExternalPrimaryStorageHostProtocolRefVO_
import org.zstack.header.storage.primary.GetVolumeBackingChainFromPrimaryStorageMsg
import org.zstack.header.storage.primary.GetVolumeBackingChainFromPrimaryStorageReply
import org.zstack.header.storage.primary.PrimaryStorageConstant
import org.zstack.header.volume.BatchSyncVolumeSizeOnPrimaryStorageMsg
import org.zstack.header.volume.BatchSyncVolumeSizeOnPrimaryStorageReply
import org.zstack.header.storage.addon.primary.ExternalPrimaryStorageVO
import org.zstack.header.storage.addon.primary.ExternalPrimaryStorageSpaceVO
import org.zstack.header.storage.addon.primary.AllocateSpaceSpec
import org.zstack.header.storage.addon.StorageCapacity
import org.zstack.header.storage.addon.primary.ExternalPrimaryStorageVO_
import org.zstack.header.storage.addon.primary.ExternalPrimaryStorageSpaceVO_
import org.zstack.header.storage.addon.primary.PrimaryStorageOutputProtocolRefVO
import org.zstack.header.storage.primary.PrimaryStorageCapacityVO
import org.zstack.header.storage.primary.PrimaryStorageCapacityVO_
import org.zstack.header.storage.primary.PrimaryStorageClusterRefVO
import org.zstack.header.storage.primary.PrimaryStorageClusterRefVO_
import org.zstack.header.storage.primary.PrimaryStorageHostRefVO
import org.zstack.header.storage.primary.PrimaryStorageHostRefVO_
import org.zstack.header.storage.primary.PrimaryStorageStatus
import org.zstack.header.storage.primary.PrimaryStorageVO
import org.zstack.header.storage.primary.PrimaryStorageAO_
import org.zstack.header.storage.primary.PrimaryStorageEO
import org.zstack.storage.zbs.LogicalPoolInfo
import org.zstack.storage.zbs.MdsStatus
import org.zstack.storage.zbs.MdsInfo
import org.zstack.storage.zbs.MdsUri
import org.zstack.sdk.*
import org.zstack.storage.addon.primary.ExternalPrimaryStorageSystemTags
import org.zstack.storage.addon.primary.ExternalPrimaryStorageCanonicalEvent
import org.zstack.storage.addon.primary.ExternalPrimaryStorageFactory
import org.zstack.storage.primary.PrimaryStorageGlobalConfig
import org.zstack.storage.primary.local.LocalStorageKvmBackend
import org.zstack.storage.primary.local.LocalStorageHostRefVO
import org.zstack.storage.primary.local.LocalStorageHostRefVO_
import org.zstack.header.storage.primary.PrimaryStorageHostStatus
import org.zstack.storage.volume.VolumeGlobalConfig
import org.zstack.storage.zbs.AddonInfo
import org.zstack.storage.zbs.Config
import org.zstack.storage.zbs.ZbsAgentUrl
import org.zstack.storage.zbs.ZbsConstants
import org.zstack.storage.zbs.ZbsGlobalProperty
import org.zstack.storage.zbs.ZbsHelper
import org.zstack.storage.zbs.ZbsPrimaryStorageMdsBase
import org.zstack.storage.zbs.ZbsStorageController
import org.zstack.storage.zbs.ZbsKvmAgentCommands.CheckHostStorageConnectionCmd
import org.zstack.test.integration.storage.StorageTest
import org.zstack.testlib.EnvSpec
import org.zstack.test.integration.physicalserver.PhysicalServerTest
import org.zstack.testlib.HttpError
import org.zstack.testlib.SubCase
import org.zstack.utils.data.SizeUnit
import org.zstack.utils.gson.JSONObjectUtil

import java.util.concurrent.CyclicBarrier
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/**
 * @author Xingwei Yu
 * @date 2024/4/19 10:09
 */
class ZbsPrimaryStorageCase extends SubCase {
    EnvSpec env
    ZoneInventory zone
    ClusterInventory cluster
    PrimaryStorageInventory ps
    DiskOfferingInventory diskOffering
    VolumeInventory vol, vol2
    KVMHostInventory kvm
    EventFacade evtf
    DatabaseFacade dbf

    @Override
    void clean() {
        PhysicalServerTest.cleanupPhysicalServerRecords()
        env.delete()
    }

    @Override
    void setup() {
        useSpring(StorageTest.springSpec)
    }

    @Override
    void environment() {
        env = makeEnv {
            instanceOffering {
                name = "instanceOffering"
                memory = SizeUnit.GIGABYTE.toByte(8)
                cpu = 4
            }

            diskOffering {
                name = "diskOffering"
                diskSize = SizeUnit.GIGABYTE.toByte(2)
            }

            sftpBackupStorage {
                name = "sftp"
                url = "/sftp"
                username = "root"
                password = "password"
                hostname = "127.0.0.2"

                image {
                    name = "image"
                    url = "http://zstack.org/download/test.qcow2"
                    size = SizeUnit.GIGABYTE.toByte(1)
                    virtio = true
                }

                image {
                    name = "iso"
                    url = "http://zstack.org/download/test.iso"
                    size = SizeUnit.GIGABYTE.toByte(1)
                    format = "iso"
                    virtio = true
                }
            }

            zone {
                name = "zone"
                description = "test"

                cluster {
                    name = "cluster"
                    hypervisorType = "KVM"

                    kvm {
                        name = "kvm-1"
                        managementIp = "127.0.0.1"
                        username = "root"
                        password = "password"
                    }

                    kvm {
                        name = "kvm-2"
                        managementIp = "127.0.0.2"
                        username = "root"
                        password = "password"
                    }

                    kvm {
                        name = "kvm-3"
                        managementIp = "127.0.0.3"
                        username = "root"
                        password = "password"
                    }

                    attachL2Network("l2")
                }

                l2NoVlanNetwork {
                    name = "l2"
                    physicalInterface = "eth0"

                    l3Network {
                        name = "l3"

                        ip {
                            startIp = "192.168.100.10"
                            endIp = "192.168.100.100"
                            netmask = "255.255.255.0"
                            gateway = "192.168.100.1"
                        }
                    }
                }

                externalPrimaryStorage {
                    name = "zbs-1"
                    identity = "zbs"
                    defaultOutputProtocol = "CBD"
                    config = "{\"mdsUrls\":[\"root:password@127.0.1.1\",\"root:password@127.0.1.2\",\"root:password@127.0.1.3\"],\"logicalPoolName\":\"lpool1\"}"
                    url = "zbs"
                }

                attachBackupStorage("sftp")
            }
        }
    }

    @Override
    void test() {
        env.create {
            zone = env.inventoryByName("zone") as ZoneInventory
            cluster = env.inventoryByName("cluster") as ClusterInventory
            ps = env.inventoryByName("zbs-1") as PrimaryStorageInventory
            diskOffering = env.inventoryByName("diskOffering") as DiskOfferingInventory
            kvm = env.inventoryByName("kvm-1") as KVMHostInventory
            evtf = bean(EventFacade.class)
            dbf = bean(DatabaseFacade.class)
            testDuplicateMdsAddressesAcrossPrimaryStorages()
            testMdsCredentialsOnlyPersistInConfig()
            testMdsReconnectUsesConfigCredentials()
            testSyncPrimaryStorageCapacityConcurrently()
            testDefaultConfig()
            testUpdateExternalPrimaryStorage()
            testPrepareHostsWhenAttachPrimaryStorageToCluster()
            testAttachPrimaryStorageFailsWhenPreparingUsableHostFails()
            testAttachPrimaryStorageFailsWhenActivatingHeartbeatVolumeFails()
            testMdsConnectFailed()
            testLifecycle()
            testHostReconnectWithFailedStorage()
            testAllocationUsesCollectedCapacity()
            testAllocationPreservesPendingConnectionState()
            testDataVolumeLifecycle()
            testMdsPing()
            testCheckHostStorageConnection()
            testNegativeScenario()
            testDeleteVolumeTriesNextMdsAfterSyncFailure()
            testAddExternalPrimaryStorageWithMalformedJsonRejectedByInterceptor()
            testDataVolumeNegativeScenario()
            testDecodeMdsUriWithSpecialPassword()
            testZbsMdsUriAndAgentUrlSupportIpv6()
            testMdsReconnectAfterMaximumPingFailures()
            testGetBackingChainNormalizesCbdParentUri()
            testBatchStatsNormalizesCbdInstallPath()
            testMdsPhysicalServerSerialPersistsAcrossReconnect()
            testReimageCacheMatchesAllocatedSpace()
        }
    }

    void testReimageCacheMatchesAllocatedSpace() {
        env.cleanAfterSimulatorHandlers()
        env.cleanSimulatorHandlers()
        if (!Q.New(PrimaryStorageClusterRefVO.class).eq(PrimaryStorageClusterRefVO_.primaryStorageUuid, ps.uuid)
                .eq(PrimaryStorageClusterRefVO_.clusterUuid, cluster.uuid).isExists()) {
            attachPrimaryStorageToCluster {
                primaryStorageUuid = ps.uuid
                clusterUuid = cluster.uuid
            }
        }
        CloudBus bus = bean(CloudBus.class)
        int uploads = 0
        env.message(UploadImageToRemoteTargetMsg.class) { UploadImageToRemoteTargetMsg msg, CloudBus b ->
            uploads++
            b.reply(msg, new UploadImageToRemoteTargetReply())
        }
        def image = env.inventoryByName("image") as ImageInventory
        def vm = createVmInstance {
            name = "reimage-cache-only"
            imageUuid = image.uuid
            instanceOfferingUuid = (env.inventoryByName("instanceOffering") as InstanceOfferingInventory).uuid
            l3NetworkUuids = [(env.inventoryByName("l3") as L3NetworkInventory).uuid]
            primaryStorageUuidForRootVolume = ps.uuid
        } as VmInstanceInventory
        stopVmInstance { uuid = vm.uuid }
        assert uploads == 1 : "a cache miss must still download the image"
        def cache = Q.New(ImageCacheVO.class).eq(ImageCacheVO_.imageUuid, image.uuid)
                .eq(ImageCacheVO_.primaryStorageUuid, ps.uuid).find() as ImageCacheVO
        assert cache != null : "VM creation must populate the selected storage space's cache"
        String cachePath = ImageCacheUtil.getImageCachePath(cache.installUrl)
        String space = cachePath.substring(0, cachePath.lastIndexOf('/') + 1)
        deleteImage { uuid = image.uuid }
        expungeImage { imageUuid = image.uuid }
        assert !Q.New(ImageVO.class).eq(ImageVO_.uuid, image.uuid).isExists() : "reinit must be tested without ImageVO"

        int clones = 0
        env.afterSimulator(ZbsStorageController.CLONE_VOLUME_PATH) { rsp, HttpEntity<String> e ->
            def cmd = JSONObjectUtil.toObject(e.body, ZbsStorageController.CloneVolumeCmd.class)
            assert ZbsHelper.normalizeToZbsPath(cmd.path) == cachePath : "reinit must clone the cache in the allocated space"
            clones++
            return rsp
        }
        def reinit = { String allocatedUrl ->
            def msg = new ReInitRootVolumeFromTemplateOnPrimaryStorageMsg()
            msg.volume = org.zstack.header.volume.VolumeInventory.valueOf(dbf.findByUuid(vm.rootVolumeUuid, VolumeVO.class))
            msg.allocatedInstallUrl = allocatedUrl
            bus.makeTargetServiceIdByResourceUuid(msg, PrimaryStorageConstant.SERVICE_ID, ps.uuid)
            return bus.call(msg)
        }
        try {
            def missingCacheReply = reinit(space + "missing/")
            assert !missingCacheReply.success : "a cache in another space must not be used"
            assert missingCacheReply.error.globalErrorCode == "ORG_ZSTACK_IMAGE_10025" : "cache miss must report the unavailable source image"
            assert clones == 0 : "a mismatched cache must not be cloned"
            assert reinit(space).success : "cache-only reinit must succeed after a cache-miss failure releases the queue"
            assert clones == 1 : "the matching cache must reach the clone operation"
            assert uploads == 1 : "cache-only reinit must not try to download a deleted image"
        } finally {
            env.cleanAfterSimulatorHandlers()
            destroyVmInstance { uuid = vm.uuid }
            expungeVmInstance { uuid = vm.uuid }
            detachPrimaryStorageFromCluster {
                primaryStorageUuid = ps.uuid
                clusterUuid = cluster.uuid
            }
        }
    }

    void testMdsCredentialsOnlyPersistInConfig() {
        ExternalPrimaryStorageVO vo = dbf.findByUuid(ps.uuid, ExternalPrimaryStorageVO.class)
        def storedInfo = JSONObjectUtil.toObject(vo.addonInfo, LinkedHashMap.class)
        assert storedInfo.mdsInfos.every { !it.containsKey("password") } :
                "addonInfo must not persist a second copy of SSH passwords"
        assert MdsInfo.valueOf(JSONObjectUtil.toObject(vo.config, Config.class).mdsUrls).every {
            it.password == "password"
        } : "config must retain the SSH credentials used for connection"

        def queried = queryPrimaryStorage { conditions = ["uuid=${ps.uuid}"] }[0]
        assert queried.addonInfo.mdsInfos.every { !it.containsKey("password") } :
                "query responses must omit MDS passwords"

        storedInfo.mdsInfos.each { it.password = "legacy-secret" }
        vo = new ExternalPrimaryStorageVO(state: vo.state, status: vo.status,
                config: vo.config, addonInfo: JSONObjectUtil.toJsonString(storedInfo))
        def inventory = org.zstack.header.storage.addon.primary.ExternalPrimaryStorageInventory.valueOf(vo)
        assert inventory.addonInfo.mdsInfos.every { !it.containsKey("password") } :
                "historical addonInfo must be filtered before it is returned"
        assert vo.addonInfo.contains("legacy-secret") : "output filtering must not mutate the source VO"
        assert JSONObjectUtil.toObject(vo.addonInfo, AddonInfo.class).mdsInfos.every { it.password == null } :
                "historical addonInfo passwords must not be loaded as connection credentials"

        inventory = new org.zstack.header.storage.addon.primary.ExternalPrimaryStorageInventory()
        inventory.setConfig(JSONObjectUtil.toObject(vo.config, LinkedHashMap.class))
        inventory.setAddonInfo(JSONObjectUtil.toObject(vo.addonInfo, LinkedHashMap.class))
        assert inventory.config.mdsUrls.every { !it.contains("root:password@") } :
                "discover responses must also filter config credentials"
        assert inventory.addonInfo.mdsInfos.every { !it.containsKey("password") } :
                "setter-based responses must also filter historical MDS passwords"
    }

    void testMdsReconnectUsesConfigCredentials() {
        ExternalPrimaryStorageVO vo = dbf.findByUuid(ps.uuid, ExternalPrimaryStorageVO.class)
        String originalConfig = vo.config
        Config updated = JSONObjectUtil.toObject(originalConfig, Config.class)
        updated.mdsUrls = updated.mdsUrls.collect {
            "operator:current-secret@${MdsInfo.valueOf(it).addr}:2222".toString()
        }
        updateExternalPrimaryStorage {
            uuid = ps.uuid
            config = JSONObjectUtil.toJsonString(updated)
        }

        def controller = new ZbsStorageController(dbf.findByUuid(ps.uuid, ExternalPrimaryStorageVO.class))
        def failureCountField = ZbsStorageController.getDeclaredField("mdsConsecutivePingFailureCount")
        failureCountField.accessible = true
        Set<String> reconnected = Collections.synchronizedSet(new HashSet<String>())
        env.afterSimulator(ZbsPrimaryStorageMdsBase.PING_PATH) { rsp ->
            rsp.success = false
            rsp.error = "force automatic MDS reconnection"
            return rsp
        }
        env.afterSimulator(ZbsPrimaryStorageMdsBase.SYNC_METADATA_PATH) { rsp, HttpEntity<String> e ->
            def cmd = JSONObjectUtil.toObject(e.body, ZbsPrimaryStorageMdsBase.SyncMetadataCmd.class)
            MdsInfo mds = (failureCountField.get(controller) as Map).keySet().find { it.addr == cmd.addr }
            if (mds == null) return rsp
            assert mds.username == "operator" && mds.password == "current-secret" && mds.port == 2222 :
                    "automatic reconnect must use current config credentials, not persisted addonInfo"
            reconnected.add(cmd.addr)
            return rsp
        }
        AtomicBoolean completed = new AtomicBoolean(false)
        controller.ping(new ReturnValueCompletion<PingResult>(null) {
            @Override
            void success(PingResult result) {
                assert result.success : "MDS reconnection must succeed with the configured credentials"
                completed.set(true)
            }

            @Override
            void fail(ErrorCode errorCode) {
                assert false : "MDS reconnect failed: ${errorCode}"
            }
        })
        retryInSecs { assert completed.get() }
        assert reconnected.size() == updated.mdsUrls.size() : "all failed MDS nodes must reconnect"
        env.cleanAfterSimulatorHandlers()
        updateExternalPrimaryStorage {
            uuid = ps.uuid
            config = originalConfig
        }
    }

    void testMdsPhysicalServerSerialPersistsAcrossReconnect() {
        env.afterSimulator(ZbsPrimaryStorageMdsBase.SYNC_METADATA_PATH) {
            ZbsPrimaryStorageMdsBase.SyncMetadataRsp rsp, HttpEntity<String> e ->
                def cmd = JSONObjectUtil.toObject(e.body, ZbsPrimaryStorageMdsBase.SyncMetadataCmd.class)
                rsp.physicalServerSerialNumber = "PS-SN-${cmd.addr}"
                return rsp
        }

        reconnectPrimaryStorage {
            uuid = ps.uuid
        }
        def firstReconnectMdsInfos = mdsInfos()
        assert firstReconnectMdsInfos && firstReconnectMdsInfos.every {
            it.physicalServerSerialNumber == "ps-sn-${it.addr}"
        }

        env.cleanAfterSimulatorHandlers()
        reconnectPrimaryStorage {
            uuid = ps.uuid
        }
        def secondReconnectMdsInfos = mdsInfos()
        assert secondReconnectMdsInfos && secondReconnectMdsInfos.every {
            it.physicalServerSerialNumber == "ps-sn-${it.addr}"
        }
    }

    private List<org.zstack.storage.zbs.MdsInfo> mdsInfos() {
        String serialized = Q.New(ExternalPrimaryStorageVO.class)
                .select(ExternalPrimaryStorageVO_.addonInfo)
                .eq(ExternalPrimaryStorageVO_.uuid, ps.uuid)
                .findValue()
        return JSONObjectUtil.toObject(serialized, AddonInfo.class).mdsInfos
    }

    void testDuplicateMdsAddressesAcrossPrimaryStorages() {
        AtomicInteger metadataCalls = new AtomicInteger()
        env.afterSimulator(ZbsPrimaryStorageMdsBase.SYNC_METADATA_PATH) { rsp ->
            metadataCalls.incrementAndGet()
            return rsp
        }
        env.simulator(ZbsStorageController.GET_FACTS_PATH) {
            return new ZbsStorageController.GetFactsRsp(uuid: "123456789", version: "1.6.1-for-test")
        }
        env.simulator(ZbsStorageController.GET_CAPACITY_PATH) {
            def pool = new LogicalPoolInfo(logicalPoolName: "lpool1", physicalPoolName: "pool1", capacity: 1073741824L)
            return new ZbsStorageController.GetCapacityRsp(logicalPoolInfos: [pool])
        }

        [["root:password@127.0.1.1", "root:password@127.0.1.5"], ["other:secret@127.0.1.1:2222"],
         ["root:password@127.0.1.1", "root:password@127.0.1.1:33"]].each { urls ->
            def action = zbsAddAction(urls)
            int calls = metadataCalls.get()
            assertDuplicateMdsAddress(action.call().error, "127.0.1.1")
            assert metadataCalls.get() == calls : "rejected Add must not reach metadata: ${metadataCalls.get()}"
            assert !Q.New(PrimaryStorageVO.class).eq(PrimaryStorageAO_.uuid, action.resourceUuid).isExists() :
                    "rejected Add must not leave active PS ${action.resourceUuid}"
            assert !Q.New(PrimaryStorageEO.class).eq(PrimaryStorageAO_.uuid, action.resourceUuid).isExists() :
                    "duplicate IP must be rejected before persisting PS ${action.resourceUuid}"
        }

        def second = zbsAddAction(["root:password@127.0.1.4"]).call().throwExceptionIfError().value.inventory
        ExternalPrimaryStorageVO secondVO = Q.New(ExternalPrimaryStorageVO.class)
                .eq(ExternalPrimaryStorageVO_.uuid, second.uuid).find()
        new ZbsStorageController(secondVO).validateConfig(mdsConfigFor(["root:password@127.0.1.1"]))
        String original = storedZbsConfig(second.uuid)
        int calls = metadataCalls.get()
        def update = new UpdateExternalPrimaryStorageAction(uuid: second.uuid, sessionId: adminSession(),
                config: mdsConfigFor(["root:password@127.0.1.1"]))
        assertDuplicateMdsAddress(update.call().error, "127.0.1.1")
        assert storedZbsConfig(second.uuid) == original : "rejected Update changed persisted config of ${second.uuid}"
        assert metadataCalls.get() == calls : "rejected Update must not reconnect: ${metadataCalls.get()}"

        updateExternalPrimaryStorage {
            uuid = second.uuid
            name = "renamed-zbs"
        }
        assert storedZbsConfig(second.uuid) == original : "name-only Update must preserve config of ${second.uuid}"
        assert metadataCalls.get() == calls : "name-only Update must not reconnect: ${metadataCalls.get()}"

        env.afterSimulator(ZbsStorageController.GET_FACTS_PATH) { rsp ->
            rsp.success = false
            rsp.error = "failed facts on purpose"
            return rsp
        }
        def failedAdd = zbsAddAction(["root:password@127.0.1.5"])
        def failure = failedAdd.call().error
        assert failure != null : "simulated connect failure must fail Add, actual=${failure}"
        PrimaryStorageEO deleted = Q.New(PrimaryStorageEO.class)
                .eq(PrimaryStorageAO_.uuid, failedAdd.resourceUuid).find()
        assert deleted != null && deleted.deleted != null : "connect failure must leave a soft-deleted EO"
        env.cleanAfterSimulatorHandlers()
        def available = zbsAddAction(["root:password@127.0.1.5"]).call().throwExceptionIfError().value.inventory
        deletePrimaryStorage { uuid = second.uuid }
        def reused = zbsAddAction(["root:password@127.0.1.4"]).call().throwExceptionIfError().value.inventory
        assert reused.uuid != second.uuid : "IP reuse must create a new PS, actual=${reused.uuid}"
        reconnectPrimaryStorage { uuid = reused.uuid }
        deletePrimaryStorage { uuid = reused.uuid }
        deletePrimaryStorage { uuid = available.uuid }
        env.cleanSimulatorAndMessageHandlers()
    }

    private AddExternalPrimaryStorageAction zbsAddAction(List<String> urls) {
        String uuid = Platform.uuid
        return new AddExternalPrimaryStorageAction(resourceUuid: uuid, name: "zbs-${uuid}", identity: "zbs",
                defaultOutputProtocol: "CBD", url: "zbs", zoneUuid: zone.uuid, config: mdsConfigFor(urls),
                sessionId: adminSession())
    }

    private static String mdsConfigFor(List<String> urls) {
        return JSONObjectUtil.toJsonString([mdsUrls: urls, logicalPoolName: "lpool1"])
    }

    private String storedZbsConfig(String uuid) {
        return Q.New(ExternalPrimaryStorageVO.class).eq(ExternalPrimaryStorageVO_.uuid, uuid)
                .select(ExternalPrimaryStorageVO_.config).findValue()
    }

    private static void assertDuplicateMdsAddress(org.zstack.sdk.ErrorCode error, String address) {
        assert error != null : "duplicate storage-node IP ${address} must fail, but API succeeded"
        String details = JSONObjectUtil.toJsonString(error)
        assert error.code != null && details.contains("duplicate MDS") && details.contains(address) :
                "expected duplicate-MDS error identifying ${address}, actual=${details}"
        assert !details.contains("secret") : "duplicate-MDS error must not expose SSH credentials: ${details}"
    }

    void testSyncPrimaryStorageCapacityConcurrently() {
        def threads = new ArrayList<>()
        def success_cnt = new AtomicInteger(0)
        (1..20).forEach {
            threads.add(Thread.start {
                syncPrimaryStorageCapacity {
                    primaryStorageUuid = ps.uuid
                }
                success_cnt.incrementAndGet()
            })
        }

        threads.each { it.join() }
        assert success_cnt.get() == 20
    }

    void testCheckHostStorageConnection() {
        attachPrimaryStorageToCluster {
            primaryStorageUuid = ps.uuid
            clusterUuid = cluster.uuid
        }

        Set<String> heartbeatPools = Collections.synchronizedSet(new HashSet<>())
        AtomicBoolean checkStartedBeforeHeartbeatReady = new AtomicBoolean(false)
        env.afterSimulator(ZbsStorageController.CREATE_VOLUME_PATH) { rsp, HttpEntity<String> e ->
            ZbsStorageController.CreateVolumeCmd cmd = JSONObjectUtil.toObject(e.body, ZbsStorageController.CreateVolumeCmd)
            if (cmd.volume == ZbsConstants.ZBS_HEARTBEAT_VOLUME_NAME) {
                heartbeatPools.add(cmd.logicalPool)
                ZbsStorageController.CreateVolumeRsp createVolumeRsp = new ZbsStorageController.CreateVolumeRsp()
                createVolumeRsp.installPath = "zbs://${cmd.logicalPool}/${cmd.volume}"
                return createVolumeRsp
            }

            return rsp
        }

        env.afterSimulator(ZbsStorageController.CHECK_HOST_STORAGE_CONNECTION_PATH) { rsp, HttpEntity<String> e ->
            CheckHostStorageConnectionCmd cmd = JSONObjectUtil.toObject(e.body, CheckHostStorageConnectionCmd)
            if (!heartbeatPools.containsAll(["lpool1", "lpool2"])) {
                checkStartedBeforeHeartbeatReady.set(true)
            }

            ZbsStorageController.CheckHostStorageConnectionRsp checkHostStorageConnectionRsp = new ZbsStorageController.CheckHostStorageConnectionRsp()
            checkHostStorageConnectionRsp.error = "fake error"
            checkHostStorageConnectionRsp.success = false

            return checkHostStorageConnectionRsp
        }

        expect(AssertionError.class) {
            reconnectHost {
                uuid = kvm.getUuid()
            }
        }
        retryInSecs {
            assert heartbeatPools.containsAll(["lpool1", "lpool2"])
            assert !checkStartedBeforeHeartbeatReady.get()
        }

        retryInSecs {
            assert Q.New(PrimaryStorageHostRefVO.class)
                    .eq(PrimaryStorageHostRefVO_.primaryStorageUuid, ps.uuid)
                    .eq(PrimaryStorageHostRefVO_.hostUuid, kvm.getUuid())
                    .eq(PrimaryStorageHostRefVO_.status, PrimaryStorageHostStatus.Disconnected)
                    .count() == 1
        }

        env.cleanSimulatorAndMessageHandlers()

        detachPrimaryStorageFromCluster {
            primaryStorageUuid = ps.uuid
            clusterUuid = cluster.uuid
        }
    }

    void testUpdateExternalPrimaryStorage() {
        List<String> mdsUrls = ["root:password@127.0.1.1", "root:password@127.0.1.2", "root:password@127.0.1.3"]
        updateExternalPrimaryStorage {
            uuid = ps.uuid
            config = JSONObjectUtil.toJsonString([
                    mdsUrls: mdsUrls + [mdsUrls[0], "root:other@127.0.1.1:2222"], logicalPoolName: "lpool1"])
        }
        String deduplicated = Q.New(ExternalPrimaryStorageVO.class).select(ExternalPrimaryStorageVO_.config)
                .eq(ExternalPrimaryStorageVO_.uuid, ps.uuid).findValue()
        assert JSONObjectUtil.toObject(deduplicated, Config.class).mdsUrls == mdsUrls :
                "config must retain the first URL for each MDS IP in request order: actual=${deduplicated}"

        [omitted: [:], explicitNull: [mdsUrls: null]].each { alias, fields ->
            updateExternalPrimaryStorage {
                uuid = ps.uuid
                config = JsonOutput.toJson([pools: [[logicalName: "lpool1", aliasName: alias]]] + fields)
            }
            Config saved = JSONObjectUtil.toObject(storedZbsConfig(ps.uuid), Config.class)
            assert saved.pools*.aliasName == [alias]
            assert saved.mdsUrls == mdsUrls
        }

        expect(AssertionError.class) {
            updateExternalPrimaryStorage {
                uuid = ps.uuid
                config = "{\"mdsUrls\":[],\"logicalPoolName\":\"lpool1\"}"
            }
        }

        expect(AssertionError.class) {
            updateExternalPrimaryStorage {
                uuid = ps.uuid
                config = "{\"mdsUrls\":[\"root:password@127.0.1.1\",\"root:password@127.0.1.1\"]}"
            }
        }


        def removed = updateExternalPrimaryStorage {
            uuid = ps.uuid
            config = mdsConfigFor(["root@127.0.1.1", "root:undefined@127.0.1.2"])
        }
        assert removed.addonInfo.mdsInfos*.addr == ["127.0.1.1", "127.0.1.2"] :
                "update event must remove MDS .3: expected=2 actual=${removed.addonInfo.mdsInfos*.addr}"

        String addonInfo = Q.New(ExternalPrimaryStorageVO.class)
                .select(ExternalPrimaryStorageVO_.addonInfo)
                .eq(ExternalPrimaryStorageVO_.uuid, ps.uuid)
                .findValue()
        assert !addonInfo.contains("127.0.1.3")

        Map oldMdsConfig = removed.config
        String portUpdate = mdsConfigFor(["operator@127.0.1.2:44", "root@127.0.1.1:33"])
        def stale = oldMdsConfig + [mdsUrls: ["root@127.0.1.1:2222", oldMdsConfig.mdsUrls[1]]]
        def stalePortResult = new UpdateExternalPrimaryStorageAction(uuid: ps.uuid, config: portUpdate,
                oldConfig: JsonOutput.toJson(stale), sessionId: adminSession()).call()
        assert stalePortResult.error?.details?.contains("config has been modified by another operation") :
                "a stale SSH port in oldConfig must prevent the update"

        def edited = updateExternalPrimaryStorage {
            uuid = ps.uuid
            config = portUpdate
            oldConfig = JsonOutput.toJson(oldMdsConfig)
        }
        assert JSONObjectUtil.toObject(storedZbsConfig(ps.uuid), Config.class).mdsUrls ==
                ["operator:undefined@127.0.1.2:44", "root:password@127.0.1.1:33"]

        addonInfo = Q.New(ExternalPrimaryStorageVO.class)
                .select(ExternalPrimaryStorageVO_.addonInfo)
                .eq(ExternalPrimaryStorageVO_.uuid, ps.uuid)
                .findValue()
        assert addonInfo.contains("\"port\":33,\"addr\":\"127.0.1.1\"")

        def restored = updateExternalPrimaryStorage {
            uuid = ps.uuid
            config = mdsConfigFor(["root@127.0.1.1", "root:rot@ted:password@127.0.1.2", "root:password@127.0.1.3"])
            def urls = edited.addonInfo.mdsInfos.collect { "${it.username}:undefined@${it.addr}:${it.port as int}" }
            oldConfig = JsonOutput.toJson(edited.config + [mdsUrls: urls])
        }
        assert JSONObjectUtil.toObject(storedZbsConfig(ps.uuid), Config.class).mdsUrls ==
                ["root:password@127.0.1.1", "root:rot@ted:password@127.0.1.2", "root:password@127.0.1.3"] :
                "a redacted oldConfig must allow rotating one password while preserving the omitted password"
        assert restored.addonInfo.mdsInfos*.addr == ["127.0.1.1", "127.0.1.2", "127.0.1.3"] :
                "update event must restore MDS .3: expected=3 actual=${restored.addonInfo.mdsInfos*.addr}"

        addonInfo = Q.New(ExternalPrimaryStorageVO.class)
                .select(ExternalPrimaryStorageVO_.addonInfo)
                .eq(ExternalPrimaryStorageVO_.uuid, ps.uuid)
                .findValue()
        assert addonInfo.contains("127.0.1.3")


        assert Q.New(ExternalPrimaryStorageSpaceVO.class)
                .eq(ExternalPrimaryStorageSpaceVO_.primaryStorageUuid, ps.uuid)
                .count() == 1

        String nowConfig = Q.New(ExternalPrimaryStorageVO.class)
                .select(ExternalPrimaryStorageVO_.config)
                .eq(ExternalPrimaryStorageVO_.uuid, ps.uuid)
                .findValue()
        Map originalConfig = JSONObjectUtil.toObject(nowConfig, LinkedHashMap.class)
        Map reorderedConfig = new LinkedHashMap()
        originalConfig.keySet().toList().reverseEach { key -> reorderedConfig[key] = originalConfig[key] }
        String reorderedOldConfig = JSONObjectUtil.toJsonString(reorderedConfig)
        assert reorderedOldConfig != nowConfig : "oldConfig must exercise different JSON key order"
        updateExternalPrimaryStorage {
            uuid = ps.uuid
            config ="{\"mdsUrls\":[\"root:password@127.0.1.4\",\"root:password@127.0.1.2\",\"root:password@127.0.1.3\"],\"logicalPoolName\":\"lpool1\"}"
            oldConfig = reorderedOldConfig
        }
        String newConfig= Q.New(ExternalPrimaryStorageVO.class)
                .select(ExternalPrimaryStorageVO_.config)
                .eq(ExternalPrimaryStorageVO_.uuid, ps.uuid)
                .findValue()
        assert newConfig.contains("127.0.1.4")
        Map changedArrayConfig = JSONObjectUtil.toObject(newConfig, LinkedHashMap.class)
        changedArrayConfig.mdsUrls = changedArrayConfig.mdsUrls.reverse()
        ["invalid json", JSONObjectUtil.toJsonString(changedArrayConfig)].each { expectedConfig ->
            def result = new UpdateExternalPrimaryStorageAction(
                    uuid: ps.uuid, config: nowConfig, oldConfig: expectedConfig, sessionId: adminSession()).call()
            assert result.error?.details?.contains("config has been modified by another operation") :
                    "Invalid JSON or changed array order must be rejected as an oldConfig conflict: ${result.error}"
        }
        expect(AssertionError.class) {
            updateExternalPrimaryStorage {
                uuid = ps.uuid
                config ="{\"mdsUrls\":[\"root:password@127.0.1.5\",\"root:password@127.0.1.2\",\"root:password@127.0.1.3\"],\"logicalPoolName\":\"lpool1\"}"
                oldConfig = nowConfig
            }
        }
        String newConfig2= Q.New(ExternalPrimaryStorageVO.class)
                .select(ExternalPrimaryStorageVO_.config)
                .eq(ExternalPrimaryStorageVO_.uuid, ps.uuid)
                .findValue()
        assert !newConfig2.contains("127.0.1.5")
        assert newConfig2.contains("127.0.1.4")
        def exceptionCount = new AtomicInteger(0)
        def successCount = new AtomicInteger(0)
        def barrier = new CyclicBarrier(2)
        def thread1 = Thread.start{
            try {
                barrier.await()
                updateExternalPrimaryStorage {
                    uuid = ps.uuid
                    config ="{\"mdsUrls\":[\"root:password@127.0.1.6\",\"root:password@127.0.1.2\",\"root:password@127.0.1.3\"],\"logicalPoolName\":\"lpool1\"}"
                    oldConfig = newConfig2
                }
                successCount.incrementAndGet()
            } catch (Throwable e) {
                exceptionCount.incrementAndGet()
            }
        }
        def thread2 = Thread.start{
            try {
                barrier.await()
                updateExternalPrimaryStorage {
                    uuid = ps.uuid
                    config ="{\"mdsUrls\":[\"root:password@127.0.1.4\",\"root:password@127.0.1.7\",\"root:password@127.0.1.3\"],\"logicalPoolName\":\"lpool1\"}"
                    oldConfig = newConfig2
                }
                successCount.incrementAndGet()
            } catch (Throwable e) {
                exceptionCount.incrementAndGet()
            }
        }
        thread1.join()
        thread2.join()
        retryInSecs {
            String newConfig3= Q.New(ExternalPrimaryStorageVO.class)
                    .select(ExternalPrimaryStorageVO_.config)
                    .eq(ExternalPrimaryStorageVO_.uuid, ps.uuid)
                    .findValue()
            assert ([ "127.0.1.6", "127.0.1.7" ].count { newConfig3.contains(it) } == 1)
            assert exceptionCount.get() == 1
            assert successCount.get() == 1
        }
        // update multi pools
        // Config.Pool
        updateExternalPrimaryStorage {
            uuid = ps.uuid
            config = "{\"mdsUrls\":[\"root:password@127.0.1.1\",\"root:password@127.0.1.2\",\"root:password@127.0.1.3\"]," +
                    "\"pools\":[{\"logicalName\":\"lpool1\"}, {\"logicalName\":\"lpool2\"}]}"
        }

        assert Q.New(ExternalPrimaryStorageSpaceVO.class)
                .eq(ExternalPrimaryStorageSpaceVO_.primaryStorageUuid, ps.uuid)
                .count() == 2

        retryInSecs {
            Config config = JSONObjectUtil.toObject(
                    Q.New(ExternalPrimaryStorageVO.class)
                            .select(ExternalPrimaryStorageVO_.config)
                            .eq(ExternalPrimaryStorageVO_.uuid, ps.uuid)
                            .findValue().toString(),
                    Config.class)
            AddonInfo info = JSONObjectUtil.toObject(
                    Q.New(ExternalPrimaryStorageVO.class)
                            .select(ExternalPrimaryStorageVO_.addonInfo)
                            .eq(ExternalPrimaryStorageVO_.uuid, ps.uuid)
                            .findValue().toString(),
                    AddonInfo.class)
            assert config.pools.size() == 2
            assert info.logicalPoolInfos.size() == 2
            assert config.poolNames.containsAll(["lpool1", "lpool2"])
            assert info.logicalPoolInfos.collect { it.logicalPoolName }.containsAll(["lpool1", "lpool2"])
        }
    }

    void testMdsConnectFailed() {
        env.afterSimulator(ZbsPrimaryStorageMdsBase.SYNC_METADATA_PATH) { rsp, HttpEntity<String> e ->
            def cmd = JSONObjectUtil.toObject(e.body, ZbsPrimaryStorageMdsBase.SyncMetadataCmd.class)
            if (!cmd.addr.equals("127.0.1.1")) {
                rsp.setError("on purpose")
            }
            return rsp
        }

        env.afterSimulator(ZbsStorageController.GET_CAPACITY_PATH) { rsp, HttpEntity<String> e ->
            def cmd = JSONObjectUtil.toObject(e.body, ZbsStorageController.GetCapacityCmd)
            if (!cmd.addr.equals("127.0.1.1")) {
                rsp.setError("on purpose")
            }
            return rsp
        }

        env.afterSimulator(ZbsPrimaryStorageMdsBase.PING_PATH) { rsp, HttpEntity<String> e ->
            def cmd = JSONObjectUtil.toObject(e.body, ZbsPrimaryStorageMdsBase.PingCmd.class)
            if (!cmd.addr.equals("127.0.1.1")) {
                rsp.agentVersion = null
            }

            return rsp
        }

        reconnectPrimaryStorage {
            uuid = ps.uuid
        }

        AddonInfo addonInfo = JSONObjectUtil.toObject(
                Q.New(ExternalPrimaryStorageVO.class)
                        .select(ExternalPrimaryStorageVO_.addonInfo)
                        .eq(ExternalPrimaryStorageVO_.uuid, ps.uuid)
                        .findValue().toString(),
                AddonInfo.class)
        assert addonInfo.mdsInfos.findAll { it.status.toString() == "Disconnected" }.size() == 2

        env.cleanAfterSimulatorHandlers()

        reconnectPrimaryStorage {
            uuid = ps.uuid
        }

        addonInfo = JSONObjectUtil.toObject(
                Q.New(ExternalPrimaryStorageVO.class)
                        .select(ExternalPrimaryStorageVO_.addonInfo)
                        .eq(ExternalPrimaryStorageVO_.uuid, ps.uuid)
                        .findValue().toString(),
                AddonInfo.class)
        assert addonInfo.mdsInfos.findAll { it.status.toString() == "Connected" }.size() == 3
    }

    void testDefaultConfig() {
        def rc = getResourceConfig {
            category = VolumeGlobalConfig.CATEGORY
            name = VolumeGlobalConfig.VOLUME_PHYSICAL_BLOCK_SIZE.getName()
            resourceUuid = ps.uuid
        } as GetResourceConfigResult
        assert rc.value == ZbsConstants.VOLUME_PHYSICAL_BLOCK_SIZE
    }

    void testPrepareHostsWhenAttachPrimaryStorageToCluster() {
        KVMHostInventory kvm2 = env.inventoryByName("kvm-2") as KVMHostInventory
        KVMHostInventory kvm3 = env.inventoryByName("kvm-3") as KVMHostInventory
        changeHostState {
            uuid = kvm3.uuid
            stateEvent = "maintain"
        }

        List<String> attachCalls = Collections.synchronizedList(new ArrayList<>())
        AtomicInteger attachCheckHostStatusCount = new AtomicInteger(0)
        env.afterSimulator(ZbsStorageController.DEPLOY_CLIENT_PATH) { rsp, HttpEntity<String> e ->
            def cmd = JSONObjectUtil.toObject(e.body, ZbsStorageController.DeployClientCmd)
            attachCalls.add("deploy:${cmd.ip}".toString())
            return rsp
        }
        env.afterSimulator(ZbsStorageController.CREATE_VOLUME_PATH) { rsp, HttpEntity<String> e ->
            def cmd = JSONObjectUtil.toObject(e.body, ZbsStorageController.CreateVolumeCmd)
            if (cmd.volume == ZbsConstants.ZBS_HEARTBEAT_VOLUME_NAME) {
                attachCalls.add("heartbeat:${cmd.logicalPool}".toString())
                ZbsStorageController.CreateVolumeRsp createVolumeRsp = new ZbsStorageController.CreateVolumeRsp()
                createVolumeRsp.installPath = "zbs://${cmd.logicalPool}/${cmd.volume}"
                return createVolumeRsp
            }

            return rsp
        }
        env.afterSimulator(ZbsStorageController.CHECK_HOST_STORAGE_CONNECTION_PATH) { rsp, HttpEntity<String> e ->
            attachCheckHostStatusCount.incrementAndGet()
            return rsp
        }

        attachPrimaryStorageToCluster {
            primaryStorageUuid = ps.uuid
            clusterUuid = cluster.uuid
        }

        assert attachCalls.findAll { it.startsWith("deploy:") }.sort() == ["deploy:127.0.0.1", "deploy:127.0.0.2"]
        assert attachCalls.take(2).every { it.startsWith("deploy:") }
        assert attachCalls.findAll { it.startsWith("heartbeat:") }.sort() == ["heartbeat:lpool1", "heartbeat:lpool2"]
        assert attachCheckHostStatusCount.get() == 0

        env.cleanAfterSimulatorHandlers()
        changeHostState {
            uuid = kvm3.uuid
            stateEvent = "enable"
        }
        retryInSecs {
            HostInventory host = queryHost {
                conditions = ["uuid=${kvm3.uuid}"]
            }[0] as HostInventory
            assert host.state == "Enabled"
            assert host.status == "Connected"
        }

        List<String> reconnectCalls = Collections.synchronizedList(new ArrayList<>())
        AtomicInteger reconnectCheckHostStatusCount = new AtomicInteger(0)
        env.afterSimulator(ZbsStorageController.DEPLOY_CLIENT_PATH) { rsp, HttpEntity<String> e ->
            def cmd = JSONObjectUtil.toObject(e.body, ZbsStorageController.DeployClientCmd)
            if (cmd.ip == "127.0.0.2") {
                reconnectCalls.add("deploy:${cmd.ip}".toString())
            }
            return rsp
        }
        env.afterSimulator(ZbsStorageController.CREATE_VOLUME_PATH) { rsp, HttpEntity<String> e ->
            def cmd = JSONObjectUtil.toObject(e.body, ZbsStorageController.CreateVolumeCmd)
            if (cmd.volume == ZbsConstants.ZBS_HEARTBEAT_VOLUME_NAME) {
                reconnectCalls.add("heartbeat:${cmd.logicalPool}".toString())
                ZbsStorageController.CreateVolumeRsp createVolumeRsp = new ZbsStorageController.CreateVolumeRsp()
                createVolumeRsp.installPath = "zbs://${cmd.logicalPool}/${cmd.volume}"
                return createVolumeRsp
            }

            return rsp
        }
        env.afterSimulator(ZbsStorageController.CHECK_HOST_STORAGE_CONNECTION_PATH) { rsp, HttpEntity<String> e ->
            def cmd = JSONObjectUtil.toObject(e.body, CheckHostStorageConnectionCmd)
            if (cmd.hostUuid == kvm2.uuid) {
                reconnectCheckHostStatusCount.incrementAndGet()
            }
            ZbsStorageController.CheckHostStorageConnectionRsp checkHostStorageConnectionRsp = new ZbsStorageController.CheckHostStorageConnectionRsp()
            checkHostStorageConnectionRsp.success = true
            return checkHostStorageConnectionRsp
        }

        reconnectHost {
            uuid = kvm2.uuid
        }

        assert !reconnectCalls.contains("deploy:127.0.0.2")
        assert reconnectCalls.containsAll(["heartbeat:lpool1", "heartbeat:lpool2"])
        assert reconnectCheckHostStatusCount.get() > 0

        if (Q.New(PrimaryStorageClusterRefVO.class)
                .eq(PrimaryStorageClusterRefVO_.primaryStorageUuid, ps.uuid)
                .eq(PrimaryStorageClusterRefVO_.clusterUuid, cluster.uuid)
                .isExists()) {
            detachPrimaryStorageFromCluster {
                primaryStorageUuid = ps.uuid
                clusterUuid = cluster.uuid
            }
        }
    }

    void testAttachPrimaryStorageFailsWhenPreparingUsableHostFails() {
        env.cleanAfterSimulatorHandlers()

        PrimaryStorageStatus statusBeforeAttach = Q.New(ExternalPrimaryStorageVO.class)
                .select(ExternalPrimaryStorageVO_.status)
                .eq(ExternalPrimaryStorageVO_.uuid, ps.uuid)
                .findValue()
        AtomicInteger failedDeployCount = new AtomicInteger(0)
        AtomicInteger heartbeatCount = new AtomicInteger(0)
        env.afterSimulator(ZbsStorageController.DEPLOY_CLIENT_PATH) { rsp, HttpEntity<String> e ->
            def cmd = JSONObjectUtil.toObject(e.body, ZbsStorageController.DeployClientCmd)
            if (cmd.ip == "127.0.0.1") {
                failedDeployCount.incrementAndGet()
                ZbsStorageController.DeployClientRsp deployClientRsp = new ZbsStorageController.DeployClientRsp()
                deployClientRsp.success = false
                deployClientRsp.error = "on purpose"
                return deployClientRsp
            }

            return rsp
        }
        env.afterSimulator(ZbsStorageController.CREATE_VOLUME_PATH) { rsp, HttpEntity<String> e ->
            def cmd = JSONObjectUtil.toObject(e.body, ZbsStorageController.CreateVolumeCmd)
            if (cmd.volume == ZbsConstants.ZBS_HEARTBEAT_VOLUME_NAME) {
                heartbeatCount.incrementAndGet()
            }

            return rsp
        }

        expect(AssertionError.class) {
            attachPrimaryStorageToCluster {
                primaryStorageUuid = ps.uuid
                clusterUuid = cluster.uuid
            }
        }

        assert !Q.New(PrimaryStorageClusterRefVO.class)
                .eq(PrimaryStorageClusterRefVO_.primaryStorageUuid, ps.uuid)
                .eq(PrimaryStorageClusterRefVO_.clusterUuid, cluster.uuid)
                .isExists()
        assert Q.New(ExternalPrimaryStorageVO.class)
                .select(ExternalPrimaryStorageVO_.status)
                .eq(ExternalPrimaryStorageVO_.uuid, ps.uuid)
                .findValue() == statusBeforeAttach
        assert failedDeployCount.get() == 1
        assert heartbeatCount.get() == 0
    }

    void testAttachPrimaryStorageFailsWhenActivatingHeartbeatVolumeFails() {
        env.cleanAfterSimulatorHandlers()

        PrimaryStorageStatus statusBeforeAttach = Q.New(ExternalPrimaryStorageVO.class)
                .select(ExternalPrimaryStorageVO_.status)
                .eq(ExternalPrimaryStorageVO_.uuid, ps.uuid)
                .findValue()
        AtomicInteger deployCount = new AtomicInteger(0)
        AtomicInteger failedHeartbeatCount = new AtomicInteger(0)
        env.afterSimulator(ZbsStorageController.DEPLOY_CLIENT_PATH) { rsp, HttpEntity<String> e ->
            deployCount.incrementAndGet()
            return rsp
        }
        env.afterSimulator(ZbsStorageController.CREATE_VOLUME_PATH) { rsp, HttpEntity<String> e ->
            def cmd = JSONObjectUtil.toObject(e.body, ZbsStorageController.CreateVolumeCmd)
            if (cmd.volume == ZbsConstants.ZBS_HEARTBEAT_VOLUME_NAME) {
                failedHeartbeatCount.incrementAndGet()
                ZbsStorageController.CreateVolumeRsp createVolumeRsp = new ZbsStorageController.CreateVolumeRsp()
                createVolumeRsp.setError("on purpose")
                return createVolumeRsp
            }

            return rsp
        }

        expect(AssertionError.class) {
            attachPrimaryStorageToCluster {
                primaryStorageUuid = ps.uuid
                clusterUuid = cluster.uuid
            }
        }

        assert !Q.New(PrimaryStorageClusterRefVO.class)
                .eq(PrimaryStorageClusterRefVO_.primaryStorageUuid, ps.uuid)
                .eq(PrimaryStorageClusterRefVO_.clusterUuid, cluster.uuid)
                .isExists()
        assert Q.New(ExternalPrimaryStorageVO.class)
                .select(ExternalPrimaryStorageVO_.status)
                .eq(ExternalPrimaryStorageVO_.uuid, ps.uuid)
                .findValue() == statusBeforeAttach
        assert deployCount.get() > 0
        assert failedHeartbeatCount.get() == 1
    }

    void testLifecycle() {
        env.cleanAfterSimulatorHandlers()

        updateExternalPrimaryStorage {
            uuid = ps.uuid
            name = "test-zbs-new-name"
        }

        ps = queryPrimaryStorage {}[0] as ExternalPrimaryStorageInventory
        assert ps.name == "test-zbs-new-name"

        reconnectPrimaryStorage {
            uuid = ps.uuid
        }

        attachPrimaryStorageToCluster {
            primaryStorageUuid = ps.uuid
            clusterUuid = cluster.uuid
        }

        reconnectPrimaryStorage {
            uuid = ps.uuid
        }

        env.afterSimulator(ZbsStorageController.DEPLOY_CLIENT_PATH) { rsp, HttpEntity<String> e ->
            def cmd = JSONObjectUtil.toObject(e.body, ZbsStorageController.DeployClientCmd)

            ZbsStorageController.DeployClientRsp deployClientRsp = new ZbsStorageController.DeployClientRsp()
            if (cmd.ip.equals("127.0.0.1")) {
                deployClientRsp.success = false
                deployClientRsp.error = "on purpose"
            }

            return deployClientRsp
        }

        expect(AssertionError.class) {
            reconnectPrimaryStorage {
                uuid = ps.uuid
            }
        }

        env.cleanAfterSimulatorHandlers()

        reconnectPrimaryStorage {
            uuid = ps.uuid
        }

        detachPrimaryStorageFromCluster {
            primaryStorageUuid = ps.uuid
            clusterUuid = cluster.uuid
        }
    }

    void testHostReconnectWithFailedStorage() {
        Closure initLocalStorage = env.getSimulator(LocalStorageKvmBackend.INIT_PATH)
        Closure getLocalCapacity = env.getSimulator(LocalStorageKvmBackend.GET_PHYSICAL_CAPACITY_PATH)
        env.simulator(LocalStorageKvmBackend.INIT_PATH) {
            return new LocalStorageKvmBackend.InitRsp(totalCapacity: SizeUnit.GIGABYTE.toByte(100),
                    availableCapacity: SizeUnit.GIGABYTE.toByte(90), localStorageUsedCapacity: 0L)
        }
        env.simulator(LocalStorageKvmBackend.GET_PHYSICAL_CAPACITY_PATH) {
            return new LocalStorageKvmBackend.AgentResponse(totalCapacity: SizeUnit.GIGABYTE.toByte(100),
                    availableCapacity: SizeUnit.GIGABYTE.toByte(90))
        }
        def local = addLocalPrimaryStorage {
            name = "host-reconnect-local"
            url = "/host-reconnect-local"
            zoneUuid = zone.uuid
        }
        attachPrimaryStorageToCluster {
            primaryStorageUuid = local.uuid
            clusterUuid = cluster.uuid
        }
        attachPrimaryStorageToCluster {
            primaryStorageUuid = ps.uuid
            clusterUuid = cluster.uuid
        }
        try {
            AtomicInteger heartbeatFailures = new AtomicInteger()
            env.afterSimulator(ZbsStorageController.CREATE_VOLUME_PATH) { rsp, HttpEntity<String> e ->
                def cmd = JSONObjectUtil.toObject(e.body, ZbsStorageController.CreateVolumeCmd)
                if (cmd.volume == ZbsConstants.ZBS_HEARTBEAT_VOLUME_NAME) {
                    heartbeatFailures.incrementAndGet()
                    rsp.setError("heartbeat unavailable on purpose")
                }
                return rsp
            }
            assertReconnectWithFailedZbs(local.uuid)
            assert heartbeatFailures.get() > 0 :
                    "reconnect must exercise heartbeat failure: actualCalls=${heartbeatFailures.get()}"

            env.cleanAfterSimulatorHandlers()
            reconnectHost { uuid = kvm.uuid }
            assertZbsHostStatus(PrimaryStorageHostStatus.Connected)

            env.afterSimulator(ZbsStorageController.CHECK_HOST_STORAGE_CONNECTION_PATH) { rsp ->
                throw new HttpError(503, "storage health check unavailable on purpose")
            }
            assertReconnectWithFailedZbs(local.uuid)

            env.cleanAfterSimulatorHandlers()
            AtomicInteger deployFailures = new AtomicInteger()
            env.afterSimulator(ZbsStorageController.DEPLOY_CLIENT_PATH) { rsp ->
                deployFailures.incrementAndGet()
                rsp.setError("client deployment unavailable on purpose")
                return rsp
            }
            assertReconnectWithFailedZbs(local.uuid)
            assert deployFailures.get() > 0 :
                    "disconnected protocols must be redeployed: actualCalls=${deployFailures.get()}"

            env.cleanAfterSimulatorHandlers()
            reconnectHost { uuid = kvm.uuid }
            assertZbsHostStatus(PrimaryStorageHostStatus.Connected)

            env.afterSimulator(ZbsPrimaryStorageMdsBase.PING_PATH) { rsp ->
                rsp.setError("MDS unavailable on purpose")
                return rsp
            }
            env.afterSimulator(ZbsPrimaryStorageMdsBase.SYNC_METADATA_PATH) { rsp ->
                rsp.setError("MDS unavailable on purpose")
                return rsp
            }
            PrimaryStorageGlobalConfig.PING_INTERVAL.updateValue(1)
            retryInSecs {
                String json = Q.New(ExternalPrimaryStorageVO.class)
                        .select(ExternalPrimaryStorageVO_.addonInfo)
                        .eq(ExternalPrimaryStorageVO_.uuid, ps.uuid).findValue()
                def statuses = JSONObjectUtil.toObject(json, AddonInfo.class).mdsInfos*.status
                assert !statuses.isEmpty() && statuses.every { it == MdsStatus.Disconnected } :
                        "all MDS must be disconnected before reconnect: actual=${statuses}"
            }
            assertReconnectWithFailedZbs(local.uuid)

            detachPrimaryStorageFromCluster {
                primaryStorageUuid = local.uuid
                clusterUuid = cluster.uuid
            }
            def result = new ReconnectHostAction(uuid: kvm.uuid, sessionId: adminSession()).call()
            assert result.error != null : "host reconnect must fail when every attached storage is unavailable"
            String error = JSONObjectUtil.toJsonString(result.error)
            assert error.contains("all MDS of ZBS") :
                    "all-storage failure must retain the MDS cause: actual=${error}"
            assert dbFindByUuid(kvm.uuid, HostVO.class).status == HostStatus.Disconnected :
                    "host must be Disconnected when all storage is unavailable"

            env.cleanAfterSimulatorHandlers()
            retryInSecs {
                def statuses = mdsInfos()*.status
                assert statuses && statuses.every { it == MdsStatus.Connected } : "MDS statuses: ${statuses}"
            }
            reconnectPrimaryStorage { uuid = ps.uuid }
            reconnectHost { uuid = kvm.uuid }
            assertZbsHostStatus(PrimaryStorageHostStatus.Connected)
            assert dbFindByUuid(kvm.uuid, HostVO.class).status == HostStatus.Connected :
                    "host must recover after MDS connectivity is restored"
        } finally {
            env.cleanAfterSimulatorHandlers()
            PrimaryStorageGlobalConfig.PING_INTERVAL.resetValue()
            detachPrimaryStorageFromCluster {
                primaryStorageUuid = ps.uuid
                clusterUuid = cluster.uuid
            }
            if (Q.New(PrimaryStorageClusterRefVO.class)
                    .eq(PrimaryStorageClusterRefVO_.primaryStorageUuid, local.uuid)
                    .eq(PrimaryStorageClusterRefVO_.clusterUuid, cluster.uuid).isExists()) {
                detachPrimaryStorageFromCluster {
                    primaryStorageUuid = local.uuid
                    clusterUuid = cluster.uuid
                }
            }
            deletePrimaryStorage { uuid = local.uuid }
            env.simulator(LocalStorageKvmBackend.INIT_PATH, initLocalStorage)
            env.simulator(LocalStorageKvmBackend.GET_PHYSICAL_CAPACITY_PATH, getLocalCapacity)
        }
    }

    void assertReconnectWithFailedZbs(String healthyPsUuid) {
        def result = new ReconnectHostAction(uuid: kvm.uuid, sessionId: adminSession()).call()
        assert result.error == null :
                "ZBS failure must not disconnect a host with healthy storage: actual=${JSONObjectUtil.toJsonString(result.error)}"
        def status = dbFindByUuid(kvm.uuid, HostVO.class).status
        assert status == HostStatus.Connected : "host must stay Connected: actual=${status}"
        Long available = Q.New(LocalStorageHostRefVO.class)
                .select(LocalStorageHostRefVO_.availableCapacity)
                .eq(LocalStorageHostRefVO_.hostUuid, kvm.uuid)
                .eq(LocalStorageHostRefVO_.primaryStorageUuid, healthyPsUuid).findValue()
        assert available != null && available > 0 :
                "unrelated local storage must remain available: actualCapacity=${available}"
        assertZbsHostStatus(PrimaryStorageHostStatus.Disconnected)
    }

    void assertZbsHostStatus(PrimaryStorageHostStatus expected) {
        def status = Q.New(PrimaryStorageHostRefVO.class)
                .select(PrimaryStorageHostRefVO_.status)
                .eq(PrimaryStorageHostRefVO_.hostUuid, kvm.uuid)
                .eq(PrimaryStorageHostRefVO_.primaryStorageUuid, ps.uuid).findValue()
        assert status == expected : "ZBS host connection must be ${expected}: actual=${status}"
        def protocolStatus = Q.New(ExternalPrimaryStorageHostProtocolRefVO.class)
                .select(ExternalPrimaryStorageHostProtocolRefVO_.status)
                .eq(ExternalPrimaryStorageHostProtocolRefVO_.hostUuid, kvm.uuid)
                .eq(ExternalPrimaryStorageHostProtocolRefVO_.primaryStorageUuid, ps.uuid)
                .eq(ExternalPrimaryStorageHostProtocolRefVO_.protocol, "CBD").findValue()
        assert protocolStatus == expected : "ZBS CBD connection must be ${expected}: actual=${protocolStatus}"
    }

    void testMdsPing() {
        ExternalPrimaryStorageCanonicalEvent.AddonInfoChangedData data = null
        long count = 0
        EventCallback<ExternalPrimaryStorageCanonicalEvent.AddonInfoChangedData> callback = new EventCallback<ExternalPrimaryStorageCanonicalEvent.AddonInfoChangedData>() {
            @Override
            protected void run(Map<String, String> tokens, ExternalPrimaryStorageCanonicalEvent.AddonInfoChangedData d) {
                data = d
                count++
            }
        }

        evtf.on(ExternalPrimaryStorageCanonicalEvent.ADDON_INFO_CHANGED_PATH, callback)
        PrimaryStorageGlobalConfig.PING_INTERVAL.updateValue(1)

        Q.New(ExternalPrimaryStorageVO.class).select(ExternalPrimaryStorageVO_.status).eq(ExternalPrimaryStorageVO_.uuid, ps.uuid).findValue() == PrimaryStorageStatus.Connected

        def addonInfo = Q.New(ExternalPrimaryStorageVO.class).select(ExternalPrimaryStorageVO_.addonInfo).eq(ExternalPrimaryStorageVO_.uuid, ps.uuid).findValue()

        assert addonInfo == "{\"clusterInfo\":{\"uuid\":\"123456789\",\"version\":\"1.6.1-for-test\"}," +
                "\"mdsInfos\":[{\"username\":\"root\",\"port\":22,\"addr\":\"127.0.1.1\",\"externalAddr\":\"127.0.0.1\",\"status\":\"Connected\"}," +
                "{\"username\":\"root\",\"port\":22,\"addr\":\"127.0.1.2\",\"externalAddr\":\"127.0.0.1\",\"status\":\"Connected\"}," +
                "{\"username\":\"root\",\"port\":22,\"addr\":\"127.0.1.3\",\"externalAddr\":\"127.0.0.1\",\"status\":\"Connected\"}]," +
                "\"logicalPoolInfos\":[{\"physicalPoolID\":1,\"redundanceAndPlaceMentPolicy\":{\"copysetNum\":300,\"replicaNum\":3,\"zoneNum\":3},\"logicalPoolID\":1,\"usedSize\":322961408,\"quota\":0,\"createTime\":1735875794,\"type\":0,\"rawWalUsedSize\":0,\"allocateStatus\":0,\"rawUsedSize\":968884224,\"physicalPoolName\":\"pool1\",\"capacity\":579933831168,\"logicalPoolName\":\"lpool1\",\"userPolicy\":\"eyJwb2xpY3kiIDogMX0=\",\"allocatedSize\":3221225472}," +
                "{\"physicalPoolID\":2,\"redundanceAndPlaceMentPolicy\":{\"copysetNum\":300,\"replicaNum\":3,\"zoneNum\":3},\"logicalPoolID\":2,\"usedSize\":123456789,\"quota\":0,\"createTime\":1735875794,\"type\":0,\"rawWalUsedSize\":0,\"allocateStatus\":0,\"rawUsedSize\":123456789,\"physicalPoolName\":\"pool2\",\"capacity\":579933831168,\"logicalPoolName\":\"lpool2\",\"userPolicy\":\"eyJwb2xpY3kiIDogMX0=\",\"allocatedSize\":987654321}]}"
        assert data == null

        env.afterSimulator(ZbsPrimaryStorageMdsBase.PING_PATH) { rsp, HttpEntity<String> e ->
            def cmd = JSONObjectUtil.toObject(e.body, ZbsPrimaryStorageMdsBase.PingCmd.class)
            if (cmd.addr.equals("127.0.1.1")) {
                rsp.success = false
                rsp.error = "on purpose"
            }

            return rsp
        }

        env.afterSimulator(ZbsPrimaryStorageMdsBase.SYNC_METADATA_PATH) { ZbsPrimaryStorageMdsBase.SyncMetadataRsp rsp, HttpEntity<String> e ->
            ZbsPrimaryStorageMdsBase.PingCmd cmd = JSONObjectUtil.toObject(e.body, ZbsPrimaryStorageMdsBase.PingCmd.class)
            if (cmd.getAddr().equals("127.0.1.1")) {
                rsp.setSuccess(false)
                rsp.setError("on purpose")
            }

            return rsp
        }

        retryInSecs {
            assert count == 1
        }

        addonInfo = Q.New(ExternalPrimaryStorageVO.class).select(ExternalPrimaryStorageVO_.addonInfo).eq(ExternalPrimaryStorageVO_.uuid, ps.uuid).findValue()

        assert addonInfo == "{\"clusterInfo\":{\"uuid\":\"123456789\",\"version\":\"1.6.1-for-test\"}," +
                "\"mdsInfos\":[{\"username\":\"root\",\"port\":22,\"addr\":\"127.0.1.1\",\"externalAddr\":\"127.0.0.1\",\"status\":\"Disconnected\"}," +
                "{\"username\":\"root\",\"port\":22,\"addr\":\"127.0.1.2\",\"externalAddr\":\"127.0.0.1\",\"status\":\"Connected\"}," +
                "{\"username\":\"root\",\"port\":22,\"addr\":\"127.0.1.3\",\"externalAddr\":\"127.0.0.1\",\"status\":\"Connected\"}]," +
                "\"logicalPoolInfos\":[{\"physicalPoolID\":1,\"redundanceAndPlaceMentPolicy\":{\"copysetNum\":300,\"replicaNum\":3,\"zoneNum\":3},\"logicalPoolID\":1,\"usedSize\":322961408,\"quota\":0,\"createTime\":1735875794,\"type\":0,\"rawWalUsedSize\":0,\"allocateStatus\":0,\"rawUsedSize\":968884224,\"physicalPoolName\":\"pool1\",\"capacity\":579933831168,\"logicalPoolName\":\"lpool1\",\"userPolicy\":\"eyJwb2xpY3kiIDogMX0=\",\"allocatedSize\":3221225472}," +
                "{\"physicalPoolID\":2,\"redundanceAndPlaceMentPolicy\":{\"copysetNum\":300,\"replicaNum\":3,\"zoneNum\":3},\"logicalPoolID\":2,\"usedSize\":123456789,\"quota\":0,\"createTime\":1735875794,\"type\":0,\"rawWalUsedSize\":0,\"allocateStatus\":0,\"rawUsedSize\":123456789,\"physicalPoolName\":\"pool2\",\"capacity\":579933831168,\"logicalPoolName\":\"lpool2\",\"userPolicy\":\"eyJwb2xpY3kiIDogMX0=\",\"allocatedSize\":987654321}]}"

        assert Q.New(ExternalPrimaryStorageVO.class).select(ExternalPrimaryStorageVO_.status).eq(ExternalPrimaryStorageVO_.uuid, ps.uuid).findValue() == PrimaryStorageStatus.Connected
        assert data.uuid == ps.uuid

        env.afterSimulator(ZbsPrimaryStorageMdsBase.PING_PATH) { rsp, HttpEntity<String> e ->
            def cmd = JSONObjectUtil.toObject(e.body, ZbsPrimaryStorageMdsBase.PingCmd.class)

            if (cmd.addr.equals("127.0.1.1")) {
                rsp.success = false
                rsp.error = "on purpose"
            } else if (cmd.addr.equals("127.0.1.2")) {
                rsp.success = false
                rsp.error = "on purpose"
            } else if (cmd.addr.equals("127.0.1.3")) {
                rsp.success = false
                rsp.error = "on purpose"
            }

            return rsp
        }

        env.afterSimulator(ZbsPrimaryStorageMdsBase.SYNC_METADATA_PATH) { ZbsPrimaryStorageMdsBase.SyncMetadataRsp rsp, HttpEntity<String> e ->
            ZbsPrimaryStorageMdsBase.PingCmd cmd = JSONObjectUtil.toObject(e.body, ZbsPrimaryStorageMdsBase.PingCmd.class)
            if (cmd.getAddr().equals("127.0.1.1")) {
                rsp.setSuccess(false)
                rsp.setError("on purpose")
            } else if (cmd.getAddr().equals("127.0.1.2")) {
                rsp.setSuccess(false)
                rsp.setError("on purpose")
            } else if (cmd.getAddr().equals("127.0.1.3")) {
                rsp.setSuccess(false)
                rsp.setError("on purpose")
            }

            return rsp
        }

        retryInSecs {
            assert count == 2
        }

        addonInfo = Q.New(ExternalPrimaryStorageVO.class).select(ExternalPrimaryStorageVO_.addonInfo).eq(ExternalPrimaryStorageVO_.uuid, ps.uuid).findValue()

        assert addonInfo == "{\"clusterInfo\":{\"uuid\":\"123456789\",\"version\":\"1.6.1-for-test\"}," +
                "\"mdsInfos\":[{\"username\":\"root\",\"port\":22,\"addr\":\"127.0.1.1\",\"externalAddr\":\"127.0.0.1\",\"status\":\"Disconnected\"}," +
                "{\"username\":\"root\",\"port\":22,\"addr\":\"127.0.1.2\",\"externalAddr\":\"127.0.0.1\",\"status\":\"Disconnected\"}," +
                "{\"username\":\"root\",\"port\":22,\"addr\":\"127.0.1.3\",\"externalAddr\":\"127.0.0.1\",\"status\":\"Disconnected\"}]," +
                "\"logicalPoolInfos\":[{\"physicalPoolID\":1,\"redundanceAndPlaceMentPolicy\":{\"copysetNum\":300,\"replicaNum\":3,\"zoneNum\":3},\"logicalPoolID\":1,\"usedSize\":322961408,\"quota\":0,\"createTime\":1735875794,\"type\":0,\"rawWalUsedSize\":0,\"allocateStatus\":0,\"rawUsedSize\":968884224,\"physicalPoolName\":\"pool1\",\"capacity\":579933831168,\"logicalPoolName\":\"lpool1\",\"userPolicy\":\"eyJwb2xpY3kiIDogMX0=\",\"allocatedSize\":3221225472}," +
                "{\"physicalPoolID\":2,\"redundanceAndPlaceMentPolicy\":{\"copysetNum\":300,\"replicaNum\":3,\"zoneNum\":3},\"logicalPoolID\":2,\"usedSize\":123456789,\"quota\":0,\"createTime\":1735875794,\"type\":0,\"rawWalUsedSize\":0,\"allocateStatus\":0,\"rawUsedSize\":123456789,\"physicalPoolName\":\"pool2\",\"capacity\":579933831168,\"logicalPoolName\":\"lpool2\",\"userPolicy\":\"eyJwb2xpY3kiIDogMX0=\",\"allocatedSize\":987654321}]}"

        retryInSecs {
            assert Q.New(ExternalPrimaryStorageVO.class).select(ExternalPrimaryStorageVO_.status).eq(ExternalPrimaryStorageVO_.uuid, ps.uuid).findValue() == PrimaryStorageStatus.Disconnected
        }
        assert data.uuid == ps.uuid

        env.cleanAfterSimulatorHandlers()

        retryInSecs {
            assert count >= 3
        }

        Q.New(ExternalPrimaryStorageVO.class).select(ExternalPrimaryStorageVO_.status).eq(ExternalPrimaryStorageVO_.uuid, ps.uuid).findValue() == PrimaryStorageStatus.Connected

        PrimaryStorageGlobalConfig.PING_INTERVAL.resetValue()
    }

    void testDataVolumeLifecycle() {
        long usedCapPoolBefore = getUsedCapacity("lpool2")
        long usedCapPsBefore = getUsedCapacity()
        vol = createDataVolume {
            name = "test"
            diskOfferingUuid = diskOffering.uuid
            primaryStorageUuid = ps.uuid
            systemTags = [ExternalPrimaryStorageSystemTags.REQUIRED_INSTALL_URL.instantiateTag(
                    Collections.singletonMap(ExternalPrimaryStorageSystemTags.REQUIRED_INSTALL_URL_TOKEN, "zbs://lpool2"))]

        } as VolumeInventory
        assert getUsedCapacity("lpool2") == usedCapPoolBefore + vol.size
        assert getUsedCapacity() == usedCapPsBefore + vol.size

        assert vol.installPath.startsWith("zbs://lpool2")
        deleteVolume(vol.uuid)

        retryInSecs {
            assert getUsedCapacity("lpool2") == usedCapPoolBefore
            assert getUsedCapacity() == usedCapPsBefore
        }
    }

    void collectPoolCapacity(List<LogicalPoolInfo> pools) {
        env.afterSimulator(ZbsStorageController.GET_CAPACITY_PATH) { rsp, HttpEntity<String> e ->
            rsp.logicalPoolInfos = pools
            return rsp
        }
        syncPrimaryStorageCapacity {
            primaryStorageUuid = ps.uuid
        }
    }

    void testAllocationUsesCollectedCapacity() {
        def controller = bean(ExternalPrimaryStorageFactory.class).getControllerSvc(ps.uuid) as ZbsStorageController
        def availablePool = new LogicalPoolInfo(logicalPoolName: "lpool1", physicalPoolName: "pool1",
                capacity: 321153662976L, usedSize: 12582912L)
        def fullPool = new LogicalPoolInfo(logicalPoolName: "lpool1", physicalPoolName: "pool1",
                capacity: 321153662976L, usedSize: 321153662976L)
        String original = Q.New(ExternalPrimaryStorageVO.class).select(ExternalPrimaryStorageVO_.addonInfo)
                .eq(ExternalPrimaryStorageVO_.uuid, ps.uuid).findValue()
        def cachedAvailable = JSONObjectUtil.toObject(original, AddonInfo.class)
        cachedAvailable.logicalPoolInfos = [availablePool]
        try {
            [[], [fullPool]].each { stalePools ->
                collectPoolCapacity([availablePool])
                String collected = Q.New(ExternalPrimaryStorageVO.class).select(ExternalPrimaryStorageVO_.addonInfo)
                        .eq(ExternalPrimaryStorageVO_.uuid, ps.uuid).findValue()
                def stale = JSONObjectUtil.toObject(collected, AddonInfo.class)
                stale.logicalPoolInfos = stalePools
                controller.syncAddonInfo(JSONObjectUtil.toJsonString(stale))

                def action = new CreateDataVolumeAction()
                action.name = "volume-with-stale-pool-cache"
                action.diskOfferingUuid = diskOffering.uuid
                action.primaryStorageUuid = ps.uuid
                action.sessionId = adminSession()
                def result = action.call()
                assert result.error == null :
                        "Committed pool capacity must allow creation despite stale pools=${stalePools}: " +
                                JSONObjectUtil.toJsonString(result.error)
                VolumeInventory volume = result.value.inventory
                assert volume.installPath.startsWith("zbs://lpool1/") :
                        "Volume must use configured pool lpool1: actualPath=${volume.installPath}"
                deleteVolume(volume.uuid)
            }

            def allocation = new AllocateSpaceSpec(size: 12682240L)
            def unrelatedPool = new LogicalPoolInfo(logicalPoolName: "other", physicalPoolName: "other",
                    capacity: availablePool.capacity)
            [0L, allocation.size, allocation.size + 1].each { freeBytes ->
                def pool = new LogicalPoolInfo(logicalPoolName: "lpool1", physicalPoolName: "pool1",
                        capacity: freeBytes)
                collectPoolCapacity([pool, unrelatedPool])
                controller.syncAddonInfo(JSONObjectUtil.toJsonString(cachedAvailable))
                if (freeBytes > allocation.size) {
                    String path = controller.allocateSpace(allocation)
                    assert path == "zbs://lpool1" : "Allocation must select configured pool: actualPath=${path}"
                } else {
                    assertAllocationFails(controller, allocation)
                }
            }

            def secondPool = new LogicalPoolInfo(logicalPoolName: "lpool2", physicalPoolName: "pool2",
                    capacity: 321153662976L)
            collectPoolCapacity([availablePool, secondPool])
            [[fullPool], []].each { refreshedPools ->
                env.afterSimulator(ZbsStorageController.GET_CAPACITY_PATH) { rsp, HttpEntity<String> e ->
                    def cmd = JSONObjectUtil.toObject(e.body, ZbsStorageController.GetCapacityCmd.class)
                    assert cmd.logicalPoolNames == ["lpool1"]
                    rsp.logicalPoolInfos = refreshedPools
                    return rsp
                }
                AtomicBoolean completed = new AtomicBoolean(false)
                controller.getCapacity(["zbs://lpool1"], new ReturnValueCompletion<StorageCapacity>(null) {
                    @Override
                    void success(StorageCapacity capacity) {
                        completed.set(true)
                    }

                    @Override
                    void fail(ErrorCode errorCode) {
                        assert false : "partial capacity refresh failed: ${errorCode}"
                    }
                })
                retryInSecs { assert completed.get() }
                assert controller.allocateSpace(new AllocateSpaceSpec(size: allocation.size,
                        requiredUrl: "zbs://lpool2")) == "zbs://lpool2" :
                        "refreshing lpool1 must retain collected capacity for lpool2"
                assertAllocationFails(controller, new AllocateSpaceSpec(size: allocation.size,
                        requiredUrl: "zbs://lpool1"))
            }

            collectPoolCapacity([])
            controller.syncAddonInfo(JSONObjectUtil.toJsonString(cachedAvailable))
            assertAllocationFails(controller, allocation)
        } finally {
            env.cleanAfterSimulatorHandlers()
            controller.syncAddonInfo(original)
            reconnectPrimaryStorage {
                uuid = ps.uuid
            }
            retryInSecs {
                assert getUsedCapacity() == 0
                assert getUsedCapacity("lpool1") == 0
                assert getUsedCapacity("lpool2") == 0
            }
            def capacity = Q.New(PrimaryStorageCapacityVO.class).eq(PrimaryStorageCapacityVO_.uuid, ps.uuid).find()
            assert capacity.totalCapacity > 0 : "Fixture total capacity was not restored: ${capacity.totalCapacity}"
            assert capacity.availableCapacity > diskOffering.diskSize :
                    "Fixture available capacity must allow subsequent volumes: actual=${capacity.availableCapacity}"
        }
    }

    void assertAllocationFails(ZbsStorageController controller, AllocateSpaceSpec allocation) {
        expect(OperationFailureException.class) {
            try {
                controller.allocateSpace(allocation)
            } catch (OperationFailureException error) {
                assert error.errorCode.globalErrorCode == "ORG_ZSTACK_STORAGE_ZBS_10017" :
                        "Collected pool must reject size=${allocation.size} with ORG_ZSTACK_STORAGE_ZBS_10017: " +
                                "actual=${error.errorCode}"
                throw error
            }
        }
    }

    void testAllocationPreservesPendingConnectionState() {
        def vo = Q.New(ExternalPrimaryStorageVO.class).eq(ExternalPrimaryStorageVO_.uuid, ps.uuid).find()
        def controller = new ZbsStorageController(vo)
        def pending = JSONObjectUtil.toObject(vo.addonInfo, AddonInfo.class)
        pending.clusterInfo.uuid = "pending-cluster"
        pending.mdsInfos[0].addr = "127.0.9.1"
        pending.logicalPoolInfos = []
        def pendingConfig = JSONObjectUtil.toObject(vo.config, Config.class)
        pendingConfig.pools = [new Config.Pool("pending-pool", "pending")]
        def published = new CountDownLatch(1)
        def allocated = new CountDownLatch(1)
        def executor = Executors.newFixedThreadPool(2)
        try {
            def connection = executor.submit({
                controller.syncConfig(JSONObjectUtil.toJsonString(pendingConfig))
                controller.syncAddonInfo(JSONObjectUtil.toJsonString(pending))
                def cachedConfig = controller.config
                def cachedAddonInfo = controller.addonInfo
                published.countDown()
                assert allocated.await(30, TimeUnit.SECONDS) : "Allocation did not finish with pending connection state"
                assert controller.config.is(cachedConfig) : "Allocation replaced pending connection config reference"
                assert controller.addonInfo.is(cachedAddonInfo) : "Allocation replaced pending addonInfo reference"
                assert controller.addonInfo.clusterInfo.uuid == "pending-cluster" :
                        "Allocation replaced pending cluster: actual=${controller.addonInfo.clusterInfo.uuid}"
                assert controller.addonInfo.mdsInfos[0].addr == "127.0.9.1" :
                        "Allocation replaced pending MDS: actual=${controller.addonInfo.mdsInfos[0].addr}"
                assert controller.addonInfo.logicalPoolInfos.empty :
                        "Allocation populated pending connection pools: actual=${controller.addonInfo.logicalPoolInfos}"
            } as Runnable)
            def allocation = executor.submit({
                try {
                    assert published.await(30, TimeUnit.SECONDS) : "Connection state was not published"
                    String path = controller.allocateSpace(
                            new AllocateSpaceSpec(size: 12682240L, requiredUrl: "zbs://lpool1"))
                    assert path == "zbs://lpool1" : "Allocation must use database pool: actualPath=${path}"
                } finally {
                    allocated.countDown()
                }
            } as Runnable)
            allocation.get(40, TimeUnit.SECONDS)
            connection.get(40, TimeUnit.SECONDS)
        } finally {
            executor.shutdownNow()
        }
    }

    void testDeleteVolumeTriesNextMdsAfterSyncFailure() {
        AtomicInteger getVolumeClientsCallCount = new AtomicInteger(0)
        List<String> getVolumeClientsMds = Collections.synchronizedList(new ArrayList<>())
        env.simulator(ZbsStorageController.GET_VOLUME_CLIENTS_PATH) { HttpEntity<String> e, EnvSpec spec ->
            def cmd = JSONObjectUtil.toObject(e.body, ZbsStorageController.GetVolumeClientsCmd.class)
            getVolumeClientsMds.add(cmd.addr)
            if (getVolumeClientsCallCount.incrementAndGet() == 1) {
                throw new OperationFailureException(new ErrorCode("TEST.1000", "test error", "simulated MDS network failure"))
            }

            return new ZbsStorageController.GetVolumeClientsRsp()
        }

        VolumeInventory volume = createDataVolume {
            name = "delete-after-mds-sync-failure"
            diskOfferingUuid = diskOffering.uuid
            primaryStorageUuid = ps.uuid
        } as VolumeInventory

        deleteVolume(volume.uuid)

        assert getVolumeClientsCallCount.get() == 2 :
                "deleteVolume expunge should retry GET_VOLUME_CLIENTS on next MDS after sync failure: expectedCalls=2 actualCalls=${getVolumeClientsCallCount.get()} mds=${getVolumeClientsMds}"
        assert getVolumeClientsMds.toSet().size() == 2 :
                "deleteVolume expunge should use two different MDS nodes after first sync failure: expectedDistinctMds=2 actualMds=${getVolumeClientsMds}"

        env.cleanSimulatorHandlers()
    }

    void testNegativeScenario() {
        expect(AssertionError.class) {
            addExternalPrimaryStorage {
                zoneUuid = zone.uuid
                name = "zbs-2"
                identity = "zbs"
                defaultOutputProtocol = "CBD"
                config = "{\"mdsUrls\":[\"root:password@127.0.2.1\",\"root:password@127.0.2.2\",\"root:password@127.0.2.3\"],\"logicalPoolName\":\"lpo/ol1\"}"
                url = ""
            }
        }

        env.simulator(ZbsPrimaryStorageMdsBase.ECHO_PATH) { HttpEntity<String> entity, EnvSpec spec ->
            throw new HttpError(404, "on purpose")
        }

        expect(AssertionError.class) {
            addExternalPrimaryStorage {
                zoneUuid = zone.uuid
                name = "zbs-2"
                identity = "zbs"
                defaultOutputProtocol = "CBD"
                config = "{\"mdsUrls\":[\"root:password@127.0.2.1\",\"root:password@127.0.2.2\",\"root:password@127.0.2.3\"],\"logicalPoolName\":\"lpool1\"}"
                url = ""
            }
        }

        env.simulator(ZbsPrimaryStorageMdsBase.ECHO_PATH) { HttpEntity<String> entity, EnvSpec spec ->
            return [:]
        }

        expect(AssertionError.class) {
            addExternalPrimaryStorage {
                zoneUuid = zone.uuid
                name = "zbs-2"
                identity = "zbs"
                defaultOutputProtocol = "CBD"
                config = "{\"mdsUrls\":[\"root:password@127.0.2.1\",\"root:password@127.0.2.2\",\"root:password@127.0.2.3\"],\"logicalPoolName\":\"lpool1\"}"
                url = ""
            }
        }

        env.simulator(ZbsPrimaryStorageMdsBase.ECHO_PATH) { HttpEntity<String> entity, EnvSpec spec ->
            return [:]
        }

        env.simulator(ZbsStorageController.GET_CAPACITY_PATH) { HttpEntity<String> e, EnvSpec spec ->
            def rsp = new ZbsStorageController.GetCapacityRsp()
            rsp.setSuccess(false)
            rsp.setError("failed to GET_CAPACITY on purpose")
            return rsp
        }

        expect(AssertionError.class) {
            addExternalPrimaryStorage {
                zoneUuid = zone.uuid
                name = "zbs-2"
                identity = "zbs"
                defaultOutputProtocol = "CBD"
                config = "{\"mdsUrls\":[\"root:password@127.0.2.1\",\"root:password@127.0.2.2\",\"root:password@127.0.2.3\"],\"logicalPoolName\":\"lpool1\"}"
                url = ""
            }
        }
    }

    void testAddExternalPrimaryStorageWithMalformedJsonRejectedByInterceptor() {
        long extPsCountBefore = Q.New(ExternalPrimaryStorageVO.class).count()
        long primaryStorageCountBefore = Q.New(PrimaryStorageVO.class).count()
        long protocolRefCountBefore = Q.New(PrimaryStorageOutputProtocolRefVO.class).count()

        expect(AssertionError.class) {
            addExternalPrimaryStorage {
                zoneUuid = zone.uuid
                name = "zbs-bad-json"
                identity = "zbs"
                defaultOutputProtocol = "CBD"
                config = "{this is not valid json"
                url = ""
            }
        }

        long extPsCountAfter = Q.New(ExternalPrimaryStorageVO.class).count()
        long primaryStorageCountAfter = Q.New(PrimaryStorageVO.class).count()
        long protocolRefCountAfter = Q.New(PrimaryStorageOutputProtocolRefVO.class).count()
        assert extPsCountAfter == extPsCountBefore : \
                "ExternalPrimaryStorageVO leaked despite marshal-time JSON rejection: " +
                "before=${extPsCountBefore} after=${extPsCountAfter}"
        assert primaryStorageCountAfter == primaryStorageCountBefore : \
                "PrimaryStorageVO leaked despite marshal-time JSON rejection: " +
                "before=${primaryStorageCountBefore} after=${primaryStorageCountAfter}"
        assert protocolRefCountAfter == protocolRefCountBefore : \
                "PrimaryStorageOutputProtocolRefVO leaked despite marshal-time JSON rejection: " +
                "before=${protocolRefCountBefore} after=${protocolRefCountAfter}"
        boolean stalePsByName = Q.New(ExternalPrimaryStorageVO.class)
                .eq(ExternalPrimaryStorageVO_.name, "zbs-bad-json")
                .isExists()
        assert !stalePsByName : "stale ExternalPrimaryStorageVO[name=zbs-bad-json] reached DB despite interceptor rejection"

        def psList = queryPrimaryStorage {} as List
        assert psList != null : "queryPrimaryStorage threw / returned null after attempted bad-JSON Add"
    }

    void testDataVolumeNegativeScenario() {
        env.simulator(ZbsStorageController.CREATE_VOLUME_PATH) { HttpEntity<String> e, EnvSpec spec ->
            def rsp = new ZbsStorageController.CreateVolumeRsp()
            rsp.setSuccess(false)
            rsp.setError("failed to CREATE_VOLUME on purpose")
            return rsp
        }

        expect(AssertionError.class) {
            vol2 = createDataVolume {
                name = "test-2"
                diskOfferingUuid = diskOffering.uuid
                primaryStorageUuid = ps.uuid
            } as VolumeInventory
        }

        def actualSize = SizeUnit.GIGABYTE.toByte(1)

        env.simulator(ZbsStorageController.CREATE_VOLUME_PATH) { HttpEntity<String> e, EnvSpec spec ->
            def rsp = new ZbsStorageController.CreateVolumeRsp()
            rsp.size = actualSize
            rsp.actualSize = actualSize
            rsp.installPath = "cbd:pool1/lpool1/test2"
            return rsp
        }

        vol2 = createDataVolume {
            name = "test-2"
            diskOfferingUuid = diskOffering.uuid
            primaryStorageUuid = ps.uuid
        } as VolumeInventory

        env.simulator(ZbsStorageController.DELETE_VOLUME_PATH) { HttpEntity<String> e, EnvSpec spec ->
            def rsp = new ZbsStorageController.DeleteVolumeRsp()
            rsp.setSuccess(false)
            rsp.setError("failed to DELETE_VOLUME on purpose")
            return rsp
        }

        expect(AssertionError.class) {
            deleteVolume(vol2.uuid)
        }
    }

    void testDecodeMdsUriWithSpecialPassword() {
        def specialPassword = "password123-`=[];,./~!@#\$%^&*()_+|{}:<>?"
        def mdsUri = "root:${specialPassword}@127.0.2.1"
        MdsUri uri = new MdsUri(mdsUri);
        assert uri.password == specialPassword
    }

    void testZbsMdsUriAndAgentUrlSupportIpv6() {
        def ipv6Uri = new MdsUri("root:password@[2001:db8::10]:2222/?mdsPort=7777")
        assert ipv6Uri.hostname == "2001:db8::10"
        assert ipv6Uri.sshPort == 2222
        assert ipv6Uri.mdsPort == 7777
        assert ZbsAgentUrl.primaryStorageUrl(ipv6Uri.hostname, ZbsPrimaryStorageMdsBase.PING_PATH) ==
                "http://[2001:db8::10]:${ZbsGlobalProperty.PRIMARY_STORAGE_AGENT_PORT}${ZbsPrimaryStorageMdsBase.PING_PATH}"

        def ipv4Uri = new MdsUri("root:password@172.24.249.182:2222/?mdsPort=7777")
        assert ipv4Uri.hostname == "172.24.249.182"
        assert ZbsAgentUrl.primaryStorageUrl(ipv4Uri.hostname, ZbsPrimaryStorageMdsBase.PING_PATH) ==
                "http://172.24.249.182:${ZbsGlobalProperty.PRIMARY_STORAGE_AGENT_PORT}${ZbsPrimaryStorageMdsBase.PING_PATH}"

        def endpoints = [
                "http://172.24.249.182:7763${ZbsPrimaryStorageMdsBase.PING_PATH}",
                ZbsAgentUrl.primaryStorageUrl(ipv6Uri.hostname, ZbsPrimaryStorageMdsBase.PING_PATH)
        ]
        String ipv6PingUrl = "http://[2001:db8::10]:${ZbsGlobalProperty.PRIMARY_STORAGE_AGENT_PORT}${ZbsPrimaryStorageMdsBase.PING_PATH}"
        assert endpoints.contains(ipv6PingUrl)

        String oldRootPath = ZbsGlobalProperty.PRIMARY_STORAGE_AGENT_URL_ROOT_PATH
        try {
            ZbsGlobalProperty.PRIMARY_STORAGE_AGENT_URL_ROOT_PATH = "zstack"
            assert ZbsAgentUrl.primaryStorageUrl(ipv6Uri.hostname, ZbsPrimaryStorageMdsBase.PING_PATH) ==
                    "http://[2001:db8::10]:${ZbsGlobalProperty.PRIMARY_STORAGE_AGENT_PORT}/zstack${ZbsPrimaryStorageMdsBase.PING_PATH}"
        } finally {
            ZbsGlobalProperty.PRIMARY_STORAGE_AGENT_URL_ROOT_PATH = oldRootPath
        }
    }

    void testMdsReconnectAfterMaximumPingFailures() {
        env.cleanSimulatorAndMessageHandlers()
        Integer originalPingInterval = PrimaryStorageGlobalConfig.PING_INTERVAL.value().toInteger()
        PrimaryStorageGlobalConfig.PING_INTERVAL.updateValue(1)
        final String dbVersion = dbf.getDbVersion()
        final Integer MDS_PING_RETRY_PER_CYCLE = ZbsConstants.MDS_PING_RETRY_PER_CYCLE
        final Integer MDS_PING_FAIL_CYCLE_THRESHOLD = ZbsConstants.MDS_PING_FAIL_CYCLE_THRESHOLD
        AtomicInteger pingFailureCount = new AtomicInteger(0)
        Boolean reconnectTriggered = false

        env.simulator(ZbsPrimaryStorageMdsBase.PING_PATH) { HttpEntity<String> e, EnvSpec spec ->
            ZbsPrimaryStorageMdsBase.PingCmd cmd = JSONObjectUtil.toObject(e.body, ZbsPrimaryStorageMdsBase.PingCmd.class)
            ZbsPrimaryStorageMdsBase.PingRsp rsp = new ZbsPrimaryStorageMdsBase.PingRsp()
            if (cmd.getAddr().equals("127.0.1.1") && !reconnectTriggered) {
                rsp.success = false
                rsp.error = "Mds ping failed on purpose"
                pingFailureCount.incrementAndGet()
                return rsp
            }
            rsp.setAgentVersion(dbVersion)
            return rsp

        }

        env.simulator(ZbsPrimaryStorageMdsBase.SYNC_METADATA_PATH) { HttpEntity<String> e, EnvSpec spec ->
            ZbsPrimaryStorageMdsBase.SyncMetadataCmd cmd = JSONObjectUtil.toObject(e.body, ZbsPrimaryStorageMdsBase.SyncMetadataCmd.class)
            ZbsPrimaryStorageMdsBase.SyncMetadataRsp rsp = new ZbsPrimaryStorageMdsBase.SyncMetadataRsp()
            rsp.setExternalAddr(cmd.getAddr())
            if (cmd.getAddr().equals("127.0.1.1") && pingFailureCount.intValue().equals(MDS_PING_RETRY_PER_CYCLE * MDS_PING_FAIL_CYCLE_THRESHOLD)) {
                reconnectTriggered = true
            }
            return rsp
        }

        sleep((MDS_PING_RETRY_PER_CYCLE * MDS_PING_FAIL_CYCLE_THRESHOLD + 1) * 1000 + 500)
        retryInSecs {
            assert reconnectTriggered
        }
        retryInSecs {
            AddonInfo addonInfo = JSONObjectUtil.toObject(
                    Q.New(ExternalPrimaryStorageVO.class)
                            .select(ExternalPrimaryStorageVO_.addonInfo)
                            .eq(ExternalPrimaryStorageVO_.uuid, ps.uuid)
                            .findValue()
                            .toString(),
                    AddonInfo.class
            )
            assert MdsStatus.Connected.equals(addonInfo.getMdsInfos().find { it.addr.equals("127.0.1.1") }.getStatus())
        }

        PrimaryStorageGlobalConfig.PING_INTERVAL.updateValue(originalPingInterval)
        env.cleanAfterSimulatorHandlers()
    }

    void testGetBackingChainNormalizesCbdParentUri() {
        String childSnapPath = "zbs://lpool1/volume_child@snapshot_s1"
        String parentZbsPath = "zbs://lpool1/volume_parent"
        String parentCbdPath = "cbd:pool1/lpool1/volume_parent"

        env.simulator(ZbsStorageController.QUERY_VOLUME_PATH) { HttpEntity<String> e, EnvSpec spec ->
            def cmd = JSONObjectUtil.toObject(e.body, ZbsStorageController.QueryVolumeCmd.class)
            def rsp = new ZbsStorageController.QueryVolumeRsp()
            rsp.size = SizeUnit.GIGABYTE.toByte(8)
            rsp.actualSize = SizeUnit.MEGABYTE.toByte(1)
            if (cmd.path.contains("volume_child")) {
                rsp.parentUri = parentCbdPath
            } else {
                rsp.parentUri = null
            }
            return rsp
        }

        CloudBus bus = bean(CloudBus.class)
        GetVolumeBackingChainFromPrimaryStorageMsg msg = new GetVolumeBackingChainFromPrimaryStorageMsg()
        msg.setPrimaryStorageUuid(ps.uuid)
        msg.setVolumeUuid(childSnapPath)
        msg.setRootInstallPaths([childSnapPath])
        bus.makeTargetServiceIdByResourceUuid(msg, PrimaryStorageConstant.SERVICE_ID, ps.uuid)
        MessageReply reply = bus.call(msg)

        assert reply.isSuccess() : "backing chain walk must not fail on cbd-form parentUri: ${reply.error}"
        GetVolumeBackingChainFromPrimaryStorageReply r = reply as GetVolumeBackingChainFromPrimaryStorageReply
        List<String> chain = r.getBackingChainInstallPath(childSnapPath)
        assert chain != null && chain.contains(parentZbsPath) :
                "parent must be resolved as a zbs:// path, got ${chain}"

        env.cleanSimulatorHandlers()
    }

    void testBatchStatsNormalizesCbdInstallPath() {
        String volUuid = "vol85707batch"
        String zbsPath = "zbs://lpool1/volume_batch"
        long usedSize = SizeUnit.MEGABYTE.toByte(7)

        env.simulator(ZbsStorageController.BATCH_QUERY_VOLUME_PATH) { HttpEntity<String> e, EnvSpec spec ->
            def cmd = JSONObjectUtil.toObject(e.body, ZbsStorageController.BatchQueryVolumeCmd.class)
            def rsp = new ZbsStorageController.BatchQueryVolumeRsp()
            Map<String, Map<String, Long>> volumes = new HashMap<>()
            cmd.installPaths.each { cbd ->
                volumes.put(cbd, ["length": SizeUnit.GIGABYTE.toByte(8), "usedSize": usedSize])
            }
            rsp.setVolumes(volumes)
            return rsp
        }

        CloudBus bus = bean(CloudBus.class)
        BatchSyncVolumeSizeOnPrimaryStorageMsg msg = new BatchSyncVolumeSizeOnPrimaryStorageMsg()
        msg.setPrimaryStorageUuid(ps.uuid)
        msg.setVolumeUuidInstallPaths([(volUuid): zbsPath])
        bus.makeTargetServiceIdByResourceUuid(msg, PrimaryStorageConstant.SERVICE_ID, ps.uuid)
        MessageReply reply = bus.call(msg)

        assert reply.isSuccess() : "batch size sync must not fail on cbd-form install path: ${reply.error}"
        BatchSyncVolumeSizeOnPrimaryStorageReply r = reply as BatchSyncVolumeSizeOnPrimaryStorageReply
        assert r.actualSizes.get(volUuid) == usedSize :
                "actualSize must map back to uuid via zbs:// install path, got ${r.actualSizes}"

        env.cleanSimulatorHandlers()
    }

    void deleteVolume(String volUuid) {
        deleteDataVolume {
            uuid = volUuid
        }

        expungeDataVolume {
            uuid = volUuid
        }
    }

    long getUsedCapacity(String poolName) {
        ExternalPrimaryStorageSpaceVO spaceVO = Q.New(ExternalPrimaryStorageSpaceVO.class)
                .eq(ExternalPrimaryStorageSpaceVO_.primaryStorageUuid, ps.uuid)
                .eq(ExternalPrimaryStorageSpaceVO_.locationUrl, "zbs://" + poolName)
                .find()

        return spaceVO.totalCapacity - spaceVO.availableCapacity
    }

    long getUsedCapacity() {
        PrimaryStorageCapacityVO cap = Q.New(PrimaryStorageCapacityVO.class)
                .eq(PrimaryStorageCapacityVO_.uuid, ps.uuid)
                .find()

        return cap.totalCapacity - cap.availableCapacity
    }
}
