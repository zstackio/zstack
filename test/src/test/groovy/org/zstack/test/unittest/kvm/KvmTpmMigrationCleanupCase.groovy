package org.zstack.test.unittest.kvm

import org.junit.Test
import org.mockito.MockedStatic
import org.zstack.compute.vm.devices.TpmEncryptedResourceKeyBackend
import org.zstack.core.cloudbus.CloudBus
import org.zstack.core.cloudbus.CloudBusCallBack
import org.zstack.core.db.Q
import org.zstack.header.core.NoErrorCompletion
import org.zstack.header.errorcode.ErrorCode
import org.zstack.header.host.CheckVmStateOnHypervisorMsg
import org.zstack.header.host.CheckVmStateOnHypervisorReply
import org.zstack.header.message.MessageReply
import org.zstack.header.message.NeedReplyMessage
import org.zstack.header.secret.SecretHostDeleteMsg
import org.zstack.header.tpm.entity.TpmVO
import org.zstack.header.vm.VmInstanceInventory
import org.zstack.header.vm.VmInstanceVO
import org.zstack.kvm.tpm.KvmTpmExtensions

import static org.mockito.Mockito.*

class KvmTpmMigrationCleanupCase {
    @Test
    void waitsForTargetSecretDeletionBeforeFinishingRollback() {
        def vm = new VmInstanceInventory(uuid: 'vm', hostUuid: 'source')
        def ext = new KvmTpmExtensions()
        ext.resourceKeyBackend = mock(TpmEncryptedResourceKeyBackend)
        when(ext.resourceKeyBackend.findKeyVersionByTpm('tpm')).thenReturn(1)
        ext.bus = mock(CloudBus)
        Map<Class, CloudBusCallBack> pending = [:]
        doAnswer { call ->
            pending[call.arguments[0].class] = call.arguments[1]
            return null
        }.when(ext.bus).send((NeedReplyMessage) any(NeedReplyMessage), (CloudBusCallBack) any(CloudBusCallBack))

        def tpm = mock(Q, RETURNS_SELF)
        when(tpm.findValue()).thenReturn('tpm')
        def location = mock(Q, RETURNS_SELF)
        when(location.findValue()).thenReturn(vm.hostUuid)
        def db = mockStatic(Q)
        try {
            db.when({ Q.New(TpmVO) } as MockedStatic.Verification).thenReturn(tpm)
            db.when({ Q.New(VmInstanceVO) } as MockedStatic.Verification).thenReturn(location)
            [new MessageReply(), new MessageReply(error: new ErrorCode(details: 'delete failed'))].each { reply ->
                ext.createdMigrationSecretHosts[vm.uuid] = 'target'
                def completion = mock(NoErrorCompletion)
                ext.failedToMigrateVm(vm, 'target', null, completion)
                pending.remove(CheckVmStateOnHypervisorMsg).run(new CheckVmStateOnHypervisorReply(states: [(vm.uuid): 'Stopped']))
                verify(completion, never()).done()
                pending.remove(SecretHostDeleteMsg).run(reply)
                verify(completion).done()
            }
        } finally {
            db.close()
        }
    }
}
