package org.zstack.test.integration.storage.primary.local

import org.springframework.context.support.StaticApplicationContext
import org.springframework.http.HttpEntity
import org.zstack.core.cloudbus.EventCallback
import org.zstack.core.cloudbus.EventFacade
import org.zstack.core.db.DatabaseFacade
import org.zstack.core.db.Q
import org.zstack.core.db.SQL
import org.zstack.core.plugin.DeclaredCheck
import org.zstack.core.plugin.LoadedFeaturePlugin
import org.zstack.header.identity.AccountConstant
import org.zstack.header.identity.SharedResourceVO
import org.zstack.header.image.ImagePlatform
import org.zstack.header.plugin.contract.CheckDecider
import org.zstack.header.vm.VmCanonicalEvents
import org.zstack.header.vm.VmInstanceConstant
import org.zstack.header.vm.VmInstanceState
import org.zstack.header.vm.VmInstanceVO
import org.zstack.header.vm.VmInstanceVO_
import org.zstack.kvm.KVMAgentCommands
import org.zstack.kvm.KVMConstant
import org.zstack.kvm.KVMSecurityGroupBackend
import org.zstack.sdk.*
import org.zstack.storage.primary.local.LocalStorageKvmBackend
import org.zstack.storage.primary.local.LocalStoragePrimaryStorageGlobalConfig
import org.zstack.test.integration.storage.Env
import org.zstack.test.integration.storage.StorageTest
import org.zstack.testlib.EnvSpec
import org.zstack.testlib.SubCase
import org.zstack.utils.gson.JSONObjectUtil

import static org.zstack.utils.clouderrorcode.CloudOperationsErrorCode.ORG_ZSTACK_STORAGE_PRIMARY_LOCAL_10051

/**
 * Created by miao on 17-5-7.
 */
class LiveMigrateVmCase extends SubCase {
    EnvSpec env
    DatabaseFacade dbf
    EventFacade evtf

    @Override
    void clean() {
        env.delete()
    }

    @Override
    void setup() {
        useSpring(StorageTest.springSpec)
    }

    @Override
    void environment() {
        env = Env.localStorageOneVmEnv()
    }

    @Override
    void test() {
        env.create {
            testMigrateNonLinuxVmOnLocalStorageReturnsCause()
            testRejectLiveMigrationWhenDisabled()
            testLiveMigrateVmFailure()
            testLiveMigrateVmWithDataVolume()
            testPackageAllowsTheMigrationOfAnotherPlatform()
            testPausedVmStateAfterMigrate()
            testVmStateChangedEventAfterMigrateFailure()
        }
    }

    void testMigrateNonLinuxVmOnLocalStorageReturnsCause() {
        VmInstanceInventory vm = env.inventoryByName("vm")
        KVMHostInventory host1 = env.inventoryByName("kvm")
        KVMHostInventory host2 = env.inventoryByName("kvm1")
        String srcHostUuid = Q.New(VmInstanceVO.class).eq(VmInstanceVO_.uuid, vm.uuid)
                .select(VmInstanceVO_.hostUuid).findValue()
        String dstHostUuid = srcHostUuid == host1.uuid ? host2.uuid : host1.uuid
        String originPlatform = Q.New(VmInstanceVO.class).eq(VmInstanceVO_.uuid, vm.uuid)
                .select(VmInstanceVO_.platform).findValue()
        String originalAllowLiveMigration = LocalStoragePrimaryStorageGlobalConfig.ALLOW_LIVE_MIGRATION.value()

        try {
            LocalStoragePrimaryStorageGlobalConfig.ALLOW_LIVE_MIGRATION.updateValue("true")
            SQL.New(VmInstanceVO.class).eq(VmInstanceVO_.uuid, vm.uuid)
                    .set(VmInstanceVO_.platform, ImagePlatform.Windows.toString())
                    .update()
            expectApiFailure({
                migrateVm {
                    vmInstanceUuid = vm.uuid
                    hostUuid = dstHostUuid
                }
            }) {
                assert delegate.code != null
                assert delegate.globalErrorCode == ORG_ZSTACK_STORAGE_PRIMARY_LOCAL_10051
                assert delegate.details.contains(vm.uuid)
            }
        } finally {
            LocalStoragePrimaryStorageGlobalConfig.ALLOW_LIVE_MIGRATION.updateValue(originalAllowLiveMigration)
            SQL.New(VmInstanceVO.class).eq(VmInstanceVO_.uuid, vm.uuid)
                    .set(VmInstanceVO_.platform, originPlatform)
                    .update()
        }

        VmInstanceVO currentVm = Q.New(VmInstanceVO.class).eq(VmInstanceVO_.uuid, vm.uuid).find()
        assert currentVm.hostUuid == srcHostUuid
        assert currentVm.state == VmInstanceState.Running
    }

