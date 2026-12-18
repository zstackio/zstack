package org.zstack.xinfini;

import org.apache.commons.lang.StringUtils;
import org.springframework.beans.factory.annotation.Autowire;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Configurable;
import org.zstack.core.CoreGlobalProperty;
import org.zstack.core.db.DatabaseFacade;
import org.zstack.core.db.Q;
import org.zstack.core.db.SQL;
import org.zstack.header.core.Completion;
import org.zstack.header.core.ReturnValueCompletion;
import org.zstack.header.errorcode.OperationFailureException;
import org.zstack.header.host.HostInventory;
import org.zstack.header.host.HostVO;
import org.zstack.header.host.HostVO_;
import org.zstack.header.storage.addon.*;
import org.zstack.header.storage.addon.primary.*;
import org.zstack.header.storage.primary.VolumeSnapshotCapability;
import org.zstack.header.storage.snapshot.VolumeSnapshotStats;
import org.zstack.header.volume.*;
import org.zstack.header.xinfini.XInfiniConstants;
import org.zstack.iscsi.IscsiUtils;
import org.zstack.iscsi.kvm.IscsiHeartbeatVolumeTO;
import org.zstack.iscsi.kvm.IscsiVolumeTO;
import org.zstack.kvm.KVMConstant;
import org.zstack.storage.volume.VolumeConfigsGetter;
import org.zstack.utils.CollectionUtils;
import org.zstack.utils.DebugUtils;
import org.zstack.utils.Utils;
import org.zstack.utils.data.SizeUnit;
import org.zstack.utils.gson.JSONObjectUtil;
import org.zstack.utils.logging.CLogger;
import org.zstack.utils.path.PathUtil;
import org.zstack.vhost.kvm.VhostVolumeTO;
import org.zstack.xinfini.sdk.MetadataState;
import org.zstack.xinfini.sdk.XInfiniClient;
import org.zstack.xinfini.sdk.XInfiniConnectConfig;
import org.zstack.xinfini.sdk.iscsi.*;
import org.zstack.xinfini.sdk.node.NodeModule;
import org.zstack.xinfini.sdk.pool.BsPolicyModule;
import org.zstack.xinfini.sdk.pool.PoolCapacity;
import org.zstack.xinfini.sdk.pool.PoolModule;
import org.zstack.xinfini.sdk.vhost.BdcBdevModule;
import org.zstack.xinfini.sdk.vhost.BdcModule;
import org.zstack.xinfini.sdk.vhost.BdcRunState;
import org.zstack.xinfini.sdk.vhost.BdcStorageFencedState;
import org.zstack.xinfini.sdk.volume.VolumeModule;
import org.zstack.xinfini.sdk.volume.VolumeSnapshotModule;
import org.zstack.xinfini.sdk.volume.XinfiniVolumeQos;

import java.util.*;
import java.util.concurrent.TimeUnit;
import java.util.stream.Collectors;

import static org.zstack.core.Platform.operr;
import static org.zstack.iscsi.IscsiUtils.getHostMnIpFromInitiatorName;
import static org.zstack.storage.addon.primary.ExternalPrimaryStorageNameHelper.buildImageName;
import static org.zstack.storage.addon.primary.ExternalPrimaryStorageNameHelper.buildVolumeName;
import static org.zstack.storage.addon.primary.ExternalPrimaryStorageNameHelper.getVolumeInfo;
import static org.zstack.xinfini.XInfiniIscsiHelper.buildIscsiClientGroupName;
import static org.zstack.xinfini.XInfiniIscsiHelper.iscsiHeartbeatVolumeName;
import static org.zstack.xinfini.XInfiniPathHelper.*;
import static org.zstack.utils.clouderrorcode.CloudOperationsErrorCode.*;

@Configurable(preConstruction = true, autowire = Autowire.BY_TYPE)
public class XInfiniStorageController implements PrimaryStorageControllerSvc, PrimaryStorageNodeSvc {
    private static CLogger logger = Utils.getLogger(XInfiniStorageController.class);

    @Autowired
    @Deprecated
    private DatabaseFacade dbf;

    private ExternalPrimaryStorageVO self;
    private XInfiniConfig config;
    private XInfiniAddonInfo addonInfo;
    private final XInfiniApiHelper apiHelper;

    private String vhostSocketDir;

    private String getVhostSocketDir() {
        if (vhostSocketDir == null) {
            vhostSocketDir = String.format("/var/run/bdc-%s/", apiHelper.getClusterUuid());
        }

        return vhostSocketDir;
    }

    private static final StorageCapabilities capabilities = new StorageCapabilities();

    private final static long MIN_SIZE = 1024 * 1024 * 1024L;

    static {
        VolumeSnapshotCapability scap = new VolumeSnapshotCapability();
        scap.setSupport(true);
        scap.setArrangementType(VolumeSnapshotCapability.VolumeSnapshotArrangementType.INDIVIDUAL);
        scap.setPlacementType(VolumeSnapshotCapability.VolumeSnapshotPlacementType.INTERNAL);
        scap.setSupportCreateOnHypervisor(false);
        scap.setSupportLazyDelete(false);
        scap.setVolumePathFromInternalSnapshotRegex("^[^@]+");
        capabilities.setSnapshotCapability(scap);
        capabilities.setSupportNodeBlacklist(true);
        capabilities.setSupportCloneFromVolume(false);
        capabilities.setSupportStorageQos(false);
        capabilities.setSupportLiveExpandVolume(false);
        capabilities.setSupportExportVolumeSnapshot(false);
        capabilities.setSupportedImageFormats(Collections.singletonList("raw"));
    }

    enum LunType {
        Volume,
        Snapshot
    }

    public XInfiniStorageController(ExternalPrimaryStorageVO self) {
        this(self.getConfig());
        this.self = self;
        this.reloadDbInfo();
    }

    public XInfiniStorageController(String configStr) {
        config = JSONObjectUtil.toObject(configStr, XInfiniConfig.class);

        XInfiniConnectConfig clientConfig = new XInfiniConnectConfig();
        clientConfig.readTimeout = TimeUnit.MINUTES.toMillis(10);
        clientConfig.writeTimeout = TimeUnit.MINUTES.toMillis(10);
        clientConfig.token = config.getToken();
        clientConfig.connectedNodeProvider = () -> {
            Set<String> connectedIps = this.addonInfo.getNodes().stream()
                    .filter(it -> it.getStatus() == NodeStatus.Connected)
                    .map(XInfiniAddonInfo.Node::getIp)
                    .collect(Collectors.toSet());
            return this.config.getNodes().stream()
                    .filter(it -> connectedIps.contains(it.getIp()))
                    .findFirst().orElse(null);
        };
        XInfiniClient client = new XInfiniClient();
        client.configure(clientConfig);

        apiHelper = new XInfiniApiHelper(client);
    }

    private String protocolToString(VolumeProtocol protocol) {
        if (protocol == VolumeProtocol.NVMEoF) {
            return "nvmf";
        } else if (protocol == VolumeProtocol.Vhost) {
            return "vhost";
        } else if (protocol == VolumeProtocol.iSCSI) {
            return "iscsi";
        } else {
            throw new RuntimeException("not supported protocol " + protocol);
        }
    }

