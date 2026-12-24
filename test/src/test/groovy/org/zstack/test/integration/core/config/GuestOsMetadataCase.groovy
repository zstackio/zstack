package org.zstack.test.integration.core.config

import org.zstack.core.Platform
import org.zstack.core.config.GlobalConfigFacade
import org.zstack.core.config.GuestOsHelper
import org.zstack.core.config.RefreshGuestOsMetadataMsg
import org.zstack.core.db.DatabaseFacade
import org.zstack.core.db.Q
import org.zstack.core.db.SQL
import org.zstack.core.plugin.LoadedFeaturePlugin
import org.zstack.header.core.external.plugin.FeaturePluginState
import org.zstack.header.core.external.plugin.FeaturePluginVO
import org.zstack.header.core.external.plugin.FeaturePluginVO_
import org.zstack.header.image.GuestOsCategoryVO
import org.zstack.header.image.GuestOsCategoryVO_
import org.zstack.header.managementnode.ManagementNodeInventory
import org.zstack.header.managementnode.ManagementNodeState
import org.zstack.header.managementnode.ManagementNodeVO
import org.zstack.portal.managementnode.ManagementNodeManagerImpl
import org.zstack.sdk.GuestOsCharacterInventory
import org.zstack.test.integration.kvm.KvmTest
import org.zstack.testlib.EnvSpec
import org.zstack.testlib.SubCase

import java.nio.file.Files

class GuestOsMetadataCase extends SubCase {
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
    void test() {
        env.create {
            testGuestOsMetadataApi()
            testMultiNodeFailure()
            testPackageBringsSystems()
        }
    }

    @Override
    void environment() {
        env = env {}
    }

    Closure mockAManagementNode(String mgmtUuid) {
        DatabaseFacade dbf = bean(DatabaseFacade.class)
        ManagementNodeVO vo = new ManagementNodeVO(
                hostName: "127.0.0.10",
                // mock a future heartbeat
                heartBeat: new Date(System.currentTimeMillis()).toTimestamp(),
                uuid: mgmtUuid,
                port: 8989,
                state: ManagementNodeState.RUNNING
        )
        dbf.persist(vo)

        // directly call the nodeJoin interface, mocking a canonical event will not work because the listener will check if the
        // event is from current node
        bean(ManagementNodeManagerImpl.class).nodeLifeCycle.nodeJoin(ManagementNodeInventory.valueOf(vo))

        return {
            dbf.removeByPrimaryKey(vo.getUuid(), ManagementNodeVO.class)
            bean(ManagementNodeManagerImpl.class).nodeLifeCycle.nodeLeft(ManagementNodeInventory.valueOf(vo))
        }
    }

    void testMultiNodeFailure() {
        def cleanup1 = mockAManagementNode(Platform.uuid)

        def cleanup2 = notifyWhenReceivedMessage(RefreshGuestOsMetadataMsg.class) { RefreshGuestOsMetadataMsg msg ->
            throw new RuntimeException("Simulate management node failure")
        }

        expect(AssertionError.class) {
            refreshGuestOsMetadata {}
        }

        cleanup2()
        cleanup1()

        refreshGuestOsMetadata {}
        getGuestOsMetadata {}
    }

