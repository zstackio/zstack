package org.zstack.test.integration.networkservice.provider.flat.userdata

import org.springframework.http.HttpEntity
import org.zstack.compute.vm.UserdataMetadataManager
import org.zstack.core.db.Q
import org.zstack.header.core.Completion
import org.zstack.header.errorcode.ErrorCode
import org.zstack.header.network.NetworkOperationContext
import org.zstack.header.network.l3.L3NetworkVO
import org.zstack.header.network.l3.L3NetworkVO_
import org.zstack.header.network.service.NetworkServiceProviderType
import org.zstack.network.service.NetworkServiceManager
import org.zstack.network.service.flat.FlatNetworkServiceConstant
import org.zstack.network.service.flat.FlatUserdataBackend
import org.zstack.network.service.userdata.UserdataBackend
import org.zstack.network.service.userdata.UserdataConstant
import org.zstack.network.service.userdata.UserdataExtension
import org.zstack.network.service.userdata.UserdataStruct
import org.zstack.sdk.ImageInventory
import org.zstack.sdk.InstanceOfferingInventory
import org.zstack.sdk.L3NetworkInventory
import org.zstack.sdk.NetworkServiceProviderInventory
import org.zstack.sdk.VmInstanceInventory
import org.zstack.test.integration.networkservice.provider.NetworkServiceProviderTest
import org.zstack.testlib.EnvSpec
import org.zstack.testlib.SubCase
import org.zstack.utils.data.SizeUnit

import java.lang.reflect.Field
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference

/**
 * T-14 (CP-08 / ZCF-7349):
 * 1. FlatUserdataBackend (supportsIpv6Only == false) skips IPv6-only default L3 on apply & release.
 * 2. Backend with supportsIpv6Only == true receives applyUserdata (create + refresh) and releaseUserdata on IPv6-only default L3.
 * 3. enableNetworkService / disableNetworkService forward NetworkOperationContext verbatim to UserdataBackend.
 */
