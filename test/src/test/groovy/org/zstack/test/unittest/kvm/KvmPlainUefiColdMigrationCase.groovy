package org.zstack.test.unittest.kvm

import org.junit.After
import org.junit.Before
import org.junit.Test
import org.mockito.ArgumentCaptor
import org.mockito.MockedConstruction
import org.mockito.MockedStatic
import org.mockito.stubbing.Answer
import org.zstack.compute.vm.VmGlobalConfig
import org.zstack.compute.vm.VmSystemTags
import org.zstack.compute.vm.devices.TpmEncryptedResourceKeyBackend
import org.zstack.compute.vm.devices.VmTpmExtensions
import org.zstack.compute.vm.devices.VmTpmManager
import org.zstack.core.Platform
import org.zstack.core.aspect.EncryptColumnAspect
import org.zstack.core.cloudbus.CloudBus
import org.zstack.core.cloudbus.CloudBusCallBack
import org.zstack.core.cloudbus.CloudBusListCallBack
import org.zstack.core.cloudbus.EventFacadeImpl
import org.zstack.core.config.GlobalConfig
import org.zstack.core.db.DatabaseFacade
import org.zstack.core.db.Q
import org.zstack.core.db.SQL
import org.zstack.core.db.TransactionalCallback.Operation
import org.zstack.core.db.UpdateQuery
import org.zstack.core.gc.GarbageCollectorVO
import org.zstack.core.jsonlabel.JsonLabel
import org.zstack.core.thread.ChainTask
import org.zstack.core.thread.SyncTaskChain
import org.zstack.core.thread.ThreadFacade
import org.zstack.header.core.Completion
import org.zstack.header.core.ReturnValueCompletion
import org.zstack.header.errorcode.ErrorCode
import org.zstack.header.errorcode.ErrorCodeList
import org.zstack.header.errorcode.OperationFailureException
import org.zstack.header.host.CheckFileOnHostReply
import org.zstack.header.host.HostInventory
import org.zstack.header.host.HostVO
import org.zstack.header.message.Message
import org.zstack.header.message.MessageReply
import org.zstack.header.message.NeedReplyMessage
import org.zstack.header.tag.SystemTagVO
import org.zstack.header.tpm.entity.TpmVO
import org.zstack.header.vm.APIStartVmInstanceMsg
import org.zstack.header.vm.HaStartVmInstanceMsg
import org.zstack.header.vm.RestoreVmInstanceMsg
import org.zstack.header.vm.StartVmInstanceMsg
import org.zstack.header.vm.VmInstanceConstant.VmOperation
import org.zstack.header.vm.VmInstanceInventory
import org.zstack.header.vm.VmInstanceSpec
import org.zstack.header.vm.VmInstanceState
import org.zstack.header.vm.VmInstanceVO
import org.zstack.header.vm.additions.VmHostBackupFileVO
import org.zstack.header.vm.additions.VmHostFileContentFormat
import org.zstack.header.vm.additions.VmHostFileContentVO
import org.zstack.header.vm.additions.VmHostFileDeletionMsg
import org.zstack.header.vm.additions.VmHostFileInventory
import org.zstack.header.vm.additions.VmHostFileSyncReason
import org.zstack.header.vm.additions.VmHostFileType
import org.zstack.header.vm.additions.VmHostFileVO
import org.zstack.header.vm.additions.VmHostFileVO_
import org.zstack.header.vm.devices.NvRamSpec
import org.zstack.header.vm.devices.VmDevicesSpec
import org.zstack.kvm.KVMVmFirmwareFlashCleanup
import org.zstack.kvm.KVMVmFirmwareFlashCleanupMsg
import org.zstack.kvm.KVMAgentCommands
import org.zstack.kvm.KVMAgentCommands.StartVmCmd
import org.zstack.kvm.KVMConstant
import org.zstack.kvm.KVMGlobalConfig
import org.zstack.kvm.KVMSystemTags
import org.zstack.kvm.KVMHostAsyncHttpCallMsg
import org.zstack.kvm.KVMHostInventory
import org.zstack.kvm.KvmCommandFailureChecker
import org.zstack.kvm.KvmCommandSender
import org.zstack.kvm.KvmResponseWrapper
import org.zstack.kvm.efi.KvmSecureBootExtensions
import org.zstack.kvm.efi.KvmSecureBootManager
import org.zstack.kvm.efi.KvmVmHostFileFactory
import org.zstack.kvm.tpm.KvmTpmExtensions
import org.zstack.kvm.tpm.KvmTpmManager
import org.zstack.kvm.vmfiles.message.SyncVmHostFilesFromHostMsg
import org.zstack.resourceconfig.ResourceConfig
import org.zstack.resourceconfig.ResourceConfigFacade
import org.zstack.tag.PatternedSystemTag
import org.zstack.tag.SystemTag
import org.zstack.tag.TagManager

import javax.persistence.EntityManager
import javax.persistence.Query
import java.sql.Timestamp

import static org.junit.Assert.assertThrows
import static org.mockito.Mockito.*

class KvmPlainUefiColdMigrationCase {
    private final String vmUuid = '0123456789abcdef0123456789abcdef'
    private final KvmSecureBootExtensions extension = new KvmSecureBootExtensions()
    private final VmInstanceVO vm = new VmInstanceVO(architecture: 'x86_64', state: VmInstanceState.Stopped)
    private final Runnable checkTpmKey = mock(Runnable)
    private final GlobalConfig originalWithoutKms = VmGlobalConfig.ALLOWED_TPM_VM_WITHOUT_KMS
    private PatternedSystemTag originalTag
    private PatternedSystemTag originalEdk
    private SystemTag originalLegacy
    private MockedConstruction<KvmCommandSender> senders
    private MockedStatic<KVMVmFirmwareFlashCleanup> firmwareHosts
    private MockedStatic<Platform> platform
    private final List requests = []
    private MockedStatic<EncryptColumnAspect> encryption
    private MockedStatic<Q> db
    private final Q files = mock(Q, RETURNS_SELF)
    private final Q backups = mock(Q, RETURNS_SELF)
    private final Q legacyTags = mock(Q, RETURNS_SELF)
    private final TagManager tags = mock(TagManager)
    private final EntityManager em = mock(EntityManager)

