package org.zstack.storage.addon.primary;

import org.apache.commons.lang.StringUtils;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import org.zstack.core.Platform;
import org.zstack.core.asyncbatch.While;
import org.zstack.core.cloudbus.*;
import org.zstack.core.componentloader.PluginRegistry;
import org.zstack.core.db.DatabaseFacade;
import org.zstack.core.db.GLock;
import org.zstack.core.db.Q;
import org.zstack.core.db.SQL;
import org.zstack.core.singleflight.MultiNodeSingleFlightImpl;
import org.zstack.core.trash.StorageTrash;
import org.zstack.core.workflow.FlowChainBuilder;
import org.zstack.header.Component;
import org.zstack.header.apimediator.ApiMessageInterceptionException;
import org.zstack.header.core.*;
import org.zstack.header.core.workflow.*;
import org.zstack.header.errorcode.ErrorCode;
import org.zstack.core.config.GlobalConfigException;
import org.zstack.header.errorcode.ErrorCodeList;
import org.zstack.header.errorcode.OperationFailureException;
import org.zstack.header.exception.CloudRuntimeException;
import org.zstack.header.host.HostInventory;
import org.zstack.header.host.HostResizeVolumeExtensionPoint;
import org.zstack.header.host.HostVO;
import org.zstack.header.host.HostResizeVolumeStruct;
import org.zstack.header.managementnode.ManagementNodeChangeListener;
import org.zstack.header.managementnode.ManagementNodeInventory;
import org.zstack.core.plugin.FeaturePluginRuntimeExtensionPoint;
import org.zstack.core.plugin.FeaturePlugins;
import org.zstack.core.plugin.FeaturePluginGate;
import org.zstack.utils.data.Pair;
import org.zstack.core.plugin.LoadedFeaturePlugin;
import org.zstack.core.plugin.PluginManagerImpl;
import org.zstack.header.message.AbstractBeforeDeliveryMessageInterceptor;
import org.zstack.header.message.Message;
import org.zstack.header.message.MessageReply;
import org.zstack.header.resource.ResourceSourceRefVO;
import org.zstack.header.resource.ResourceSourceConstant;
import org.zstack.header.storage.addon.IscsiRemoteTarget;
import org.zstack.header.storage.addon.primary.*;
import org.zstack.header.storage.backup.BackupStorageConstant;
import org.zstack.header.storage.backup.DeleteBitsOnBackupStorageMsg;
import org.zstack.header.storage.primary.*;
import org.zstack.header.storage.snapshot.*;
import org.zstack.header.vm.*;
import org.zstack.header.vm.cdrom.VmCdRomVO;
import org.zstack.header.vm.cdrom.VmCdRomVO_;
import org.zstack.header.volume.VolumeDeletionPolicyManager;
import org.zstack.header.volume.VolumeInventory;
import org.zstack.header.volume.VolumeProtocol;
import org.zstack.header.volume.VolumeVO;
import org.zstack.header.volume.VolumeVO_;
import org.zstack.header.volume.block.BlockVolumeVO;
import org.zstack.storage.addon.backup.ExternalBackupStorageFactory;
import org.zstack.storage.primary.PrimaryStorageFeatureAllocatorExtensionPoint;
import org.zstack.storage.snapshot.MarkRootVolumeAsSnapshotExtension;
import org.zstack.storage.volume.ChangeVolumeProcessingMethodExtensionPoint;
import org.zstack.utils.CollectionUtils;
import org.zstack.utils.Utils;
import org.zstack.utils.logging.CLogger;

import javax.persistence.Tuple;
import java.util.*;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

import static org.zstack.core.Platform.argerr;
import static org.zstack.core.Platform.operr;
import static org.zstack.utils.clouderrorcode.CloudOperationsErrorCode.*;