    void testRejectLiveMigrationWhenDisabled() {
        dbf = bean(DatabaseFacade.class)
        VmInstanceInventory vm = env.inventoryByName("vm") as VmInstanceInventory
        KVMHostInventory target = env.inventoryByName("kvm1") as KVMHostInventory
        String originalHostUuid = vm.hostUuid
        VmInstanceState originalState = dbf.findByUuid(vm.uuid, VmInstanceVO.class).state
        LocalStoragePrimaryStorageGlobalConfig.ALLOW_LIVE_MIGRATION.updateValue("false")

        int migrateCalls = 0
        env.afterSimulator(KVMConstant.KVM_MIGRATE_VM_PATH) { rsp, HttpEntity<String> e ->
            migrateCalls++
            return rsp
        }

        MigrateVmAction action = new MigrateVmAction()
        action.vmInstanceUuid = vm.uuid
        action.hostUuid = target.uuid
        action.sessionId = adminSession()
        def result = action.call()

        assert result.error != null : "disabled LocalStorage live migration was accepted"
        assert result.error.details.contains("liveMigrationWithStorage.allow")
        assert migrateCalls == 0
        VmInstanceVO actual = dbf.findByUuid(vm.uuid, VmInstanceVO.class)
        assert actual.hostUuid == originalHostUuid
        assert actual.state == originalState
    }

    void testLiveMigrateVmFailure() {
        dbf = bean(DatabaseFacade.class)
        VmInstanceInventory vm1 = (VmInstanceInventory) env.inventoryByName("vm")
        KVMHostInventory host1 = (KVMHostInventory) env.inventoryByName("kvm")
        KVMHostInventory host2 = (KVMHostInventory) env.inventoryByName("kvm1")
        env.simulator(KVMSecurityGroupBackend.SECURITY_GROUP_CLEANUP_UNUSED_RULE_ON_HOST_PATH) {
            return new KVMAgentCommands.CleanupUnusedRulesOnHostResponse()
        }

        assert vm1.hostUuid == host1.uuid
        stopVmInstance {
            uuid = vm1.uuid
        }
        MigrateVmAction action = new MigrateVmAction()
        action.hostUuid = host2.uuid
        action.vmInstanceUuid = vm1.uuid
        action.sessionId = adminSession()
        assert null != action.call().error
    }

    void testLiveMigrateVmWithDataVolume() {
        VmInstanceInventory vm1 = (VmInstanceInventory) env.inventoryByName("vm")

        GetVmCapabilitiesResult capRes = getVmCapabilities {
            uuid = vm1.getUuid()
        } as GetVmCapabilitiesResult

        assert !capRes.capabilities.get(VmInstanceConstant.Capability.LiveMigration.toString()) as Boolean
        assert capRes.capabilities.get(VmInstanceConstant.Capability.VolumeMigration.toString()) as Boolean

        startVmInstance {
            uuid = vm1.uuid
        }
        def invs = queryHost {
        } as List<HostInventory>
        def targetHostUuid = invs.find { i -> i.uuid != vm1.getHostUuid() }.getUuid()

        // default false
        capRes = getVmCapabilities {
            uuid = vm1.getUuid()
        } as GetVmCapabilitiesResult
        assert !capRes.capabilities.get(VmInstanceConstant.Capability.LiveMigration.toString()) as Boolean
        assert !capRes.capabilities.get(VmInstanceConstant.Capability.VolumeMigration.toString()) as Boolean

        // set true
        LocalStoragePrimaryStorageGlobalConfig.ALLOW_LIVE_MIGRATION.updateValue(Boolean.TRUE.toString())
        GetVmCapabilitiesResult capRes2 = getVmCapabilities {
            uuid = vm1.getUuid()
        } as GetVmCapabilitiesResult
        assert capRes2.capabilities.get(VmInstanceConstant.Capability.LiveMigration.toString()) as Boolean

        // record create empty volume cmd
        LocalStorageKvmBackend.CreateEmptyVolumeCmd cmd = null
        env.afterSimulator(LocalStorageKvmBackend.CREATE_EMPTY_VOLUME_PATH) {
            LocalStorageKvmBackend.CreateEmptyVolumeRsp rsp, HttpEntity<String> e ->
                cmd = JSONObjectUtil.toObject(e.body, LocalStorageKvmBackend.CreateEmptyVolumeCmd.class)
                rsp.success = true
                return rsp
        }

        // share resource, change owner
        AccountInventory account = (AccountInventory) createAccount {
            name = "test"
            password = "test"
        }
        shareResource {
            resourceUuids = Arrays.asList(vm1.getDefaultL3NetworkUuid())
            toPublic = true
        }
        changeResourceOwner {
            resourceUuid = vm1.getUuid()
            accountUuid = account.getUuid()
        }

        // migrate vm
        migrateVm {
            vmInstanceUuid = vm1.getUuid()
            hostUuid = targetHostUuid
        }

        logger.info("XXX: querying vm state")  // to log the timestamp
        List<VmInstanceInventory> qVmInv = queryVmInstance {
            conditions=["uuid=${vm1.getUuid()}".toString()]
        } as List<VmInstanceInventory>

        assert qVmInv[0].state == VmInstanceState.Running.toString()

        // make sure migration success
        retryInSecs {
            VmInstanceVO vmInstanceVO = dbf.findByUuid(vm1.getUuid(), VmInstanceVO.class)
            assert vmInstanceVO.hostUuid == targetHostUuid
        }

        // make sure path keep same
        retryInSecs {
            assert cmd.installUrl.contains(AccountConstant.INITIAL_SYSTEM_ADMIN_UUID)
            assert !cmd.installUrl.contains(account.uuid)
        }

        SQL.New(SharedResourceVO.class).hardDelete()
    }