    @Override
    public void activate(BaseVolumeInfo v, HostInventory h, boolean shareable, ReturnValueCompletion<ActiveVolumeTO> comp) {
        ActiveVolumeTO to;
        if (VolumeProtocol.Vhost.toString().equals(v.getProtocol())) {
            to = activeVhostVolume(h, v);
            comp.success(to);
            return;
        } else if (VolumeProtocol.iSCSI.toString().equals(v.getProtocol())) {
            to = activeIscsiVolume(h, v, shareable);
            comp.success(to);
            return;
        }

        comp.fail(operr(ORG_ZSTACK_XINFINI_10011, "not supported protocol[%s]", v.getProtocol()));
    }

    private ActiveVolumeTO activeVhostVolume(HostInventory h, BaseVolumeInfo vol) {
        String vhostName = buildBdevName(vol.getUuid());
        BdcModule bdc = apiHelper.queryBdcByIp(h.getManagementIp());
        VolumeModule volModule = getVolumeModule(vol);
        if (volModule == null) {
            throw new OperationFailureException(operr(ORG_ZSTACK_XINFINI_10012, "cannot get volume[%s] details, maybe it has been deleted", vol.getInstallPath()));
        }

        VhostVolumeTO to = new VhostVolumeTO();
        BdcBdevModule bdev = apiHelper.queryBdcBdevByVolumeIdAndBdcId(volModule.getSpec().getId(), bdc.getSpec().getId());
        if (bdev != null && MetadataState.active.toString().equals(apiHelper.getBdcBdevStateForActivation(bdev))) {
            logger.info("dest bdc bdev has been created, skip active");
            to.setInstallPath(bdev.getSpec().getSocketPath());
            return to;
        }

        VolumeConfigs vcfs = new VolumeConfigsGetter().getConfigs(vol.getUuid());
        bdev = apiHelper.createBdcBdev(bdc.getSpec().getId(), volModule.getSpec().getId(), vhostName, vcfs);
        to.setInstallPath(bdev.getSpec().getSocketPath());
        return to;
    }

    private synchronized ActiveVolumeTO activeIscsiVolume(HostInventory h, BaseVolumeInfo vol, boolean shareable) {
        String clientIqn = IscsiUtils.getHostInitiatorName(h.getUuid());
        if (clientIqn == null) {
            throw new RuntimeException(String.format("cannot get host[uuid:%s] initiator name", h.getUuid()));
        }
        return activeIscsiVolume(h.getManagementIp(), clientIqn, vol, shareable);
    }

    public synchronized ActiveVolumeTO activeIscsiVolume(String clientIp, String clientIqn, BaseVolumeInfo vol, boolean shareable) {
        IscsiVolumeTO to = new IscsiVolumeTO();
        IscsiRemoteTarget target = createIscsiRemoteTarget(clientIp, clientIqn, vol.getInstallPath());
        to.setInstallPath(target.getResourceURI());
        return to;
    }

    @Override
    public void deactivate(String installPath, String protocol, HostInventory h, Completion comp) {
        logger.debug(String.format("deactivating volume[path: %s, protocol:%s] on host[uuid:%s, ip:%s]",
                installPath, protocol, h.getUuid(), h.getManagementIp()));
        // a deactivate failure must be reported through comp.fail() rather than swallowed,
        // otherwise the caller cannot tell the old storage client is still holding the volume
        try {
            if (VolumeProtocol.Vhost.toString().equals(protocol)) {
                deactivateVhost(installPath, h);
            } else if (VolumeProtocol.iSCSI.toString().equals(protocol)) {
                // iscsi target is shared by all hosts, we cannot control one volume on one host for now.
                deactivateIscsi(installPath, h);
            } else {
                comp.fail(operr(ORG_ZSTACK_XINFINI_10013, "not supported protocol[%s] for deactivate", protocol));
                return;
            }
        } catch (Exception e) {
            comp.fail(operr("failed to deactivate volume[path:%s, protocol:%s] on host[uuid:%s, ip:%s]: %s",
                    installPath, protocol, h.getUuid(), h.getManagementIp(), e.getMessage()));
            return;
        }

        comp.success();
    }

    private void deactivateIscsi(String installPath, HostInventory h) {
        String iqn = IscsiUtils.getHostInitiatorName(h.getUuid());
        if (iqn == null) {
            throw new RuntimeException(String.format("cannot get host[uuid:%s] initiator name", h.getUuid()));
        }
        deactivateIscsi(installPath, iqn);
    }

    public void deactivateIscsi(String installPath, String clientIqn) {
        int volId = getVolIdFromPath(installPath);
        IscsiClientModule client = apiHelper.queryIscsiClientByIqn(clientIqn);
        if (client == null) {
            logger.info(String.format("cannot find client with code %s, skip deactive", clientIqn));
            return;
        }

        IscsiClientGroupModule group = apiHelper.getIscsiClientGroup(client.getSpec().getIscsiClientGroupId());
        VolumeClientGroupMappingModule map = apiHelper.queryVolumeClientGroupMappingByGroupIdAndVolId(group.getSpec().getId(), volId);
        if (map == null) {
            logger.info(String.format("vol %s not related to client group %s, skip deactive", volId, group.getSpec().getId()));
            return;
        }

        retry(() -> apiHelper.deleteVolumeClientGroupMapping(map.getSpec().getId()));
    }

    private void deactivateVhost(String installPath, HostInventory h) {
        int volId = getVolIdFromPath(installPath);
        VolumeModule vol = apiHelper.getVolume(volId);
        BdcModule bdc = apiHelper.queryBdcByIp(h.getManagementIp(), false);
        if (bdc == null) {
            return;
        }

        BdcBdevModule bdev = apiHelper.queryBdcBdevByVolumeIdAndBdcId(vol.getSpec().getId(), bdc.getSpec().getId());
        if (bdev == null) {
            return;
        }

        // use the rethrowing retry: a bdev that cannot be removed must surface as a failure
        retryOrThrow(() -> apiHelper.deleteBdcBdev(bdev.getSpec().getId(), bdc.getSpec().getId()));
    }

    @Override
    public void deactivate(String installPath, String protocol, ActiveVolumeClient client, Completion comp) {
        HostVO host = Q.New(HostVO.class).eq(HostVO_.managementIp, client.getManagerIp()).find();
        if (host != null) {
            deactivate(installPath, protocol, HostInventory.valueOf(host), comp);
        } else {
            // bm instance InitiatorName
            deactivateIscsi(installPath, client.getQualifiedName());
            comp.success();
        }
    }