    void testPackageBringsSystems() {
        DatabaseFacade dbf = bean(DatabaseFacade.class)
        GlobalConfigFacade registry = bean(GlobalConfigFacade.class)
        Closure<Map> table = {
            Q.New(GuestOsCategoryVO.class).list().collectEntries { [it.osRelease, [it.uuid, it.platform, it.name, it.version]] }
        }
        Closure<Boolean> known = { getGuestOsMetadata {}.any { it.osRelease == "Sample 3" } }
        Closure<LoadedFeaturePlugin> sample = { Map<String, String> platforms, List<String> characters = [], String id = "sample" ->
            File folder = Files.createTempDirectory("guest-os").toFile()
            Map<String, String> texts = [
                    category : platforms.collect { osRelease, platform ->
                        "<platform>$platform</platform><name>Sample</name><version>${osRelease.find(/\d/) ?: ""}</version><osRelease>$osRelease</osRelease>"
                    },
                    character: characters.collect { osRelease ->
                        "<architecture>x86_64</architecture><platform>Linux</platform><osRelease>$osRelease</osRelease><acpi>false</acpi>"
                    }
            ].collectEntries { root, systems ->
                [root, "<$root xmlns='http://zstack.org/schema/zstack'>${systems.collect { "<osInfo>$it</osInfo>" }.join("")}</$root>"]
            }
            Map<String, File> files = texts.collectEntries { root, text ->
                File file = new File(folder, "guestOs${root.capitalize()}.xml")
                file.text = text
                return ["guestOs/" + file.name, file]
            }
            return new LoadedFeaturePlugin(id, getClass().classLoader, [], files, [], null)
        }
        Closure load = { LoadedFeaturePlugin plugin ->
            registry.featurePluginLoaded(plugin)
            registry.featurePluginActivated(plugin)
        }
        Closure install = { LoadedFeaturePlugin plugin ->
            dbf.persist(new FeaturePluginVO(id: plugin.id, version: "1.0.0", sha256: "0" * 64, packageName: "sample.zpkg", descriptor: "{}"))
            load(plugin)
        }
        Closure uninstall = { LoadedFeaturePlugin plugin ->
            dbf.removeByPrimaryKey(plugin.id, FeaturePluginVO.class)
            registry.featurePluginUnloading(plugin)
        }

        Map platform = table()
        LoadedFeaturePlugin first = sample(["Sample 3": "Linux", "CentOS 7": "Linux"], ["Sample 3", "CentOS 7"])
        install(first)
        Map brought = table()
        assert (brought - platform).keySet() == ["Sample 3"].toSet()
        assert brought.size() == platform.size() + 1
        assert brought["Sample 3"].drop(1) == ["Linux", "Sample", "3"]
        assert known()
        assert GuestOsHelper.instance.getGuestOsCharacter("x86_64", "Linux", "Sample 3").acpi == false
        assert GuestOsHelper.instance.getGuestOsCharacter("x86_64", "Linux", "CentOS 7").acpi == null

        // a start of this management node while the package runs on another one alone
        registry.featurePluginUnloading(first)
        refreshGuestOsMetadata {}
        assert table() == brought
        assert !known()

        LoadedFeaturePlugin second = sample(["Sample 3": "Other"])
        load(second)
        assert table()["Sample 3"].drop(1) == ["Other", "Sample", "3"]
        registry.featurePluginUnloading(second)

        LoadedFeaturePlugin third = sample(["Sample": "Linux"])
        load(third)
        assert (table() - platform).keySet() == ["Sample"].toSet()

        uninstall(third)
        assert table() == platform

        [sample(["Sample 3": "Solaris"]), sample(["": "Linux"]), sample([("S" * 65): "Linux"]),
         sample(["Sample 3": "Linux"], ["Sample 4"]), sample(["Sample 3": "Other"], ["Sample 3"])].each { wrong ->
            expect(IllegalArgumentException.class) {
                registry.featurePluginLoaded(wrong)
            }
            registry.featurePluginUnloading(wrong)
        }
        assert table() == platform

        // two packages with one system: the first in the order of the ids has it
        Closure<List<String>> listed = {
            Q.New(GuestOsCategoryVO.class).eq(GuestOsCategoryVO_.osRelease, "Sample 3").list()*.platform
        }
        Closure changeA = { FeaturePluginState state ->
            SQL.New(FeaturePluginVO.class).eq(FeaturePluginVO_.id, "a").set(FeaturePluginVO_.state, state).update()
        }
        LoadedFeaturePlugin a = sample(["Sample 3": "Linux"], [], "a")
        LoadedFeaturePlugin b = sample(["Sample 3": "Other"], [], "b")
        install(b)
        install(a)
        assert listed() == ["Linux"]
        uninstall(a)
        assert listed() == ["Other"]

        // b runs on another management node alone, then a does
        registry.featurePluginUnloading(b)
        install(a)
        assert listed() == ["Linux"]
        load(b)
        assert listed() == ["Linux"]
        registry.featurePluginUnloading(a)
        assert listed() == ["Linux"]

        changeA(FeaturePluginState.Disabled)
        refreshGuestOsMetadata {}
        assert listed() == ["Other"]
        uninstall(b)
        changeA(FeaturePluginState.Enabled)
        load(a)
        assert listed() == ["Linux"]
        changeA(FeaturePluginState.Disabled)
        registry.featurePluginUnloading(a)
        assert table() == platform
        dbf.removeByPrimaryKey("a", FeaturePluginVO.class)
    }

    void testGuestOsMetadataApi() {
        def metadata1 = getGuestOsMetadata {}

        refreshGuestOsMetadata {}

        def metadata2 = getGuestOsMetadata {}
        for (i in 0..metadata1.size() - 1) {
            GuestOsCharacterInventory m1 = metadata1.get(i)
            GuestOsCharacterInventory m2 = metadata2.get(i)

            assert m1.architecture == m2.architecture
            assert m1.platform == m2.platform
            assert m1.osRelease == m2.osRelease
            assert m1.x2apic == m2.x2apic
            assert m1.hygonTag == m2.hygonTag
            assert m1.cpuModel == m2.cpuModel
            assert m1.nicDriver == m2.nicDriver
        }
    }
}
