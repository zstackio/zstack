package org.zstack.test.integration.storage.primary.local

import org.zstack.compute.vm.VmGlobalConfig
import org.zstack.core.db.DatabaseFacade
import org.zstack.core.db.SQL
import org.zstack.header.volume.VolumeVO
import org.zstack.header.volume.VolumeVO_
import org.zstack.sdk.HostInventory
import org.zstack.sdk.MigrateVmAction
import org.zstack.sdk.VmInstanceInventory
import org.zstack.storage.primary.local.LocalStorageKvmBackend
import org.zstack.storage.primary.local.LocalStorageKvmMigrateVmFlow
import org.zstack.storage.primary.local.LocalStoragePrimaryStorageGlobalConfig
import org.zstack.test.integration.storage.StorageTest
import org.zstack.testlib.EnvSpec
import org.zstack.testlib.SubCase
import org.zstack.utils.data.SizeUnit
import org.zstack.utils.gson.JSONObjectUtil

/**
 * Created by lining on 2017-12-21.
 */
class MigrateVmAfterCreateSnapshotCase extends SubCase {
    EnvSpec env
    DatabaseFacade dbf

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
        env = env{
            instanceOffering {
                name = "instanceOffering"
                memory = SizeUnit.GIGABYTE.toByte(8)
                cpu = 4
            }

            diskOffering {
                name = "diskOffering"
                diskSize = SizeUnit.GIGABYTE.toByte(20)
            }

            sftpBackupStorage {
                name = "sftp"
                url = "/sftp"
                username = "root"
                password = "password"
                hostname = "localhost"

                image {
                    name = "image"
                    url  = "http://zstack.org/download/test.qcow2"
                }
            }

            zone {
                name = "zone"
                description = "test"

                cluster {
                    name = "cluster"
                    hypervisorType = "KVM"

                    kvm {
                        name = "kvm"
                        managementIp = "localhost"
                        username = "root"
                        password = "password"
                    }

                    kvm {
                        name = "kvm1"
                        username = "root"
                        password = "password"
                    }

                    attachPrimaryStorage("local")
                    attachL2Network("l2")
                }

                localPrimaryStorage {
                    name = "local"
                    url = "/local_ps"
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

                attachBackupStorage("sftp")
            }

            vm {
                name = "vm"
                useInstanceOffering("instanceOffering")
                useImage("image")
                useL3Networks("l3")
                useRootDiskOffering("diskOffering")
                useHost("kvm")
            }
        }
    }

    @Override
    void test() {
        env.create {
            LocalStoragePrimaryStorageGlobalConfig.ALLOW_LIVE_MIGRATION.updateValue(Boolean.TRUE.toString())

            testMissingBaseImageWithTls()
            testLiveMigrateWithoutSnapshot()
            testLiveMigrateAfterCreateSnapshot()
            testLiveMigrateAfterReset()
        }
    }

    void testMissingBaseImageWithTls() {
        def vm = env.inventoryByName("vm") as VmInstanceInventory
        def target = env.inventoryByName("kvm1") as HostInventory
        def image = dbFindByUuid(vm.rootVolumeUuid, VolumeVO).rootImageUuid
        def originalTls = VmGlobalConfig.MIGRATION_TLS_ENABLED.value()
        boolean copied = false
        try {
            SQL.New(VolumeVO).eq(VolumeVO_.uuid, vm.rootVolumeUuid).set(VolumeVO_.rootImageUuid, null).update()
            VmGlobalConfig.MIGRATION_TLS_ENABLED.updateValue("true")
            env.simulator(LocalStorageKvmBackend.GET_BASE_IMAGE_PATH) {
                VmGlobalConfig.MIGRATION_TLS_ENABLED.updateValue("false")
                return new LocalStorageKvmBackend.GetVolumeBaseImagePathRsp(otherPaths: ["/base.qcow2"])
            }
            env.simulator(LocalStorageKvmBackend.CHECK_BITS_PATH) {
                return new LocalStorageKvmBackend.CheckBitsRsp(existing: false)
            }
            env.preSimulator(LocalStorageKvmMigrateVmFlow.COPY_TO_REMOTE_BITS_PATH) { copied = true }
            def result = new MigrateVmAction(sessionId: adminSession(), vmInstanceUuid: vm.uuid,
                    hostUuid: target.uuid).call()
            assert JSONObjectUtil.toJsonString(result.error).contains("CRYPTO.TLS_UNAVAILABLE")
            assert !copied
        } finally {
            env.cleanSimulatorHandlers()
            VmGlobalConfig.MIGRATION_TLS_ENABLED.updateValue(originalTls)
            SQL.New(VolumeVO).eq(VolumeVO_.uuid, vm.rootVolumeUuid).set(VolumeVO_.rootImageUuid, image).update()
        }
    }

    void testLiveMigrateWithoutSnapshot() {
        VmInstanceInventory vm = (VmInstanceInventory) env.inventoryByName("vm")
        HostInventory srcHost = env.inventoryByName("kvm")
        HostInventory dstHost = env.inventoryByName("kvm1")

        migrateVm {
            vmInstanceUuid = vm.getUuid()
            hostUuid = dstHost.uuid
        }


        migrateVm {
            vmInstanceUuid = vm.getUuid()
            hostUuid = srcHost.uuid
        }
    }

    void testLiveMigrateAfterCreateSnapshot() {
        VmInstanceInventory vm = (VmInstanceInventory) env.inventoryByName("vm")
        HostInventory srcHost = env.inventoryByName("kvm")
        HostInventory dstHost = env.inventoryByName("kvm1")

        createVolumeSnapshot {
            name = "root-volume-snapshot"
            volumeUuid = vm.rootVolumeUuid
        }

        def originalTls = VmGlobalConfig.MIGRATION_TLS_ENABLED.value()
        try {
            [false, true].each { global ->
                VmGlobalConfig.MIGRATION_TLS_ENABLED.updateValue(global.toString())
                def result = new MigrateVmAction(sessionId: adminSession(), vmInstanceUuid: vm.uuid,
                        hostUuid: dstHost.uuid, systemTags: global ? null : ["ephemeral::migrationTls::true"]).call()
                assert result.error != null
                assert JSONObjectUtil.toJsonString(result.error).contains("CRYPTO.TLS_UNAVAILABLE")
            }

            migrateVm {
                vmInstanceUuid = vm.getUuid()
                hostUuid = dstHost.uuid
                systemTags = ["ephemeral::migrationTls::false"]
            }
        } finally {
            VmGlobalConfig.MIGRATION_TLS_ENABLED.updateValue(originalTls)
        }

        migrateVm {
            vmInstanceUuid = vm.getUuid()
            hostUuid = srcHost.uuid
        }
    }

    void testLiveMigrateAfterReset() {
        VmInstanceInventory vm = (VmInstanceInventory) env.inventoryByName("vm")
        HostInventory srcHost = env.inventoryByName("kvm")
        HostInventory dstHost = env.inventoryByName("kvm1")

        stopVmInstance {
            uuid = vm.uuid
        }

        reimageVmInstance {
            vmInstanceUuid = vm.uuid
        }


        startVmInstance {
            uuid = vm.uuid
        }

        migrateVm {
            vmInstanceUuid = vm.getUuid()
            hostUuid = dstHost.uuid
        }

        migrateVm {
            vmInstanceUuid = vm.getUuid()
            hostUuid = srcHost.uuid
        }
    }
}
