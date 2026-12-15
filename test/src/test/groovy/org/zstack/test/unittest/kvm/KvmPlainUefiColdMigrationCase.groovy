package org.zstack.test.unittest.kvm

import org.junit.After
import org.junit.Before
import org.junit.Test
import org.mockito.MockedConstruction
import org.mockito.MockedStatic
import org.mockito.stubbing.Answer
import org.zstack.compute.vm.VmGlobalConfig
import org.zstack.compute.vm.VmSystemTags
import org.zstack.compute.vm.devices.VmTpmExtensions
import org.zstack.compute.vm.devices.VmTpmManager
import org.zstack.core.Platform
import org.zstack.core.aspect.EncryptColumnAspect
import org.zstack.core.cloudbus.CloudBus
import org.zstack.core.cloudbus.CloudBusCallBack
import org.zstack.core.cloudbus.CloudBusListCallBack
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
import org.zstack.header.errorcode.OperationFailureException
import org.zstack.header.host.CheckFileOnHostReply
import org.zstack.header.host.HostInventory
import org.zstack.header.host.HostVO
import org.zstack.header.message.MessageReply
import org.zstack.header.message.NeedReplyMessage
import org.zstack.header.tag.SystemTagVO
import org.zstack.header.tpm.entity.TpmVO
import org.zstack.header.vm.VmInstanceConstant.VmOperation
import org.zstack.header.vm.VmInstanceInventory
import org.zstack.header.vm.VmInstanceSpec
import org.zstack.header.vm.VmInstanceState
import org.zstack.header.vm.VmInstanceVO
import org.zstack.header.vm.additions.VmHostBackupFileVO
import org.zstack.header.vm.additions.VmHostFileType
import org.zstack.header.vm.additions.VmHostFileVO
import org.zstack.header.vm.additions.VmHostFileVO_
import org.zstack.header.vm.devices.NvRamSpec
import org.zstack.header.vm.devices.VmDevicesSpec
import org.zstack.kvm.KVMVmFirmwareFlashCleanup
import org.zstack.kvm.KVMVmFirmwareFlashCleanupMsg
import org.zstack.kvm.KVMAgentCommands.StartVmCmd
import org.zstack.kvm.KVMConstant
import org.zstack.kvm.KVMGlobalConfig
import org.zstack.kvm.KVMHostAsyncHttpCallMsg
import org.zstack.kvm.KVMHostInventory
import org.zstack.kvm.KvmCommandFailureChecker
import org.zstack.kvm.KvmCommandSender
import org.zstack.kvm.KvmResponseWrapper
import org.zstack.kvm.efi.KvmSecureBootExtensions
import org.zstack.kvm.tpm.KvmTpmExtensions
import org.zstack.kvm.vmfiles.message.SyncVmHostFilesFromHostMsg
import org.zstack.resourceconfig.ResourceConfig
import org.zstack.resourceconfig.ResourceConfigFacade
import org.zstack.tag.PatternedSystemTag
import org.zstack.tag.SystemTag
import org.zstack.tag.TagManager

import javax.persistence.EntityManager
import javax.persistence.Query

import static org.junit.Assert.assertThrows
import static org.mockito.Mockito.*

