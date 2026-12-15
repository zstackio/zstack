package org.zstack.storage.addon.primary;

import com.google.common.collect.Interner;
import com.google.common.collect.Interners;
import com.google.gson.JsonElement;
import com.google.gson.JsonParseException;
import com.google.gson.JsonParser;
import org.apache.commons.collections.CollectionUtils;
import org.apache.commons.lang.StringUtils;
import org.springframework.beans.factory.annotation.Autowire;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Configurable;
import org.zstack.core.asyncbatch.While;
import org.zstack.core.cloudbus.CloudBusCallBack;
import org.zstack.core.cloudbus.EventFacade;
import org.zstack.core.cloudbus.ResourceDestinationMaker;
import org.zstack.core.componentloader.PluginRegistry;
import org.zstack.core.db.Q;
import org.zstack.core.db.QueryMore;
import org.zstack.core.db.SQL;
import org.zstack.core.thread.ChainTask;
import org.zstack.core.thread.SyncTaskChain;
import org.zstack.core.trash.TrashType;
import org.zstack.core.workflow.FlowChainBuilder;
import org.zstack.core.workflow.ShareFlow;
import org.zstack.header.core.Completion;
import org.zstack.header.core.NoErrorCompletion;
import org.zstack.header.core.NopeCompletion;
import org.zstack.header.core.ReturnValueCompletion;
import org.zstack.header.core.WhileDoneCompletion;
import org.zstack.header.core.workflow.*;
import org.zstack.header.errorcode.ErrorCode;
import org.zstack.header.errorcode.ErrorCodeList;
import org.zstack.header.errorcode.OperationFailureException;
import org.zstack.header.host.HostInventory;
import org.zstack.header.host.HostState;
import org.zstack.header.host.HostStatus;
import org.zstack.header.host.HostVO;
import org.zstack.header.host.HostVO_;
import org.zstack.header.image.ImageConstant;
import org.zstack.header.image.ImageInventory;
import org.zstack.header.image.ImageVO;
import org.zstack.header.volume.VolumeEncryptionState;
import org.zstack.tag.ImageEncryptionSystemTags;
import org.zstack.tag.StorageNodeSystemTags;
import org.zstack.header.message.APIMessage;
import org.zstack.header.message.Message;
import org.zstack.header.message.MessageReply;
import org.zstack.header.message.NeedReplyMessage;
import org.zstack.header.storage.addon.RemoteTarget;
import org.zstack.header.storage.addon.StorageCapacity;
import org.zstack.header.storage.addon.StorageHealthy;
import org.zstack.header.storage.addon.primary.*;
import org.zstack.header.storage.backup.*;
import org.zstack.header.storage.primary.*;
import org.zstack.header.storage.snapshot.*;
import org.zstack.header.vm.VmInstanceSpec;
import org.zstack.header.tag.SystemTagVO;
import org.zstack.header.tag.SystemTagVO_;
import org.zstack.header.volume.encryption.*;
import org.zstack.header.core.ExceptionSafe;
import java.util.concurrent.TimeUnit;
import org.zstack.header.volume.*;
import org.zstack.header.volume.block.BlockVolumeVO;
import org.zstack.header.volume.block.BlockVolumeVO_;
import org.zstack.header.volume.block.GetAccessPathMsg;
import org.zstack.header.volume.block.GetAccessPathReply;
import org.zstack.identity.AccountManager;
import org.zstack.resourceconfig.ResourceConfigFacade;
import org.zstack.storage.backup.BackupStorageSystemTags;
import org.zstack.storage.primary.*;
import org.zstack.storage.snapshot.VolumeSnapshotSystemTags;
import org.zstack.storage.volume.VolumeSystemTags;
import org.zstack.utils.Utils;
import org.zstack.utils.gson.JSONObjectUtil;
import org.zstack.utils.logging.CLogger;

import java.util.*;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

import static org.zstack.core.Platform.getUuid;
import static org.zstack.core.Platform.operr;
import static org.zstack.storage.addon.primary.ExternalPrimaryStorageNameHelper.*;
import static org.zstack.utils.clouderrorcode.CloudOperationsErrorCode.*;
import org.zstack.header.storage.primary.ReInitDataVolumeOnPrimaryStorageMsg;


@Configurable(preConstruction = true, autowire = Autowire.BY_TYPE, dependencyCheck = true)
public class ExternalPrimaryStorage extends PrimaryStorageBase {
    private static final CLogger logger = Utils.getLogger(ExternalPrimaryStorage.class);

    private static final String BLOCK_VOLUME_FORMAT = VolumeConstant.VOLUME_FORMAT_RAW;
    protected final PrimaryStorageNodeSvc node;
    protected final PrimaryStorageControllerSvc controller;
    private static final Interner<String> externalPsUpdateLock = Interners.newWeakInterner();

    private ExternalPrimaryStorageVO externalVO;
    private LinkedHashMap selfConfig;

    @Autowired
    protected PluginRegistry pluginRgty;
    @Autowired
    protected AccountManager acntMgr;
    @Autowired
    protected ResourceConfigFacade rcf;
    @Autowired
    private ExternalPrimaryStorageImageCacheCleaner imageCacheCleaner;
    @Autowired
    protected ExternalPrimaryStorageFactory factory;

    @Autowired
    private ResourceDestinationMaker destMaker;

    @Autowired
    private EventFacade evtf;


    public ExternalPrimaryStorage(PrimaryStorageVO self, PrimaryStorageControllerSvc controller, PrimaryStorageNodeSvc node) {
        super(self);
        this.controller = controller;
        this.node = node;
        this.externalVO = self instanceof ExternalPrimaryStorageVO ? (ExternalPrimaryStorageVO) self : Q.New(ExternalPrimaryStorageVO.class)
                .eq(ExternalPrimaryStorageVO_.uuid, self.getUuid())
                .find();
        this.selfConfig = JSONObjectUtil.toObject(externalVO.getConfig(), LinkedHashMap.class);
    }

    public ExternalPrimaryStorage(ExternalPrimaryStorage other) {
        super(other.externalVO);
        this.controller = other.controller;
        this.node = other.node;
        this.externalVO = other.externalVO;
        this.selfConfig = other.selfConfig;
    }

    protected String getDefaultVolumeProtocol() {
        return externalVO.getDefaultProtocol();
    }

    private QueryMore connectedHosts() {
        return QueryMore.New(HostVO.class)
                .eq(HostVO_.status, HostStatus.Connected)
                .notIn(HostVO_.state, Arrays.asList(HostState.PreMaintenance, HostState.Maintenance));
    }

    private QueryMore connectedHostsOnStorage(String psUuid) {
        return connectedHosts().in(HostVO_.clusterUuid, Q.New(PrimaryStorageClusterRefVO.class)
                .select(PrimaryStorageClusterRefVO_.clusterUuid)
                .eq(PrimaryStorageClusterRefVO_.primaryStorageUuid, psUuid));
    }

    @Override
    public void attachHook(String clusterUuid, Completion completion) {
        List<HostVO> hosts = connectedHosts().eq(HostVO_.clusterUuid, clusterUuid).list();
        if (hosts.isEmpty()) {
            completion.success();
            return;
        }

        List<HostInventory> hostInventories = HostInventory.valueOf(hosts);
        List<String> protocols = Q.New(PrimaryStorageOutputProtocolRefVO.class)
                .eq(PrimaryStorageOutputProtocolRefVO_.primaryStorageUuid, self.getUuid())
                .select(PrimaryStorageOutputProtocolRefVO_.outputProtocol)
                .listValues();

        int totalHosts = hostInventories.size();
        double threshold = ExternalPrimaryStorageGlobalConfig.ATTACH_HOST_DEPLOY_FAILURE_RATIO_THRESHOLD.value(Double.class);
        AtomicInteger failedCount = new AtomicInteger();
        Queue<HostInventory> deployedHosts = new ConcurrentLinkedQueue<>();

        // the next attach or reconnect to overwrite.
        new While<>(hostInventories).each((host, compl) -> {
            node.deployClient(host, protocols, new Completion(compl) {
                @Override
                public void success() {
                    Map<String, PrimaryStorageHostStatus> statuses = new HashMap<>();
                    protocols.forEach(p -> statuses.put(p, PrimaryStorageHostStatus.Connected));
                    updateHostProtocolStatus(host.getUuid(), statuses, null, new NoErrorCompletion(compl) {
                        @Override
                        public void done() {
                            deployedHosts.add(host);
                            compl.done();
                        }
                    });
                }

                @Override
                public void fail(ErrorCode errorCode) {
                    logger.warn(String.format("host[uuid:%s] failed to deploy client for primary storage[uuid:%s]",
                            host.getUuid(), self.getUuid()));
                    Map<String, PrimaryStorageHostStatus> statuses = new HashMap<>();
                    protocols.forEach(p -> statuses.put(p, PrimaryStorageHostStatus.Disconnected));
                    updateHostProtocolStatus(host.getUuid(), statuses, errorCode, new NoErrorCompletion(compl) {
                        @Override
                        public void done() {
                            if ((double) failedCount.incrementAndGet() / totalHosts > threshold) {
                                compl.addError(errorCode);
                                compl.allDone();
                                return;
                            }
                            compl.done();
                        }
                    });
                }
            });
        }).run(new WhileDoneCompletion(completion) {
            @Override
            public void done(ErrorCodeList errorCodeList) {
                if (!errorCodeList.getCauses().isEmpty()) {
                    completion.fail(errorCodeList.getCauses().get(0));
                    return;
                }

                activateHeartbeatVolumeForAttach(deployedHosts.peek(), completion);
            }
        });
    }

    private void activateHeartbeatVolumeForAttach(HostInventory host, Completion completion) {
        node.activateHeartbeatVolume(host, new ReturnValueCompletion<HeartbeatVolumeTopology>(completion) {
            @Override
            public void success(HeartbeatVolumeTopology returnValue) {
                completion.success();
            }

            @Override
            public void fail(ErrorCode errorCode) {
                completion.fail(errorCode);
            }
        });
    }

    @Override
    public void handleMessage(Message msg) {
        if (msg instanceof PrimaryStorageMessage && !destMaker.isManagedByUs(((PrimaryStorageMessage) msg).getPrimaryStorageUuid())) {
            logger.warn(String.format("message[%s] is not managed by us, we may not has ps controller for it, " +
                    "please contact us ASAP.", msg.getClass().getName()));
        }

        super.handleMessage(msg);
    }

    @Override
    protected void handleLocalMessage(Message msg) {
        if (msg instanceof ConvertVolumeSnapshotTreeEncryptionOnPrimaryStorageMsg) {
            handle((ConvertVolumeSnapshotTreeEncryptionOnPrimaryStorageMsg) msg);
        } else if (msg instanceof ConvertVolumeEncryptionOnPrimaryStorageMsg) {
            handle((ConvertVolumeEncryptionOnPrimaryStorageMsg) msg);
        } else if (msg instanceof TakeSnapshotMsg) {
            handle((TakeSnapshotMsg) msg);
        } else if (msg instanceof SelectBackupStorageMsg) {
            handle((SelectBackupStorageMsg) msg);
        } else if (msg instanceof SetVolumeQosOnPrimaryStorageMsg) {
            handle((SetVolumeQosOnPrimaryStorageMsg) msg);
        } else if (msg instanceof DeleteVolumeQosOnPrimaryStorageMsg) {
            handle((DeleteVolumeQosOnPrimaryStorageMsg) msg);
        } else if (msg instanceof ResizeVolumeOnPrimaryStorageMsg) {
            handle((ResizeVolumeOnPrimaryStorageMsg) msg);
        } else if (msg instanceof CreateVolumeFromVolumeSnapshotOnPrimaryStorageMsg) {
            handle((CreateVolumeFromVolumeSnapshotOnPrimaryStorageMsg) msg);
        } else if (msg instanceof DeleteImageCacheOnPrimaryStorageMsg) {
            handle((DeleteImageCacheOnPrimaryStorageMsg) msg);
        } else if (msg instanceof SetTrashExpirationTimeMsg) {
            handle((SetTrashExpirationTimeMsg) msg);
        } else if (msg instanceof GetAccessPathMsg) {
            handle((GetAccessPathMsg) msg);
        } else if (msg instanceof UpdatePrimaryStorageHostStatusMsg) {
            handle((UpdatePrimaryStorageHostStatusMsg) msg);
        } else if (msg instanceof GetVolumeBackingChainFromPrimaryStorageMsg) {
            handle((GetVolumeBackingChainFromPrimaryStorageMsg) msg);
        } else if (msg instanceof DeleteVolumeChainOnPrimaryStorageMsg) {
            handle((DeleteVolumeChainOnPrimaryStorageMsg) msg);
        } else {
            super.handleLocalMessage(msg);
        }
    }

    private void handle(GetAccessPathMsg msg) {
        BlockVolumeVO blockVolumeVO = Q.New(BlockVolumeVO.class)
                .eq(BlockVolumeVO_.uuid, msg.getVolumeUuid()).find();
        if (blockVolumeVO == null) {
            GetAccessPathReply reply = new GetAccessPathReply();
            reply.setError(operr(ORG_ZSTACK_STORAGE_ADDON_PRIMARY_10009, "can not found block volume, access path only for block volume"));
            return;
        }
        BlockExternalPrimaryStorageBackend backend = getBlockBackend(blockVolumeVO.getVendor());
        backend.handle(msg);
    }

    @Override
    protected void handleApiMessage(APIMessage msg) {
        if (msg instanceof APIUpdateExternalPrimaryStorageMsg) {
            handle((APIUpdateExternalPrimaryStorageMsg) msg);
        } else {
            super.handleApiMessage(msg);
        }
    }

    private boolean compareAndSetConfig(String expectedConfig, String currentConfig, String config) {
        try {
            JsonParser parser = new JsonParser();
            JsonElement expected = parser.parse(expectedConfig);
            JsonElement current = parser.parse(currentConfig);
            if (!expected.equals(current)) {
                if (!expected.isJsonObject() || !current.isJsonObject()) {
                    return false;
                }
                Map expectedFields = JSONObjectUtil.toObject(expected, LinkedHashMap.class);
                Map currentFields = JSONObjectUtil.toObject(current, LinkedHashMap.class);
                ExternalPrimaryStorageInventory.desensitizeConfig(expectedFields);
                ExternalPrimaryStorageInventory.desensitizeConfig(currentFields);
                if (!expectedFields.equals(currentFields)) {
                    return false;
                }
            }
        } catch (JsonParseException e) {
            return false;
        }
        synchronized (externalPsUpdateLock.intern(String.format("ExternalPrimaryStorage-update-%s", self.getUuid()))) {
            String updateSql = "update ExternalPrimaryStorageVO set config = :config where uuid = :uuid and config = :expectedConfig";
            int updatedRows = SQL.New(updateSql)
                    .param("config", config)
                    .param("uuid", self.getUuid())
                    .param("expectedConfig", currentConfig)
                    .execute();
            return updatedRows > 0;
        }
    }

