package org.zstack.test.integration.networkservice.provider.virtualrouter.loadbalancer

import org.springframework.http.HttpEntity
import org.zstack.appliancevm.ApplianceVmVO
import org.zstack.core.db.DatabaseFacade
import org.zstack.core.db.Q
import org.zstack.core.db.SQL
import org.zstack.header.network.service.NetworkServiceType
import org.zstack.network.service.eip.EipConstant
import org.zstack.network.service.lb.LoadBalancerConstants
import org.zstack.network.service.lb.LoadBalancerListenerVO
import org.zstack.network.service.lb.LoadBalancerSystemTags
import org.zstack.network.service.lb.LoadBalancerVO
import org.zstack.network.service.portforwarding.PortForwardingConstant
import org.zstack.network.service.vip.VipVO
import org.zstack.network.service.virtualrouter.VirtualRouterConstant
import org.zstack.network.service.virtualrouter.VirtualRouterVmVO
import org.zstack.network.service.virtualrouter.VirtualRouterVmVO_
import org.zstack.network.service.virtualrouter.lb.VirtualRouterLoadBalancerBackend
import org.zstack.network.service.virtualrouter.lb.VirtualRouterLoadBalancerRefVO
import org.zstack.network.service.virtualrouter.vyos.VyosConstants
import org.zstack.sdk.*
import org.zstack.test.integration.networkservice.provider.NetworkServiceProviderTest
import org.zstack.testlib.EnvSpec
import org.zstack.testlib.SubCase
import org.zstack.utils.data.SizeUnit
import org.zstack.utils.gson.JSONObjectUtil

import java.util.stream.Collectors
/**
 * Created by heathhose on 17-5-5.
 */
class VirtualRouterLoadBalancerUDPCase extends SubCase{
    DatabaseFacade dbf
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
                        name = "l3"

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

