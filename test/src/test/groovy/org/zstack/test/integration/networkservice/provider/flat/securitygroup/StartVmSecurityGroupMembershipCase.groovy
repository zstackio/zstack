package org.zstack.test.integration.networkservice.provider.flat.securitygroup

import org.apache.logging.log4j.ThreadContext
import org.springframework.http.HttpEntity
import org.zstack.core.db.Q
import org.zstack.header.Constants
import org.zstack.header.message.APIMessage
import org.zstack.header.network.service.NetworkServiceType
import org.zstack.header.vm.VmInstanceMessage
import org.zstack.kvm.KVMAgentCommands
import org.zstack.kvm.KVMHostAsyncHttpCallMsg
import org.zstack.kvm.KVMSecurityGroupBackend
import org.zstack.network.securitygroup.APIAddSecurityGroupRuleMsg.SecurityGroupRuleAO
import org.zstack.network.securitygroup.RefreshSecurityGroupRulesOnVmMsg
import org.zstack.network.securitygroup.SecurityGroupConstant
import org.zstack.network.securitygroup.SecurityGroupFailureHostVO
import org.zstack.network.securitygroup.SecurityGroupFailureHostVO_
import org.zstack.network.securitygroup.SecurityGroupGlobalConfig
import org.zstack.network.securitygroup.VmNicSecurityGroupRefVO
import org.zstack.network.securitygroup.VmNicSecurityGroupRefVO_
import org.zstack.network.securitygroup.VmNicSecurityTO
import org.zstack.network.service.flat.FlatNetworkServiceConstant
import org.zstack.sdk.SecurityGroupInventory
import org.zstack.sdk.VmInstanceInventory
import org.zstack.sdk.VmNicInventory
import org.zstack.test.integration.networkservice.provider.NetworkServiceProviderTest
import org.zstack.testlib.EnvSpec
import org.zstack.testlib.SubCase
import org.zstack.utils.data.SizeUnit
import org.zstack.utils.gson.JSONObjectUtil

import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

/**
 * Scenario: Two security groups reference each other on three hosts. Each host runs a VM from each group.
 * Expected: Startup and online IP changes refresh only the affected NIC and propagate member addresses.
 */
class StartVmSecurityGroupMembershipCase extends SubCase {
    EnvSpec env
    SecurityGroupInventory groupA
    SecurityGroupInventory groupB

    private final AtomicReference<String> observedVmUuid = new AtomicReference<>()
    private final AtomicReference<String> observedApiId = new AtomicReference<>()
    private final Queue<String> refreshedVmUuids = new ConcurrentLinkedQueue<>()
    private final Queue<KVMHostAsyncHttpCallMsg> ruleCommands = new ConcurrentLinkedQueue<>()
    private final Queue<String> cleanupHosts = new ConcurrentLinkedQueue<>()
    private final Queue<Map> memberCommands = new ConcurrentLinkedQueue<>()
    private String originalFailureWorkerInterval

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

                cluster {
                    name = "cluster"
                    hypervisorType = "KVM"

                    kvm {
                        name = "host-1"
                        managementIp = "localhost"
                        username = "root"
                        password = "password"
                    }

                    kvm {
                        name = "host-2"
                        managementIp = "127.0.0.1"
                        username = "root"
                        password = "password"
                    }

                    kvm {
                        name = "host-3"
                        managementIp = "127.0.0.2"
                        username = "root"
                        password = "password"
                    }

                    attachPrimaryStorage("nfs")
                    attachL2Network("l2")
                }

                nfsPrimaryStorage {
                    name = "nfs"
                    url = "localhost:/nfs"
                }

