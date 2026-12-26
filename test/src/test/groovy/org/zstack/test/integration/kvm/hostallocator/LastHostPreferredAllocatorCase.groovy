package org.zstack.test.integration.kvm.hostallocator

import org.springframework.http.HttpEntity
import org.zstack.compute.allocator.HostCandidateFilterAdapter
import org.zstack.core.cloudbus.CloudBus
import org.zstack.header.allocator.DesignatedAllocateHostMsg
import org.zstack.header.allocator.HostAllocatorConstant
import org.zstack.header.errorcode.ErrorCode
import org.zstack.header.message.MessageReply
import org.zstack.header.plugin.contract.HostCandidateFilter
import org.zstack.header.vm.HaStartVmInstanceMsg
import org.zstack.header.vm.HaStartVmJudger
import org.zstack.header.vm.VmInstanceConstant
import org.zstack.header.vm.VmInstanceVO
import org.zstack.kvm.KVMAgentCommands
import org.zstack.kvm.KVMConstant
import org.zstack.network.securitygroup.SecurityGroupConstant
import org.zstack.sdk.VmInstanceInventory
import org.zstack.test.integration.kvm.KvmTest
import org.zstack.testlib.*
import org.zstack.utils.data.SizeUnit

import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

class LastHostPreferredAllocatorCase extends SubCase {
    EnvSpec env

    @Override
    void clean() {
        env.delete()
    }

    @Override
    void setup() {
        useSpring(KvmTest.springSpec)
    }