    void testPackageAllowsTheMigrationOfAnotherPlatform() {
        VmInstanceInventory vm = env.inventoryByName("vm")
        KVMHostInventory host1 = env.inventoryByName("kvm")
        KVMHostInventory host2 = env.inventoryByName("kvm1")
        String source = dbFindByUuid(vm.uuid, VmInstanceVO.class).hostUuid
        String destination = source == host1.uuid ? host2.uuid : host1.uuid
        Closure change = { ImagePlatform platform ->
            SQL.New(VmInstanceVO.class).eq(VmInstanceVO_.uuid, vm.uuid)
                    .set(VmInstanceVO_.platform, platform.toString()).update()
        }
        Closure migrates = {
            GetVmCapabilitiesResult result = getVmCapabilities {
                uuid = vm.uuid
            } as GetVmCapabilitiesResult
            return result.capabilities.get(VmInstanceConstant.Capability.LiveMigration.toString())
        }
        Closure migrate = { String to ->
            migrateVm {
                vmInstanceUuid = vm.uuid
                hostUuid = to
            }
        }
        Closure refused = { String to ->
            expectApiFailure({ migrate(to) }) {
                assert delegate.globalErrorCode == ORG_ZSTACK_STORAGE_PRIMARY_LOCAL_10051
                assert delegate.details == "unable to live migrate vm[uuid:${vm.uuid}] with local storage. Only linux guest is supported. Current platform is [Windows]"
            }
        }

        change(ImagePlatform.Windows)
        assert !migrates()
        refused(destination)

        Map<String, String> facts = [vmUuid: vm.uuid, platform: "Windows"]
        StaticApplicationContext context = new StaticApplicationContext()
        context.beanFactory.registerSingleton("localStorage.liveMigrate.guestPlatform", { Map<String, String> given ->
            return given == facts ? CheckDecider.Decision.ALLOW : CheckDecider.Decision.DEFAULT
        } as CheckDecider)
        LoadedFeaturePlugin plugin = new LoadedFeaturePlugin("sample", getClass().classLoader, [], [:], [], context)
        bean(DeclaredCheck.class).featurePluginLoaded(plugin)
        assert migrates()
        migrate(destination)
        assert dbFindByUuid(vm.uuid, VmInstanceVO.class).hostUuid == destination
        LocalStoragePrimaryStorageGlobalConfig.ALLOW_LIVE_MIGRATION.updateValue("false")
        assert !migrates()
        LocalStoragePrimaryStorageGlobalConfig.ALLOW_LIVE_MIGRATION.updateValue("true")
        bean(DeclaredCheck.class).featurePluginUnloading(plugin)

        assert !migrates()
        refused(source)
        change(ImagePlatform.Linux)
    }

    void testPausedVmStateAfterMigrate() {
        VmInstanceInventory vm = (VmInstanceInventory) env.inventoryByName("vm")
        env.afterSimulator(KVMConstant.KVM_VM_CHECK_STATE) { KVMAgentCommands.CheckVmStateRsp rsp, HttpEntity<String> e ->
            if (rsp.states.containsKey(vm.uuid)) {
                rsp.states.put(vm.uuid, KVMConstant.KvmVmState.Paused.toString())
            }
            return rsp
        }

        vm = migrateVm {
            vmInstanceUuid = vm.getUuid()
        } as VmInstanceInventory
        assert vm.state == KVMConstant.KvmVmState.Paused.toString()
    }

    void testVmStateChangedEventAfterMigrateFailure() {
        evtf = bean(EventFacade.class)
        VmInstanceInventory vm = (VmInstanceInventory) env.inventoryByName("vm")
        env.afterSimulator(KVMConstant.KVM_CHECK_L2NOVLAN_NETWORK_PATH) { HttpEntity<String> e ->
            def rsp = new KVMAgentCommands.AgentResponse()
            rsp.success = false
            return rsp
        }

        def fired = false
        evtf.on(VmCanonicalEvents.VM_FULL_STATE_CHANGED_PATH, new EventCallback() {
            @Override
            protected void run(Map tokens, Object data) {
                VmCanonicalEvents.VmStateChangedData d = (VmCanonicalEvents.VmStateChangedData) data
                if (d.oldState == VmInstanceState.Migrating.toString()) {
                    fired = true
                }
            }
        })

        expect(AssertionError.class) {
            vm = migrateVm {
                vmInstanceUuid = vm.getUuid()
            } as VmInstanceInventory
        }

        retryInSecs {
            assert fired == true
        }
    }
}
