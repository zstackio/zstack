package org.zstack.test.integration.networkservice.provider.flat.userdata

import org.springframework.http.HttpEntity
import org.zstack.header.network.l3.L3NetworkType
import org.zstack.header.network.service.NetworkServiceType
import org.zstack.header.vm.VmInstanceVO
import org.zstack.kvm.KVMConstant
import org.zstack.network.service.eip.EipConstant
import org.zstack.network.service.flat.FlatNetworkServiceConstant
import org.zstack.network.service.flat.FlatUserdataBackend
import org.zstack.network.service.userdata.UserdataConstant
import org.zstack.sdk.*
import org.zstack.test.integration.networkservice.provider.NetworkServiceProviderTest
import org.zstack.testlib.*
import org.zstack.utils.data.SizeUnit

/**
 * Created by shixin on 18-04-19.
 */
class TestUserDataBatchApllyCase extends SubCase {
    EnvSpec env

    @Override
    void setup() {
        useSpring(NetworkServiceProviderTest.springSpec)
    }

    @Override
    void environment() {
        env = env {
            instanceOffering {
                name = "instanceOffering"
                memory = SizeUnit.GIGABYTE.toByte(1)
                cpu = 1
            }

            sftpBackupStorage {
                name = "sftp"
                url = "/sftp"
                username = "root"
                password = "password"
                hostname = "localhost"

                image {
                    name = "image"
                    url = "http://zstack.org/download/test.qcow2"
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

                    attachPrimaryStorage("local")
                    attachL2Network("l2")
                }

                nfsPrimaryStorage {
                    name = "local"
                    url = "127.0.0.1:/nfs"
                }

                l2NoVlanNetwork {
                    name = "l2"
                    physicalInterface = "eth0"

                    l3Network {
                        name = "l3-1"

                        service {
                            provider = FlatNetworkServiceConstant.FLAT_NETWORK_SERVICE_TYPE_STRING
                            types = [NetworkServiceType.DHCP.toString(), EipConstant.EIP_NETWORK_SERVICE_TYPE, UserdataConstant.USERDATA_TYPE_STRING]
                        }

                        ip {
                            startIp = "192.168.100.10"
                            endIp = "192.168.100.100"
                            netmask = "255.255.255.0"
                            gateway = "192.168.100.1"
                        }
                    }

                    l3Network {
                        name = "l3-2"

                        service {
                            provider = FlatNetworkServiceConstant.FLAT_NETWORK_SERVICE_TYPE_STRING
                            types = [NetworkServiceType.DHCP.toString(), EipConstant.EIP_NETWORK_SERVICE_TYPE, UserdataConstant.USERDATA_TYPE_STRING]
                        }

                        ip {
                            startIp = "192.168.110.10"
                            endIp = "192.168.110.100"
                            netmask = "255.255.255.0"
                            gateway = "192.168.110.1"
                        }
                    }
                }

                attachBackupStorage("sftp")
            }
        }
    }

    @Override
    void test() {
        env.create {
            testDefaultVmOmitsNetworkInterfacesMetadata()
            testDesktopUserTagTakesEffectAfterRebootVm()
            testApplyUserdataAfterAttachNonDefaultVmNic()
            testApplyUserdataAfterAttachNonDefaultL3Network()
            testAttachNonDefaultL3NetworkRollbackExcludesRolledBackNic()
            testReconnectHost()
        }
    }

    @Override
    void clean() {
        env.delete()
    }

    void testDefaultVmOmitsNetworkInterfacesMetadata() {
        L3NetworkInventory l31 = env.inventoryByName("l3-1")

        Map userdataCmd = captureApplyUserdataCmd()
        VmInstanceInventory vm = createVmWithHostnameTag("vm-default-no-net-md", l31.uuid)
        VmNicInventory nic = vm.vmNics.get(0)

        retryInSecs {
            assert userdataCmd.cmd != null
            assert userdataCmd.cmd.userdata.vmIp == nic.ip
            assert userdataCmd.cmd.userdata.networkInterfaces != null
            assert userdataCmd.cmd.userdata.networkInterfaces.isEmpty()
        }

        destroyVmInstance {
            uuid = vm.uuid
        }
        expungeVmInstance {
            uuid = vm.uuid
        }
    }