    @Before
    void setup() {
        extension.tagManager = tags
        extension.vmTpmManager = mock(VmTpmManager)
        firmwareHosts = mockStatic(KVMVmFirmwareFlashCleanup)
        extension.databaseFacade = mock(DatabaseFacade)
        when(extension.databaseFacade.findByUuid(vmUuid, VmInstanceVO)).thenReturn(vm)
        when(extension.databaseFacade.entityManager).thenReturn(em)
        db = mockStatic(Q)
        db.when({ Q.New(SystemTagVO) } as MockedStatic.Verification).thenReturn(legacyTags)
        db.when({ Q.New(VmHostFileVO) } as MockedStatic.Verification).thenReturn(files)
        db.when({ Q.New(VmHostBackupFileVO) } as MockedStatic.Verification).thenReturn(backups)
        originalTag = VmSystemTags.BOOT_MODE
        originalEdk = KVMSystemTags.VM_EDK
        KVMSystemTags.VM_EDK = mock(PatternedSystemTag)
        when(KVMSystemTags.VM_EDK.hasTag(vmUuid)).thenReturn(true)
        originalLegacy = VmSystemTags.LEGACY_OVMF
        VmSystemTags.LEGACY_OVMF = mock(SystemTag)
        when(VmSystemTags.LEGACY_OVMF.tagFormat).thenReturn('vm::ovmf::legacy')
        when(VmSystemTags.LEGACY_OVMF.hasTag(vmUuid)).thenReturn(true)
        VmSystemTags.BOOT_MODE = mock(PatternedSystemTag)
        when(VmSystemTags.BOOT_MODE.getTokenByResourceUuid(vmUuid, VmSystemTags.BOOT_MODE_TOKEN)).thenReturn('UEFI')
        platform = mockStatic(Platform, { invocation ->
            if (invocation.method.name == 'getUuid') {
                return vmUuid
            }
            if (invocation.method.name != 'operr') {
                return invocation.callRealMethod()
            }
            new ErrorCodeList(details: String.format(invocation.arguments[1] as String, invocation.arguments.drop(2) as Object[]))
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
        encryption?.close()
        db?.close()
        senders?.close()
        platform?.close()
        firmwareHosts?.close()
        VmGlobalConfig.ALLOWED_TPM_VM_WITHOUT_KMS = originalWithoutKms
        VmSystemTags.BOOT_MODE = originalTag
        KVMSystemTags.VM_EDK = originalEdk
        VmSystemTags.LEGACY_OVMF = originalLegacy
    }

    private Query mockRecordedFileTypes(List<String> types) {
        def query = mock(Query, RETURNS_SELF)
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
        extension.copyStoppedVmHostFiles(vmUuid, 'source', 'target', checkTpmKey, first)
        assert requests*.uri == [KVMConstant.READ_VM_HOST_FILE_PATH]
        assert requests[0].host == 'source'
        def requested = requests[0].cmd.hostFiles[0]
        assert [requested.vmUuid, requested.type, requested.path] == [vmUuid, 'NvRam', null]
        requests[0].callback.fail(offline)
        verify(first).fail(offline)
        assert requests.size() == 1

        def retry = mock(Completion)
        extension.copyStoppedVmHostFiles(vmUuid, 'source', 'target', checkTpmKey, retry)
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
            extension.copyStoppedVmHostFiles(vmUuid, 'source', 'target', checkTpmKey, done)
            respond([success: true, hostFiles: files])
            verify(done).fail(any(ErrorCode))
        }
        assert requests.size() == 7 && requests.every { it.host == 'source' }
    }

    @Test
    void csmDestinationWriteFailureFailsMigration() {
        useCsm()
        def done = mock(Completion)
        extension.copyStoppedVmHostFiles(vmUuid, 'source', 'target', checkTpmKey, done)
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
        when(VmSystemTags.LEGACY_OVMF.hasTag(vmUuid)).thenReturn(false)
        when(files.isExists()).thenReturn(true)
        mockRecordedFileTypes(['NvRam', 'TpmState'])

        extension.bus = mock(CloudBus)
        List<SyncVmHostFilesFromHostMsg> syncs = []
        doAnswer { call ->
            syncs << call.arguments[0]
            return null
        }.when(extension.bus).send((NeedReplyMessage) any(NeedReplyMessage), (CloudBusCallBack) any(CloudBusCallBack))
        [[VmHostFileType.NvRam], [VmHostFileType.NvRam, VmHostFileType.TpmState]].each { types ->
            when(extension.vmTpmManager.vmHostFileTypeToSaveForVm(vmUuid)).thenReturn(types as Set)
            extension.copyStoppedVmHostFiles(vmUuid, 'source', 'target', checkTpmKey, mock(Completion))
            assert syncs.last().nvRamPath == "/var/lib/libvirt/qemu/nvram/${vmUuid}-host-files/${vmUuid}.fd"
            assert (syncs.last().tpmStateFolder != null) == types.contains(VmHostFileType.TpmState)
        }
        assert syncs.size() == 2 && requests.empty
    }

    @Test
    void hostFileInventoryPreservesChangeDate() {
        def file = new VmHostFileVO(type: VmHostFileType.NvRam)
        assert VmHostFileInventory.valueOf(file).changeDate == null
        file.changeDate = 1791583200123L
        assert VmHostFileInventory.valueOf(file).changeDate == new Timestamp(1791583200123L)
    }

    @Test
    void syncOnlyClearsChangesBeforeReadInMilliseconds() {
        def file = new VmHostFileVO(uuid: 'nvram', path: 'vm.fd')
        when(files.list()).thenReturn([file])
        db.when({ Q.New(VmHostFileContentVO) } as MockedStatic.Verification).thenReturn(files)
        when(files.listValues()).thenReturn([file.uuid])
        def to = new KVMAgentCommands.VmHostFileTO(path: file.path, fileFormat: 'Raw', contentBase64: 'VjE=')
        def cmd = new KVMAgentCommands.ReadVmHostFileContentCmd(hostFiles: [to])
        def rsp = new KVMAgentCommands.ReadVmHostFileContentResponse(hostFiles: [to])
        def msg = new SyncVmHostFilesFromHostMsg(vmUuid: vmUuid, hostUuid: 'source', nvRamPath: file.path)
        def manager = new KvmSecureBootManager()
        def sql = mockStatic(SQL)
        try {
            def update = mock(UpdateQuery, RETURNS_SELF)
            sql.when({ SQL.New(VmHostFileVO) } as MockedStatic.Verification).thenReturn(update)
            sql.when({ SQL.New(VmHostFileContentVO) } as MockedStatic.Verification).thenReturn(update)
            msg.syncReason = VmHostFileSyncReason.VmShutdown.reason()
            assert manager.syncToHostFiles(msg, cmd, rsp, 1791583200123L) == null
            verify(update).lt(VmHostFileVO_.changeDate, 1791583200123L)

            def locked = mock(SQL, RETURNS_SELF)
            sql.when({ SQL.New(anyString(), eq(VmHostFileVO)) } as MockedStatic.Verification).thenReturn(locked)
            when(locked.find()).thenReturn(file)
            file.lastSyncDate = new Timestamp(1791583200000L)
            clearInvocations(update)
            [VmHostFileSyncReason.PeriodicDirtyCheck, VmHostFileSyncReason.PeriodicForceSync].each { reason ->
                msg.syncReason = reason.reason()
                assert manager.syncToHostFiles(msg, cmd, rsp, 1791583200124L) == null
                verifyNoInteractions(update)
            }

            file.changeDate = 1791583215124L
            assert manager.syncToHostFiles(msg, cmd, rsp, 1791583215124L) == null
            verifyNoInteractions(update)
            assert manager.syncToHostFiles(msg, cmd, rsp, 1791583215125L) == null
            verify(update).lt(VmHostFileVO_.changeDate, 1791583215125L)
        } finally {
            sql.close()
        }
    }

    @Test
    void failedOrEmptyFinalReadsCannotClearChanges() {
        def file = new VmHostFileVO(uuid: 'nvram', path: 'vm.fd')
        when(files.list()).thenReturn([file])
        db.when({ Q.New(VmHostFileContentVO) } as MockedStatic.Verification).thenReturn(files)
        when(files.listValues()).thenReturn([file.uuid])
        def to = new KVMAgentCommands.VmHostFileTO(type: 'NvRam', path: file.path, fileFormat: 'Raw')
        def cmd = new KVMAgentCommands.ReadVmHostFileContentCmd(hostFiles: [to])
        def rsp = new KVMAgentCommands.ReadVmHostFileContentResponse(hostFiles: [])
        def msg = new SyncVmHostFilesFromHostMsg(vmUuid: vmUuid, hostUuid: 'source', nvRamPath: file.path,
                syncReason: VmHostFileSyncReason.VmShutdown.reason(), requireAllFiles: true)
        def manager = new KvmSecureBootManager()
        def sql = mockStatic(SQL)
        try {
            assert manager.syncToHostFiles(msg, cmd, rsp, 123L) != null
            rsp.hostFiles = [to]
            to.error = 'source unavailable'
            assert manager.syncToHostFiles(msg, cmd, rsp, 123L) != null
            to.error = null
            to.contentBase64 = ''
            assert manager.syncToHostFiles(msg, cmd, rsp, 123L) != null
            msg.requireAllFiles = false
            msg.syncReason = VmHostFileSyncReason.PeriodicDirtyCheck.reason()
            assert manager.syncToHostFiles(msg, cmd, rsp, 124L) != null
            sql.verifyNoInteractions()
        } finally {
            sql.close()
        }
    }

    @Test
    void hostFileReportAcknowledgesCommittedTypesAndChecksStopSource() {
        def manager = new KvmSecureBootManager()
        manager.eventFacade = mock(EventFacadeImpl)
        manager.bus = mock(CloudBus)
        manager.vmHostFileFactory = mock(KvmVmHostFileFactory)
        def vmQuery = mock(Q, RETURNS_SELF)
        db.when({ Q.New(VmInstanceVO) } as MockedStatic.Verification).thenReturn(vmQuery)
        vm.hostUuid = 'source'
        when(vmQuery.find()).thenReturn(vm)
        when(files.list()).thenReturn([new VmHostFileVO(type: VmHostFileType.NvRam, path: 'vm.fd')])
        when(manager.vmHostFileFactory.vmHostFileTypeNeedRegisterForVm(vmUuid)).thenReturn([VmHostFileType.NvRam] as Set)
        def cmd = new KVMAgentCommands.ReportVmHostFileChangedCmd(vmUuid: vmUuid, hostUuid: 'source', types: ['invalid'])
        def sql = mockStatic(SQL)
        try {
            def update = mock(UpdateQuery, RETURNS_SELF)
            sql.when({ SQL.New(VmHostFileVO) } as MockedStatic.Verification).thenReturn(update)
            assert manager.reportVmHostFileChanged(cmd) == 'false'
            verifyNoInteractions(update)
            cmd.types = ['NvRam']
            when(update.update()).thenReturn(0, 1)
            assert manager.reportVmHostFileChanged(cmd) == 'false'
            verifyNoInteractions(manager.eventFacade)
            assert manager.reportVmHostFileChanged(cmd) == 'true'
            verify(manager.eventFacade).fire(eq('/vm/hostfile/changed'), any())

            cmd.stopped = true
            cmd.types = null
            clearInvocations(update)
            [VmInstanceState.Stopping, VmInstanceState.Rebooting, VmInstanceState.Migrating].each {
                vm.state = it
                manager.reportVmHostFileChanged(cmd)
            }
            vm.state = VmInstanceState.Running
            vm.hostUuid = 'destination'
            manager.reportVmHostFileChanged(cmd)
            verifyNoInteractions(update, manager.bus)
            vm.state = VmInstanceState.Stopped
            vm.hostUuid = null
            vm.lastHostUuid = 'source'
            manager.reportVmHostFileChanged(cmd)
            def sync = ArgumentCaptor.forClass(SyncVmHostFilesFromHostMsg)
            def order = inOrder(update, manager.bus)
            order.verify(update).update()
            order.verify(manager.bus).send((NeedReplyMessage) sync.capture(), (CloudBusCallBack) any(CloudBusCallBack))
            assert sync.value.nvRamPath == 'vm.fd'
            assert sync.value.requireAllFiles
            assert sync.value.syncReason == VmHostFileSyncReason.VmShutdown.reason()
        } finally {
            sql.close()
        }
    }

    @Test
    void platformStopAndRebootMarkBeforeReadAndKeepProtectionOnFailure() {
        def file = new VmHostFileVO(uuid: 'nvram', type: VmHostFileType.NvRam, path: 'vm.fd')
        when(files.list()).thenReturn([file])
        extension.bus = mock(CloudBus)
        def sql = mockStatic(SQL)
        try {
            def update = mock(UpdateQuery, RETURNS_SELF)
            sql.when({ SQL.New(VmHostFileVO) } as MockedStatic.Verification).thenReturn(update)
            def completion = mock(Completion)
            def spec = new VmInstanceSpec(vmInventory: new VmInstanceInventory(uuid: vmUuid),
                    destHost: new HostInventory(uuid: 'source'))
            def messages = []
            doAnswer { call ->
                verify(update).update()
                messages << call.arguments[0]
                call.arguments[1].run(new MessageReply(error: new ErrorCode(details: 'read failed')))
                return null
            }.when(extension.bus).send((NeedReplyMessage) any(NeedReplyMessage), (CloudBusCallBack) any(CloudBusCallBack))
            [VmOperation.Stop, VmOperation.Reboot].each { op ->
                spec.currentVmOperation = op
                clearInvocations(update)
                extension.releaseVmResource(spec, completion)
                assert messages.last().requireAllFiles
                assert messages.last().syncReason == VmHostFileSyncReason.ResourceRelease.reason()
                verify(update).update()
            }
            verify(completion, times(2)).success()
        } finally {
            sql.close()
        }
    }

    @Test
    void modernFirmwareDoesNotRegisterPlainNvRam() {
        def spec = new VmInstanceSpec(vmInventory: new VmInstanceInventory(uuid: vmUuid, architecture: 'x86_64'))
        def manager = new VmTpmManager()
        def config = mock(ResourceConfigFacade)
        def secureBoot = mock(ResourceConfig)
        when(config.getResourceConfig(VmGlobalConfig.ENABLE_UEFI_SECURE_BOOT.identity)).thenReturn(secureBoot)
        when(secureBoot.getResourceConfigValue(vmUuid, Boolean)).thenReturn(false)
        def devices = new VmTpmExtensions()
        devices.vmTpmManager = manager
        devices.resourceConfigFacade = config
        manager.resourceConfigFacade = config
        def tpm = mock(Q, RETURNS_SELF)
        db.when({ Q.New(TpmVO) } as MockedStatic.Verification).thenReturn(tpm)
        when(VmSystemTags.LEGACY_OVMF.hasTag(vmUuid)).thenReturn(false)
        devices.afterBuildVmSpec(spec)
        assert !spec.devicesSpec.nvRam?.needRegister && !spec.devicesSpec.tpm
        assert spec.osSpec.machineType == null
        assert !manager.needRegisterNvRam(vmUuid)
        assert manager.vmHostFileTypeToSaveForVm(vmUuid).empty
        def hostFiles = [new VmHostFileVO(type: VmHostFileType.NvRam)]
        assert manager.filterHostFilesNeedRegister(vmUuid, hostFiles).empty
        when(secureBoot.getResourceConfigValue(vmUuid, Boolean)).thenReturn(true)
        assert manager.vmHostFileTypeToSaveForVm(vmUuid) == [VmHostFileType.NvRam] as Set
        when(secureBoot.getResourceConfigValue(vmUuid, Boolean)).thenReturn(false)
        when(tpm.isExists()).thenReturn(true)
        assert manager.vmHostFileTypeToSaveForVm(vmUuid) == [VmHostFileType.NvRam, VmHostFileType.TpmState] as Set
        when(tpm.isExists()).thenReturn(false)

        extension.resourceConfigFacade = config
        when(config.getResourceConfig(KVMGlobalConfig.VM_EDK_VERSION_CONFIG.identity)).thenReturn(secureBoot)
        db.when({ Q.New(VmHostFileVO) } as MockedStatic.Verification).thenReturn(tpm)
        def cmd = new StartVmCmd(vmInstanceUuid: vmUuid, bootMode: 'UEFI')
        extension.beforeStartVmOnKvm(new KVMHostInventory(uuid: 'target'), spec, cmd)
        assert cmd.modernOvmf && !cmd.secureBoot && cmd.tpm == null
        assert cmd.nvRam == null

        spec.currentVmOperation = VmOperation.NewCreate
        [['UEFI', 'x86_64', true], ['UEFI', 'aarch64', false], ['UEFI_WITH_CSM', 'x86_64', false],
         ['Legacy', 'x86_64', false]].each { boot, arch, legacy ->
            spec.vmInventory.architecture = arch
            when(VmSystemTags.BOOT_MODE.getTokenByResourceUuid(vmUuid, VmSystemTags.BOOT_MODE_TOKEN)).thenReturn(boot)
            when(VmSystemTags.LEGACY_OVMF.hasTag(vmUuid)).thenReturn(legacy)
            devices.afterBuildVmSpec(spec)
            assert !spec.devicesSpec.nvRam?.needRegister
            def other = new StartVmCmd(vmInstanceUuid: vmUuid, bootMode: boot)
            extension.beforeStartVmOnKvm(new KVMHostInventory(uuid: 'target'), spec, other)
            assert !other.modernOvmf && other.nvRam == null
        }
    }

    @Test
    void nonKvmHostsNeverReceiveNvRamRequests() {
        ['baremetal2', 'baremetal2Dpu'].each { type ->
            def spec = new VmInstanceSpec(vmInventory: new VmInstanceInventory(uuid: vmUuid, architecture: 'x86_64'),
                    currentVmOperation: VmOperation.NewCreate, destHost: new HostInventory(uuid: 'target', hypervisorType: type),
                    devicesSpec: new VmDevicesSpec(nvRam: new NvRamSpec(needRegister: true)))
            def done = mock(Completion)
            extension.preInstantiateVmResource(spec, done)
            assert requests.empty
            verify(done).success()
        }
    }

    private void mockSecureBootDisabled() {
        def config = mock(ResourceConfigFacade)
        def setting = mock(ResourceConfig)
        extension.resourceConfigFacade = config
        when(config.getResourceConfig(VmGlobalConfig.ENABLE_UEFI_SECURE_BOOT.identity)).thenReturn(setting)
        when(config.getResourceConfig(KVMGlobalConfig.VM_EDK_VERSION_CONFIG.identity)).thenReturn(setting)
        when(setting.getResourceConfigValue(vmUuid, Boolean)).thenReturn(false)
        when(config.getResourceConfigValue(VmGlobalConfig.ENABLE_UEFI_SECURE_BOOT, vmUuid, Boolean)).thenReturn(false)
    }

    private StartVmCmd startCommand(VmInstanceSpec spec) {
        if (!encryption) {
            def aspect = mock(EncryptColumnAspect)
            encryption = mockStatic(EncryptColumnAspect)
            encryption.when({ EncryptColumnAspect.aspectOf() } as MockedStatic.Verification).thenReturn(aspect)
        }
        def cmd = new StartVmCmd(vmInstanceUuid: vmUuid, bootMode: 'UEFI')
        extension.beforeStartVmOnKvm(new KVMHostInventory(uuid: 'target'), spec, cmd)
        return cmd
    }

    private void useCsm() {
        when(VmSystemTags.BOOT_MODE.getTokenByResourceUuid(vmUuid, VmSystemTags.BOOT_MODE_TOKEN)).thenReturn('UEFI_WITH_CSM')
    }

    private VmInstanceSpec stoppedStart(String source, String destination, boolean managed) {
        new VmInstanceSpec(vmInventory: new VmInstanceInventory(uuid: vmUuid, architecture: 'x86_64',
                lastHostUuid: source, state: VmInstanceState.Stopped.toString()),
                currentVmOperation: VmOperation.Start, destHost: new HostInventory(uuid: destination, hypervisorType: 'KVM'),
                devicesSpec: new VmDevicesSpec(nvRam: managed ? new NvRamSpec(needRegister: true) : null))
    }

    private void mockHostPaths(Map<String, List<String>> paths) {
        extension.bus = mock(CloudBus)
        doAnswer { call ->
            call.arguments[1].run(call.arguments[0].collect { check ->
                def found = check.paths.intersect(paths[check.hostUuid] ?: [])
                new CheckFileOnHostReply(existPaths: found.collectEntries { [(it): ''] })
            })
        }.when(extension.bus).send((List) anyList(), (CloudBusListCallBack) any(CloudBusListCallBack))
    }

    private void unavailableSource() {
        respond([success: true, hostFiles: [[type: 'NvRam', vmUuid: vmUuid, operation: 'Check', error: 'unavailable']]])
    }

    private void confirmCleanup(String host) {
        def request = requests.last()
        assert request.host == host && request.uri == KVMConstant.CLEAN_FIRMWARE_FLASH
        assert request.cmd.cleanupUnregisteredNvRam && request.cmd.vmUuid == vmUuid
        respond([success: true, cleanupCompleted: true])
    }

    @Test
    void firstUefiBootAfterLegacyAndLostPlainFileHaveDifferentOutcomes() {
        mockRecordedFileTypes([])
        when(extension.vmTpmManager.vmHostFileTypeToSaveForVm(vmUuid)).thenAnswer {
            [VmHostFileType.NvRam, VmHostFileType.TpmState] as Set
        }
        mockHostPaths([:])
        when(VmSystemTags.LEGACY_OVMF.hasTag(vmUuid)).thenReturn(false)
        when(KVMSystemTags.VM_EDK.hasTag(vmUuid)).thenReturn(false)
        def first = mock(Completion)
        extension.copyStoppedVmHostFiles(vmUuid, 'B', 'C', checkTpmKey, first)
        assert requests.last().host == 'B' && !requests.last().cmd.hostFiles[0].operation
        unavailableSource()
        confirmCleanup('C')
        verify(first).success()

        when(KVMSystemTags.VM_EDK.hasTag(vmUuid)).thenReturn(true)
        def missing = mock(Completion)
        extension.copyStoppedVmHostFiles(vmUuid, 'B', 'C', checkTpmKey, missing)
        assert requests.last().host == 'B'
        unavailableSource()
        verify(missing).fail(any(ErrorCode))
        verify(missing, never()).success()
        assert requests.size() == 3
    }

    @Test
    void localRootPlacementWinsOverLastStoppedHostOnStart() {
        checkLocalRootPlacement()
    }

    @Test
    void csmStartChecksTheLocalRootOwnerWithoutCopyingAgain() {
        useCsm()
        checkLocalRootPlacement()
    }

    private void checkLocalRootPlacement() {
        def location = mock(Query, RETURNS_SELF)
        when(em.createNativeQuery(contains('LocalStorageResourceRefVO'))).thenReturn(location)
        when(location.resultList).thenReturn(['C'])
        def spec = stoppedStart('A', 'C', false)
        spec.message = new APIStartVmInstanceMsg()
        spec.vmInventory.rootVolumeUuid = 'root'
        def done = mock(Completion)
        extension.preInstantiateVmResource(spec, done)
        assert requests*.host == ['C'] && requests.last().cmd.hostFiles[0].operation == 'Check'
        respond([success: true, hostFiles: [[vmUuid: vmUuid, type: 'NvRam', operation: 'Check']]])
        verify(done).success()
        verify(location).setParameter('root', 'root')
        assert requests*.uri == [KVMConstant.READ_VM_HOST_FILE_PATH]

        when(location.resultList).thenReturn([])
        extension.preInstantiateVmResource(spec, mock(Completion))
        assert requests*.host == ['C', 'A'] && !requests.last().cmd.hostFiles[0].operation
    }

    @Test
    void firstUefiStartCleansStaleFilesBeforeUsingATemplate() {
        when(KVMSystemTags.VM_EDK.hasTag(vmUuid)).thenReturn(false)
        mockSecureBootDisabled()
        [false, true].each { managed ->
            def done = mock(Completion)
            extension.preInstantiateVmResource(stoppedStart('A', 'A', managed), done)
            assert requests.last().cmd.hostFiles[0].operation == 'Check'
            unavailableSource()
            confirmCleanup('A')
            if (managed) {
                assert requests.last().cmd.hostFiles[0].operation == 'UpgradeNvRam'
                respond([success: true])
            }
            verify(done).success()
        }
    }

    @Test
    void missingEdkRecordDoesNotDiscardAnExistingPlainFile() {
        when(KVMSystemTags.VM_EDK.hasTag(vmUuid)).thenReturn(false)
        def done = mock(Completion)
        extension.preInstantiateVmResource(stoppedStart('A', 'B', false), done)
        assert requests.size() == 1 && !requests.first().cmd.hostFiles[0].operation
        respond([success: true, hostFiles: [[vmUuid: vmUuid, type: 'NvRam', fileFormat: 'Raw', contentBase64: 'VjE=']]])
        assert requests*.host == ['A', 'B'] && requests.last().cmd.hostFiles[0].contentBase64 == 'VjE='
        respond([success: true])
        verify(done).success()
    }

    @Test
    void missingPreviouslyBootedPlainFileCannotInitializeOnSameHost() {
        mockSecureBootDisabled()
        [false, true].each { managed ->
            def done = mock(Completion)
            extension.preInstantiateVmResource(stoppedStart('A', 'A', managed), done)
            def read = requests.last()
            def file = read.cmd.hostFiles[0]
            assert read.host == 'A' && read.uri == KVMConstant.READ_VM_HOST_FILE_PATH
            assert [file.type, file.vmUuid, file.operation, file.path] == ['NvRam', vmUuid, 'Check', null]
            unavailableSource()
            verify(done).fail(any(ErrorCode))
        }
        assert requests.size() == 2
    }

    @Test
    void unknownSourceWithUefiHistoryCannotInitialize() {
        [false, true].each { managed ->
            def done = mock(Completion)
            extension.preInstantiateVmResource(stoppedStart(null, 'B', managed), done)
            verify(done).fail(any(ErrorCode))
        }
        assert requests.empty
    }

    @Test
    void resetCleansOldPlainFileBeforeRetiringTheLastManagedCopy() {
        def manager = new KvmTpmManager()
        manager.databaseFacade = extension.databaseFacade
        manager.secureBootExtensions = extension
        manager.bus = mock(CloudBus)
        def deleted = []
        doAnswer { call ->
            if (call.arguments[0] instanceof VmHostFileDeletionMsg) {
                deleted << call.arguments[0].uuid
            }
            call.arguments[1].run(new MessageReply())
        }.when(manager.bus).send((NeedReplyMessage) any(NeedReplyMessage), (CloudBusCallBack) any(CloudBusCallBack))
        vm.lastHostUuid = 'old'
        vm.rootVolumeUuid = 'root'
        def location = mock(Query, RETURNS_SELF)
        when(em.createNativeQuery(contains('LocalStorageResourceRefVO'))).thenReturn(location)
        when(location.resultList).thenReturn(['A'])
        def tpm = mock(Q, RETURNS_SELF)
        def hosts = mock(Q, RETURNS_SELF)
        db.when({ Q.New(TpmVO) } as MockedStatic.Verification).thenReturn(tpm)
        db.when({ Q.New(HostVO) } as MockedStatic.Verification).thenReturn(hosts)
        when(hosts.isExists()).thenReturn(true)
        def path = KVMConstant.buildNvramFilePath(vmUuid)
        when(files.isExists()).thenReturn(true)
        def nvRam = new VmHostFileVO(uuid: 'nvram', hostUuid: 'A', type: VmHostFileType.NvRam, path: path)
        def state = new VmHostFileVO(uuid: 'tpm', hostUuid: 'A', type: VmHostFileType.TpmState,
                path: KVMConstant.buildTpmStateFilePath(vmUuid))
        // The most recent file can be TPM state. An earlier NVRAM record must survive a cleanup failure too.
        when(files.list()).thenReturn([nvRam, state], [nvRam])

        def reset = { completion ->
            def context = new KvmTpmManager.ResetVmTpmContext(vmInstanceUuid: vmUuid)
            manager.resetVmTpm(context, completion)
            return context
        }

        def failed = mock(Completion)
        def first = reset(failed)
        assert requests*.uri == [KVMConstant.CLEAN_FIRMWARE_FLASH]
        assert requests.first().host == 'A' && !requests.first().cmd.cleanupUnregisteredNvRam
        respond([success: false, error: 'still in use'])
        verify(failed).fail(any(ErrorCode))
        assert !first.hostFileUuidListDeleteSuccessfully.contains(nvRam.uuid)
        assert !deleted.contains(nvRam.uuid)
        verify(KVMSystemTags.VM_EDK, never()).deleteInherentTag(vmUuid)
        assert requests.size() == 1

        def done = mock(Completion)
        reset(done)
        respond([success: true, cleanupCompleted: true])
        assert requests.last().cmd.hostFiles[0].operation == 'Delete'
        assert requests.last().cmd.hostFiles[0].path == path
        verify(KVMSystemTags.VM_EDK, never()).deleteInherentTag(vmUuid)
        respond([success: true])
        verify(done).success()
        assert deleted.contains(nvRam.uuid)
        verify(KVMSystemTags.VM_EDK).deleteInherentTag(vmUuid)
    }

    @Test
    void failedReadOrInvalidReplyCannotAuthorizeCleanup() {
        when(KVMSystemTags.VM_EDK.hasTag(vmUuid)).thenReturn(false)
        def error = new ErrorCode(details: 'offline')
        def unavailable = [vmUuid: vmUuid, type: 'NvRam', operation: 'Check', error: 'unavailable']
        ['A', 'B'].each { target ->
            def done = mock(Completion)
            extension.preInstantiateVmResource(stoppedStart('A', target, true), done)
            requests.last().callback.fail(error)
            verify(done).fail(error)
            [[hostFiles: [unavailable]], [success: false, hostFiles: [unavailable]],
             [success: true, error: 'rpc failed', hostFiles: [unavailable]],
             [success: true, hostFiles: []],
             [success: true, hostFiles: [[vmUuid: vmUuid, type: 'NvRam', error: 'invalid volume']]],
             [success: true, hostFiles: [unavailable + [vmUuid: 'other']]],
             [success: true, hostFiles: [unavailable + [contentBase64: 'YQ==']]],
             [success: true, hostFiles: [[vmUuid: vmUuid, type: 'NvRam']]]].each { reply ->
                def failed = mock(Completion)
                extension.preInstantiateVmResource(stoppedStart('A', target, true), failed)
                respond(reply)
                verify(failed).fail(any(ErrorCode))
            }
        }
        assert requests.every { it.host == 'A' && it.uri == KVMConstant.READ_VM_HOST_FILE_PATH }
    }

    @Test
    void failedVolumeMoveDoesNotMakeTargetTheSourceOnRetry() {
        // A failed volume move leaves B with V1. The next attempt must copy A's updated V2.
        ['VjE=', 'VjI='].each { value ->
            def done = mock(Completion)
            extension.copyStoppedVmHostFiles(vmUuid, 'A', 'B', checkTpmKey, done)
            assert requests.last().host == 'A'
            respond([success: true, hostFiles: [[vmUuid: vmUuid, type: 'NvRam', fileFormat: 'Raw', contentBase64: value]]])
            assert requests.last().host == 'B' && requests.last().cmd.hostFiles[0].contentBase64 == value
            respond([success: true])
            verify(done).success()
        }
    }

    @Test
    void emptySourceCannotResurrectStaleFilesAfterReset() {
        when(KVMSystemTags.VM_EDK.hasTag(vmUuid)).thenReturn(false)
        def failed = mock(Completion)
        extension.copyStoppedVmHostFiles(vmUuid, 'A', 'B', checkTpmKey, failed)
        unavailableSource()
        assert requests*.host == ['A', 'B'] && requests.last().uri == KVMConstant.CLEAN_FIRMWARE_FLASH
        respond([success: true, cleanupCompleted: false])
        verify(failed).fail(any(ErrorCode))

        def done = mock(Completion)
        extension.preInstantiateVmResource(stoppedStart('A', 'B', false), done)
        unavailableSource()
        confirmCleanup('B')
        verify(done).success()
    }

    @Test
    void plainStartUsesLastHostEvenWhenReturningToAnOldHost() {
        checkPlainStartAcrossHosts()
    }

    @Test
    void csmStartCopiesLatestVariablesWithoutAnExplicitColdMigration() {
        useCsm()
        checkPlainStartAcrossHosts()
    }

    private Completion preparePlainStart(String source, String target, Message message = new APIStartVmInstanceMsg()) {
        def spec = stoppedStart(source, target, false)
        spec.message = message
        def done = mock(Completion)
        extension.preInstantiateVmResource(spec, done)
        return done
    }

    private void checkPlainStartAcrossHosts() {
        def values = [A: 'V1', B: 'V0']
        ['B', 'C', 'A'].eachWithIndex { destination, i ->
            def source = ['A', 'B', 'C'][i]
            def message = i == 1 ? new StartVmInstanceMsg() : new APIStartVmInstanceMsg()
            def done = preparePlainStart(source, destination, message)
            verify(done, never()).success()
            assert requests.last().host == source && requests.last().cmd.hostFiles[0].vmUuid == vmUuid
            respond([success: true, hostFiles: [[vmUuid: vmUuid, type: 'NvRam', fileFormat: 'Raw',
                    contentBase64: values[source].bytes.encodeBase64().toString()]]])
            def write = requests.last()
            def file = write.cmd.hostFiles[0]
            assert write.host == destination && file.vmUuid == vmUuid && file.operation == 'Write'
            assert new String(file.contentBase64.decodeBase64()) == "V${i + 1}"
            respond([success: true])
            verify(done).success()
            values[destination] = "V${i + 2}".toString()
        }
        assert requests.size() == 6
    }

    @Test
    void csmStartNeverReplacesAnUnreadableStoreWithATemplate() {
        useCsm()
        ['A', 'B'].each { target ->
            def done = preparePlainStart('A', target, new StartVmInstanceMsg())
            assert requests*.host == ['A']
            assert requests.first().cmd.hostFiles[0].operation == (target == 'A' ? 'Check' : null)
            unavailableSource()
            verify(done).fail(any(ErrorCode))
            verify(done, never()).success()
            assert requests*.uri == [KVMConstant.READ_VM_HOST_FILE_PATH]
            requests.clear()
        }
        verify(preparePlainStart(null, 'B')).fail(any(ErrorCode))
        assert requests.empty
    }

    @Test
    void csmWithoutEdkHistoryAllowsLocalInitializationButProtectsExistingRemoteFiles() {
        useCsm()
        when(KVMSystemTags.VM_EDK.hasTag(vmUuid)).thenReturn(false)
        [null, 'A'].each { source ->
            verify(preparePlainStart(source, 'A')).success()
        }
        assert requests.empty

        def failed = preparePlainStart('A', 'B')
        assert requests*.host == ['A']
        unavailableSource()
        verify(failed).fail(any(ErrorCode))
        assert requests.size() == 1
        requests.clear()
        checkPlainStartAcrossHosts()
    }

    @Test
    void csmStartRetriesFromTheSourceAfterReadAndWriteFailures() {
        useCsm()
        def offline = preparePlainStart('A', 'B')
        assert requests*.host == ['A']
        def error = new ErrorCode(details: 'host unavailable')
        requests.last().callback.fail(error)
        verify(offline).fail(error)
        verify(offline, never()).success()

        def invalid = preparePlainStart('A', 'B')
        respond([success: true, hostFiles: [[vmUuid: vmUuid, type: 'NvRam', error: 'invalid firmware']]])
        verify(invalid).fail(any(ErrorCode))
        assert requests*.host == ['A', 'A']

        def failed = startUntilPlainWrite()
        respond([success: false, error: 'write failed'])
        verify(failed).fail(any(ErrorCode))
        verify(failed, never()).success()

        def retried = startUntilPlainWrite()
        respond([success: true])
        verify(retried).success()
    }

    @Test
    void plainWriteRequiresExplicitSuccessBeforeStart() {
        [[:], [error: 'write failed'], [success: true, error: 'write failed'], [success: false]].each { response ->
            def done = startUntilPlainWrite()
            respond(response)
            verify(done).fail(any(ErrorCode))
            verify(done, never()).success()
        }
    }

    private Completion startUntilPlainWrite() {
        requests.clear()
        def done = preparePlainStart('A', 'B')
        assert requests*.host == ['A']
        respond([success: true, hostFiles: [[vmUuid: vmUuid, type: 'NvRam', fileFormat: 'Raw', contentBase64: 'VjE=']]])
        assert requests*.host == ['A', 'B']
        verify(done, never()).success()
        return done
    }

    @Test
    void csmOnlyPreparesUnregisteredFilesOnOrdinaryX86Starts() {
        useCsm()
        def spec = stoppedStart('A', 'B', false)
        def expectNoFileAccess = {
            def done = mock(Completion)
            extension.preInstantiateVmResource(spec, done)
            verify(done).success()
            assert requests.empty
        }
        [null, new RestoreVmInstanceMsg(), new HaStartVmInstanceMsg()].each { message ->
            spec.message = message
            expectNoFileAccess()
        }
        spec.message = new APIStartVmInstanceMsg()
        [VmOperation.NewCreate, VmOperation.Reboot].each { operation ->
            spec.currentVmOperation = operation
            expectNoFileAccess()
        }
        spec.currentVmOperation = VmOperation.Start
        spec.vmInventory.architecture = 'aarch64'
        expectNoFileAccess()

        spec.vmInventory.architecture = 'x86_64'
        when(files.isExists()).thenReturn(true)
        expectNoFileAccess()
    }

    @Test
    void upgradeWaitsForPlainFileFromColdMigrationDestination() {
        mockSecureBootDisabled()
        def incoming = [vmUuid: vmUuid, type: 'NvRam', fileFormat: 'Raw', contentBase64: 'VjE=']
        extension.copyStoppedVmHostFiles(vmUuid, 'A', 'B', checkTpmKey, mock(Completion))
        respond([success: true, hostFiles: [incoming]])
        assert requests.last().host == 'B'
        respond([success: true])

        def spec = stoppedStart('B', 'C', true)
        def done = mock(Completion)
        extension.preInstantiateVmResource(spec, done)
        assert requests.last().host == 'B' && requests.last().uri == KVMConstant.READ_VM_HOST_FILE_PATH
        respond([success: true, hostFiles: [incoming]])
        def file = requests.last().cmd.hostFiles[0]
        assert requests.last().host == 'C' && file.vmUuid == vmUuid && file.contentBase64 == 'VjE='
        verify(done, never()).success()
        respond([success: true])
        assert requests.last().host == 'C' && requests.last().cmd.hostFiles[0].operation == 'UpgradeNvRam'
        verify(done, never()).success()
        respond([success: true])
        verify(done).success()
    }

    @Test
    void missingSourceDuringCrossHostStartCannotUseOldTarget() {
        mockSecureBootDisabled()
        [false, true].each { managed ->
            def done = mock(Completion)
            extension.preInstantiateVmResource(stoppedStart('A', 'B', managed), done)
            assert requests.last().host == 'A'
            respond([success: true, hostFiles: [[vmUuid: vmUuid, type: 'NvRam', error: 'missing']]])
            verify(done).fail(any(ErrorCode))
            verify(done, never()).success()
        }
        assert requests.size() == 2 && requests.every { it.uri == KVMConstant.READ_VM_HOST_FILE_PATH }
    }

    @Test
    void sameHostChecksWithoutTransferAndHaSkipsTheCheck() {
        def ha = stoppedStart('A', 'B', false)
        ha.message = new HaStartVmInstanceMsg()
        def bypass = mock(Completion)
        extension.preInstantiateVmResource(ha, bypass)
        verify(bypass).success()
        assert requests.empty
        def done = mock(Completion)
        extension.preInstantiateVmResource(stoppedStart('A', 'A', false), done)
        assert requests.last().cmd.hostFiles[0].operation == 'Check'
        respond([success: true, hostFiles: [[type: 'NvRam', vmUuid: vmUuid, operation: 'Check']]])
        verify(done).success()
        assert requests.size() == 1
    }

    @Test
    void keepLegacyUntilRegistrationAndReuseManagedFileAfterStartFailure() {
        when(KVMSystemTags.VM_EDK.hasTag(vmUuid)).thenReturn(false)
        def spec = new VmInstanceSpec(vmInventory: new VmInstanceInventory(uuid: vmUuid, architecture: 'x86_64'),
                currentVmOperation: VmOperation.Start, destHost: new HostInventory(uuid: 'target', hypervisorType: 'KVM'),
                devicesSpec: new VmDevicesSpec(nvRam: new NvRamSpec(needRegister: true)))
        mockSecureBootDisabled()
        def failed = mock(Completion)
        extension.preInstantiateVmResource(spec, failed)
        assert requests.last().host == 'target'
        def file = requests.last().cmd.hostFiles[0]
        assert [file.operation, file.path, file.secureBoot] == ['UpgradeNvRam', KVMConstant.buildNvramFilePath(vmUuid), false]
        respond([success: false, error: 'invalid FTW'])
        verify(failed).fail(any(ErrorCode))

        // A pre-start check can still fail after the agent has saved the file.
        2.times {
            def done = mock(Completion)
            extension.preInstantiateVmResource(spec, done)
            assert requests.last().cmd.hostFiles[0].operation == 'UpgradeNvRam'
            respond([success: true])
            verify(done).success()
        }
        verifyNoInteractions(em, tags, backups)
        verify(VmSystemTags.LEGACY_OVMF, never()).deleteInherentTag(vmUuid)

        def cmd = startCommand(spec)
        assert cmd.modernOvmf && !cmd.secureBoot && cmd.nvRam.installPath == file.path
        def order = inOrder(em, tags)
        order.verify(em).persist(any(VmHostFileVO))
        order.verify(tags).deleteSystemTagInCurrentTransaction('vm::ovmf::legacy', vmUuid, 'VmInstanceVO', null)
        verify(extension.databaseFacade).entityForTranscationCallback(Operation.PERSIST, VmHostFileVO)
        verify(extension.databaseFacade, never()).persist(any(VmHostFileVO))

        extension.startVmOnKvmFailed(new KVMHostInventory(uuid: 'target'), spec, new ErrorCode())
        when(files.isExists()).thenReturn(true)
        when(files.find()).thenReturn(new VmHostFileVO(type: VmHostFileType.NvRam, hostUuid: 'target', path: file.path))
        extension.bus = mock(CloudBus)
        doAnswer { call ->
            assert call.arguments[0].nvRamPath == file.path
            call.arguments[1].run(new MessageReply())
        }.when(extension.bus).send((NeedReplyMessage) any(NeedReplyMessage), (CloudBusCallBack) any(CloudBusCallBack))
        def retry = mock(Completion)
        extension.preInstantiateVmResource(spec, retry)
        verify(retry).success()
        assert requests.size() == 3
    }

    @Test
    void registrationAndTagFailuresStopStartup() {
        def spec = new VmInstanceSpec(vmInventory: new VmInstanceInventory(uuid: vmUuid, architecture: 'x86_64'),
                devicesSpec: new VmDevicesSpec(nvRam: new NvRamSpec(needRegister: true)))
        mockSecureBootDisabled()
        doThrow(new IllegalStateException('registration failed')).doNothing().when(em).persist(any(VmHostFileVO))
        assertThrows(IllegalStateException) { startCommand(spec) }
        verifyNoInteractions(tags)

        doThrow(new IllegalStateException('delete failed')).doNothing().when(tags)
                .deleteSystemTagInCurrentTransaction('vm::ovmf::legacy', vmUuid, 'VmInstanceVO', null)
        assertThrows(IllegalStateException) { startCommand(spec) }
        when(legacyTags.isExists()).thenReturn(true, false)
        assertThrows(OperationFailureException) { startCommand(spec) }
        assert startCommand(spec).modernOvmf
    }

    @Test
    void newManagedVmUsesStartCommandWithoutExtraNvRamRequest() {
        when(VmSystemTags.LEGACY_OVMF.hasTag(vmUuid)).thenReturn(false)
        def spec = new VmInstanceSpec(vmInventory: new VmInstanceInventory(uuid: vmUuid, architecture: 'x86_64'),
                currentVmOperation: VmOperation.NewCreate, destHost: new HostInventory(uuid: 'target', hypervisorType: 'KVM'),
                devicesSpec: new VmDevicesSpec(nvRam: new NvRamSpec(needRegister: true)))
        mockSecureBootDisabled()
        def done = mock(Completion)
        extension.preInstantiateVmResource(spec, done)
        verify(done).success()
        verify(backups).find()
        def cmd = startCommand(spec)
        assert cmd.modernOvmf && cmd.nvRam.installPath == KVMConstant.buildNvramFilePath(vmUuid)
        assert requests.empty
        verifyNoInteractions(tags)
    }

    @Test
    void secureBootAloneUpgradesLegacyNvRamAndNeverDowngradesIt() {
        when(KVMSystemTags.VM_EDK.hasTag(vmUuid)).thenReturn(false)
        def spec = new VmInstanceSpec(vmInventory: new VmInstanceInventory(uuid: vmUuid, architecture: 'x86_64'),
                currentVmOperation: VmOperation.Start, destHost: new HostInventory(uuid: 'target', hypervisorType: 'KVM'))
        def config = mock(ResourceConfigFacade)
        def secureBoot = mock(ResourceConfig)
        extension.resourceConfigFacade = config
        def devices = new VmTpmExtensions(resourceConfigFacade: config, vmTpmManager: new VmTpmManager())
        when(config.getResourceConfig(VmGlobalConfig.ENABLE_UEFI_SECURE_BOOT.identity)).thenReturn(secureBoot)
        when(secureBoot.getResourceConfigValue(vmUuid, Boolean)).thenReturn(true)
        when(config.getResourceConfigValue(VmGlobalConfig.ENABLE_UEFI_SECURE_BOOT, vmUuid, Boolean)).thenReturn(true)
        def tpm = mock(Q, RETURNS_SELF)
        db.when({ Q.New(TpmVO) } as MockedStatic.Verification).thenReturn(tpm)
        devices.afterBuildVmSpec(spec)
        assert spec.devicesSpec.nvRam.needRegister && spec.devicesSpec.tpm == null
        def done = mock(Completion)
        extension.preInstantiateVmResource(spec, done)
        def file = requests.first().cmd.hostFiles[0]
        assert file.operation == 'UpgradeNvRam' && file.secureBoot
        respond([success: true])
        verify(done).success()
        verifyNoInteractions(tags, em)
        when(config.getResourceConfig(KVMGlobalConfig.VM_EDK_VERSION_CONFIG.identity)).thenReturn(secureBoot)
        def enabled = startCommand(spec)
        assert enabled.modernOvmf && enabled.secureBoot
        verify(tags).deleteSystemTagInCurrentTransaction('vm::ovmf::legacy', vmUuid, 'VmInstanceVO', null)

        when(VmSystemTags.LEGACY_OVMF.hasTag(vmUuid)).thenReturn(false)
        when(secureBoot.getResourceConfigValue(vmUuid, Boolean)).thenReturn(false)
        devices.afterBuildVmSpec(spec)
        assert !spec.devicesSpec.nvRam.needRegister
        def cmd = startCommand(spec)
        assert cmd.modernOvmf && !cmd.secureBoot && cmd.nvRam == null
    }

    @Test
    void missingExplicitBackupNeverFallsBackToPlainNvRam() {
        def spec = new VmInstanceSpec(vmInventory: new VmInstanceInventory(uuid: vmUuid, architecture: 'x86_64'),
                currentVmOperation: VmOperation.Start, destHost: new HostInventory(uuid: 'target', hypervisorType: 'KVM'),
                devicesSpec: new VmDevicesSpec(nvRam: new NvRamSpec(needRegister: true, backupFileUuid: 'backup')))
        def done = mock(Completion)
        extension.preInstantiateVmResource(spec, done)
        verify(backups).find()
        verify(done).fail(any(ErrorCode))
        verifyNoInteractions(tags)
        assert requests.empty
    }

    @Test
    void copiesPlainNvRamBeforeFirstSecureBootOnEitherFirmware() {
        when(extension.vmTpmManager.vmHostFileTypeToSaveForVm(vmUuid)).thenReturn([VmHostFileType.NvRam] as Set)
        extension.copyStoppedVmHostFiles(vmUuid, 'source', 'target', checkTpmKey, mock(Completion))
        assert requests*.uri == [KVMConstant.READ_VM_HOST_FILE_PATH]
        assert requests.first().cmd.hostFiles[0].vmUuid == vmUuid
        when(VmSystemTags.LEGACY_OVMF.hasTag(vmUuid)).thenReturn(false)
        extension.copyStoppedVmHostFiles(vmUuid, 'source', 'target', checkTpmKey, mock(Completion))
        assert requests.size() == 2 && requests.last().cmd.hostFiles[0].vmUuid == vmUuid
    }

    @Test
    void disablingLastFeatureKeepsManagedVariablesForRetryOnAnotherHost() {
        when(VmSystemTags.LEGACY_OVMF.hasTag(vmUuid)).thenReturn(false)
        when(files.isExists()).thenReturn(true)
        def spec = new VmInstanceSpec(vmInventory: new VmInstanceInventory(uuid: vmUuid, architecture: 'x86_64'),
                currentVmOperation: VmOperation.Start, destHost: new HostInventory(uuid: 'target', hypervisorType: 'KVM'))
        def path = KVMConstant.buildNvramFilePath(vmUuid)
        extension.bus = mock(CloudBus)
        def syncs = []
        doAnswer { call ->
            syncs << call.arguments[0]
            if (syncs.size() > 1) {
                call.arguments[1].run(new MessageReply())
            }
        }.when(extension.bus).send((NeedReplyMessage) any(NeedReplyMessage), (CloudBusCallBack) any(CloudBusCallBack))
        extension.copyStoppedVmHostFiles(vmUuid, 'source', 'target', checkTpmKey, mock(Completion))
        assert syncs.size() == 1 && syncs.first().nvRamPath == path && requests.empty

        def file = new VmHostFileVO(uuid: 'file', type: VmHostFileType.NvRam, hostUuid: 'target', path: path)
        when(files.find()).thenReturn(file)
        spec.devicesSpec = new VmDevicesSpec(nvRam: new NvRamSpec(needRegister: true))
        def stillManaged = mock(Completion)
        extension.preInstantiateVmResource(spec, stillManaged)
        verify(stillManaged).success()
        assert requests.empty && syncs.last().nvRamPath == path

        spec.devicesSpec.nvRam.needRegister = false
        when(files.listValues()).thenReturn(['source', 'intermediate', 'target'])
        def update = mock(UpdateQuery, RETURNS_SELF)
        def sql = mockStatic(SQL)
        try {
            sql.when({ SQL.New(VmHostFileVO) } as MockedStatic.Verification).thenReturn(update)
            def failed = mock(Completion)
            extension.preInstantiateVmResource(spec, failed)
            def restore = requests.last().cmd.hostFiles[0]
            assert [restore.operation, restore.path, restore.secureBoot] == ['RestorePlainNvRam', path, false]
            respond([success: false, error: 'write failed'])
            verify(failed).fail(any(ErrorCode))
            verify(update, never()).hardDelete()

            def done = mock(Completion)
            extension.preInstantiateVmResource(spec, done)
            verify(update, never()).hardDelete()
            respond([success: true])
            verify(done).success()
            def host = new KVMHostInventory(uuid: 'target')
            extension.startVmOnKvmFailed(host, spec, new ErrorCode())
            verify(update, never()).hardDelete()

            def content = mock(Q, RETURNS_SELF)
            db.when({ Q.New(VmHostFileContentVO) } as MockedStatic.Verification).thenReturn(content)
            when(content.find()).thenReturn(new VmHostFileContentVO(format: VmHostFileContentFormat.Raw, content: 'V1'.bytes))
            def retry = mock(Completion)
            def retrySpec = stoppedStart('source', 'source', false)
            extension.preInstantiateVmResource(retrySpec, retry)
            def write = requests.last().cmd.hostFiles[0]
            assert requests.last().host == 'source'
            assert [write.operation, write.path, write.contentBase64] == ['Write', path, 'VjE=']
            respond([success: true])
            assert requests.last().host == 'source'
            assert requests.last().cmd.hostFiles[0].operation == 'RestorePlainNvRam'
            respond([success: true])
            verify(retry).success()
            extension.startVmOnKvmSuccess(new KVMHostInventory(uuid: 'source'), retrySpec)
            verify(update).eq(VmHostFileVO_.vmInstanceUuid, vmUuid)
            verify(update).eq(VmHostFileVO_.type, VmHostFileType.NvRam)
            firmwareHosts.verify({
                KVMVmFirmwareFlashCleanup.recordFirmwareHosts(vmUuid, 'source', 'intermediate', 'target')
            } as MockedStatic.Verification)
            verify(update).hardDelete()
            verifyNoInteractions(backups)
            when(files.isExists()).thenReturn(false)
            extension.preInstantiateVmResource(stoppedStart('source', 'target', false), mock(Completion))
            assert requests.last().host == 'source' && requests.last().cmd.hostFiles[0].vmUuid == vmUuid
            verifyNoInteractions(tags)
        } finally {
            sql.close()
        }
    }

    @Test
    void finalFirmwareCleanupOnlyDeletesUnregisteredNvRamOnThatHost() {
        def cleanup = new KVMVmFirmwareFlashCleanup()
        cleanup.dbf = extension.databaseFacade
        cleanup.thdf = mock(ThreadFacade)
        cleanup.bus = mock(CloudBus)
        when(cleanup.dbf.isExist('target', HostVO)).thenReturn(true)
        def jobs = mock(Q, RETURNS_SELF)
        when(jobs.isExists()).thenReturn(true)
        db.when({ Q.New(GarbageCollectorVO) } as MockedStatic.Verification).thenReturn(jobs)
        when(cleanup.thdf.chainSubmit(any(ChainTask))).thenAnswer { call ->
            call.arguments[0].run(mock(SyncTaskChain))
            null
        }
        doAnswer { call ->
            requests << new groovy.json.JsonSlurper().parseText(call.arguments[0].command)
            null
        }.when(cleanup.bus).send((NeedReplyMessage) any(KVMHostAsyncHttpCallMsg), (CloudBusCallBack) any(CloudBusCallBack))

        def labels = mockConstruction(JsonLabel)
        try {
            [true, false].each { registered ->
                when(files.isExists()).thenReturn(registered)
                cleanup.handleMessage(new KVMVmFirmwareFlashCleanupMsg(vmUuid: vmUuid, hostUuid: 'target', jobUuid: 'gc'))
                assert requests.last().cleanupInactiveDomain
                assert requests.last().cleanupUnregisteredNvRam == !registered
            }
            verify(files, times(2)).eq(VmHostFileVO_.vmInstanceUuid, vmUuid)
            verify(files, times(2)).eq(VmHostFileVO_.hostUuid, 'target')
            verify(files, times(2)).eq(VmHostFileVO_.type, VmHostFileType.NvRam)
        } finally {
            labels.close()
        }
    }

    @Test
    void checksBothHostsBeforeCopyingPlainNvRamForNewTpm() {
        mockRecordedFileTypes([])
        when(extension.vmTpmManager.vmHostFileTypeToSaveForVm(vmUuid)).thenAnswer {
            [VmHostFileType.NvRam, VmHostFileType.TpmState] as Set
        }
        String tpmPath = KVMConstant.buildTpmStateFilePath(vmUuid)
        def missing = new CheckFileOnHostReply(existPaths: [:])
        def present = new CheckFileOnHostReply(existPaths: [(tpmPath): ''])
        def probeError = new ErrorCode(details: 'host file check failed')
        def syncError = new ErrorCode(details: 'missing required TpmState')
        def replies
        def checks
        extension.bus = mock(CloudBus)
        doAnswer { call ->
            checks = call.arguments[0]
            call.arguments[1].run(replies)
        }.when(extension.bus).send((List) anyList(), (CloudBusListCallBack) any(CloudBusListCallBack))
        doAnswer { call ->
            def sync = call.arguments[0]
            assert sync.hostUuid == 'source' && sync.tpmStateFolder == tpmPath && sync.requireAllFiles
            call.arguments[1].run(new MessageReply(error: syncError))
        }.when(extension.bus).send((NeedReplyMessage) any(NeedReplyMessage), (CloudBusCallBack) any(CloudBusCallBack))

        def failed = new CheckFileOnHostReply(error: probeError)
        [[present, missing, syncError], [missing, present, syncError],
         [failed, missing, probeError], [missing, failed, probeError], [present, failed, probeError]].each { source, target, error ->
            replies = [source, target]
            def done = mock(Completion)
            extension.copyStoppedVmHostFiles(vmUuid, 'source', 'target', checkTpmKey, done)
            assert checks*.hostUuid == ['source', 'target']
            assert checks*.paths == [[tpmPath], [tpmPath]]
            assert requests.empty
            verify(done).fail(error)
        }
    }

    @Test
    void copiesPlainNvRamBeforeFirstTpmBoot() {
        def records = mockRecordedFileTypes([])
        when(extension.vmTpmManager.vmHostFileTypeToSaveForVm(vmUuid)).thenAnswer {
            [VmHostFileType.NvRam, VmHostFileType.TpmState] as Set
        }
        String nvRamPath = KVMConstant.buildNvramFilePath(vmUuid)
        def syncs = []
        mockHostPaths([:])
        doAnswer { call ->
            syncs << call.arguments[0]
            return null
        }.when(extension.bus).send((NeedReplyMessage) any(NeedReplyMessage), (CloudBusCallBack) any(CloudBusCallBack))

        def done = mock(Completion)
        extension.copyStoppedVmHostFiles(vmUuid, 'source', 'target', checkTpmKey, done)
        def read = requests.first()
        verify(records).getResultList()
        assert [read.host, read.cmd.hostFiles[0].vmUuid, read.cmd.hostFiles[0].path] == ['source', vmUuid, null]
        respond([success: true, hostFiles: [[type: 'NvRam', vmUuid: vmUuid, fileFormat: 'Raw', contentBase64: 'YQ==', sha256: 'a' * 64]]])
        def write = requests.last()
        def file = write.cmd.hostFiles[0]
        assert [write.host, file.vmUuid, file.path, file.contentBase64] == ['target', vmUuid, null, 'YQ==']
        assert file.sha256 == 'a' * 64
        verify(done, never()).success()
        respond([success: true])
        verify(done).success()
        assert syncs.empty

        when(VmSystemTags.LEGACY_OVMF.hasTag(vmUuid)).thenReturn(false)
        extension.copyStoppedVmHostFiles(vmUuid, 'source', 'target', checkTpmKey, mock(Completion))
        assert requests.last().host == 'source' && requests.last().cmd.hostFiles[0].vmUuid == vmUuid

        when(files.isExists()).thenReturn(true)
        when(records.resultList).thenReturn([VmHostFileType.NvRam.name()])
        extension.copyStoppedVmHostFiles(vmUuid, 'source', 'target', checkTpmKey, mock(Completion))
        assert syncs.size() == 1 && syncs.every { it.hostUuid == 'source' && it.nvRamPath == nvRamPath && it.requireAllFiles }
        assert requests.size() == 3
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
            extension.copyStoppedVmHostFiles(vmUuid, 'source', 'target', checkTpmKey, done)
            verify(done).success()
        }
        assert requests.empty
    }

