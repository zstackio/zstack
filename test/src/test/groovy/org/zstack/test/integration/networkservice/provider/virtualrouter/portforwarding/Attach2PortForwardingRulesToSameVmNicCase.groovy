package org.zstack.test.integration.networkservice.provider.virtualrouter.portforwarding

import org.springframework.context.support.StaticApplicationContext
import org.zstack.core.db.Q
import org.zstack.core.plugin.DeclaredCheck
import org.zstack.core.plugin.LoadedFeaturePlugin
import org.zstack.header.network.service.NetworkServiceType
import org.zstack.header.plugin.contract.CheckDecider
import org.zstack.network.service.eip.EipConstant
import org.zstack.network.service.lb.LoadBalancerConstants
import org.zstack.network.service.portforwarding.PortForwardingConstant
import org.zstack.network.service.portforwarding.PortForwardingProtocolType
import org.zstack.network.service.portforwarding.PortForwardingRuleVO
import org.zstack.network.service.portforwarding.PortForwardingRuleVO_
import org.zstack.network.service.vip.VipNetworkServicesRefVO
import org.zstack.network.service.vip.VipNetworkServicesRefVO_
import org.zstack.network.service.virtualrouter.vyos.VyosConstants
import org.zstack.sdk.L3NetworkInventory
import org.zstack.sdk.PortForwardingRuleInventory
import org.zstack.sdk.VipInventory
import org.zstack.sdk.VmInstanceInventory
import org.zstack.sdk.VmNicInventory
import org.zstack.test.integration.networkservice.provider.NetworkServiceProviderTest
import org.zstack.testlib.EnvSpec
import org.zstack.testlib.SubCase
import org.zstack.utils.VipUseForList
import org.zstack.utils.data.SizeUnit

import static org.zstack.utils.clouderrorcode.CloudOperationsErrorCode.ORG_ZSTACK_NETWORK_SERVICE_PORTFORWARDING_10020

/**
 * Created by tao.yang on Oct. 18, 2022.
 * This case will simulate attach 2 port forwarding rules with the same protocol type to same vm nic,
 * and one of them has AllowedCidr.
 */
class Attach2PortForwardingRulesToSameVmNicCase extends SubCase {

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
                memory = SizeUnit.GIGABYTE.toByte(8)
                cpu = 4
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

                image {
                    name = "vr"
                    url = "http://zstack.org/download/vr.qcow2"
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

                localPrimaryStorage {
                    name = "local"
                    url = "/local_ps"
                }

                l2NoVlanNetwork {
                    name = "l2"
                    physicalInterface = "eth0"

                    l3Network {
                        name = "l3-1"

                        service {
                            provider = VyosConstants.VYOS_ROUTER_PROVIDER_TYPE
                            types = [NetworkServiceType.DHCP.toString(),
                                     NetworkServiceType.DNS.toString(),
                                     NetworkServiceType.SNAT.toString(),
                                     PortForwardingConstant.PORTFORWARDING_NETWORK_SERVICE_TYPE,
                                     LoadBalancerConstants.LB_NETWORK_SERVICE_TYPE_STRING,
                                     EipConstant.EIP_NETWORK_SERVICE_TYPE]
                        }

                        ip {
                            startIp = "192.168.100.10"
                            endIp = "192.168.100.100"
                            netmask = "255.255.255.0"
                            gateway = "192.168.100.1"
                        }
                    }

                    l3Network {
                        name = "pubL3"

                        ip {
                            startIp = "11.168.100.10"
                            endIp = "11.168.100.100"
                            netmask = "255.255.255.0"
                            gateway = "11.168.100.1"
                        }
                    }
                }

                attachBackupStorage("sftp")

                virtualRouterOffering {
                    name = "vro"
                    memory = SizeUnit.MEGABYTE.toByte(512)
                    cpu = 2
                    useManagementL3Network("pubL3")
                    usePublicL3Network("pubL3")
                    useImage("vr")
                }
            }

