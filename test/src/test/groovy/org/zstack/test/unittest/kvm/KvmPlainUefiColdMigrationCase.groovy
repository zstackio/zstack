package org.zstack.test.unittest.kvm

import org.junit.After
import org.junit.Before
import org.junit.Test
import org.mockito.MockedConstruction
import org.mockito.MockedStatic
import org.mockito.stubbing.Answer
import org.zstack.compute.vm.VmGlobalConfig
import org.zstack.compute.vm.VmSystemTags
import org.zstack.compute.vm.devices.VmTpmManager
import org.zstack.core.Platform
import org.zstack.core.cloudbus.CloudBus
import org.zstack.core.cloudbus.CloudBusCallBack
import org.zstack.core.cloudbus.CloudBusListCallBack
import org.zstack.core.db.DatabaseFacade
import org.zstack.header.core.Completion
import org.zstack.header.core.ReturnValueCompletion
import org.zstack.header.errorcode.ErrorCode
import org.zstack.header.host.CheckFileOnHostReply
import org.zstack.header.message.NeedReplyMessage
import org.zstack.header.vm.VmInstanceState
import org.zstack.header.vm.VmInstanceVO
import org.zstack.header.vm.additions.VmHostFileType
import org.zstack.kvm.KVMVmFirmwareFlashCleanup
import org.zstack.kvm.KVMConstant
import org.zstack.kvm.KvmCommandFailureChecker
import org.zstack.kvm.KvmCommandSender
import org.zstack.kvm.KvmResponseWrapper
import org.zstack.kvm.efi.KvmSecureBootExtensions
import org.zstack.kvm.tpm.KvmTpmExtensions
import org.zstack.kvm.vmfiles.message.SyncVmHostFilesFromHostMsg
import org.zstack.resourceconfig.ResourceConfigFacade
import org.zstack.tag.PatternedSystemTag

import javax.persistence.EntityManager
import javax.persistence.Query

import static org.mockito.Mockito.*

class KvmPlainUefiColdMigrationCase {
    private final String vmUuid = '0123456789abcdef0123456789abcdef'
    private final KvmSecureBootExtensions extension = new KvmSecureBootExtensions()
    private final VmInstanceVO vm = new VmInstanceVO(architecture: 'x86_64', state: VmInstanceState.Stopped)
    private PatternedSystemTag originalTag
    private MockedConstruction<KvmCommandSender> senders
    private MockedStatic<KVMVmFirmwareFlashCleanup> firmwareHosts
    private MockedStatic<Platform> platform
    private final List requests = []

    @Before
    void setup() {
        extension.vmTpmManager = mock(VmTpmManager)
        firmwareHosts = mockStatic(KVMVmFirmwareFlashCleanup)
        extension.databaseFacade = mock(DatabaseFacade)
        when(extension.databaseFacade.findByUuid(vmUuid, VmInstanceVO)).thenReturn(vm)
        originalTag = VmSystemTags.BOOT_MODE
        VmSystemTags.BOOT_MODE = mock(PatternedSystemTag)
        when(VmSystemTags.BOOT_MODE.getTokenByResourceUuid(vmUuid, VmSystemTags.BOOT_MODE_TOKEN)).thenReturn('UEFI')
        platform = mockStatic(Platform, { invocation ->
            new ErrorCode(details: String.format(invocation.arguments[1] as String, invocation.arguments.drop(2) as Object[]))
        } as Answer)
        senders = mockConstruction(KvmCommandSender, { sender, ctx ->
            doAnswer { call ->
                requests << [host: ctx.arguments()[0], cmd: call.arguments[0], uri: call.arguments[1],
                             checker: call.arguments[2], callback: call.arguments[3]]
                return null
            }.when(sender).send(any(), anyString(), any(KvmCommandFailureChecker), any(ReturnValueCompletion))
        } as MockedConstruction.MockInitializer)
    }

    @After
    void cleanup() {
        senders?.close()
        platform?.close()
        firmwareHosts?.close()
        VmSystemTags.BOOT_MODE = originalTag
    }

    private Query mockRecordedFileTypes(List<String> types) {
        def em = mock(EntityManager)
        def query = mock(Query, RETURNS_SELF)
        when(extension.databaseFacade.entityManager).thenReturn(em)
        when(em.createNativeQuery(anyString())).thenReturn(query)
        when(query.resultList).thenReturn(types)
        return query
    }

    private void respond(Map payload) {
        def request = requests.last()
        def wrapper = new KvmResponseWrapper(new LinkedHashMap(payload))
        def error = request.checker.getError(wrapper)
        if (error) {
            request.callback.fail(error)
            return
        }
        request.callback.success(wrapper)
    }