    @Override
    public void blacklist(String installPath, String protocol, HostInventory h) {
        if (VolumeProtocol.Vhost.toString().equals(protocol)) {
            BdcModule bdc = apiHelper.queryBdcByIp(h.getManagementIp());
            String fenced = BdcStorageFencedState.fenced.toString();
            if (fenced.equals(bdc.getSpec().getStorageFencedState())
                    && fenced.equals(bdc.getStatus().getStorageFencedState())) {
                int volumeId = getVolIdFromPath(installPath);
                BdcBdevModule bdev = apiHelper.queryBdcBdevByVolumeIdAndBdcId(volumeId, bdc.getSpec().getId());
                if (bdev != null
                        && MetadataState.deleting.toString().equals(bdev.getMetadata().getState().getState())) {
                    return;
                }
            }
        }

        throw new OperationFailureException(operr("xinfini does not support volume path isolation yet, " +
                        "abort starting VM on host[uuid:%s, ip:%s] to prevent split-brain on volume[path:%s, protocol:%s]",
                h.getUuid(), h.getManagementIp(), installPath, protocol));
    }

    @Override
    public void blacklistNode(HostInventory h) {
        BdcModule bdc = apiHelper.queryBdcByIp(h.getManagementIp());
        apiHelper.blacklistBdc(bdc.getSpec().getId());
    }

    @Override
    public void unblacklistNode(HostInventory h) {
        BdcModule bdc = apiHelper.queryBdcByIp(h.getManagementIp(), false);
        if (bdc != null) {
            apiHelper.unblacklistBdc(bdc.getSpec().getId());
        }
    }

    @Override
    public String getActivePath(BaseVolumeInfo v, HostInventory h, boolean shareable) {
        if (VolumeProtocol.Vhost.toString().equals(v.getProtocol())) {
            String bdevName = buildBdevName(v.getUuid());
            BdcModule bdc = apiHelper.queryBdcByIp(h.getManagementIp());
            VolumeModule volModule = getVolumeModule(v);
            VolumeConfigs vcfs = new VolumeConfigsGetter().getConfigs(v.getUuid());
            BdcBdevModule bdev = apiHelper.getOrCreateBdcBdevByVolumeIdAndBdcId(volModule.getSpec().getId(),
                    bdc.getSpec().getId(), bdevName, vcfs);
            return bdev.getSpec().getSocketPath();
        } else if (VolumeProtocol.iSCSI.toString().equals(v.getProtocol())) {
            int volId;
            if (v.getInstallPath().contains("@")) {
                int snapId = getSnapIdFromPath(v.getInstallPath());
                VolumeModule vol = apiHelper.queryVolumeByNameAndSnapId(buildSnapshotExportVolumeName(snapId), snapId);
                if (vol == null) {
                    logger.info(String.format("can not find exported volume for snapshot %s", snapId));
                    return null;
                }
                volId = vol.getSpec().getId();
            } else {
                volId = getVolIdFromPath(v.getInstallPath());
            }
            String clientIqn = IscsiUtils.getHostInitiatorName(h.getUuid());
            IscsiClientModule client = apiHelper.queryIscsiClientByIqn(clientIqn);
            IscsiClientGroupModule group = apiHelper.getIscsiClientGroup(client.getSpec().getIscsiClientGroupId());
            VolumeClientGroupMappingModule map = apiHelper.queryVolumeClientGroupMappingByGroupIdAndVolId(group.getSpec().getId(), volId);
            if (map == null) {
                logger.info(String.format("vol %s not related to client group %s, skip get installPath", volId, group.getSpec().getId()));
                return null;
            }

            List<IscsiGatewayModule> iscsiGateways = apiHelper.queryIscsiGateways();
            List<IscsiGatewayClientGroupMappingModule> mappings = apiHelper.queryIscsiGatewayClientGroupMappingByGroupId(group.getSpec().getId());
            List<Integer> gatewayIds = mappings.stream()
                    .map(IscsiGatewayClientGroupMappingModule::getSpec)
                    .map(IscsiGatewayClientGroupMappingModule.IscsiGatewayClientGroupMappingSpec::getIscsiGatewayId)
                    .collect(Collectors.toList());
            List<IscsiGatewayModule> groupRelatedGateways = iscsiGateways
                    .stream()
                    .filter(it -> gatewayIds.contains(it.getSpec().getId()))
                    .collect(Collectors.toList());

            IscsiRemoteTarget target = new IscsiRemoteTarget();
            target.setPort(groupRelatedGateways.get(0).getSpec().getPort());
            target.setTransport("tcp");
            target.setIqn(client.getStatus().getTargetIqns().get(0));
            target.setIp(groupRelatedGateways.stream().map(it -> it.getSpec().getIps().get(0)).collect(Collectors.joining(",")));
            target.setDiskId(apiHelper.getVolume(volId).getSpec().getSerial());
            target.setDiskIdType(IscsiRemoteTarget.DiskIdType.serial.toString());
            return target.getResourceURI();
        }

        throw new OperationFailureException(operr(ORG_ZSTACK_XINFINI_10014, "not supported protocol[%s]", v.getProtocol()));
    }

    @Override
    public BaseVolumeInfo getActiveVolumeInfo(String activePath, HostInventory h, boolean shareable) {
        if (activePath.startsWith(getIdentity() + "://")) {
            VolumeModule vol = apiHelper.queryVolumeById(getVolIdFromPath(activePath));
            if (vol == null) {
                return null;
            }

            BaseVolumeInfo info = getVolumeInfo(vol.getSpec().getName());
            info.setInstallPath(activePath);
            info.setProtocol(VolumeProtocol.Vhost.toString());
            info.setShareable(shareable);
            return info;
        }

        BaseVolumeInfo info = new BaseVolumeInfo();
        String volUuid;
        if (activePath.startsWith(getVhostSocketDir())) {
            volUuid = activePath.replace(String.format("%svolume-", getVhostSocketDir()), "");
            info.setUuid(volUuid);
            info.setProtocol(VolumeProtocol.Vhost.toString());
            info.setShareable(shareable);
        } else {
            // TODO support other protocols
            throw new OperationFailureException(operr(ORG_ZSTACK_XINFINI_10015, "not supported get volume info from [%s]", activePath));
        }

        VolumeModule vol = apiHelper.queryVolumeByName(buildVolumeName(volUuid));
        if (vol == null) {
            return info;
        }

        info.setInstallPath(buildXInfiniPath(vol.getSpec().getPoolId(), vol.getSpec().getId()));
        return info;
    }