                l2NoVlanNetwork {
                    name = "l2"
                    physicalInterface = "eth0"

                    l3Network {
                        name = "l3"

                        service {
                            provider = FlatNetworkServiceConstant.FLAT_NETWORK_SERVICE_TYPE_STRING
                            types = [NetworkServiceType.DHCP.toString()]
                        }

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

                        ipv6 {
                            networkCidr = "2001:db8:1::/64"
                            addressMode = "Stateful-DHCP"
                        }
                    }

                    l3Network {
                        name = "alternate-l3"

                        service {
                            provider = FlatNetworkServiceConstant.FLAT_NETWORK_SERVICE_TYPE_STRING
                            types = [NetworkServiceType.DHCP.toString()]
                        }

                        service {
                            provider = SecurityGroupConstant.SECURITY_GROUP_PROVIDER_TYPE
                            types = [SecurityGroupConstant.SECURITY_GROUP_NETWORK_SERVICE_TYPE]
                        }

                        ip {
                            startIp = "192.168.101.10"
                            endIp = "192.168.101.100"
                            netmask = "255.255.255.0"
                            gateway = "192.168.101.1"
                        }
                    }
                }

                attachBackupStorage("sftp")
            }

            ["host-1", "host-2", "host-3"].each { hostName ->
                ["a", "b"].each { group ->
                    vm {
                        name = "vm-${group}-${hostName}".toString()
                        useHost(hostName)
                        useImage("image")
                        useInstanceOffering("instanceOffering")
                        useL3Networks("l3")
                    }
                }
            }

        }
    }

    @Override
    void test() {
        env.create {}
        groupA = createGroupWithMembers("group-a", ["vm-a-host-1", "vm-a-host-2", "vm-a-host-3"])
        groupB = createGroupWithMembers("group-b", ["vm-b-host-1", "vm-b-host-2", "vm-b-host-3"])
        attachSecurityGroupToL3Network {
            securityGroupUuid = groupB.uuid
            l3NetworkUuid = env.inventoryByName("alternate-l3").uuid
        }
        addCrossGroupRules(groupA, groupB)
        addCrossGroupRules(groupB, groupA)
        observeSecurityGroupCommands()

        testRecoveredVmPropagatesMembersToReferencingHosts()
        testOnlineIpChangeReplacesMembersOnReferencingHosts()
        testFailedMemberUpdateReconcilesTheHost()
        testOnlineL3ChangeRemovesOldNicRules()
        testNicAttachAndDetachKeepTheExistingBinding()
        testLiveMigrationInstallsRulesAtTheDestination()
    }

    @Override
    void clean() {
        observedApiId.set(null)
        restoreFailureWorkerInterval()
        env.delete()
    }

    private SecurityGroupInventory createGroupWithMembers(String groupName, List<String> vmNames) {
        SecurityGroupInventory group = createSecurityGroup {
            name = groupName
            ipVersion = 4
        }
        attachSecurityGroupToL3Network {
            securityGroupUuid = group.uuid
            l3NetworkUuid = env.inventoryByName("l3").uuid
        }
        addVmNicToSecurityGroup {
            securityGroupUuid = group.uuid
            vmNicUuids = vmNames.collect { env.inventoryByName(it).vmNics[0].uuid }
        }
        return group
    }

    void testRecoveredVmPropagatesMembersToReferencingHosts() {
        VmInstanceInventory vm = env.inventoryByName("vm-a-host-1")
        destroyVmInstance {
            uuid = vm.uuid
        }
        VmInstanceInventory recovered = recoverVmInstance {
            uuid = vm.uuid
        }
        assert recovered.state == "Stopped"
        assert recovered.vmNics[0].usedIps.isEmpty() : "the recovered NIC must receive its addresses during its next start"

        observeVmOperation(vm)
        VmInstanceInventory started = startVmInstance {
            uuid = vm.uuid
            hostUuid = vm.hostUuid
        }

        assert started.state == "Running"
        assertOnlyCurrentNicRules(started, [VmNicSecurityTO.ACTION_CODE_APPLY_CHAIN])
        assertMembersOnAllHosts(groupA, started)
    }

    void testOnlineIpChangeReplacesMembersOnReferencingHosts() {
        VmInstanceInventory vm = env.inventoryByName("vm-b-host-2")
        String l3Uuid = vm.vmNics[0].l3NetworkUuid
        List<String> oldIps = vm.vmNics[0].usedIps.collect { it.ip }
        String newIpv4 = getFreeIp {
            l3NetworkUuid = l3Uuid
            ipVersion = 4
            limit = 1
        }[0].ip
        String newIpv6 = getFreeIp {
            l3NetworkUuid = l3Uuid
            ipVersion = 6
            limit = 1
        }[0].ip

        observeVmOperation(vm)
        setVmStaticIp {
            vmInstanceUuid = vm.uuid
            l3NetworkUuid = l3Uuid
            ip = newIpv4
            ip6 = newIpv6
        }

        VmInstanceInventory updated = queryVmInstance { conditions = ["uuid=${vm.uuid}"] }[0]
        assert updated.state == "Running"
        assert updated.vmNics[0].usedIps.collect { it.ip }.toSet() == ([newIpv4, newIpv6] as Set)
        assertOnlyCurrentNicRules(updated, [VmNicSecurityTO.ACTION_CODE_DELETE_CHAIN, VmNicSecurityTO.ACTION_CODE_APPLY_CHAIN])
        assertMembersOnAllHosts(groupB, updated, oldIps)
    }

    void testFailedMemberUpdateReconcilesTheHost() {
        VmInstanceInventory vm = env.inventoryByName("vm-a-host-3")
        String failedHostUuid = env.inventoryByName("host-2").uuid
        Set<String> hostNicUuids = ["vm-a-host-2", "vm-b-host-2"].collect {
            env.inventoryByName(it).vmNics[0].uuid
        }.toSet()
        stopVmInstance {
            uuid = vm.uuid
        }

        AtomicBoolean failMemberUpdate = new AtomicBoolean(true)
        AtomicReference<KVMAgentCommands.RefreshAllRulesOnHostCmd> refreshedRules = new AtomicReference<>()
        Closure observeMembers = env.getPostSimulator(KVMSecurityGroupBackend.SECURITY_GROUP_UPDATE_GROUP_MEMBER)
        env.afterSimulator(KVMSecurityGroupBackend.SECURITY_GROUP_UPDATE_GROUP_MEMBER) { rsp, HttpEntity<String> request ->
            if (request.headers.getFirst(Constants.AGENT_HTTP_HEADER_RESOURCE_UUID) == failedHostUuid) {
                def command = JSONObjectUtil.toObject(request.body, KVMAgentCommands.UpdateGroupMemberCmd.class)
                if (command.updateGroupTOs.any { it.securityGroupUuid == groupA.uuid } && failMemberUpdate.compareAndSet(true, false)) {
                    rsp.success = false
                    rsp.error = "inject a single member update failure"
                }
            }
            return rsp
        }
        env.afterSimulator(KVMSecurityGroupBackend.SECURITY_GROUP_REFRESH_RULE_ON_HOST_PATH) { rsp, HttpEntity<String> request ->
            if (request.headers.getFirst(Constants.AGENT_HTTP_HEADER_RESOURCE_UUID) == failedHostUuid && rsp.success) {
                refreshedRules.set(JSONObjectUtil.toObject(request.body, KVMAgentCommands.RefreshAllRulesOnHostCmd.class))
            }
            return rsp
        }

        VmInstanceInventory started = startVmInstance {
            uuid = vm.uuid
            hostUuid = vm.hostUuid
        }
        retryInSecs {
            assert !failMemberUpdate.get() : "the target host must receive the simulated failure"
            assert Q.New(SecurityGroupFailureHostVO.class).eq(SecurityGroupFailureHostVO_.hostUuid, failedHostUuid).isExists()
        }

        originalFailureWorkerInterval = SecurityGroupGlobalConfig.FAILURE_HOST_WORKER_INTERVAL.value()
        updateFailureWorkerInterval("1")

        retryInSecs {
            def command = refreshedRules.get()
            assert command != null : "the retry worker must refresh the failed host"
            assert command.vmNicTOs.collect { it.vmNicUuid }.toSet() == hostNicUuids
            String ipv4 = started.vmNics[0].usedIps.find { it.ipVersion == 4 }.ip
            String ipv6 = started.vmNics[0].usedIps.find { it.ipVersion == 6 }.ip
            assert command.ruleTOs[groupB.uuid].any { it.remoteGroupUuid == groupA.uuid && it.remoteGroupVmIps.contains(ipv4) }
            assert command.ip6RuleTOs[groupB.uuid].any { it.remoteGroupUuid == groupA.uuid && it.remoteGroupVmIps.contains(ipv6) }
            assert !Q.New(SecurityGroupFailureHostVO.class).eq(SecurityGroupFailureHostVO_.hostUuid, failedHostUuid).isExists()
        }
        restoreFailureWorkerInterval()
        env.afterSimulator(KVMSecurityGroupBackend.SECURITY_GROUP_UPDATE_GROUP_MEMBER, observeMembers)
    }

    void testOnlineL3ChangeRemovesOldNicRules() {
        VmInstanceInventory vm = env.inventoryByName("vm-a-host-2")
        String originalNicUuid = vm.vmNics[0].uuid
        String destinationL3Uuid = env.inventoryByName("alternate-l3").uuid
        assert nicGroups(originalNicUuid) == ([groupA.uuid] as Set)

        observeVmOperation(vm)
        VmNicInventory movedNic = changeVmNicNetwork {
            vmNicUuid = originalNicUuid
            destL3NetworkUuid = destinationL3Uuid
        }

        assert movedNic.uuid == originalNicUuid
        assert movedNic.l3NetworkUuid == destinationL3Uuid
        assert nicGroups(originalNicUuid).isEmpty()
        assertOnlyCurrentNicRules(vm, [VmNicSecurityTO.ACTION_CODE_DELETE_CHAIN])
    }

    void testNicAttachAndDetachKeepTheExistingBinding() {
        VmInstanceInventory vm = env.inventoryByName("vm-b-host-1")
        String primaryNicUuid = vm.vmNics[0].uuid
        String secondaryL3Uuid = env.inventoryByName("alternate-l3").uuid

        observeVmOperation(vm)
        VmInstanceInventory attached = attachL3NetworkToVm {
            vmInstanceUuid = vm.uuid
            l3NetworkUuid = secondaryL3Uuid
            systemTags = ["l3::${secondaryL3Uuid}::SecurityGroupUuids::${groupB.uuid}".toString()]
        }

        VmNicInventory secondaryNic = attached.vmNics.find { it.l3NetworkUuid == secondaryL3Uuid }
        assert attached.state == "Running"
        assert secondaryNic != null
        assert nicGroups(secondaryNic.uuid) == ([groupB.uuid] as Set)
        assertOnlyCurrentNicRules(attached, [VmNicSecurityTO.ACTION_CODE_APPLY_CHAIN], [primaryNicUuid, secondaryNic.uuid])
        retryInSecs {
            VmNicSecurityTO installedNic = nicRulesOnHost(vm.hostUuid).find { it.vmNicUuid == secondaryNic.uuid }
            assert installedNic.securityGroupRefs.keySet() == ([groupB.uuid] as Set)
        }

        observeVmOperation(vm)
        VmInstanceInventory detached = detachL3NetworkFromVm {
            vmNicUuid = secondaryNic.uuid
        }

        assert detached.state == "Running"
        assert detached.vmNics*.uuid == [primaryNicUuid]
        assert nicGroups(secondaryNic.uuid).isEmpty()
        assert nicGroups(primaryNicUuid) == ([groupB.uuid] as Set)
        assertOnlyCurrentNicRules(detached, [VmNicSecurityTO.ACTION_CODE_DELETE_CHAIN], [secondaryNic.uuid])
    }

    void testLiveMigrationInstallsRulesAtTheDestination() {
        VmInstanceInventory vm = env.inventoryByName("vm-b-host-3")
        String destinationHostUuid = env.inventoryByName("host-1").uuid
        String movingNicUuid = vm.vmNics[0].uuid

        observeVmOperation(vm)
        VmInstanceInventory migrated = migrateVm {
            vmInstanceUuid = vm.uuid
            hostUuid = destinationHostUuid
        }

        assert migrated.state == "Running"
        assert migrated.hostUuid == destinationHostUuid
        assert migrated.vmNics[0].uuid == movingNicUuid
        assert nicGroups(movingNicUuid) == ([groupB.uuid] as Set)
        retryInSecs {
            assert cleanupHosts.toSet() == ([vm.hostUuid] as Set) : "the source host must receive the security group cleanup"
            assert ruleCommands*.hostUuid == [destinationHostUuid] : "only the destination host must receive the moving NIC's rules"
            List<VmNicSecurityTO> targetRules = nicRulesOnHost(destinationHostUuid)
            assert targetRules*.vmNicUuid == [movingNicUuid]
            assert targetRules[0].actionCode == VmNicSecurityTO.ACTION_CODE_APPLY_CHAIN
            assert targetRules[0].securityGroupRefs.keySet() == ([groupB.uuid] as Set)
        }
    }

    private void addCrossGroupRules(SecurityGroupInventory group, SecurityGroupInventory remoteGroup) {
        List<SecurityGroupRuleAO> rulesByFamily = [4, 6].collect { version ->
            new SecurityGroupRuleAO(type: "Ingress", protocol: "TCP", dstPortRange: "443", ipVersion: version)
        }
        addSecurityGroupRule {
            securityGroupUuid = group.uuid
            remoteSecurityGroupUuids = [remoteGroup.uuid]
            rules = rulesByFamily
        }
    }

    private void observeSecurityGroupCommands() {
        notifyWhenReceivedMessage(APIMessage.class) { APIMessage msg ->
            if (msg instanceof VmInstanceMessage && msg.vmInstanceUuid == observedVmUuid.get()) {
                observedApiId.set(msg.id)
            }
        }
        // The VM flow waits for replies to refresh messages. Observe them before host commands enter the queue.
        notifyWhenReceivedMessage(RefreshSecurityGroupRulesOnVmMsg.class) { RefreshSecurityGroupRulesOnVmMsg msg ->
            if (isObservedApi()) {
                refreshedVmUuids.add(msg.vmInstanceUuid)
            }
        }
        notifyWhenReceivedMessage(KVMHostAsyncHttpCallMsg.class) { KVMHostAsyncHttpCallMsg msg ->
            if (isObservedApi()) {
                if (msg.path == KVMSecurityGroupBackend.SECURITY_GROUP_APPLY_RULE_PATH) {
                    ruleCommands.add(msg)
                } else if (msg.path == KVMSecurityGroupBackend.SECURITY_GROUP_CLEANUP_UNUSED_RULE_ON_HOST_PATH) {
                    cleanupHosts.add(msg.hostUuid)
                }
            }
        }
        env.afterSimulator(KVMSecurityGroupBackend.SECURITY_GROUP_UPDATE_GROUP_MEMBER) { rsp, HttpEntity<String> request ->
            if (observedApiId.get() != null && rsp.success) {
                def command = JSONObjectUtil.toObject(request.body, KVMAgentCommands.UpdateGroupMemberCmd.class)
                memberCommands.add([hostUuid: request.headers.getFirst(Constants.AGENT_HTTP_HEADER_RESOURCE_UUID), command: command])
            }
            return rsp
        }
    }

    private boolean isObservedApi() {
        String apiId = observedApiId.get()
        return apiId != null && apiId == ThreadContext.get(Constants.THREAD_CONTEXT_API)
    }

    private void observeVmOperation(VmInstanceInventory vm) {
        observedApiId.set(null)
        refreshedVmUuids.clear()
        ruleCommands.clear()
        cleanupHosts.clear()
        memberCommands.clear()
        observedVmUuid.set(vm.uuid)
    }

    private void assertOnlyCurrentNicRules(VmInstanceInventory vm, List<String> expectedActions,
                                           List<String> expectedNicUuids = vm.vmNics*.uuid) {
        assert refreshedVmUuids.toSet() == ([vm.uuid] as Set) : "only the current VM may receive a rule refresh: actual=${refreshedVmUuids}"
        retryInSecs {
            List<KVMHostAsyncHttpCallMsg> observedRules = new ArrayList<>(ruleCommands)
            assert observedRules.size() == expectedActions.size() : "unexpected rule command count: expected=${expectedActions.size()}, actual=${observedRules.size()}"
            List<String> actions = observedRules.collect { hostMsg ->
                assert hostMsg.hostUuid == vm.hostUuid
                def command = JSONObjectUtil.toObject(hostMsg.command, KVMAgentCommands.ApplySecurityGroupRuleCmd.class)
                assert command.vmNicTOs*.vmNicUuid.toSet() == expectedNicUuids.toSet()
                assert command.vmNicTOs*.actionCode.toSet().size() == 1
                command.vmNicTOs[0].actionCode
            }
            assert actions.sort() == expectedActions.sort()
        }
    }

    private Set<String> nicGroups(String nicUuid) {
        return Q.New(VmNicSecurityGroupRefVO.class).eq(VmNicSecurityGroupRefVO_.vmNicUuid, nicUuid)
                .select(VmNicSecurityGroupRefVO_.securityGroupUuid).listValues().toSet()
    }

    private List<VmNicSecurityTO> nicRulesOnHost(String hostUuid) {
        return ruleCommands.findAll { it.hostUuid == hostUuid }.collectMany {
            JSONObjectUtil.toObject(it.command, KVMAgentCommands.ApplySecurityGroupRuleCmd.class).vmNicTOs
        }
    }

    private void assertMembersOnAllHosts(SecurityGroupInventory group, VmInstanceInventory vm, List<String> removedIps = []) {
        String ipv4 = vm.vmNics[0].usedIps.find { it.ipVersion == 4 }?.ip
        String ipv6 = vm.vmNics[0].usedIps.find { it.ipVersion == 6 }?.ip
        assert ipv4 && ipv6 : "the VM must have IPv4 and IPv6 addresses"
        Set<String> referencingHosts = ["host-1", "host-2", "host-3"].collect { env.inventoryByName(it).uuid }.toSet()
        retryInSecs {
            Set<String> updatedHosts = memberCommands.findAll { record ->
                record.command.updateGroupTOs.any {
                    it.securityGroupUuid == group.uuid && it.securityGroupVmIps.contains(ipv4) && it.securityGroupVmIp6s.contains(ipv6) &&
                            Collections.disjoint(removedIps, it.securityGroupVmIps + it.securityGroupVmIp6s)
                }
            }.collect { it.hostUuid }.toSet()
            assert updatedHosts == referencingHosts : "all referencing hosts must receive the new member addresses: expected=${referencingHosts}, actual=${updatedHosts}"
        }
        observedApiId.set(null)
    }

    private void updateFailureWorkerInterval(String interval) {
        def config = SecurityGroupGlobalConfig.FAILURE_HOST_WORKER_INTERVAL
        updateGlobalConfig {
            category = config.category
            name = config.name
            value = interval
        }
    }

    private void restoreFailureWorkerInterval() {
        if (originalFailureWorkerInterval != null) {
            updateFailureWorkerInterval(originalFailureWorkerInterval)
            originalFailureWorkerInterval = null
        }
    }
}
