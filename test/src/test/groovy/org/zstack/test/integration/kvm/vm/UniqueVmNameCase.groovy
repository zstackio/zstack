package org.zstack.test.integration.kvm.vm

import org.zstack.compute.vm.VmGlobalConfig
import org.zstack.core.db.Q
import org.zstack.core.db.SQL
import org.zstack.header.vm.VmCreationStrategy
import org.zstack.header.vm.VmInstanceVO
import org.zstack.header.vm.VmInstanceVO_
import org.zstack.sdk.CreateVmInstanceAction
import org.zstack.sdk.HostInventory
import org.zstack.sdk.ImageInventory
import org.zstack.sdk.InstanceOfferingInventory
import org.zstack.sdk.L3NetworkInventory
import org.zstack.sdk.UpdateVmInstanceAction
import org.zstack.test.integration.kvm.Env
import org.zstack.test.integration.kvm.KvmTest
import org.zstack.testlib.EnvSpec
import org.zstack.testlib.SubCase
import org.zstack.utils.clouderrorcode.CloudOperationsErrorCode

/**
 * Requests at the same moment that give several vms one name: with the global setting vm.uniqueVmName on, one gets it.
 */
class UniqueVmNameCase extends SubCase {
    static final int REQUESTS = 10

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
        env = Env.oneVmBasicEnv()
    }

    @Override
    void test() {
        env.create {
            testSettingOff()

            VmGlobalConfig.UNIQUE_VM_NAME.updateValue(true)
            testCreateWithOneName()
            testCreateWithDifferentNames()
            testRenameToOneName()
            VmGlobalConfig.UNIQUE_VM_NAME.updateValue(false)
        }
    }

    void testSettingOff() {
        assert together { create("not-unique") }.every { it.error == null }
        assert count("not-unique") == REQUESTS
    }

    void testCreateWithOneName() {
        assertOneSucceeded(together { create("created") }, CloudOperationsErrorCode.ORG_ZSTACK_COMPUTE_VM_10201)
        assert count("created") == 1
    }

    void testCreateWithDifferentNames() {
        assert together { int request -> create("different-" + request) }.every { it.error == null }
    }

    void testRenameToOneName() {
        List<String> vmUuids = Q.New(VmInstanceVO.class).select(VmInstanceVO_.uuid)
                .eq(VmInstanceVO_.name, "not-unique").listValues()
        // an update goes to the host of the vm, so each has to have run before
        SQL.New(VmInstanceVO.class).in(VmInstanceVO_.uuid, vmUuids)
                .set(VmInstanceVO_.lastHostUuid, (env.inventoryByName("kvm") as HostInventory).uuid).update()

        assertOneSucceeded(together { int request -> rename(vmUuids[request], "renamed") },
                CloudOperationsErrorCode.ORG_ZSTACK_COMPUTE_VM_10280)
        assert count("renamed") == 1
        assert count("not-unique") == REQUESTS - 1

        // a vm keeps its own name
        String renamed = Q.New(VmInstanceVO.class).select(VmInstanceVO_.uuid)
                .eq(VmInstanceVO_.name, "renamed").findValue()
        assert rename(renamed, "renamed").error == null

        // also one that it shares with others since before the setting was on
        assert vmUuids.findAll { it != renamed }.every { rename(it, "not-unique").error == null }
    }

    CreateVmInstanceAction.Result create(String vmName) {
        CreateVmInstanceAction action = new CreateVmInstanceAction()
        action.name = vmName
        action.instanceOfferingUuid = (env.inventoryByName("instanceOffering") as InstanceOfferingInventory).uuid
        action.imageUuid = (env.inventoryByName("image1") as ImageInventory).uuid
        action.l3NetworkUuids = [(env.inventoryByName("l3") as L3NetworkInventory).uuid]
        action.strategy = VmCreationStrategy.JustCreate.toString()
        action.sessionId = adminSession()
        return action.call()
    }

    UpdateVmInstanceAction.Result rename(String vmUuid, String vmName) {
        UpdateVmInstanceAction action = new UpdateVmInstanceAction()
        action.uuid = vmUuid
        action.name = vmName
        action.sessionId = adminSession()
        return action.call()
    }

    static List together(Closure request) {
        List results = Collections.synchronizedList([])
        List<Thread> threads = (0..<REQUESTS).collect { int index ->
            Thread.start { results.add(request(index)) }
        }
        threads.each { it.join() }
        assert results.size() == REQUESTS
        return results
    }

    static void assertOneSucceeded(List results, String refusedWith) {
        assert results.count { it.error == null } == 1
        assert results.findAll { it.error != null }.every { it.error.globalErrorCode == refusedWith }
    }

    static long count(String vmName) {
        return Q.New(VmInstanceVO.class).eq(VmInstanceVO_.name, vmName).count()
    }
}