    @Test
    void csmUsesConfiguredFirmwareWithoutInheritedSecureBoot() {
        useCsm()
        def spec = stoppedStart('A', 'A', false)
        def config = mock(ResourceConfigFacade)
        def setting = mock(ResourceConfig)
        when(config.getResourceConfig(VmGlobalConfig.ENABLE_UEFI_SECURE_BOOT.identity)).thenReturn(setting)
        when(config.getResourceConfig(KVMGlobalConfig.VM_EDK_VERSION_CONFIG.identity)).thenReturn(setting)
        when(setting.getResourceConfigValue(vmUuid, Boolean)).thenReturn(true)
        when(setting.getResourceConfigValue(vmUuid, String)).thenReturn('test-edk')
        def tpm = mock(Q, RETURNS_SELF)
        db.when({ Q.New(TpmVO) } as MockedStatic.Verification).thenReturn(tpm)
        def manager = new VmTpmManager(resourceConfigFacade: config)
        def devices = new VmTpmExtensions(vmTpmManager: manager, resourceConfigFacade: config)
        devices.afterBuildVmSpec(spec)
        assert manager.vmHostFileTypeToSaveForVm(vmUuid).empty
        assert !spec.devicesSpec.nvRam?.needRegister
        extension.resourceConfigFacade = config
        def cmd = new StartVmCmd(vmInstanceUuid: vmUuid, bootMode: 'UEFI_WITH_CSM')
        extension.beforeStartVmOnKvm(new KVMHostInventory(uuid: 'A'), spec, cmd)
        assert cmd.edkVersion == 'test-edk'
        assert !cmd.secureBoot && !cmd.modernOvmf && cmd.nvRam == null
    }