    private void handle(APIUpdateExternalPrimaryStorageMsg msg) {
        APIUpdateExternalPrimaryStorageEvent evt = new APIUpdateExternalPrimaryStorageEvent(msg.getId());
        if (msg.getName() != null) {
            externalVO.setName(msg.getName());
        }
        if (msg.getDescription() != null) {
            externalVO.setDescription(msg.getDescription());
        }
        if (msg.getUrl() != null) {
            externalVO.setUrl(msg.getUrl());
        }
        if (msg.getDefaultProtocol() != null) {
            externalVO.setDefaultProtocol(msg.getDefaultProtocol());
        }
        boolean needReconnect = false;
        String oldConfig = externalVO.getConfig();
        if (msg.getConfig() != null) {
            String config = controller.validateConfig(msg.getConfig());
            externalVO.setConfig(config);
            needReconnect = true;
        }
        if (msg.getOldConfig() != null) {
            boolean success = compareAndSetConfig(msg.getOldConfig(), oldConfig, externalVO.getConfig());
            if (!success) {
                evt.setError(operr(ORG_ZSTACK_STORAGE_ADDON_PRIMARY_10040,"Failed to update ExternalPrimaryStorage[uuid:%s], config has been modified by another operation", externalVO.getUuid()));
                bus.publish(evt);
                return;
            }
        }
        externalVO = dbf.updateAndRefresh(externalVO);

        if (needReconnect) {
            ReconnectPrimaryStorageMsg rmsg = new ReconnectPrimaryStorageMsg();
            rmsg.setPrimaryStorageUuid(externalVO.getUuid());
            bus.makeTargetServiceIdByResourceUuid(rmsg, PrimaryStorageConstant.SERVICE_ID, rmsg.getPrimaryStorageUuid());
            bus.send(rmsg, new CloudBusCallBack(msg) {
                @Override
                public void run(MessageReply reply) {
                    if (!reply.isSuccess()) {
                        evt.setError(reply.getError());
                    } else {
                        externalVO = dbf.reload(externalVO);
                        self = externalVO;
                        ExternalPrimaryStorageInventory inv = externalVO.toInventory();
                        evt.setInventory(inv);

                        // TODO: use controller not extension point
                        for (UpdatePrimaryStorageExtensionPoint ext : pluginRgty.getExtensionList(UpdatePrimaryStorageExtensionPoint.class)) {
                            ext.afterUpdatePrimaryStorage(inv);
                        }
                    }

                    bus.publish(evt);
                }
            });
            return;
        }

        evt.setInventory(externalVO.toInventory());
        bus.publish(evt);
    }

    @Override
    protected void handle(APICleanUpImageCacheOnPrimaryStorageMsg msg) {
        APICleanUpImageCacheOnPrimaryStorageEvent evt = new APICleanUpImageCacheOnPrimaryStorageEvent(msg.getId());
        imageCacheCleaner.cleanup(msg.getUuid(), new ImageCacheCleanParam(true, msg.isForce()));
        bus.publish(evt);
    }

    @Override
    protected void handle(UpdatePrimaryStorageHostStatusMsg msg) {
        thdf.chainSubmit(new ChainTask(msg) {
            @Override
            public String getSyncSignature() {
                return String.format("update-host-status-on-primary-storage-%s", self.getUuid());
            }

            @Override
            public void run(SyncTaskChain chain) {
                aggregateAndApplyHostStatus(msg);
                bus.reply(msg, new UpdatePrimaryStorageHostStatusReply());
                chain.next();
            }

            @Override
            public String getName() {
                return getSyncSignature();
            }
        });
    }

    private void aggregateAndApplyHostStatus(UpdatePrimaryStorageHostStatusMsg msg) {
        PrimaryStorageHostStatus status = msg.getStatus();
        if (msg instanceof UpdatePrimaryStorageHostProtocolStatusMsg) {
            UpdatePrimaryStorageHostProtocolStatusMsg pmsg = (UpdatePrimaryStorageHostProtocolStatusMsg) msg;
            pmsg.getProtocolStatuses().forEach((protocol, protocolStatus) ->
                    factory.updateHostProtocolStatus(msg.getPrimaryStorageUuid(), msg.getHostUuid(), protocol, protocolStatus));
            status = aggregateHostStatus(msg.getPrimaryStorageUuid(), msg.getHostUuid());
        }

        ExternalPrimaryStorageHostRefVO ref = Q.New(ExternalPrimaryStorageHostRefVO.class)
                .eq(ExternalPrimaryStorageHostRefVO_.hostUuid, msg.getHostUuid())
                .eq(ExternalPrimaryStorageHostRefVO_.primaryStorageUuid, msg.getPrimaryStorageUuid())
                .find();

        if (ref == null || ref.getHostId() == 0) {
            // FIXME: different primary storage may have different max host id
            ref = new ExternalHostIdGetter(999).getOrAllocateHostIdRef(msg.getHostUuid(), msg.getPrimaryStorageUuid());
        }

        ErrorCode reason = status == PrimaryStorageHostStatus.Connected ? null : msg.getReason();
        updatePrimaryStorageHostStatus(msg.getPrimaryStorageUuid(), msg.getHostUuid(), status, reason);
    }

    private void updateHostProtocolStatus(String hostUuid, Map<String, PrimaryStorageHostStatus> protocolStatuses, ErrorCode reason, NoErrorCompletion completion) {
        UpdatePrimaryStorageHostProtocolStatusMsg msg = new UpdatePrimaryStorageHostProtocolStatusMsg();
        msg.setPrimaryStorageUuid(self.getUuid());
        msg.setHostUuid(hostUuid);
        msg.setProtocolStatuses(protocolStatuses);
        msg.setReason(reason);
        bus.makeTargetServiceIdByResourceUuid(msg, PrimaryStorageConstant.SERVICE_ID, self.getUuid());
        bus.send(msg, new CloudBusCallBack(completion) {
            @Override
            public void run(MessageReply reply) {
                completion.done();
            }
        });
    }

    private PrimaryStorageHostStatus aggregateHostStatus(String psUuid, String hostUuid) {
        boolean anyConnected = Q.New(ExternalPrimaryStorageHostProtocolRefVO.class)
                .eq(ExternalPrimaryStorageHostProtocolRefVO_.primaryStorageUuid, psUuid)
                .eq(ExternalPrimaryStorageHostProtocolRefVO_.hostUuid, hostUuid)
                .eq(ExternalPrimaryStorageHostProtocolRefVO_.status, PrimaryStorageHostStatus.Connected)
                .isExists();
        return anyConnected ? PrimaryStorageHostStatus.Connected : PrimaryStorageHostStatus.Disconnected;
    }

    @Override
    protected void handle(InstantiateVolumeOnPrimaryStorageMsg msg) {
        VolumeInventory volume = msg.getVolume();
        BlockVolumeVO blockVolumeVO = Q.New(BlockVolumeVO.class).eq(BlockVolumeVO_.uuid, volume.getUuid()).find();
        if (blockVolumeVO != null) {
            BlockExternalPrimaryStorageBackend backend = getBlockBackend(blockVolumeVO.getVendor());
            backend.handle(msg);
            return;
        }

        CreateVolumeSpec spec = new CreateVolumeSpec();
        spec.setUuid(volume.getUuid());
        spec.setSize(volume.getSize());
        spec.setAllocatedUrl(msg.getAllocatedInstallUrl());
        if (msg instanceof InstantiateTemporaryRootVolumeFromTemplateOnPrimaryStorageMsg) {
            // FIXME: use more accurate name
            spec.setName(buildReimageVolumeName(((InstantiateTemporaryRootVolumeFromTemplateOnPrimaryStorageMsg) msg).getOriginVolumeUuid()));
            createRootVolume((InstantiateTemporaryRootVolumeFromTemplateOnPrimaryStorageMsg) msg, spec);
        } else if (msg instanceof InstantiateRootVolumeFromTemplateOnPrimaryStorageMsg) {
            spec.setName(buildVolumeName(volume.getUuid()));
            createRootVolume((InstantiateRootVolumeFromTemplateOnPrimaryStorageMsg) msg, spec);
        } else if (msg instanceof InstantiateTemporaryVolumeOnPrimaryStorageMsg) {
            spec.setName(buildReimageVolumeName(((InstantiateTemporaryVolumeOnPrimaryStorageMsg) msg).getOriginVolumeUuid()));
            createEmptyVolume(msg, spec);
        } else if (msg instanceof InstantiateMemoryVolumeOnPrimaryStorageMsg) {
            throw new UnsupportedOperationException();
        } else {
            spec.setName(buildVolumeName(volume.getUuid()));
            createEmptyVolume(msg, spec);
        }
    }

    protected void handle(CreateVolumeFromVolumeSnapshotOnPrimaryStorageMsg msg) {
        CreateVolumeFromVolumeSnapshotOnPrimaryStorageReply reply = new CreateVolumeFromVolumeSnapshotOnPrimaryStorageReply();
        String snapPath = msg.getSnapshot().getPrimaryStorageInstallPath();

        CreateVolumeSpec spec = new CreateVolumeSpec();
        spec.setUuid(msg.getVolumeUuid());
        spec.setSize(msg.getSnapshot().getSize());
        spec.setName(buildVolumeName(msg.getVolumeUuid()));
        ReturnValueCompletion<VolumeStats> completion = new ReturnValueCompletion<VolumeStats>(msg) {
            @Override
            public void success(VolumeStats stats) {
                reply.setActualSize(stats.getActualSize());
                reply.setSize(logicalSnapshotSize(msg.getSnapshot(), stats.getSize()));
                reply.setInstallPath(stats.getInstallPath());
                reply.setProtocol(externalVO.getDefaultProtocol());
                reply.setIncremental(!controller.reportCapabilities().getSnapshotCapability().isSupportLazyDelete());
                bus.reply(msg, reply);
            }

            @Override
            public void fail(ErrorCode errorCode) {
                reply.setError(errorCode);
                bus.reply(msg, reply);
            }
        };

        if (msg.hasSystemTag(VolumeSystemTags.FAST_CREATE::isMatch)) {
            controller.cloneVolume(snapPath, spec, completion);
        } else {
            controller.copyVolume(snapPath, spec, completion);
        }
    }

    @Override
    protected void check(CreateImageCacheFromVolumeOnPrimaryStorageMsg msg) {
    }
    @Override
    protected void check(CreateTemplateFromVolumeOnPrimaryStorageMsg msg) {
    }

    private void createRootVolume(InstantiateRootVolumeFromTemplateOnPrimaryStorageMsg msg, CreateVolumeSpec spec) {
        final VmInstanceSpec.ImageSpec ispec = msg.getTemplateSpec();
        final ImageInventory image = ispec.getInventory();

        if (!ImageConstant.ImageMediaType.RootVolumeTemplate.toString().equals(image.getMediaType())) {
            createEmptyVolume(msg, spec);
            return;
        }

        final VolumeInventory volume = msg.getVolume();
        boolean encrypted = VolumeSystemTags.ENCRYPTED.hasTag(volume.getUuid());
        boolean encryptedImage = isEncryptedImage(image.getUuid());
        if (StringUtils.isEmpty(volume.getProtocol())) {
            volume.setProtocol(externalVO.getDefaultProtocol());
        }

        FlowChain chain = FlowChainBuilder.newShareFlowChain();
        chain.setName(String.format("external-create-root-volume-from-image-%s", image.getUuid()));
        chain.then(new ShareFlow() {
            String pathInCache;
            String installPath;
            String format;
            Long size;
            Long actualSize;

            @Override
            public void setup() {
                flow(new NoRollbackFlow() {
                    String __name__ = "download-image-to-cache";

                    @Override
                    public boolean skip(Map data) {
                        return encryptedImage;
                    }

                    @Override
                    public void run(final FlowTrigger trigger, Map data) {
                        downloadImageCache(msg.getTemplateSpec().getInventory().getUuid(), spec.getAllocatedUrl(), new ReturnValueCompletion<ImageCacheInventory>(trigger) {
                            @Override
                            public void success(ImageCacheInventory returnValue) {
                                pathInCache = ImageCacheUtil.getImageCachePath(returnValue);
                                trigger.next();
                            }

                            @Override
                            public void fail(ErrorCode errorCode) {
                                trigger.fail(errorCode);
                            }
                        });
                    }
                });

                flow(new NoRollbackFlow() {
                    String __name__ = "create-template-from-cache";

                    @Override
                    public void run(final FlowTrigger trigger, Map data) {
                        ReturnValueCompletion<VolumeStats> completion = new ReturnValueCompletion<VolumeStats>(trigger) {
                            @Override
                            public void success(VolumeStats returnValue) {
                                size = returnValue.getSize();
                                actualSize = returnValue.getActualSize();
                                installPath = returnValue.getInstallPath();
                                size = returnValue.getSize();
                                format = returnValue.getFormat();
                                trigger.next();
                            }

                            @Override
                            public void fail(ErrorCode errorCode) {
                                trigger.fail(errorCode);
                            }
                        };
                        if (encryptedImage && !encrypted) {
                            trigger.fail(encryptedImageError(image.getUuid()));
                        } else if (encrypted) {
                            String preferredHostUuid = msg.getDestHost() == null ? null : msg.getDestHost().getUuid();
                            populateEncryptedVolume(spec, volume.getProtocol(), preferredHostUuid, image, pathInCache, completion);
                        } else {
                            controller.cloneVolume(pathInCache, spec, completion);
                        }
                    }
                });

                done(new FlowDoneHandler(msg) {
                    @Override
                    public void handle(Map data) {
                        InstantiateVolumeOnPrimaryStorageReply reply = new InstantiateVolumeOnPrimaryStorageReply();
                        volume.setInstallPath(installPath);
                        volume.setSize(size);
                        volume.setActualSize(actualSize);
                        volume.setFormat(format);
                        volume.setSize(size);
                        reply.setVolume(volume);
                        bus.reply(msg, reply);
                    }
                });

                error(new FlowErrorHandler(msg) {
                    @Override
                    public void handle(ErrorCode errCode, Map data) {
                        InstantiateVolumeOnPrimaryStorageReply reply = new InstantiateVolumeOnPrimaryStorageReply();
                        reply.setError(errCode);
                        bus.reply(msg, reply);
                    }
                });
            }
        }).start();
    }

    private void createEmptyVolume(InstantiateVolumeOnPrimaryStorageMsg msg, CreateVolumeSpec spec) {
        InstantiateVolumeOnPrimaryStorageReply reply = new InstantiateVolumeOnPrimaryStorageReply();
        VolumeInventory volume = msg.getVolume();
        if (StringUtils.isEmpty(volume.getProtocol())) {
            volume.setProtocol(externalVO.getDefaultProtocol());
        }

        ReturnValueCompletion<VolumeStats> completion = new ReturnValueCompletion<VolumeStats>(msg) {
            @Override
            public void success(VolumeStats stats) {
                volume.setActualSize(stats.getActualSize());
                volume.setSize(stats.getSize());
                volume.setFormat(stats.getFormat());
                volume.setInstallPath(stats.getInstallPath());
                reply.setVolume(volume);
                bus.reply(msg, reply);
            }

            @Override
            public void fail(ErrorCode errorCode) {
                reply.setError(errorCode);
                bus.reply(msg, reply);
            }
        };
        if (VolumeSystemTags.ENCRYPTED.hasTag(volume.getUuid())) {
            String preferredHostUuid = msg.getDestHost() == null ? null : msg.getDestHost().getUuid();
            populateEncryptedVolume(spec, volume.getProtocol(), preferredHostUuid, null, null, completion);
        } else {
            controller.createVolume(spec, completion);
        }
    }

    private long logicalVolumeSize(String volumeUuid, long size) {
        if (volumeUuid != null && VolumeSystemTags.ENCRYPTED.hasTag(volumeUuid)) {
            return size - VolumeEncryptionConstant.LUKS_PAYLOAD_OFFSET;
        }
        return size;
    }