    @Override
    public List<ActiveVolumeClient> getActiveClients(String installPath, String protocol) {
        if (VolumeProtocol.Vhost.toString().equals(protocol)) {
            VolumeModule vol = apiHelper.queryVolumeById(getVolIdFromPath(installPath));
            if (vol == null) {
                return Collections.emptyList();
            }

            List<BdcBdevModule> bdcBdevs = apiHelper.queryBdcBdevByVolumeId(vol.getSpec().getId());
            return bdcBdevs.stream().map(it -> {
                ActiveVolumeClient c = new ActiveVolumeClient();
                if (CoreGlobalProperty.UNIT_TEST_ON) {
                    c.setManagerIp("127.0.0.1");
                } else {
                    c.setManagerIp(it.getSpec().getNodeIp());
                }
                return c;
            }).collect(Collectors.toList());
        } else if (VolumeProtocol.iSCSI.toString().equals(protocol)) {
            VolumeModule vol = apiHelper.queryVolumeById(getVolIdFromPath(installPath));
            if (vol == null) {
                return Collections.emptyList();
            }

            List<VolumeClientMappingModule> mappings = apiHelper.queryVolumeClientMappingByVolId(vol.getSpec().getId());
            if (mappings.isEmpty()) {
                return Collections.emptyList();
            }

            List<Integer> clientIds = mappings.stream().map(it -> it.getSpec().getIscsiClientId()).collect(Collectors.toList());
            List<IscsiClientModule> clients = apiHelper.queryIscsiClientByIds(clientIds);
            return clients.stream().map(it -> {
                String clientIqn = it.getSpec().getCode();
                ActiveVolumeClient c = new ActiveVolumeClient();
                if (clientIqn.contains("iqn")) {
                    c.setQualifiedName(clientIqn);
                    c.setManagerIp(getHostMnIpFromInitiatorName(clientIqn));
                } else {
                    c.setManagerIp(clientIqn);
                }

                return c;
            }).collect(Collectors.toList());
        } else {
            throw new OperationFailureException(operr(ORG_ZSTACK_XINFINI_10016, "not supported protocol[%s] for active", protocol));
        }
    }

    @Override
    public List<String> getActiveVolumesLocation(HostInventory h) {
        return Collections.singletonList("file://" + PathUtil.join(getVhostSocketDir(), "volume-*"));
    }

    @Override
    public void deployClient(HostInventory h, java.util.List<String> protocols, Completion comp) {
        comp.success();
    }

    @Override
    public synchronized void activateHeartbeatVolume(HostInventory h, ReturnValueCompletion<HeartbeatVolumeTopology> comp) {
        String clientIqn = IscsiUtils.getHostInitiatorName(h.getUuid());
        if (clientIqn == null) {
            throw new RuntimeException(String.format("cannot get host[uuid:%s] initiator name", h.getUuid()));
        }
        VolumeModule heartbeatVol = apiHelper.queryVolumeByName(iscsiHeartbeatVolumeName);
        if (heartbeatVol == null) {
            long size = SizeUnit.GIGABYTE.toMegaByte(2);
            heartbeatVol = apiHelper.createVolume(iscsiHeartbeatVolumeName, allocateFreePool(size).getSpec().getId(), size);
        }
        IscsiRemoteTarget target = createIscsiRemoteTarget(h.getManagementIp(), clientIqn, buildXInfiniPath(heartbeatVol.getSpec().getPoolId(), heartbeatVol.getSpec().getId()));

        IscsiHeartbeatVolumeTO to = new IscsiHeartbeatVolumeTO();
        to.setInstallPath(target.getResourceURI());
        to.setHostId(apiHelper.queryBdcByIp(h.getManagementIp()).getSpec().getId());
        to.setHeartbeatRequiredSpace(SizeUnit.MEGABYTE.toByte(1));
        to.setCoveringPaths(Collections.singletonList(getVhostSocketDir()));

        HeartbeatVolumeTopology topology = new HeartbeatVolumeTopology();
        topology.setHeartbeatVolumeByCoveringPaths(Collections.singletonMap(getVhostSocketDir(), to));
        comp.success(topology);
    }

    @Override
    public void deactivateHeartbeatVolume(HostInventory h, Completion comp) {
        VolumeModule heartbeatVol = apiHelper.queryVolumeByName(iscsiHeartbeatVolumeName);
        if (heartbeatVol == null) {
            comp.success();
            return;
        }

        String clientIqn = IscsiUtils.getHostInitiatorName(h.getUuid());
        IscsiClientModule client = apiHelper.queryIscsiClientByIqn(clientIqn);
        if (client == null) {
            logger.info(String.format("cannot find client with code %s, skip deactive heartbeat volume", clientIqn));
            return;
        }

        IscsiClientGroupModule group = apiHelper.getIscsiClientGroup(client.getSpec().getIscsiClientGroupId());
        VolumeClientGroupMappingModule map = apiHelper.queryVolumeClientGroupMappingByGroupIdAndVolId(group.getSpec().getId(), heartbeatVol.getSpec().getId());
        if (map == null) {
            logger.info(String.format("vol %s not related to client group %s, skip deactive heartbeat volume", heartbeatVol.getSpec().getId(), group.getSpec().getId()));
            return;
        }

        retry(() -> apiHelper.deleteVolumeClientGroupMapping(map.getSpec().getId()));
    }

    @Override
    public HeartbeatVolumeTopology getHeartbeatVolumeActiveInfo(HostInventory h) {
        VolumeModule heartbeatVol = apiHelper.queryVolumeByName(iscsiHeartbeatVolumeName);
        if (heartbeatVol == null) {
            throw new RuntimeException("heartbeat volume not found");
        }

        String clientIqn = IscsiUtils.getHostInitiatorName(h.getUuid());
        if (clientIqn == null) {
            throw new RuntimeException(String.format("cannot get host[uuid:%s] initiator name", h.getUuid()));
        }

        IscsiHeartbeatVolumeTO to = new IscsiHeartbeatVolumeTO();
        IscsiRemoteTarget target = createIscsiRemoteTarget(h.getManagementIp(), clientIqn, buildXInfiniPath(heartbeatVol.getSpec().getPoolId(), heartbeatVol.getSpec().getId()));
        to.setInstallPath(target.getResourceURI());
        to.setHostId(apiHelper.queryBdcByIp(h.getManagementIp()).getSpec().getId());
        to.setHeartbeatRequiredSpace(SizeUnit.MEGABYTE.toByte(1));
        to.setCoveringPaths(Collections.singletonList(getVhostSocketDir()));

        HeartbeatVolumeTopology topology = new HeartbeatVolumeTopology();
        topology.setHeartbeatVolumeByCoveringPaths(Collections.singletonMap(getVhostSocketDir(), to));
        return topology;
    }

    private VolumeModule getVolumeModule(BaseVolumeInfo vol) {
        if (vol.getInstallPath() != null) {
            int volId = getVolIdFromPath(vol.getInstallPath());
            return apiHelper.getVolume(volId);
        }

        if ("image".equals(vol.getType())) {
            return apiHelper.queryVolumeByName(buildImageName(vol.getUuid()));
        } else {
            return apiHelper.queryVolumeByName(buildVolumeName(vol.getUuid()));
        }
    }

    @Override
    public String getIdentity() {
        return XInfiniConstants.IDENTITY;
    }

    @Override
    public void ping(ReturnValueCompletion<PingResult> completion) {
        reloadDbInfo();
        Map<String, NodeStatus> nodesStatus = apiHelper.checkNodesConnection(config.getNodes());
        logger.info(String.format("get nodes status: %s", nodesStatus));

        addonInfo.getNodes().forEach(it -> it.setStatus(nodesStatus.getOrDefault(it.getIp(), NodeStatus.Disconnected)));
        completion.success(new PingResult(addonInfo));
    }