class UserdataIpv6AndToggleSpiCase extends SubCase {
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
                memory = SizeUnit.GIGABYTE.toByte(2)
                cpu = 2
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
                        name = "kvm"
                        managementIp = "127.0.0.1"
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
                        name = "l3-ipv6-only"
                        service {
                            provider = FlatNetworkServiceConstant.FLAT_NETWORK_SERVICE_TYPE_STRING
                            types = ["DHCP", UserdataConstant.USERDATA_TYPE_STRING]
                        }
                        ipv6 {
                            name = "ipv6-Stateless-DHCP"
                            networkCidr = "2001:db8:7288::/64"
                            addressMode = "Stateless-DHCP"
                        }
                    }
                }
                attachBackupStorage("sftp")
            }
        }
    }

    @Override
    void test() {
        verifyUserdataTypeRegisteredBeforeTouchingUserdataConstant()
        env.create {
            verifyFlatSkipsIpv6OnlyDefaultL3()
            verifyIpv6CapableBackendAndOperationContextForwarding()
        }
    }

    private void verifyUserdataTypeRegisteredBeforeTouchingUserdataConstant() {
        List<URL> urls = [
                org.zstack.header.network.service.NetworkServiceType.class,
                org.zstack.network.service.AbstractNetworkServiceExtension.class,
                UserdataExtension.class
        ].collect { it.protectionDomain.codeSource.location }.unique()

        ClassLoader parent = ClassLoader.systemClassLoader.parent
        URLClassLoader isolated = new URLClassLoader(urls as URL[], parent) {
            @Override
            protected Class<?> loadClass(String name, boolean resolve) throws ClassNotFoundException {
                synchronized (getClassLoadingLock(name)) {
                    Class<?> loaded = findLoadedClass(name)
                    if (loaded == null) {
                        boolean isolate = name == 'org.zstack.header.network.service.NetworkServiceType' ||
                                name == 'org.zstack.header.network.service.NetworkServiceExtensionPoint' ||
                                name == 'org.zstack.network.service.AbstractNetworkServiceExtension' ||
                                name == 'org.zstack.network.service.userdata.UserdataConstant' ||
                                name == 'org.zstack.network.service.userdata.UserdataExtension'
                        if (isolate) {
                            loaded = findClass(name)
                        } else {
                            loaded = UserdataIpv6AndToggleSpiCase.class.classLoader.loadClass(name)
                        }
                    }
                    if (resolve) {
                        resolveClass(loaded)
                    }
                    return loaded
                }
            }
        }
        isolated.withCloseable { loader ->
            Class<?> nsTypeClass = Class.forName('org.zstack.header.network.service.NetworkServiceType', true, loader)
            Class<?> extClass = Class.forName('org.zstack.network.service.userdata.UserdataExtension', true, loader)
            Object resolved = nsTypeClass.getMethod('valueOf', String.class).invoke(null, 'Userdata')
            assert resolved != null
            Object extInstance = extClass.getDeclaredConstructor().newInstance()
            Object extType = extClass.getMethod('getNetworkServiceType').invoke(extInstance)
            assert resolved.is(extType)
        }
    }

    private void verifyFlatSkipsIpv6OnlyDefaultL3() {
        def l3 = env.inventoryByName("l3-ipv6-only") as L3NetworkInventory
        def offering = env.inventoryByName("instanceOffering") as InstanceOfferingInventory
        def image = env.inventoryByName("image") as ImageInventory
        def flatBkd = bean(FlatUserdataBackend.class)
        assert !flatBkd.supportsIpv6Only()

        def applyCalls = new AtomicInteger(0)
        env.afterSimulator(FlatUserdataBackend.APPLY_USER_DATA) { rsp, HttpEntity<String> e ->
            applyCalls.incrementAndGet()
            return rsp
        }

        def vm = createVmInstance {
            name = "vm-ipv6-flat"
            instanceOfferingUuid = offering.uuid
            imageUuid = image.uuid
            l3NetworkUuids = [l3.uuid]
        } as VmInstanceInventory
        assert applyCalls.get() == 0

        destroyVmInstance { uuid = vm.uuid }
        expungeVmInstance { uuid = vm.uuid }
        assert applyCalls.get() == 0
    }

    private void verifyIpv6CapableBackendAndOperationContextForwarding() {
        def l3 = env.inventoryByName("l3-ipv6-only") as L3NetworkInventory
        def offering = env.inventoryByName("instanceOffering") as InstanceOfferingInventory
        def image = env.inventoryByName("image") as ImageInventory
        def userdataExt = bean(UserdataExtension.class)
        def nsMgr = bean(NetworkServiceManager.class)
        def metadataMgr = bean(UserdataMetadataManager.class)

        Field backendsField = UserdataExtension.class.getDeclaredField("backends")
        backendsField.setAccessible(true)
        Map<String, UserdataBackend> backends = backendsField.get(userdataExt) as Map<String, UserdataBackend>
        String key = FlatNetworkServiceConstant.FLAT_NETWORK_SERVICE_TYPE_STRING
        UserdataBackend original = backends.get(key)
        assert original != null

        def appliedVmUuids = new CopyOnWriteArrayList<String>()
        def releasedVmUuids = new CopyOnWriteArrayList<String>()
        def enableOps = new CopyOnWriteArrayList<NetworkOperationContext>()
        def disableOps = new CopyOnWriteArrayList<NetworkOperationContext>()

        UserdataBackend ipv6CapableStub = new UserdataBackend() {
            @Override
            NetworkServiceProviderType getProviderType() {
                return FlatNetworkServiceConstant.FLAT_NETWORK_SERVICE_TYPE
            }

            @Override
            boolean supportsIpv6Only() {
                return true
            }

            @Override
            void applyUserdata(UserdataStruct struct, Completion completion) {
                appliedVmUuids.add(struct.vmUuid)
                completion.success()
            }

            @Override
            void releaseUserdata(UserdataStruct struct, Completion completion) {
                releasedVmUuids.add(struct.vmUuid)
                completion.success()
            }

            @Override
            void enableUserdata(L3NetworkVO l3VO, List<String> systemTags, NetworkOperationContext operation, Completion completion) {
                enableOps.add(operation)
                completion.success()
            }

            @Override
            void disableUserdata(L3NetworkVO l3VO, NetworkOperationContext operation, Completion completion) {
                disableOps.add(operation)
                completion.success()
            }
        }

        backends.put(key, ipv6CapableStub)
        try {
            def providers = queryNetworkServiceProvider {
                conditions = ["type=${FlatNetworkServiceConstant.FLAT_NETWORK_SERVICE_TYPE_STRING}"]
            } as List<NetworkServiceProviderInventory>
            assert providers.size() == 1
            String providerUuid = providers[0].uuid

            // 1. Detach + re-attach Userdata via SDK API and verify enable/disable callbacks receive NetworkOperationContext
            Map<String, List<String>> svcMap = new HashMap<>()
            svcMap.put(providerUuid, [UserdataConstant.USERDATA_TYPE_STRING])
            detachNetworkServiceFromL3Network {
                l3NetworkUuid = l3.uuid
                networkServices = svcMap
            }
            assert disableOps.size() == 1
            assert disableOps[0] != null

            attachNetworkServiceToL3Network {
                l3NetworkUuid = l3.uuid
                networkServices = svcMap
            }
            assert enableOps.size() == 1
            assert enableOps[0] != null

            // Also verify exact NetworkOperationContext instance preservation through NetworkServiceManager
            L3NetworkVO l3VO = Q.New(L3NetworkVO.class).eq(L3NetworkVO_.uuid, l3.uuid).find()
            NetworkOperationContext expectedOp = new NetworkOperationContext()
            CountDownLatch opLatch = new CountDownLatch(1)
            AtomicReference<ErrorCode> opErr = new AtomicReference<>()
            nsMgr.enableNetworkService(l3VO, FlatNetworkServiceConstant.FLAT_NETWORK_SERVICE_TYPE,
                    UserdataConstant.USERDATA_TYPE, Collections.emptyList(), expectedOp, new Completion(null) {
                @Override
                void success() { opLatch.countDown() }
                @Override
                void fail(ErrorCode errorCode) { opErr.set(errorCode); opLatch.countDown() }
            })
            assert opLatch.await(5, TimeUnit.SECONDS)
            assert opErr.get() == null
            assert enableOps.size() == 2
            assert enableOps[1].is(expectedOp)

            // 2. Create, refresh, stop, and destroy VM on IPv6-only default L3
            def vm = createVmInstance {
                name = "vm-ipv6-capable"
                instanceOfferingUuid = offering.uuid
                imageUuid = image.uuid
                l3NetworkUuids = [l3.uuid]
            } as VmInstanceInventory
            assert appliedVmUuids == [vm.uuid]

            CountDownLatch refreshLatch = new CountDownLatch(1)
            AtomicReference<ErrorCode> refreshErr = new AtomicReference<>()
            metadataMgr.refreshUserdataMetadata(vm.uuid, new Completion(null) {
                @Override
                void success() { refreshLatch.countDown() }
                @Override
                void fail(ErrorCode errorCode) { refreshErr.set(errorCode); refreshLatch.countDown() }
            })
            assert refreshLatch.await(5, TimeUnit.SECONDS)
            assert refreshErr.get() == null
            assert appliedVmUuids == [vm.uuid, vm.uuid]

            stopVmInstance { uuid = vm.uuid }
            assert releasedVmUuids == [vm.uuid]

            destroyVmInstance { uuid = vm.uuid }
            expungeVmInstance { uuid = vm.uuid }
        } finally {
            backends.put(key, original)
        }
    }

    @Override
    void clean() {
        env.delete()
    }
}