    static boolean isEncryptedSnapshot(String snapshotUuid) {
        return VolumeSnapshotSystemTags.ENCRYPTED.hasTag(snapshotUuid);
    }

    private long logicalSnapshotSize(VolumeSnapshotInventory snapshot, long size) {
        return isEncryptedSnapshot(snapshot.getUuid()) ? size - VolumeEncryptionConstant.LUKS_PAYLOAD_OFFSET : size;
    }

    private boolean isEncryptedImage(String uuid) {
        return ImageEncryptionSystemTags.getEncryptionState(uuid) == VolumeEncryptionState.Encrypted;
    }

    private ErrorCode encryptedImageError(String uuid) {
        return operr(ORG_ZSTACK_CRYPTO_VOLUME_10026, "encrypted image[uuid:%s] requires an encrypted target", uuid);
    }

    private HostInventory selectVolumeWriter(String preferredHostUuid, String protocol) {
        String psUuid = self.getUuid();
        List<HostVO> hosts = connectedHostsOnStorage(psUuid)
                .eq(HostVO_.state, HostState.Enabled)
                .eq(HostVO_.hypervisorType, VolumeFormat.getMasterHypervisorTypeByVolumeFormat(BLOCK_VOLUME_FORMAT).toString())
                .in(HostVO_.uuid, Q.New(PrimaryStorageHostRefVO.class)
                        .select(PrimaryStorageHostRefVO_.hostUuid)
                        .eq(PrimaryStorageHostRefVO_.primaryStorageUuid, psUuid)
                        .eq(PrimaryStorageHostRefVO_.status, PrimaryStorageHostStatus.Connected))
                .in(HostVO_.uuid, Q.New(ExternalPrimaryStorageHostProtocolRefVO.class)
                        .select(ExternalPrimaryStorageHostProtocolRefVO_.hostUuid)
                        .eq(ExternalPrimaryStorageHostProtocolRefVO_.primaryStorageUuid, psUuid)
                        .eq(ExternalPrimaryStorageHostProtocolRefVO_.protocol, protocol)
                        .eq(ExternalPrimaryStorageHostProtocolRefVO_.status, PrimaryStorageHostStatus.Connected))
                .notIn(HostVO_.uuid, QueryMore.New(SystemTagVO.class)
                        .select(SystemTagVO_.resourceUuid)
                        .notNull(SystemTagVO_.resourceUuid)
                        .eq(SystemTagVO_.tag, StorageNodeSystemTags.blacklistTag(psUuid)))
                .list();
        if (hosts.isEmpty()) {
            return null;
        }
        HostVO selected = hosts.stream().filter(h -> h.getUuid().equals(preferredHostUuid)).findFirst().orElse(hosts.get(0));
        return HostInventory.valueOf(selected);
    }

    private BaseVolumeInfo volumeForWrite(CreateVolumeSpec allocation, String protocol) {
        BaseVolumeInfo target = new BaseVolumeInfo();
        target.setUuid(allocation.getUuid());
        target.setPrimaryStorageUuid(self.getUuid());
        target.setProtocol(protocol);
        target.setSize(allocation.getSize());
        return target;
    }

    private void handle(ConvertVolumeSnapshotTreeEncryptionOnPrimaryStorageMsg msg) {
        ConvertVolumeSnapshotTreeEncryptionOnPrimaryStorageReply reply = new ConvertVolumeSnapshotTreeEncryptionOnPrimaryStorageReply();
        reply.setError(operr(ORG_ZSTACK_STORAGE_ADDON_PRIMARY_ENCRYPTION_10000,
                "primary storage[uuid:%s] does not support historical snapshot tree conversion", self.getUuid()));
        bus.reply(msg, reply);
    }

    private void handle(ConvertVolumeEncryptionOnPrimaryStorageMsg msg) {
        VolumeInventory volume = msg.getVolume();
        ConvertVolumeEncryptionOnPrimaryStorageReply reply = new ConvertVolumeEncryptionOnPrimaryStorageReply();
        if (msg.getTaskId() == null || !msg.getSnapshots().isEmpty()) {
            reply.setError(operr(ORG_ZSTACK_STORAGE_ADDON_PRIMARY_ENCRYPTION_10000,
                    "primary storage[uuid:%s] requires a current volume without snapshots and a task ID", self.getUuid()));
            bus.reply(msg, reply);
            return;
        }
        CreateVolumeSpec allocation = new CreateVolumeSpec();
        allocation.setUuid(volume.getUuid());
        allocation.setName(getUuid());
        allocation.setAllocatedUrl(volume.getInstallPath());
        allocation.setSize(volume.getSize());
        BaseVolumeInfo source = volumeForWrite(allocation, volume.getProtocol());
        source.setInstallPath(volume.getInstallPath());
        BaseVolumeInfo target = volumeForWrite(allocation, volume.getProtocol());
        allocation.setUuid(allocation.getName());
        allocateAndWrite(allocation, target, msg.getTargetEncryptionState(), null, null, source,
                (host, sourcePath, dest) -> {
                    ConvertVolumeEncryptionOnHostMsg convert = ConvertVolumeEncryptionOnHostMsg.forSnapshots(msg);
                    convert.setHostUuid(host.getUuid());
                    convert.setTarget(dest);
                    convert.addTranslatedVolume(sourcePath, dest.getActivePath());
                    return convert;
                }, new ReturnValueCompletion<ConvertVolumeEncryptionOnHostReply>(msg) {
            @Override
            public void success(ConvertVolumeEncryptionOnHostReply result) {
                reply.setInstallPathToGc(volume.getInstallPath());
                reply.setHostUuid(result.getHostUuid());
                reply.setRollbackInfo(result.getRollbackInfo());
                volume.setInstallPath(target.getInstallPath());
                Long actualSize = result.getSizes().get(volume.getUuid());
                if (actualSize != null) {
                    volume.setActualSize(actualSize);
                }
                reply.setVolume(volume);
                bus.reply(msg, reply);
            }

            @Override
            public void fail(ErrorCode error) {
                reply.setError(error);
                bus.reply(msg, reply);
            }
        });
    }

    private void populateEncryptedVolume(CreateVolumeSpec allocation, String protocol, String preferredHostUuid,
                                         ImageInventory image, String cachePath, ReturnValueCompletion<VolumeStats> completion) {
        allocation.setName(allocation.getName() + "_enc_" + getUuid().substring(0, 16));
        BaseVolumeInfo target = volumeForWrite(allocation, protocol);
        if (image != null) {
            target.setSize(Math.max(image.getSize(), allocation.getSize()));
        }
        allocateAndWrite(allocation, target, VolumeEncryptionState.Encrypted, preferredHostUuid, cachePath, null,
                (host, sourcePath, dest) -> {
                    CreateLuksVolumeMsg write = new CreateLuksVolumeMsg();
                    write.setHostUuid(host.getUuid());
                    write.setTarget(dest);
                    write.setSourceActivePath(sourcePath);
                    if (image != null) {
                        write.setImageUuid(image.getUuid());
                    }
                    return write;
                }, new ReturnValueCompletion<LuksVolumeWriteReply>(completion) {
            @Override
            public void success(LuksVolumeWriteReply result) {
                target.setActualSize(result.getActualSize() == null ? 0L : result.getActualSize());
                target.setFormat(BLOCK_VOLUME_FORMAT);
                completion.success(target);
            }

            @Override
            public void fail(ErrorCode error) {
                completion.fail(error);
            }
        });
    }

    private LuksVolumeTarget luksTarget(BaseVolumeInfo target, HostInventory host) {
        LuksVolumeTarget dest = new LuksVolumeTarget();
        dest.setResourceType(VolumeVO.class.getSimpleName());
        dest.setResourceUuid(target.getUuid());
        dest.setPrimaryStorageUuid(target.getPrimaryStorageUuid());
        dest.setActivePath(node.getActivePath(target, host, false));
        dest.setFormat(BLOCK_VOLUME_FORMAT);
        dest.setSize(target.getSize());
        dest.setTargetExists(true);
        return dest;
    }

    private interface VolumeWriter {
        NeedReplyMessage build(HostInventory host, String sourcePath, LuksVolumeTarget target);
    }

    private <T extends MessageReply> void allocateAndWrite(CreateVolumeSpec allocation, BaseVolumeInfo destination,
                                      VolumeEncryptionState state, String preferredHostUuid, String cachePath,
                                      BaseVolumeInfo currentVolume, VolumeWriter writer,
                                      ReturnValueCompletion<T> completion) {
        if (!controller.reportCapabilities().supportsEncryptedVolume(destination.getProtocol())) {
            completion.fail(operr(ORG_ZSTACK_STORAGE_ADDON_PRIMARY_ENCRYPTION_10003,
                    "primary storage[uuid:%s] does not support encryption for volume[uuid:%s] with protocol[%s]",
                    self.getUuid(), destination.getUuid(), destination.getProtocol()));
            return;
        }
        HostInventory host = selectVolumeWriter(preferredHostUuid, destination.getProtocol());
        if (host == null) {
            completion.fail(operr(ORG_ZSTACK_STORAGE_ADDON_PRIMARY_ENCRYPTION_10005,
                    "no eligible host for volume[uuid:%s] on primary storage[uuid:%s] via protocol[%s]",
                    destination.getUuid(), self.getUuid(), destination.getProtocol()));
            return;
        }
        long size = destination.getSize();
        long offset = state == VolumeEncryptionState.Encrypted ? VolumeEncryptionConstant.LUKS_PAYLOAD_OFFSET : 0;
        if (size <= 0 || size > Long.MAX_VALUE - offset) {
            completion.fail(operr(ORG_ZSTACK_STORAGE_ADDON_PRIMARY_ENCRYPTION_10006, "invalid size[%s] for encrypted volume[uuid:%s]", size, destination.getUuid()));
            return;
        }
        allocation.setSize(size + offset);
        FlowChainBuilder.newShareFlowChain().setName("populate-volume-" + destination.getUuid()).then(new ShareFlow() {
            VolumeStats target;
            VolumeStats temporary;
            BaseVolumeInfo source = currentVolume;
            final Deque<BaseVolumeInfo> activated = new ArrayDeque<>();
            T result;

            private void activate(BaseVolumeInfo volume, FlowTrigger trigger) {
                node.activate(volume, host, false, new ReturnValueCompletion<ActiveVolumeTO>(trigger) {
                    @Override
                    public void success(ActiveVolumeTO active) {
                        activated.push(volume);
                        trigger.next();
                    }

                    @Override
                    public void fail(ErrorCode error) {
                        trigger.fail(error);
                    }
                });
            }

            private void release(Runnable done) {
                if (activated.isEmpty()) {
                    done.run();
                    return;
                }
                BaseVolumeInfo volume = activated.pop();
                node.deactivate(volume.getInstallPath(), volume.getProtocol(), host, new Completion(null) {
                    @Override
                    public void success() {
                        release(done);
                    }

                    @Override
                    public void fail(ErrorCode error) {
                        logger.warn(String.format("failed to deactivate volume[%s] on host[%s]: %s",
                                volume.getInstallPath(), host.getUuid(), error));
                        release(done);
                    }
                });
            }

            @Override
            public void setup() {
                flow(Flow.of("allocate-target").handle(trigger ->
                        controller.createVolume(allocation, new ReturnValueCompletion<VolumeStats>(trigger) {
                            @Override
                            public void success(VolumeStats stats) {
                                String path = stats.getInstallPath();
                                if (StringUtils.isBlank(path) || path.equals(cachePath) ||
                                        (source != null && path.equals(source.getInstallPath()))) {
                                    trigger.fail(operr(ORG_ZSTACK_STORAGE_ADDON_PRIMARY_ENCRYPTION_10009,
                                            "expected a distinct storage path for volume[uuid:%s]", destination.getUuid()));
                                    return;
                                }
                                target = stats;
                                destination.setInstallPath(path);
                                if (currentVolume == null) {
                                    Long allocatedSize = stats.getSize();
                                    if (allocatedSize == null || allocatedSize < allocation.getSize()) {
                                        trigger.fail(operr(ORG_ZSTACK_STORAGE_ADDON_PRIMARY_ENCRYPTION_10006,
                                                "invalid size[%s] for encrypted volume[uuid:%s]", allocatedSize, destination.getUuid()));
                                        return;
                                    }
                                    destination.setSize(allocatedSize - offset);
                                }
                                trigger.next();
                            }

                            @Override
                            public void fail(ErrorCode error) {
                                trigger.fail(error);
                            }
                        })).rollback(trigger -> cleanupVolume(destination.getUuid(), target, trigger::rollback)).build());

                flow(Flow.of("clone-cache").runIf(data -> cachePath != null).handle(trigger -> {
                    CreateVolumeSpec clone = new CreateVolumeSpec();
                    clone.setUuid(getUuid());
                    clone.setName(buildVolumeName(clone.getUuid()));
                    controller.cloneVolume(cachePath, clone, new ReturnValueCompletion<VolumeStats>(trigger) {
                        @Override
                        public void success(VolumeStats stats) {
                            String path = stats.getInstallPath();
                            if (StringUtils.isBlank(path) || path.equals(cachePath) || path.equals(destination.getInstallPath())) {
                                trigger.fail(operr(ORG_ZSTACK_STORAGE_ADDON_PRIMARY_ENCRYPTION_10009,
                                        "expected a distinct storage path for volume[uuid:%s]", destination.getUuid()));
                                return;
                            }
                            temporary = stats;
                            source = volumeForWrite(clone, destination.getProtocol());
                            source.setInstallPath(path);
                            trigger.next();
                        }

                        @Override
                        public void fail(ErrorCode error) {
                            trigger.fail(error);
                        }
                    });
                }).rollback(trigger -> cleanupVolume(destination.getUuid(), temporary, trigger::rollback)).build());

                flow(Flow.of("activate-source").runIf(data -> source != null)
                        .handle(trigger -> activate(source, trigger))
                        .rollback(trigger -> release(trigger::rollback)).build());

                flow(Flow.of("activate-target").handle(trigger -> activate(destination, trigger))
                        .rollback(trigger -> release(trigger::rollback)).build());

                flow(Flow.of("populate-volume").handle(trigger -> {
                    String sourcePath = source == null ? null : node.getActivePath(source, host, false);
                    NeedReplyMessage write = writer.build(host, sourcePath, luksTarget(destination, host));
                    bus.makeTargetServiceIdByResourceUuid(write, VolumeEncryptionConstant.SERVICE_ID, destination.getUuid());
                    bus.send(write, new CloudBusCallBack(trigger) {
                        @Override
                        public void run(MessageReply reply) {
                            if (!reply.isSuccess()) {
                                trigger.fail(reply.getError());
                                return;
                            }
                            result = reply.castReply();
                            trigger.next();
                        }
                    });
                }).build());

                done(new FlowDoneHandler(completion) {
                    @Override
                    public void handle(Map data) {
                        release(() -> cleanupVolume(destination.getUuid(), temporary, () -> completion.success(result)));
                    }
                });
                error(new FlowErrorHandler(completion) {
                    @Override
                    public void handle(ErrorCode error, Map data) {
                        completion.fail(error);
                    }
                });
            }
        }).start();
    }