    @Override
    public void connect(String config, String url, ReturnValueCompletion<AddonInfo> comp) {
        DebugUtils.Assert(StringUtils.isNotEmpty(config), "config cannot be none");
        XInfiniAddonInfo info = new XInfiniAddonInfo();
        XInfiniConfig xConfig = JSONObjectUtil.toObject(config, XInfiniConfig.class);

        XInfiniConfig.Node connectedNode;

        Map<String, NodeStatus> nodeIpStatus = apiHelper.checkNodesConnection(xConfig.getNodes());
        connectedNode = xConfig.getNodes().stream()
                .filter(it -> nodeIpStatus.get(it.getIp()) == NodeStatus.Connected)
                .findAny()
                .orElse(null);

        if (connectedNode == null) {
            comp.fail(operr(ORG_ZSTACK_XINFINI_10017, "no connected node found"));
            return;
        }

        List<NodeModule> nodes = apiHelper.queryNodes(connectedNode);
        if (CollectionUtils.isEmpty(nodes)) {
            comp.fail(operr(ORG_ZSTACK_XINFINI_10018, "no node found"));
            return;
        }

        xConfig.getNodes().forEach(it -> nodes.stream()
                .filter(it1 -> it1.getSpec().getAdminIp().equals(it.getIp()) && it1.getSpec().isRoleAfaAdmin())
                .findAny()
                .orElseThrow(() -> new OperationFailureException(operr(ORG_ZSTACK_XINFINI_10019, "fail to get node %s details, check ip address and role config", it.getIp()))));
        info.setNodes(nodes.stream().map(XInfiniAddonInfo.Node::valueOf).collect(Collectors.toList()));
        info.getNodes().forEach(it -> it.setStatus(nodeIpStatus.get(it.getIp())));

        List<PoolModule> pools = apiHelper.queryPools(connectedNode);
        if (CollectionUtils.isEmpty(pools)) {
            comp.fail(operr(ORG_ZSTACK_XINFINI_10020, "no pool found"));
            return;
        }

        if (!CollectionUtils.isEmpty(xConfig.getPools())) {
            xConfig.getPools().forEach(it -> pools.stream()
                    .filter(it1 -> it1.getSpec().getId() == it.getId())
                    .findAny()
                    .orElseThrow(() -> new OperationFailureException(operr(ORG_ZSTACK_XINFINI_10021, "fail to get pool[id:%d, name:%s] %s details", it.getId(), it.getName()))));
        }
        info.setPools(pools.stream().map(v -> getPoolAddonInfo(v, connectedNode)).collect(Collectors.toList()));
        vhostSocketDir = String.format("/var/run/bdc-%s/", apiHelper.getClusterUuid(connectedNode));
        comp.success(info);
    }

    private XInfiniAddonInfo.Pool getPoolAddonInfo(PoolModule pool) {
        BsPolicyModule bsPolicy = apiHelper.getBsPolicy(pool.getSpec().getDefaultBsPolicyId());
        PoolCapacity capacity = apiHelper.getPoolCapacity(pool);
        return XInfiniAddonInfo.Pool.valueOf(pool, bsPolicy, capacity);
    }

    private XInfiniAddonInfo.Pool getPoolAddonInfo(PoolModule pool, XInfiniConfig.Node node) {
        BsPolicyModule bsPolicy = apiHelper.getBsPolicy(pool.getSpec().getDefaultBsPolicyId(), node);
        PoolCapacity capacity = apiHelper.getPoolCapacity(pool, node);
        return XInfiniAddonInfo.Pool.valueOf(pool, bsPolicy, capacity);
    }

    @Override
    public void syncAddonInfo(String addonInfo) {
        this.addonInfo = StringUtils.isEmpty(addonInfo) ? new XInfiniAddonInfo() : JSONObjectUtil.toObject(addonInfo, XInfiniAddonInfo.class);
    }

    @Override
    public void syncConfig(String config) {
        this.config = StringUtils.isEmpty(config) ? new XInfiniConfig() : JSONObjectUtil.toObject(config, XInfiniConfig.class);
    }

    @Deprecated
    private void reloadDbInfo() {
        self = dbf.reload(self);
        addonInfo = StringUtils.isEmpty(self.getAddonInfo()) ? new XInfiniAddonInfo() : JSONObjectUtil.toObject(self.getAddonInfo(), XInfiniAddonInfo.class);
        config = StringUtils.isEmpty(self.getConfig()) ? new XInfiniConfig() : JSONObjectUtil.toObject(self.getConfig(), XInfiniConfig.class);
    }

    // TODO: add more not found handling when support multi pool
    @Override
    public void getCapacity(List<String> requiredUrls, ReturnValueCompletion<StorageCapacity> comp) {
        Map<Integer, XInfiniAddonInfo.Pool> pools = refreshPoolCapacity()
                .stream()
                .filter(it -> config.getPoolIds().contains(it.getId()))
                .collect(Collectors.toMap(XInfiniAddonInfo.Pool::getId, it -> it));

        long total = pools.values().stream().mapToLong(XInfiniAddonInfo.Pool::getTotalCapacity).sum();
        long avail = pools.values().stream().mapToLong(XInfiniAddonInfo.Pool::getAvailableCapacity).sum();
        StorageCapacity cap = new StorageCapacity();
        cap.setAvailableCapacity(avail);
        cap.setTotalCapacity(total);

        for (String url : requiredUrls) {
            int poolId = getPoolIdFromPath(url);
            XInfiniAddonInfo.Pool pool = pools.get(poolId);
            if (pool != null) {
                cap.putCapacity(url, pool.getAvailableCapacity(), pool.getTotalCapacity());
            }
        }
        comp.success(cap);
    }

    @Override
    public void reportCapacity(ReturnValueCompletion<StorageCapacity> comp) {
        List<XInfiniAddonInfo.Pool> pools = refreshPoolCapacity()
                .stream()
                .filter(it -> config.getPoolIds().contains(it.getId()))
                .collect(Collectors.toList());

        long total = pools.stream().mapToLong(XInfiniAddonInfo.Pool::getTotalCapacity).sum();
        long avail = pools.stream().mapToLong(XInfiniAddonInfo.Pool::getAvailableCapacity).sum();
        StorageCapacity cap = new StorageCapacity();
        cap.setHealthy(getHealthy(getSelfPools()));
        cap.setAvailableCapacity(avail);
        cap.setTotalCapacity(total);
        comp.success(cap);
    }

    private List<XInfiniAddonInfo.Pool> refreshPoolCapacity() {
        addonInfo.setPools(apiHelper.queryPools().stream().map(this::getPoolAddonInfo).collect(Collectors.toList()));
        SQL.New(ExternalPrimaryStorageVO.class).eq(ExternalPrimaryStorageVO_.uuid, self.getUuid())
                .set(ExternalPrimaryStorageVO_.addonInfo, JSONObjectUtil.toJsonString(addonInfo))
                .update();

        return addonInfo.getPools();
    }