            vm {
                name = "vm1"
                useImage("image")
                useL3Networks("l3-1")
                useInstanceOffering("instanceOffering")
            }

        }
    }

    @Override
    void test() {
        env.create {
            testAttachRuleWithPrivatePortRangeAndAllowedCidrToVm()
            testAttachRuleWithSoloPrivatePortAndAllowedCidrToVm()
            testPackageAllowsRulesOfSeveralVips()
        }
    }

    void testAttachRuleWithPrivatePortRangeAndAllowedCidrToVm(){
        def vm1 = env.inventoryByName("vm1") as VmInstanceInventory
        def pub = env.inventoryByName("pubL3") as L3NetworkInventory

        def vip = createVip {
            name = "vip-1"
            l3NetworkUuid = pub.uuid
        } as VipInventory

        def pf1Inv = createPortForwardingRule{
            name = "pf-1"
            vipPortStart = 22
            privatePortStart = 11
            protocolType = PortForwardingProtocolType.TCP.toString()
            sessionId = adminSession()
            vipUuid = vip.getUuid()
        } as PortForwardingRuleInventory
        assert Q.New(VipNetworkServicesRefVO.class)
                .eq(VipNetworkServicesRefVO_.uuid, pf1Inv.getUuid())
                .select(VipNetworkServicesRefVO_.serviceType)
                .findValue() == VipUseForList.PORTFORWARDING_NETWORK_SERVICE_TYPE

        def pf2Inv = createPortForwardingRule{
            name = "pf-2"
            vipPortStart = 10
            vipPortEnd = 20
            protocolType = PortForwardingProtocolType.TCP.toString()
            sessionId = adminSession()
            vipUuid = vip.getUuid()
            allowedCidr= "0.0.0.0/0"
        } as PortForwardingRuleInventory
        assert Q.New(VipNetworkServicesRefVO.class)
                .eq(VipNetworkServicesRefVO_.vipUuid, vip.getUuid())
                .eq(VipNetworkServicesRefVO_.serviceType, VipUseForList.PORTFORWARDING_NETWORK_SERVICE_TYPE)
                .count() == 2L
        
        attachPortForwardingRule {
            ruleUuid = pf1Inv.uuid
            vmNicUuid  = vm1.getVmNics().get(0).uuid
        }
        assert Q.New(PortForwardingRuleVO.class)
                .eq(PortForwardingRuleVO_.uuid, pf1Inv.getUuid())
                .select(PortForwardingRuleVO_.vmNicUuid)
                .findValue() != null

        expect(AssertionError.class) {
            attachPortForwardingRule {
                ruleUuid = pf2Inv.uuid
                vmNicUuid  = vm1.getVmNics().get(0).uuid
            }
        }
        assert Q.New(PortForwardingRuleVO.class)
                .eq(PortForwardingRuleVO_.uuid, pf2Inv.getUuid())
                .select(PortForwardingRuleVO_.vmNicUuid)
                .findValue() == null

        detachPortForwardingRule {
            uuid = pf1Inv.uuid
        }
        //swap
        attachPortForwardingRule {
            ruleUuid = pf2Inv.uuid
            vmNicUuid  = vm1.getVmNics().get(0).uuid
        }
        assert Q.New(PortForwardingRuleVO.class)
                .eq(PortForwardingRuleVO_.uuid, pf2Inv.getUuid())
                .select(PortForwardingRuleVO_.vmNicUuid)
                .findValue() != null

        expect(AssertionError.class) {
            attachPortForwardingRule {
                ruleUuid = pf1Inv.uuid
                vmNicUuid  = vm1.getVmNics().get(0).uuid
            }
        }
        assert Q.New(PortForwardingRuleVO.class)
                .eq(PortForwardingRuleVO_.uuid, pf1Inv.getUuid())
                .select(PortForwardingRuleVO_.vmNicUuid)
                .findValue() == null
        
        deleteVip {
            uuid = vip.uuid
        }
    }

    void testAttachRuleWithSoloPrivatePortAndAllowedCidrToVm(){
        def vm1 = env.inventoryByName("vm1") as VmInstanceInventory
        def pub = env.inventoryByName("pubL3") as L3NetworkInventory

        def vip = createVip {
            name = "vip-1"
            l3NetworkUuid = pub.uuid
        } as VipInventory

        def pf1Inv = createPortForwardingRule{
            name = "pf-1"
            vipPortStart = 22
            privatePortStart = 11
            protocolType = PortForwardingProtocolType.TCP.toString()
            sessionId = adminSession()
            vipUuid = vip.getUuid()
            allowedCidr= "0.0.0.0/0"
        } as PortForwardingRuleInventory
        assert Q.New(VipNetworkServicesRefVO.class)
                .eq(VipNetworkServicesRefVO_.uuid, pf1Inv.getUuid())
                .select(VipNetworkServicesRefVO_.serviceType)
                .findValue() == VipUseForList.PORTFORWARDING_NETWORK_SERVICE_TYPE

        def pf2Inv = createPortForwardingRule{
            name = "pf-2"
            vipPortStart = 10
            vipPortEnd = 20
            protocolType = PortForwardingProtocolType.TCP.toString()
            sessionId = adminSession()
            vipUuid = vip.getUuid()
        } as PortForwardingRuleInventory
        assert Q.New(VipNetworkServicesRefVO.class)
                .eq(VipNetworkServicesRefVO_.vipUuid, vip.getUuid())
                .eq(VipNetworkServicesRefVO_.serviceType, VipUseForList.PORTFORWARDING_NETWORK_SERVICE_TYPE)
                .count() == 2L

        def pf3Inv = createPortForwardingRule{
            name = "pf-3"
            vipPortStart = 33
            privatePortStart = 11
            protocolType = PortForwardingProtocolType.TCP.toString()
            sessionId = adminSession()
            vipUuid = vip.getUuid()
        } as PortForwardingRuleInventory
        assert Q.New(VipNetworkServicesRefVO.class)
                .eq(VipNetworkServicesRefVO_.vipUuid, vip.getUuid())
                .eq(VipNetworkServicesRefVO_.serviceType, VipUseForList.PORTFORWARDING_NETWORK_SERVICE_TYPE)
                .count() == 3L

        attachPortForwardingRule {
            ruleUuid = pf1Inv.uuid
            vmNicUuid  = vm1.getVmNics().get(0).uuid
        }
        assert Q.New(PortForwardingRuleVO.class)
                .eq(PortForwardingRuleVO_.uuid, pf1Inv.getUuid())
                .select(PortForwardingRuleVO_.vmNicUuid)
                .findValue() != null

        expect(AssertionError.class) {
            attachPortForwardingRule {
                ruleUuid = pf2Inv.uuid
                vmNicUuid  = vm1.getVmNics().get(0).uuid
            }
        }
        assert Q.New(PortForwardingRuleVO.class)
                .eq(PortForwardingRuleVO_.uuid, pf2Inv.getUuid())
                .select(PortForwardingRuleVO_.vmNicUuid)
                .findValue() == null

        expect(AssertionError.class) {
            attachPortForwardingRule {
                ruleUuid = pf3Inv.uuid
                vmNicUuid  = vm1.getVmNics().get(0).uuid
            }
        }
        assert Q.New(PortForwardingRuleVO.class)
                .eq(PortForwardingRuleVO_.uuid, pf3Inv.getUuid())
                .select(PortForwardingRuleVO_.vmNicUuid)
                .findValue() == null

        detachPortForwardingRule {
            uuid = pf1Inv.uuid
        }
        //swap 1 and 2
        attachPortForwardingRule {
            ruleUuid = pf2Inv.uuid
            vmNicUuid  = vm1.getVmNics().get(0).uuid
        }
        assert Q.New(PortForwardingRuleVO.class)
                .eq(PortForwardingRuleVO_.uuid, pf2Inv.getUuid())
                .select(PortForwardingRuleVO_.vmNicUuid)
                .findValue() != null

        expect(AssertionError.class) {
            attachPortForwardingRule {
                ruleUuid = pf1Inv.uuid
                vmNicUuid  = vm1.getVmNics().get(0).uuid
            }
        }
        assert Q.New(PortForwardingRuleVO.class)
                .eq(PortForwardingRuleVO_.uuid, pf1Inv.getUuid())
                .select(PortForwardingRuleVO_.vmNicUuid)
                .findValue() == null

        detachPortForwardingRule {
            uuid = pf2Inv.uuid
        }
        // swap 1 and 3
        attachPortForwardingRule {
            ruleUuid = pf3Inv.uuid
            vmNicUuid  = vm1.getVmNics().get(0).uuid
        }
        assert Q.New(PortForwardingRuleVO.class)
                .eq(PortForwardingRuleVO_.uuid, pf3Inv.getUuid())
                .select(PortForwardingRuleVO_.vmNicUuid)
                .findValue() != null

        expect(AssertionError.class) {
            attachPortForwardingRule {
                ruleUuid = pf1Inv.uuid
                vmNicUuid  = vm1.getVmNics().get(0).uuid
            }
        }
        assert Q.New(PortForwardingRuleVO.class)
                .eq(PortForwardingRuleVO_.uuid, pf1Inv.getUuid())
                .select(PortForwardingRuleVO_.vmNicUuid)
                .findValue() == null

    }

    void testPackageAllowsRulesOfSeveralVips() {
        VmInstanceInventory vm = env.inventoryByName("vm1")
        L3NetworkInventory pub = env.inventoryByName("pubL3")
        String nic = vm.vmNics[0].uuid
        VipInventory vip = createVip {
            name = "vip-2"
            l3NetworkUuid = pub.uuid
        } as VipInventory
        PortForwardingRuleInventory rule = createPortForwardingRule {
            name = "of-another-vip"
            vipPortStart = 44
            privatePortStart = 12
            protocolType = PortForwardingProtocolType.TCP.toString()
            vipUuid = vip.uuid
        } as PortForwardingRuleInventory
        Closure attach = {
            attachPortForwardingRule {
                ruleUuid = rule.uuid
                vmNicUuid = nic
            }
        }
        Closure create = { int port ->
            createPortForwardingRule {
                name = "of-another-vip-" + port
                vipPortStart = port
                protocolType = PortForwardingProtocolType.TCP.toString()
                vipUuid = vip.uuid
                vmNicUuid = nic
            }
        }
        Closure refused = { Closure call ->
            expectApiFailure(call) {
                assert delegate.globalErrorCode == ORG_ZSTACK_NETWORK_SERVICE_PORTFORWARDING_10020
                assert delegate.details.contains(vm.uuid) && delegate.details.contains(vip.uuid)
            }
        }
        // the list of the dialog that attaches the rule
        Closure offered = {
            List<VmNicInventory> nics = getPortForwardingAttachableVmNics { ruleUuid = rule.uuid }
            return nics.any { it.uuid == nic }
        }
        refused(attach)
        refused { create(45) }
        assert !offered()

        List<Map<String, String>> asked = []
        Closure answer = { CheckDecider.Decision.DENY }
        StaticApplicationContext context = new StaticApplicationContext()
        context.beanFactory.registerSingleton("portForwarding.multipleVips", { Map<String, String> facts ->
            asked.add(facts)
            return answer()
        } as CheckDecider)
        LoadedFeaturePlugin plugin = new LoadedFeaturePlugin("sample", getClass().classLoader, [], [:], [], context)
        bean(DeclaredCheck.class).featurePluginLoaded(plugin)
        assert !offered()
        answer = { throw new RuntimeException("on purpose") }
        assert !offered()
        answer = { CheckDecider.Decision.ALLOW }
        assert offered()
        assert asked == [[vipUuid: vip.uuid, vmNicUuid: null, vmUuid: null]] * 3

        asked.clear()
        attach()
        create(45)
        assert asked == [[vipUuid: vip.uuid, vmNicUuid: nic, vmUuid: vm.uuid]] * 2
        bean(DeclaredCheck.class).featurePluginUnloading(plugin)

        assert Q.New(PortForwardingRuleVO.class).eq(PortForwardingRuleVO_.vmNicUuid, nic)
                .eq(PortForwardingRuleVO_.vipUuid, vip.uuid).count() == 2L
        refused { create(46) }
    }

    @Override
    void clean() {
        env.delete()
    }
}