    private void cleanupVolume(String volumeUuid, VolumeStats volume, Runnable done) {
        if (volume == null) {
            done.run();
            return;
        }
        controller.deleteVolume(volume.getInstallPath(), new Completion(null) {
            @Override
            public void success() {
                done.run();
            }

            @Override
            public void fail(ErrorCode error) {
                scheduleTemporaryVolumeCleanup(volumeUuid, volume.getInstallPath(), error);
                done.run();
            }
        });
    }

    private static final String TEMPORARY_VOLUME_BITS = "TemporaryVolume";

    @ExceptionSafe
    private void scheduleTemporaryVolumeCleanup(String volumeUuid, String installPath, ErrorCode error) {
        PrimaryStorageDeleteBitGC gc = new PrimaryStorageDeleteBitGC();
        gc.NAME = "delete-populated-volume-bits-" + volumeUuid + "-" + getUuid();
        gc.volume = dbf.findByUuid(volumeUuid, VolumeVO.class);
        gc.primaryStorageUuid = self.getUuid();
        gc.primaryStorageInstallPath = installPath;
        gc.convertedBits = new DeleteVolumeBitsOnPrimaryStorageMsg();
        gc.convertedBits.setBitsUuid(volumeUuid);
        gc.convertedBits.setBitsType(TEMPORARY_VOLUME_BITS);
        logger.warn(String.format("scheduling volume cleanup for [%s] after delete failed: %s", installPath, error));
        gc.submit(PrimaryStorageGlobalConfig.PRIMARY_STORAGE_DELETEBITS_GARBAGE_COLLECTOR_INTERVAL.value(Long.class), TimeUnit.SECONDS);
    }

    protected void handle(final SetTrashExpirationTimeMsg msg) {
        controller.setTrashExpireTime(msg.getExpirationTime(), new Completion(msg) {
            @Override
            public void success() {
                SetTrashExpirationTimeReply reply = new SetTrashExpirationTimeReply();
                bus.reply(msg, reply);
            }

            @Override
            public void fail(ErrorCode errorCode) {
                SetTrashExpirationTimeReply reply = new SetTrashExpirationTimeReply();
                reply.setError(errorCode);
                bus.reply(msg, reply);
            }
        });
    }

    private void handle(final SelectBackupStorageMsg msg) {
        SelectBackupStorageReply reply = new SelectBackupStorageReply();


        BackupStorageSelector selector = pluginRgty.getExtensionFromMap(externalVO.getIdentity(), BackupStorageSelector.class);
        List<String> preferBsTypes = selector.getPreferBackupStorageTypes();
        if (!CollectionUtils.isEmpty(msg.getRequiredBackupStorageTypes())) {
            preferBsTypes.retainAll(msg.getRequiredBackupStorageTypes());
        }

        if (CollectionUtils.isEmpty(preferBsTypes)) {
            reply.setError(operr(ORG_ZSTACK_STORAGE_ADDON_PRIMARY_10010, "no backup storage type specified support to primary storage[uuid:%s]", self.getUuid()));
            bus.reply(msg, reply);
            return;
        }

        List<BackupStorageVO> availableBs = SQL.New("select bs from BackupStorageVO bs, BackupStorageZoneRefVO ref" +
                " where bs.uuid = ref.backupStorageUuid" +
                " and ref.zoneUuid = :zoneUuid" +
                " and bs.status = :status" +
                " and bs.state = :state" +
                " and bs.availableCapacity > :size", BackupStorageVO.class)
                .param("zoneUuid", self.getZoneUuid())
                .param("status", BackupStorageStatus.Connected)
                .param("state", BackupStorageState.Enabled)
                .param("size", msg.getRequiredSize())
                .list();

        // filter out non-preferred types, then sort by preference order
        availableBs = availableBs.stream()
                .filter(bs -> preferBsTypes.contains(bs.getType()))
                .sorted(Comparator.comparingInt(o -> preferBsTypes.indexOf(o.getType())))
                .collect(Collectors.toList());

        if (availableBs.isEmpty()) {
            reply.setError(operr(ORG_ZSTACK_STORAGE_ADDON_PRIMARY_10015,
                    "no available backup storage with preferred types %s for primary storage[uuid:%s]",
                    preferBsTypes, self.getUuid()));
            bus.reply(msg, reply);
            return;
        }
        reply.setInventory(BackupStorageInventory.valueOf(availableBs.get(0)));

        bus.reply(msg, reply);
    }

    private void handle(SetVolumeQosOnPrimaryStorageMsg msg) {
        SetVolumeQosOnPrimaryStorageReply reply = new SetVolumeQosOnPrimaryStorageReply();

        VolumeInventory vol = VolumeInventory.valueOf(dbf.findByUuid(msg.getVolumeUuid(), VolumeVO.class));
        BaseVolumeInfo v = BaseVolumeInfo.valueOf(vol);

        VolumeQos qos = new VolumeQos();
        qos.setTotalBandwidth(msg.getTotalBandWidth());
        qos.setReadBandwidth(msg.getReadBandwidth());
        qos.setWriteBandwidth(msg.getWriteBandwidth());
        qos.setTotalIOPS(msg.getTotalIOPS());
        qos.setReadIOPS(msg.getReadIOPS());
        qos.setWriteIOPS(msg.getWriteIOPS());
        v.setQos(qos);
        controller.setVolumeQos(v, new Completion(msg) {
            @Override
            public void success() {
                bus.reply(msg, reply);
            }

            @Override
            public void fail(ErrorCode errorCode) {
                reply.setError(errorCode);
                bus.reply(msg, reply);
            }
        });
    }

    private void handle(DeleteVolumeQosOnPrimaryStorageMsg msg) {
        DeleteVolumeQosOnPrimaryStorageReply reply = new DeleteVolumeQosOnPrimaryStorageReply();

        VolumeInventory vol = VolumeInventory.valueOf(dbf.findByUuid(msg.getVolumeUuid(), VolumeVO.class));
        BaseVolumeInfo v = BaseVolumeInfo.valueOf(vol);
        controller.deleteVolumeQos(v, new Completion(msg) {
            @Override
            public void success() {
                bus.reply(msg, reply);
            }

            @Override
            public void fail(ErrorCode errorCode) {
                reply.setError(errorCode);
                bus.reply(msg, reply);
            }
        });
    }

    protected void handle(ResizeVolumeOnPrimaryStorageMsg msg) {
        boolean encrypted = VolumeSystemTags.ENCRYPTED.hasTag(msg.getVolume().getUuid());
        long size = encrypted ? Math.addExact(msg.getSize(), VolumeEncryptionConstant.LUKS_PAYLOAD_OFFSET) : msg.getSize();
        controller.expandVolume(msg.getVolume().getInstallPath(), size, new ReturnValueCompletion<VolumeStats>(msg) {
            final ResizeVolumeOnPrimaryStorageReply reply = new ResizeVolumeOnPrimaryStorageReply();

            @Override
            public void success(VolumeStats stats) {
                msg.getVolume().setSize(encrypted ? msg.getSize() : stats.getSize());
                reply.setVolume(msg.getVolume());
                bus.reply(msg, reply);
            }

            @Override
            public void fail(ErrorCode errorCode) {
                reply.setError(errorCode);
                bus.reply(msg, reply);
            }
        });
    }

    protected void handle(TakeSnapshotMsg msg) {
        TakeSnapshotReply reply = new TakeSnapshotReply();
        VolumeSnapshotInventory sp = msg.getStruct().getCurrent();
        BlockVolumeVO blockVolumeVO = Q.New(BlockVolumeVO.class).eq(BlockVolumeVO_.uuid, sp.getVolumeUuid()).find();
        if (blockVolumeVO != null) {
            BlockExternalPrimaryStorageBackend backend = getBlockBackend(blockVolumeVO.getVendor());
            backend.handle(msg);
            return;
        }

        VolumeInventory vol = VolumeInventory.valueOf(dbf.findByUuid(sp.getVolumeUuid(), VolumeVO.class));
        CreateVolumeSnapshotSpec sspec = new CreateVolumeSnapshotSpec();
        sspec.setVolumeInstallPath(vol.getInstallPath());
        sspec.setName(buildSnapshotName(sp.getUuid()));
        controller.createSnapshot(sspec, new ReturnValueCompletion<VolumeSnapshotStats>(msg) {
            @Override
            public void success(VolumeSnapshotStats stats) {
                sp.setPrimaryStorageInstallPath(stats.getInstallPath());
                sp.setPrimaryStorageUuid(self.getUuid());
                sp.setType(VolumeSnapshotConstant.STORAGE_SNAPSHOT_TYPE.toString());
                sp.setSize(stats.getActualSize());
                reply.setInventory(sp);
                bus.reply(msg, reply);
            }

            @Override
            public void fail(ErrorCode errorCode) {
                reply.setError(errorCode);
                bus.reply(msg, reply);
            }
        });
    }

    private BlockExternalPrimaryStorageBackend getBlockBackend(String vendor) {
        BlockExternalPrimaryStorageFactory blockFactory = factory.blockExternalPrimaryStorageFactories.get(vendor);
        return blockFactory.getBlockExternalPrimaryStorageBackend(externalVO);
    }

    // TODO
    @Override
    protected void handle(CreateImageCacheFromVolumeOnPrimaryStorageMsg msg) {
        FlowChain chain = FlowChainBuilder.newShareFlowChain();
        chain.setName(String.format("create-image-cache-from-volume-%s-on-primary-storage-%s", msg.getVolumeInventory().getUuid(), self.getUuid()));
        chain.then(new ShareFlow() {
            String imageCachePath;

            String snapshotPath;

            final String volumeUuid = msg.getVolumeInventory().getUuid();

            @Override
            public void setup() {
                flow(new NoRollbackFlow() {
                    final String __name__ = "create-volume-snapshot";

                    @Override
                    public void run(final FlowTrigger trigger, Map data) {
                        String volumeAccountUuid = acntMgr.getOwnerAccountUuidOfResource(volumeUuid);

                        CreateVolumeSnapshotMsg cmsg = new CreateVolumeSnapshotMsg();
                        cmsg.setName("Snapshot-" + volumeUuid);
                        cmsg.setDescription("Take snapshot for " + volumeUuid);
                        cmsg.setVolumeUuid(volumeUuid);
                        cmsg.setAccountUuid(volumeAccountUuid);

                        bus.makeLocalServiceId(cmsg, VolumeSnapshotConstant.SERVICE_ID);
                        bus.send(cmsg, new CloudBusCallBack(trigger) {
                            @Override
                            public void run(MessageReply r) {
                                if (!r.isSuccess()) {
                                    trigger.fail(r.getError());
                                    return;
                                }

                                CreateVolumeSnapshotReply createVolumeSnapshotReply = (CreateVolumeSnapshotReply)r;
                                snapshotPath = createVolumeSnapshotReply.getInventory().getPrimaryStorageInstallPath();
                                trigger.next();
                            }
                        });

                    }
                });

                flow(new Flow() {
                    final String __name__ = "create-image-cache-from-volume-snapshot";

                    @Override
                    public void run(FlowTrigger trigger, Map data) {
                        CreateVolumeSpec spec = new CreateVolumeSpec();
                        spec.setName(buildImageName(msg.getImageInventory().getUuid()));
                        spec.setUuid(msg.getVolumeInventory().getUuid());
                        spec.setSize(msg.getVolumeInventory().getSize());

                        ReturnValueCompletion<VolumeStats> completion = new ReturnValueCompletion<VolumeStats>(trigger) {
                            @Override
                            public void success(VolumeStats dst) {
                                imageCachePath = dst.getInstallPath();
                                trigger.next();
                            }

                            @Override
                            public void fail(ErrorCode errorCode) {
                                trigger.fail(errorCode);
                            }
                        };

                        if (msg.hasSystemTag(VolumeSystemTags.FAST_CREATE.getTagFormat())) {
                            controller.cloneVolume(snapshotPath, spec, completion);
                        } else {
                            controller.copyVolume(snapshotPath, spec, completion);
                        }
                    }

                    @Override
                    public void rollback(FlowRollback trigger, Map data) {
                        if (imageCachePath == null) {
                            trigger.rollback();
                            return;
                        }
                        directDeleteBits(imageCachePath, new Completion(trigger) {
                            @Override
                            public void success() {
                                trigger.rollback();
                            }

                            @Override
                            public void fail(ErrorCode errorCode) {
                                trigger.rollback();
                            }
                        });

                    }
                });

                flow(new NoRollbackFlow() {
                    String __name__ = "create-image-cache-snapshot";

                    @Override
                    public void run(FlowTrigger trigger, Map data) {
                        CreateVolumeSnapshotSpec sspec = new CreateVolumeSnapshotSpec();
                        sspec.setVolumeInstallPath(imageCachePath);
                        sspec.setName(buildSnapshotName(msg.getImageInventory().getUuid()));
                        controller.createSnapshot(sspec, new ReturnValueCompletion<VolumeSnapshotStats>(trigger) {
                            @Override
                            public void success(VolumeSnapshotStats returnValue) {
                                ImageCacheVO cvo = new ImageCacheVO();
                                cvo.setMd5sum("not calculated");
                                cvo.setInstallUrl(returnValue.getInstallPath());
                                cvo.setImageUuid((msg.getImageInventory().getUuid()));
                                cvo.setPrimaryStorageUuid(self.getUuid());
                                cvo.setMediaType(ImageConstant.ImageMediaType.valueOf(
                                        msg.getImageInventory().getMediaType())
                                );
                                cvo.setState(ImageCacheState.ready);
                                cvo.setSize(returnValue.getActualSize());
                                dbf.persist(cvo);
                                trigger.next();
                            }

                            @Override
                            public void fail(ErrorCode errorCode) {
                                trigger.fail(errorCode);
                            }
                        });
                    }
                });

                done(new FlowDoneHandler(msg) {
                    @Override
                    public void handle(Map data) {
                        CreateImageCacheFromVolumeOnPrimaryStorageReply reply = new CreateImageCacheFromVolumeOnPrimaryStorageReply();
                        // TODO get actual size
                        reply.setActualSize(msg.getVolumeInventory().getSize());
                        bus.reply(msg, reply);
                    }
                });

                error(new FlowErrorHandler(msg) {
                    @Override
                    public void handle(ErrorCode errCode, Map data) {
                        CreateImageCacheFromVolumeOnPrimaryStorageReply reply = new CreateImageCacheFromVolumeOnPrimaryStorageReply();
                        reply.setError(errCode);
                        bus.reply(msg, reply);
                    }
                });
            }
        }).start();
    }

    @Override
    protected void handle(CreateImageCacheFromVolumeSnapshotOnPrimaryStorageMsg msg) {
        CreateImageCacheFromVolumeSnapshotOnPrimaryStorageReply reply = new CreateImageCacheFromVolumeSnapshotOnPrimaryStorageReply();

        boolean incremental = msg.hasSystemTag(VolumeSystemTags.FAST_CREATE.getTagFormat());
        if (incremental && PrimaryStorageGlobalProperty.USE_SNAPSHOT_AS_INCREMENTAL_CACHE) {
            ImageCacheVO cache = createTemporaryImageCacheFromVolumeSnapshot(msg.getImageInventory(), msg.getVolumeSnapshot());
            dbf.persist(cache);
            reply.setInventory(cache.toInventory());

            boolean lazyDelete = controller.reportCapabilities().getSnapshotCapability().isSupportLazyDelete();
            /**
             If the primary storage supports lazy deletion, we can delete the snapshot immediately.
             Otherwise, we need to retain the snapshot until its references are deleted.
             The incremental clone mechanism handles this reference management.

             In other words, if the primary storage supports lazy deletion, we can treat it as a
             standard clone operation for simplified management.
             */
            reply.setIncremental(!lazyDelete);
            bus.reply(msg, reply);
            return;
        }

        createImageCacheFromSnapshot(msg);
    }

