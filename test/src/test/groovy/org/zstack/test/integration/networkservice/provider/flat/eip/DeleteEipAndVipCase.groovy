package org.zstack.test.integration.networkservice.provider.flat.eip

import org.zstack.core.db.Q
import org.zstack.header.identity.AccountResourceRefVO
import org.zstack.header.identity.AccountResourceRefVO_
import org.zstack.header.tag.SystemTagVO
import org.zstack.header.tag.SystemTagVO_
import org.zstack.header.tag.TagDefinition
import org.zstack.network.service.eip.EipVO
import org.zstack.network.service.vip.VipVO
import org.zstack.sdk.EipInventory
import org.zstack.sdk.IpRangeInventory
import org.zstack.sdk.L3NetworkInventory
import org.zstack.sdk.VipInventory
import org.zstack.tag.SystemTag
import org.zstack.test.integration.networkservice.provider.NetworkServiceProviderTest
import org.zstack.testlib.EnvSpec
import org.zstack.testlib.SubCase
import org.zstack.utils.data.SizeUnit

class DeleteEipAndVipCase extends SubCase {
    // tags the platform does not have, as a feature plugin declares them
    @TagDefinition
    static class PluginTags {
        static SystemTag VIP = new SystemTag("deleteEipAndVipCase::vip", VipVO.class)
        static SystemTag EIP = new SystemTag("deleteEipAndVipCase::eip", EipVO.class)
    }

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
            }
        }
    }

    @Override
    void test() {
        env.create {
            testDeleteEipAndVip()
        }
    }

    void testDeleteEipAndVip() {
        def pubL3 = env.inventoryByName("pubL3") as L3NetworkInventory

        IpRangeInventory ipr = pubL3.getIpRanges().get(0)
        assert ipr.prefixLen == 24

        def vip = createVip {
            name = "vip"
            l3NetworkUuid = pubL3.uuid
            systemTags = [PluginTags.VIP.tagFormat]
        } as VipInventory
        assert vip.prefixLen == 24
        assert Q.New(SystemTagVO.class).select(SystemTagVO_.tag).eq(SystemTagVO_.resourceUuid, vip.uuid)
                .eq(SystemTagVO_.resourceType, VipVO.class.simpleName).listValues() == [PluginTags.VIP.tagFormat]

        def eip = createEip {
            name = "eip"
            vipUuid = vip.uuid
            systemTags = [PluginTags.EIP.tagFormat]
        } as EipInventory
        assert Q.New(SystemTagVO.class).select(SystemTagVO_.tag).eq(SystemTagVO_.resourceUuid, eip.uuid)
                .eq(SystemTagVO_.resourceType, EipVO.class.simpleName).listValues() == [PluginTags.EIP.tagFormat]

        def thread1 = Thread.start {
            deleteEip { uuid = eip.uuid }
        }

        def thread2 = Thread.start {
            deleteVip { uuid = vip.uuid }
        }

        [thread1, thread2].each {it.join()}

        retryInSecs() {
            assert dbFindByUuid(eip.uuid, EipVO) == null
            assert dbFindByUuid(vip.uuid, VipVO) == null
        }

        retryInSecs() {
            assert !Optional.ofNullable(Q.New(AccountResourceRefVO.class).eq(AccountResourceRefVO_.resourceUuid, eip.uuid).find()).present
        }
    }

    @Override
    void clean() {
        env.delete()
    }
}
