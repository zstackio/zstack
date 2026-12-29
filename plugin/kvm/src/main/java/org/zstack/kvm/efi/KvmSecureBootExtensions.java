package org.zstack.kvm.efi;

import org.apache.commons.lang.StringUtils;
import org.springframework.beans.factory.annotation.Autowired;
import org.zstack.compute.vm.VmGlobalConfig;
import org.zstack.compute.vm.VmSystemTags;
import org.zstack.compute.vm.devices.VmTpmManager;
import org.zstack.core.Platform;
import org.zstack.core.cloudbus.CloudBus;
import org.zstack.core.cloudbus.CloudBusCallBack;
import org.zstack.core.cloudbus.CloudBusListCallBack;
import org.zstack.core.db.DatabaseFacade;
import org.zstack.core.db.DeadlockAutoRestart;
import org.zstack.core.db.Q;
import org.zstack.core.db.SQL;
import org.zstack.core.db.TransactionalCallback.Operation;
import org.zstack.core.workflow.SimpleFlowChain;
import org.zstack.header.core.Completion;
import org.zstack.header.core.ReturnValueCompletion;
import org.zstack.header.core.workflow.FlowDoneHandler;
import org.zstack.header.core.workflow.FlowErrorHandler;
import org.zstack.header.core.workflow.FlowTrigger;
import org.zstack.header.core.workflow.NoRollbackFlow;
import org.zstack.header.errorcode.ErrorCode;
import org.zstack.header.errorcode.ErrorCodeList;
import org.zstack.header.errorcode.OperationFailureException;
import org.zstack.header.exception.CloudRuntimeException;
import org.zstack.header.host.CheckFileOnHostMsg;
import org.zstack.header.host.CheckFileOnHostReply;
import org.zstack.header.host.HostConstant;
import org.zstack.header.image.ImageArchitecture;
import org.zstack.header.image.ImageBootMode;
import org.zstack.header.message.MessageReply;
import org.zstack.header.tag.SystemTagVO;
import org.zstack.header.tag.SystemTagVO_;
import org.zstack.header.tpm.entity.TpmVO;
import org.zstack.header.tpm.entity.TpmVO_;
import org.zstack.header.vm.APICreateVmInstanceMsg.DiskAO;
import org.zstack.header.vm.APIStartVmInstanceMsg;
import org.zstack.header.vm.PreVmInstantiateResourceExtensionPoint;
import org.zstack.header.vm.VmInstanceVO;
import org.zstack.header.vm.VmInstanceVO_;
import org.zstack.header.vm.VmInstanceConstant;
import org.zstack.header.vm.BeforeHaStartVmInstanceExtensionPoint;
import org.zstack.header.vm.HaStartVmInstanceMsg;
import org.zstack.header.vm.RestoreVmInstanceMsg;
import org.zstack.header.vm.StartVmInstanceMsg;
import org.zstack.header.vm.VmInstanceInventory;
import org.zstack.header.vm.VmInstanceMigrateExtensionPoint;
import org.zstack.header.vm.VmInstanceSpec;
import org.zstack.header.vm.VmInstanceState;
import org.zstack.header.vm.VmInstantiateResourceException;
import org.zstack.header.vm.VmMigrationType;
import org.zstack.header.vm.VmPreMigrationExtensionPoint;
import org.zstack.header.vm.VmReleaseResourceExtensionPoint;
import org.zstack.header.vm.additions.VmHostBackupFileVO;
import org.zstack.header.vm.additions.VmHostBackupFileVO_;
import org.zstack.header.vm.additions.VmHostFileContentVO;
import org.zstack.header.vm.additions.VmHostFileContentVO_;
import org.zstack.header.vm.additions.VmHostFileOperation;
import org.zstack.header.vm.additions.VmHostFileType;
import org.zstack.header.vm.additions.VmHostFileVO;
import org.zstack.header.vm.additions.VmHostFileVO_;
import org.zstack.header.storage.snapshot.ConsistentType;
import org.zstack.header.storage.snapshot.CreateVolumesSnapshotOverlayInnerMsg;
import org.zstack.header.storage.snapshot.TakeVolumesSnapshotOnKvmReply;
import org.zstack.header.storage.snapshot.VolumeSnapshotCreationExtensionPoint;
import org.zstack.header.storage.snapshot.VolumeSnapshotInventory;
import org.zstack.header.storage.snapshot.group.VolumeSnapshotGroupInventory;
import org.zstack.header.vm.devices.NvRamSpec;
import org.zstack.header.volume.VolumeInventory;
import org.zstack.header.volume.VolumeType;
import org.zstack.header.volume.VolumeVO;
import org.zstack.header.volume.VolumeVO_;
import org.zstack.kvm.KVMAgentCommands;
import org.zstack.kvm.KVMAgentCommands.*;
import org.zstack.kvm.KVMGlobalConfig;
import org.zstack.kvm.KVMHostInventory;
import org.zstack.kvm.KVMStartVmExtensionPoint;
import org.zstack.kvm.KVMSystemTags;
import org.zstack.kvm.KVMVmFirmwareFlashCleanup;
import org.zstack.kvm.KvmCommandSender;
import org.zstack.kvm.KvmResponseWrapper;
import org.zstack.kvm.VolumeTO;
import org.zstack.kvm.vmfiles.message.SyncVmHostFilesFromHostMsg;
import org.zstack.resourceconfig.ResourceConfig;
import org.zstack.resourceconfig.ResourceConfigFacade;
import org.zstack.tag.TagManager;
import org.zstack.utils.Utils;
import org.zstack.utils.logging.CLogger;

import javax.persistence.Tuple;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Base64;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

import static org.zstack.core.Platform.operr;
import static org.zstack.header.vm.additions.VmHostFileSyncReason.PreMigration;
import static org.zstack.header.vm.additions.VmHostFileSyncReason.PostMigration;
import static org.zstack.header.vm.additions.VmHostFileSyncReason.BeforeHaStart;
import static org.zstack.header.vm.additions.VmHostFileSyncReason.PrepareReRead;
import static org.zstack.header.vm.additions.VmHostFileSyncReason.PrepareRead;
import static org.zstack.header.vm.additions.VmHostFileSyncReason.ResourceRelease;
import static org.zstack.header.vm.additions.VmHostFileSyncReason.SnapshotGroupOnlineBackup;
import static org.zstack.header.vm.additions.VmHostFileType.NvRam;
import static org.zstack.kvm.KVMConstant.*;
import static org.zstack.utils.CollectionDSL.list;
import static org.zstack.utils.CollectionUtils.transformToSet;
import static org.zstack.utils.clouderrorcode.CloudOperationsErrorCode.*;