    void testDesktopUserTagTakesEffectAfterRebootVm() {
        L3NetworkInventory l31 = env.inventoryByName("l3-1")

        VmInstanceInventory vm = createVmWithHostnameTag("vm-tag-reboot", l31.uuid)
        VmNicInventory nic = vm.vmNics.get(0)

        Map userdataCmd = captureApplyUserdataCmd()

        TagInventory desktopTag = createUserTag {
            resourceType = VmInstanceVO.class.getSimpleName()
            resourceUuid = vm.uuid
            tag = UserdataConstant.NETWORK_INTERFACES_METADATA_USER_TAG
        }

        rebootVmInstance {
            uuid = vm.uuid
        }

        retryInSecs {
            assert userdataCmd.cmd != null
            assert userdataCmd.cmd.userdata.vmIp == nic.ip
            assert userdataCmd.cmd.userdata.networkInterfaces.size() == 1
            assert userdataCmd.cmd.userdata.networkInterfaces[0].macAddress == nic.mac
        }

        userdataCmd.cmd = null
        deleteTag {
            uuid = desktopTag.uuid
        }

        rebootVmInstance {
            uuid = vm.uuid
        }

        retryInSecs {
            assert userdataCmd.cmd != null
            assert userdataCmd.cmd.userdata.vmIp == nic.ip
            assert userdataCmd.cmd.userdata.networkInterfaces != null
            assert userdataCmd.cmd.userdata.networkInterfaces.isEmpty()
        }

        destroyVmInstance {
            uuid = vm.uuid
        }
        expungeVmInstance {
            uuid = vm.uuid
        }
    }