    private void createImageCacheFromSnapshot(CreateImageCacheFromVolumeSnapshotOnPrimaryStorageMsg msg) {
        FlowChain chain = FlowChainBuilder.newShareFlowChain();
        chain.setName(String.format("create-image-cache-from-volume-snapshot-%s-on-primary-storage-%s", msg.getVolumeSnapshot().getUuid(), self.getUuid()));
        chain.then(new ShareFlow() {
            String imageCachePath;

            ImageCacheInventory inventory;

            final ImageInventory image = msg.getImageInventory();

            final String requiredUrlTag = msg.getSystemTag(ExternalPrimaryStorageSystemTags.REQUIRED_INSTALL_URL::isMatch);

            @Override
            public void setup() {
                flow(new Flow() {
                    String __name__ = "copy-volume";

                    @Override
                    public void run(FlowTrigger trigger, Map data) {
                        CreateVolumeSpec spec = new CreateVolumeSpec();
                        spec.setName(buildImageName(image.getUuid()));
                        spec.setUuid(msg.getImageInventory().getUuid());
                        spec.setSize(msg.getImageInventory().getSize());
                        if (requiredUrlTag != null) {
                            String requiredUrl = ExternalPrimaryStorageSystemTags.REQUIRED_INSTALL_URL.getTokenByTag(
                                    requiredUrlTag, ExternalPrimaryStorageSystemTags.REQUIRED_INSTALL_URL_TOKEN);
                            spec.setAllocatedUrl(requiredUrl);
                        }
                        controller.copyVolume(msg.getVolumeSnapshot().getPrimaryStorageInstallPath(), spec, new ReturnValueCompletion<VolumeStats>(trigger) {
                            @Override
                            public void success(VolumeStats dst) {
                                imageCachePath = dst.getInstallPath();
                                trigger.next();
                            }

                            @Override
                            public void fail(ErrorCode errorCode) {
                                trigger.fail(errorCode);
                            }
                        });
                    }

                    @Override
                    public void rollback(FlowRollback trigger, Map data) {
                        if (imageCachePath == null) {
                            trigger.rollback();
                            return;
                        }
                        directDeleteBits(imageCachePath, new Completion(trigger) {
                            @Override
                            public void success() {
                                trigger.rollback();
                            }

                            @Override
                            public void fail(ErrorCode errorCode) {
                                trigger.rollback();
                            }
                        });

                    }
                });

                flow(new Flow() {
                    final String __name__ = "create-snapshot-for-clone";

                    boolean succ = false;

                    @Override
                    public boolean skip(Map data) {
                        return controller.reportCapabilities().isSupportCloneFromVolume();
                    }

                    @Override
                    public void run(FlowTrigger trigger, Map data) {
                        CreateVolumeSnapshotSpec spec = new CreateVolumeSnapshotSpec();
                        spec.setVolumeInstallPath(imageCachePath);
                        spec.setName(buildSnapshotName(image.getUuid()));
                        controller.createSnapshot(spec, new ReturnValueCompletion<VolumeSnapshotStats>(trigger) {
                            @Override
                            public void success(VolumeSnapshotStats stats) {
                                imageCachePath = stats.getInstallPath();
                                succ = true;
                                trigger.next();
                            }

                            @Override
                            public void fail(ErrorCode errorCode) {
                                trigger.fail(errorCode);
                            }
                        });
                    }

                    @Override
                    public void rollback(FlowRollback trigger, Map data) {
                        if (!succ) {
                            trigger.rollback();
                            return;
                        }
                        controller.deleteSnapshot(imageCachePath, new Completion(trigger) {
                            @Override
                            public void success() {
                                trigger.rollback();
                            }

                            @Override
                            public void fail(ErrorCode errorCode) {
                                trigger.rollback();
                            }
                        });
                    }
                });

                flow(new Flow() {
                    final String __name__ = "persist-image-cache-vo";

                    @Override
                    public void run(FlowTrigger trigger, Map data) {
                        ImageCacheVO cache = new ImageCacheVO();
                        if (image.getMd5Sum() == null) {
                            cache.setMd5sum("not calculated");
                        } else {
                            cache.setMd5sum(image.getMd5Sum());
                        }
                        cache.setImageUuid(image.getUuid());
                        cache.setMediaType(ImageConstant.ImageMediaType.valueOf(image.getMediaType()));
                        cache.setInstallUrl(imageCachePath);
                        // TODO get size
                        cache.setSize(image.getSize());
                        cache.setPrimaryStorageUuid(self.getUuid());
                        dbf.persist(cache);
                        inventory = cache.toInventory();
                        trigger.next();
                    }

                    @Override
                    public void rollback(FlowRollback trigger, Map data) {
                        trigger.rollback();
                    }
                });

                done(new FlowDoneHandler(msg) {
                    @Override
                    public void handle(Map data) {
                        CreateImageCacheFromVolumeSnapshotOnPrimaryStorageReply reply = new CreateImageCacheFromVolumeSnapshotOnPrimaryStorageReply();
                        reply.setInventory(inventory);
                        reply.setIncremental(false);
                        bus.reply(msg, reply);
                    }
                });

                error(new FlowErrorHandler(msg) {
                    @Override
                    public void handle(ErrorCode errCode, Map data) {
                        CreateImageCacheFromVolumeSnapshotOnPrimaryStorageReply reply = new CreateImageCacheFromVolumeSnapshotOnPrimaryStorageReply();
                        reply.setError(errCode);
                        bus.reply(msg, reply);
                    }
                });
            }
        }).start();
    }

    @Override
    protected void handle(CreateTemplateFromVolumeOnPrimaryStorageMsg msg) {
        CreateTemplateFromVolumeOnPrimaryStorageReply reply = new CreateTemplateFromVolumeOnPrimaryStorageReply();

        FlowChain chain = FlowChainBuilder.newShareFlowChain();
        chain.setName(String.format("create-image-cache-from-volume-%s-on-primary-storage-%s", msg.getVolumeInventory().getUuid(), self.getUuid()));
        chain.then(new ShareFlow() {
            RemoteTarget remoteTarget;
            ExportSpec espec = new ExportSpec();
            final String exportProtocol = controller.reportCapabilities().getDefaultImageExportProtocol() != null
                    ? controller.reportCapabilities().getDefaultImageExportProtocol().toString()
                    : rcf.getResourceConfigValue(ExternalPrimaryStorageGlobalConfig.IMAGE_EXPORT_PROTOCOL, self.getUuid(), String.class);

            String snapshotPath;
            String bsInstallPath;
            String actualFormat;

            long templateSize;

            @Override
            public void setup() {
                flow(new Flow() {
                    String __name__ = "create-snapshot";

                    @Override
                    public boolean skip(Map data) {
                        if (msg instanceof CreateTemplateFromVolumeSnapshotOnPrimaryStorageMsg) {
                            snapshotPath = Q.New(VolumeSnapshotVO.class)
                                    .eq(VolumeSnapshotVO_.uuid, ((CreateTemplateFromVolumeSnapshotOnPrimaryStorageMsg) msg).getSnapshotUuid())
                                    .select(VolumeSnapshotVO_.primaryStorageInstallPath)
                                    .findValue();
                            return true;
                        }

                        // TODO vm offline
                        return false;
                    }

                    @Override
                    public void run(FlowTrigger trigger, Map data) {
                        CreateVolumeSnapshotMsg cmsg = new CreateVolumeSnapshotMsg();

                        String volumeAccountUuid = acntMgr.getOwnerAccountUuidOfResource(msg.getVolumeInventory().getUuid());
                        cmsg.setName("snapshot-for-template-" + msg.getImageInventory().getUuid());
                        cmsg.setVolumeUuid(msg.getVolumeInventory().getUuid());
                        cmsg.setAccountUuid(volumeAccountUuid);
                        bus.makeLocalServiceId(cmsg, VolumeSnapshotConstant.SERVICE_ID);
                        bus.send(cmsg, new CloudBusCallBack(trigger) {
                            @Override
                            public void run(MessageReply reply) {
                                if (!reply.isSuccess()) {
                                    trigger.fail(reply.getError());
                                } else {
                                    snapshotPath = ((CreateVolumeSnapshotReply) reply).getInventory().getPrimaryStorageInstallPath();
                                    trigger.next();
                                }
                            }
                        });
                    }

                    @Override
                    public void rollback(FlowRollback trigger, Map data) {
                        if (snapshotPath == null) {
                            trigger.rollback();
                            return;
                        }

                        controller.deleteSnapshot(snapshotPath, new Completion(trigger) {
                            @Override
                            public void success() {
                                trigger.rollback();
                            }

                            @Override
                            public void fail(ErrorCode errorCode) {
                                trigger.rollback();
                            }
                        });
                    }
                });
                flow(new Flow() {
                    String __name__ = "export-volume-snapshot";

                    @Override
                    public void run(FlowTrigger trigger, Map data) {
                        espec = new ExportSpec();
                        espec.setInstallPath(snapshotPath);
                        espec.setClientMnIp(getBsMnIp(msg.getBackupStorageUuid()));
                        espec.setClientQualifiedName(getClientQualifiedName(msg.getBackupStorageUuid(), exportProtocol));
                        controller.export(espec, VolumeProtocol.valueOf(exportProtocol), new ReturnValueCompletion<RemoteTarget>(trigger) {
                            @Override
                            public void success(RemoteTarget returnValue) {
                                remoteTarget = returnValue;
                                trigger.next();
                            }

                            @Override
                            public void fail(ErrorCode errorCode) {
                                trigger.fail(errorCode);
                            }
                        });
                    }

                    @Override
                    public void rollback(FlowRollback trigger, Map data) {
                        if (espec == null) {
                            trigger.rollback();
                            return;
                        }

                        controller.unexport(espec, remoteTarget, VolumeProtocol.valueOf(exportProtocol), new Completion(trigger) {
                            @Override
                            public void success() {
                                trigger.rollback();
                            }

                            @Override
                            public void fail(ErrorCode errorCode) {
                                trigger.rollback();
                            }
                        });

                    }
                });

                flow(new NoRollbackFlow() {
                    String __name__ = "import-image";

                    @Override
                    public void run(FlowTrigger trigger, Map data) {
                        DownloadImageFromRemoteTargetMsg umsg = new DownloadImageFromRemoteTargetMsg();
                        umsg.setBackupStorageUuid(msg.getBackupStorageUuid());
                        umsg.setImage(msg.getImageInventory());
                        umsg.setRemoteTargetUrl(remoteTarget.getResourceURI());
                        bus.makeTargetServiceIdByResourceUuid(umsg, BackupStorageConstant.SERVICE_ID, msg.getBackupStorageUuid());
                        bus.send(umsg, new CloudBusCallBack(trigger) {
                            @Override
                            public void run(MessageReply reply) {
                                if (!reply.isSuccess()) {
                                    trigger.fail(reply.getError());
                                } else {
                                    DownloadImageFromRemoteTargetReply r = reply.castReply();
                                    bsInstallPath = r.getInstallPath();
                                    templateSize = r.getSize();
                                    actualFormat = r.getFormat();
                                    trigger.next();
                                }
                            }
                        });
                    }
                });

                flow(new NoRollbackFlow() {
                    String __name__ = "unexport-image";

                    @Override
                    public void run(FlowTrigger trigger, Map data) {
                        controller.unexport(espec, remoteTarget, VolumeProtocol.valueOf(exportProtocol), new Completion(trigger) {
                            @Override
                            public void success() {
                                // prevent to rollback again.
                                espec = null;
                                trigger.next();
                            }

                            @Override
                            public void fail(ErrorCode errorCode) {
                                trigger.next();
                            }
                        });
                    }
                });

                done(new FlowDoneHandler(msg) {
                    @Override
                    public void handle(Map data) {
                        reply.setTemplateBackupStorageInstallPath(bsInstallPath);
                        reply.setFormat(actualFormat);
                        reply.setActualSize(templateSize);
                        bus.reply(msg, reply);
                    }
                });

                error(new FlowErrorHandler(msg) {
                    @Override
                    public void handle(ErrorCode errCode, Map data) {
                        reply.setError(errCode);
                        bus.reply(msg, reply);
                    }
                });
            }
        }).start();
    }

    // TODO, hardcode
    private String getClientQualifiedName(String bsUuid, String protocol) {
        if (VolumeProtocol.iSCSI.name().equals(protocol)) {
            return BackupStorageSystemTags.ISCSI_INITIATOR_NAME.getTokenByResourceUuid(bsUuid, BackupStorageVO.class, BackupStorageSystemTags.ISCSI_INITIATOR_NAME_TOKEN);
        }

        return null;
    }

    private String getBsMnIp(String bsUuid) {
        GetBackupStorageManagerHostnameMsg msg = new GetBackupStorageManagerHostnameMsg();
        msg.setUuid(bsUuid);
        bus.makeLocalServiceId(msg, BackupStorageConstant.SERVICE_ID);
        MessageReply reply = bus.call(msg);
        if (!reply.isSuccess()) {
            throw new OperationFailureException(reply.getError());
        }
        return ((GetBackupStorageManagerHostnameReply) reply).getHostname();
    }

    @Override
    protected void handle(DownloadDataVolumeToPrimaryStorageMsg msg) {
        DownloadDataVolumeToPrimaryStorageReply reply = new DownloadDataVolumeToPrimaryStorageReply();
        CreateVolumeSpec spec = new CreateVolumeSpec();
        spec.setAllocatedUrl(msg.getAllocatedInstallUrl());
        spec.setName(buildVolumeName(msg.getVolumeUuid()));
        spec.setUuid(msg.getVolumeUuid());
        boolean encrypted = VolumeSystemTags.ENCRYPTED.hasTag(msg.getVolumeUuid());
        ReturnValueCompletion<VolumeStats> completion = new ReturnValueCompletion<VolumeStats>(msg) {
            @Override
            public void success(VolumeStats returnValue) {
                reply.setInstallPath(returnValue.getInstallPath());
                reply.setFormat(returnValue.getFormat());
                reply.setProtocol(externalVO.getDefaultProtocol());
                if (encrypted) {
                    reply.setSize(returnValue.getSize());
                    reply.setActualSize(returnValue.getActualSize());
                }
                bus.reply(msg, reply);
            }

            @Override
            public void fail(ErrorCode errorCode) {
                reply.setError(errorCode);
                bus.reply(msg, reply);
            }
        };
        downloadDataVolume(msg, spec, completion);
    }

    private void downloadDataVolume(DownloadDataVolumeToPrimaryStorageMsg msg, CreateVolumeSpec spec,
                                      ReturnValueCompletion<VolumeStats> completion) {
        if (!VolumeSystemTags.ENCRYPTED.hasTag(msg.getVolumeUuid())) {
            downloadImageTo(msg.getImage(), spec, VolumeVO.class.getSimpleName(), completion);
            return;
        }

        ImageInventory image = msg.getImage();
        spec.setSize(image.getSize());
        if (isEncryptedImage(image.getUuid())) {
            populateEncryptedVolume(spec, externalVO.getDefaultProtocol(), msg.getHostUuid(), image, null, completion);
            return;
        }
        downloadImageCache(image.getUuid(), spec.getAllocatedUrl(), new ReturnValueCompletion<ImageCacheInventory>(completion) {
            @Override
            public void success(ImageCacheInventory cache) {
                populateEncryptedVolume(spec, externalVO.getDefaultProtocol(), msg.getHostUuid(), image,
                        ImageCacheUtil.getImageCachePath(cache), completion);
            }

            @Override
            public void fail(ErrorCode error) {
                completion.fail(error);
            }
        });
    }