                lb {
                    name = "lb"
                    useVip("pubL3")

                    listener {
                        protocol = "udp"
                        loadBalancerPort = 8000
                        instancePort = 8000
                        useVmNic("vm", "l3")
                        useVmNic("vm2", "l3")
                        systemTags = ["healthCheckTarget::udp:8000"]
                    }
                    listener {
                        protocol = "tcp"
                        loadBalancerPort = 10000
                        instancePort = 10000
                        useVmNic("vm", "l3")
                        useVmNic("vm2", "l3")
                    }
                }
            }

            vm {
                name = "vm"
                useImage("image")
                useL3Networks("l3")
                useInstanceOffering("instanceOffering")
            }

            vm {
                name = "vm2"
                useImage("image")
                useL3Networks("l3")
                useInstanceOffering("instanceOffering")
            }
        }
    }

    @Override
    void test() {
        dbf = bean(DatabaseFacade.class)
        env.create {
            TestCreateLoadBalancerListener()
            TestUdpCrossProtocolHealthCheck()

            TestVirtualRouterDownReconnectVm()
            TestLoadBalancerListenerReservedPort()
            //TestUpdateLoadBalancerCase()
            //TestDeleteLoadBalancerListener()
        }
    }

    void TestCreateLoadBalancerListener() {
        L3NetworkInventory pubL3 = env.inventoryByName("pubL3")
        VmInstanceInventory vm = env.inventoryByName("vm")
        LoadBalancerInventory lb = env.inventoryByName("lb")

        LoadBalancerListenerInventory listener = createLoadBalancerListener {
            protocol = "udp"
            loadBalancerUuid = lb.uuid
            loadBalancerPort = 10000
            instancePort = 10000
            name = "test-listener"
            //systemTags = ["healthCheckTarget::udp:22"]
        }
        def count = 0
        VirtualRouterLoadBalancerBackend.RefreshLbCmd cmd = null
        env.afterSimulator(VirtualRouterLoadBalancerBackend.REFRESH_LB_PATH) { rsp, HttpEntity<String> e ->
            cmd = JSONObjectUtil.toObject(e.body, VirtualRouterLoadBalancerBackend.RefreshLbCmd.class)
            count++
            return rsp
        }

        addVmNicToLoadBalancer {
            listenerUuid = listener.uuid
            vmNicUuids = [vm.getVmNics().get(0).getUuid()]
        }

        assert count == 1
        assert cmd.lbs.size() == 3
        count = 0
        for (VirtualRouterLoadBalancerBackend.LbTO lbtemp in cmd.lbs) {
            if (lbtemp.getParameters().contains("healthCheckTarget::udp:default")) {
                count++
            }
        }
        assert count == 1

        count = 0
        cmd = null
        ChangeLoadBalancerListenerAction changeAction = new ChangeLoadBalancerListenerAction()
        changeAction.uuid = listener.uuid
        changeAction.healthCheckProtocol = "none"
        changeAction.sessionId = adminSession()
        ChangeLoadBalancerListenerAction.Result changeResult = changeAction.call()
        assert changeResult.error == null
        assert LoadBalancerSystemTags.HEALTH_TARGET.getTokenByResourceUuid(listener.uuid,
                LoadBalancerSystemTags.HEALTH_TARGET_TOKEN) == "none:default"
        assert count == 1
        assert cmd.lbs.any { VirtualRouterLoadBalancerBackend.LbTO lbtemp ->
            lbtemp.listenerUuid == listener.uuid && lbtemp.getParameters().contains("healthCheckTarget::none:default")
        }

        changeAction.healthCheckProtocol = null
        changeAction.healthCheckTarget = "10000"
        changeResult = changeAction.call()
        assert changeResult.error != null
        assert LoadBalancerSystemTags.HEALTH_TARGET.getTokenByResourceUuid(listener.uuid,
                LoadBalancerSystemTags.HEALTH_TARGET_TOKEN) == "none:default"

        deleteLoadBalancerListener {
            uuid = listener.uuid
        }

        LoadBalancerListenerInventory listenerWithSpecificHealthTarget = createLoadBalancerListener {
            protocol = "udp"
            loadBalancerUuid = lb.uuid
            loadBalancerPort = 10002
            instancePort = 10002
            name = "test-listener-specific-health-target"
            systemTags = ["healthCheckTarget::udp:10002"]
        }

        changeAction = new ChangeLoadBalancerListenerAction()
        changeAction.uuid = listenerWithSpecificHealthTarget.uuid
        changeAction.healthCheckProtocol = "none"
        changeAction.sessionId = adminSession()
        changeResult = changeAction.call()
        assert changeResult.error == null
        assert LoadBalancerSystemTags.HEALTH_TARGET.getTokenByResourceUuid(listenerWithSpecificHealthTarget.uuid,
                LoadBalancerSystemTags.HEALTH_TARGET_TOKEN) == "none:default"

        deleteLoadBalancerListener {
            uuid = listenerWithSpecificHealthTarget.uuid
        }

        CreateLoadBalancerListenerAction badTcpDisabledHealthCheckAction = new CreateLoadBalancerListenerAction()
        badTcpDisabledHealthCheckAction.loadBalancerUuid = lb.uuid
        badTcpDisabledHealthCheckAction.name = "test-tcp-listener-none-health-check"
        badTcpDisabledHealthCheckAction.loadBalancerPort = 10001
        badTcpDisabledHealthCheckAction.instancePort = 10001
        badTcpDisabledHealthCheckAction.protocol = "tcp"
        badTcpDisabledHealthCheckAction.healthCheckProtocol = "none"
        badTcpDisabledHealthCheckAction.sessionId = adminSession()
        CreateLoadBalancerListenerAction.Result badTcpDisabledHealthCheckResult = badTcpDisabledHealthCheckAction.call()
        assert badTcpDisabledHealthCheckResult.error != null

        badTcpDisabledHealthCheckAction.healthCheckProtocol = null
        badTcpDisabledHealthCheckAction.systemTags = ["healthCheckTarget::none:default"]
        badTcpDisabledHealthCheckResult = badTcpDisabledHealthCheckAction.call()
        assert badTcpDisabledHealthCheckResult.error != null

        LoadBalancerListenerInventory tcpListener = createLoadBalancerListener {
            protocol = "tcp"
            loadBalancerUuid = lb.uuid
            loadBalancerPort = 10003
            instancePort = 10003
            name = "test-tcp-listener-invalid-none-health-check-tag"
        }
        CreateSystemTagAction invalidTcpNoneTargetAction = new CreateSystemTagAction()
        invalidTcpNoneTargetAction.resourceUuid = tcpListener.uuid
        invalidTcpNoneTargetAction.resourceType = LoadBalancerListenerVO.simpleName
        invalidTcpNoneTargetAction.tag = "healthCheckTarget::none:default"
        invalidTcpNoneTargetAction.sessionId = adminSession()
        CreateSystemTagAction.Result invalidTcpNoneTargetResult = invalidTcpNoneTargetAction.call()
        assert invalidTcpNoneTargetResult.error != null
        assert invalidTcpNoneTargetResult.error.globalErrorCode == "ORG_ZSTACK_NETWORK_SERVICE_LB_10193"
        deleteLoadBalancerListener {
            uuid = tcpListener.uuid
        }

        CreateLoadBalancerListenerAction badDisabledHealthCheckAction = new CreateLoadBalancerListenerAction()
        badDisabledHealthCheckAction.loadBalancerUuid = lb.uuid
        badDisabledHealthCheckAction.name = "test-listener-none-specific-port"
        badDisabledHealthCheckAction.loadBalancerPort = 10001
        badDisabledHealthCheckAction.instancePort = 10001
        badDisabledHealthCheckAction.protocol = "udp"
        badDisabledHealthCheckAction.healthCheckProtocol = "none"
        badDisabledHealthCheckAction.systemTags = ["healthCheckTarget::none:10001"]
        badDisabledHealthCheckAction.sessionId = adminSession()
        CreateLoadBalancerListenerAction.Result badDisabledHealthCheckResult = badDisabledHealthCheckAction.call()
        assert badDisabledHealthCheckResult.error != null

        badDisabledHealthCheckAction.healthCheckProtocol = null
        badDisabledHealthCheckAction.systemTags = ["healthCheckTarget::udp:default", "healthCheckTarget::none:default"]
        badDisabledHealthCheckResult = badDisabledHealthCheckAction.call()
        assert badDisabledHealthCheckResult.error != null

        LoadBalancerListenerInventory listenerWithDisabledHealthCheck = createLoadBalancerListener {
            protocol = "udp"
            healthCheckProtocol = "none"
            loadBalancerUuid = lb.uuid
            loadBalancerPort = 10001
            instancePort = 10001
            name = "test-listener-none-health-check"
        }

        count = 0
        cmd = null

        addVmNicToLoadBalancer {
            listenerUuid = listenerWithDisabledHealthCheck.uuid
            vmNicUuids = [vm.getVmNics().get(0).getUuid()]
        }

        assert count == 1
        assert LoadBalancerSystemTags.HEALTH_TARGET.getTokenByResourceUuid(listenerWithDisabledHealthCheck.uuid,
                LoadBalancerSystemTags.HEALTH_TARGET_TOKEN) == "none:default"
        assert cmd.lbs.any { VirtualRouterLoadBalancerBackend.LbTO lbtemp ->
            lbtemp.listenerUuid == listenerWithDisabledHealthCheck.uuid && lbtemp.getParameters().contains("healthCheckTarget::none:default")
        }

        deleteLoadBalancerListener {
            uuid = listenerWithDisabledHealthCheck.uuid
        }
    }

    void TestUdpCrossProtocolHealthCheck() {
        VmInstanceInventory vm = env.inventoryByName("vm")
        LoadBalancerInventory lb = env.inventoryByName("lb")
        VirtualRouterVmVO vr = dbf.listAll(VirtualRouterVmVO.class).get(0)
        String originalGuestOsType = vr.getGuestOsType()

        VirtualRouterLoadBalancerBackend.RefreshLbCmd lastCmd = null
        env.afterSimulator(VirtualRouterLoadBalancerBackend.REFRESH_LB_PATH) { rsp, HttpEntity<String> e ->
            lastCmd = JSONObjectUtil.toObject(e.body, VirtualRouterLoadBalancerBackend.RefreshLbCmd.class)
            return rsp
        }

        // 1. Create UDP listener with TCP health check on independent port 8080
        LoadBalancerListenerInventory udpTcpHcListener = createLoadBalancerListener {
            protocol = "udp"
            loadBalancerUuid = lb.uuid
            loadBalancerPort = 10053
            instancePort = 30398
            name = "udp-tcp-hc"
            healthCheckProtocol = "tcp"
            healthCheckTarget = "8080"
        }
        assert LoadBalancerSystemTags.HEALTH_TARGET.getTokenByResourceUuid(udpTcpHcListener.uuid,
                LoadBalancerSystemTags.HEALTH_TARGET_TOKEN) == "tcp:8080"
        assert !LoadBalancerSystemTags.HEALTH_PARAMETER.hasTag(udpTcpHcListener.uuid)

        lastCmd = null
        addVmNicToLoadBalancer {
            listenerUuid = udpTcpHcListener.uuid
            vmNicUuids = [vm.getVmNics().get(0).getUuid()]
        }
        assert lastCmd != null
        assert lastCmd.lbs.any { VirtualRouterLoadBalancerBackend.LbTO to ->
            to.listenerUuid == udpTcpHcListener.uuid &&
                    to.mode == "udp" &&
                    to.getParameters().contains("healthCheckTarget::tcp:8080")
        }

        // 2. Create UDP listener with HTTP health check missing healthCheckURI must fail (LB_10063)
        CreateLoadBalancerListenerAction missingUriAction = new CreateLoadBalancerListenerAction()
        missingUriAction.loadBalancerUuid = lb.uuid
        missingUriAction.name = "udp-http-hc-missing-uri"
        missingUriAction.loadBalancerPort = 10054
        missingUriAction.instancePort = 30398
        missingUriAction.protocol = "udp"
        missingUriAction.healthCheckProtocol = "http"
        missingUriAction.healthCheckTarget = "8080"
        missingUriAction.sessionId = adminSession()
        def missingUriRes = missingUriAction.call()
        assert missingUriRes.error != null
        assert missingUriRes.error.globalErrorCode == "ORG_ZSTACK_NETWORK_SERVICE_LB_10063"

        // 3. Create UDP listener with HTTP health check (GET /healthz, http_2xx,http_3xx, port 8080)
        LoadBalancerListenerInventory udpHttpHcListener = createLoadBalancerListener {
            protocol = "udp"
            loadBalancerUuid = lb.uuid
            loadBalancerPort = 10054
            instancePort = 30398
            name = "udp-http-hc"
            healthCheckProtocol = "http"
            healthCheckTarget = "8080"
            healthCheckMethod = "GET"
            healthCheckURI = "/healthz"
            healthCheckHttpCode = "http_2xx,http_3xx"
        }
        assert LoadBalancerSystemTags.HEALTH_TARGET.getTokenByResourceUuid(udpHttpHcListener.uuid,
                LoadBalancerSystemTags.HEALTH_TARGET_TOKEN) == "http:8080"
        assert LoadBalancerSystemTags.HEALTH_PARAMETER.getTokenByResourceUuid(udpHttpHcListener.uuid,
                LoadBalancerSystemTags.HEALTH_PARAMETER_TOKEN) == "GET:/healthz:http_2xx,http_3xx"

        lastCmd = null
        addVmNicToLoadBalancer {
            listenerUuid = udpHttpHcListener.uuid
            vmNicUuids = [vm.getVmNics().get(0).getUuid()]
        }
        assert lastCmd != null
        assert lastCmd.lbs.any { VirtualRouterLoadBalancerBackend.LbTO to ->
            to.listenerUuid == udpHttpHcListener.uuid &&
                    to.mode == "udp" &&
                    to.getParameters().contains("healthCheckTarget::http:8080") &&
                    to.getParameters().contains("healthCheckParameter::GET:/healthz:http_2xx,http_3xx")
        }

        // 4. Switch protocols via ChangeLoadBalancerListener on UDP listener:
        //    http:8080 -> udp:default (deletes HEALTH_PARAMETER)
        changeLoadBalancerListener {
            uuid = udpHttpHcListener.uuid
            healthCheckProtocol = "udp"
            healthCheckTarget = "default"
        }
        assert LoadBalancerSystemTags.HEALTH_TARGET.getTokenByResourceUuid(udpHttpHcListener.uuid,
                LoadBalancerSystemTags.HEALTH_TARGET_TOKEN) == "udp:default"
        assert !LoadBalancerSystemTags.HEALTH_PARAMETER.hasTag(udpHttpHcListener.uuid)

        //    udp:default -> http:8080 without URI must fail
        ChangeLoadBalancerListenerAction badSwitchToHttp = new ChangeLoadBalancerListenerAction()
        badSwitchToHttp.uuid = udpHttpHcListener.uuid
        badSwitchToHttp.healthCheckProtocol = "http"
        badSwitchToHttp.healthCheckTarget = "8080"
        badSwitchToHttp.sessionId = adminSession()
        assert badSwitchToHttp.call().error != null

        //    udp:default -> http:8080 with URI creates HEALTH_PARAMETER cleanly (no NPE)
        lastCmd = null
        changeLoadBalancerListener {
            uuid = udpHttpHcListener.uuid
            healthCheckProtocol = "http"
            healthCheckTarget = "8080"
            healthCheckMethod = "GET"
            healthCheckURI = "/ready"
            healthCheckHttpCode = "http_2xx"
        }
        assert LoadBalancerSystemTags.HEALTH_TARGET.getTokenByResourceUuid(udpHttpHcListener.uuid,
                LoadBalancerSystemTags.HEALTH_TARGET_TOKEN) == "http:8080"
        assert LoadBalancerSystemTags.HEALTH_PARAMETER.getTokenByResourceUuid(udpHttpHcListener.uuid,
                LoadBalancerSystemTags.HEALTH_PARAMETER_TOKEN) == "GET:/ready:http_2xx"
        assert lastCmd != null
        assert lastCmd.lbs.any { VirtualRouterLoadBalancerBackend.LbTO to ->
            to.listenerUuid == udpHttpHcListener.uuid &&
                    to.getParameters().contains("healthCheckTarget::http:8080") &&
                    to.getParameters().contains("healthCheckParameter::GET:/ready:http_2xx")
        }

        //    http:8080 -> none (resets target to default and deletes HEALTH_PARAMETER)
        changeLoadBalancerListener {
            uuid = udpHttpHcListener.uuid
            healthCheckProtocol = "none"
        }
        assert LoadBalancerSystemTags.HEALTH_TARGET.getTokenByResourceUuid(udpHttpHcListener.uuid,
                LoadBalancerSystemTags.HEALTH_TARGET_TOKEN) == "none:default"
        assert !LoadBalancerSystemTags.HEALTH_PARAMETER.hasTag(udpHttpHcListener.uuid)

        //    none:default -> tcp:9090 in a single change call (must not transiently fail none:9090 validation)
        changeLoadBalancerListener {
            uuid = udpHttpHcListener.uuid
            healthCheckProtocol = "tcp"
            healthCheckTarget = "9090"
        }
        assert LoadBalancerSystemTags.HEALTH_TARGET.getTokenByResourceUuid(udpHttpHcListener.uuid,
                LoadBalancerSystemTags.HEALTH_TARGET_TOKEN) == "tcp:9090"

        //    tcp:9090 -> https:8443 on openEuler VR
        try {
            SQL.New(VirtualRouterVmVO.class)
                    .eq(VirtualRouterVmVO_.uuid, vr.getUuid())
                    .set(VirtualRouterVmVO_.guestOsType, VirtualRouterConstant.X86_VPC_EULER_GUEST_OS_TYPE)
                    .update()

            changeLoadBalancerListener {
                uuid = udpHttpHcListener.uuid
                healthCheckProtocol = "https"
                healthCheckTarget = "8443"
                healthCheckURI = "/secure"
            }
            assert LoadBalancerSystemTags.HEALTH_TARGET.getTokenByResourceUuid(udpHttpHcListener.uuid,
                    LoadBalancerSystemTags.HEALTH_TARGET_TOKEN) == "https:8443"
            assert LoadBalancerSystemTags.HEALTH_PARAMETER.getTokenByResourceUuid(udpHttpHcListener.uuid,
                    LoadBalancerSystemTags.HEALTH_PARAMETER_TOKEN) == "HEAD:/secure:http_2xx"
        } finally {
            SQL.New(VirtualRouterVmVO.class)
                    .eq(VirtualRouterVmVO_.uuid, vr.getUuid())
                    .set(VirtualRouterVmVO_.guestOsType, originalGuestOsType)
                    .update()
        }

        deleteLoadBalancerListener {
            uuid = udpTcpHcListener.uuid
        }
        deleteLoadBalancerListener {
            uuid = udpHttpHcListener.uuid
        }
    }

    void TestVirtualRouterDownReconnectVm(){
        // test a lb with multiple listeners, once the vr destroyed and recreated,
        // database has only one VirtualRouterLoadBalancerRefVO for the lb and vr
        assert dbf.count(VirtualRouterLoadBalancerRefVO.class) == 1
        ApplianceVmVO vr = dbf.listAll(ApplianceVmVO.class).get(0)
        VmInstanceInventory vm = env.inventoryByName("vm")
        LoadBalancerInventory load = env.inventoryByName("lb")
        destroyVmInstance {
            uuid = vr.uuid
        }

        assert dbf.count(VirtualRouterVmVO.class) == 0
        assert dbf.count(VirtualRouterLoadBalancerRefVO.class) == 0

        rebootVmInstance {
            uuid = vm.uuid
        }

        List<VirtualRouterLoadBalancerRefVO> list = dbf.listAll(VirtualRouterLoadBalancerRefVO.class)
        assert list.size() == 1
        assert list.get(0).getLoadBalancerUuid() == load.getUuid()
        LoadBalancerVO lb = dbFindByUuid(list.get(0).getLoadBalancerUuid(),LoadBalancerVO.class)
        assert !lb.getListeners().isEmpty()
        assert lb.getListeners().size() == 2
        if (8000 == lb.getListeners().toArray()[0].getInstancePort()) {
            assert LoadBalancerConstants.LB_PROTOCOL_UDP == lb.getListeners().toArray()[0].getProtocol()
            assert LoadBalancerConstants.LB_PROTOCOL_TCP == lb.getListeners().toArray()[1].getProtocol()
        } else {
            assert LoadBalancerConstants.LB_PROTOCOL_UDP == lb.getListeners().toArray()[1].getProtocol()
            assert LoadBalancerConstants.LB_PROTOCOL_TCP == lb.getListeners().toArray()[0].getProtocol()
        }
    }

    void TestLoadBalancerListenerReservedPort() {
        LoadBalancerInventory lb = env.inventoryByName("lb")

        /* normal vip can used all reserved port */
        createLoadBalancerListener {
            protocol = "udp"
            loadBalancerUuid = lb.uuid
            loadBalancerPort = 53
            instancePort = 10000
            name = "test-listener"
        }

        createLoadBalancerListener {
            protocol = "tcp"
            loadBalancerUuid = lb.uuid
            loadBalancerPort = 53
            instancePort = 10000
            name = "test-listener"
        }

        createLoadBalancerListener {
            protocol = "udp"
            loadBalancerUuid = lb.uuid
            loadBalancerPort = 68
            instancePort = 10000
            name = "test-listener"
        }

        createLoadBalancerListener {
            protocol = "udp"
            loadBalancerUuid = lb.uuid
            loadBalancerPort = 500
            instancePort = 10000
            name = "test-listener"
        }

        createLoadBalancerListener {
            protocol = "udp"
            loadBalancerUuid = lb.uuid
            loadBalancerPort = 4500
            instancePort = 10000
            name = "test-listener"
        }

        /* system vip can not use reserved port */
        VirtualRouterVmInventory vr = queryVirtualRouterVm {}[0]
        VmNicInventory pubNic = vr.getVmNics().stream().filter{nic -> nic.l3NetworkUuid == vr.getPublicNetworkUuid()}.collect(Collectors.toList()) [0]
        VipVO pubVip = Q.New(VipVO.class).list().stream().filter{ v -> v.ip == pubNic.ip}.collect(Collectors.toList()) [0]
        LoadBalancerInventory lb2 = createLoadBalancer {
            name = "test-lb-2"
            vipUuid = pubVip.uuid
        }

        expect (AssertionError.class) {
            createLoadBalancerListener {
                protocol = "udp"
                loadBalancerUuid = lb2.uuid
                loadBalancerPort = 53
                instancePort = 10000
                name = "test-listener"
            }
        }

        expect (AssertionError.class) {
            createLoadBalancerListener {
                protocol = "tcp"
                loadBalancerUuid = lb2.uuid
                loadBalancerPort = 53
                instancePort = 10000
                name = "test-listener"
            }
        }

        expect (AssertionError.class) {
            createLoadBalancerListener {
                protocol = "udp"
                loadBalancerUuid = lb2.uuid
                loadBalancerPort = 123
                instancePort = 10000
                name = "test-listener"
            }
        }
    }

    @Override
    void clean() {
        env.delete()
    }

}