    @Override
    void environment() {
        env = env {
            instanceOffering {
                name = "instanceOffering"
                memory = SizeUnit.GIGABYTE.toByte(2)
                cpu = 2
                allocatorStrategy = HostAllocatorConstant.LAST_HOST_PREFERRED_ALLOCATOR_STRATEGY_TYPE
            }

            sftpBackupStorage {
                name = "sftp"
                url = "/sftp"
                username = "root"
                password = "password"
                hostname = "localhost"

                image {
                    name = "image1"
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
                        name = "kvm1"
                        managementIp = "127.0.0.2"
                        username = "root"
                        password = "password"

                        totalCpu = 8
                        totalMem = SizeUnit.GIGABYTE.toByte(10)
                    }

                    kvm {
                        name = "kvm2"
                        managementIp = "127.0.0.3"
                        username = "root"
                        password = "password"

                        totalCpu = 8
                        totalMem = SizeUnit.GIGABYTE.toByte(10)
                    }

                    kvm {
                        name = "kvm3"
                        managementIp = "127.0.0.4"
                        username = "root"
                        password = "password"

                        totalCpu = 8
                        totalMem = SizeUnit.GIGABYTE.toByte(10)
                    }

                    attachPrimaryStorage("nfs")
                    attachL2Network("l2")
                }

                nfsPrimaryStorage {
                    name = "nfs"
                    url = "/nfs_root"
                }

                l2NoVlanNetwork {
                    name = "l2"
                    physicalInterface = "eth0"

                    l3Network {
                        name = "l3"

                        service {
                            provider = SecurityGroupConstant.SECURITY_GROUP_PROVIDER_TYPE
                            types = [SecurityGroupConstant.SECURITY_GROUP_NETWORK_SERVICE_TYPE]
                        }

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
                useImage("image1")
                useL3Networks("l3")
                useHost("kvm1")
            }
        }
    }

    @Override
    void test() {
        env.create {
            testLastHostPreferredAllocator()
            testNoHostIsUsedWithoutTheAnswerOfAPluginThatMustAnswer()
        }
    }

    static class StartAlways implements HaStartVmJudger {
        @Override
        boolean whetherStartVm(org.zstack.header.vm.VmInstanceInventory vm) {
            return true
        }
    }

    void testLastHostPreferredAllocator() {
        VmInstanceInventory vm = env.inventoryByName("vm")
        assert vm.allocatorStrategy == HostAllocatorConstant.LAST_HOST_PREFERRED_ALLOCATOR_STRATEGY_TYPE

        String vmHostUuid = vm.getHostUuid()
        for (int i = 0; i < 30; i ++) {
            stopVmInstance {
                uuid = vm.uuid
            }

            vm = startVmInstance {
                uuid = vm.uuid
            }
            assert vm.hostUuid == vmHostUuid
        }

        for (int i = 0; i < 10; i ++) {
            vm = rebootVmInstance {
                uuid = vm.uuid
            }
            assert vm.hostUuid == vmHostUuid
        }

    }

    void testNoHostIsUsedWithoutTheAnswerOfAPluginThatMustAnswer() {
        VmInstanceInventory vm = env.inventoryByName("vm")
        HostCandidateFilterAdapter filters = bean(HostCandidateFilterAdapter.class)
        CountDownLatch end = new CountDownLatch(1)
        filters.add("hangs", [new HostCandidateFilter() {
            @Override
            Map<String, ErrorCode> refuse(org.zstack.header.vm.VmInstanceInventory asked, String operation, List<String> hosts) {
                end.await(5, TimeUnit.MINUTES)
                return null
            }

            @Override
            boolean mustAnswer() {
                return true
            }
        }])
        Closure refused = { Closure call ->
            expectApiFailure(call) {
                assert details.contains('the plugin "hangs" did not answer within 5 seconds')
            }
        }

        List others = queryHost {}.uuid - vm.hostUuid
        // as after a filter that refuses every host
        assert getVmMigrationCandidateHosts { vmInstanceUuid = vm.uuid }.isEmpty()
        refused {
            migrateVm {
                vmInstanceUuid = vm.uuid
                hostUuid = others[0]
            }
        }
        refused {
            createVmInstance {
                name = "new"
                instanceOfferingUuid = vm.instanceOfferingUuid
                imageUuid = vm.imageUuid
                l3NetworkUuids = [vm.defaultL3NetworkUuid]
            }
        }
        stopVmInstance {
            uuid = vm.uuid
        }
        refused {
            startVmInstance {
                uuid = vm.uuid
            }
        }
        // the lists of hosts stay empty
        def toStart = getVmStartingCandidateClustersHosts { uuid = vm.uuid }
        assert toStart.hosts.isEmpty() && toStart.clusters.isEmpty()
        def toCreate = getCandidateZonesClustersHostsForCreatingVm {
            instanceOfferingUuid = vm.instanceOfferingUuid
            imageUuid = vm.imageUuid
            l3NetworkUuids = [vm.defaultL3NetworkUuid]
        }
        assert toCreate.hosts.isEmpty() && toCreate.clusters.isEmpty() && toCreate.zones.isEmpty()
        // an operation that first looks whether there is a host, such as a clone, tells why it stops
        DesignatedAllocateHostMsg look = new DesignatedAllocateHostMsg()
        look.vmInstance = org.zstack.header.vm.VmInstanceInventory.valueOf(dbFindByUuid(vm.uuid, VmInstanceVO.class))
        look.cpuCapacity = vm.cpuNum
        look.memoryCapacity = vm.memorySize
        look.l3NetworkUuids = [vm.defaultL3NetworkUuid]
        look.allocatorStrategy = HostAllocatorConstant.DESIGNATED_HOST_ALLOCATOR_STRATEGY_TYPE
        look.dryRun = true
        bean(CloudBus.class).makeLocalServiceId(look, HostAllocatorConstant.SERVICE_ID)
        MessageReply looked = bean(CloudBus.class).call(look)
        assert !looked.success
        assert looked.error.details.contains('the plugin "hangs" did not answer within 5 seconds')

        // a plugin that hangs does not keep a VM down after its host has failed, nor when the start is tried again
        Closure<MessageReply> startByHa = {
            HaStartVmInstanceMsg msg = new HaStartVmInstanceMsg()
            msg.vmInstanceUuid = vm.uuid
            msg.judgerClassName = StartAlways.class.name
            CloudBus bus = bean(CloudBus.class)
            bus.makeTargetServiceIdByResourceUuid(msg, VmInstanceConstant.SERVICE_ID, vm.uuid)
            return bus.call(msg)
        }
        boolean failed = false
        env.afterSimulator(KVMConstant.KVM_START_VM_PATH) { KVMAgentCommands.StartVmResponse rsp, HttpEntity<String> e ->
            if (!failed) {
                failed = true
                rsp.setError("the start fails on purpose")
            }
            return rsp
        }
        MessageReply reply = startByHa()
        assert reply.error.toString().contains("the start fails on purpose")
        assert startByHa().success
        env.cleanAfterSimulatorHandlers()
        vm = queryVmInstance { conditions = ["uuid=${vm.uuid}"] }[0]
        assert vm.state == "Running"

        // disabled, it is not asked
        filters.remove("hangs")
        others = queryHost {}.uuid - vm.hostUuid
        assert (getVmMigrationCandidateHosts { vmInstanceUuid = vm.uuid }.uuid as Set) == (others as Set)
        stopVmInstance {
            uuid = vm.uuid
        }
        startVmInstance {
            uuid = vm.uuid
        }
        end.countDown()
    }
}