    private void downloadImageCache(String imageUuid, String allocatedUrl, ReturnValueCompletion<ImageCacheInventory> completion) {
        thdf.chainSubmit(new ChainTask(completion) {
            @Override
            public String getSyncSignature() {
                return String.format("download-image-cache-%s-to-%s", imageUuid, self.getUuid());
            }

            @Override
            public void run(SyncTaskChain chain) {
                doDownloadImageCache(imageUuid, allocatedUrl, new ReturnValueCompletion<ImageCacheInventory>(chain) {
                    @Override
                    public void success(ImageCacheInventory returnValue) {
                        completion.success(returnValue);
                        chain.next();
                    }

                    @Override
                    public void fail(ErrorCode errorCode) {
                        completion.fail(errorCode);
                        chain.next();
                    }
                });
            }

            @Override
            public String getName() {
                return getSyncSignature();
            }
        });
    }

    private void doDownloadImageCache(String imageUuid, String allocatedUrl, ReturnValueCompletion<ImageCacheInventory> completion) {
        List<ImageCacheVO> caches = Q.New(ImageCacheVO.class)
                .eq(ImageCacheVO_.primaryStorageUuid, self.getUuid())
                .eq(ImageCacheVO_.imageUuid, imageUuid)
                .list();

        if (!controller.reportCapabilities().isSupportMultiSpace() && !caches.isEmpty()) {
            // TODO check exists in ps
            completion.success(caches.get(0).toInventory());
            return;
        }

        for (ImageCacheVO cache : caches) {
            ImageCacheInventory inv = cache.toInventory();
            // TODO: suppose that path always starts with allocatedUrl
            if (allocatedUrl != null && ImageCacheUtil.getImageCachePath(inv).startsWith(allocatedUrl)) {
                completion.success(inv);
                return;
            }
        }

        ImageVO ivo = dbf.findByUuid(imageUuid, ImageVO.class);
        if (ivo == null) {
            completion.fail(operr(ORG_ZSTACK_IMAGE_10025,
                    "cannot download image [%s] because it has been deleted and no image cache matches the target storage space",
                    imageUuid));
            return;
        }

        ImageInventory image = ImageInventory.valueOf(ivo);
        CreateVolumeSpec spec = new CreateVolumeSpec();
        spec.setUuid(imageUuid);
        spec.setName(buildImageName(imageUuid));
        spec.setAllocatedUrl(allocatedUrl);
        downloadImageTo(image, spec, ImageCacheVO.class.getSimpleName(), new ReturnValueCompletion<VolumeStats>(completion) {
            @Override
            public void success(VolumeStats volStats) {
                ImageCacheVO cache = new ImageCacheVO();
                if (image.getMd5Sum() == null) {
                    cache.setMd5sum("not calculated");
                } else {
                    cache.setMd5sum(image.getMd5Sum());
                }
                cache.setImageUuid(image.getUuid());
                cache.setMediaType(ImageConstant.ImageMediaType.valueOf(image.getMediaType()));
                cache.setInstallUrl(volStats.getInstallPath());
                // zbs report size in 20~30s interval, so we can't use volStats.getActualSize(),
                // Currently, all external storages are thinly provisioned. For now,
                // we will use the actual size of the image.
                cache.setSize(image.getActualSize());
                cache.setPrimaryStorageUuid(self.getUuid());
                dbf.persist(cache);
                completion.success(ImageCacheInventory.valueOf(cache));
            }

            @Override
            public void fail(ErrorCode errorCode) {
                completion.fail(errorCode);
            }
        });
    }

    private void downloadImageTo(ImageInventory image, CreateVolumeSpec spec, String targetClz,
                                   ReturnValueCompletion<VolumeStats> completion) {
        if (isEncryptedImage(image.getUuid())) {
            completion.fail(encryptedImageError(image.getUuid()));
            return;
        }
        FlowChain chain = FlowChainBuilder.newShareFlowChain();
        chain.setName(String.format("download-image-%s-to-%s", image.getUuid(), spec.getName()));
        chain.then(new ShareFlow() {
            RemoteTarget remoteTarget;
            ExportSpec espec;
            VolumeStats volume;

            final String bsUuid = image.getBackupStorageRefs().get(0).getBackupStorageUuid();
            final String exportProtocol = controller.reportCapabilities().getDefaultImageExportProtocol() != null
                    ? controller.reportCapabilities().getDefaultImageExportProtocol().toString()
                    : rcf.getResourceConfigValue(ExternalPrimaryStorageGlobalConfig.IMAGE_EXPORT_PROTOCOL, self.getUuid(), String.class);
            @Override
            public void setup() {
                flow(new Flow() {
                    String __name__ = "create-volume";

                    @Override
                    public void run(FlowTrigger trigger, Map data) {
                        spec.setSize(Long.max(image.getActualSize(), image.getSize()));
                        controller.createVolume(spec, new ReturnValueCompletion<VolumeStats>(trigger) {
                            @Override
                            public void success(VolumeStats stats) {
                                volume = stats;
                                trigger.next();
                            }

                            @Override
                            public void fail(ErrorCode errorCode) {
                                trigger.fail(errorCode);
                            }
                        });
                    }

                    @Override
                    public void rollback(FlowRollback trigger, Map data) {
                        if (volume == null) {
                            trigger.rollback();
                            return;
                        }
                        directDeleteBits(volume.getInstallPath(), new Completion(trigger) {
                            @Override
                            public void success() {
                                trigger.rollback();
                            }

                            @Override
                            public void fail(ErrorCode errorCode) {
                                trigger.rollback();
                            }
                        });
                    }
                });
                flow(new Flow() {
                    String __name__ = "export-volume";

                    @Override
                    public void run(FlowTrigger trigger, Map data) {
                        espec = new ExportSpec();
                        espec.setInstallPath(volume.getInstallPath());
                        espec.setClientMnIp(getBsMnIp(bsUuid));
                        espec.setClientQualifiedName(getClientQualifiedName(bsUuid, exportProtocol));
                        controller.export(espec, VolumeProtocol.valueOf(exportProtocol), new ReturnValueCompletion<RemoteTarget>(trigger) {
                            @Override
                            public void success(RemoteTarget returnValue) {
                                remoteTarget = returnValue;
                                trigger.next();
                            }

                            @Override
                            public void fail(ErrorCode errorCode) {
                                trigger.fail(errorCode);
                            }
                        });
                    }

                    @Override
                    public void rollback(FlowRollback trigger, Map data) {
                        if (espec == null) {
                            trigger.rollback();
                            return;
                        }

                        controller.unexport(espec, remoteTarget, VolumeProtocol.valueOf(exportProtocol), new Completion(trigger) {
                            @Override
                            public void success() {
                                trigger.rollback();
                            }

                            @Override
                            public void fail(ErrorCode errorCode) {
                                trigger.rollback();
                            }
                        });

                    }
                });

                flow(new NoRollbackFlow() {
                    String __name__ = "download-image";

                    @Override
                    public void run(FlowTrigger trigger, Map data) {
                        UploadImageToRemoteTargetMsg dmsg = new UploadImageToRemoteTargetMsg();
                        dmsg.setBackupStorageUuid(bsUuid);
                        dmsg.setImage(image);
                        dmsg.setRemoteTargetUrl(remoteTarget.getResourceURI());
                        // TODO hardcode
                        dmsg.setFormat(controller.reportCapabilities().getSupportedImageFormats().get(0));
                        bus.makeTargetServiceIdByResourceUuid(dmsg, BackupStorageConstant.SERVICE_ID, bsUuid);
                        bus.send(dmsg, new CloudBusCallBack(trigger) {
                            @Override
                            public void run(MessageReply reply) {
                                if (!reply.isSuccess()) {
                                    trigger.fail(reply.getError());
                                } else {
                                    trigger.next();
                                }
                            }
                        });
                    }
                });

                flow(new NoRollbackFlow() {
                    String __name__ = "unexport-volume";

                    @Override
                    public void run(FlowTrigger trigger, Map data) {
                        controller.unexport(espec, remoteTarget, VolumeProtocol.valueOf(exportProtocol), new Completion(trigger) {
                            @Override
                            public void success() {
                                // prevent to rollback again.
                                espec = null;
                                trigger.next();
                            }

                            @Override
                            public void fail(ErrorCode errorCode) {
                                trigger.next();
                            }
                        });
                    }
                });

                flow(new NoRollbackFlow() {
                    String __name__ = "create-snapshot-if-needed";

                    @Override
                    public boolean skip(Map data) {
                        return !targetClz.equals(ImageCacheVO.class.getSimpleName())
                                || controller.reportCapabilities().isSupportCloneFromVolume()
                                || (ImageConstant.ImageMediaType.ISO.toString().equals(image.getMediaType())
                                    && !controller.reportCapabilities().isSupportExportVolumeSnapshot());
                    }

                    @Override
                    public void run(FlowTrigger trigger, Map data) {
                        CreateVolumeSnapshotSpec sspec = new CreateVolumeSnapshotSpec();
                        sspec.setVolumeInstallPath(volume.getInstallPath());
                        sspec.setName(buildSnapshotName(spec.getUuid()));
                        controller.createSnapshot(sspec, new ReturnValueCompletion<VolumeSnapshotStats>(trigger) {
                            @Override
                            public void success(VolumeSnapshotStats returnValue) {
                                volume.setInstallPath(returnValue.getInstallPath());
                                trigger.next();
                            }

                            @Override
                            public void fail(ErrorCode errorCode) {
                                trigger.fail(errorCode);
                            }
                        });
                    }
                });

                done(new FlowDoneHandler(completion) {
                    @Override
                    public void handle(Map data) {
                        completion.success(volume);
                    }
                });

                error(new FlowErrorHandler(completion) {
                    @Override
                    public void handle(ErrorCode errCode, Map data) {
                        completion.fail(errCode);
                    }
                });
            }
        }).start();
    }

    @Override
    protected void handle(GetInstallPathForDataVolumeDownloadMsg msg) {
        GetInstallPathForDataVolumeDownloadReply reply = new GetInstallPathForDataVolumeDownloadReply();

        AllocateSpaceSpec aspec = new AllocateSpaceSpec();
        aspec.setSize(msg.getImage().getSize());
        aspec.setPurpose(PrimaryStorageAllocationPurpose.CreateDataVolume);
        aspec.setRequiredUrl(msg.getAllocatedInstallUrl());

        String installPath = controller.allocateSpace(aspec);
        reply.setInstallPath(installPath);
        bus.reply(msg, reply);
    }

    protected void handle(GetVolumeBackingChainFromPrimaryStorageMsg msg) {
        GetVolumeBackingChainFromPrimaryStorageReply r = new GetVolumeBackingChainFromPrimaryStorageReply();
        new While<>(msg.getRootInstallPaths()).each((installPath, compl) -> {
            getParentChain(installPath, new ArrayList<>(), new ReturnValueCompletion<List<VolumeStats>>(compl) {
                @Override
                public void success(List<VolumeStats> chains) {
                    long tsize = 0;
                    List<String> chainPaths = new ArrayList<>();
                    for (VolumeStats stats : chains) {
                        tsize += stats.getActualSize();
                        chainPaths.add(stats.getInstallPath());
                    }

                    r.putBackingChainInstallPath(installPath, chainPaths);
                    r.putBackingChainSize(installPath, tsize);
                    compl.done();
                }

                @Override
                public void fail(ErrorCode errorCode) {
                    compl.addError(errorCode);
                    compl.allDone();
                }
            });
        }).run(new WhileDoneCompletion(msg) {
            @Override
            public void done(ErrorCodeList errorCodeList) {
                if (!errorCodeList.getCauses().isEmpty()) {
                    r.setError(errorCodeList.getCauses().get(0));
                }
                bus.reply(msg, r);
            }
        });
    }

    private void getParentChain(String installPath, List<VolumeStats> chains, ReturnValueCompletion<List<VolumeStats>> completion) {
        controller.stats(installPath, new ReturnValueCompletion<VolumeStats>(completion) {
            @Override
            public void success(VolumeStats stats) {
                chains.add(stats);
                if (stats.getParentUri() == null) {
                    chains.remove(0);  // do not contain self
                    completion.success(chains);
                    return;
                }

                getParentChain(stats.getParentUri(), chains, completion);
            }

            @Override
            public void fail(ErrorCode errorCode) {
                completion.fail(errorCode);
            }
        });
    }

    protected void handle(DeleteVolumeChainOnPrimaryStorageMsg msg) {
        DeleteVolumeChainOnPrimaryStorageReply reply = new DeleteVolumeChainOnPrimaryStorageReply();
        new While<>(msg.getInstallPaths()).each((installPath, compl) -> {
            // TODO use trash instead, make sure only one snapshot for link clone.
            controller.deleteVolumeAndSnapshot(installPath, new Completion(compl) {
                @Override
                public void success() {
                    compl.done();
                }

                @Override
                public void fail(ErrorCode errorCode) {
                    compl.addError(errorCode);
                    compl.allDone();
                }
            });
        }).run(new WhileDoneCompletion(msg) {
            @Override
            public void done(ErrorCodeList errorCodeList) {
                if (!errorCodeList.getCauses().isEmpty()) {
                    reply.setError(errorCodeList.getCauses().get(0));
                    bus.reply(msg, reply);
                } else {
                    bus.reply(msg, reply);
                }
            }
        });
    }

    @Override
    protected void handle(DeleteVolumeBitsOnPrimaryStorageMsg msg) {
        String protocol = null;
        if (msg.isFromRecycle() && (TEMPORARY_VOLUME_BITS.equals(msg.getBitsType()) || "VolumePopulateSpec".equals(msg.getBitsType()))) {
            deleteTemporaryVolume(msg);
            return;
        }
        boolean force = false;
        if (VolumeVO.class.getSimpleName().equals(msg.getBitsType()) && msg.getBitsUuid() != null) {
            VolumeVO volume = Q.New(VolumeVO.class).eq(VolumeVO_.uuid, msg.getBitsUuid()).find();
            if (volume != null) {
                protocol = volume.getProtocol();
            }

             // FIXME(shenjin) remove it
            if (volume != null && VolumeType.Root.equals(volume.getType()) && VolumeProtocol.iSCSI.toString().equals(protocol)) {
                force = true;
            }
        }

        trashVolume(msg.getInstallPath(), protocol, force, deleteBitsCompletion(msg));
    }

    private void deleteTemporaryVolume(DeleteVolumeBitsOnPrimaryStorageMsg msg) {
        controller.deleteVolume(msg.getInstallPath(), deleteBitsCompletion(msg));
    }