public class KvmSecureBootExtensions implements KVMStartVmExtensionPoint,
        PreVmInstantiateResourceExtensionPoint,
        VmPreMigrationExtensionPoint,
        VmReleaseResourceExtensionPoint,
        VmInstanceMigrateExtensionPoint,
        VolumeSnapshotCreationExtensionPoint,
        BeforeHaStartVmInstanceExtensionPoint {
    private static final CLogger logger = Utils.getLogger(KvmSecureBootExtensions.class);

    @Autowired
    private CloudBus bus;
    @Autowired
    private ResourceConfigFacade resourceConfigFacade;
    @Autowired
    private DatabaseFacade databaseFacade;
    @Autowired
    private TagManager tagManager;
    @Autowired
    private KvmVmHostFileFactory vmHostFileFactory;
    @Autowired
    private VmTpmManager vmTpmManager;
    @Autowired
    private KvmSecureBootManager secureBootManager;

    private static final String RESTORED_PLAIN_NVRAM = "kvm.restoredPlainNvRam";
    private final Object hostFileLock = new Object();

    @Override
    public void beforeStartVmOnKvm(KVMHostInventory host, VmInstanceSpec spec, KVMAgentCommands.StartVmCmd cmd) {
        if (VmTpmManager.isUefiBootMode(cmd.getBootMode())) {
            ResourceConfig secureBoot = resourceConfigFacade.getResourceConfig(VmGlobalConfig.ENABLE_UEFI_SECURE_BOOT.getIdentity());
            cmd.setSecureBoot(secureBoot.getResourceConfigValue(spec.getVmInventory().getUuid(), Boolean.class));
        }
        if (usesUefiFirmware(cmd.getBootMode())) {
            ResourceConfig resourceConfig = resourceConfigFacade.getResourceConfig(KVMGlobalConfig.VM_EDK_VERSION_CONFIG.getIdentity());
            final String edkVersion = resourceConfig.getResourceConfigValue(spec.getVmInventory().getUuid(), String.class);
            if (!Objects.equals(edkVersion, EDK_VERSION_NONE)) {
                cmd.setEdkVersion(edkVersion);
            }
        }

        boolean x86Uefi = isX86Uefi(spec.getVmInventory().getArchitecture(), cmd.getBootMode());
        boolean legacy = x86Uefi && VmSystemTags.LEGACY_OVMF.hasTag(cmd.getVmInstanceUuid());
        NvRamSpec nvRam = spec.getDevicesSpec().getNvRam();
        boolean managed = nvRam != null && nvRam.isNeedRegister();
        if (managed) {
            prepareNvRamToStartVmCmd(cmd, host, legacy);
        }
        if (x86Uefi) {
            cmd.setModernOvmf(managed || !legacy);
        }
    }

    private void prepareNvRamToStartVmCmd(KVMAgentCommands.StartVmCmd cmd, KVMHostInventory host, boolean legacy) {
        String vmUuid = cmd.getVmInstanceUuid();
        VolumeTO volume = new VolumeTO();
        volume.setDeviceType(VolumeTO.FILE);
        volume.setInstallPath(buildNvramFilePath(vmUuid));
        volume.setVolumeUuid(null); // not a volume
        synchronized (hostFileLock) {
            registerNvRam(vmUuid, host.getUuid(), volume.getInstallPath(), legacy);
        }
        cmd.setNvRam(volume);
    }

    // DbDeadlockAspect wraps each attempt in one transaction.
    @DeadlockAutoRestart
    private void registerNvRam(String vmUuid, String hostUuid, String path, boolean legacy) {
        final Timestamp now = Timestamp.from(Instant.now());
        VmHostFileVO nvRamFile = Q.New(VmHostFileVO.class)
                .eq(VmHostFileVO_.vmInstanceUuid, vmUuid)
                .eq(VmHostFileVO_.type, NvRam)
                .eq(VmHostFileVO_.hostUuid, hostUuid)
                .find();
        if (nvRamFile == null) {
            nvRamFile = new VmHostFileVO();
            nvRamFile.setUuid(Platform.getUuid());
            nvRamFile.setHostUuid(hostUuid);
            nvRamFile.setVmInstanceUuid(vmUuid);
            nvRamFile.setType(NvRam);
            nvRamFile.setPath(path);
            nvRamFile.setCreateDate(now);
            nvRamFile.setResourceName("NvRam file for " + vmUuid);
            // DatabaseFacade.persist starts a separate transaction.
            databaseFacade.entityForTranscationCallback(Operation.PERSIST, VmHostFileVO.class);
            databaseFacade.getEntityManager().persist(nvRamFile);
        } else {
            SQL.New(VmHostFileVO.class)
                    .eq(VmHostFileVO_.uuid, nvRamFile.getUuid())
                    .set(VmHostFileVO_.path, path)
                    .set(VmHostFileVO_.lastOpDate, now)
                    .update();
        }

        if (legacy) {
            String tag = VmSystemTags.LEGACY_OVMF.getTagFormat();
            String resourceType = VmInstanceVO.class.getSimpleName();
            // Both upgrade scripts and users can tag a VM for legacy OVMF.
            tagManager.deleteSystemTagInCurrentTransaction(tag, vmUuid, resourceType, null);
            if (Q.New(SystemTagVO.class).eq(SystemTagVO_.resourceUuid, vmUuid)
                    .eq(SystemTagVO_.resourceType, resourceType).eq(SystemTagVO_.tag, tag).isExists()) {
                throw new OperationFailureException(operr(ORG_ZSTACK_KVM_10165,
                        "cannot remove legacy OVMF tag for VM[uuid:%s]", vmUuid));
            }
        }
    }

    @Override
    public void preMigrateVm(VmInstanceInventory inv, String destHostUuid, Completion completion) {
        prepareNvRamBeforeMigration(inv, destHostUuid, completion);
    }

    @Override
    public void preVmMigration(VmInstanceInventory vm, VmMigrationType type, String dstHostUuid, Completion completion) {
        completion.success(); // use preMigrateVm instead of preVmMigration to prevent from handle twice
    }

    private void prepareNvRamBeforeMigration(VmInstanceInventory vm, String dstHostUuid, Completion completion) {
        String srcHostUuid = vm.getHostUuid();
        if (dstHostUuid == null || Objects.equals(srcHostUuid, dstHostUuid)) {
            completion.success();
            return;
        }

        Set<VmHostFileType> types = vmTpmManager.vmHostFileTypeToSaveForVm(vm.getUuid());
        if (types.isEmpty()) {
            completion.success();
            return;
        }
        SimpleFlowChain.of("prepare-host-files-before-vm-" + vm.getUuid() + "-migrate")
                .then("sync-source-host-files", trigger -> syncMigrationFiles(vm.getUuid(), srcHostUuid,
                        types, PreMigration.reason(), new Completion(trigger) {
                            @Override
                            public void success() {
                                trigger.next();
                            }

                            @Override
                            public void fail(ErrorCode errorCode) {
                                trigger.fail(errorCode);
                            }
                        }))
                .then("prepare-nvram-folder-on-dest-host", trigger -> {
                    if (!types.contains(NvRam)) {
                        trigger.next();
                        return;
                    }
                    VmHostFileTO to = new VmHostFileTO();
                    to.setPath(buildNvramFilePath(vm.getUuid()));
                    to.setType(NvRam.toString());
                    to.setOperation(VmHostFileOperation.Prepare.toString());

                    RewriteVmHostFilesContext context = new RewriteVmHostFilesContext();
                    context.hostUuid = dstHostUuid;
                    context.hostFiles = list(to);

                    rewriteVmHostFiles(context, new Completion(trigger) {
                        @Override
                        public void success() {
                            trigger.next();
                        }

                        @Override
                        public void fail(ErrorCode errorCode) {
                            trigger.fail(errorCode);
                        }
                    });
                })
                .propagateExceptionTo(completion)
                .done(completion::success)
                .error(completion::fail)
                .start();
    }

    public static class RewriteVmHostFilesContext {
        public String hostUuid;
        public List<KVMAgentCommands.VmHostFileTO> hostFiles;
        public boolean cleanupNewFilesOnFailure;
    }

    public void rewriteVmHostFiles(RewriteVmHostFilesContext context, Completion completion) {
        KvmCommandSender sender = new KvmCommandSender(context.hostUuid);
        KVMAgentCommands.WriteVmHostFileContentCmd cmd = new KVMAgentCommands.WriteVmHostFileContentCmd();
        cmd.setHostFiles(context.hostFiles);
        cmd.setCleanupNewFilesOnFailure(context.cleanupNewFilesOnFailure);

        boolean plainNvRam = context.hostFiles.stream().anyMatch(file ->
                NvRam.toString().equals(file.getType()) && file.getVmUuid() != null
                        && VmHostFileOperation.Write.toString().equals(file.getOperation()));
        sender.send(cmd, WRITE_VM_HOST_FILE_PATH, wrapper -> {
            KVMAgentCommands.WriteVmHostFileContentResponse writeRsp = wrapper.getResponse(KVMAgentCommands.WriteVmHostFileContentResponse.class);
            if (writeRsp == null || !writeRsp.isSuccess()
                    || (plainNvRam && (!wrapper.hasExplicitSuccess() || StringUtils.isNotEmpty(writeRsp.getError())))) {
                return operr(ORG_ZSTACK_KVM_10165, "failed to write file content response: %s",
                        writeRsp == null ? "empty response" : StringUtils.defaultIfBlank(writeRsp.getError(), "invalid response"));
            }
            return null;
        }, new ReturnValueCompletion<KvmResponseWrapper>(completion) {
            @Override
            public void success(KvmResponseWrapper wrapper) {
                completion.success();
            }

            @Override
            public void fail(ErrorCode errorCode) {
                completion.fail(errorCode);
            }
        });
    }

    @Override
    public void startVmOnKvmSuccess(KVMHostInventory host, VmInstanceSpec spec) {
        if (!Boolean.TRUE.equals(spec.getExtensionData(RESTORED_PLAIN_NVRAM, Boolean.class))) {
            return;
        }
        // A failed start still needs the managed source. Retire it only after the guest starts.
        String vmUuid = spec.getVmInventory().getUuid();
        List<String> hosts = Q.New(VmHostFileVO.class).select(VmHostFileVO_.hostUuid)
                .eq(VmHostFileVO_.vmInstanceUuid, vmUuid).eq(VmHostFileVO_.type, NvRam).listValues();
        KVMVmFirmwareFlashCleanup.recordFirmwareHosts(vmUuid, hosts.toArray(new String[0]));
        SQL.New(VmHostFileVO.class).eq(VmHostFileVO_.vmInstanceUuid, vmUuid)
                .eq(VmHostFileVO_.type, NvRam).hardDelete();
    }

    @Override
    public void startVmOnKvmFailed(KVMHostInventory host, VmInstanceSpec spec, ErrorCode err) {
        // do-nothing
    }

    public static boolean isX86Uefi(String architecture, String bootMode) {
        return ImageArchitecture.x86_64.toString().equals(architecture) && ImageBootMode.UEFI.toString().equals(bootMode);
    }

    private static boolean hasRegisteredNvRam(String vmUuid) {
        return Q.New(VmHostFileVO.class).eq(VmHostFileVO_.vmInstanceUuid, vmUuid)
                .eq(VmHostFileVO_.type, NvRam).isExists();
    }

    private static boolean usesUefiFirmware(String bootMode) {
        return VmTpmManager.isUefiBootMode(bootMode) || ImageBootMode.UEFI_WITH_CSM.toString().equals(bootMode);
    }

    @Override
    public void preBeforeInstantiateVmResource(VmInstanceSpec spec) throws VmInstantiateResourceException {
        // do-nothing
    }

    @Override
    public void preInstantiateVmResource(VmInstanceSpec spec, Completion completion) {
        if (spec.getDestHost() == null || !KVM_HYPERVISOR_TYPE.equals(spec.getDestHost().getHypervisorType())) {
            completion.success();
            return;
        }

        VmInstanceInventory vm = spec.getVmInventory();
        String vmUuid = vm.getUuid();
        NvRamSpec nvRamSpec = spec.getDevicesSpec() == null ? null : spec.getDevicesSpec().getNvRam();
        boolean managed = nvRamSpec != null && nvRamSpec.isNeedRegister();
        String bootMode = spec.getCurrentVmOperation() == VmInstanceConstant.VmOperation.NewCreate ? null :
                VmSystemTags.BOOT_MODE.getTokenByResourceUuid(vmUuid, VmSystemTags.BOOT_MODE_TOKEN);
        if (!managed && ImageBootMode.UEFI_WITH_CSM.toString().equals(bootMode)) {
            prepareCsmNvRamOnStart(spec, completion);
            return;
        }

        PrepareHostFileContext context = new PrepareHostFileContext();
        context.hostUuid = spec.getDestHost().getUuid();
        context.vmUuid = vmUuid;
        context.type = NvRam;
        context.backupUuid = managed ? nvRamSpec.getBackupFileUuid() : null;
        context.syncReason = "pre-instantiate VM resource";

        boolean x86Uefi = isX86Uefi(vm.getArchitecture(), bootMode);
        boolean registered = x86Uefi && hasRegisteredNvRam(vmUuid);
        boolean fromPlain = x86Uefi && !registered && StringUtils.isBlank(context.backupUuid);
        String source = null;
        if (fromPlain && spec.getCurrentVmOperation() == VmInstanceConstant.VmOperation.Start
                && !(spec.getMessage() instanceof HaStartVmInstanceMsg)
                && !(spec.getMessage() instanceof RestoreVmInstanceMsg)) {
            source = getNvRamSourceHost(vm.getRootVolumeUuid(), vm.getLastHostUuid());
            if (source == null && KVMSystemTags.VM_EDK.hasTag(vmUuid)) {
                completion.fail(operr(ORG_ZSTACK_KVM_10165, "cannot locate the NVRAM source for VM[uuid:%s]", vmUuid));
                return;
            }
        }

        if (!managed && !registered) {
            if (source == null) {
                completion.success();
                return;
            }
            preparePlainNvRam(vmUuid, source, context.hostUuid, true, completion);
            return;
        }
        if (!managed) {
            context.nvRamOperation = VmHostFileOperation.RestorePlainNvRam;
            spec.putExtensionData(RESTORED_PLAIN_NVRAM, true);
        }
        if (fromPlain) {
            context.nvRamOperation = VmHostFileOperation.UpgradeNvRam;
        }
        if (source == null) {
            prepareHostFileOnHost(context, completion);
            return;
        }
        preparePlainNvRam(vmUuid, source, context.hostUuid, true, new Completion(completion) {
            @Override
            public void success() {
                prepareHostFileOnHost(context, completion);
            }

            @Override
            public void fail(ErrorCode errorCode) {
                completion.fail(errorCode);
            }
        });
    }

    private void prepareCsmNvRamOnStart(VmInstanceSpec spec, Completion completion) {
        VmInstanceInventory vm = spec.getVmInventory();
        String vmUuid = vm.getUuid();
        // Snapshot group recovery also uses Start, without a start message.
        boolean ordinaryStart = spec.getCurrentVmOperation() == VmInstanceConstant.VmOperation.Start
                && (spec.getMessage() instanceof APIStartVmInstanceMsg || spec.getMessage() instanceof StartVmInstanceMsg);
        if (!ordinaryStart || !ImageArchitecture.x86_64.toString().equals(vm.getArchitecture())
                || hasRegisteredNvRam(vmUuid)) {
            completion.success();
            return;
        }

        String source = getNvRamSourceHost(vm.getRootVolumeUuid(), vm.getLastHostUuid());
        String target = spec.getDestHost().getUuid();
        // A missing EDK tag permits local initialization but cannot rule out a remote store.
        if ((source == null || source.equals(target)) && !KVMSystemTags.VM_EDK.hasTag(vmUuid)) {
            completion.success();
            return;
        }
        if (source == null) {
            completion.fail(operr(ORG_ZSTACK_KVM_10165, "cannot locate the NVRAM source for VM[uuid:%s]", vmUuid));
            return;
        }
        preparePlainNvRam(vmUuid, source, target, false, completion);
    }

    public static class PrepareHostFileContext {
        public String hostUuid;
        public String vmUuid;
        public VmHostFileType type;
        public String backupUuid;
        public String syncReason;
        private VmHostFileOperation nvRamOperation;

        public String path;
        // whether the NvRam is on the same host as before
        private boolean sameHost = false;
        private boolean syncFromOriginHostSuccess = false;
        private ErrorCode syncFromOriginHostError;
        private boolean writeSuccess = false;
        private VmHostFileVO vmHostFile;
        private VmHostBackupFileVO vmBackupFileVO;

        // property: VmHostBackupFileVO (when "backupUuid" is set)
        //             > VmHostFileVO (read success)
        //             > VmHostFileVO (read fail, but has content)
        //             > VmHostBackupFileVO (vmInstanceUuid matched)  <-  read this only if VmHostFileVO is not exist
    }

    private static boolean isFileLevelReadError(ErrorCode error) {
        if (error == null) {
            return false;
        }
        if (error.getFromOpaque("path") != null) {
            return true;
        }
        if (error instanceof ErrorCodeList && ((ErrorCodeList) error).getCauses() != null) {
            for (ErrorCode cause : ((ErrorCodeList) error).getCauses()) {
                if (isFileLevelReadError(cause)) {
                    return true;
                }
            }
        }
        return isFileLevelReadError(error.getCause());
    }

    @SuppressWarnings("rawtypes")
    public void prepareHostFileOnHost(PrepareHostFileContext context, Completion completion) {
        SimpleFlowChain chain = new SimpleFlowChain();
        chain.setName("prepare-vm-host-file");
        chain.then(new NoRollbackFlow() {
            String __name__ = "read-vm-host-file-from-origin-host";

            @Override
            public boolean skip(Map data) {
                return StringUtils.isNotBlank(context.backupUuid) || context.nvRamOperation == VmHostFileOperation.UpgradeNvRam;
            }

            @Override
            public void run(FlowTrigger trigger, Map data) {
                VmHostFileVO vmHostFile = context.vmHostFile = Q.New(VmHostFileVO.class)
                        .eq(VmHostFileVO_.type, context.type)
                        .eq(VmHostFileVO_.vmInstanceUuid, context.vmUuid)
                        .orderByDesc(VmHostFileVO_.lastOpDate)
                        .limit(1)
                        .find();
                if (vmHostFile == null) {
                    logger.debug(String.format("skip to read/write %s host file for VM[vmUuid=%s]: file is not registered in MN",
                            context.type, context.vmUuid));
                    trigger.next();
                    return;
                }

                context.sameHost = vmHostFile.getHostUuid().equals(context.hostUuid);
                SyncVmHostFilesFromHostMsg syncMsg = new SyncVmHostFilesFromHostMsg();
                syncMsg.setHostUuid(vmHostFile.getHostUuid());
                syncMsg.setVmUuid(context.vmUuid);
                syncMsg.setSyncReason(PrepareRead.reason(context.syncReason));

                if (vmHostFile.getType() == NvRam) {
                    context.path = vmHostFile.getPath();
                    syncMsg.setNvRamPath(context.path);
                } else if (vmHostFile.getType() == VmHostFileType.TpmState) {
                    context.path = vmHostFile.getPath();
                    syncMsg.setTpmStateFolder(context.path);
                } else {
                    throw new CloudRuntimeException("unsupported vm host file type: " + vmHostFile.getType());
                }

                bus.makeLocalServiceId(syncMsg, VmInstanceConstant.SECURE_BOOT_SERVICE_ID);
                bus.send(syncMsg, new CloudBusCallBack(trigger) {
                    @Override
                    public void run(MessageReply reply) {
                        if (reply.isSuccess()) {
                            context.syncFromOriginHostSuccess = true;
                            trigger.next();
                            return;
                        }

                        logger.warn(String.format("failed to read vm host file for VM[vmUuid=%s] but still continue: %s",
                                context.vmUuid, reply.getError().getReadableDetails()));
                        context.syncFromOriginHostError = reply.getError();
                        trigger.next();
                    }
                });
            }
        }).then(new NoRollbackFlow() {
            String __name__ = "check-content-for-vm-host-file-if-sync-failed";

            @Override
            public boolean skip(Map data) {
                return context.syncFromOriginHostSuccess || context.vmHostFile == null;
            }

            @Override
            public void run(FlowTrigger trigger, Map data) {
                boolean hasContent = Q.New(VmHostFileContentVO.class)
                        .eq(VmHostFileContentVO_.uuid, context.vmHostFile.getUuid())
                        .isExists();
                Long latestChangeDate = Q.New(VmHostFileVO.class)
                        .select(VmHostFileVO_.changeDate)
                        .eq(VmHostFileVO_.uuid, context.vmHostFile.getUuid())
                        .findValue();
                if ((hasContent || latestChangeDate != null)
                        && (context.sameHost || isFileLevelReadError(context.syncFromOriginHostError))) {
                    trigger.fail(operr(ORG_ZSTACK_KVM_10166,
                            "%s file[path:%s] of VM[uuid:%s] cannot be read on host[uuid:%s], it may be missing or corrupted; "
                                    + "restore the original file before starting the VM",
                            context.type, context.path, context.vmUuid, context.vmHostFile.getHostUuid())
                            .causedBy(context.syncFromOriginHostError));
                    return;
                }

                if (latestChangeDate != null && !context.sameHost) {
                    trigger.fail(operr(
                            "vm host file content on management node may be stale: change is pending on host "
                                    + "but sync from origin host failed, cannot use cached content[vmUuid=%s, type=%s]",
                            context.vmUuid, context.type));
                    return;
                }

                if (!hasContent) {
                    logger.debug(String.format(
                            "VmHostFileVO[vmUuid=%s, hostUuid=%s, type=%s] has no content",
                            context.vmUuid, context.hostUuid, context.type));
                    context.vmHostFile = null;
                }
                trigger.next();
            }
        }).then(new NoRollbackFlow() {
            String __name__ = "read-vm-host-file-from-backup";

            @Override
            public boolean skip(Map data) {
                // A path switch must use the last active file, never an older clone backup.
                return context.vmHostFile != null || context.nvRamOperation == VmHostFileOperation.UpgradeNvRam
                        || context.nvRamOperation == VmHostFileOperation.RestorePlainNvRam;
            }

            @Override
            public void run(FlowTrigger trigger, Map data) {
                if (context.backupUuid == null) {
                    context.vmBackupFileVO = Q.New(VmHostBackupFileVO.class)
                            .eq(VmHostBackupFileVO_.type, context.type)
                            .eq(VmHostBackupFileVO_.resourceUuid, context.vmUuid)
                            .orderByDesc(VmHostBackupFileVO_.lastOpDate)
                            .limit(1)
                            .find();
                } else {
                    context.vmBackupFileVO = Q.New(VmHostBackupFileVO.class)
                            .eq(VmHostBackupFileVO_.uuid, context.backupUuid)
                            .find();
                    if (context.vmBackupFileVO == null) {
                        trigger.fail(operr(ORG_ZSTACK_KVM_10165, "cannot find matched vm-host backup file[backupUuid:%s]",
                                context.backupUuid));
                        return;
                    }
                }
                if (context.vmBackupFileVO != null) {
                    logger.debug(String.format("use %s[type=%s] VM-host backup file for VM[uuid=%s]",
                            context.vmBackupFileVO.getUuid(), context.type, context.vmUuid));
                    context.path = buildPathForVmHostFileType(context.type, context.vmUuid);
                }
                trigger.next();
            }
        }).then(new NoRollbackFlow() {
            String __name__ = "write-vm-host-file-to-dest-host";

            @Override
            public boolean skip(Map data) {
                return (context.vmHostFile == null && context.vmBackupFileVO == null)
                        || (context.sameHost && context.vmHostFile != null);
            }

            @Override
            public void run(FlowTrigger trigger, Map data) {
                String contentUuid = context.vmHostFile == null ?
                        context.vmBackupFileVO.getUuid() : context.vmHostFile.getUuid();
                VmHostFileContentVO content = Q.New(VmHostFileContentVO.class)
                        .eq(VmHostFileContentVO_.uuid, contentUuid)
                        .find();
                if (content == null) {
                    if (context.vmBackupFileVO != null && StringUtils.isNotBlank(context.backupUuid)
                            && context.type == VmHostFileType.TpmState) {
                        trigger.fail(operr(ORG_ZSTACK_KVM_10165,
                                "TPM state of vm-host backup file[uuid:%s] is not saved, cannot keep the TPM of VM[uuid:%s]",
                                context.vmBackupFileVO.getUuid(), context.vmUuid));
                        return;
                    }
                    logger.debug(String.format("skip to write vm host file for VM[vmUuid=%s]: file content is not saved in MN",
                            context.vmUuid));
                    trigger.next();
                    return;
                }

                VmHostFileTO to = new VmHostFileTO();
                to.setPath(context.path);
                to.setType(context.type.toString());
                to.setFileFormat(content.getFormat().toString());
                to.setOperation(VmHostFileOperation.Write.toString());

                String contentBase64 = Base64.getEncoder().encodeToString(content.getContent());
                to.setContentBase64(contentBase64);

                RewriteVmHostFilesContext rewriteContext = new RewriteVmHostFilesContext();
                rewriteContext.hostUuid = context.hostUuid;
                rewriteContext.hostFiles = Collections.singletonList(to);

                rewriteVmHostFiles(rewriteContext, new Completion(trigger) {
                    @Override
                    public void success() {
                        context.writeSuccess = true;
                        trigger.next();
                    }

                    @Override
                    public void fail(ErrorCode errorCode) {
                        trigger.fail(errorCode);
                    }
                });
            }
        }).then(new NoRollbackFlow() {
            String __name__ = "re-read-vm-host-file-from-dest-host";

            @Override
            public boolean skip(Map data) {
                return !context.writeSuccess;
            }

            @Override
            public void run(FlowTrigger trigger, Map data) {
                SyncVmHostFilesFromHostMsg syncMsg = new SyncVmHostFilesFromHostMsg();
                syncMsg.setHostUuid(context.hostUuid);
                syncMsg.setVmUuid(context.vmUuid);
                syncMsg.setSyncReason(PrepareReRead.reason(context.syncReason));

                if (context.type == NvRam) {
                    syncMsg.setNvRamPath(context.path);
                } else if (context.type == VmHostFileType.TpmState) {
                    syncMsg.setTpmStateFolder(context.path);
                }

                bus.makeLocalServiceId(syncMsg, VmInstanceConstant.SECURE_BOOT_SERVICE_ID);
                bus.send(syncMsg, new CloudBusCallBack(trigger) {
                    @Override
                    public void run(MessageReply reply) {
                        if (reply.isSuccess()) {
                            trigger.next();
                        } else {
                            trigger.fail(reply.getError());
                        }
                    }
                });
            }
        });
        if (context.nvRamOperation != null) {
            chain.then("prepare-modern-ovmf-nvram", trigger -> {
                if (context.nvRamOperation == VmHostFileOperation.RestorePlainNvRam
                        && (context.vmHostFile == null || !context.sameHost && !context.writeSuccess)) {
                    trigger.fail(operr(ORG_ZSTACK_KVM_10165, "cannot restore missing NVRAM for VM[uuid:%s]", context.vmUuid));
                    return;
                }
                VmHostFileTO file = new VmHostFileTO();
                file.setType(NvRam.toString());
                file.setPath(buildNvramFilePath(context.vmUuid));
                file.setOperation(context.nvRamOperation.toString());
                file.setSecureBoot(context.nvRamOperation != VmHostFileOperation.RestorePlainNvRam &&
                        Boolean.TRUE.equals(resourceConfigFacade.getResourceConfigValue(
                                VmGlobalConfig.ENABLE_UEFI_SECURE_BOOT, context.vmUuid, Boolean.class)));
                RewriteVmHostFilesContext write = new RewriteVmHostFilesContext();
                write.hostUuid = context.hostUuid;
                write.hostFiles = list(file);
                rewriteVmHostFiles(write, new Completion(trigger) {
                    @Override
                    public void success() {
                        trigger.next();
                    }

                    @Override
                    public void fail(ErrorCode errorCode) {
                        trigger.fail(errorCode);
                    }
                });
            });
        }
        chain.done(new FlowDoneHandler(completion) {
            @Override
            public void handle(Map data) {
                completion.success();
            }
        }).error(new FlowErrorHandler(completion) {
            @Override
            public void handle(ErrorCode errCode, Map data) {
                completion.fail(errCode);
            }
        }).start();
    }

    @Override
    public void preReleaseVmResource(VmInstanceSpec spec, Completion completion) {
        completion.success();
    }

    static class NvRamVolumeContext {
        String vmUuid;
        DiskAO nvRamSpec;
        VmInstanceSpec spec;

        VolumeInventory inventory;
    }

    @Override
    public void releaseVmResource(VmInstanceSpec spec, Completion completion) {
        if (spec.getDestHost() == null) {
            completion.success();
            return;
        }

        String hostUuid = spec.getDestHost().getUuid();
        String vmUuid = spec.getVmInventory().getUuid();
        List<VmHostFileVO> vmHostFiles = Q.New(VmHostFileVO.class)
                .eq(VmHostFileVO_.vmInstanceUuid, vmUuid)
                .eq(VmHostFileVO_.hostUuid, hostUuid)
                .list();
        if (vmHostFiles.isEmpty()) {
            completion.success();
            return;
        }

        logger.info(String.format("try to sync VM host file[vmUuid=%s] from host[uuid=%s]", vmUuid, hostUuid));
        SyncVmHostFilesFromHostMsg syncMsg = new SyncVmHostFilesFromHostMsg();
        syncMsg.setHostUuid(hostUuid);
        syncMsg.setVmUuid(vmUuid);
        syncMsg.setSyncReason(ResourceRelease.reason());
        if (spec.getCurrentVmOperation() == VmInstanceConstant.VmOperation.Stop
                || spec.getCurrentVmOperation() == VmInstanceConstant.VmOperation.Reboot) {
            KvmSecureBootManager.markVmHostFilesChanged(vmUuid, hostUuid, transformToSet(vmHostFiles, VmHostFileVO::getType));
            syncMsg.setRequireAllFiles(true);
        }

        for (VmHostFileVO file : vmHostFiles) {
            if (file.getType() == NvRam) {
                syncMsg.setNvRamPath(file.getPath());
            } else if (file.getType() == VmHostFileType.TpmState) {
                syncMsg.setTpmStateFolder(file.getPath());
            } else {
                logger.warn(String.format("unsupported vm host file type: %s, skip syncing for VM[uuid:%s] from host[uuid:%s]",
                        file.getType(), vmUuid, hostUuid));
            }
        }

        bus.makeLocalServiceId(syncMsg, VmInstanceConstant.SECURE_BOOT_SERVICE_ID);
        bus.send(syncMsg, new CloudBusCallBack(completion) {
            @Override
            public void run(MessageReply reply) {
                if (!reply.isSuccess()) {
                    logger.warn(String.format("failed to sync VM host file[vmUuid=%s] from host[uuid=%s] but still continue: %s",
                            vmUuid, hostUuid, reply.getError().getReadableDetails()));
                }
                completion.success();
            }
        });
    }

    @Override
    public void beforeMigrateVm(VmInstanceInventory inv, String destHostUuid) {
    }

    @Override
    public void beforeHaStartVmInstance(String vmUuid, String judgerClassName, List<String> softAvoidHostUuids, Completion completion) {
        Tuple hostUuidTuple = Q.New(VmInstanceVO.class)
                .select(VmInstanceVO_.hostUuid, VmInstanceVO_.lastHostUuid)
                .eq(VmInstanceVO_.uuid, vmUuid)
                .findTuple();
        if (hostUuidTuple == null) {
            completion.success();
            return;
        }

        String hostUuid = hostUuidTuple.get(0, String.class);
        final String finalHostUuid = (hostUuid == null) ? hostUuidTuple.get(1, String.class) : hostUuid;
        if (finalHostUuid == null) {
            logger.debug("skip HA file sync: VM has no host/lastHost record");
            completion.success();
            return;
        }

        List<VmHostFileVO> vmHostFiles = Q.New(VmHostFileVO.class)
                .eq(VmHostFileVO_.vmInstanceUuid, vmUuid)
                .eq(VmHostFileVO_.hostUuid, finalHostUuid)
                .list();
        if (vmHostFiles.isEmpty()) {
            completion.success();
            return;
        }

        logger.info(String.format("try to sync VM host file[vmUuid=%s] from last host[uuid=%s] before HA start",
                vmUuid, finalHostUuid));
        SyncVmHostFilesFromHostMsg syncMsg = new SyncVmHostFilesFromHostMsg();
        syncMsg.setHostUuid(finalHostUuid);
        syncMsg.setVmUuid(vmUuid);
        syncMsg.setSyncReason(BeforeHaStart.reason());

        for (VmHostFileVO file : vmHostFiles) {
            if (file.getType() == NvRam) {
                syncMsg.setNvRamPath(file.getPath());
            } else if (file.getType() == VmHostFileType.TpmState) {
                syncMsg.setTpmStateFolder(file.getPath());
            } else {
                logger.warn(String.format(
                        "unsupported vm host file type: %s, skip syncing for VM[uuid:%s] from host[uuid:%s]",
                        file.getType(), vmUuid, finalHostUuid));
            }
        }

        bus.makeLocalServiceId(syncMsg, VmInstanceConstant.SECURE_BOOT_SERVICE_ID);
        bus.send(syncMsg, new CloudBusCallBack(completion) {
            @Override
            public void run(MessageReply reply) {
                if (!reply.isSuccess()) {
                    logger.warn(String.format("failed to sync VM host file[vmUuid=%s] from last host[uuid=%s] before HA start, but tolerated: %s",
                            vmUuid, finalHostUuid, reply.getError().getReadableDetails()));
                }
                completion.success();
            }
        });
    }

    public void copyStoppedVmHostFiles(String vmUuid, String srcHostUuid, String destHostUuid,
                                       Runnable checkTpmKey, Completion completion) {
        Set<VmHostFileType> types = vmTpmManager.vmHostFileTypeToSaveForVm(vmUuid);
        VmInstanceVO vm = databaseFacade.findByUuid(vmUuid, VmInstanceVO.class);
        if (vm != null && vm.getState() == VmInstanceState.Created) {
            completion.success();
            return;
        }
        String bootMode = VmSystemTags.BOOT_MODE.getTokenByResourceUuid(vmUuid, VmSystemTags.BOOT_MODE_TOKEN);
        boolean x86UefiFirmware = vm != null && ImageArchitecture.x86_64.toString().equals(vm.getArchitecture())
                && usesUefiFirmware(bootMode);
        if (types.isEmpty() && !x86UefiFirmware) {
            completion.success();
            return;
        }
        if (srcHostUuid == null) {
            completion.fail(operr(ORG_ZSTACK_KVM_10165, "cannot locate the source host of required files for VM[uuid:%s]", vmUuid));
            return;
        }
        boolean hasTpm = types.contains(VmHostFileType.TpmState);
        List<String> recordedTypes = hasTpm ? recordedMigrationFileTypes(vmUuid) : Collections.emptyList();
        boolean existingTpm = recordedTypes.contains(VmHostFileType.TpmState.name());
        // Security settings can change while stopped. Copy the last active file and switch paths on start.
        boolean plainFile = vm != null && isX86Uefi(vm.getArchitecture(), bootMode)
                && !existingTpm && !hasRegisteredNvRam(vmUuid);
        if (!hasTpm && (plainFile || (types.isEmpty() && ImageBootMode.UEFI_WITH_CSM.toString().equals(bootMode)))) {
            preparePlainNvRam(vmUuid, srcHostUuid, destHostUuid, plainFile, completion);
            return;
        }
        if (!hasTpm || existingTpm) {
            copyStoppedVmHostFiles(vmUuid, srcHostUuid, destHostUuid,
                    types.isEmpty() ? Collections.singleton(NvRam) : types, checkTpmKey, completion);
            return;
        }

        // A TPM attached while stopped has no state directory until its first start.
        String tpmPath = buildTpmStateFilePath(vmUuid);
        List<CheckFileOnHostMsg> checks = new ArrayList<>();
        for (String hostUuid : list(srcHostUuid, destHostUuid)) {
            CheckFileOnHostMsg check = new CheckFileOnHostMsg();
            check.setHostUuid(hostUuid);
            check.setPaths(list(tpmPath));
            bus.makeTargetServiceIdByResourceUuid(check, HostConstant.SERVICE_ID, hostUuid);
            checks.add(check);
        }
        bus.send(checks, new CloudBusListCallBack(completion) {
            @Override
            public void run(List<MessageReply> replies) {
                boolean tpmStateExists = false;
                for (MessageReply reply : replies) {
                    if (!reply.isSuccess()) {
                        completion.fail(reply.getError());
                        return;
                    }
                    tpmStateExists |= ((CheckFileOnHostReply) reply).getExistPaths().containsKey(tpmPath);
                }
                if (!tpmStateExists) {
                    types.remove(VmHostFileType.TpmState);
                    if (plainFile) {
                        preparePlainNvRam(vmUuid, srcHostUuid, destHostUuid, true, completion);
                        return;
                    }
                }
                copyStoppedVmHostFiles(vmUuid, srcHostUuid, destHostUuid, types, checkTpmKey, completion);
            }
        });
    }

    private void copyStoppedVmHostFiles(String vmUuid, String srcHostUuid, String destHostUuid,
                                        Set<VmHostFileType> types, Runnable checkTpmKey, Completion completion) {
        if (types.isEmpty()) {
            completion.success();
            return;
        }
        if (types.contains(VmHostFileType.TpmState)) {
            try {
                checkTpmKey.run();
            } catch (OperationFailureException e) {
                completion.fail(e.getErrorCode());
                return;
            }
        }
        syncMigrationFiles(vmUuid, srcHostUuid, types, PreMigration.reason(), new Completion(completion) {
            @Override
            public void success() {
                List<VmHostFileTO> files = new ArrayList<>();
                for (VmHostFileType type : types) {
                    String path = buildPathForVmHostFileType(type, vmUuid);
                    String fileUuid = Q.New(VmHostFileVO.class).eq(VmHostFileVO_.vmInstanceUuid, vmUuid)
                            .eq(VmHostFileVO_.hostUuid, srcHostUuid).eq(VmHostFileVO_.path, path)
                            .select(VmHostFileVO_.uuid).findValue();
                    VmHostFileContentVO content = fileUuid == null ? null :
                            Q.New(VmHostFileContentVO.class).eq(VmHostFileContentVO_.uuid, fileUuid).find();
                    if (content == null) {
                        completion.fail(operr(ORG_ZSTACK_KVM_10165, "required %s was not saved for VM[uuid:%s]", type, vmUuid));
                        return;
                    }
                    VmHostFileTO file = new VmHostFileTO();
                    file.setType(type.toString());
                    file.setPath(path);
                    file.setFileFormat(content.getFormat().toString());
                    file.setContentBase64(Base64.getEncoder().encodeToString(content.getContent()));
                    file.setOperation(VmHostFileOperation.Write.toString());
                    files.add(file);
                }
                writeMigrationFiles(vmUuid, destHostUuid, types, files, completion);
            }

            @Override
            public void fail(ErrorCode errorCode) {
                completion.fail(errorCode);
            }
        });
    }

    private void writeMigrationFiles(String vmUuid, String destHostUuid, Set<VmHostFileType> managedTypes,
                                     List<VmHostFileTO> files, Completion completion) {
        RewriteVmHostFilesContext context = new RewriteVmHostFilesContext();
        context.hostUuid = destHostUuid;
        context.hostFiles = files;
        context.cleanupNewFilesOnFailure = true;
        rewriteVmHostFiles(context, new Completion(completion) {
            @Override
            public void success() {
                syncMigrationFiles(vmUuid, destHostUuid, managedTypes, PostMigration.reason(), completion);
            }

            @Override
            public void fail(ErrorCode errorCode) {
                completion.fail(errorCode);
            }
        });
    }

    @SuppressWarnings("unchecked")
    private List<String> recordedMigrationFileTypes(String vmUuid) {
        return databaseFacade.getEntityManager().createNativeQuery(
                        "select type from VmHostFileVO where vmInstanceUuid = :vm " +
                        "union select type from VmHostBackupFileVO where resourceUuid = :vm")
                .setParameter("vm", vmUuid).getResultList();
    }

    public String getNvRamSourceHost(String rootVolumeUuid, String lastHostUuid) {
        if (rootVolumeUuid == null) {
            return lastHostUuid;
        }
        // A local root-volume move changes the volume placement but preserves the last stopped host.
        List<?> hosts = databaseFacade.getEntityManager().createNativeQuery(
                        "select ref.hostUuid from LocalStorageResourceRefVO ref join VolumeVO vol " +
                        "on ref.resourceUuid = vol.uuid and ref.primaryStorageUuid = vol.primaryStorageUuid " +
                        "where vol.uuid = :root")
                .setParameter("root", rootVolumeUuid).getResultList();
        return hosts.isEmpty() ? lastHostUuid : (String) hosts.get(0);
    }

    public void cleanUnregisteredNvRam(String vmUuid, String hostUuid, Completion completion) {
        CleanVmFirmwareFlashCmd cmd = new CleanVmFirmwareFlashCmd();
        cmd.vmUuid = vmUuid;
        cmd.cleanupInactiveDomain = true;
        cmd.cleanupUnregisteredNvRam = !hasRegisteredNvRam(vmUuid);
        new KvmCommandSender(hostUuid).send(cmd, CLEAN_FIRMWARE_FLASH, wrapper -> {
            CleanVmFirmwareFlashRsp rsp = wrapper.getResponse(CleanVmFirmwareFlashRsp.class);
            return wrapper.hasExplicitSuccess() && rsp.cleanupCompleted ? null :
                    operr(ORG_ZSTACK_KVM_10165, "cannot clean NVRAM for VM[uuid:%s] on host[uuid:%s]: %s",
                            vmUuid, hostUuid, rsp == null ? "empty response" : rsp.getError());
        }, new ReturnValueCompletion<KvmResponseWrapper>(completion) {
            @Override
            public void success(KvmResponseWrapper wrapper) {
                completion.success();
            }

            @Override
            public void fail(ErrorCode errorCode) {
                completion.fail(errorCode);
            }
        });
    }

    private void preparePlainNvRam(String vmUuid, String srcHostUuid, String destHostUuid,
                                   boolean allowFirstBoot, Completion completion) {
        boolean checkOnly = srcHostUuid.equals(destHostUuid);
        VmHostFileTO file = new VmHostFileTO();
        if (checkOnly) {
            file.setOperation(VmHostFileOperation.Check.toString());
        }
        file.setVmUuid(vmUuid);
        file.setType(NvRam.toString());
        ReadVmHostFileContentCmd cmd = new ReadVmHostFileContentCmd();
        cmd.setHostFiles(list(file));
        new KvmCommandSender(srcHostUuid).send(cmd, READ_VM_HOST_FILE_PATH, wrapper -> {
            ReadVmHostFileContentResponse rsp = wrapper.getResponse(ReadVmHostFileContentResponse.class);
            if (rsp == null || !wrapper.hasExplicitSuccess() || StringUtils.isNotEmpty(rsp.getError())) {
                return operr(ORG_ZSTACK_KVM_10165, "cannot read NVRAM for VM[uuid:%s] on host[uuid:%s]: %s",
                        vmUuid, srcHostUuid, rsp == null ? "empty response" : rsp.getError());
            }
            VmHostFileTO result = rsp.getHostFiles() != null && rsp.getHostFiles().size() == 1 ? rsp.getHostFiles().get(0) : null;
            if (result == null || !vmUuid.equals(result.getVmUuid()) || StringUtils.isNotEmpty(result.getPath())
                    || !file.getType().equals(result.getType())) {
                return operr(ORG_ZSTACK_KVM_10165, "invalid NVRAM response for VM[uuid:%s] on host[uuid:%s]", vmUuid, srcHostUuid);
            }
            // Only a failed source check permits first boot. Corrupt volumes and transfer errors have no Check marker.
            if (VmHostFileOperation.Check.toString().equals(result.getOperation())
                    && StringUtils.isEmpty(result.getContentBase64()) && StringUtils.isEmpty(result.getFileFormat())
                    && StringUtils.isEmpty(result.getSha256())) {
                if (result.getError() == null && checkOnly) {
                    return null;
                }
                if (StringUtils.isNotBlank(result.getError()) && allowFirstBoot && !KVMSystemTags.VM_EDK.hasTag(vmUuid)) {
                    return null;
                }
            } else if (!checkOnly && result.getError() == null && StringUtils.isEmpty(result.getOperation())
                    && StringUtils.isNotBlank(result.getContentBase64()) && StringUtils.isNotBlank(result.getFileFormat())) {
                return null;
            }
            return operr(ORG_ZSTACK_KVM_10165, "cannot read NVRAM for VM[uuid:%s] on host[uuid:%s]: %s",
                    vmUuid, srcHostUuid, StringUtils.defaultIfBlank(result.getError(), "invalid file response"));
        }, new ReturnValueCompletion<KvmResponseWrapper>(completion) {
            @Override
            public void success(KvmResponseWrapper wrapper) {
                VmHostFileTO result = wrapper.getResponse(ReadVmHostFileContentResponse.class).getHostFiles().get(0);
                if (result.getError() != null) {
                    cleanUnregisteredNvRam(vmUuid, destHostUuid, completion);
                    return;
                }
                if (checkOnly) {
                    completion.success();
                    return;
                }
                result.setOperation(VmHostFileOperation.Write.toString());
                KVMVmFirmwareFlashCleanup.recordFirmwareHosts(vmUuid, srcHostUuid, destHostUuid);
                writeMigrationFiles(vmUuid, destHostUuid, Collections.emptySet(), list(result), completion);
            }

            @Override
            public void fail(ErrorCode errorCode) {
                completion.fail(errorCode);
            }
        });
    }

    public void syncMigratedHostFiles(String vmUuid, String dstHostUuid, Completion completion) {
        Set<VmHostFileType> types = vmTpmManager.vmHostFileTypeToSaveForVm(vmUuid);
        syncMigrationFiles(vmUuid, dstHostUuid, types, PostMigration.reason(), new Completion(completion) {
            @Override
            public void success() {
                completion.success();
            }

            @Override
            public void fail(ErrorCode errorCode) {
                // The VM is already running here. The tracker must retry on this host.
                Timestamp now = Timestamp.from(Instant.now());
                for (VmHostFileType type : types) {
                    VmHostFileVO file = Q.New(VmHostFileVO.class).eq(VmHostFileVO_.vmInstanceUuid, vmUuid)
                            .eq(VmHostFileVO_.hostUuid, dstHostUuid).eq(VmHostFileVO_.type, type).find();
                    if (file == null) {
                        file = new VmHostFileVO();
                        file.setUuid(Platform.getUuid());
                        file.setVmInstanceUuid(vmUuid);
                        file.setHostUuid(dstHostUuid);
                        file.setType(type);
                        file.setPath(buildPathForVmHostFileType(type, vmUuid));
                        file.setCreateDate(now);
                        file.setResourceName(type + " file for " + vmUuid);
                        file.setChangeDate(now.getTime());
                        file.setLastOpDate(now);
                        databaseFacade.persist(file);
                    } else {
                        SQL.New(VmHostFileVO.class).eq(VmHostFileVO_.uuid, file.getUuid())
                                .set(VmHostFileVO_.changeDate, now.getTime())
                                .set(VmHostFileVO_.lastOpDate, now).update();
                    }
                }
                completion.fail(errorCode);
            }
        });
    }

    private void syncMigrationFiles(String vmUuid, String hostUuid, Set<VmHostFileType> types,
                                    String reason, Completion completion) {
        if (types.isEmpty()) {
            completion.success();
            return;
        }
        SyncVmHostFilesFromHostMsg msg = new SyncVmHostFilesFromHostMsg();
        msg.setVmUuid(vmUuid);
        msg.setHostUuid(hostUuid);
        msg.setSyncReason(reason);
        msg.setRequireAllFiles(true);
        if (types.contains(NvRam)) {
            msg.setNvRamPath(buildPathForVmHostFileType(NvRam, vmUuid));
        }
        if (types.contains(VmHostFileType.TpmState)) {
            msg.setTpmStateFolder(buildPathForVmHostFileType(VmHostFileType.TpmState, vmUuid));
        }
        bus.makeLocalServiceId(msg, VmInstanceConstant.SECURE_BOOT_SERVICE_ID);
        bus.send(msg, new CloudBusCallBack(completion) {
            @Override
            public void run(MessageReply reply) {
                if (reply.isSuccess()) {
                    completion.success();
                } else {
                    completion.fail(reply.getError());
                }
            }
        });
    }

    @Override
    public void afterVolumeLiveSnapshotGroupCreatedOnBackend(CreateVolumesSnapshotOverlayInnerMsg msg,
                                                             TakeVolumesSnapshotOnKvmReply treply,
                                                             Completion completion) {
        if (treply == null || !treply.isSuccess() || treply.getHostBackupError() != null) {
            completion.success();
            return;
        }

        if (!msg.isBackupHostFileIfNeeded()) {
            completion.success();
            return;
        }

        String vmUuid = msg.getLockedVmInstanceUuids().get(0);
        String hostUuid = Q.New(VmInstanceVO.class)
                .select(VmInstanceVO_.hostUuid)
                .eq(VmInstanceVO_.uuid, vmUuid)
                .findValue();

        List<VmHostFileVO> hostFiles = vmHostFileFactory.filterHostFilesNeedRegister(vmUuid, Q.New(VmHostFileVO.class)
                .eq(VmHostFileVO_.vmInstanceUuid, vmUuid)
                .eq(VmHostFileVO_.hostUuid, hostUuid)
                .list());

        if (hostFiles.isEmpty()) {
            completion.success();
            return;
        }

        String tempResourceUuid = Platform.getUuid();

        SyncVmHostFilesFromHostMsg syncMsg = new SyncVmHostFilesFromHostMsg();
        syncMsg.setVmUuid(vmUuid);
        syncMsg.setHostUuid(hostUuid);

        for (VmHostFileVO file : hostFiles) {
            if (file.getType() == NvRam) {
                syncMsg.setNvRamPath(buildNvramSnapshotBackupFilePath(vmUuid));
            } else if (file.getType() == VmHostFileType.TpmState) {
                syncMsg.setTpmStateFolder(buildTpmStateSnapshotBackupFilePath(vmUuid));
            }
        }

        syncMsg.setSyncReason(SnapshotGroupOnlineBackup.reason());
        syncMsg.setSyncToBackup(true);
        syncMsg.setBackupResourceUuid(tempResourceUuid);
        bus.makeLocalServiceId(syncMsg, VmInstanceConstant.SECURE_BOOT_SERVICE_ID);
        bus.send(syncMsg, new CloudBusCallBack(completion) {
            @Override
            public void run(MessageReply reply) {
                // The sync can persist one file before reporting an error on the other.
                treply.setHostBackupTempResourceUuid(tempResourceUuid);
                if (reply.isSuccess()) {
                    logger.debug(String.format("synced backup host files for vm[uuid:%s] to VmHostBackupFileVO[resourceUuid:%s]",
                            vmUuid, tempResourceUuid));
                } else {
                    treply.setHostBackupError(reply.getError());
                    logger.warn(String.format("failed to sync backup host files for vm[uuid:%s] during online snapshot: %s",
                            vmUuid, reply.getError().getReadableDetails()));
                }
                completion.success();
            }
        });
    }

    @Override
    public void afterVolumeLiveSnapshotGroupCreationFailsOnBackend(CreateVolumesSnapshotOverlayInnerMsg msg,
                                                                    TakeVolumesSnapshotOnKvmReply treply) {
        // No cleanup needed — backup files on agent side are ephemeral
    }

    @Override
    public void afterVolumeSnapshotGroupCreated(VolumeSnapshotGroupInventory snapshotGroup,
                                                 ConsistentType consistentType,
                                                 Completion completion) {
        if (snapshotGroup.getVmInstanceUuid() != null
                && SecureBootRecordHelper.secureBootEnabled(snapshotGroup.getVmInstanceUuid(), resourceConfigFacade)) {
            SecureBootRecordHelper.recordSecureBoot(KVMSystemTags.SNAPSHOT_GROUP_SECURE_BOOT, snapshotGroup.getUuid());
        }
        completion.success();
    }

    @Override
    public void afterVolumeSnapshotCreated(VolumeSnapshotInventory snapshot, Completion completion) {
        if (VolumeType.Root.toString().equals(snapshot.getVolumeType())) {
            String vmUuid = Q.New(VolumeVO.class)
                    .select(VolumeVO_.vmInstanceUuid)
                    .eq(VolumeVO_.uuid, snapshot.getVolumeUuid())
                    .findValue();
            if (vmUuid != null && SecureBootRecordHelper.secureBootEnabled(vmUuid, resourceConfigFacade)) {
                SecureBootRecordHelper.recordSecureBoot(KVMSystemTags.VOLUME_SNAPSHOT_SECURE_BOOT, snapshot.getUuid());
            }
        }
        completion.success();
    }
}