    private StorageHealthy getHealthy(List<PoolModule> pools) {
        if (pools.stream().allMatch(it -> it.getMetadata().getState().getState().equals(MetadataState.active.toString()))) {
            return StorageHealthy.Ok;
        } else if (pools.stream().noneMatch(it -> it.getMetadata().getState().getState().equals(MetadataState.active.toString()))) {
            return StorageHealthy.Failed;
        } else {
            return StorageHealthy.Warn;
        }
    }

    @Override
    public void reportHealthy(ReturnValueCompletion<StorageHealthy> comp) {
        self = dbf.reload(self);
        addonInfo = JSONObjectUtil.toObject(self.getAddonInfo(), XInfiniAddonInfo.class);
        config = JSONObjectUtil.toObject(self.getConfig(), XInfiniConfig.class);

        List<PoolModule> pools = getSelfPools();
        comp.success(getHealthy(pools));
    }

    @Override
    public void reportNodeHealthy(HostInventory host, ReturnValueCompletion<NodeHealthy> comp) {
        String hostProtocol = getProtocolByHypervisorType(host.getHypervisorType());
        NodeHealthy healthy = new NodeHealthy();
        if (VolumeProtocol.Vhost.toString().equals(hostProtocol)) {
            setNodeHealthyByVhost(host, healthy);
        }

        if (VolumeProtocol.iSCSI.toString().equals(hostProtocol)) {
            setNodeHealthyByIscsi(host, healthy);
        }
        comp.success(healthy);
    }

    private void setNodeHealthyByIscsi(HostInventory host, NodeHealthy healthy) {
        VolumeProtocol protocol = VolumeProtocol.iSCSI;
        IscsiClientModule client = apiHelper.queryIscsiClientByIqn(IscsiUtils.getHostInitiatorName(host.getUuid()));
        if (client != null && client.getMetadata().getState().getState().equals(MetadataState.active.toString())) {
            healthy.setHealthy(protocol, StorageHealthy.Ok);
        }  else {
            healthy.setHealthy(protocol, StorageHealthy.Failed);
        }
    }

    private void setNodeHealthyByVhost(HostInventory host, NodeHealthy healthy) {
        VolumeProtocol protocol = VolumeProtocol.Vhost;
        BdcModule bdc = apiHelper.queryBdcByIp(host.getManagementIp());
        if (bdc.getStatus().getRunState().equals(BdcRunState.Active.toString())) {
            healthy.setHealthy(protocol, StorageHealthy.Ok);
        }  else {
            healthy.setHealthy(protocol, StorageHealthy.Failed);
        }
    }

    private String getProtocolByHypervisorType(String type) {
        if (!KVMConstant.KVM_HYPERVISOR_TYPE.equals(type)) {
            return VolumeProtocol.iSCSI.toString();
        }
        return VolumeProtocol.Vhost.toString();
    }

    private List<PoolModule> getSelfPools() {
        Set<Integer> configPoolIds = config.getPoolIds();

        List<PoolModule> pools = apiHelper.queryPools();
        pools.removeIf(it -> !configPoolIds.contains(it.getSpec().getId()));
        return pools;
    }

    private int getPoolId(String name) {
        return addonInfo.getPools().stream().filter(it -> it.getName().equals(name)).findFirst()
                .orElseThrow(() -> new RuntimeException(String.format("cannot find pool[name:%s]", name))).getId();
    }

    @Override
    public StorageCapabilities reportCapabilities() {
        return capabilities;
    }

    @Override
    public String allocateSpace(AllocateSpaceSpec aspec) {
        PoolModule pool = allocateFreePool(aspec.getSize());
        if (pool == null) {
            throw new OperationFailureException(operr(ORG_ZSTACK_XINFINI_10022, "no available pool with enough space[%d] and healthy status", aspec.getSize()));
        }

        return buildXInfiniPath(pool.getSpec().getId(), null);
    }

    private PoolModule allocateFreePool(long size) {
        List<PoolModule> pools = getSelfPools();
        return pools.stream()
                .filter(it -> {
                 PoolCapacity poolCapacity = apiHelper.getPoolCapacity(it);
                 return it.getMetadata().getState().getState().equals(MetadataState.active.toString()) && poolCapacity.getAvailableCapacity() > size;})
                .findAny()
                .orElse(null);
    }

    @Override
    public void createVolume(CreateVolumeSpec v, ReturnValueCompletion<VolumeStats> comp) {
        int poolId;
        v.setSize(Math.max(v.getSize(), MIN_SIZE));

        if (v.getAllocatedUrl() == null) {
            PoolModule pool = allocateFreePool(v.getSize());
            if (pool == null) {
                comp.fail(operr(ORG_ZSTACK_XINFINI_10023, "no available pool with enough space[%d] and healthy status", v.getSize()));
                return;
            }
            poolId = pool.getSpec().getId();
        } else {
            poolId = getPoolIdFromPath(v.getAllocatedUrl());
        }

        VolumeModule volModule = apiHelper.createVolume(v.getName(), poolId, convertBytesToMegaBytes(v.getSize()));
        VolumeStats stats = new VolumeStats();
        stats.setInstallPath(buildXInfiniPath(poolId, volModule.getSpec().getId()));
        stats.setSize(SizeUnit.MEGABYTE.toByte(volModule.getSpec().getSizeMb()));
        stats.setActualSize(volModule.getStatus().getAllocatedSizeByte());
        stats.setFormat(VolumeConstant.VOLUME_FORMAT_RAW);
        stats.setRunStatus(volModule.getMetadata().getState().getState());
        comp.success(stats);
    }

    private long convertBytesToMegaBytes(long bytes) {
        if (bytes < 0) {
            throw new IllegalArgumentException("Byte count cannot be negative");
        }
        
        return (long) Math.ceil(bytes / (1024.0 * 1024.0));
    }

    @Override
    public void deleteVolume(String installPath, Completion comp) {
        // xinfini must delete snapshot before deleting volume
        deleteVolumeAndSnapshot(installPath, comp);
    }

    @Override
    public void deleteVolumeAndSnapshot(String installPath, Completion comp) {
        int volId = getVolIdFromPath(installPath);
        apiHelper.deleteVolumeAndSnapshot(volId);
        comp.success();
    }

    @Override
    public void trashVolume(String installPath, Completion comp) {
        // xinfini not support trash yet
        deleteVolume(installPath, comp);
    }

    @Override
    public void cloneVolume(String srcInstallPath, CreateVolumeSpec dst, ReturnValueCompletion<VolumeStats> comp) {
        cloneVolume(srcInstallPath, dst, comp, false);
    }

    private void cloneVolume(String srcInstallPath, CreateVolumeSpec dst, ReturnValueCompletion<VolumeStats> comp, boolean flatten) {
        int snapId = getSnapIdFromPath(srcInstallPath);
        VolumeModule vol = apiHelper.cloneVolume(snapId, dst.getName(), null, flatten, XinfiniVolumeQos.valueOf(dst.getQos()));

        if (SizeUnit.MEGABYTE.toByte(vol.getSpec().getSizeMb()) < dst.getSize()) {
            vol = apiHelper.expandVolume(vol.getSpec().getId(), convertBytesToMegaBytes(dst.getSize()));
        }

        VolumeStats stats = new VolumeStats();
        stats.setInstallPath(buildXInfiniPath(getPoolIdFromPath(srcInstallPath), vol.getSpec().getId()));
        stats.setFormat(VolumeConstant.VOLUME_FORMAT_RAW);
        stats.setSize(SizeUnit.MEGABYTE.toByte(vol.getSpec().getSizeMb()));
        stats.setActualSize(vol.getStatus().getAllocatedSizeByte());
        stats.setParentUri(srcInstallPath);
        comp.success(stats);
    }

