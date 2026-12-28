package org.zstack.test.unittest.kvm

import org.junit.Test
import org.mockito.MockedStatic
import org.zstack.compute.vm.DeleteVmGC
import org.zstack.compute.vm.VmDestroyOnHypervisorFlow
import org.zstack.core.cloudbus.CloudBus
import org.zstack.core.db.Q
import org.zstack.core.gc.GCCompletion
import org.zstack.header.core.workflow.FlowTrigger
import org.zstack.header.host.HostStatus
import org.zstack.header.host.HostVO
import org.zstack.header.vm.VmInstanceConstant.Params
import org.zstack.header.vm.VmInstanceDeletionPolicyManager.VmInstanceDeletionPolicy
import org.zstack.header.vm.VmInstanceInventory
import org.zstack.header.vm.VmInstanceSpec
import org.zstack.header.vm.VmInstanceState
import org.zstack.header.vm.VmInstanceVO
import org.zstack.utils.gson.JSONObjectUtil

import static org.mockito.Mockito.*

class KvmDestroyNvramCase {
    @Test
    void onlyRecoverablePoliciesKeepNvram() {
        def vm = new VmInstanceInventory(uuid: 'vm', clusterUuid: 'cluster', hostUuid: 'host', state: 'Running')
        def spec = new VmInstanceSpec(vmInventory: vm)
        [Delay: true, Never: true, Direct: false, KeepVolume: false].each { policy, keep ->
            def flow = new VmDestroyOnHypervisorFlow(bus: mock(CloudBus))
            flow.run(mock(FlowTrigger), [(Params.VmInstanceSpec.toString()): spec,
                                         (Params.DeletionPolicy): VmInstanceDeletionPolicy.valueOf(policy)])
            def sends = mockingDetails(flow.bus).invocations.findAll { it.method.name == 'send' }
            assert sends.size() == 1
            assert sends[0].arguments[0].keepNvram == keep
        }
    }

    @Test
    void pendingDestroyUsesCurrentStateEvenForPreUpgradeJobs() {
        def db = mockStatic(Q)
        try {
            def hosts = mock(Q, RETURNS_SELF)
            def vms = mock(Q, RETURNS_SELF)
            db.when({ Q.New(HostVO) } as MockedStatic.Verification).thenReturn(hosts)
            db.when({ Q.New(VmInstanceVO) } as MockedStatic.Verification).thenReturn(vms)
            when(hosts.findValue()).thenReturn(HostStatus.Connected)
            def saved = '{"hostUuid":"host","inventory":{"uuid":"vm","state":"Running","hostUuid":"host"}}'
            for (state in [VmInstanceState.Destroying, VmInstanceState.Destroyed, VmInstanceState.Stopped,
                           VmInstanceState.Running, VmInstanceState.Starting, null]) {
                def gc = JSONObjectUtil.toObject(saved, DeleteVmGC)
                gc.bus = mock(CloudBus)
                when(vms.findValue()).thenReturn(state)
                def completion = mock(GCCompletion)
                gc.triggerNow(completion)
                def sends = mockingDetails(gc.bus).invocations.findAll { it.method.name == 'send' }
                if (state in [VmInstanceState.Running, VmInstanceState.Starting]) {
                    verify(completion).cancel()
                    assert sends.empty
                    continue
                }
                assert sends.size() == 1
                assert sends[0].arguments[0].keepNvram == (state != null)
            }
        } finally {
            db.close()
        }
    }
}