class KvmPlainUefiColdMigrationCase {
    private final String vmUuid = '0123456789abcdef0123456789abcdef'
    private final KvmSecureBootExtensions extension = new KvmSecureBootExtensions()
    private final VmInstanceVO vm = new VmInstanceVO(architecture: 'x86_64', state: VmInstanceState.Stopped)
    private PatternedSystemTag originalTag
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
        encryption?.close()
        db?.close()
        senders?.close()
        platform?.close()
        firmwareHosts?.close()
        VmSystemTags.BOOT_MODE = originalTag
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
            extension.copyStoppedVmHostFiles(vmUuid, 'source', 'target', mock(Completion))
            assert syncs.last().nvRamPath == "/var/lib/libvirt/qemu/nvram/${vmUuid}-host-files/${vmUuid}.fd"
            assert (syncs.last().tpmStateFolder != null) == types.contains(VmHostFileType.TpmState)
        }
        assert syncs.size() == 2 && requests.empty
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

    @Test
    void keepLegacyUntilRegistrationAndReuseManagedFileAfterStartFailure() {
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
        extension.copyStoppedVmHostFiles(vmUuid, 'source', 'target', mock(Completion))
        assert requests*.uri == [KVMConstant.READ_VM_HOST_FILE_PATH]
        assert requests.first().cmd.hostFiles[0].vmUuid == vmUuid
        when(VmSystemTags.LEGACY_OVMF.hasTag(vmUuid)).thenReturn(false)
        extension.copyStoppedVmHostFiles(vmUuid, 'source', 'target', mock(Completion))
        assert requests.size() == 2 && requests.last().cmd.hostFiles[0].vmUuid == vmUuid
    }

    @Test
    void disablingLastFeatureCopiesManagedFileUntilPlainFileIsDurable() {
        when(VmSystemTags.LEGACY_OVMF.hasTag(vmUuid)).thenReturn(false)
        when(files.isExists()).thenReturn(true)
        def spec = new VmInstanceSpec(vmInventory: new VmInstanceInventory(uuid: vmUuid, architecture: 'x86_64'),
                currentVmOperation: VmOperation.Start, destHost: new HostInventory(uuid: 'target', hypervisorType: 'KVM'))
        def path = KVMConstant.buildNvramFilePath(vmUuid)
        extension.bus = mock(CloudBus)
        def syncs = []
        doAnswer { call ->
            syncs << call.arguments[0]
            if (call.arguments[0].hostUuid == 'target') {
                call.arguments[1].run(new MessageReply())
            }
        }.when(extension.bus).send((NeedReplyMessage) any(NeedReplyMessage), (CloudBusCallBack) any(CloudBusCallBack))
        extension.copyStoppedVmHostFiles(vmUuid, 'source', 'target', mock(Completion))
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
            verify(update).eq(VmHostFileVO_.vmInstanceUuid, vmUuid)
            verify(update).eq(VmHostFileVO_.type, VmHostFileType.NvRam)
            firmwareHosts.verify({
                KVMVmFirmwareFlashCleanup.recordFirmwareHosts(vmUuid, 'source', 'intermediate', 'target')
            } as MockedStatic.Verification)
            verify(update).hardDelete()
            verify(done).success()
            verifyNoInteractions(backups)
            when(files.isExists()).thenReturn(false)
            extension.copyStoppedVmHostFiles(vmUuid, 'target', 'source', mock(Completion))
            assert requests.last().cmd.hostFiles[0].vmUuid == vmUuid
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
        extension.bus = mock(CloudBus)
        doAnswer { call ->
            assert call.arguments[0]*.hostUuid == ['source', 'target']
            assert call.arguments[0].every { it.paths.contains(tpmPath) }
            call.arguments[1].run(replies)
        }.when(extension.bus).send((List) anyList(), (CloudBusListCallBack) any(CloudBusListCallBack))
        doAnswer { call ->
            def sync = call.arguments[0]
            assert sync.hostUuid == 'source' && sync.tpmStateFolder == tpmPath && sync.requireAllFiles
            call.arguments[1].run(new MessageReply(error: syncError))
        }.when(extension.bus).send((NeedReplyMessage) any(NeedReplyMessage), (CloudBusCallBack) any(CloudBusCallBack))

        [[present, missing, syncError], [missing, present, syncError],
         [missing, new CheckFileOnHostReply(error: probeError), probeError]].each { source, target, error ->
            replies = [source, target]
            def done = mock(Completion)
            extension.copyStoppedVmHostFiles(vmUuid, 'source', 'target', done)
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
        extension.bus = mock(CloudBus)
        doAnswer { call ->
            call.arguments[1].run([new CheckFileOnHostReply(existPaths: [(nvRamPath): '']), new CheckFileOnHostReply(existPaths: [:])])
        }.when(extension.bus).send((List) anyList(), (CloudBusListCallBack) any(CloudBusListCallBack))
        doAnswer { call ->
            syncs << call.arguments[0]
            return null
        }.when(extension.bus).send((NeedReplyMessage) any(NeedReplyMessage), (CloudBusCallBack) any(CloudBusCallBack))

        def done = mock(Completion)
        extension.copyStoppedVmHostFiles(vmUuid, 'source', 'target', done)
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
        extension.copyStoppedVmHostFiles(vmUuid, 'source', 'target', mock(Completion))
        assert requests.last().host == 'source' && requests.last().cmd.hostFiles[0].vmUuid == vmUuid

        when(files.isExists()).thenReturn(true)
        when(records.resultList).thenReturn([VmHostFileType.NvRam.name()])
        extension.copyStoppedVmHostFiles(vmUuid, 'source', 'target', mock(Completion))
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
            extension.copyStoppedVmHostFiles(vmUuid, 'source', 'target', done)
            verify(done).success()
        }
        assert requests.empty
    }
}