    @Override
    public void copyVolume(String srcInstallPath, CreateVolumeSpec dst, ReturnValueCompletion<VolumeStats> comp) {
        cloneVolume(srcInstallPath, dst, comp, true);
    }

    @Override
    public void flattenVolume(String installPath, ReturnValueCompletion<VolumeStats> comp) {
        VolumeModule vol = apiHelper.getVolume(getVolIdFromPath(installPath));
        if (vol.getSpec().getBsSnapId() == 0) {
            logger.info(String.format("volume[%s] has no related snapshot, no need to flatten", installPath));
        } else {
            vol = apiHelper.flattenVolume(getVolIdFromPath(installPath));
        }

        VolumeStats stats = new VolumeStats();
        stats.setInstallPath(installPath);
        stats.setSize(SizeUnit.MEGABYTE.toByte(vol.getSpec().getSizeMb()));
        stats.setActualSize(vol.getStatus().getAllocatedSizeByte());
        stats.setFormat(VolumeConstant.VOLUME_FORMAT_RAW);
        comp.success(stats);
    }

    @Override
    public void stats(String installPath, ReturnValueCompletion<VolumeStats> comp) {
        VolumeModule vol = apiHelper.getVolume(getVolIdFromPath(installPath));
        VolumeStats stats = new VolumeStats();
        stats.setInstallPath(installPath);
        stats.setSize(SizeUnit.MEGABYTE.toByte(vol.getSpec().getSizeMb()));
        stats.setActualSize(vol.getStatus().getAllocatedSizeByte());
        stats.setFormat(VolumeConstant.VOLUME_FORMAT_RAW);
        stats.setParentUri(getParentUri(vol));
        comp.success(stats);
    }

    private String getParentUri(VolumeModule vol) {
        if (vol.getSpec().getBsSnapId() == 0) {
            return null;
        }

        VolumeSnapshotModule vss = apiHelper.getVolumeSnapshot(vol.getSpec().getBsSnapId());
        return buildXInfiniSnapshotPath(vss.getSpec().getPoolId(), vss.getSpec().getBsVolumeId(), vss.getSpec().getId());
    }

    @Override
    public void batchStats(Collection<String> installPath, ReturnValueCompletion<List<VolumeStats>> comp) {
        List<VolumeStats> stats = installPath.stream().map(it -> {
            VolumeModule vol = apiHelper.getVolume(getVolIdFromPath(it));
            VolumeStats s = new VolumeStats();
            s.setInstallPath(it);
            s.setSize(SizeUnit.MEGABYTE.toByte(vol.getSpec().getSizeMb()));
            s.setActualSize(vol.getStatus().getAllocatedSizeByte());
            s.setFormat(VolumeConstant.VOLUME_FORMAT_RAW);
            return s;
        }).collect(Collectors.toList());
        comp.success(stats);
    }

    @Override
    public void expandVolume(String installPath, long size, ReturnValueCompletion<VolumeStats> comp) {
        int id = getVolIdFromPath(installPath);

        VolumeModule vol = apiHelper.expandVolume(id, convertBytesToMegaBytes(size));
        VolumeStats stats = new VolumeStats();
        stats.setInstallPath(installPath);
        stats.setSize(SizeUnit.MEGABYTE.toByte(vol.getSpec().getSizeMb()));
        comp.success(stats);
    }

    @Override
    public void setVolumeQos(BaseVolumeInfo v, Completion comp) {
        if (v.getQos() == null) {
            comp.success();
            return;
        }

        if ((v.getQos().getReadBandwidth() != null && v.getQos().getReadBandwidth() > 0)
                || (v.getQos().getWriteBandwidth() != null && v.getQos().getWriteBandwidth() > 0)
                || (v.getQos().getReadIOPS() != null && v.getQos().getReadIOPS() > 0)
                || v.getQos().getWriteIOPS() != null && v.getQos().getWriteIOPS() > 0) {
            throw new OperationFailureException(operr(ORG_ZSTACK_XINFINI_10024, "xinfini only support set total qos"));
        }

        apiHelper.setVolumeQos(getVolIdFromPath(v.getInstallPath()), XinfiniVolumeQos.valueOf(v.getQos()));
        comp.success();
    }

    @Override
    public void deleteVolumeQos(BaseVolumeInfo v, Completion comp) {
        apiHelper.deleteVolumeQos(getVolIdFromPath(v.getInstallPath()));
        comp.success();
    }

    @Override
    public void export(ExportSpec espec, VolumeProtocol protocol, ReturnValueCompletion<RemoteTarget> comp) {
        if (protocol == VolumeProtocol.NVMEoF) {
            // TODO
            comp.fail(operr(ORG_ZSTACK_XINFINI_10025, "not support export nvmeof yet"));
        } else if (protocol == VolumeProtocol.iSCSI) {
            IscsiRemoteTarget target = exportIscsi(espec);
            comp.success(target);
        } else {
            throw new RuntimeException("unsupport target " + protocol.name());
        }
    }


    synchronized IscsiRemoteTarget exportIscsi(ExportSpec espec) {
        return createIscsiRemoteTarget(espec.getClientMnIp(), espec.getClientQualifiedName(), espec.getInstallPath());
    }

    private VolumeModule cloneVolumeIfNotExist(int snapId, String dstVolumeName) {
        VolumeModule vol = apiHelper.queryVolumeByNameAndSnapId(dstVolumeName, snapId);
        if (vol != null) {
            return vol;
        }
        vol = apiHelper.cloneVolume(snapId, dstVolumeName, null, false, null);
        return vol;
    }

