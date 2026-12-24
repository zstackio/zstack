package org.zstack.test.integration.networkservice.provider.virtualrouter.loadbalancer

import org.springframework.http.HttpEntity
import org.zstack.core.db.DatabaseFacade
import org.zstack.core.db.Q
import org.zstack.header.network.service.NetworkServiceType
import org.zstack.network.service.eip.EipConstant
import org.zstack.network.service.lb.LoadBalancerConstants
import org.zstack.network.service.lb.LoadBalancerListenerCertificateRefVO
import org.zstack.network.service.lb.LoadBalancerListenerCertificateRefVO_
import org.zstack.network.service.portforwarding.PortForwardingConstant
import org.zstack.network.service.virtualrouter.lb.VirtualRouterLoadBalancerBackend
import org.zstack.network.service.virtualrouter.vyos.VyosConstants
import org.zstack.sdk.*
import org.zstack.test.integration.networkservice.provider.NetworkServiceProviderTest
import org.zstack.testlib.EnvSpec
import org.zstack.testlib.SubCase
import org.zstack.utils.data.SizeUnit
import org.zstack.utils.gson.JSONObjectUtil

/**
 * Created by shixin on 18-03-26.
 */
class AddCertificateToLoadBalancerHttpsCase extends SubCase{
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
            }

            vm {
                name = "vm"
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
            TestAddRemoveCertificateFromLoadBalancer()
            TestAddCertificateThenAddVmNic()
            TestChangeCertificateOfListener()
        }
    }

    void TestAddRemoveCertificateFromLoadBalancer(){
        L3NetworkInventory pubL3 = env.inventoryByName("pubL3")
        VmInstanceInventory vm = env.inventoryByName("vm")

        def cerStr = "Test certificate" as String
        CertificateInventory cerInv = createCertificate {
            name = "cer-1"
            certificate = cerStr
        }

        VipInventory vip = createVip {
            name = "test-vip"
            l3NetworkUuid = pubL3.uuid
        }
        LoadBalancerInventory lb = createLoadBalancer {
            name = "test-lb"
            vipUuid = vip.uuid
        }

        LoadBalancerListenerInventory listener = createLoadBalancerListener {
            protocol = "https"
            loadBalancerUuid = lb.uuid
            loadBalancerPort = 44
            instancePort = 22
            name = "test-listener"
            certificateUuid = cerInv.uuid
        }

        List<VirtualRouterLoadBalancerBackend.RefreshLbCmd> cmds = new ArrayList<>()
        env.afterSimulator(VirtualRouterLoadBalancerBackend.REFRESH_LB_PATH) { rsp, HttpEntity<String> e ->
            VirtualRouterLoadBalancerBackend.RefreshLbCmd cmd =
                    JSONObjectUtil.toObject(e.body, VirtualRouterLoadBalancerBackend.RefreshLbCmd.class)
            cmds.add(cmd)
            return rsp
        }

        addVmNicToLoadBalancer {
            listenerUuid = listener.uuid
            vmNicUuids = [vm.getVmNics().get(0).getUuid()]
        }

        assert cmds.size() == 1
        for (VirtualRouterLoadBalancerBackend.RefreshLbCmd cmd : cmds) {
            assert cmd.lbs.get(0).certificateUuid == cerInv.uuid
            assert cmd.lbs.get(0).mode == LoadBalancerConstants.LB_PROTOCOL_HTTPS
        }

        List<VirtualRouterLoadBalancerBackend.RefreshLbCmd> cmds1 = new ArrayList<>()
        env.afterSimulator(VirtualRouterLoadBalancerBackend.REFRESH_LB_PATH) { rsp, HttpEntity<String> e ->
            VirtualRouterLoadBalancerBackend.RefreshLbCmd cmd =
                    JSONObjectUtil.toObject(e.body, VirtualRouterLoadBalancerBackend.RefreshLbCmd.class)
            cmds1.add(cmd)
            return rsp
        }

        removeCertificateFromLoadBalancerListener {
            listenerUuid = listener.uuid
            certificateUuid = cerInv.uuid
        }
        assert cmds1.size() == 1
        assert cmds1.get(0).lbs.size() == 1
        for (VirtualRouterLoadBalancerBackend.LbTO lbto : cmds1.get(0).lbs) {
            assert lbto.certificateUuid == null
            assert lbto.mode == LoadBalancerConstants.LB_PROTOCOL_HTTPS
        }

        List<VirtualRouterLoadBalancerBackend.RefreshLbCmd> cmds2 = new ArrayList<>()
        env.afterSimulator(VirtualRouterLoadBalancerBackend.REFRESH_LB_PATH) { rsp, HttpEntity<String> e ->
            VirtualRouterLoadBalancerBackend.RefreshLbCmd cmd =
                    JSONObjectUtil.toObject(e.body, VirtualRouterLoadBalancerBackend.RefreshLbCmd.class)
            cmds2.add(cmd)
            return rsp
        }
        CertificateInventory cerInv2 = createCertificate {
            name = "cer-1"
            certificate = "cer-2"
        }
        addCertificateToLoadBalancerListener {
            certificateUuid = cerInv2.uuid
            listenerUuid = listener.uuid
        }
        assert cmds2.lbs.size() == 1
        for (VirtualRouterLoadBalancerBackend.LbTO lbto : cmds2.get(0).lbs) {
            assert lbto.certificateUuid == cerInv2.uuid
            assert lbto.mode == LoadBalancerConstants.LB_PROTOCOL_HTTPS
        }

        deleteLoadBalancer {
            uuid = lb.uuid
        }

        deleteVip {
            uuid = vip.uuid
        }

        deleteCertificate {
            uuid = cerInv.uuid
        }

        deleteCertificate {
            uuid = cerInv2.uuid
        }
    }

    void TestAddCertificateThenAddVmNic(){
        L3NetworkInventory pubL3 = env.inventoryByName("pubL3")
        VmInstanceInventory vm = env.inventoryByName("vm")

        def cerStr = "Test certificate" as String
        CertificateInventory cerInv = createCertificate {
            name = "cer-1"
            certificate = cerStr
        }

        VipInventory vip = createVip {
            name = "test-vip"
            l3NetworkUuid = pubL3.uuid
        }
        LoadBalancerInventory lb = createLoadBalancer {
            name = "test-lb"
            vipUuid = vip.uuid
        }

        LoadBalancerListenerInventory listener = createLoadBalancerListener {
            protocol = "https"
            loadBalancerUuid = lb.uuid
            loadBalancerPort = 44
            instancePort = 22
            name = "test-listener"
        }

        addCertificateToLoadBalancerListener {
            listenerUuid = listener.uuid
            certificateUuid = cerInv.uuid
        }

        List<VirtualRouterLoadBalancerBackend.RefreshLbCmd> cmds = new ArrayList<>()
        env.afterSimulator(VirtualRouterLoadBalancerBackend.REFRESH_LB_PATH) { rsp, HttpEntity<String> e ->
            VirtualRouterLoadBalancerBackend.RefreshLbCmd cmd =
                    JSONObjectUtil.toObject(e.body, VirtualRouterLoadBalancerBackend.RefreshLbCmd.class)
            cmds.add(cmd)
            return rsp
        }

        addVmNicToLoadBalancer {
            listenerUuid = listener.uuid
            vmNicUuids = [vm.getVmNics().get(0).getUuid()]
        }

        assert cmds.size() == 1
        for (VirtualRouterLoadBalancerBackend.RefreshLbCmd cmd : cmds) {
            assert cmd.lbs.get(0).certificateUuid == cerInv.uuid
            assert cmd.lbs.get(0).mode == LoadBalancerConstants.LB_PROTOCOL_HTTPS
        }

        List<VirtualRouterLoadBalancerBackend.RefreshLbCmd> cmds1 = new ArrayList<>()
        env.afterSimulator(VirtualRouterLoadBalancerBackend.REFRESH_LB_PATH) { rsp, HttpEntity<String> e ->
            VirtualRouterLoadBalancerBackend.RefreshLbCmd cmd =
                    JSONObjectUtil.toObject(e.body, VirtualRouterLoadBalancerBackend.RefreshLbCmd.class)
            cmds1.add(cmd)
            return rsp
        }

        removeCertificateFromLoadBalancerListener {
            listenerUuid = listener.uuid
            certificateUuid = cerInv.uuid
        }
        assert cmds1.size() == 1
        assert cmds1.get(0).lbs.size() == 1
        for (VirtualRouterLoadBalancerBackend.LbTO lbto : cmds1.get(0).lbs) {
            assert lbto.certificateUuid == null
            assert lbto.mode == LoadBalancerConstants.LB_PROTOCOL_HTTPS
        }

        deleteLoadBalancer {
            uuid = lb.uuid
        }

        deleteVip {
            uuid = vip.uuid
        }

        deleteCertificate {
            uuid = cerInv.uuid
        }
    }

    void TestChangeCertificateOfListener() {
        L3NetworkInventory pubL3 = env.inventoryByName("pubL3")
        VmInstanceInventory vm = env.inventoryByName("vm")
        def certificateOf = { String accountSession, String text ->
            createCertificate {
                name = text
                certificate = text
                sessionId = accountSession
            } as CertificateInventory
        }
        AccountInventory account = createAccount {
            name = "listener-owner"
            password = "password"
        }
        String owner = logInByAccount {
            accountName = account.name
            password = "password"
        }.uuid
        CertificateInventory first = certificateOf(owner, "first")
        CertificateInventory second = certificateOf(owner, "second")
        CertificateInventory foreign = certificateOf(adminSession(), "foreign")

        VipInventory vip = createVip {
            name = "test-vip"
            l3NetworkUuid = pubL3.uuid
        }
        LoadBalancerInventory lb = createLoadBalancer {
            name = "test-lb"
            vipUuid = vip.uuid
        }
        LoadBalancerListenerInventory tcp = createLoadBalancerListener {
            protocol = "tcp"
            loadBalancerUuid = lb.uuid
            loadBalancerPort = 45
            instancePort = 22
            name = "tcp-listener"
        }
        LoadBalancerListenerInventory listener = createLoadBalancerListener {
            protocol = "https"
            loadBalancerUuid = lb.uuid
            loadBalancerPort = 44
            instancePort = 22
            name = "test-listener"
            certificateUuid = first.uuid
        }
        addVmNicToLoadBalancer {
            listenerUuid = listener.uuid
            vmNicUuids = [vm.getVmNics().get(0).getUuid()]
        }
        [tcp, listener].each { LoadBalancerListenerInventory l ->
            changeResourceOwner {
                resourceUuid = l.uuid
                accountUuid = account.uuid
            }
        }

        List<VirtualRouterLoadBalancerBackend.LbTO> sent = Collections.synchronizedList([])
        String refused = "none"
        env.afterSimulator(VirtualRouterLoadBalancerBackend.REFRESH_LB_PATH) { rsp, HttpEntity<String> e ->
            def cmd = JSONObjectUtil.toObject(e.body, VirtualRouterLoadBalancerBackend.RefreshLbCmd.class)
            def changed = cmd.lbs.findAll { it.listenerUuid == listener.uuid }
            sent.addAll(changed)
            if (changed.any { it.certificateUuid == refused }) {
                rsp.success = false
                rsp.error = "the key does not belong to the certificate"
            }
            return rsp
        }
        def change = { LoadBalancerListenerInventory l, Map fields ->
            sent.clear()
            def action = new ChangeLoadBalancerListenerAction(fields)
            action.uuid = l.uuid
            action.sessionId = owner
            return action.call()
        }
        def bound = {
            Q.New(LoadBalancerListenerCertificateRefVO.class).select(LoadBalancerListenerCertificateRefVO_.certificateUuid)
                    .eq(LoadBalancerListenerCertificateRefVO_.listenerUuid, listener.uuid).listValues()
        }

        // one step: the router never hears of the listener without a certificate
        def result = change(listener, [certificateUuid: second.uuid])
        assert result.error == null
        assert result.value.inventory.certificateRefs*.certificateUuid == [second.uuid]
        assert bound() == [second.uuid]
        assert sent*.certificateUuid == [second.uuid]

        // without the field, or with the certificate it has, the listener keeps its certificate
        assert change(listener, [maxConnection: 1234]).error == null
        assert sent*.certificateUuid == [second.uuid]
        assert change(listener, [certificateUuid: second.uuid]).error == null
        assert sent.isEmpty()
        assert bound() == [second.uuid]

        // the router refuses the new one and gets the old one again
        refused = first.uuid
        assert change(listener, [certificateUuid: first.uuid]).error != null
        assert sent*.certificateUuid == [first.uuid, second.uuid]
        assert bound() == [second.uuid]
        refused = "none"

        // refused before anything is changed: not the account's own, no certificate, no HTTPS listener
        [foreign.uuid, tcp.uuid].each { String uuid ->
            assert change(listener, [certificateUuid: uuid]).error != null
        }
        assert change(tcp, [certificateUuid: first.uuid]).error.globalErrorCode == "ORG_ZSTACK_NETWORK_SERVICE_LB_10096"
        assert sent.isEmpty()
        assert bound() == [second.uuid]

        // a listener whose certificate was taken off gets one the same way
        removeCertificateFromLoadBalancerListener {
            listenerUuid = listener.uuid
            certificateUuid = second.uuid
        }
        assert change(listener, [certificateUuid: first.uuid]).error == null
        assert bound() == [first.uuid]

        deleteLoadBalancer { uuid = lb.uuid }
        deleteVip { uuid = vip.uuid }
        [first, second, foreign].each { CertificateInventory c -> deleteCertificate { uuid = c.uuid } }
        deleteAccount { uuid = account.uuid }
    }

    @Override
    void clean() {
        env.delete()
    }

}