    @Test
    void sourceOfflineFailsWithoutWritingAndRetryWaitsForTarget() {
        def offline = new ErrorCode(details: 'source offline')
        def first = mock(Completion)
        extension.copyStoppedVmHostFiles(vmUuid, 'source', 'target', first)
        assert requests*.uri == [KVMConstant.READ_VM_HOST_FILE_PATH]
        assert requests[0].host == 'source'
        def requested = requests[0].cmd.hostFiles[0]
        assert [requested.vmUuid, requested.type, requested.path] == [vmUuid, 'NvRam', null]
        requests[0].callback.fail(offline)
        verify(first).fail(offline)
        assert requests.size() == 1

        def retry = mock(Completion)
        extension.copyStoppedVmHostFiles(vmUuid, 'source', 'target', retry)
        respond([success: true, hostFiles: [[vmUuid: vmUuid, type: 'NvRam', fileFormat: 'TarballGzip', contentBase64: 'ZmlybXdhcmU=']]])
        firmwareHosts.verify({ KVMVmFirmwareFlashCleanup.recordFirmwareHosts(vmUuid, 'source', 'target') } as MockedStatic.Verification)
        def write = requests.last()
        assert write.uri == KVMConstant.WRITE_VM_HOST_FILE_PATH && write.host == 'target'
        assert write.cmd.cleanupNewFilesOnFailure
        def file = write.cmd.hostFiles[0]
        assert [file.vmUuid, file.path, file.type, file.operation, file.fileFormat, file.contentBase64] ==
                [vmUuid, null, 'NvRam', 'Write', 'TarballGzip', 'ZmlybXdhcmU=']
        verify(retry, never()).success()
        respond([success: true])
        verify(retry).success()
        assert requests.size() == 3
    }

    @Test
    void fileErrorsAndEmptyResponsesNeverReachTheTarget() {
        [[], [[vmUuid: vmUuid, type: 'NvRam', error: 'invalid nvram vm host file path']],
         [[vmUuid: vmUuid, type: 'NvRam', contentBase64: '']],
         [[vmUuid: 'other-vm', type: 'NvRam', contentBase64: 'YQ==']],
         [[path: '/old-agent-path', type: 'NvRam', contentBase64: 'YQ==']],
         [[vmUuid: vmUuid, path: '/unexpected', type: 'NvRam', contentBase64: 'YQ==']],
         [[vmUuid: vmUuid, type: 'TpmState', contentBase64: 'YQ==']]].each { files ->
            def done = mock(Completion)
            extension.copyStoppedVmHostFiles(vmUuid, 'source', 'target', done)
            respond([success: true, hostFiles: files])
            verify(done).fail(any(ErrorCode))
        }
        assert requests.size() == 7 && requests.every { it.host == 'source' }
    }

    @Test
    void csmDestinationWriteFailureFailsMigration() {
        when(VmSystemTags.BOOT_MODE.getTokenByResourceUuid(vmUuid, VmSystemTags.BOOT_MODE_TOKEN)).thenReturn('UEFI_WITH_CSM')
        def done = mock(Completion)
        extension.copyStoppedVmHostFiles(vmUuid, 'source', 'target', done)
        respond([success: true, hostFiles: [[vmUuid: vmUuid, type: 'NvRam', fileFormat: 'Raw', contentBase64: 'YQ==']]])
        assert requests*.uri == [KVMConstant.READ_VM_HOST_FILE_PATH, KVMConstant.WRITE_VM_HOST_FILE_PATH]
        respond([success: false, error: 'invalid nvram vm host file path'])
        verify(done).fail(any(ErrorCode))
        verify(done, never()).success()
    }

    @Test
    void sameHostSkipsFileCopy() {
        def cold = new KvmTpmExtensions()
        cold.secureBootExtensions = extension
        def done = mock(Completion)
        cold.prepareColdMigration(vmUuid, 'source', 'source', done)
        verify(done).success()
        verifyNoInteractions(extension.vmTpmManager)
        assert requests.empty
    }