    private IscsiRemoteTarget createIscsiRemoteTarget(String clientIp, String clientIqn, String installPath) {
        int volId;
        if (installPath.contains("@")) {
            int snapId = getSnapIdFromPath(installPath);
            VolumeModule vol = cloneVolumeIfNotExist(snapId, buildSnapshotExportVolumeName(snapId));
            volId = vol.getSpec().getId();
        } else {
            volId = getVolIdFromPath(installPath);
        }
        IscsiClientGroupModule group;
        IscsiClientModule clientModule;
        clientModule = apiHelper.queryIscsiClientByIqn(clientIqn);
        if (clientModule != null) {
            group = apiHelper.getIscsiClientGroup(clientModule.getSpec().getIscsiClientGroupId());
            logger.info(String.format("iscsi client[code:%s] exist, use related client group[name:%s]",
                    clientModule.getSpec().getCode(), group.getSpec().getName()));
        } else {
            // create group and client together
            List<IscsiGatewayModule> iscsiGateways = apiHelper.queryIscsiGateways();
            List<Integer> gatewayIds = iscsiGateways.stream()
                    .map(IscsiGatewayModule::getSpec)
                    .map(IscsiGatewayModule.IscsiGatewaySpec::getId)
                    .collect(Collectors.toList());

            group = apiHelper.createIscsiClientGroup(buildIscsiClientGroupName(clientIp), gatewayIds, Collections.singletonList(clientIqn));
        }

        apiHelper.addVolumeClientGroupMapping(volId, group.getSpec().getId());
        List<IscsiGatewayClientGroupMappingModule> mappings = apiHelper.queryIscsiGatewayClientGroupMappingByGroupId(group.getSpec().getId());
        List<Integer> gatewayIds = mappings.stream()
                .map(IscsiGatewayClientGroupMappingModule::getSpec)
                .map(IscsiGatewayClientGroupMappingModule.IscsiGatewayClientGroupMappingSpec::getIscsiGatewayId)
                .collect(Collectors.toList());
        List<IscsiGatewayModule> groupRelatedGateways = apiHelper.queryIscsiGatewaysByIds(gatewayIds)
                        .stream()
                        .filter(v -> IscsiNodeState.ACTIVE.toString().equals(v.getStatus().getNodeState()))
                        .collect(Collectors.toList());

        if (groupRelatedGateways.isEmpty()) {
            throw new OperationFailureException(operr(ORG_ZSTACK_XINFINI_10026, "no active gateway found for client[%s]", clientIqn));
        }

        // refresh client
        clientModule = apiHelper.queryIscsiClientByIqn(clientIqn);

        IscsiRemoteTarget target = new IscsiRemoteTarget();
        target.setPort(groupRelatedGateways.get(0).getSpec().getPort());
        target.setTransport("tcp");
        target.setIqn(clientModule.getStatus().getTargetIqns().get(0));
        target.setIp(groupRelatedGateways.stream().map(it -> it.getSpec().getIps().get(0)).collect(Collectors.joining(",")));
        target.setDiskId(apiHelper.getVolume(volId).getSpec().getSerial());
        target.setDiskIdType(IscsiRemoteTarget.DiskIdType.serial.toString());
        return target;
    }

    @Override
    public void unexport(ExportSpec espec, RemoteTarget remoteTarget, VolumeProtocol protocol, Completion comp) {
        if (protocol == VolumeProtocol.NVMEoF) {
            comp.fail(operr(ORG_ZSTACK_XINFINI_10027, "not support unexport nvmeof yet"));
        } else if (protocol == VolumeProtocol.iSCSI) {
            unexportIscsi(espec.getInstallPath(), espec.getClientQualifiedName());
        } else {
            comp.fail(operr(ORG_ZSTACK_XINFINI_10028, "unsupported protocol %s", protocol.name()));
            return;
        }
        comp.success();
    }

    private synchronized void unexportIscsi(String source, String clientIqn) {
        int volId;
        if (source.contains("@")) {
            int snapId = getSnapIdFromPath(source);
            VolumeModule vol = apiHelper.queryVolumeByNameAndSnapId(buildSnapshotExportVolumeName(snapId), snapId);
            if (vol == null) {
                return;
            }

            volId = vol.getSpec().getId();
        } else {
            volId = getVolIdFromPath(source);
        }

        IscsiClientModule clientModule = apiHelper.queryIscsiClientByIqn(clientIqn);
        if (clientModule == null) {
            return;
        }

        VolumeClientGroupMappingModule mapping = apiHelper.queryVolumeClientGroupMappingByGroupIdAndVolId(clientModule.getSpec().getIscsiClientGroupId(), volId);
        if (mapping == null) {
            return;
        }

        retry(() -> apiHelper.deleteVolumeClientGroupMapping(mapping.getSpec().getId()));

        if (source.contains("@")) {
            apiHelper.deleteVolume(volId, true);
        }
    }

    @Override
    public void createSnapshot(CreateVolumeSnapshotSpec spec, ReturnValueCompletion<VolumeSnapshotStats> comp) {
        VolumeSnapshotModule snapshot = apiHelper.createVolumeSnapshot(getVolIdFromPath(spec.getVolumeInstallPath()), spec.getName());
        VolumeSnapshotStats stats = new VolumeSnapshotStats();
        stats.setInstallPath(buildXInfiniSnapshotPath(spec.getVolumeInstallPath(), snapshot.getSpec().getId()));
        stats.setActualSize(SizeUnit.MEGABYTE.toByte(snapshot.getSpec().getSizeMb()));
        comp.success(stats);
    }

    @Override
    public void deleteSnapshot(String installPath, Completion comp) {
        apiHelper.deleteVolumeSnapshot(getSnapIdFromPath(installPath));
        comp.success();
    }

    @Override
    public void expungeSnapshot(String installPath, Completion comp) {
        deleteSnapshot(installPath, comp);
    }

    @Override
    public void revertVolumeSnapshot(String snapshotInstallPath, ReturnValueCompletion<VolumeStats> comp) {
        int volId = getVolIdFromPath(snapshotInstallPath);
        int snapId = getSnapIdFromPath(snapshotInstallPath);
        VolumeModule vol = apiHelper.rollbackSnapshot(volId, snapId);
        VolumeStats stats = new VolumeStats();
        stats.setInstallPath(buildXInfiniPath(vol.getSpec().getPoolId(), vol.getSpec().getId()));
        stats.setSize(SizeUnit.MEGABYTE.toByte(vol.getSpec().getSizeMb()));
        stats.setActualSize(vol.getStatus().getAllocatedSizeByte());
        comp.success(stats);
    }

    @Override
    public String validateConfig(String config) {
        return config;
    }

    @Override
    public void setTrashExpireTime(int timeInSeconds, Completion completion) {
        //TODO
        completion.success();
    }

    @Override
    public void onFirstAdditionConfigure(Completion completion) {
        completion.success();
    }

    @Override
    public long alignSize(long size) {
        return SizeUnit.MEGABYTE.toByte(convertBytesToMegaBytes(size));
    }

    public void cleanActiveRecord(VolumeInventory vol) {

    }
    private void retry(Runnable r) {
        retry(r, 3);
    }

    private void retry(Runnable r, int retry) {
        // retry is the swallowing variant of retryOrThrow: give up silently after the last attempt
        try {
            retryOrThrow(r, retry);
        } catch (RuntimeException ignored) {
        }
    }

    private void retryOrThrow(Runnable r) {
        retryOrThrow(r, 3);
    }

    private void retryOrThrow(Runnable r, int retry) {
        RuntimeException lastError = null;
        for (int i = 0; i < retry; i++) {
            try {
                r.run();
                return;
            } catch (RuntimeException e) {
                lastError = e;
                logger.warn("runnable failed, try ", e);
                try {
                    TimeUnit.SECONDS.sleep(3);
                } catch (InterruptedException ignore) {}
            }
        }

        if (lastError != null) {
            throw lastError;
        }
    }
}