    void testReconnectHost() {
        L3NetworkInventory l31 = env.inventoryByName("l3-1")
        L3NetworkInventory l32 = env.inventoryByName("l3-2")
        ImageInventory image = env.inventoryByName("image")
        InstanceOfferingInventory offer = env.inventoryByName("instanceOffering")
        HostInventory host = env.inventoryByName("kvm")

        VmInstanceInventory vm1 = createVmInstance {
            name = "vm-1"
            instanceOfferingUuid = offer.uuid
            imageUuid = image.uuid
            l3NetworkUuids = [l31.uuid]
            userTags = [UserdataConstant.NETWORK_INTERFACES_METADATA_USER_TAG]
        }
        createSystemTag {
            resourceUuid = vm1.uuid
            resourceType = VmInstanceVO.class.getSimpleName()
            tag = "hostname::kvm"
        }
        VmNicInventory nic1 = vm1.vmNics.get(0)

        VmInstanceInventory vm2 = createVmInstance {
            name = "vm-2"
            instanceOfferingUuid = offer.uuid
            imageUuid = image.uuid
            l3NetworkUuids = [l31.uuid]
        }
        createSystemTag {
            resourceUuid = vm2.uuid
            resourceType = VmInstanceVO.class.getSimpleName()
            tag = "hostname::kvm"
        }
        VmNicInventory nic2 = vm2.vmNics.get(0)

        VmInstanceInventory vm3 = createVmInstance {
            name = "vm-3"
            instanceOfferingUuid = offer.uuid
            imageUuid = image.uuid
            l3NetworkUuids = [l32.uuid]
        }
        createSystemTag {
            resourceUuid = vm3.uuid
            resourceType = VmInstanceVO.class.getSimpleName()
            tag = "hostname::kvm"
        }
        VmNicInventory nic3 = vm3.vmNics.get(0)

        FlatUserdataBackend.BatchApplyUserdataCmd cmd = null
        env.afterSimulator(FlatUserdataBackend.BATCH_APPLY_USER_DATA) { rsp, HttpEntity<String> e ->
            cmd = json(e.body, FlatUserdataBackend.BatchApplyUserdataCmd.class)
            return rsp
        }

        reconnectHost {
            uuid = host.uuid
        }

        assert cmd.userdata.size() == 3
        for (FlatUserdataBackend.UserdataTO to : cmd.userdata) {
            assert to.vmIp == nic1.ip || to.vmIp == nic2.ip || to.vmIp == nic3.ip
            assert to.netmask == nic1.netmask || to.netmask == nic2.netmask || to.netmask == nic3.netmask
            assert to.l3NetworkUuid == nic1.l3NetworkUuid || to.l3NetworkUuid == nic2.l3NetworkUuid || to.l3NetworkUuid == nic3.l3NetworkUuid
            assert to.metadata.vmUuid == vm1.uuid || to.metadata.vmUuid == vm2.uuid || to.metadata.vmUuid == vm3.uuid
            assert to.metadata.mac == nic1.mac || to.metadata.mac == nic2.mac || to.metadata.mac == nic3.mac
            assert to.metadata.vmHostname == host.name
            assert to.metadata.regionName
//            assert to.metadata.dnsServersIp
//            assert to.metadata.vpcId

            if (to.metadata.vmUuid == vm1.uuid) {
                assert to.networkInterfaces.size() == 1
                FlatUserdataBackend.NetworkInterfaceDetails nid = to.networkInterfaces[0]
                assert nid.ip == nic1.ip
                assert nid.netmask == nic1.netmask
                assert nid.gateway == nic1.gateway
                assert nid.macAddress == nic1.mac
                assert nid.vpcCidrBlock == l31.ipRanges.get(0).networkCidr
            } else {
                assert to.networkInterfaces != null
                assert to.networkInterfaces.isEmpty()
            }
        }

        FlatUserdataBackend.CleanupUserdataCmd ccmd = null
        env.afterSimulator(FlatUserdataBackend.CLEANUP_USER_DATA) { rsp, HttpEntity<String> e ->
            ccmd = json(e.body, FlatUserdataBackend.CleanupUserdataCmd.class)
            return rsp
        }

        deleteL3Network {
            uuid = l31.uuid
        }

        retryInSecs {
            assert ccmd.l3NetworkUuid == l31.uuid
        }
    }

    void testApplyUserdataAfterAttachNonDefaultVmNic() {
        L3NetworkInventory l31 = env.inventoryByName("l3-1")
        L3NetworkInventory l32 = env.inventoryByName("l3-2")

        VmInstanceInventory vm = createVmWithHostnameTag("vm-for-attach-nic", l31.uuid,
                [UserdataConstant.NETWORK_INTERFACES_METADATA_USER_TAG])
        VmNicInventory defaultNic = vm.vmNics.get(0)

        VmNicInventory nic = createVmNic {
            l3NetworkUuid = l32.uuid
        }

        Map userdataCmd = captureApplyUserdataCmd()

        attachVmNicToVm {
            vmInstanceUuid = vm.uuid
            vmNicUuid = nic.uuid
        }

        assertApplyUserdataMetadataRefreshed(userdataCmd, defaultNic, [defaultNic.mac, nic.mac])

        userdataCmd.cmd = null
        detachL3NetworkFromVm {
            vmNicUuid = nic.uuid
        }

        assertApplyUserdataMetadataRefreshed(userdataCmd, defaultNic, [defaultNic.mac])

        destroyVmInstance {
            uuid = vm.uuid
        }
        expungeVmInstance {
            uuid = vm.uuid
        }
    }

