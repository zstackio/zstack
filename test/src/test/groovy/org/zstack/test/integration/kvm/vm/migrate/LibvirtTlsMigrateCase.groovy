package org.zstack.test.integration.kvm.vm.migrate

import org.mockito.MockedConstruction
import org.mockito.Mockito
import org.springframework.http.HttpEntity
import org.zstack.kvm.KVMAgentCommands
import org.zstack.kvm.KVMConstant
import org.zstack.kvm.KVMGlobalConfig
import org.zstack.kvm.KVMHost
import org.zstack.kvm.KVMHostUtils
import org.zstack.kvm.KvmHostConfigChecker
import org.zstack.sdk.HostInventory
import org.zstack.sdk.MigrateVmAction
import org.zstack.sdk.UpdateGlobalConfigAction
import org.zstack.sdk.VmInstanceInventory
import org.zstack.test.integration.kvm.KvmTest
import org.zstack.testlib.EnvSpec
import org.zstack.testlib.SubCase
import org.zstack.testlib.Test
import org.zstack.utils.data.SizeUnit
import org.zstack.utils.gson.JSONObjectUtil
import org.zstack.utils.ssh.Ssh
import org.zstack.utils.ssh.SshResult

/**
 * Verify that the libvirt TLS configuration (ZSTAC-81343) is correctly
 * propagated in the MigrateVmCmd sent to kvmagent.
 *
 * Key logic under test (KVMHost.java):
 *   cmd.setUseTls(LIBVIRT_TLS_ENABLED && RECONNECT_HOST_RESTART_LIBVIRTD_SERVICE)
 *   cmd.setSrcHostManagementIp(srcHostMnIp)
 */