    @Test
    void secureBootAndTpmKeepRegisteredFilePaths() {
        mockRecordedFileTypes([VmHostFileType.TpmState.name()])

        extension.bus = mock(CloudBus)
        List<SyncVmHostFilesFromHostMsg> syncs = []
        doAnswer { call ->
            syncs << call.arguments[0]
            return null
        }.when(extension.bus).send((NeedReplyMessage) any(NeedReplyMessage), (CloudBusCallBack) any(CloudBusCallBack))
        [[VmHostFileType.NvRam], [VmHostFileType.NvRam, VmHostFileType.TpmState]].each { types ->
            when(extension.vmTpmManager.vmHostFileTypeToSaveForVm(vmUuid)).thenReturn(types as Set)
            extension.copyStoppedVmHostFiles(vmUuid, 'source', 'target', mock(Completion))
            assert syncs.last().nvRamPath == "/var/lib/libvirt/qemu/nvram/${vmUuid}-host-files/${vmUuid}.fd"
            assert (syncs.last().tpmStateFolder != null) == types.contains(VmHostFileType.TpmState)
        }
        assert syncs.size() == 2 && requests.empty
    }

    @Test
    void copiesPlainNvRamBeforeFirstTpmBoot() {
        def records = mockRecordedFileTypes([])
        when(extension.vmTpmManager.vmHostFileTypeToSaveForVm(vmUuid)).thenAnswer {
            [VmHostFileType.NvRam, VmHostFileType.TpmState] as Set
        }
        extension.resourceConfigFacade = mock(ResourceConfigFacade)
        when(extension.resourceConfigFacade.getResourceConfigValue(
                VmGlobalConfig.ENABLE_UEFI_SECURE_BOOT, vmUuid, Boolean)).thenReturn(false)

        String nvRamPath = KVMConstant.buildNvramFilePath(vmUuid)
        String tpmPath = KVMConstant.buildTpmStateFilePath(vmUuid)
        def sourceFiles = [:]
        def targetFiles = [:]
        def pathsChecked
        def syncs = []
        extension.bus = mock(CloudBus)
        doAnswer { call ->
            pathsChecked = call.arguments[0].collectEntries { [(it.hostUuid): it.paths] }
            call.arguments[1].run([new CheckFileOnHostReply(existPaths: sourceFiles), new CheckFileOnHostReply(existPaths: targetFiles)])
        }.when(extension.bus).send((List) anyList(), (CloudBusListCallBack) any(CloudBusListCallBack))
        doAnswer { call ->
            syncs << call.arguments[0]
            return null
        }.when(extension.bus).send((NeedReplyMessage) any(NeedReplyMessage), (CloudBusCallBack) any(CloudBusCallBack))

        def done = mock(Completion)
        extension.copyStoppedVmHostFiles(vmUuid, 'source', 'target', done)
        def read = requests.first()
        verify(records).getResultList()
        verify(VmSystemTags.BOOT_MODE, never()).getTokenByResourceUuid(vmUuid, VmSystemTags.BOOT_MODE_TOKEN)
        assert [read.host, read.cmd.hostFiles[0].vmUuid, read.cmd.hostFiles[0].path] == ['source', vmUuid, null]
        respond([success: true, hostFiles: [[type: 'NvRam', vmUuid: vmUuid, fileFormat: 'Raw', contentBase64: 'YQ==']]])
        def write = requests.last()
        def file = write.cmd.hostFiles[0]
        assert [write.host, file.vmUuid, file.path, file.contentBase64] == ['target', vmUuid, null, 'YQ==']
        assert pathsChecked == [source: [tpmPath, nvRamPath], target: [tpmPath, nvRamPath]]
        verify(done, never()).success()
        respond([success: true])
        verify(done).success()
        assert syncs.empty

        [sourceFiles, targetFiles].each { files ->
            files[nvRamPath] = ''
            extension.copyStoppedVmHostFiles(vmUuid, 'source', 'target', mock(Completion))
            files.clear()
        }
        when(records.resultList).thenReturn([VmHostFileType.NvRam.name()])
        extension.copyStoppedVmHostFiles(vmUuid, 'source', 'target', mock(Completion))
        assert syncs.size() == 3 && syncs.every { it.hostUuid == 'source' && it.nvRamPath == nvRamPath && it.requireAllFiles }
        assert requests.size() == 2
    }

    @Test
    void skipsLegacyOtherArchitecturesAndNeverStartedVm() {
        [['Legacy', 'x86_64', VmInstanceState.Stopped],
         ['UEFI', 'aarch64', VmInstanceState.Stopped],
         ['UEFI', 'x86_64', VmInstanceState.Created]].each { boot, arch, state ->
            when(VmSystemTags.BOOT_MODE.getTokenByResourceUuid(vmUuid, VmSystemTags.BOOT_MODE_TOKEN)).thenReturn(boot)
            vm.architecture = arch
            vm.state = state
            def done = mock(Completion)
            extension.copyStoppedVmHostFiles(vmUuid, 'source', 'target', done)
            verify(done).success()
        }
        assert requests.empty
    }
}