public class ExternalPrimaryStorageFactory implements PrimaryStorageFactory, Component, PSCapacityExtensionPoint,
        PreVmInstantiateResourceExtensionPoint, VmReleaseResourceExtensionPoint,
        VmAttachVolumeExtensionPoint, VmDetachVolumeExtensionPoint, BeforeTakeLiveSnapshotsOnVolumes,
        CreateTemplateFromVolumeSnapshotExtensionPoint, MarkRootVolumeAsSnapshotExtension, VmInstanceMigrateExtensionPoint,
        ManagementNodeChangeListener, PrimaryStorageFeatureAllocatorExtensionPoint, HostResizeVolumeExtensionPoint,
        VolumeSnapshotAfterDeleteExtensionPoint, ChangeVolumeProcessingMethodExtensionPoint,
        RecalculatePrimaryStorageCapacityExtensionPoint, FeaturePluginRuntimeExtensionPoint {
    private static final CLogger logger = Utils.getLogger(ExternalBackupStorageFactory.class);

    public static PrimaryStorageType type = new PrimaryStorageType(PrimaryStorageConstant.EXTERNAL_PRIMARY_STORAGE_TYPE);

    protected static Map<String, PrimaryStorageControllerSvc> controllers = Collections.synchronizedMap(new HashMap<>());
    protected static Map<String, PrimaryStorageNodeSvc> nodes = Collections.synchronizedMap(new HashMap<>());
    // Keep the ID across a version switch without retaining the retired class loader.
    private final Map<String, Pair<String, ClassLoader>> controllerOwners = new HashMap<>();
    private final Map<ClassLoader, LoadedFeaturePlugin> activeBuilders = new IdentityHashMap<>();
    private final Map<String, ExternalPrimaryStorageSvcBuilder> initialSvcBuilders = new HashMap<>();
    private static final List<String> SUPPORT_PROTOCOL = Arrays.asList("Vhost", "iSCSI", "NVMEoF", "CBD", "file");

    public Map<String, NodeHealthyCheckProtocolExtensionPoint> nodeHealthyCheckProtocolExtensions = Collections.synchronizedMap(
            new HashMap<String, NodeHealthyCheckProtocolExtensionPoint>());

    public Map<String, BlockExternalPrimaryStorageFactory> blockExternalPrimaryStorageFactories = Collections.synchronizedMap(
            new HashMap<String, BlockExternalPrimaryStorageFactory>());

    @Autowired
    protected PluginRegistry pluginRgty;
    @Autowired
    protected DatabaseFacade dbf;
    @Autowired
    protected CloudBus bus;
    @Autowired
    protected EventFacade evtf;
    @Autowired
    protected StorageTrash trash;

    static {
        type.setSupportHeartbeatFile(true);
        type.setSupportStorageTrash(true);
        type.setSupportSharedVolume(true);
    }

    @Override
    public void featurePluginLoaded(LoadedFeaturePlugin plugin) {
        List<ExternalPrimaryStorageSvcBuilder> builders = buildersOf(plugin);
        if (!builders.isEmpty()) {
            plugin.requireContractMinor(6, ExternalPrimaryStorageSvcBuilder.class);
        }
        Map<String, ExternalPrimaryStorageSvcBuilder> byIdentity = new HashMap<>();
        for (ExternalPrimaryStorageSvcBuilder builder : builders) {
            String identity = builder.getIdentity();
            if (StringUtils.isBlank(identity) || byIdentity.put(identity, builder) != null) {
                throw new CloudRuntimeException(String.format("feature plugin[%s] has an empty or duplicate external storage identity", plugin.getId()));
            }

            ExternalPrimaryStorageSvcBuilder current = getSvcBuilder(identity);
            String currentOwner = current == null ? null : featurePluginIdOf(current);
            if (current != null && !plugin.getId().equals(currentOwner)) {
                throw new CloudRuntimeException(String.format("external storage identity[%s] is already registered", identity));
            }
        }

        List<ResourceSourceRefVO> refs = storageRefs(plugin);
        for (ResourceSourceRefVO ref : refs) {
            ExternalPrimaryStorageVO storage = dbf.findByUuid(ref.getResourceUuid(), ExternalPrimaryStorageVO.class);
            if (storage == null || !byIdentity.containsKey(storage.getIdentity())) {
                throw new CloudRuntimeException(String.format("feature plugin[%s] owns external storage resources that do not match its registered identities", plugin.getId()));
            }
        }
    }

    @Override
    public List<String> featurePluginUninstallRefusals(String pluginId) {
        try {
            Long count = SQL.New("select count(vo) from ResourceSourceRefVO vo"
                            + " where vo.sourceType = :sourceType and vo.syncType = :syncType"
                            + " and vo.sourceName = :sourceName and vo.resourceType = :resourceType")
                    .param("sourceType", ResourceSourceConstant.SOURCE_TYPE_FEATURE_PLUGIN)
                    .param("syncType", ResourceSourceConstant.SYNC_TYPE_PLUGIN_INSTALL)
                    .param("sourceName", pluginId)
                    .param("resourceType", ExternalPrimaryStorageVO.class.getSimpleName())
                    .find();
            return count == 0L ? Collections.emptyList()
                    : Collections.singletonList("external primary storage resources still reference the plugin");
        } catch (Throwable t) {
            return Collections.singletonList("cannot verify external primary storage plugin resources");
        }
    }

    @Override
    public List<Class<?>> featurePluginEntryPoints() {
        return Collections.singletonList(ExternalPrimaryStorageSvcBuilder.class);
    }

    private List<ExternalPrimaryStorageSvcBuilder> buildersOf(LoadedFeaturePlugin plugin) {
        return plugin.getApplicationContext().getBeansOfType(ExternalPrimaryStorageSvcBuilder.class).values().stream()
                .filter(builder -> builder.getClass().getClassLoader() == plugin.getClassLoader())
                .collect(Collectors.toList());
    }

    private List<ResourceSourceRefVO> storageRefs(LoadedFeaturePlugin plugin) {
        return SQL.New("select vo from ResourceSourceRefVO vo"
                        + " where vo.sourceType = :sourceType and vo.syncType = :syncType"
                        + " and vo.sourceName = :sourceName and vo.resourceType = :resourceType",
                        ResourceSourceRefVO.class)
                .param("sourceType", ResourceSourceConstant.SOURCE_TYPE_FEATURE_PLUGIN)
                .param("syncType", ResourceSourceConstant.SYNC_TYPE_PLUGIN_INSTALL)
                .param("sourceName", plugin.getId())
                .param("resourceType", ExternalPrimaryStorageVO.class.getSimpleName())
                .list();
    }

    @Override
    public void featurePluginActivated(LoadedFeaturePlugin plugin) {
        List<ExternalPrimaryStorageSvcBuilder> builders = buildersOf(plugin);
        if (builders.isEmpty()) {
            return;
        }
        for (ExternalPrimaryStorageSvcBuilder builder : builders) {
            if (getSvcBuilder(builder.getIdentity()) != builder) {
                throw new CloudRuntimeException("external storage builder must be registered as an extension");
            }
        }
        synchronized (this) {
            activeBuilders.put(plugin.getClassLoader(), plugin);
        }
        for (ResourceSourceRefVO ref : storageRefs(plugin)) {
            ExternalPrimaryStorageVO vo = dbf.findByUuid(ref.getResourceUuid(), ExternalPrimaryStorageVO.class);
            if (vo != null) {
                ExternalPrimaryStorageSvcBuilder builder = getSvcBuilder(vo.getIdentity());
                if (builder == null || builder.getClass().getClassLoader() != plugin.getClassLoader()) {
                    throw new CloudRuntimeException("external storage builder is not registered by its owner");
                }
                saveControllerIfNeed(vo);
                synchronized (this) {
                    Pair<String, ClassLoader> owner = controllerOwners.get(vo.getUuid());
                    if (owner == null || owner.second() != plugin.getClassLoader()) {
                        throw new CloudRuntimeException("external primary storage is not served by its declared owner");
                    }
                }
            }
        }
    }

    @Override
    public synchronized void featurePluginUnloading(LoadedFeaturePlugin plugin) {
        activeBuilders.remove(plugin.getClassLoader());
        controllerOwners.entrySet().removeIf(entry -> {
            if (entry.getValue().second() != plugin.getClassLoader()) {
                return false;
            }
            controllers.remove(entry.getKey());
            nodes.remove(entry.getKey());
            if (FeaturePluginGate.isSwitching(plugin.getId())) {
                entry.getValue().second(null);
                return false;
            }
            return true;
        });
    }

    private synchronized void forgetController(String uuid) {
        controllerOwners.remove(uuid);
        controllers.remove(uuid);
        nodes.remove(uuid);
    }

    @Override
    public boolean start() {
        pluginRgty.saveExtensionAsMap(ExternalPrimaryStorageSvcBuilder.class, ExternalPrimaryStorageSvcBuilder::getIdentity);
        initialSvcBuilders.clear();
        for (ExternalPrimaryStorageSvcBuilder builder : pluginRgty.getExtensionList(ExternalPrimaryStorageSvcBuilder.class)) {
            if (builder.getIdentity() != null) {
                initialSvcBuilders.put(builder.getIdentity(), builder);
            }
        }
        buildPsController();
        populateExtensions();
        bus.installBeforeDeliveryMessageInterceptor(new AbstractBeforeDeliveryMessageInterceptor() {
            @Override
            public void beforeDeliveryMessage(Message msg) {
                ConnectPrimaryStorageMsg cmsg = (ConnectPrimaryStorageMsg) msg;
                if (cmsg.isNewAdded() && !controllers.containsKey(cmsg.getPrimaryStorageUuid())) {
                    ExternalPrimaryStorageVO evo = dbf.findByUuid(cmsg.getPrimaryStorageUuid(), ExternalPrimaryStorageVO.class);
                    if (evo != null) {
                        logger.debug("receive connect ps msg, save external ps controller if need");
                        saveControllerIfNeed(evo);
                    }
                }
            }
        }, ConnectPrimaryStorageMsg.class);

        bus.subscribeEvent(e -> {
            if (e instanceof APIAddPrimaryStorageEvent) {
                APIAddPrimaryStorageEvent evt = (APIAddPrimaryStorageEvent) e;
                if (evt.isSuccess() && evt.getInventory() instanceof ExternalPrimaryStorageInventory) {
                    logger.debug("receive event, save external ps controller if need");
                    saveControllerIfNeed(dbf.findByUuid(evt.getInventory().getUuid(), ExternalPrimaryStorageVO.class));
                }
            }

            return false;
        }, new APIAddPrimaryStorageEvent());

        bus.subscribeEvent(e -> {
            if (e instanceof APIUpdateExternalPrimaryStorageEvent) {
                APIUpdateExternalPrimaryStorageEvent evt = (APIUpdateExternalPrimaryStorageEvent) e;
                if (evt.isSuccess() && evt.getInventory() != null) {
                    logger.debug("receive event, update external ps controller config.");
                    PrimaryStorageControllerSvc controller = getControllerSvc(evt.getInventory().getUuid());
                    ExternalPrimaryStorageVO vo = dbf.findByUuid(evt.getInventory().getUuid(), ExternalPrimaryStorageVO.class);
                    if (controller != null) {
                        controller.syncConfig(vo.getConfig());
                        controller.syncAddonInfo(vo.getAddonInfo());
                    } else {
                        saveControllerIfNeed(vo);
                    }
                }
            }

            return false;
        }, new APIUpdateExternalPrimaryStorageEvent());

        evtf.on(PrimaryStorageCanonicalEvent.PRIMARY_STORAGE_DELETED_PATH, new EventCallback<PrimaryStorageCanonicalEvent.PrimaryStorageDeletedData>() {
            @Override
            protected void run(Map tokens, PrimaryStorageCanonicalEvent.PrimaryStorageDeletedData data) {
                forgetController(data.getPrimaryStorageUuid());
                MultiNodeSingleFlightImpl.unregister(data.getPrimaryStorageUuid());
                List<ResourceSourceRefVO> refs = SQL.New("select vo from ResourceSourceRefVO vo"
                                + " where vo.resourceUuid = :resourceUuid and vo.resourceType = :resourceType"
                                + " and vo.sourceType = :sourceType and vo.syncType = :syncType",
                                ResourceSourceRefVO.class)
                        .param("resourceUuid", data.getPrimaryStorageUuid())
                        .param("resourceType", ExternalPrimaryStorageVO.class.getSimpleName())
                        .param("sourceType", ResourceSourceConstant.SOURCE_TYPE_FEATURE_PLUGIN)
                        .param("syncType", ResourceSourceConstant.SYNC_TYPE_PLUGIN_INSTALL)
                        .list();
                for (ResourceSourceRefVO ref : refs) {
                    dbf.remove(ref);
                }
            }
        });
        evtf.on(ExternalPrimaryStorageCanonicalEvent.ADDON_INFO_CHANGED_PATH, new EventCallback<ExternalPrimaryStorageCanonicalEvent.AddonInfoChangedData>() {
            @Override
            protected void run(Map tokens, ExternalPrimaryStorageCanonicalEvent.AddonInfoChangedData data) {
                if (evtf.isFromThisManagementNode(tokens)) {
                    return;
                }

                PrimaryStorageControllerSvc controller = getControllerSvc(data.getUuid());
                Tuple t = Q.New(ExternalPrimaryStorageVO.class).select(ExternalPrimaryStorageVO_.config, ExternalPrimaryStorageVO_.addonInfo)
                        .eq(ExternalPrimaryStorageVO_.uuid, data.getUuid())
                        .findTuple();
                if (controller != null) {
                    controller.syncConfig(t.get(0, String.class));
                    controller.syncAddonInfo(t.get(1, String.class));
                }
            }
        });

        ExternalPrimaryStorageGlobalConfig.ATTACH_HOST_DEPLOY_FAILURE_RATIO_THRESHOLD.installValidateExtension((category, name, oldValue, newValue) -> {
            double v;
            try {
                v = Double.parseDouble(newValue);
            } catch (NumberFormatException e) {
                throw new GlobalConfigException(String.format(
                        "the value[%s] of %s.%s is not a valid number", newValue, category, name), e);
            }
            if (v <= 0 || v > 1) {
                throw new GlobalConfigException(String.format(
                        "the value[%s] of %s.%s must be greater than 0 and not greater than 1", newValue, category, name));
            }
        });

        return true;
    }

    private void buildPsController() {
        List<ExternalPrimaryStorageVO> extPs = dbf.listAll(ExternalPrimaryStorageVO.class);
        for (ExternalPrimaryStorageVO vo : extPs) {
            if (!controllers.containsKey(vo.getUuid())) {
                saveControllerIfNeed(vo);
            }
        }
    }

    private void populateExtensions() {
        for (NodeHealthyCheckProtocolExtensionPoint ext : pluginRgty.getExtensionList(NodeHealthyCheckProtocolExtensionPoint.class)) {
            NodeHealthyCheckProtocolExtensionPoint old = nodeHealthyCheckProtocolExtensions.get(ext.getHypervisorType().toString());
            if (old != null) {
                throw new CloudRuntimeException(String.format("duplicate NodeHealthyCheckProtocolExtensionPoint[%s, %s] for hypervisor type[%s]",
                        old.getClass().getName(), ext.getClass().getName(), ext.getHypervisorType()));
            }
            nodeHealthyCheckProtocolExtensions.put(ext.getHypervisorType().toString(), ext);
        }

        for (BlockExternalPrimaryStorageFactory factory : pluginRgty.getExtensionList(BlockExternalPrimaryStorageFactory.class)) {
            BlockExternalPrimaryStorageFactory old = blockExternalPrimaryStorageFactories.get(factory.getType());
            if (old != null) {
                throw new CloudRuntimeException(String.format("duplicate BlockExternalPrimaryStorageFactory[%s, %s] for type[%s]",
                        old.getClass().getName(), factory.getClass().getName(), factory.getType()));
            }
            blockExternalPrimaryStorageFactories.put(factory.getType(), factory);
        }
    }

    @Override
    public boolean stop() {
        return false;
    }

    private String getRequiredUrl(ExternalPrimaryStorageSpaceCapacityHelper helper, AllocatePrimaryStorageSpaceMsg msg) {
        if (msg.getRequiredInstallUri() != null) {
            String url = msg.getRequiredInstallUri();
            if (!url.startsWith("volume://")) {
                return url;
            }

            String volUuid = url.substring("volume://".length());
            String volumePath = Q.New(VolumeVO.class).eq(VolumeVO_.uuid, volUuid).select(VolumeVO_.installPath).findValue();
            if (volumePath == null) {
                throw new OperationFailureException(
                        Platform.operr(ORG_ZSTACK_STORAGE_ADDON_PRIMARY_10004, "cannot find volume[uuid:%s] install path", volUuid)
                );
            }

            return helper.getLocationSpaceUrl(volumePath);
        }

        String requiredSystag = msg.getSystemTag(ExternalPrimaryStorageSystemTags.REQUIRED_INSTALL_URL::isMatch);
        if (requiredSystag != null) {
            return ExternalPrimaryStorageSystemTags.REQUIRED_INSTALL_URL.getTokenByTag(requiredSystag,
                    ExternalPrimaryStorageSystemTags.REQUIRED_INSTALL_URL_TOKEN);
        }

        return null;
    }

    @Override
    public String allocateSpaceDryRun(AllocatePrimaryStorageSpaceMsg msg, PrimaryStorageInventory psInv) {
        PrimaryStorageControllerSvc controller = getControllerSvc(psInv.getUuid());
        if (controller == null) {
            return psInv.getUrl();
        }

        // TODO: remove it
        if (!controller.reportCapabilities().isSupportMultiSpace()) {
            AllocateSpaceSpec aspec = new AllocateSpaceSpec();
            aspec.setDryRun(true);
            aspec.setSize(msg.getSize());
            return controller.allocateSpace(aspec);
        }

        ExternalPrimaryStorageSpaceCapacityHelper helper = new ExternalPrimaryStorageSpaceCapacityHelper(psInv.getUuid(), controller.getIdentity());
        String requiredUrl = getRequiredUrl(helper, msg);
        if (requiredUrl != null) {
            if (msg.isForce() || helper.checkVirtualSizeByRatio(requiredUrl, msg.getSize())) {
                return requiredUrl;
            } else {
                return null;
            }
        }

        // return max available capacity space
        return helper.findMostSuitableSpace(msg.getSize(), Comparator.comparingLong(ExternalPrimaryStorageSpaceVO::getAvailableCapacity).reversed());
    }

    @Override
    @Transactional(propagation = Propagation.MANDATORY)
    public long reserveCapacity(AllocatePrimaryStorageSpaceMsg msg, String allocatedInstallUrl, long size, String psUuid) {
        PrimaryStorageControllerSvc controller = getControllerSvc(psUuid);
        if (controller == null || !controller.reportCapabilities().isSupportMultiSpace()) {
            return size;
        }

        ExternalPrimaryStorageSpaceCapacityHelper helper = new ExternalPrimaryStorageSpaceCapacityHelper(psUuid, controller.getIdentity());
        helper.reserveAvailableCapacity(allocatedInstallUrl, size);
        return size;
    }

    @Override
    @Transactional(propagation = Propagation.MANDATORY)
    public void releaseCapacity(String allocatedInstallUrl, long size, String psUuid) {
        PrimaryStorageControllerSvc controller = getControllerSvc(psUuid);
        if (controller == null || !controller.reportCapabilities().isSupportMultiSpace()) {
            return;
        }

        ExternalPrimaryStorageSpaceCapacityHelper helper = new ExternalPrimaryStorageSpaceCapacityHelper(psUuid, controller.getIdentity());
        helper.releaseAvailableCapacity(allocatedInstallUrl, size);
    }

    @Override
    public PrimaryStorageType getPrimaryStorageType() {
        return type;
    }

    @Override
    public PrimaryStorageInventory createPrimaryStorage(PrimaryStorageVO vo, APIAddPrimaryStorageMsg msg) {
        APIAddExternalPrimaryStorageMsg amsg = (APIAddExternalPrimaryStorageMsg) msg;
        String identity = amsg.getIdentity();
        ExternalPrimaryStorageSvcBuilder builder = getSvcBuilder(identity);
        if (builder == null) {
            throw new OperationFailureException(
                    Platform.operr(ORG_ZSTACK_STORAGE_ADDON_PRIMARY_10005, "No primary storage plugin registered with identity: %s", identity)
            );
        }

        String pluginId = featurePluginIdOf(builder);
        if (amsg.getFeaturePluginId() != null && !amsg.getFeaturePluginId().equals(pluginId)) {
            throw new CloudRuntimeException("external storage identity does not belong to the selected feature plugin");
        }
        if (pluginId == null) {
            if (initialSvcBuilders.get(identity) != builder) {
                throw new CloudRuntimeException(String.format("external storage identity[%s] is being registered or its owner cannot be verified; retry later", identity));
            }
            return createPrimaryStorageWithNativeBuilder(vo, amsg, identity);
        }

        GLock lock = new GLock(PluginManagerImpl.FEATURE_PLUGIN_OPERATION_SIGNATURE, 0, dbf);
        boolean locked = false;
        ExternalPrimaryStorageVO lvo = null;
        PrimaryStorageOutputProtocolRefVO ref = null;
        ResourceSourceRefVO sourceRef = null;
        try {
            lock.lock();
            locked = true;
            builder = getSvcBuilder(identity);
            if (builder == null || !pluginId.equals(featurePluginIdOf(builder))) {
                throw new CloudRuntimeException(String.format("feature storage plugin[%s] changed while adding primary storage", pluginId));
            }

            lvo = newExternalPrimaryStorage(vo, amsg, identity);
            ref = newOutputProtocolRef(lvo, amsg);
            sourceRef = new ResourceSourceRefVO();
            sourceRef.setUuid(Platform.getUuid());
            sourceRef.setResourceUuid(lvo.getUuid());
            sourceRef.setResourceType(ExternalPrimaryStorageVO.class.getSimpleName());
            sourceRef.setSourceType(ResourceSourceConstant.SOURCE_TYPE_FEATURE_PLUGIN);
            sourceRef.setSourceName(pluginId);
            sourceRef.setSyncType(ResourceSourceConstant.SYNC_TYPE_PLUGIN_INSTALL);
            dbf.persistCollection(Arrays.asList(lvo, ref, sourceRef));
        } catch (Throwable t) {
            if (t instanceof RuntimeException) {
                throw (RuntimeException) t;
            }
            if (t instanceof Error) {
                throw (Error) t;
            }
            throw new CloudRuntimeException(t);
        } finally {
            if (locked) {
                lock.unlock();
            }
        }

        try {
            saveControllerIfNeed(lvo, pluginId);
            if (getControllerSvc(lvo.getUuid()) == null) {
                throw new CloudRuntimeException("external primary storage builder is no longer active");
            }
        } catch (Throwable t) {
            GLock cleanupLock = new GLock(PluginManagerImpl.FEATURE_PLUGIN_OPERATION_SIGNATURE, 0, dbf);
            cleanupLock.lock();
            try {
                cleanupPluginPrimaryStorage(lvo, sourceRef);
            } finally {
                cleanupLock.unlock();
            }
            if (t instanceof RuntimeException) {
                throw (RuntimeException) t;
            }
            if (t instanceof Error) {
                throw (Error) t;
            }
            throw new CloudRuntimeException(t);
        }
        return lvo.toInventory();
    }

    private PrimaryStorageInventory createPrimaryStorageWithNativeBuilder(PrimaryStorageVO vo, APIAddExternalPrimaryStorageMsg msg, String identity) {
        ExternalPrimaryStorageVO lvo = newExternalPrimaryStorage(vo, msg, identity);
        PrimaryStorageOutputProtocolRefVO ref = newOutputProtocolRef(lvo, msg);
        dbf.persist(lvo);
        dbf.persist(ref);
        saveControllerIfNeed(lvo, null);
        return lvo.toInventory();
    }

    private ExternalPrimaryStorageVO newExternalPrimaryStorage(PrimaryStorageVO vo, APIAddExternalPrimaryStorageMsg msg, String identity) {
        ExternalPrimaryStorageVO lvo = new ExternalPrimaryStorageVO(vo);
        lvo.setIdentity(identity);
        lvo.setDefaultProtocol(msg.getDefaultOutputProtocol());
        lvo.setConfig(msg.getConfig());
        lvo.setMountPath(identity);
        return lvo;
    }

    private PrimaryStorageOutputProtocolRefVO newOutputProtocolRef(ExternalPrimaryStorageVO lvo, APIAddExternalPrimaryStorageMsg msg) {
        PrimaryStorageOutputProtocolRefVO ref = new PrimaryStorageOutputProtocolRefVO();
        ref.setPrimaryStorageUuid(lvo.getUuid());
        ref.setOutputProtocol(msg.getDefaultOutputProtocol());
        lvo.getOutputProtocols().add(ref);
        return ref;
    }

    private String featurePluginIdOf(Class<?> type) {
        for (Class<?> c = type; c != null && c != Object.class; c = c.getSuperclass()) {
            String pluginId = FeaturePlugins.pluginIdOf(c);
            if (pluginId != null) {
                return pluginId;
            }
        }
        return null;
    }

    private String featurePluginIdOf(ExternalPrimaryStorageSvcBuilder builder) {
        return featurePluginIdOf(builder.getClass());
    }

    @Transactional(propagation = Propagation.REQUIRES_NEW)
    private void cleanupPluginPrimaryStorage(ExternalPrimaryStorageVO lvo, ResourceSourceRefVO sourceRef) {
        forgetController(lvo.getUuid());

        List<Long> refIds = Q.New(PrimaryStorageOutputProtocolRefVO.class)
                .select(PrimaryStorageOutputProtocolRefVO_.id)
                .eq(PrimaryStorageOutputProtocolRefVO_.primaryStorageUuid, lvo.getUuid())
                .listValues();
        if (!refIds.isEmpty()) {
            dbf.removeByPrimaryKeysInCurrentTransaction(refIds, PrimaryStorageOutputProtocolRefVO.class);
        }
        dbf.removeByPrimaryKeyInCurrentTransaction(lvo.getUuid(), ExternalPrimaryStorageVO.class);
        dbf.removeByPrimaryKeyInCurrentTransaction(sourceRef.getUuid(), ResourceSourceRefVO.class);
    }

    boolean saveControllerIfNeed(ExternalPrimaryStorageVO vo) {
        if (vo == null || controllers.containsKey(vo.getUuid()) || getSvcBuilder(vo.getIdentity()) == null) {
            // A feature plugin may be absent at startup. Its activation restores only the resources it owns.
            return false;
        }
        List<ResourceSourceRefVO> refs = SQL.New("select vo from ResourceSourceRefVO vo"
                        + " where vo.resourceUuid = :resourceUuid and vo.resourceType = :resourceType"
                        + " and vo.sourceType = :sourceType and vo.syncType = :syncType",
                        ResourceSourceRefVO.class)
                .param("resourceUuid", vo.getUuid())
                .param("resourceType", ExternalPrimaryStorageVO.class.getSimpleName())
                .param("sourceType", ResourceSourceConstant.SOURCE_TYPE_FEATURE_PLUGIN)
                .param("syncType", ResourceSourceConstant.SYNC_TYPE_PLUGIN_INSTALL)
                .list();
        if (refs.size() > 1 || (!refs.isEmpty() && StringUtils.isBlank(refs.get(0).getSourceName()))) {
            logger.warn(String.format("cannot determine the owner of external storage[uuid:%s]", vo.getUuid()));
            return false;
        }
        return saveControllerIfNeed(vo, refs.isEmpty() ? null : refs.get(0).getSourceName());
    }

    private boolean ownsBuilder(String identity, ExternalPrimaryStorageSvcBuilder builder, String owner) {
        if (initialSvcBuilders.get(identity) == builder) {
            return owner == null || owner.equals(featurePluginIdOf(builder));
        }
        LoadedFeaturePlugin plugin = activeBuilders.get(builder.getClass().getClassLoader());
        return plugin != null && plugin.getId().equals(owner);
    }

    private boolean saveControllerIfNeed(ExternalPrimaryStorageVO vo, String owner) {
        ExternalPrimaryStorageSvcBuilder builder = getSvcBuilder(vo.getIdentity());
        if (builder == null) {
            throw new CloudRuntimeException("external primary storage builder is no longer available");
        }
        ClassLoader cl = builder.getClass().getClassLoader();
        synchronized (this) {
            if (controllers.containsKey(vo.getUuid())) {
                return false;
            }
            if (!ownsBuilder(vo.getIdentity(), builder, owner)) {
                return false;
            }
        }
        PrimaryStorageControllerSvc controller = builder.buildControllerSvc(vo);
        PrimaryStorageNodeSvc node = controller instanceof PrimaryStorageNodeSvc ?
                (PrimaryStorageNodeSvc) controller : builder.buildNodeSvc(vo);
        synchronized (this) {
            if (getSvcBuilder(vo.getIdentity()) != builder || !ownsBuilder(vo.getIdentity(), builder, owner)) {
                throw new CloudRuntimeException("external primary storage builder changed during initialization");
            }
            if (controllers.containsKey(vo.getUuid())) {
                return false;
            }
            if (owner != null) {
                if (controller == null || node == null) {
                    throw new CloudRuntimeException("external primary storage plugin did not provide both services");
                }
                LoadedFeaturePlugin plugin = activeBuilders.get(cl);
                if (plugin != null) {
                    if (controller == node) {
                        controller = plugin.guardService(PrimaryStorageControllerSvc.class, controller, PrimaryStorageNodeSvc.class);
                        node = (PrimaryStorageNodeSvc) controller;
                    } else {
                        controller = plugin.guardService(PrimaryStorageControllerSvc.class, controller);
                        node = plugin.guardService(PrimaryStorageNodeSvc.class, node);
                    }
                }
                controllerOwners.put(vo.getUuid(), new Pair<>(owner, cl));
            }
            nodes.put(vo.getUuid(), node);
            controllers.put(vo.getUuid(), controller);
            return true;
        }
    }

    private Pair<PrimaryStorageControllerSvc, PrimaryStorageNodeSvc> services(String uuid) {
        // Activation and rollback rebuild both services under this monitor. Never wait while holding it.
        for (int attempt = 0; attempt < 2; attempt++) {
            String pluginId;
            synchronized (this) {
                Pair<String, ClassLoader> owner = controllerOwners.get(uuid);
                if (owner == null || !FeaturePluginGate.isSwitching(owner.first())) {
                    return new Pair<>(controllers.get(uuid), nodes.get(uuid));
                }
                pluginId = owner.first();
            }
            if (attempt != 0 || !FeaturePluginGate.awaitPlugin(pluginId)) {
                break;
            }
        }
        throw new CloudRuntimeException(String.format(
                "external primary storage[uuid:%s] plugin is switching versions, please retry", uuid));
    }

    @Override
    public PrimaryStorage getPrimaryStorage(PrimaryStorageVO vo) {
        Pair<PrimaryStorageControllerSvc, PrimaryStorageNodeSvc> pair = services(vo.getUuid());
        return new ExternalPrimaryStorage(vo, pair.first(), pair.second());
    }

    @Override
    public PrimaryStorageInventory getInventory(String uuid) {
        return ExternalPrimaryStorageInventory.valueOf(dbf.findByUuid(uuid, ExternalPrimaryStorageVO.class));
    }

    @Override
    public void validateStorageProtocol(String protocol) {
        if (!SUPPORT_PROTOCOL.contains(protocol)) {
            throw new ApiMessageInterceptionException(argerr(ORG_ZSTACK_STORAGE_ADDON_PRIMARY_10006, "not support protocol[%s] " +
                    "on type[%s] primary storage", protocol, getPrimaryStorageType()));
        }
    }

    public synchronized List<PrimaryStorageControllerSvc> getAllControllerSvcs() {
        return new ArrayList<>(controllers.values());
    }

    public PrimaryStorageControllerSvc getControllerSvc(String primaryStorageUuid) {
        return services(primaryStorageUuid).first();
    }

    public PrimaryStorageNodeSvc getNodeSvc(String primaryStorageUuid) {
        return services(primaryStorageUuid).second();
    }

    public void updateHostProtocolStatus(String psUuid, String hostUuid, String protocol, PrimaryStorageHostStatus newStatus) {
        ExternalPrimaryStorageHostProtocolRefVO ref = Q.New(ExternalPrimaryStorageHostProtocolRefVO.class)
                .eq(ExternalPrimaryStorageHostProtocolRefVO_.primaryStorageUuid, psUuid)
                .eq(ExternalPrimaryStorageHostProtocolRefVO_.hostUuid, hostUuid)
                .eq(ExternalPrimaryStorageHostProtocolRefVO_.protocol, protocol)
                .find();
        if (ref == null) {
            ref = new ExternalPrimaryStorageHostProtocolRefVO();
            ref.setPrimaryStorageUuid(psUuid);
            ref.setHostUuid(hostUuid);
            ref.setProtocol(protocol);
            ref.setStatus(newStatus);
            dbf.persist(ref);
            logger.debug(String.format("created protocol[%s] connectivity row between primary storage[uuid:%s]" +
                    " and host[uuid:%s] with status %s", protocol, psUuid, hostUuid, newStatus));
        } else if (ref.getStatus() != newStatus) {
            ref.setStatus(newStatus);
            dbf.update(ref);
            logger.debug(String.format("change protocol[%s] connectivity between primary storage[uuid:%s]" +
                    " and host[uuid:%s] to %s", protocol, psUuid, hostUuid, newStatus));
        }
    }

    private PrimaryStorageNodeSvc getNodeSvcByVolume(VolumeInventory volumeInventory) {
        if (volumeInventory.getPrimaryStorageUuid() == null || volumeInventory.getInstallPath() == null) {
            return null;
        }

        String identity = volumeInventory.getInstallPath().split("://")[0];
        if (!support(identity)) {
            return null;
        }

        return getNodeSvc(volumeInventory.getPrimaryStorageUuid());
    }

    public boolean support(String identity) {
        return getSvcBuilder(identity) != null;
    }

    private ExternalPrimaryStorageSvcBuilder getSvcBuilder(String identity) {
        return pluginRgty.getExtensionFromMap(identity, ExternalPrimaryStorageSvcBuilder.class);
    }

    @Override
    public void preBeforeInstantiateVmResource(VmInstanceSpec spec) throws VmInstantiateResourceException {
    }

    @Override
    public void preInstantiateVmResource(VmInstanceSpec spec, Completion completion) {
        if (spec.getCurrentVmOperation().equals(VmInstanceConstant.VmOperation.ChangeImage)) {
            completion.success();
            return;
        }

        List<BaseVolumeInfo> vols = getManagerVolume(spec);

        if (vols.isEmpty()) {
            completion.success();
            return;
        }

        activateVolumes(vols, spec.getDestHost(), false, completion);
    }

    @Override
    public void preReleaseVmResource(VmInstanceSpec spec, Completion completion) {
        if (spec.getCurrentVmOperation().equals(VmInstanceConstant.VmOperation.ChangeImage)) {
            completion.success();
            return;
        }

        List<BaseVolumeInfo> vols = getManagerVolume(spec).stream().filter(vol -> !vol.isShareable()).collect(Collectors.toList());
        if (vols.isEmpty()) {
            completion.success();
            return;
        }

        if (spec.getDestHost() == null) {
            logger.debug("skip deactivate volumes because no host associated");
            completion.success();
            return;
        }

        deactivateVolumes(vols, spec.getDestHost(), completion);
    }

    @Override
    public void releaseVmResource(VmInstanceSpec spec, Completion completion) {
        preReleaseVmResource(spec, completion);
    }

    private void deactivateVolumes(List<BaseVolumeInfo> vols, HostInventory host, Completion completion) {

        new While<>(vols).each((vol, compl) -> {
            PrimaryStorageNodeSvc svc = getNodeSvc(vol.getPrimaryStorageUuid());
            svc.deactivate(vol.getInstallPath(), vol.getProtocol(), host, new Completion(compl) {
                @Override
                public void success() {
                    compl.done();
                }

                @Override
                public void fail(ErrorCode errorCode) {
                    compl.addError(errorCode);
                    compl.done();
                }
            });
        }).run(new WhileDoneCompletion(completion) {
            @Override
            public void done(ErrorCodeList errorCodeList) {
                if (errorCodeList.getCauses().isEmpty()) {
                    completion.success();
                } else {
                    // todo rollback
                    completion.fail(errorCodeList.getCauses().get(0));
                }
            }
        });
    }

    private void activateVolumes(List<BaseVolumeInfo> vols, HostInventory host, boolean shareable, Completion completion) {
        new While<>(vols).each((vol, compl) -> {
            PrimaryStorageNodeSvc svc = getNodeSvc(vol.getPrimaryStorageUuid());
            svc.activate(vol, host, shareable | vol.isShareable(), new ReturnValueCompletion<ActiveVolumeTO>(compl) {
                @Override
                public void success(ActiveVolumeTO v) {
                    compl.done();
                }

                @Override
                public void fail(ErrorCode errorCode) {
                    compl.addError(errorCode);
                    compl.done();
                }
            });
        }).run(new WhileDoneCompletion(completion) {
            @Override
            public void done(ErrorCodeList errorCodeList) {
                if (errorCodeList.getCauses().isEmpty()) {
                    completion.success();
                } else {
                    completion.fail(errorCodeList.getCauses().get(0));
                }
            }
        });
    }

    private List<BaseVolumeInfo> getManagerVolume(VmInstanceSpec spec) {
        List<BaseVolumeInfo> vols = new ArrayList<>();
        // TODO how dest root volume is null
        if (spec.getDestRootVolume() != null) {
            vols.add(BaseVolumeInfo.valueOf(spec.getDestRootVolume()));
        }
        spec.getDestDataVolumes().forEach(vol -> vols.add(BaseVolumeInfo.valueOf(vol)));

        spec.getCdRomSpecs().forEach(cdRomSpec -> {
            if (cdRomSpec.getInstallPath() != null && cdRomSpec.getProtocol() != null) {
                vols.add(BaseVolumeInfo.valueOf(cdRomSpec));
            }
        });

        vols.removeIf(info -> {
            if (info.getInstallPath() == null) {
                return true;
            }
            String identity = info.getInstallPath().split("://")[0];
            return !support(identity);
        });

        return vols;
    }

    private List<BaseVolumeInfo> getManagerVolume(VmInstanceInventory vm) {
        List<BaseVolumeInfo> vols = new ArrayList<>();

        vm.getAllDiskVolumes().forEach(vol -> vols.add(BaseVolumeInfo.valueOf(vol)));

        if (getNodeSvc(vm.getRootVolume().getPrimaryStorageUuid()) != null) {
            List<VmCdRomVO> cdRomVOS = Q.New(VmCdRomVO.class).eq(VmCdRomVO_.vmInstanceUuid, vm.getUuid()).list();
            cdRomVOS.forEach(cdRomVO -> {
                if (cdRomVO.getIsoUuid() != null) {
                    BaseVolumeInfo info = BaseVolumeInfo.valueOf(cdRomVO);
                    info.setPrimaryStorageUuid(vm.getRootVolume().getPrimaryStorageUuid());
                    vols.add(info);
                }
            });
        }

        vols.removeIf(info -> {
            if (info.getInstallPath() == null) {
                return true;
            }
            String identity = info.getInstallPath().split("://")[0];
            return !support(identity);
        });

        return vols;
    }

    private void activeVolumeIfNeed(VmInstanceInventory vm, VolumeInventory volume, Completion completion) {
        PrimaryStorageNodeSvc svc = getNodeSvcByVolume(volume);
        if (svc == null) {
            completion.success();
            return;
        }

        if (vm.getHostUuid() == null || VmInstanceState.Stopped.toString().equals(vm.getState())) {
            completion.success();
            return;
        }

        HostInventory host = HostInventory.valueOf(dbf.findByUuid(vm.getHostUuid(), HostVO.class));
        svc.activate(BaseVolumeInfo.valueOf(volume), host, volume.isShareable(), new ReturnValueCompletion<ActiveVolumeTO>(completion) {
            @Override
            public void success(ActiveVolumeTO returnValue) {
                VolumeVO volumeVO = dbf.findByUuid(volume.getUuid(), VolumeVO.class);
                if (!(volumeVO instanceof BlockVolumeVO)) {
                    completion.success();
                    return;
                }
                String uri = svc.getActivePath(BaseVolumeInfo.valueOf(volume),
                        host, volume.isShareable());
                IscsiRemoteTarget target = IscsiRemoteTarget.fromUri(uri);
                if (target == null) {
                    completion.success();
                    return;
                }

                BlockVolumeVO blockVolumeVO = (BlockVolumeVO) volumeVO;
                if (!blockVolumeVO.getIscsiPath().contains(target.getIqn())) {
                    blockVolumeVO.setIscsiPath(String.format("%s%s", blockVolumeVO.getIscsiPath(), target.getIqn()));
                    dbf.updateAndRefresh(blockVolumeVO);
                }
                completion.success();
            }

            @Override
            public void fail(ErrorCode errorCode) {
                completion.fail(errorCode);
            }
        });
    }

    private void deactivateVolumeIfNeed(VmInstanceInventory vm, VolumeInventory volume, Completion completion) {
        PrimaryStorageNodeSvc svc = getNodeSvcByVolume(volume);
        if (svc == null || vm.getHostUuid() == null) {
            completion.success();
            return;
        }

        HostInventory host = HostInventory.valueOf(dbf.findByUuid(vm.getHostUuid(), HostVO.class));
        // TODO change async interface
        svc.deactivate(volume.getInstallPath(), volume.getProtocol(), host, completion);
    }

    @Override
    public void preAttachVolume(VmInstanceInventory vm, VolumeInventory volume, Completion completion) {
        activeVolumeIfNeed(vm, volume, completion);
    }

    @Override
    public void beforeAttachVolume(VmInstanceInventory vm, VolumeInventory volume, Map data) {}

    @Override
    public void afterInstantiateVolume(VmInstanceInventory vm, VolumeInventory volume, Completion completion) {
        activeVolumeIfNeed(vm, volume, completion);
    }

    @Override
    public void afterAttachVolume(VmInstanceInventory vm, VolumeInventory volume) {}

    @Override
    public void failedToAttachVolume(VmInstanceInventory vm, VolumeInventory volume, ErrorCode errorCode, Map data) {
        deactivateVolumeIfNeed(vm, volume, new NopeCompletion());
    }

    @Override
    public void afterDetachVolume(VmInstanceInventory vm, VolumeInventory volume, Completion completion) {
        deactivateVolumeIfNeed(vm, volume, completion);
    }

    @Override
    public void failedToDetachVolume(VmInstanceInventory vm, VolumeInventory volume, ErrorCode errorCode) {}

    @Override
    public void beforeTakeLiveSnapshotsOnVolumes(CreateVolumesSnapshotOverlayInnerMsg msg, TakeVolumesSnapshotOnKvmMsg otmsg, Map flowData, Completion completion) {
        List<CreateVolumesSnapshotsJobStruct> storageSnapshots = new ArrayList<>();
        for (CreateVolumesSnapshotsJobStruct struct : msg.getVolumeSnapshotJobs()) {
            PrimaryStorageControllerSvc svc = getControllerSvc(struct.getPrimaryStorageUuid());
            if (svc != null && !svc.reportCapabilities().getSnapshotCapability().isSupportCreateOnHypervisor()) {
                storageSnapshots.add(struct);
                otmsg.getSnapshotJobs().removeIf(job -> job.getVolumeUuid().equals(struct.getVolumeUuid()));
            }
        }

        if (storageSnapshots.isEmpty()) {
            completion.success();
            return;
        }

        if (otmsg.getSnapshotJobs().isEmpty()) {
            flowData.put(VolumeSnapshotConstant.NEED_BLOCK_STREAM_ON_HYPERVISOR, false);
            flowData.put(VolumeSnapshotConstant.NEED_TAKE_SNAPSHOTS_ON_HYPERVISOR, false);
        } else if (msg.getConsistentType() != ConsistentType.None) {
            completion.fail(operr(ORG_ZSTACK_STORAGE_ADDON_PRIMARY_10007, "not support take volumes snapshots " +
                    "on multiple ps when including storage snapshot"));
            return;
        }

        logger.info(String.format("take snapshots for volumes[%s] on %s",
                msg.getLockedVolumeUuids(), getClass().getCanonicalName()));

        ErrorCodeList errList = new ErrorCodeList();
        new While<>(storageSnapshots).all((struct, whileCompletion) -> {
            VolumeSnapshotVO vo = Q.New(VolumeSnapshotVO.class).eq(VolumeSnapshotVO_.uuid, struct.getResourceUuid()).find();
            if (vo.getStatus().equals(VolumeSnapshotStatus.Ready)) {
                logger.warn(String.format("snapshot %s on volume %s is ready, no need to create again!",
                        vo.getUuid(), vo.getVolumeUuid()));
                whileCompletion.done();
                return;
            }
            TakeSnapshotMsg tmsg = new TakeSnapshotMsg();
            tmsg.setPrimaryStorageUuid(struct.getPrimaryStorageUuid());
            tmsg.setStruct(struct.getVolumeSnapshotStruct());
            bus.makeTargetServiceIdByResourceUuid(tmsg, PrimaryStorageConstant.SERVICE_ID, tmsg.getPrimaryStorageUuid());
            bus.send(tmsg, new CloudBusCallBack(msg) {
                @Override
                public void run(MessageReply reply) {
                    if (!reply.isSuccess()) {
                        errList.getCauses().add(reply.getError());
                        whileCompletion.done();
                        return;
                    }
                    TakeSnapshotReply treply = reply.castReply();
                    if (!treply.isSuccess()) {
                        errList.getCauses().add(reply.getError());
                        whileCompletion.done();
                        return;
                    }

                    vo.setPrimaryStorageInstallPath(treply.getInventory().getPrimaryStorageInstallPath());
                    vo.setSize(treply.getInventory().getSize());
                    vo.setPrimaryStorageUuid(treply.getInventory().getPrimaryStorageUuid());
                    vo.setType(treply.getInventory().getType());
                    vo.setFormat(treply.getInventory().getFormat());
                    vo.setStatus(VolumeSnapshotStatus.Ready);
                    dbf.update(vo);

                    struct.getVolumeSnapshotStruct().setCurrent(treply.getInventory());
                    whileCompletion.done();
                }
            });
        }).run(new WhileDoneCompletion(completion) {
            @Override
            public void done(ErrorCodeList errorCodeList) {
                if (!errList.getCauses().isEmpty()) {
                    completion.fail(errList.getCauses().get(0));
                    return;
                }
                completion.success();
            }
        });
    }

    @Override
    public WorkflowTemplate createTemplateFromVolumeSnapshot(ParamIn paramIn) {
        WorkflowTemplate template = new WorkflowTemplate();


        template.setCreateTemporaryTemplate(new NopeFlow());

        template.setUploadToBackupStorage(new Flow() {
            @Override
            public void run(FlowTrigger trigger, Map data) {
                final ParamOut out = (ParamOut) data.get(ParamOut.class);

                CreateTemplateFromVolumeSnapshotOnPrimaryStorageMsg cmsg = new CreateTemplateFromVolumeSnapshotOnPrimaryStorageMsg();
                cmsg.setSnapshotUuid(paramIn.getSnapshot().getUuid());
                cmsg.setImageInventory(paramIn.getImage());
                cmsg.setBackupStorageUuid(paramIn.getBackupStorageUuid());

                VolumeInventory vol = VolumeInventory.valueOf(dbf.findByUuid(paramIn.getSnapshot().getVolumeUuid(), VolumeVO.class));
                cmsg.setVolumeInventory(vol);
                bus.makeTargetServiceIdByResourceUuid(cmsg, PrimaryStorageConstant.SERVICE_ID, vol.getPrimaryStorageUuid());
                bus.send(cmsg, new CloudBusCallBack(trigger) {
                    @Override
                    public void run(MessageReply reply) {
                        if (!reply.isSuccess()) {
                            trigger.fail(reply.getError());
                            return;
                        }

                        CreateTemplateFromVolumeOnPrimaryStorageReply r = reply.castReply();
                        out.setBackupStorageInstallPath(r.getTemplateBackupStorageInstallPath());
                        out.setActualSize(r.getActualSize());
                        out.setSize(vol.getSize());
                        trigger.next();
                    }
                });
            }

            @Override
            public void rollback(FlowRollback trigger, Map data) {
                final ParamOut out = (ParamOut) data.get(ParamOut.class);
                if (out.getBackupStorageInstallPath() == null) {
                    trigger.rollback();
                    return;
                }

                DeleteBitsOnBackupStorageMsg msg = new DeleteBitsOnBackupStorageMsg();
                msg.setInstallPath(out.getBackupStorageInstallPath());
                msg.setBackupStorageUuid(paramIn.getBackupStorageUuid());
                bus.makeTargetServiceIdByResourceUuid(msg, BackupStorageConstant.SERVICE_ID, paramIn.getBackupStorageUuid());
                bus.send(msg, new CloudBusCallBack(trigger) {
                    @Override
                    public void run(MessageReply reply) {
                        trigger.rollback();
                    }
                });
            }
        });

        template.setDeleteTemporaryTemplate(new NopeFlow());
        return template;
    }

    @Override
    public List<Flow> markRootVolumeAsSnapshot(VolumeInventory vol, VolumeSnapshotVO vo, String accountUuid) {
        PrimaryStorageControllerSvc svc = getControllerSvc(vol.getPrimaryStorageUuid());
        if (svc == null) {
            return null;
        }

        VolumeSnapshotCapability snapCap = svc.reportCapabilities().getSnapshotCapability();
        if (snapCap.getArrangementType() == VolumeSnapshotCapability.VolumeSnapshotArrangementType.CHAIN) {
            return null;
        }

        List<Flow> flows = new ArrayList<>();
        flows.add(new NoRollbackFlow() {
            String __name__ = "create-snapshot-before-reimage";

            @Override
            public void run(FlowTrigger trigger, Map data) {
                CreateVolumeSnapshotMsg cmsg = new CreateVolumeSnapshotMsg();
                cmsg.setAccountUuid(accountUuid);
                cmsg.setVolumeUuid(vol.getUuid());
                cmsg.setName(vol.getName());
                cmsg.setDescription(vol.getDescription());

                bus.makeLocalServiceId(cmsg, VolumeSnapshotConstant.SERVICE_ID);
                bus.send(cmsg, new CloudBusCallBack(trigger) {
                    @Override
                    public void run(MessageReply reply) {
                        if (!reply.isSuccess()) {
                            trigger.fail(reply.getError());
                            return;
                        }

                        CreateVolumeSnapshotReply r = (CreateVolumeSnapshotReply)reply;
                        vo.setUuid(r.getInventory().getUuid());
                        if (snapCap.isSupportCreateOnHypervisor()) {
                            vo.setType(VolumeSnapshotConstant.HYPERVISOR_SNAPSHOT_TYPE.toString());
                        } else {
                            vo.setType(VolumeSnapshotConstant.STORAGE_SNAPSHOT_TYPE.toString());
                        }
                        trigger.next();
                    }
                });
            }
        });
        return flows;
    }

    @Override
    public String getExtensionPrimaryStorageType() {
        return PrimaryStorageConstant.EXTERNAL_PRIMARY_STORAGE_TYPE;
    }

    @Override
    public String createTemplateFromVolumeSnapshotPrimaryStorageType() {
        return PrimaryStorageConstant.EXTERNAL_PRIMARY_STORAGE_TYPE;
    }

    @Override
    public void preMigrateVm(VmInstanceInventory inv, String destHostUuid, Completion completion) {
        List<BaseVolumeInfo> vols = getManagerVolume(inv);
        if (CollectionUtils.isEmpty(vols)) {
            completion.success();
            return;
        }

        List<BaseVolumeInfo> exclusiveVolumes = vols.stream().filter(vol -> !vol.isShareable()).collect(Collectors.toList());
        HostInventory srcHost = HostInventory.valueOf(dbf.findByUuid(inv.getHostUuid(), HostVO.class));
        HostInventory dstHost = HostInventory.valueOf(dbf.findByUuid(destHostUuid, HostVO.class));

        FlowChain chain = FlowChainBuilder.newSimpleFlowChain();
        chain.setName(String.format("active-external-ps-disk-for-migrate-vm-%s", inv.getUuid()));
        chain.then(new Flow() {
            String __name__ = "share-active-exclusive-disk-on-source-host";

            @Override
            public boolean skip(Map data) {
                return exclusiveVolumes.isEmpty();
            }

            @Override
            public void run(FlowTrigger trigger, Map data) {
                activateVolumes(exclusiveVolumes, srcHost, true, new Completion(completion) {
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

            @Override
            public void rollback(FlowRollback trigger, Map data) {
                activateVolumes(exclusiveVolumes, srcHost, false, new Completion(completion) {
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
        }).then(new Flow() {
            String __name__ = "share-active-exclusive-disk-on-dest-host";

            @Override
            public void run(FlowTrigger trigger, Map data) {
                activateVolumes(vols, dstHost, true, new Completion(completion) {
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

            @Override
            public void rollback(FlowRollback trigger, Map data) {
                deactivateVolumes(exclusiveVolumes, dstHost, new Completion(completion) {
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

    @Override
    public void beforeMigrateVm(VmInstanceInventory inv, String destHostUuid) {}

    @Override
    public void afterMigrateVm(VmInstanceInventory inv, String srcHostUuid, NoErrorCompletion completion) {
        List<BaseVolumeInfo> vols = getManagerVolume(inv).stream().filter(vol -> !vol.isShareable()).collect(Collectors.toList());
        if (vols.isEmpty()) {
            completion.done();
            return;
        }
        HostInventory srcHost = HostInventory.valueOf(dbf.findByUuid(srcHostUuid, HostVO.class));
        HostInventory dstHost = HostInventory.valueOf(dbf.findByUuid(inv.getHostUuid(), HostVO.class));


        FlowChain chain = FlowChainBuilder.newSimpleFlowChain();
        chain.setName(String.format("active-external-ps-disk-for-migrate-vm-%s", inv.getUuid()));
        chain.then(new NoRollbackFlow() {
            String __name__ = "deactivate-disk-on-source-host";


            @Override
            public void run(FlowTrigger trigger, Map data) {
                deactivateVolumes(vols, srcHost, new Completion(completion) {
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
        }).then(new NoRollbackFlow() {
            String __name__ = "active-exclusive-disk-on-dest-host";

            @Override
            public void run(FlowTrigger trigger, Map data) {
                activateVolumes(vols, dstHost, false, new Completion(completion) {
                    @Override
                    public void success() {
                        trigger.next();
                    }

                    @Override
                    public void fail(ErrorCode errorCode) {
                        trigger.next();
                    }
                });
            }
        }).done(new FlowDoneHandler(completion) {
            @Override
            public void handle(Map data) {
                completion.done();
            }
        }).error(new FlowErrorHandler(completion) {
            @Override
            public void handle(ErrorCode errCode, Map data) {
                completion.done();
            }
        }).start();
    }

    @Override
    public void failedToMigrateVm(VmInstanceInventory inv, String destHostUuid, ErrorCode reason, NoErrorCompletion completion) {
        if (destHostUuid == null) {
            completion.done();
            return;
        }

        List<BaseVolumeInfo> vols = getManagerVolume(inv).stream().filter(vol -> !vol.isShareable()).collect(Collectors.toList());
        if (vols.isEmpty()) {
            completion.done();
            return;
        }
        HostInventory srcHost = HostInventory.valueOf(dbf.findByUuid(inv.getHostUuid(), HostVO.class));
        HostInventory dstHost = HostInventory.valueOf(dbf.findByUuid(destHostUuid, HostVO.class));

        FlowChain chain = FlowChainBuilder.newSimpleFlowChain();
        chain.setName(String.format("active-external-ps-disk-for-migrate-vm-%s", inv.getUuid()));
        chain.then(new NoRollbackFlow() {
            String __name__ = "deactivate-disk-on-source-host";


            @Override
            public void run(FlowTrigger trigger, Map data) {
                activateVolumes(vols, srcHost, false, new Completion(completion) {
                    @Override
                    public void success() {
                        trigger.next();
                    }

                    @Override
                    public void fail(ErrorCode errorCode) {
                        trigger.next();
                    }
                });
            }
        }).then(new NoRollbackFlow() {
            String __name__ = "active-exclusive-disk-on-dest-host";

            @Override
            public void run(FlowTrigger trigger, Map data) {
                deactivateVolumes(vols, dstHost, new Completion(completion) {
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
                completion.done();
            }
        }).error(new FlowErrorHandler(completion) {
            @Override
            public void handle(ErrorCode errCode, Map data) {
                completion.done();
            }
        }).start();
    }

    @Override
    public void nodeJoin(ManagementNodeInventory inv) {

    }

    @Override
    public void nodeLeft(ManagementNodeInventory inv) {
        buildPsController();
    }

    @Override
    public void iAmDead(ManagementNodeInventory inv) {

    }

    @Override
    public void iJoin(ManagementNodeInventory inv) {

    }

    @Override
    public List<PrimaryStorageVO> allocatePrimaryStorage(Set<PrimaryStorageFeature> requiredFeatures, String requiredProtocol, List<PrimaryStorageVO> candidates) {
        if (requiredFeatures.contains(PrimaryStorageFeature.SHARED_VOLUME)) {
            List<PrimaryStorageVO> excludeCandidates = candidates.stream()
                    .filter(v -> PrimaryStorageConstant.EXTERNAL_PRIMARY_STORAGE_TYPE.equals(v.getType()))
                    .filter(v -> {
                        PrimaryStorageControllerSvc controller = getControllerSvc(v.getUuid());
                        return controller == null || !controller.reportCapabilities().isSupportShareableVolume();
                    })
                    .collect(Collectors.toList());

            logger.info(String.format("exclude external primary storage candidates: %s for shared volume feature", excludeCandidates));

            candidates.removeAll(excludeCandidates);
        }

        if (requiredFeatures.contains(PrimaryStorageFeature.LEGACY_BOOT)) {
            List<PrimaryStorageVO> externalCandidates = candidates.stream()
                    .filter(v -> PrimaryStorageConstant.EXTERNAL_PRIMARY_STORAGE_TYPE.equals(v.getType()))
                    .filter(v -> getControllerSvc(v.getUuid()) != null)
                    .collect(Collectors.toList());

            if (!externalCandidates.isEmpty()) {
                Map<String, String> protocolByUuid = requiredProtocol != null ? Collections.emptyMap() :
                        Q.New(ExternalPrimaryStorageVO.class)
                                .select(ExternalPrimaryStorageVO_.uuid, ExternalPrimaryStorageVO_.defaultProtocol)
                                .in(ExternalPrimaryStorageVO_.uuid, externalCandidates.stream().map(PrimaryStorageVO::getUuid).collect(Collectors.toList()))
                                .listTuple().stream()
                                .collect(Collectors.toMap(t -> t.get(0, String.class), t -> t.get(1, String.class)));

                List<PrimaryStorageVO> excludeCandidates = externalCandidates.stream()
                        .filter(v -> {
                            String protocol = requiredProtocol != null ? requiredProtocol : protocolByUuid.get(v.getUuid());
                            // only vhost-user-blk exposes the raw logical sector to the guest; other protocols
                            // go through the qemu block layer which does 512e emulation
                            PrimaryStorageControllerSvc controller = getControllerSvc(v.getUuid());
                            return controller == null || (VolumeProtocol.Vhost.toString().equals(protocol)
                                    && controller.reportCapabilities().getMinLogicalSectorSize() > 512);
                        })
                        .collect(Collectors.toList());

                logger.info(String.format("exclude external primary storage candidates: %s for legacy boot feature, " +
                        "they expose a logical sector size larger than 512 bytes on which a Legacy-BIOS image cannot boot", excludeCandidates));

                candidates.removeAll(excludeCandidates);
            }
        }

        return candidates;
    }

    @Override
    public HostResizeVolumeStruct beforeKvmHostResizeVolume(HostResizeVolumeStruct struct, VolumeInventory vol, String hostUuid) {
        PrimaryStorageControllerSvc controller = getControllerSvc(vol.getPrimaryStorageUuid());
        if (controller == null) {
            return struct;
        }

        struct.setSize(controller.alignSize(struct.getSize()));
        return struct;
    }

    @Override
    public void volumeSnapshotAfterDeleteExtensionPoint(VolumeSnapshotInventory snapshot, NoErrorCompletion completion) {
        completion.done();
    }


    @Override
    public void volumeSnapshotAfterCleanUpExtensionPoint(String volumeUuid, List<VolumeSnapshotInventory> snapshots) {
        if (CollectionUtils.isEmpty(snapshots)) {
            return;
        }

        String psUuid = snapshots.get(0).getPrimaryStorageUuid();
        PrimaryStorageControllerSvc controller = getControllerSvc(psUuid);
        if (controller == null) {
            return;
        }

        VolumeSnapshotCapability snapCap = controller.reportCapabilities().getSnapshotCapability();
        if (snapCap.getPlacementType() != VolumeSnapshotCapability.VolumeSnapshotPlacementType.INTERNAL) {
            return;
        }

        Pattern pattern = Pattern.compile(snapCap.getVolumePathFromInternalSnapshotRegex());
        Set<String> volumeInstallPaths = snapshots.stream().map(s -> {
            Matcher matcher = pattern.matcher(s.getPrimaryStorageInstallPath());
            if (matcher.find()) {
                return matcher.group();
            } else {
                logger.warn(String.format("cannot find volume install path from internal snapshot install path[%s] " +
                        "by regex[%s], skip deleting volume bits on primary storage", s.getPrimaryStorageInstallPath(),
                        snapCap.getVolumePathFromInternalSnapshotRegex()));
                return null;
            }
        }).filter(Objects::nonNull).collect(Collectors.toSet());

        volumeInstallPaths.forEach(volumeInstallPath -> {
            String details = trash.makeSureInstallPathNotUsed(volumeInstallPath, VolumeVO.class.getSimpleName());

            if (StringUtils.isBlank(details)) {
                logger.debug(String.format("delete volume[InstallPath:%s] after cleaning up snapshots", volumeInstallPath));
                DeleteVolumeBitsOnPrimaryStorageMsg msg = new DeleteVolumeBitsOnPrimaryStorageMsg();
                msg.setPrimaryStorageUuid(snapshots.get(0).getPrimaryStorageUuid());
                msg.setInstallPath(volumeInstallPath);
                bus.makeTargetServiceIdByResourceUuid(msg, PrimaryStorageConstant.SERVICE_ID, snapshots.get(0).getPrimaryStorageUuid());
                bus.send(msg);
            }
        });
    }

    @Override
    public VolumeDeletionPolicyManager.VolumeDeletionPolicy getTransientVolumeDeletionPolicy(VolumeInventory transientVolume) {
        PrimaryStorageControllerSvc controllerSvc = getControllerSvc(transientVolume.getPrimaryStorageUuid());
        if (controllerSvc == null || controllerSvc.reportCapabilities().getSnapshotCapability()
                .getPlacementType() != VolumeSnapshotCapability.VolumeSnapshotPlacementType.INTERNAL) {
            return null;
        }

        boolean hasSnapshots = Q.New(VolumeSnapshotVO.class).eq(VolumeSnapshotVO_.primaryStorageUuid, transientVolume.getPrimaryStorageUuid())
                .like(VolumeSnapshotVO_.primaryStorageInstallPath, String.format("%s@%%", transientVolume.getInstallPath())).isExists();
        if (!hasSnapshots) {
            return VolumeDeletionPolicyManager.VolumeDeletionPolicy.Direct;
        }
        return VolumeDeletionPolicyManager.VolumeDeletionPolicy.DBOnly;
    }

    public String getPrimaryStorageTypeForRecalculateCapacityExtensionPoint() {
        return type.toString();
    }

    @Override
    public void afterRecalculatePrimaryStorageCapacity(RecalculatePrimaryStorageCapacityStruct struct) {
        PrimaryStorageControllerSvc controller = getControllerSvc(struct.getPrimaryStorageUuid());
        if (controller == null || !controller.reportCapabilities().isSupportMultiSpace()) {
            return;
        }
        new ExternalPrimaryStorageSpaceCapacityHelper(struct.getPrimaryStorageUuid(), controller.getIdentity()).recalculateAvailableCapacity();
    }

    @Override
    public void beforeRecalculatePrimaryStorageCapacity(RecalculatePrimaryStorageCapacityStruct struct) {}
}
