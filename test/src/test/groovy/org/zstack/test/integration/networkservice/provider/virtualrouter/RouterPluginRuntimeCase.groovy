package org.zstack.test.integration.networkservice.provider.virtualrouter

import org.springframework.beans.factory.BeanCreationException
import org.springframework.http.HttpEntity
import org.zstack.core.cloudbus.CloudBus
import org.zstack.header.message.MessageReply
import org.zstack.header.vm.VmInstanceConstant
import org.zstack.network.service.virtualrouter.VirtualRouterAsyncHttpCallMsg
import org.zstack.core.db.Q
import org.zstack.header.network.service.NetworkServiceType
import org.zstack.network.service.virtualrouter.RouterPluginServices
import org.zstack.network.service.virtualrouter.VirtualRouterVmVO
import org.zstack.network.service.virtualrouter.VirtualRouterVmVO_
import org.zstack.network.service.virtualrouter.vyos.VyosConstants
import org.zstack.test.integration.networkservice.provider.NetworkServiceProviderTest
import org.zstack.testlib.EnvSpec
import org.zstack.testlib.SubCase
import org.zstack.utils.data.SizeUnit


/**
 * The router plugin runtime of the management node: while no plugin has a router part, routers are never contacted
 * for plugins; the plugin services reach only feature plugin beans, and router messages never reach the runtime.
 */
class RouterPluginRuntimeCase extends SubCase {
    EnvSpec env

    @Override
    void clean() {
        env.delete()
    }

    @Override
    void setup() {
        useSpring(NetworkServiceProviderTest.springSpec)
    }

    @Override
    void environment() {
        env = env {
            instanceOffering {
                name = "instanceOffering"
                memory = SizeUnit.MEGABYTE.toByte(512)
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

                image {
                    name = "vr-image"
                    url = "http://zstack.org/download/vr.qcow2"
                }
            }

            zone {
                name = "zone"

                cluster {
                    name = "cluster"
                    hypervisorType = "KVM"

                    kvm {
                        name = "kvm"
                        managementIp = "127.0.0.1"
                        username = "root"
                        password = "password"
                        totalCpu = 8
                        totalMem = SizeUnit.GIGABYTE.toByte(8)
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
                            types = [NetworkServiceType.DHCP.toString(), NetworkServiceType.DNS.toString(),
                                     NetworkServiceType.SNAT.toString()]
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
                    name = "vr"
                    memory = SizeUnit.MEGABYTE.toByte(512)
                    cpu = 1
                    useManagementL3Network("pubL3")
                    usePublicL3Network("pubL3")
                    useImage("vr-image")
                }
            }

            vm {
                name = "vm"
                useImage("image")
                useInstanceOffering("instanceOffering")
                useL3Networks("l3")
            }
        }
    }

    @Override
    void test() {
        env.create {
            testNoRouterPartMeansNoPluginTraffic()
            testPlatformPathsStayClosed()
        }
    }

    void testNoRouterPartMeansNoPluginTraffic() {
        int calls = 0
        ["/pluginruntime/echo", "/pluginruntime/reconcile", "/pluginruntime/apply"].each { path ->
            env.afterSimulator(path) { rsp, HttpEntity<String> e ->
                calls++
                return rsp
            }
        }
        String vr = Q.New(VirtualRouterVmVO.class).select(VirtualRouterVmVO_.uuid).findValue()
        reconnectVirtualRouter {
            vmInstanceUuid = vr
        }
        rebootVmInstance {
            uuid = vr
        }
        assert calls == 0
    }

    void testPlatformPathsStayClosed() {
        // the services come only by injection into a feature plugin's bean
        try {
            bean(RouterPluginServices.class)
            assert false: "a lookup without injection got router plugin services"
        } catch (BeanCreationException ignored) {
        }

        // a plugin may send router messages, but not to the runtime or another plugin's program
        String vr = Q.New(VirtualRouterVmVO.class).select(VirtualRouterVmVO_.uuid).findValue()
        CloudBus bus = bean(CloudBus.class)
        int calls = 0
        env.afterSimulator("/pluginruntime/fillins") { rsp, HttpEntity<String> e ->
            calls++
            return rsp
        }
        ["/pluginruntime/fillins", "/plugin/other-plugin/op", "//pluginruntime/reconcile"].each { path ->
            VirtualRouterAsyncHttpCallMsg msg = new VirtualRouterAsyncHttpCallMsg()
            msg.setVmInstanceUuid(vr)
            msg.setPath(path)
            msg.setCommand(new LinkedHashMap())
            bus.makeTargetServiceIdByResourceUuid(msg, VmInstanceConstant.SERVICE_ID, vr)
            MessageReply reply = bus.call(msg)
            assert !reply.isSuccess()
        }
        assert calls == 0
    }
}