    private Completion deleteBitsCompletion(DeleteVolumeBitsOnPrimaryStorageMsg msg) {
        return new Completion(msg) {
            @Override
            public void success() {
                DeleteVolumeBitsOnPrimaryStorageReply reply = new DeleteVolumeBitsOnPrimaryStorageReply();
                bus.reply(msg, reply);
            }

            @Override
            public void fail(ErrorCode errorCode) {
                DeleteVolumeBitsOnPrimaryStorageReply reply = new DeleteVolumeBitsOnPrimaryStorageReply();
                reply.setError(errorCode);
                bus.reply(msg, reply);
            }
        };
    }

    @Override
    protected void handle(DeleteVolumeOnPrimaryStorageMsg msg) {
        BlockVolumeVO blockVolumeVO = Q.New(BlockVolumeVO.class)
                .eq(BlockVolumeVO_.uuid, msg.getVolume().getUuid()).find();
        if (blockVolumeVO != null) {
            BlockExternalPrimaryStorageBackend backend = getBlockBackend(blockVolumeVO.getVendor());
            backend.handle(msg);
            return;
        }
        DeleteVolumeOnPrimaryStorageReply reply = new DeleteVolumeOnPrimaryStorageReply();
        boolean force = VolumeType.Root.toString().equals(msg.getVolume().getType()) &&
                VolumeProtocol.iSCSI.toString().equals(msg.getVolume().getProtocol());
        trashVolume(msg.getVolume().getInstallPath(), msg.getVolume().getProtocol(), force, new Completion(msg) {
            @Override
            public void success() {
                if (controller.reportCapabilities().isSupportMultiSpace()) {
                    ExternalPrimaryStorageSpaceCapacityHelper helper = new ExternalPrimaryStorageSpaceCapacityHelper(self.getUuid(), controller.getIdentity());
                    helper.releaseAvailableCapWithRatio(msg.getVolume().getInstallPath(), msg.getVolume().getSize());
                }

                bus.reply(msg, reply);
            }

            @Override
            public void fail(ErrorCode errorCode) {
                reply.setError(errorCode);
                bus.reply(msg, reply);
            }
        });
    }

    @Override
    protected void handle(DeleteBitsOnPrimaryStorageMsg msg) {
        // only consider volume bits because Deprecated, will be removed in future
        trashVolume(msg.getInstallPath(), null, false, new Completion(msg) {
            @Override
            public void success() {
                DeleteBitsOnPrimaryStorageReply reply = new DeleteBitsOnPrimaryStorageReply();
                bus.reply(msg, reply);
            }

            @Override
            public void fail(ErrorCode errorCode) {
                DeleteBitsOnPrimaryStorageReply reply = new DeleteBitsOnPrimaryStorageReply();
                reply.setError(errorCode);
                bus.reply(msg, reply);
            }
        });
    }

    protected void handle(DeleteImageCacheOnPrimaryStorageMsg msg) {
        DeleteImageCacheOnPrimaryStorageReply reply = new DeleteImageCacheOnPrimaryStorageReply();
        // TODO deactivate first
        controller.deleteVolumeAndSnapshot(msg.getInstallPath(), new Completion(msg) {
            @Override
            public void success() {
                bus.reply(msg, reply);
            }

            @Override
            public void fail(ErrorCode errorCode) {
                reply.setError(errorCode);
                bus.reply(msg, reply);
            }
        });
    }

    @Override
    protected void handle(DownloadIsoToPrimaryStorageMsg msg) {
        DownloadIsoToPrimaryStorageReply reply = new DownloadIsoToPrimaryStorageReply();
        String urlTag = msg.getSystemTag(ExternalPrimaryStorageSystemTags.REQUIRED_INSTALL_URL::isMatch);
        String allocatedUrl = urlTag == null ? null :
                ExternalPrimaryStorageSystemTags.REQUIRED_INSTALL_URL.getTokenByTag(urlTag,
                        ExternalPrimaryStorageSystemTags.REQUIRED_INSTALL_URL_TOKEN);

        downloadImageCache(msg.getIsoSpec().getInventory().getUuid(), allocatedUrl, new ReturnValueCompletion<ImageCacheInventory>(msg) {
            @Override
            public void success(ImageCacheInventory cache) {
                String isoProtocol = controller.reportCapabilities().getDefaultIsoActiveProtocol() != null
                        ? controller.reportCapabilities().getDefaultIsoActiveProtocol().toString()
                        : ExternalPrimaryStorageGlobalConfig.IMAGE_EXPORT_PROTOCOL.value(String.class);

                HostInventory host = HostInventory.valueOf(dbf.findByUuid(msg.getDestHostUuid(), HostVO.class));
                node.activate(BaseVolumeInfo.valueOf(cache, isoProtocol), host, true, new ReturnValueCompletion<ActiveVolumeTO>(msg) {
                    @Override
                    public void success(ActiveVolumeTO returnValue) {
                        reply.setInstallPath(cache.getInstallUrl());
                        reply.setProtocol(isoProtocol);
                        bus.reply(msg, reply);
                    }

                    @Override
                    public void fail(ErrorCode errorCode) {
                        reply.setError(errorCode);
                        bus.reply(msg, reply);
                    }
                });
            }

            @Override
            public void fail(ErrorCode errorCode) {
                reply.setError(errorCode);
                bus.reply(msg, reply);
            }
        });
    }

    @Override
    protected void handle(DeleteIsoFromPrimaryStorageMsg msg) {
        // The ISO is in the image cache, no need to delete it
        bus.reply(msg, new DeleteIsoFromPrimaryStorageReply());
    }

    @Override
    protected void handle(AskVolumeSnapshotCapabilityMsg msg) {
        AskVolumeSnapshotCapabilityReply reply = new AskVolumeSnapshotCapabilityReply();
        reply.setCapability(controller.reportCapabilities().getSnapshotCapability());
        bus.reply(msg, reply);
    }

    @Override
    protected void handle(SyncVolumeSizeOnPrimaryStorageMsg msg) {
        SyncVolumeSizeOnPrimaryStorageReply reply = new SyncVolumeSizeOnPrimaryStorageReply();
        controller.stats(msg.getInstallPath(), new ReturnValueCompletion<VolumeStats>(msg) {
            @Override
            public void success(VolumeStats stats) {
                reply.setActualSize(stats.getActualSize());
                reply.setSize(logicalVolumeSize(msg.getVolumeUuid(), stats.getSize()));
                bus.reply(msg, reply);
            }

            @Override
            public void fail(ErrorCode errorCode) {
                reply.setError(errorCode);
                bus.reply(msg, reply);
            }
        });
    }

    @Override
    protected void handle(EstimateVolumeTemplateSizeOnPrimaryStorageMsg msg) {
        EstimateVolumeTemplateSizeOnPrimaryStorageReply reply = new EstimateVolumeTemplateSizeOnPrimaryStorageReply();
        controller.stats(msg.getInstallPath(), new ReturnValueCompletion<VolumeStats>(msg) {
            @Override
            public void success(VolumeStats stats) {
                reply.setActualSize(stats.getActualSize());
                reply.setSize(logicalVolumeSize(msg.getVolumeUuid(), stats.getSize()));
                bus.reply(msg, reply);
            }

            @Override
            public void fail(ErrorCode errorCode) {
                reply.setError(errorCode);
                bus.reply(msg, reply);
            }
        });
    }

    @Override
    protected void handle(BatchSyncVolumeSizeOnPrimaryStorageMsg msg) {
        BatchSyncVolumeSizeOnPrimaryStorageReply reply = new BatchSyncVolumeSizeOnPrimaryStorageReply();

        Map<String, String> installPathToUuids = msg.getVolumeUuidInstallPaths().entrySet().stream().collect(Collectors.toMap(
                Map.Entry::getValue, Map.Entry::getKey, (k1, k2) -> k1
        ));
        controller.batchStats(msg.getVolumeUuidInstallPaths().values(), new ReturnValueCompletion<List<VolumeStats>>(msg) {
            @Override
            public void success(List<VolumeStats> stats) {
                Map<String, Long> actualSizeByUuids = stats.stream().collect(Collectors.toMap(
                        s -> installPathToUuids.get(s.getInstallPath()), VolumeStats::getActualSize, (k1, k2) -> k1
                ));
                reply.setActualSizes(actualSizeByUuids);
                bus.reply(msg, reply);
            }

            @Override
            public void fail(ErrorCode errorCode) {
                reply.setError(errorCode);
                bus.reply(msg, reply);
            }
        });
    }

    @Override
    protected void handle(MergeVolumeSnapshotOnPrimaryStorageMsg msg) {
        MergeVolumeSnapshotOnPrimaryStorageReply reply = new MergeVolumeSnapshotOnPrimaryStorageReply();
        controller.deleteSnapshot(msg.getFrom().getPrimaryStorageInstallPath(), new Completion(msg) {
            @Override
            public void success() {
                bus.reply(msg, reply);
            }

            @Override
            public void fail(ErrorCode errorCode) {
                reply.setError(errorCode);
                bus.reply(msg, reply);
            }
        });
    }

    @Override
    protected void handle(FlattenVolumeOnPrimaryStorageMsg msg) {
        FlattenVolumeOnPrimaryStorageReply reply = new FlattenVolumeOnPrimaryStorageReply();
        controller.flattenVolume(msg.getVolume().getInstallPath(), new ReturnValueCompletion<VolumeStats>(msg) {
            @Override
            public void success(VolumeStats stats) {
                reply.setActualSize(stats.getActualSize());
                reply.setSize(logicalVolumeSize(msg.getVolume().getUuid(), stats.getSize()));
                bus.reply(msg, reply);
            }

            @Override
            public void fail(ErrorCode errorCode) {
                reply.setError(errorCode);
                bus.reply(msg, reply);
            }
        });
    }

    @Override
    protected void handle(DeleteSnapshotOnPrimaryStorageMsg msg) {
        BlockVolumeVO blockVolumeVO = Q.New(BlockVolumeVO.class)
                .eq(BlockVolumeVO_.uuid, msg.getSnapshot().getVolumeUuid()).find();
        if (blockVolumeVO != null) {
            BlockExternalPrimaryStorageBackend backend = getBlockBackend(blockVolumeVO.getVendor());
            backend.handle(msg);
            return;
        }
        DeleteSnapshotOnPrimaryStorageReply reply = new DeleteSnapshotOnPrimaryStorageReply();
        controller.deleteSnapshot(msg.getSnapshot().getPrimaryStorageInstallPath(), new Completion(msg) {
            @Override
            public void success() {
                if (controller.reportCapabilities().isSupportMultiSpace()) {
                    ExternalPrimaryStorageSpaceCapacityHelper helper = new ExternalPrimaryStorageSpaceCapacityHelper(self.getUuid(), controller.getIdentity());
                    helper.releaseAvailableCapacity(msg.getSnapshot().getPrimaryStorageInstallPath(), msg.getSnapshot().getSize());
                }

                bus.reply(msg, reply);
            }

            @Override
            public void fail(ErrorCode errorCode) {
                reply.setError(errorCode);
                bus.reply(msg, reply);
            }
        });
    }

    @Override
    protected void handle(RevertVolumeFromSnapshotOnPrimaryStorageMsg msg) {
        RevertVolumeFromSnapshotOnPrimaryStorageReply reply = new RevertVolumeFromSnapshotOnPrimaryStorageReply();
        controller.revertVolumeSnapshot(msg.getSnapshot().getPrimaryStorageInstallPath(), new ReturnValueCompletion<VolumeStats>(msg) {
            @Override
            public void success(VolumeStats stats) {
                reply.setNewVolumeInstallPath(stats.getInstallPath());
                reply.setSize(logicalSnapshotSize(msg.getSnapshot(), stats.getSize()));
                bus.reply(msg, reply);
            }

            @Override
            public void fail(ErrorCode errorCode) {
                reply.setError(errorCode);
                bus.reply(msg, reply);
            }
        });
    }

    @Override
    protected void handle(ReInitRootVolumeFromTemplateOnPrimaryStorageMsg msg) {
        final ReInitRootVolumeFromTemplateOnPrimaryStorageReply reply = new ReInitRootVolumeFromTemplateOnPrimaryStorageReply();
        VolumeInventory volume = msg.getVolume();
        boolean encrypted = VolumeSystemTags.ENCRYPTED.hasTag(volume.getUuid());
        boolean encryptedImage = isEncryptedImage(volume.getRootImageUuid());
        if (encryptedImage && !encrypted) {
            reply.setError(encryptedImageError(volume.getRootImageUuid()));
            bus.reply(msg, reply);
            return;
        }
        ImageVO image = encrypted ? dbf.findByUuid(volume.getRootImageUuid(), ImageVO.class) : null;
        if (encrypted && image == null) {
            reply.setError(operr(ORG_ZSTACK_CRYPTO_VOLUME_10053, "cannot reset volume[uuid:%s] without image[uuid:%s]",
                    volume.getUuid(), volume.getRootImageUuid()));
            bus.reply(msg, reply);
            return;
        }

        final FlowChain chain = FlowChainBuilder.newShareFlowChain();
        chain.setName(String.format("reimage-vm-root-volume-%s", msg.getVolume().getUuid()));
        chain.then(new ShareFlow() {
            String volumePath;
            String installUrl;

            @Override
            public void setup() {
                flow(new NoRollbackFlow() {
                    String __name__ = "download-image-to-cache";

                    @Override
                    public boolean skip(Map data) {
                        return encryptedImage;
                    }

                    @Override
                    public void run(final FlowTrigger trigger, Map data) {
                        downloadImageCache(msg.getVolume().getRootImageUuid(), msg.getAllocatedInstallUrl(), new ReturnValueCompletion<ImageCacheInventory>(trigger) {
                            @Override
                            public void success(ImageCacheInventory returnValue) {
                                installUrl = ImageCacheUtil.getImageCachePath(returnValue);
                                trigger.next();
                            }

                            @Override
                            public void fail(ErrorCode errorCode) {
                                trigger.fail(errorCode);
                            }
                        });
                    }
                });

                flow(new NoRollbackFlow() {
                    String __name__ = "clone-image";

                    @Override
                    public void run(final FlowTrigger trigger, Map data) {
                        CreateVolumeSpec spec = new CreateVolumeSpec();
                        spec.setName(buildReimageVolumeName(msg.getVolume().getUuid()));
                        spec.setUuid(msg.getVolume().getUuid());
                        spec.setSize(encrypted ? msg.getOriginSize() : volume.getSize());
                        ReturnValueCompletion<VolumeStats> completion = new ReturnValueCompletion<VolumeStats>(trigger) {
                            @Override
                            public void success(VolumeStats returnValue) {
                                volumePath = returnValue.getInstallPath();
                                trigger.next();
                            }

                            @Override
                            public void fail(ErrorCode errorCode) {
                                trigger.fail(errorCode);
                            }
                        };
                        if (!encrypted) {
                            controller.cloneVolume(installUrl, spec, completion);
                        } else {
                            spec.setAllocatedUrl(msg.getAllocatedInstallUrl());
                            String protocol = StringUtils.defaultIfEmpty(msg.getVolume().getProtocol(), getDefaultVolumeProtocol());
                            populateEncryptedVolume(spec, protocol, null, ImageInventory.valueOf(image), installUrl, completion);
                        }
                    }
                });

                flow(new NoRollbackFlow() {
                    final String __name__ = "delete-origin-root-volume-which-has-no-snapshot";

                    @Override
                    public boolean skip(Map data) {
                        return controller.reportCapabilities().getSnapshotCapability()
                                .getPlacementType() != VolumeSnapshotCapability.VolumeSnapshotPlacementType.INTERNAL;
                    }

                    @Override
                    public void run(FlowTrigger trigger, Map data) {
                        boolean hasSnapshot = Q.New(VolumeSnapshotVO.class)
                                .eq(VolumeSnapshotVO_.volumeUuid, msg.getVolume().getUuid())
                                .like(VolumeSnapshotVO_.primaryStorageInstallPath, String.format("%s%%", msg.getVolume().getInstallPath()))
                                .isExists();
                        if (encrypted && !hasSnapshot) {
                            reply.setInstallPathToGc(volume.getInstallPath());
                        } else if (!hasSnapshot) {
                            trashVolume(msg.getVolume().getInstallPath(), msg.getVolume().getProtocol(), false, new Completion(trigger) {
                                @Override
                                public void success() {
                                    trigger.next();
                                }

                                @Override
                                public void fail(ErrorCode errorCode) {
                                    logger.warn(String.format("failed to delete volume[uuid:%s, path:%s] on primary storage[uuid:%s], %s",
                                            msg.getVolume().getUuid(), msg.getVolume().getInstallPath(), self.getUuid(), errorCode));
                                    trigger.next();
                                }
                            });
                            return;
                        } else {
                            trash.createTrash(TrashType.ReimageVolume, false, msg.getVolume());
                        }
                        trigger.next();
                    }
                });

                done(new FlowDoneHandler(msg) {
                    @Override
                    public void handle(Map data) {
                        reply.setNewVolumeInstallPath(volumePath);
                        bus.reply(msg, reply);
                    }
                });

                error(new FlowErrorHandler(msg) {
                    @Override
                    public void handle(ErrorCode errCode, Map data) {
                        reply.setError(errCode);
                        bus.reply(msg, reply);
                    }
                });
            }
        }).start();
    }