    @Test
    void csmColdMigrationRejectsMissingPlainStore() {
        useCsm()
        def done = mock(Completion)
        extension.copyStoppedVmHostFiles(vmUuid, 'source', 'target', checkTpmKey, done)
        unavailableSource()
        verify(done).fail(any(ErrorCode))
        assert requests*.uri == [KVMConstant.READ_VM_HOST_FILE_PATH]
    }

    @Test
    void coldMigrationOnlyRequiresAKeyForTpmState() {
        VmGlobalConfig.ALLOWED_TPM_VM_WITHOUT_KMS = mock(GlobalConfig)
        when(VmGlobalConfig.ALLOWED_TPM_VM_WITHOUT_KMS.value(Boolean)).thenReturn(false)
        def tpm = mock(Q, RETURNS_SELF)
        db.when({ Q.New(TpmVO) } as MockedStatic.Verification).thenReturn(tpm)
        when(tpm.findValue()).thenReturn('tpm')
        def backend = mock(TpmEncryptedResourceKeyBackend)
        when(backend.findKeyProviderUuidByTpm('tpm')).thenReturn('provider')
        when(backend.findKeyVersionByTpm('tpm')).thenReturn(null)
        when(backend.checkTpmKeyProviderAttached('tpm')).thenReturn(true)
        def cold = new KvmTpmExtensions(secureBootExtensions: extension, resourceKeyBackend: backend)
        when(extension.vmTpmManager.vmHostFileTypeToSaveForVm(vmUuid)).thenAnswer {
            [VmHostFileType.NvRam, VmHostFileType.TpmState] as Set
        }
        def recorded = mockRecordedFileTypes([])
        mockHostPaths([:])
        when(KVMSystemTags.VM_EDK.hasTag(vmUuid)).thenReturn(false)
        def done = mock(Completion)
        cold.prepareColdMigration(vmUuid, 'A', 'B', done)
        assert requests*.host == ['A']
        unavailableSource()
        confirmCleanup('B')
        verify(done).success()
        verify(backend, never()).findKeyVersionByTpm('tpm')

        String path = KVMConstant.buildTpmStateFilePath(vmUuid)
        [[A: [path]], [B: [path]], [:]].each { paths ->
            mockHostPaths(paths)
            if (!paths) {
                when(recorded.resultList).thenReturn(['TpmState'])
            }
            def failed = mock(Completion)
            cold.prepareColdMigration(vmUuid, 'A', 'B', failed)
            def error = ArgumentCaptor.forClass(ErrorCode)
            verify(failed).fail(error.capture())
            assert error.value.details.contains('keyVersion')
            verify(extension.bus, never()).send(any(NeedReplyMessage), any(CloudBusCallBack))
        }
        assert requests.size() == 2
    }
}