class LibvirtTlsMigrateCase extends SubCase {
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
                memory = SizeUnit.GIGABYTE.toByte(8)
                cpu = 4
            }

            zone {
                name = "zone"
                cluster {
                    name = "cluster"
                    hypervisorType = "KVM"

                    kvm {
                        name = "kvm1"
                        managementIp = "127.0.0.1"
                        username = "root"
                        password = "password"
                        usedMem = 1000
                        totalCpu = 10
                    }
                    kvm {
                        name = "kvm2"
                        managementIp = "127.0.0.2"
                        username = "root"
                        password = "password"
                        usedMem = 1000
                        totalCpu = 10
                    }

                    attachPrimaryStorage("ps")
                    attachL2Network("l2")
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

                cephPrimaryStorage {
                    name = "ps"
                    totalCapacity = SizeUnit.GIGABYTE.toByte(100)
                    availableCapacity = SizeUnit.GIGABYTE.toByte(100)
                    url = "ceph://pri"
                    fsid = "7ff218d9-f525-435f-8a40-3618d1772a64"
                    monUrls = ["root:password@localhost/?monPort=7777"]
                }

                attachBackupStorage("bs")
            }

            cephBackupStorage {
                name = "bs"
                totalCapacity = SizeUnit.GIGABYTE.toByte(100)
                availableCapacity = SizeUnit.GIGABYTE.toByte(100)
                url = "/bk"
                fsid = "7ff218d9-f525-435f-8a40-3618d1772a64"
                monUrls = ["root:password@localhost/?monPort=7777"]

                image {
                    name = "image"
                    url = "http://zstack.org/download/image.qcow2"
                }
            }

            vm {
                name = "vm"
                useCluster("cluster")
                useHost("kvm1")
                useL3Networks("l3")
                useInstanceOffering("instanceOffering")
                useImage("image")
            }
        }
    }

    @Override
    void test() {
        env.create {
            testLibvirtListenerConfigOnReconnect()
            testSanIpParsing()
            testMigrateWithTlsEnabled()
            testMigrateWithTlsDisabled()
            testMigrateWithRestartLibvirtdDisabled()
            testGlobalConfigValidation()
            testRequiredMigrationTls()
        }
    }

    void testRequiredMigrationTls() {
        def vm = env.inventoryByName("vm") as VmInstanceInventory
        def target = env.inventoryByName("kvm1") as HostInventory
        def commands = []
        env.afterSimulator(KVMConstant.KVM_MIGRATE_VM_PATH) { rsp, HttpEntity<String> e ->
            commands.add(JSONObjectUtil.toObject(e.body, KVMAgentCommands.MigrateVmCmd.class).requireTls)
            return rsp
        }

        def migrate = { List<String> tags ->
            new MigrateVmAction(sessionId: adminSession(), vmInstanceUuid: vm.uuid,
                    hostUuid: target.uuid, systemTags: tags).call()
        }
        def on = "ephemeral::migrationTls::true"
        assert migrate([on, "ephemeral::migrationTls::false"]).error != null
        assert commands.empty

        assert migrate([on, on]).error == null
        assert commands == [true]

        env.simulator(KVMConstant.KVM_MIGRATE_VM_PATH) {
            return new KVMAgentCommands.MigrateVmResponse(success: false, error: "CRYPTO.TLS_UNAVAILABLE: missing certificate")
        }
        def failed = new MigrateVmAction(sessionId: adminSession(), vmInstanceUuid: vm.uuid,
                hostUuid: env.inventoryByName("kvm2").uuid, systemTags: [on]).call()
        def error = JSONObjectUtil.toJsonString(failed.error)
        assert error.contains("CRYPTO.TLS_UNAVAILABLE")
        assert error.contains(target.uuid)
    }

    /**
     * Case 1: Both LIBVIRT_TLS_ENABLED=true and RECONNECT_HOST_RESTART_LIBVIRTD_SERVICE=true
     *         => useTls should be true, srcHostManagementIp should be set
     */
    void testMigrateWithTlsEnabled() {
        def vm = env.inventoryByName("vm") as VmInstanceInventory
        def host1 = env.inventoryByName("kvm1") as HostInventory
        def host2 = env.inventoryByName("kvm2") as HostInventory

        // Ensure TLS is enabled (default is true)
        KVMGlobalConfig.LIBVIRT_TLS_ENABLED.updateValue("true")
        KVMGlobalConfig.RECONNECT_HOST_RESTART_LIBVIRTD_SERVICE.updateValue("true")

        KVMAgentCommands.MigrateVmCmd cmd = null
        env.afterSimulator(KVMConstant.KVM_MIGRATE_VM_PATH) { rsp, HttpEntity<String> e ->
            cmd = JSONObjectUtil.toObject(e.body, KVMAgentCommands.MigrateVmCmd.class)
            return rsp
        }

        // Migrate vm from kvm1 to kvm2
        migrateVm {
            vmInstanceUuid = vm.uuid
            hostUuid = host2.uuid
        }

        assert cmd != null : "MigrateVmCmd should have been captured"
        assert cmd.useTls : "useTls should be true when both TLS and restartLibvirtd are enabled"
        assert cmd.srcHostManagementIp == host1.managementIp :
                "srcHostManagementIp should be source host management IP"
        assert cmd.destHostManagementIp == host2.managementIp :
                "destHostManagementIp should be dest host management IP"
    }

    /**
     * Case 2: LIBVIRT_TLS_ENABLED=false => useTls should be false regardless of restartLibvirtd
     */
    void testMigrateWithTlsDisabled() {
        def vm = env.inventoryByName("vm") as VmInstanceInventory
        def host1 = env.inventoryByName("kvm1") as HostInventory

        // Disable TLS
        KVMGlobalConfig.LIBVIRT_TLS_ENABLED.updateValue("false")
        KVMGlobalConfig.RECONNECT_HOST_RESTART_LIBVIRTD_SERVICE.updateValue("true")

        KVMAgentCommands.MigrateVmCmd cmd = null
        env.afterSimulator(KVMConstant.KVM_MIGRATE_VM_PATH) { rsp, HttpEntity<String> e ->
            cmd = JSONObjectUtil.toObject(e.body, KVMAgentCommands.MigrateVmCmd.class)
            return rsp
        }

        // Migrate back to kvm1
        migrateVm {
            vmInstanceUuid = vm.uuid
            hostUuid = host1.uuid
        }

        assert cmd != null : "MigrateVmCmd should have been captured"
        assert !cmd.useTls : "useTls should be false when TLS config is disabled"

        // Restore default
        KVMGlobalConfig.LIBVIRT_TLS_ENABLED.updateValue("true")
    }

    /**
     * Case 3: LIBVIRT_TLS_ENABLED=true but RECONNECT_HOST_RESTART_LIBVIRTD_SERVICE=false
     *         => useTls should be false (AND logic: both must be true)
     *
     * This is a critical boundary: TLS config is on, but libvirtd was not restarted
     * with TLS certs deployed, so we must NOT tell kvmagent to use TLS.
     */
    void testMigrateWithRestartLibvirtdDisabled() {
        def vm = env.inventoryByName("vm") as VmInstanceInventory
        def host2 = env.inventoryByName("kvm2") as HostInventory

        KVMGlobalConfig.LIBVIRT_TLS_ENABLED.updateValue("true")
        KVMGlobalConfig.RECONNECT_HOST_RESTART_LIBVIRTD_SERVICE.updateValue("false")

        KVMAgentCommands.MigrateVmCmd cmd = null
        env.afterSimulator(KVMConstant.KVM_MIGRATE_VM_PATH) { rsp, HttpEntity<String> e ->
            cmd = JSONObjectUtil.toObject(e.body, KVMAgentCommands.MigrateVmCmd.class)
            return rsp
        }

        migrateVm {
            vmInstanceUuid = vm.uuid
            hostUuid = host2.uuid
        }

        assert cmd != null : "MigrateVmCmd should have been captured"
        assert !cmd.useTls :
                "useTls should be false when restartLibvirtd is disabled (TLS certs not deployed)"

        // Restore default
        KVMGlobalConfig.RECONNECT_HOST_RESTART_LIBVIRTD_SERVICE.updateValue("true")
    }

    /**
     * Case 4: Validate that libvirt.tls.enabled GlobalConfig only accepts true/false
     */
    void testGlobalConfigValidation() {
        // Valid values via SDK action
        updateGlobalConfig {
            category = "kvm"
            name = "libvirt.tls.enabled"
            value = "true"
        }
        assert KVMGlobalConfig.LIBVIRT_TLS_ENABLED.value(Boolean.class) == true

        updateGlobalConfig {
            category = "kvm"
            name = "libvirt.tls.enabled"
            value = "false"
        }
        assert KVMGlobalConfig.LIBVIRT_TLS_ENABLED.value(Boolean.class) == false

        // Invalid value should be rejected
        def action = new UpdateGlobalConfigAction()
        action.category = "kvm"
        action.name = "libvirt.tls.enabled"
        action.value = "invalid"
        action.sessionId = Test.currentEnvSpec.session.uuid
        UpdateGlobalConfigAction.Result res = action.call()
        assert res.error != null : "Setting an invalid value for libvirt.tls.enabled should fail"

        // Restore default
        updateGlobalConfig {
            category = "kvm"
            name = "libvirt.tls.enabled"
            value = "true"
        }
    }

    void testLibvirtListenerConfigOnReconnect() {
        def config = KVMGlobalConfig.LIBVIRT_TLS_ENABLED
        def original = config.value()
        try {
            String tls = 'listen_tls = 1\nlisten_tcp = 0\nauth_tcp = "sasl"\n'
            String tcp = 'listen_tls = 0\nlisten_tcp = 1\nauth_tcp = "sasl"\n'
            String template = tls.replace('"sasl"', '"none"')
            def host = new SshResult(stdout: template)
            updateGlobalConfig {
                category = "kvm"
                name = "libvirt.tls.enabled"
                value = "false"
            }
            template = KVMHostUtils.configureLibvirtTls(template)
            assert template == tcp : "Sync with TLS disabled should produce the TCP template, got ${template}"
            def checker = new KvmHostConfigChecker(requireKsmCheck: "none")
            def ssh = Mockito.mockConstruction(Ssh, Mockito.withSettings().defaultAnswer(Mockito.RETURNS_SELF),
                    { mock, context -> Mockito.when(mock.runAndClose()).thenReturn(host) } as MockedConstruction.MockInitializer)
            try {
                assert checker.needDeploy() : "Reconnect should deploy the TCP template to a TLS-only host"
                host.stdout = tcp.replace('"sasl"', '"none"')
                assert checker.needDeploy() : "Reconnect should reconcile TCP authentication on an existing TCP host"
                host.stdout = tcp
                assert !checker.needDeploy() : "Reconnect should skip deployment when the host matches the template"

                updateGlobalConfig {
                    category = "kvm"
                    name = "libvirt.tls.enabled"
                    value = "true"
                }
                template = KVMHostUtils.configureLibvirtTls(template)
                assert template == tls : "TLS enabled: expected TLS template, got ${template}"
                assert checker.needDeploy() : "Reconnect should deploy the TLS template to a TCP-only host"

                updateGlobalConfig {
                    category = "kvm"
                    name = "libvirt.tls.enabled"
                    value = "false"
                }
                template = KVMHostUtils.configureLibvirtTls(template)
                assert template == tcp : "Disabling TLS again should restore the TCP template, got ${template}"
            } finally {
                ssh.close()
            }
        } finally {
            config.updateValue(original)
        }
    }

    void testSanIpParsing() {
        // typical openssl SAN output
        def sanOutput = "            IP Address:10.0.0.10, IP Address:192.168.1.1, DNS:host.example.com\n"

        def ips = KVMHost.parseSanIps(sanOutput)
        assert ips.contains("10.0.0.10")
        assert ips.contains("192.168.1.1")
        assert ips.size() == 2 : "should only contain 2 IPs, got ${ips}"

        // prefix false-positive: 10.0.0.1 must NOT match when only 10.0.0.10 is in SAN
        assert !ips.contains("10.0.0.1") : "10.0.0.1 should not match 10.0.0.10"
        assert !ips.contains("192.168.1") : "partial IP should not match"

        // null / empty input
        assert KVMHost.parseSanIps(null).isEmpty()
        assert KVMHost.parseSanIps("").isEmpty()

        // multiline format
        def multiline = "X509v3 Subject Alternative Name:\n    IP Address:10.0.0.1\n    IP Address:10.0.0.10\n"
        def mlIps = KVMHost.parseSanIps(multiline)
        assert mlIps.contains("10.0.0.1")
        assert mlIps.contains("10.0.0.10")
        assert mlIps.size() == 2
        assert !mlIps.contains("10.0.0") : "prefix should not match"
    }
}