    @Override
    protected void handle(ReInitDataVolumeOnPrimaryStorageMsg msg) {
        bus.dealWithUnknownMessage(msg);
    }


    @Override
    protected void handle(AskInstallPathForNewSnapshotMsg msg) {
        AskInstallPathForNewSnapshotReply reply = new AskInstallPathForNewSnapshotReply();
        bus.reply(msg, reply);
    }

    @Override
    protected void handle(GetOwningVolumePathFromInternalSnapshotMsg msg) {
        GetOwningVolumePathFromInternalSnapshotReply reply = new GetOwningVolumePathFromInternalSnapshotReply();
        if (msg.getSnapshotPaths() != null) {
            VolumeSnapshotCapability scap = controller.reportCapabilities().getSnapshotCapability();
            if (scap.getPlacementType() == VolumeSnapshotCapability.VolumeSnapshotPlacementType.INTERNAL) {
                Pattern pattern = Pattern.compile(scap.getVolumePathFromInternalSnapshotRegex());
                for (String snapshotPath : msg.getSnapshotPaths()) {
                    Matcher matcher = pattern.matcher(snapshotPath);
                    if (matcher.find()) {
                        String volumePath = matcher.group();
                        reply.putOwningVolumePath(snapshotPath, volumePath);
                    } else {
                        reply.setError(operr(ORG_ZSTACK_STORAGE_ADDON_PRIMARY_10012, "cannot find owning volume path from internal snapshot path[%s], " +
                                "because the regex[%s] does not match the snapshot path", snapshotPath, scap.getVolumePathFromInternalSnapshotRegex()));
                        break;
                    }
                }
            }
        }

        bus.reply(msg, reply);
    }

    @Override
    protected void handle(GetPrimaryStorageResourceLocationMsg msg) {
        bus.reply(msg, new GetPrimaryStorageResourceLocationReply());
    }

    @Override
    protected void handle(CheckVolumeSnapshotOperationOnPrimaryStorageMsg msg) {
        bus.reply(msg, new CheckVolumeSnapshotOperationOnPrimaryStorageReply());
    }

    @Override
    protected void connectHook(ConnectParam param, Completion completion) {
        String config = controller.validateConfig(externalVO.getConfig());
        controller.connect(config, self.getUrl(), new ReturnValueCompletion<AddonInfo>(completion) {
            @Override
            public void success(AddonInfo addonInfo) {
                if (param.isNewAdded()) {
                    controller.onFirstAdditionConfigure(new NopeCompletion());
                }

                SQL.New(ExternalPrimaryStorageVO.class).eq(ExternalPrimaryStorageVO_.uuid, self.getUuid())
                        .set(ExternalPrimaryStorageVO_.addonInfo, JSONObjectUtil.toJsonString(addonInfo))
                        .set(ExternalPrimaryStorageVO_.config, config)
                        .set(ExternalPrimaryStorageVO_.url, StringUtils.isEmpty(self.getUrl()) ?
                                externalVO.getIdentity() + "://" + self.getUuid() : self.getUrl())
                        .update();

                if (addonInfo != null && addonInfo.changed(externalVO.getAddonInfo())) {
                    String newAddonInfo = addonInfo.serialize();
                    SQL.New(ExternalPrimaryStorageVO.class).eq(ExternalPrimaryStorageVO_.uuid, self.getUuid())
                            .set(ExternalPrimaryStorageVO_.addonInfo, newAddonInfo)
                            .update();
                    externalVO.setAddonInfo(newAddonInfo);
                    // fire event when addonInfo changed
                    ExternalPrimaryStorageCanonicalEvent.AddonInfoChangedData evtData = new org.zstack.storage.addon.primary.ExternalPrimaryStorageCanonicalEvent.AddonInfoChangedData();
                    evtData.setUuid(self.getUuid());
                    evtData.setAddonInfo(newAddonInfo);
                    evtf.fire(ExternalPrimaryStorageCanonicalEvent.ADDON_INFO_CHANGED_PATH, evtData);
                }
                controller.setTrashExpireTime(PrimaryStorageGlobalConfig.TRASH_EXPIRATION_TIME.value(Integer.class), new NopeCompletion());
                pingHook(completion);
            }

            @Override
            public void fail(ErrorCode errorCode) {
                completion.fail(errorCode);
            }
        });
    }

    @Override
    protected void pingHook(Completion completion) {
        FlowChain chain = FlowChainBuilder.newShareFlowChain();
        chain.setName(String.format("ping-external-primary-storage-%s", self.getUuid()));
        chain.then(new ShareFlow() {
            @Override
            public void setup() {
                flow(new NoRollbackFlow() {
                    final String __name__ = "ping-storage";

                    @Override
                    public void run(FlowTrigger trigger, Map data) {
                        controller.ping(new ReturnValueCompletion<PingResult>(trigger) {
                            @Override
                            public void success(PingResult ret) {
                                if (ret.getAddonInfo() != null && ret.getAddonInfo().changed(externalVO.getAddonInfo())) {
                                    updateAddonInfo(ret.getAddonInfo());
                                }

                                if (!ret.isSuccess()) {
                                    trigger.fail(operr(ORG_ZSTACK_STORAGE_ADDON_PRIMARY_10013, "ping external primary storage[%s] failed, %s", self.getUuid(), ret.getError()));
                                    return;
                                }

                                trigger.next();
                            }

                            private void updateAddonInfo(AddonInfo newAddonInfo) {
                                String newAddonInfoStr = newAddonInfo.serialize();
                                externalVO.setAddonInfo(newAddonInfoStr);
                                SQL.New(ExternalPrimaryStorageVO.class).eq(ExternalPrimaryStorageVO_.uuid, self.getUuid())
                                        .set(ExternalPrimaryStorageVO_.addonInfo, newAddonInfoStr)
                                        .update();

                                ExternalPrimaryStorageCanonicalEvent.AddonInfoChangedData evtData = new ExternalPrimaryStorageCanonicalEvent.AddonInfoChangedData();
                                evtData.setUuid(self.getUuid());
                                evtData.setAddonInfo(newAddonInfoStr);
                                evtf.fire(ExternalPrimaryStorageCanonicalEvent.ADDON_INFO_CHANGED_PATH, evtData);
                            }

                            @Override
                            public void fail(ErrorCode errorCode) {
                                trigger.fail(errorCode);
                            }
                        });
                    }
                });

                flow(new NoRollbackFlow() {
                    final String __name__ = "report-capacity";

                    @Override
                    public void run(FlowTrigger trigger, Map data) {
                        controller.reportCapacity(new ReturnValueCompletion<StorageCapacity>(trigger) {
                            @Override
                            public void success(StorageCapacity capacity) {
                                if (capacity.getHealthy() == StorageHealthy.Ok || capacity.getHealthy() == StorageHealthy.Warn) {
                                    new PrimaryStorageCapacityUpdater(self.getUuid()).run(cap -> {
                                        if (cap.getTotalCapacity() == 0 || cap.getAvailableCapacity() == 0) {
                                            cap.setAvailableCapacity(capacity.getAvailableCapacity());
                                        }

                                        cap.setTotalCapacity(capacity.getTotalCapacity());
                                        cap.setTotalPhysicalCapacity(capacity.getTotalCapacity());
                                        cap.setAvailablePhysicalCapacity(capacity.getAvailableCapacity());

                                        return cap;
                                    });

                                    new ExternalPrimaryStorageSpaceCapacityHelper(externalVO).updateStorageSpace(capacity);
                                    trigger.next();
                                } else {
                                    trigger.fail(operr(ORG_ZSTACK_STORAGE_ADDON_PRIMARY_10014, "storage is not healthy:%s", capacity.getHealthy().toString()));
                                }
                            }

                            @Override
                            public void fail(ErrorCode errorCode) {
                                trigger.fail(errorCode);
                            }
                        });
                    }
                });

                done(new FlowDoneHandler(completion) {
                    @Override
                    public void handle(Map data) {
                        completion.success();
                    }
                });

                error(new FlowErrorHandler(completion) {
                    @Override
                    public void handle(ErrorCode errCode, Map data) {
                        completion.fail(errCode);
                    }
                });
            }
        }).start();
    }

    @Override
    protected void syncPhysicalCapacity(ReturnValueCompletion<PhysicalCapacityUsage> completion) {
        controller.reportCapacity(new ReturnValueCompletion<StorageCapacity>(completion) {
            @Override
            public void success(StorageCapacity usage) {
                PhysicalCapacityUsage ret = new PhysicalCapacityUsage();
                ret.totalPhysicalSize = usage.getTotalCapacity();
                ret.availablePhysicalSize = usage.getAvailableCapacity();
                completion.success(ret);
            }

            @Override
            public void fail(ErrorCode errorCode) {
                completion.fail(errorCode);
            }
        });
    }

    @Override
    protected void handle(ShrinkVolumeSnapshotOnPrimaryStorageMsg msg) {
        throw new UnsupportedOperationException();
    }

    @Override
    protected void handle(GetVolumeSnapshotEncryptedOnPrimaryStorageMsg msg) {
        throw new UnsupportedOperationException();
    }

    private void directDeleteBits(String installPath, Completion completion) {
        controller.deleteVolume(installPath, completion);
    }

    protected void trashVolume(String installPath, String protocol, boolean force, Completion completion) {
        deactivateAndDeleteVolume(installPath, protocol, force, completion);
    }

    protected void deactivateAndDeleteVolume(String installPath, String protocol, boolean force, Completion completion) {
        if (protocol == null) {
            doDeleteBits(installPath, force, completion);
            return;
        }

        List<ActiveVolumeClient> clients = node.getActiveClients(installPath, protocol);

        FlowChain chain = FlowChainBuilder.newSimpleFlowChain();
        chain.setName(String.format("deactivate-and-delete-volume-%s", installPath));
        chain.then(new NoRollbackFlow() {
            final String __name__ = "deactivate-volume";

            @Override
            public boolean skip(Map data) {
                return clients.isEmpty();
            }

            @Override
            public void run(FlowTrigger trigger, Map data) {
                new While<>(clients).each((client, c) -> {
                    node.deactivate(installPath, protocol, client, new Completion(c) {
                        @Override
                        public void success() {
                            c.done();
                        }

                        @Override
                        public void fail(ErrorCode errorCode) {
                            c.addError(errorCode);
                            c.allDone();
                        }
                    });
                }).run(new WhileDoneCompletion(trigger) {
                    @Override
                    public void done(ErrorCodeList errorCodeList) {
                        if (errorCodeList.getCauses().isEmpty()) {
                            trigger.next();
                        } else {
                            trigger.fail(errorCodeList.getCauses().get(0));
                        }
                    }
                });
            }
        }).then(new NoRollbackFlow() {
            final String __name__ = "delete-volume";

            @Override
            public void run(FlowTrigger trigger, Map data) {
                doDeleteBits(installPath, force, new Completion(trigger) {
                    @Override
                    public void success() {
                        trigger.next();
                    }

                    @Override
                    public void fail(ErrorCode errorCode) {
                        trigger.fail(errorCode);
                    }
                });
            }
        }).done(new FlowDoneHandler(completion) {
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

    private void doDeleteBits(String installPath, boolean force, Completion completion) {
        if (force) {
            controller.deleteVolume(installPath, completion);
        } else {
            controller.trashVolume(installPath, completion);
        }
    }

    @Override
    protected void doAddProtocol(APIAddStorageProtocolMsg msg, Completion completion) {
        ExternalPrimaryStorageVO storageVO = Q.New(ExternalPrimaryStorageVO.class)
                .eq(ExternalPrimaryStorageVO_.uuid, msg.getUuid())
                .find();
        if (storageVO != null) {
            PrimaryStorageOutputProtocolRefVO ref = Q.New(PrimaryStorageOutputProtocolRefVO.class)
                    .eq(PrimaryStorageOutputProtocolRefVO_.primaryStorageUuid, msg.getUuid())
                    .eq(PrimaryStorageOutputProtocolRefVO_.outputProtocol, msg.getOutputProtocol())
                    .find();
            storageVO.getOutputProtocols().add(ref);
            dbf.updateAndRefresh(storageVO);
        }

        List<HostVO> hostVOs = connectedHostsOnStorage(msg.getUuid()).list();
        if (hostVOs.isEmpty()) {
            super.doAddProtocol(msg, completion);
            return;
        }

        new While<>(HostInventory.valueOf(hostVOs)).each((host, compl) ->
                node.deployClient(host, Collections.singletonList(msg.getOutputProtocol()), new Completion(compl) {
                    @Override
                    public void success() {
                        updateHostProtocolStatus(host.getUuid(),
                                Collections.singletonMap(msg.getOutputProtocol(), PrimaryStorageHostStatus.Connected),
                                null, new NoErrorCompletion(compl) {
                                    @Override
                                    public void done() {
                                        compl.done();
                                    }
                                });
                    }

                    @Override
                    public void fail(ErrorCode errorCode) {
                        logger.warn(String.format("failed to prepare host[%s] for protocol[%s] on primary storage[uuid:%s]: %s",
                                host.getUuid(), msg.getOutputProtocol(), msg.getUuid(), errorCode.getDetails()));
                        updateHostProtocolStatus(host.getUuid(),
                                Collections.singletonMap(msg.getOutputProtocol(), PrimaryStorageHostStatus.Disconnected),
                                errorCode, new NoErrorCompletion(compl) {
                                    @Override
                                    public void done() {
                                        compl.done();
                                    }
                                });
                    }
                })
        ).run(new WhileDoneCompletion(completion) {
            @Override
            public void done(ErrorCodeList errorCodeList) {
                ExternalPrimaryStorage.super.doAddProtocol(msg, completion);
            }
        });
    }
}