    void testApplyUserdataAfterAttachNonDefaultL3Network() {
        L3NetworkInventory l31 = env.inventoryByName("l3-1")
        L3NetworkInventory l32 = env.inventoryByName("l3-2")

        VmInstanceInventory vm = createVmWithHostnameTag("vm-for-attach-l3", l31.uuid,
                [UserdataConstant.NETWORK_INTERFACES_METADATA_USER_TAG])
        VmNicInventory defaultNic = vm.vmNics.get(0)

        Map userdataCmd = captureApplyUserdataCmd()

        attachL3NetworkToVm {
            vmInstanceUuid = vm.uuid
            l3NetworkUuid = l32.uuid
        }
        VmNicInventory attachedNic = queryVmNic {
            conditions = ["vmInstance.uuid=${vm.uuid}", "l3NetworkUuid=${l32.uuid}"]
        }[0]

        assertApplyUserdataMetadataRefreshed(userdataCmd, defaultNic, [defaultNic.mac, attachedNic.mac])

        userdataCmd.cmd = null
        detachL3NetworkFromVm {
            vmNicUuid = attachedNic.uuid
        }

        assertApplyUserdataMetadataRefreshed(userdataCmd, defaultNic, [defaultNic.mac])

        destroyVmInstance {
            uuid = vm.uuid
        }
        expungeVmInstance {
            uuid = vm.uuid
        }
    }

    void testAttachNonDefaultL3NetworkRollbackExcludesRolledBackNic() {
        L3NetworkInventory l31 = env.inventoryByName("l3-1")
        L3NetworkInventory l32 = env.inventoryByName("l3-2")

        VmInstanceInventory vm = createVmWithHostnameTag("vm-for-attach-rollback", l31.uuid,
                [UserdataConstant.NETWORK_INTERFACES_METADATA_USER_TAG])
        VmNicInventory defaultNic = vm.vmNics.get(0)

        Map userdataCmd = captureApplyUserdataCmd()
        boolean failAttachNic = true
        env.afterSimulator(KVMConstant.KVM_ATTACH_NIC_PATH) { rsp, HttpEntity<String> e ->
            if (failAttachNic) {
                rsp.setSuccess(false)
                rsp.setError("mock attach nic failure")
            }
            return rsp
        }

        try {
            expect(AssertionError.class) {
                attachL3NetworkToVm {
                    vmInstanceUuid = vm.uuid
                    l3NetworkUuid = l32.uuid
                }
            }

            assertApplyUserdataMetadataRefreshed(userdataCmd, defaultNic, [defaultNic.mac])
        } finally {
            failAttachNic = false
        }

        destroyVmInstance {
            uuid = vm.uuid
        }
        expungeVmInstance {
            uuid = vm.uuid
        }
    }

    private VmInstanceInventory createVmWithHostnameTag(String vmName, String l3NetworkUuid, List<String> tags = null) {
        ImageInventory image = env.inventoryByName("image")
        InstanceOfferingInventory offer = env.inventoryByName("instanceOffering")

        VmInstanceInventory vm = createVmInstance {
            name = vmName
            instanceOfferingUuid = offer.uuid
            imageUuid = image.uuid
            l3NetworkUuids = [l3NetworkUuid]
            if (tags != null) {
                userTags = tags
            }
        }
        createSystemTag {
            resourceUuid = vm.uuid
            resourceType = VmInstanceVO.class.getSimpleName()
            tag = "hostname::kvm"
        }

        return vm
    }

    private Map captureApplyUserdataCmd() {
        Map holder = [:]
        env.afterSimulator(FlatUserdataBackend.APPLY_USER_DATA) { rsp, HttpEntity<String> e ->
            holder.cmd = json(e.body, FlatUserdataBackend.ApplyUserdataCmd.class)
            return rsp
        }

        return holder
    }

    private void assertApplyUserdataMetadataRefreshed(Map holder, VmNicInventory defaultNic, List<String> expectedMacs) {
        retryInSecs {
            assert holder.cmd != null
            assert holder.cmd.userdata.vmIp == defaultNic.ip
            assert holder.cmd.userdata.l3NetworkUuid == defaultNic.l3NetworkUuid
            assert holder.cmd.userdata.networkInterfaces.size() == expectedMacs.size()
            assert holder.cmd.userdata.networkInterfaces.collect { it.macAddress }.toSet() == expectedMacs.toSet()
        }
    }
}
