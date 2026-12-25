package org.zstack.storage.ceph.primary;

import org.apache.commons.lang.StringUtils;
import org.apache.logging.log4j.ThreadContext;
import org.apache.logging.log4j.util.Strings;
import org.springframework.beans.factory.annotation.Autowired;
import org.zstack.core.CoreGlobalProperty;
import org.zstack.core.Platform;
import org.zstack.core.agent.AgentConstant;
import org.zstack.core.asyncbatch.While;
import org.zstack.core.cloudbus.CloudBusCallBack;
import org.zstack.core.cloudbus.CloudBusListCallBack;
import org.zstack.core.componentloader.PluginRegistry;
import org.zstack.core.db.Q;
import org.zstack.core.db.SQL;
import org.zstack.core.db.SQLBatch;
import org.zstack.core.db.SimpleQuery;
import org.zstack.core.db.SimpleQuery.Op;
import org.zstack.core.thread.*;
import org.zstack.core.trash.StorageTrash;
import org.zstack.core.trash.TrashType;
import org.zstack.core.upgrade.GrayVersion;
import org.zstack.core.workflow.FlowChainBuilder;
import org.zstack.core.workflow.ShareFlow;
import org.zstack.header.Constants;
import org.zstack.header.HasThreadContext;
import org.zstack.header.agent.CancelCommand;
import org.zstack.header.agent.ReloadableCommand;
import org.zstack.header.cluster.ClusterVO;
import org.zstack.header.cluster.ClusterVO_;
import org.zstack.header.core.*;
import org.zstack.header.core.progress.TaskProgressRange;
import org.zstack.header.core.trash.InstallPathRecycleInventory;
import org.zstack.header.core.trash.TrashCleanupResult;
import org.zstack.header.core.validation.Validation;
import org.zstack.header.core.workflow.*;
import org.zstack.header.errorcode.ErrorCode;
import org.zstack.header.errorcode.ErrorCodeList;
import org.zstack.header.errorcode.OperationFailureException;
import org.zstack.header.errorcode.SysErrors;
import org.zstack.header.exception.CloudRuntimeException;
import org.zstack.header.host.*;
import org.zstack.header.image.ImageBackupStorageRefInventory;
import org.zstack.header.image.ImageConstant.ImageMediaType;
import org.zstack.header.image.ImageInventory;
import org.zstack.header.image.ImageStatus;
import org.zstack.header.image.ImageVO;
import org.zstack.header.log.NoLogging;
import org.zstack.header.message.APIMessage;
import org.zstack.header.message.Message;
import org.zstack.header.message.MessageReply;
import org.zstack.header.rest.RESTFacade;
import org.zstack.header.storage.backup.*;
import org.zstack.header.storage.primary.*;
import org.zstack.header.storage.primary.VolumeSnapshotCapability.VolumeSnapshotArrangementType;
import org.zstack.header.storage.snapshot.*;
import org.zstack.header.tag.SystemTagVO;
import org.zstack.header.tag.SystemTagVO_;
import org.zstack.header.vm.VmInstanceSpec;
import org.zstack.header.vm.VmInstanceSpec.ImageSpec;
import org.zstack.header.vm.VmInstanceVO;
import org.zstack.header.vm.VmInstanceVO_;
import org.zstack.header.vo.ResourceVO;
import org.zstack.header.volume.*;
import org.zstack.header.volume.encryption.*;
import org.zstack.identity.AccountManager;
import org.zstack.kvm.*;
import org.zstack.kvm.KvmSetupSelfFencerExtensionPoint.KvmCancelSelfFencerParam;
import org.zstack.kvm.KvmSetupSelfFencerExtensionPoint.KvmSetupSelfFencerParam;
import org.zstack.resourceconfig.ResourceConfigFacade;
import org.zstack.storage.backup.sftp.GetSftpBackupStorageDownloadCredentialMsg;
import org.zstack.storage.backup.sftp.GetSftpBackupStorageDownloadCredentialReply;
import org.zstack.storage.backup.sftp.SftpBackupStorageConstant;
import org.zstack.storage.ceph.*;
import org.zstack.storage.ceph.CephMonBase.PingResult;
import org.zstack.storage.ceph.backup.CephBackupStorageVO;
import org.zstack.storage.ceph.backup.CephBackupStorageVO_;
import org.zstack.storage.ceph.primary.CephPrimaryStorageMonBase.PingOperationFailure;
import org.zstack.storage.ceph.primary.capacity.CephOsdGroupCapacityHelper;
import org.zstack.storage.primary.*;
import org.zstack.storage.snapshot.DeleteVolumeSnapshotGC;
import org.zstack.storage.snapshot.VolumeSnapshotGlobalConfig;
import org.zstack.storage.volume.VolumeEncryptionKeyHelper;
import org.zstack.storage.volume.VolumeErrors;
import org.zstack.storage.volume.VolumeSystemTags;
import org.zstack.tag.ImageEncryptionSystemTags;
import org.zstack.tag.SystemTag;
import org.zstack.tag.SystemTagCreator;
import org.zstack.tag.TagManager;
import org.zstack.utils.*;
import org.zstack.utils.function.Function;
import org.zstack.utils.gson.JSONObjectUtil;
import org.zstack.utils.logging.CLogger;
import org.zstack.utils.network.IPv6NetworkUtils;
import org.zstack.utils.network.NetworkUtils;

import java.io.Serializable;
import java.net.URI;
import java.net.URISyntaxException;
import java.util.*;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.stream.Collectors;

import static org.zstack.core.Platform.i18n;
import static org.zstack.core.Platform.operr;
import static org.zstack.core.progress.ProgressReportService.*;
import static org.zstack.longjob.LongJobUtils.buildErrIfCanceled;
import static org.zstack.utils.CollectionDSL.*;
import static org.zstack.utils.clouderrorcode.CloudOperationsErrorCode.*;

/**
 * Created by frank on 7/28/2015.
 */
public class CephPrimaryStorageBase extends PrimaryStorageBase {
    private static final CLogger logger = Utils.getLogger(CephPrimaryStorageBase.class);

    @Autowired
    private RESTFacade restf;
    @Autowired
    private ThreadFacade thdf;
    @Autowired
    private CephImageCacheCleaner imageCacheCleaner;
    @Autowired
    private AccountManager acntMgr;
    @Autowired
    private PluginRegistry pluginRgty;
    @Autowired
    private StorageTrash trash;
    @Autowired
    private PoolUsageReport poolUsageCollector;
    @Autowired
    protected PrimaryStoragePhysicalCapacityManager psPhysicalCapacityMgr;
    @Autowired
    private TagManager tagMgr;
    @Autowired
    private ResourceConfigFacade rcf;


    public CephPrimaryStorageBase() {
    }

    static class ReconnectMonLock {
        AtomicBoolean hold = new AtomicBoolean(false);

        boolean lock() {
            return hold.compareAndSet(false, true);
        }

        void unlock() {
            hold.set(false);
        }
    }

    ReconnectMonLock reconnectMonLock = new ReconnectMonLock();

    private final String queueId = "Ceph-" + self.getUuid();

    private CephOsdGroupCapacityHelper osdHelper;

    protected RunInQueue inQueue() {
        return new RunInQueue(queueId, thdf, getCephSyncLevel());
    }

    protected int getCephSyncLevel() {
        return CephGlobalConfig.CEPH_SYNC_LEVEL.value(Integer.class);
    }

    public static class AgentCommand {
        String fsId;
        String uuid;
        public String monUuid;
        String token;
        String tpTimeout;
        String monIp;

        public String getMonIp() {
            return monIp;
        }

        public void setMonIp(String monIp) {
            this.monIp = monIp;
        }

        public String getTpTimeout() {
            return tpTimeout;
        }

        public void setTpTimeout(String tpTimeout) {
            this.tpTimeout = tpTimeout;
        }

        public String getToken() {
            return token;
        }

        public void setToken(String token) {
            this.token = token;
        }

        public String getMonUuid() {
            return monUuid;
        }

        public void setMonUuid(String monUuid) {
            this.monUuid = monUuid;
        }

        public String getFsId() {
            return fsId;
        }

        public void setFsId(String fsId) {
            this.fsId = fsId;
        }

        public String getUuid() {
            return uuid;
        }

        public void setUuid(String uuid) {
            this.uuid = uuid;
        }
    }

    public static class AgentResponse extends CephMonBase.AgentResponse {
        Long totalCapacity;
        Long availableCapacity;
        List<CephPoolCapacity> poolCapacities;
        String type;

        public AgentResponse() {
            if (CoreGlobalProperty.UNIT_TEST_ON) {
                type = CephConstants.CEPH_MANUFACTURER_OPENSOURCE;
            }
        }

        public Long getTotalCapacity() {
            return totalCapacity;
        }

        public void setTotalCapacity(Long totalCapacity) {
            this.totalCapacity = totalCapacity;
        }

        public Long getAvailableCapacity() {
            return availableCapacity;
        }

        public void setAvailableCapacity(Long availableCapacity) {
            this.availableCapacity = availableCapacity;
        }

        public List<CephPoolCapacity> getPoolCapacities() {
            return poolCapacities;
        }

        public void setPoolCapacities(List<CephPoolCapacity> poolCapacities) {
            this.poolCapacities = poolCapacities;
        }

        public String getType() {
            return type;
        }

        public void setType(String type) {
            this.type = type;
        }
    }

    public static class AddPoolCmd extends AgentCommand {
        public String poolName;
        public boolean isCreate;
    }

    public static class AddPoolRsp extends AgentResponse {
    }

    public static class DeletePoolRsp extends AgentResponse {
    }

    public static class GetVolumeSizeCmd extends AgentCommand {
        public String volumeUuid;
        public String installPath;
    }

    public static class GetBatchVolumeSizeCmd extends AgentCommand {
        public Map<String, String> volumeUuidInstallPaths;
    }

    public static class GetVolumeSnapshotSizeCmd extends AgentCommand {
        public String volumeSnapshotUuid;
        public String installPath;
    }

    public static class GetVolumeSizeRsp extends AgentResponse {
        public Long size;
        public Long actualSize;
    }

    public static class GetBatchVolumeSizeRsp extends AgentResponse {
        public Map<String, Long> actualSizes;
    }

    public static class GetVolumeSnapshotSizeRsp extends AgentResponse {
        public Long size;
        public Long actualSize;
    }

    public static class Pool {
        String name;
        boolean predefined;
    }

    public static class InitCmd extends AgentCommand {
        List<Pool> pools;
        Boolean nocephx = false;

        public List<Pool> getPools() {
            return pools;
        }

        public void setPools(List<Pool> pools) {
            this.pools = pools;
        }

        public Boolean getNocephx() {
            return nocephx;
        }

        public void setNocephx(Boolean nocephx) {
            this.nocephx = nocephx;
        }
    }

    public static class InitRsp extends AgentResponse {
        String fsid;
        String userKey;
        String manufacturer;

        public String getUserKey() {
            return userKey;
        }

        public void setUserKey(String userKey) {
            this.userKey = userKey;
        }

        public String getFsid() {
            return fsid;
        }

        public void setFsid(String fsid) {
            this.fsid = fsid;
        }

        public String getManufacturer() {
            return manufacturer;
        }

        public void setManufacturer(String manufacturer) {
            this.manufacturer = manufacturer;
        }
    }

    public static class CheckCmd extends AgentCommand {
        List<Pool> pools;

        public List<Pool> getPools() {
            return pools;
        }

        public void setPools(List<Pool> pools) {
            this.pools = pools;
        }
    }

    public static class CheckRsp extends AgentResponse{

    }

    public static class CreateEmptyVolumeCmd extends AgentCommand {
        String installPath;
        long size;
        boolean shareable;
        boolean skipIfExisting;
        String format = VolumeConstant.VOLUME_FORMAT_RAW;

        public boolean isShareable() {
            return shareable;
        }

        public void setShareable(boolean shareable) {
            this.shareable = shareable;
        }

        public String getInstallPath() {
            return installPath;
        }

        public void setInstallPath(String installPath) {
            this.installPath = installPath;
        }

        public long getSize() {
            return size;
        }

        public void setSize(long size) {
            this.size = size;
        }

        public void setSkipIfExisting(boolean skipIfExisting) {
            this.skipIfExisting = skipIfExisting;
        }

        public boolean isSkipIfExisting() {
            return skipIfExisting;
        }

        public String getFormat() {
            return format;
        }

        public void setFormat(String format) {
            this.format = format;
        }
    }

    public static class CreateEmptyVolumeRsp extends AgentResponse {
        public String installPath;
        public Long actualSize;

        public String getInstallPath() {
            return installPath;
        }

        public void setInstallPath(String installPath) {
            this.installPath = installPath;
        }
    }

    public static class DeleteCmd extends AgentCommand {
        String installPath;
        long expirationTime;

        public long getExpirationTime() {
            return expirationTime;
        }

        public void setExpirationTime(long expirationTime) {
            this.expirationTime = expirationTime;
        }

        public String getInstallPath() {
            return installPath;
        }

        public void setInstallPath(String installPath) {
            this.installPath = installPath;
        }
    }

    public static class DeleteRsp extends AgentResponse {
        public boolean inUse;
        public ErrorCode buildErrorCode() {
            if (inUse) {
                return Platform.err(ORG_ZSTACK_STORAGE_CEPH_PRIMARY_10000, VolumeErrors.VOLUME_IN_USE, getError());
            }
            return super.buildErrorCode();
        }
    }

    public static class ResizeVolumeCmd extends AgentCommand {
        private String installPath;
        private long size;
        private boolean force;

        public String getInstallPath() {
            return installPath;
        }

        public void setInstallPath(String installPath) {
            this.installPath = installPath;
        }

        public long getSize() {
            return size;
        }

        public void setSize(long size) {
            this.size = size;
        }

        public boolean isForce() {
            return force;
        }

        public void setForce(boolean force) {
            this.force = force;
        }
    }

    public static class ResizeVolumeRsp extends AgentResponse {
        private long size;

        public long getSize() {
            return size;
        }

        public void setSize(long size) {
            this.size = size;
        }
    }

    public static final String RESIZE_VOLUME_PATH = "/ceph/primarystorage/volume/resize";

    public static class CloneCmd extends AgentCommand {
        String srcPath;
        String dstPath;

        public String getSrcPath() {
            return srcPath;
        }

        public void setSrcPath(String srcPath) {
            this.srcPath = srcPath;
        }

        public String getDstPath() {
            return dstPath;
        }

        public void setDstPath(String dstPath) {
            this.dstPath = dstPath;
        }
    }

    public static class CloneRsp extends AgentResponse {
        public Long size;
        public Long actualSize;
        public String installPath;

        public String getInstallPath() {
            return installPath;
        }

        public void setInstallPath(String installPath) {
            this.installPath = installPath;
        }
    }

    public static class FlattenCmd extends AgentCommand implements HasThreadContext {
        String path;

        public String getPath() {
            return path;
        }

        public void setPath(String path) {
            this.path = path;
        }
    }

    public static class FlattenRsp extends AgentResponse {

    }

    public static class SftpDownloadCmd extends AgentCommand {
        String sshKey;
        String hostname;
        String username;
        int sshPort;
        String backupStorageInstallPath;
        String primaryStorageInstallPath;
        boolean shareable;

        public boolean isShareable() {
            return shareable;
        }

        public void setShareable(boolean shareable) {
            this.shareable = shareable;
        }

        public String getUsername() {
            return username;
        }

        public void setUsername(String username) {
            this.username = username;
        }

        public int getSshPort() {
            return sshPort;
        }

        public void setSshPort(int sshPort) {
            this.sshPort = sshPort;
        }

        public String getSshKey() {
            return sshKey;
        }

        public void setSshKey(String sshKey) {
            this.sshKey = sshKey;
        }

        public String getHostname() {
            return hostname;
        }

        public void setHostname(String hostname) {
            this.hostname = hostname;
        }

        public String getBackupStorageInstallPath() {
            return backupStorageInstallPath;
        }

        public void setBackupStorageInstallPath(String backupStorageInstallPath) {
            this.backupStorageInstallPath = backupStorageInstallPath;
        }

        public String getPrimaryStorageInstallPath() {
            return primaryStorageInstallPath;
        }

        public void setPrimaryStorageInstallPath(String primaryStorageInstallPath) {
            this.primaryStorageInstallPath = primaryStorageInstallPath;
        }
    }

    public static class SftpDownloadRsp extends AgentResponse {
    }

    public static class SftpUpLoadCmd extends AgentCommand implements HasThreadContext{
        String sendCommandUrl;
        String primaryStorageInstallPath;
        String backupStorageInstallPath;
        String hostname;
        String username;
        String sshKey;
        int sshPort;

        public String getUsername() {
            return username;
        }

        public void setUsername(String username) {
            this.username = username;
        }

        public int getSshPort() {
            return sshPort;
        }

        public void setSshPort(int sshPort) {
            this.sshPort = sshPort;
        }

        public String getPrimaryStorageInstallPath() {
            return primaryStorageInstallPath;
        }

        public void setPrimaryStorageInstallPath(String primaryStorageInstallPath) {
            this.primaryStorageInstallPath = primaryStorageInstallPath;
        }

        public String getBackupStorageInstallPath() {
            return backupStorageInstallPath;
        }

        public void setBackupStorageInstallPath(String backupStorageInstallPath) {
            this.backupStorageInstallPath = backupStorageInstallPath;
        }

        public String getHostname() {
            return hostname;
        }

        public void setHostname(String hostname) {
            this.hostname = hostname;
        }

        public String getSshKey() {
            return sshKey;
        }

        public void setSshKey(String sshKey) {
            this.sshKey = sshKey;
        }

        public void setSendCommandUrl(String sendCommandUrl) {
            this.sendCommandUrl = sendCommandUrl;
        }

        public String getSendCommandUrl() {
            return sendCommandUrl;
        }
    }

    public static class SftpUploadRsp extends AgentResponse {
    }

    public static class CreateSnapshotCmd extends AgentCommand {
        boolean skipOnExisting;
        String snapshotPath;
        String volumeUuid;
        String name;
        String description;

        public String getVolumeUuid() {
            return volumeUuid;
        }

        public void setVolumeUuid(String volumeUuid) {
            this.volumeUuid = volumeUuid;
        }

        public boolean isSkipOnExisting() {
            return skipOnExisting;
        }

        public void setSkipOnExisting(boolean skipOnExisting) {
            this.skipOnExisting = skipOnExisting;
        }

        public String getSnapshotPath() {
            return snapshotPath;
        }

        public void setSnapshotPath(String snapshotPath) {
            this.snapshotPath = snapshotPath;
        }

        public String getName() {
            return name;
        }

        public void setName(String name) {
            this.name = name;
        }

        public String getDescription() {
            return description;
        }

        public void setDescription(String description) {
            this.description = description;
        }
    }

    public static class CreateSnapshotRsp extends AgentResponse {
        Long size;
        Long actualSize;
        String installPath;

        public String getInstallPath() {
            return installPath;
        }

        public void setInstallPath(String installPath) {
            this.installPath = installPath;
        }

        public Long getActualSize() {
            return actualSize;
        }

        public void setActualSize(Long actualSize) {
            this.actualSize = actualSize;
        }

        public long getSize() {
            return size;
        }

        public void setSize(long size) {
            this.size = size;
        }
    }

    public static class UpdateSnapshotCmd extends AgentCommand {
        String snapshotPath;
        String name;
        String description;

        public String getSnapshotPath() {
            return snapshotPath;
        }

        public void setSnapshotPath(String snapshotPath) {
            this.snapshotPath = snapshotPath;
        }

        public String getName() {
            return name;
        }

        public void setName(String name) {
            this.name = name;
        }

        public String getDescription() {
            return description;
        }

        public void setDescription(String description) {
            this.description = description;
        }
    }

    public static class UpdateSnapshotRsp extends AgentResponse {
    }

    public static class DeleteSnapshotCmd extends AgentCommand {
        String snapshotPath;

        public String getSnapshotPath() {
            return snapshotPath;
        }

        public void setSnapshotPath(String snapshotPath) {
            this.snapshotPath = snapshotPath;
        }
    }

    public static class DeleteSnapshotRsp extends AgentResponse {
    }

    public static class ProtectSnapshotCmd extends AgentCommand {
        String snapshotPath;
        boolean ignoreError;

        public boolean isIgnoreError() {
            return ignoreError;
        }

        public void setIgnoreError(boolean ignoreError) {
            this.ignoreError = ignoreError;
        }

        public String getSnapshotPath() {
            return snapshotPath;
        }

        public void setSnapshotPath(String snapshotPath) {
            this.snapshotPath = snapshotPath;
        }
    }

    public static class ProtectSnapshotRsp extends AgentResponse {
    }

    public static class UnprotectedSnapshotCmd extends AgentCommand {
        String snapshotPath;

        public String getSnapshotPath() {
            return snapshotPath;
        }

        public void setSnapshotPath(String snapshotPath) {
            this.snapshotPath = snapshotPath;
        }
    }

    public static class UnprotectedSnapshotRsp extends AgentResponse {
    }

    public static class CpCmd extends AgentCommand implements HasThreadContext {
        Integer rbdConcurrentManagementOps;
        String sendCommandUrl;
        String resourceUuid;
        String srcPath;
        String dstPath;
        boolean shareable;
        boolean skipIfExisting;
    }

    public static class CpRsp extends AgentResponse {
        public Long size;
        public Long actualSize;
        public String installPath;
    }

    public static class RollbackSnapshotCmd extends AgentCommand implements HasThreadContext {
        String snapshotPath;
        double capacityThreshold;

        public String getSnapshotPath() {
            return snapshotPath;
        }

        public void setSnapshotPath(String snapshotPath) {
            this.snapshotPath = snapshotPath;
        }

        public void setCapacityThreshold(double capacityThreshold) {
            this.capacityThreshold = capacityThreshold;
        }

        public double getCapacityThreshold() {
            return capacityThreshold;
        }
    }

    public static class RollbackSnapshotRsp extends AgentResponse {
        @Validation
        long size;

        public long getSize() {
            return size;
        }

        public void setSize(long size) {
            this.size = size;
        }
    }

    public static class CheckIsBitsExistingCmd extends AgentCommand {
        String installPath;

        public void setInstallPath(String installPath) {
            this.installPath = installPath;
        }

        public String getInstallPath() {
            return installPath;
        }
    }

    public static class CheckHostStorageConnectionCmd extends AgentCommand implements Serializable {
        public List<String> poolNames;
        public String hostUuid;
        public String userKey;
        int storageCheckerTimeout;
        @NoLogging(type = NoLogging.Type.Uri)
        public List<String> monUrls;

        public List<String> getPoolNames() {
            return poolNames;
        }

        public void setPoolNames(List<String> poolNames) {
            this.poolNames = poolNames;
        }

        public String getHostUuid() {
            return hostUuid;
        }

        public void setHostUuid(String hostUuid) {
            this.hostUuid = hostUuid;
        }

        public String getUserKey() {
            return userKey;
        }

        public void setUserKey(String userKey) {
            this.userKey = userKey;
        }

        public int getStorageCheckerTimeout() {
            return storageCheckerTimeout;
        }

        public void setStorageCheckerTimeout(int storageCheckerTimeout) {
            this.storageCheckerTimeout = storageCheckerTimeout;
        }

        public List<String> getMonUrls() {
            return monUrls;
        }

        public void setMonUrls(List<String> monUrls) {
            this.monUrls = monUrls;
        }
    }

    public static class CheckHostStorageConnectionRsp extends AgentResponse {

    }

    public static class CreateKvmSecretCmd extends KVMAgentCommands.AgentCommand {
        @GrayVersion(value = "5.0.0")
        String userKey;
        @GrayVersion(value = "5.0.0")
        String uuid;

        public String getUserKey() {
            return userKey;
        }

        public void setUserKey(String userKey) {
            this.userKey = userKey;
        }

        public String getUuid() {
            return uuid;
        }

        public void setUuid(String uuid) {
            this.uuid = uuid;
        }
    }

    public static class CreateKvmSecretRsp extends AgentResponse {

    }

    public static class DeletePoolCmd extends AgentCommand {
        List<String> poolNames;

        public List<String> getPoolNames() {
            return poolNames;
        }

        public void setPoolNames(List<String> poolNames) {
            this.poolNames = poolNames;
        }
    }

    public static class KvmSetupSelfFencerCmd extends AgentCommand implements Serializable {
        public List<String> poolNames;
        public String hostUuid;
        public long interval;
        public int maxAttempts;
        public int storageCheckerTimeout;
        public String userKey;
        @NoLogging(type = NoLogging.Type.Uri)
        public List<String> monUrls;
        public String strategy;
        public String manufacturer;
        public List<String> fencers;
    }

    public static class KvmCancelSelfFencerCmd extends AgentCommand {
        public String hostUuid;
    }

    public static class GetFactsCmd extends AgentCommand {
    }

    public static class GetFactsRsp extends AgentResponse {
        public String fsid;
        public String monAddr;
        public List<String> ipAddresses;
    }

    public static class DeleteImageCacheCmd extends AgentCommand {
        public String imagePath;
        public String snapshotPath;
    }

    public static class PurgeSnapshotCmd extends AgentCommand {
        public String volumePath;
    }

    public static class PurgeSnapshotRsp extends AgentResponse {

    }

    public static class GetVolumeWatchersCmd extends AgentCommand {
        public String volumePath;
    }

    public static class GetVolumeWatchersRsp extends AgentResponse {
        public List<String> watchers;
    }

    public static class GetBackingChainCmd extends AgentCommand {
        public String volumePath;
    }

    public static class GetBackingChainRsp extends AgentResponse {
        public List<String> backingChain;

        public long totalSize;
    }

    public static class DeleteVolumeChainCmd extends AgentCommand {
        public List<String> installPaths;
    }

    public static class DeleteVolumeChainRsp extends AgentResponse {
        public List<String> undeletedInstallPaths;
    }

    public static class CleanTrashCmd extends AgentCommand {
        public List<String> pools;
        public boolean force;
    }

    public static class CleanTrashRsp extends AgentResponse {
        public Map<String, List<String>> pool2TrashResult;
    }

    public static class CephToCephMigrateVolumeSegmentCmd extends AgentCommand implements HasThreadContext, Serializable {
        String parentUuid;
        String resourceUuid;
        String srcInstallPath;
        String dstInstallPath;
        String dstMonHostname;
        String dstMonSshUsername;
        @NoLogging
        String dstMonSshPassword;
        int dstMonSshPort;
        @NoLogging
        public List<MigrationMonCandidate> dstMonCandidates;

        public String getParentUuid() {
            return parentUuid;
        }

        public void setParentUuid(String parentUuid) {
            this.parentUuid = parentUuid;
        }

        public String getResourceUuid() {
            return resourceUuid;
        }

        public void setResourceUuid(String resourceUuid) {
            this.resourceUuid = resourceUuid;
        }

        public String getSrcInstallPath() {
            return srcInstallPath;
        }

        public void setSrcInstallPath(String srcInstallPath) {
            this.srcInstallPath = srcInstallPath;
        }

        public String getDstInstallPath() {
            return dstInstallPath;
        }

        public void setDstInstallPath(String dstInstallPath) {
            this.dstInstallPath = dstInstallPath;
        }

        public String getDstMonHostname() {
            return dstMonHostname;
        }

        public void setDstMonHostname(String dstMonHostname) {
            this.dstMonHostname = dstMonHostname;
        }

        public String getDstMonSshUsername() {
            return dstMonSshUsername;
        }

        public void setDstMonSshUsername(String dstMonSshUsername) {
            this.dstMonSshUsername = dstMonSshUsername;
        }

        public String getDstMonSshPassword() {
            return dstMonSshPassword;
        }

        public void setDstMonSshPassword(String dstMonSshPassword) {
            this.dstMonSshPassword = dstMonSshPassword;
        }

        public int getDstMonSshPort() {
            return dstMonSshPort;
        }

        public void setDstMonSshPort(int dstMonSshPort) {
            this.dstMonSshPort = dstMonSshPort;
        }
    }

    public static class MigrationMonCandidate implements Serializable {
        public String monUuid;
        public String ip;
        public String networkType;
        public String sshUsername;
        @NoLogging
        public String sshPassword;
        public int sshPort;

        MigrationMonCandidate(CephPrimaryStorageMonVO mon, String ip, String networkType) {
            this.monUuid = mon.getUuid();
            this.ip = ip;
            this.networkType = networkType;
            this.sshUsername = mon.getSshUsername();
            this.sshPassword = mon.getSshPassword();
            this.sshPort = mon.getSshPort();
        }
    }

    // common response of storage migration
    public static class StorageMigrationRsp extends AgentResponse {
        public boolean networkPrecheckFailed;

        @Override
        public ErrorCode buildErrorCode() {
            if (!isSuccess() && networkPrecheckFailed) {
                return Platform.err(ORG_ZSTACK_STORAGE_CEPH_10024, CephErrors.MIGRATION_NETWORK_PRECHECK_FAILED,
                        "operation error, because:%s", getError());
            }
            return super.buildErrorCode();
        }
    }

    public static class GetVolumeSnapInfosCmd extends AgentCommand {
        private String volumePath;

        public String getVolumePath() {
            return volumePath;
        }

        public void setVolumePath(String volumePath) {
            this.volumePath = volumePath;
        }
    }

    public static class GetVolumeSnapInfosRsp extends AgentResponse {
        private List<SnapInfo> snapInfos;

        public List<SnapInfo> getSnapInfos() {
            return snapInfos;
        }

        public void setSnapInfos(List<SnapInfo> snapInfos) {
            this.snapInfos = snapInfos;
        }
    }

    public static class GetDownloadBitsFromKVMHostProgressCmd extends AgentCommand {
        public List<String> volumePaths;
    }

    public static class GetDownloadBitsFromKVMHostProgressRsp extends AgentResponse {
        public long totalSize;

        public long getTotalSize() {
            return totalSize;
        }

        public void setTotalSize(long totalSize) {
            this.totalSize = totalSize;
        }
    }

    public static class DownloadBitsFromKVMHostRsp extends AgentResponse {
        public String format;
    }

    public static class DownloadBitsFromNbdRsp extends AgentResponse {
        public long diskSize;
    }


    public static class DownloadBitsFromNbdCmd extends AgentCommand implements HasThreadContext, Serializable {
        @NoLogging
        private String nbdExportUrl;
        private String primaryStorageInstallPath;
        private long bandwidth;
        private String sendCommandUrl;

        public String getNbdExportUrl() {
            return nbdExportUrl;
        }

        public void setNbdExportUrl(String nbdExportUrl) {
            this.nbdExportUrl = nbdExportUrl;
        }

        public String getPrimaryStorageInstallPath() {
            return primaryStorageInstallPath;
        }

        public void setPrimaryStorageInstallPath(String primaryStorageInstallPath) {
            this.primaryStorageInstallPath = primaryStorageInstallPath;
        }

        public long getBandwidth() {
            return bandwidth;
        }

        public void setBandwidth(long bandwidth) {
            this.bandwidth = bandwidth;
        }

        public void setSendCommandUrl(String sendCommandUrl) {
            this.sendCommandUrl = sendCommandUrl;
        }

        public String getSendCommandUrl() {
            return sendCommandUrl;
        }
    }

    public static class DownloadBitsFromRemoteTargetRsp extends AgentResponse {
        public long diskSize;
    }

    public static class DownloadBitsFromRemoteTargetCmd extends AgentCommand implements HasThreadContext, Serializable {
        @NoLogging
        private String remoteTargetUri;
        private String primaryStorageInstallPath;
        private String sendCommandUrl;

        public String getPrimaryStorageInstallPath() {
            return primaryStorageInstallPath;
        }

        public void setPrimaryStorageInstallPath(String primaryStorageInstallPath) {
            this.primaryStorageInstallPath = primaryStorageInstallPath;
        }

        public String getRemoteTargetUri() {
            return remoteTargetUri;
        }

        public void setRemoteTargetUri(String remoteTargetUri) {
            this.remoteTargetUri = remoteTargetUri;
        }

        public void setSendCommandUrl(String sendCommandUrl) {
            this.sendCommandUrl = sendCommandUrl;
        }

        public String getSendCommandUrl() {
            return sendCommandUrl;
        }
    }

    public static class DownloadBitsFromKVMHostCmd extends AgentCommand implements ReloadableCommand {
        private String hostname;
        private String username;
        private String sshKey;
        private int sshPort;
        // it's file path on kvm host actually
        private String backupStorageInstallPath;
        private String primaryStorageInstallPath;
        private Long bandWidth;
        private String identificationCode;

        public String getHostname() {
            return hostname;
        }

        public void setHostname(String hostname) {
            this.hostname = hostname;
        }

        public String getUsername() {
            return username;
        }

        public void setUsername(String username) {
            this.username = username;
        }

        public String getSshKey() {
            return sshKey;
        }

        public void setSshKey(String sshKey) {
            this.sshKey = sshKey;
        }

        public int getSshPort() {
            return sshPort;
        }

        public void setSshPort(int sshPort) {
            this.sshPort = sshPort;
        }

        public String getBackupStorageInstallPath() {
            return backupStorageInstallPath;
        }

        public void setBackupStorageInstallPath(String backupStorageInstallPath) {
            this.backupStorageInstallPath = backupStorageInstallPath;
        }

        public String getPrimaryStorageInstallPath() {
            return primaryStorageInstallPath;
        }

        public void setPrimaryStorageInstallPath(String primaryStorageInstallPath) {
            this.primaryStorageInstallPath = primaryStorageInstallPath;
        }

        public Long getBandWidth() {
            return bandWidth;
        }

        public void setBandWidth(Long bandWidth) {
            this.bandWidth = bandWidth;
        }

        @Override
        public void setIdentificationCode(String identificationCode) {
            this.identificationCode = identificationCode;
        }
    }

    public static class CancelDownloadBitsFromKVMHostCmd extends AgentCommand {
        private String primaryStorageInstallPath;

        public String getPrimaryStorageInstallPath() {
            return primaryStorageInstallPath;
        }

        public void setPrimaryStorageInstallPath(String primaryStorageInstallPath) {
            this.primaryStorageInstallPath = primaryStorageInstallPath;
        }
    }

    public static class CancelCmd extends AgentCommand implements CancelCommand {
        private String cancellationApiId;

        @Override
        public void setCancellationApiId(String cancellationApiId) {
            this.cancellationApiId = cancellationApiId;
        }
    }

    public static class SnapInfo implements Comparable<SnapInfo> {
        long id;
        String name;
        long size;

        public long getId() {
            return id;
        }

        public void setId(long id) {
            this.id = id;
        }

        public String getName() {
            return name;
        }

        public void setName(String name) {
            this.name = name;
        }

        public long getSize() {
            return size;
        }

        public void setSize(long size) {
            this.size = size;
        }

        @Override
        public int compareTo(SnapInfo snapInfo) {
            return Long.compare(this.getId(), snapInfo.getId());
        }
    }

    public static final String INIT_PATH = "/ceph/primarystorage/init";
    public static final String CREATE_VOLUME_PATH = "/ceph/primarystorage/volume/createempty";
    public static final String DELETE_PATH = "/ceph/primarystorage/delete";
    public static final String CLONE_PATH = "/ceph/primarystorage/volume/clone";
    public static final String FLATTEN_PATH = "/ceph/primarystorage/volume/flatten";
    public static final String SFTP_DOWNLOAD_PATH = "/ceph/primarystorage/sftpbackupstorage/download";
    public static final String SFTP_UPLOAD_PATH = "/ceph/primarystorage/sftpbackupstorage/upload";
    public static final String CREATE_SNAPSHOT_PATH = "/ceph/primarystorage/snapshot/create";
    public static final String DELETE_SNAPSHOT_PATH = "/ceph/primarystorage/snapshot/delete";
    public static final String PURGE_SNAPSHOT_PATH = "/ceph/primarystorage/volume/purgesnapshots";
    public static final String PROTECT_SNAPSHOT_PATH = "/ceph/primarystorage/snapshot/protect";
    public static final String ROLLBACK_SNAPSHOT_PATH = "/ceph/primarystorage/snapshot/rollback";
    public static final String UNPROTECT_SNAPSHOT_PATH = "/ceph/primarystorage/snapshot/unprotect";
    public static final String CP_PATH = "/ceph/primarystorage/volume/cp";
    public static final String KVM_CREATE_SECRET_PATH = "/vm/createcephsecret";
    public static final String CHECK_HOST_STORAGE_CONNECTION_PATH = "/ceph/primarystorage/check/host/connection";
    public static final String DELETE_POOL_PATH = "/ceph/primarystorage/deletepool";
    public static final String GET_LUKS_VOLUME_SIZE_PATH = "/ceph/primarystorage/getluksvolumesize";
    public static final String GET_VOLUME_SIZE_PATH = "/ceph/primarystorage/getvolumesize";
    public static final String BATCH_GET_VOLUME_SIZE_PATH = "/ceph/primarystorage/batchgetvolumesize";
    public static final String GET_VOLUME_SNAPSHOT_SIZE_PATH = "/ceph/primarystorage/getvolumesnapshotsize";
    public static final String KVM_HA_SETUP_SELF_FENCER = "/ha/ceph/setupselffencer";
    public static final String KVM_HA_CANCEL_SELF_FENCER = "/ha/ceph/cancelselffencer";
    public static final String GET_FACTS = "/ceph/primarystorage/facts";
    public static final String DELETE_IMAGE_CACHE = "/ceph/primarystorage/deleteimagecache";
    public static final String ADD_POOL_PATH = "/ceph/primarystorage/addpool";
    public static final String CHECK_POOL_PATH = "/ceph/primarystorage/checkpool";
    public static final String CHECK_BITS_PATH = "/ceph/primarystorage/snapshot/checkbits";
    public static final String CEPH_TO_CEPH_MIGRATE_VOLUME_SEGMENT_PATH = "/ceph/primarystorage/volume/migratesegment";
    public static final String GET_VOLUME_SNAPINFOS_PATH = "/ceph/primarystorage/volume/getsnapinfos";
    public static final String DOWNLOAD_BITS_FROM_KVM_HOST_PATH = "/ceph/primarystorage/kvmhost/download";
    public static final String DOWNLOAD_BITS_FROM_NBD_EXPT_PATH = "/ceph/primarystorage/nbd/download";
    public static final String DOWNLOAD_BITS_FROM_REMOTE_TARGET_PATH = "/ceph/primarystorage/remotetarget/download";
    public static final String CANCEL_DOWNLOAD_BITS_FROM_KVM_HOST_PATH = "/ceph/primarystorage/kvmhost/download/cancel";
    public static final String CHECK_SNAPSHOT_COMPLETED = "/ceph/primarystorage/check/snapshot";
    public static final String GET_DOWNLOAD_BITS_FROM_KVM_HOST_PROGRESS_PATH = "/ceph/primarystorage/kvmhost/download/progress";
    public static final String GET_IMAGE_WATCHERS_PATH = "/ceph/primarystorage/getvolumewatchers";
    public static final String GET_BACKING_CHAIN_PATH = "/ceph/primarystorage/volume/getbackingchain";
    public static final String DELETE_VOLUME_CHAIN_PATH = "/ceph/primarystorage/volume/deletechain";
    public static final String CLAEN_TRASH_PATH = "/ceph/primarystorage/trash/clean";


    private final Map<String, BackupStorageMediator> backupStorageMediators = new HashMap<String, BackupStorageMediator>();
    List<PrimaryStorageLicenseInfoFactory> licenseExts;

    {
        backupStorageMediators.put(SftpBackupStorageConstant.SFTP_BACKUP_STORAGE_TYPE, new SftpBackupStorageMediator());
        backupStorageMediators.put(CephConstants.CEPH_BACKUP_STORAGE_TYPE, new CephBackupStorageMediator());
        List<PrimaryStorageToBackupStorageMediatorExtensionPoint> exts = pluginRgty.getExtensionList(PrimaryStorageToBackupStorageMediatorExtensionPoint.class);
        exts.forEach(ext -> backupStorageMediators.putAll(ext.getBackupStorageMediators()));
        licenseExts = pluginRgty.getExtensionList(PrimaryStorageLicenseInfoFactory.class);
    }

    class SftpBackupStorageMediator extends BackupStorageMediator {
        private void getSftpCredentials(final ReturnValueCompletion<GetSftpBackupStorageDownloadCredentialReply> completion) {
            GetSftpBackupStorageDownloadCredentialMsg gmsg = new GetSftpBackupStorageDownloadCredentialMsg();
            gmsg.setBackupStorageUuid(backupStorage.getUuid());
            bus.makeTargetServiceIdByResourceUuid(gmsg, BackupStorageConstant.SERVICE_ID, backupStorage.getUuid());
            bus.send(gmsg, new CloudBusCallBack(completion) {
                @Override
                public void run(MessageReply reply) {
                    if (!reply.isSuccess()) {
                        completion.fail(reply.getError());
                    } else {
                        completion.success((GetSftpBackupStorageDownloadCredentialReply) reply);
                    }
                }
            });
        }

        @Override
        public void download(final ReturnValueCompletion<VolumeStats> completion) {
            checkParam();
            final MediatorDownloadParam dparam = (MediatorDownloadParam) param;

            FlowChain chain = FlowChainBuilder.newShareFlowChain();
            chain.setName(String.format("download-image-from-sftp-%s-to-ceph-%s", backupStorage.getUuid(), dparam.getPrimaryStorageUuid()));
            chain.then(new ShareFlow() {
                String sshkey;
                int sshport;
                String sftpHostname;
                String username;

                @Override
                public void setup() {
                    flow(new NoRollbackFlow() {
                        String __name__ = "get-sftp-credentials";

                        @Override
                        public void run(final FlowTrigger trigger, Map data) {
                            getSftpCredentials(new ReturnValueCompletion<GetSftpBackupStorageDownloadCredentialReply>(trigger) {
                                @Override
                                public void success(GetSftpBackupStorageDownloadCredentialReply greply) {
                                    sshkey = greply.getSshKey();
                                    sshport = greply.getSshPort();
                                    sftpHostname = greply.getHostname();
                                    username = greply.getUsername();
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
                        String __name__ = "download-image";

                        @Override
                        public void run(final FlowTrigger trigger, Map data) {
                            SftpDownloadCmd cmd = new SftpDownloadCmd();
                            cmd.backupStorageInstallPath = dparam.getImage().getSelectedBackupStorage().getInstallPath();
                            cmd.hostname = sftpHostname;
                            cmd.username = username;
                            cmd.sshKey = sshkey;
                            cmd.sshPort = sshport;
                            cmd.primaryStorageInstallPath = dparam.getInstallPath();
                            cmd.shareable = dparam.isShareable();

                            httpCall(SFTP_DOWNLOAD_PATH, cmd, SftpDownloadRsp.class, new ReturnValueCompletion<SftpDownloadRsp>(trigger) {
                                @Override
                                public void success(SftpDownloadRsp returnValue) {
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
                            completion.success(new VolumeStats(dparam.getInstallPath(), null));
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
        public void upload(final ReturnValueCompletion<String> completion) {
            checkParam();

            final MediatorUploadParam uparam = (MediatorUploadParam) param;
            final TaskProgressRange parentStage = getTaskStage();
            final TaskProgressRange PREPARATION_STAGE = new TaskProgressRange(0, 10);
            final TaskProgressRange UPLOAD_STAGE = new TaskProgressRange(10, 100);

            FlowChain chain = FlowChainBuilder.newShareFlowChain();
            chain.setName(String.format("upload-image-ceph-%s-to-sftp-%s", self.getUuid(), backupStorage.getUuid()));
            chain.then(new ShareFlow() {
                String sshKey;
                String hostname;
                String username;
                int sshPort;
                String backupStorageInstallPath;

                @Override
                public void setup() {
                    flow(new NoRollbackFlow() {
                        String __name__ = "get-sftp-credentials";

                        @Override
                        public void run(final FlowTrigger trigger, Map data) {
                            getSftpCredentials(new ReturnValueCompletion<GetSftpBackupStorageDownloadCredentialReply>(trigger) {
                                @Override
                                public void success(GetSftpBackupStorageDownloadCredentialReply returnValue) {
                                    sshKey = returnValue.getSshKey();
                                    hostname = returnValue.getHostname();
                                    username = returnValue.getUsername();
                                    sshPort = returnValue.getSshPort();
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
                        String __name__ = "get-backup-storage-install-path";

                        @Override
                        public void run(final FlowTrigger trigger, Map data) {
                            TaskProgressRange stage = markTaskStage(parentStage, PREPARATION_STAGE);

                            BackupStorageAskInstallPathMsg msg = new BackupStorageAskInstallPathMsg();
                            msg.setBackupStorageUuid(backupStorage.getUuid());
                            msg.setImageUuid(uparam.image.getUuid());
                            msg.setImageMediaType(uparam.image.getMediaType());
                            bus.makeTargetServiceIdByResourceUuid(msg, BackupStorageConstant.SERVICE_ID, backupStorage.getUuid());
                            bus.send(msg, new CloudBusCallBack(trigger) {
                                @Override
                                public void run(MessageReply reply) {
                                    if (!reply.isSuccess()) {
                                        trigger.fail(reply.getError());
                                    } else {
                                        backupStorageInstallPath = ((BackupStorageAskInstallPathReply) reply).getInstallPath();
                                        reportProgress(stage.getEnd().toString());
                                        trigger.next();
                                    }
                                }
                            });
                        }
                    });

                    flow(new NoRollbackFlow() {
                        String __name__ = "upload-to-backup-storage";

                        @Override
                        public void run(final FlowTrigger trigger, Map data) {
                            TaskProgressRange stage = markTaskStage(parentStage, UPLOAD_STAGE);

                            SftpUpLoadCmd cmd = new SftpUpLoadCmd();
                            cmd.setSendCommandUrl(restf.getSendCommandUrl());
                            cmd.setBackupStorageInstallPath(backupStorageInstallPath);
                            cmd.setHostname(hostname);
                            cmd.setUsername(username);
                            cmd.setSshKey(sshKey);
                            cmd.setSshPort(sshPort);
                            cmd.setPrimaryStorageInstallPath(uparam.primaryStorageInstallPath);

                            httpCall(SFTP_UPLOAD_PATH, cmd, SftpUploadRsp.class, new ReturnValueCompletion<SftpUploadRsp>(trigger) {
                                @Override
                                public void success(SftpUploadRsp returnValue) {
                                    reportProgress(stage.getEnd().toString());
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
                            reportProgress(parentStage.getEnd().toString());
                            completion.success(backupStorageInstallPath);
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
        public boolean deleteWhenRollbackDownload() {
            return true;
        }
    }

    class CephBackupStorageMediator extends BackupStorageMediator {
        public void checkParam() {
            super.checkParam();

            SimpleQuery<CephBackupStorageVO> q = dbf.createQuery(CephBackupStorageVO.class);
            q.select(CephBackupStorageVO_.fsid);
            q.add(CephBackupStorageVO_.uuid, Op.EQ, backupStorage.getUuid());
            String bsFsid = q.findValue();
            if (!getSelf().getFsid().equals(bsFsid)) {
                throw new OperationFailureException(operr(
                ORG_ZSTACK_STORAGE_CEPH_PRIMARY_10001,         "the backup storage[uuid:%s, name:%s, fsid:%s] is not in the same ceph cluster" +
                                " with the primary storage[uuid:%s, name:%s, fsid:%s]", backupStorage.getUuid(),
                        backupStorage.getName(), bsFsid, self.getUuid(), self.getName(), getSelf().getFsid())
                );
            }
        }

        @Override
        public void download(final ReturnValueCompletion<VolumeStats> completion) {
            checkParam();

            final MediatorDownloadParam dparam = (MediatorDownloadParam) param;
            if (ImageMediaType.DataVolumeTemplate.toString().equals(dparam.getImage().getInventory().getMediaType())) {
                CpCmd cmd = new CpCmd();
                cmd.srcPath = dparam.getImage().getSelectedBackupStorage().getInstallPath();
                cmd.dstPath = dparam.getInstallPath();
                cmd.shareable = dparam.isShareable();
                httpCall(CP_PATH, cmd, CpRsp.class, new ReturnValueCompletion<CpRsp>(completion) {
                    @Override
                    public void success(CpRsp returnValue) {
                        completion.success(new VolumeStats(dparam.getInstallPath(), null));
                    }

                    @Override
                    public void fail(ErrorCode errorCode) {
                        completion.fail(errorCode);
                    }
                });
            } else {
                completion.success(new VolumeStats(dparam.getImage().getSelectedBackupStorage().getInstallPath(), null));
            }
        }

        @Override
        public void upload(final ReturnValueCompletion<String> completion) {
            checkParam();
            final MediatorUploadParam uparam = (MediatorUploadParam) param;

            CpCmd cmd = new CpCmd();
            cmd.sendCommandUrl = restf.getSendCommandUrl();
            cmd.fsId = getSelf().getFsid();
            cmd.srcPath = uparam.primaryStorageInstallPath;
            cmd.dstPath = uparam.backupStorageInstallPath;

            final String apiId = ThreadContext.get(Constants.THREAD_CONTEXT_API);
            new HttpCaller<>(CP_PATH, cmd, CpRsp.class, new ReturnValueCompletion<CpRsp>(completion) {
                @Override
                public void success(CpRsp rsp) {
                    completion.success(rsp.installPath);
                }

                @Override
                public void fail(ErrorCode errorCode) {
                    completion.fail(errorCode);
                }
            }).specifyOrder(apiId).call();
        }

        @Override
        public boolean deleteWhenRollbackDownload() {
            return false;
        }
    }

    private BackupStorageMediator getBackupStorageMediator(String bsUuid) {
        BackupStorageVO bsvo = dbf.findByUuid(bsUuid, BackupStorageVO.class);
        BackupStorageMediator mediator = backupStorageMediators.get(bsvo.getType());
        if (mediator == null) {
            throw new CloudRuntimeException(String.format("cannot find BackupStorageMediator for type[%s]", bsvo.getType()));
        }

        mediator.backupStorage = BackupStorageInventory.valueOf(bsvo);
        return mediator;
    }


    public CephPrimaryStorageBase(PrimaryStorageVO self) {
        super(self);
        osdHelper = new CephOsdGroupCapacityHelper(self.getUuid());
    }

    protected CephPrimaryStorageVO getSelf() {
        return (CephPrimaryStorageVO) self;
    }

    protected CephPrimaryStorageInventory getSelfInventory() {
        return CephPrimaryStorageInventory.valueOf(getSelf());
    }

    private String selectHost() {
        return SQL.New("select h.uuid from HostVO h, PrimaryStorageClusterRefVO cr, PrimaryStorageHostRefVO hr" +
                        " where h.hypervisorType = :hypervisorType and h.status = :status and h.state = :state" +
                        " and cr.primaryStorageUuid = :psUuid and cr.clusterUuid = h.clusterUuid" +
                        " and hr.primaryStorageUuid = :psUuid and hr.hostUuid = h.uuid and hr.status = :psStatus", String.class)
                .param("hypervisorType", KVMConstant.KVM_HYPERVISOR_TYPE)
                .param("status", HostStatus.Connected)
                .param("state", HostState.Enabled)
                .param("psUuid", self.getUuid())
                .param("psStatus", PrimaryStorageHostStatus.Connected)
                .limit(1).find();
    }

    private void handle(ConvertVolumeSnapshotTreeEncryptionOnPrimaryStorageMsg msg) {
        ConvertVolumeSnapshotTreeEncryptionOnPrimaryStorageReply reply = new ConvertVolumeSnapshotTreeEncryptionOnPrimaryStorageReply();
        reply.setError(operr(ORG_ZSTACK_STORAGE_CEPH_PRIMARY_ENCRYPTION_10003,
                "primary storage[uuid:%s] does not support historical snapshot tree conversion", self.getUuid()));
        bus.reply(msg, reply);
    }

    private void handle(ConvertVolumeEncryptionOnPrimaryStorageMsg msg) {
        if (!msg.getSnapshots().isEmpty()) {
            ConvertVolumeEncryptionOnPrimaryStorageReply reply = new ConvertVolumeEncryptionOnPrimaryStorageReply();
            reply.setError(operr(ORG_ZSTACK_STORAGE_CEPH_PRIMARY_ENCRYPTION_10003,
                    "Ceph conversion requires a single current volume"));
            bus.reply(msg, reply);
            return;
        }

        ConvertVolumeEncryptionOnHostMsg convert = msg.toHostMsg();
        convert.setHostUuid(selectHost());
        convert.setAgentPath("/ceph/primarystorage/kvmhost/encryptinplace");
        bus.makeTargetServiceIdByResourceUuid(convert, VolumeEncryptionConstant.SERVICE_ID, msg.getVolumeUuid());
        bus.send(convert, new CloudBusCallBack(msg) {
            @Override
            public void run(MessageReply reply) {
                bus.reply(msg, msg.toPrimaryStorageReply(reply));
            }
        });
    }

    private LuksVolumeTarget newLuksVolumeTarget(String volumeUuid, String installPath, Long size) {
        LuksVolumeTarget target = new LuksVolumeTarget();
        target.setResourceType(VolumeVO.class.getSimpleName());
        target.setResourceUuid(volumeUuid);
        target.setPrimaryStorageUuid(self.getUuid());
        target.setActivePath(installPath.replaceFirst("^ceph://", "rbd:"));
        target.setFormat(VolumeConstant.VOLUME_FORMAT_RAW);
        target.setSize(size);
        target.setTargetExists(false);

        return target;
    }

    private ConvertToLuksVolumeMsg newLuksConversionMessage(String volumeUuid, String installPath, Long size,
                                                           String imageUuid, String sourcePath) {
        LuksVolumeConvertSource source = new LuksVolumeConvertSource();
        source.setResourceType(ImageVO.class.getSimpleName());
        source.setResourceUuid(imageUuid);
        source.setActivePath(sourcePath.replaceFirst("^ceph://", "rbd:"));
        source.setFormat(VolumeConstant.VOLUME_FORMAT_RAW);

        ConvertToLuksVolumeMsg msg = new ConvertToLuksVolumeMsg();
        msg.setHostUuid(selectHost());
        msg.setTarget(newLuksVolumeTarget(volumeUuid, installPath, size));
        msg.setSource(source);
        return msg;
    }

    public void writeLuksVolume(LuksVolumeWriteMsg msg, String installPath,
                                ReturnValueCompletion<LuksVolumeWriteReply> completion) {
        if (msg.getHostUuid() == null) {
            completion.fail(operr(ORG_ZSTACK_STORAGE_CEPH_PRIMARY_ENCRYPTION_10000,
                    "cannot find a connected enabled KVM host for encrypted Ceph volume on primary storage[uuid:%s]",
                    self.getUuid()));
            return;
        }

        CheckIsBitsExistingCmd cmd = new CheckIsBitsExistingCmd();
        cmd.setInstallPath(installPath);
        ReturnValueCompletion<CheckIsBitsExistingRsp> checked = new ReturnValueCompletion<CheckIsBitsExistingRsp>(completion) {
            @Override
            public void success(CheckIsBitsExistingRsp rsp) {
                if (rsp.isExisting() != msg.getTarget().isTargetExists()) {
                    completion.fail(operr(ORG_ZSTACK_STORAGE_CEPH_PRIMARY_ENCRYPTION_10003,
                            "RBD target %s has unexpected existence state, expected existing: %s",
                            installPath, msg.getTarget().isTargetExists()));
                    return;
                }
                sendLuksVolumeWriteMsg(msg, installPath, completion);
            }

            @Override
            public void fail(ErrorCode errorCode) {
                completion.fail(errorCode);
            }
        };
        httpCall(CHECK_BITS_PATH, cmd, CheckIsBitsExistingRsp.class, checked);
    }

    private void sendLuksVolumeWriteMsg(LuksVolumeWriteMsg msg, String installPath,
                                        ReturnValueCompletion<LuksVolumeWriteReply> completion) {
        LuksVolumeTarget target = msg.getTarget();
        bus.makeTargetServiceIdByResourceUuid(msg, VolumeEncryptionConstant.SERVICE_ID, target.getResourceUuid());
        bus.send(msg, new CloudBusCallBack(completion) {
            @Override
            public void run(MessageReply reply) {
                if (!reply.isSuccess()) {
                    if (!target.isTargetExists()) {
                        deleteFailedLuksTarget(installPath, target.getResourceUuid(),
                                completion, () -> completion.fail(reply.getError()));
                    } else {
                        completion.fail(reply.getError());
                    }
                    return;
                }

                LuksVolumeWriteReply result = reply.castReply();
                if (result.getActualSize() != null) {
                    completion.success(result);
                    return;
                }

                ReturnValueCompletion<GetVolumeSizeRsp> queried = new ReturnValueCompletion<GetVolumeSizeRsp>(completion) {
                    @Override
                    public void success(GetVolumeSizeRsp rsp) {
                        result.setActualSize(rsp.actualSize);
                        completion.success(result);
                    }

                    @Override
                    public void fail(ErrorCode errorCode) {
                        logger.warn(String.format("failed to query actual size of encrypted Ceph target %s: %s", installPath, errorCode));
                        completion.success(result);
                    }
                };
                httpCall(GET_VOLUME_SIZE_PATH, getVolumeSizeCmd(target.getResourceUuid(), installPath), GetVolumeSizeRsp.class, queried);
            }
        });
    }

    private void rollbackLuksVolumeCreation(String path, String hostUuid, VolumeKeyRollbackInfo rollbackInfo,
                                            AsyncBackup backup, Runnable done) {
        deleteFailedLuksTarget(path, rollbackInfo.getResourceUuid(), backup,
                () -> VolumeEncryptionKeyHelper.rollbackKey(hostUuid, rollbackInfo, new NoErrorCompletion(backup) {
                    @Override
                    public void done() {
                        done.run();
                    }
                }));
    }

    private void deleteFailedLuksTarget(String path, String resourceUuid, AsyncBackup backup, Runnable done) {
        DeleteCmd cmd = new DeleteCmd();
        cmd.installPath = path;
        ReturnValueCompletion<DeleteRsp> completion = new ReturnValueCompletion<DeleteRsp>(backup) {
            @Override
            public void success(DeleteRsp ret) {
                done.run();
            }

            @Override
            public void fail(ErrorCode errorCode) {
                logger.warn(String.format("failed to delete encrypted Ceph target %s during rollback: %s", path, errorCode));
                VolumeInventory volume = new VolumeInventory();
                volume.setUuid(resourceUuid);
                volume.setInstallPath(path);
                volume.setSize(0L);

                CephDeleteVolumeGC gc = new CephDeleteVolumeGC();
                gc.NAME = String.format("gc-ceph-%s-failed-write-path-%s", self.getUuid(), path);
                gc.primaryStorageUuid = self.getUuid();
                gc.volume = volume;
                gc.failedVolumeWrite = true;
                try {
                    gc.deduplicateSubmit(CephGlobalConfig.GC_INTERVAL.value(Long.class), TimeUnit.SECONDS);
                } catch (RuntimeException e) {
                    logger.warn(String.format("failed to register cleanup for encrypted Ceph target %s", path), e);
                }
                done.run();
            }
        };
        httpCall(DELETE_PATH, cmd, DeleteRsp.class, completion);
    }

    private void createEmptyVolume(final InstantiateVolumeOnPrimaryStorageMsg msg) {
        final CreateEmptyVolumeCmd cmd = new CreateEmptyVolumeCmd();
        String volumeUuid = msg.getVolume().getUuid();
        final String finalPoolName = getTargetPoolNameFromAllocatedUrl(msg.getAllocatedInstallUrl());
        cmd.installPath = makeVolumeInstallPathByTargetPool(volumeUuid, finalPoolName);
        cmd.size = msg.getVolume().getSize();
        if (tagMgr.hasSystemTag(volumeUuid, VolumeConstant.ENCRYPTED_VOLUME_TAG)) {
            InstantiateVolumeOnPrimaryStorageReply reply = new InstantiateVolumeOnPrimaryStorageReply();
            CreateLuksVolumeMsg luksMsg = new CreateLuksVolumeMsg();
            luksMsg.setHostUuid(selectHost());
            luksMsg.setTarget(newLuksVolumeTarget(volumeUuid, cmd.installPath, cmd.size));
            writeLuksVolume(luksMsg, cmd.installPath, new ReturnValueCompletion<LuksVolumeWriteReply>(msg) {
                @Override
                public void success(LuksVolumeWriteReply result) {
                    VolumeInventory volume = msg.getVolume();
                    volume.setInstallPath(cmd.installPath);
                    volume.setFormat(VolumeConstant.VOLUME_FORMAT_RAW);
                    volume.setActualSize(result.getActualSize());
                    reply.setVolume(volume);
                    bus.reply(msg, reply);
                }

                @Override
                public void fail(ErrorCode errorCode) {
                    reply.setError(errorCode);
                    bus.reply(msg, reply);
                }
            });
            return;
        }
        cmd.setShareable(msg.getVolume().isShareable());
        cmd.skipIfExisting = msg.isSkipIfExisting();

        VolumeType type = Q.New(VolumeVO.class)
                .eq(VolumeVO_.uuid, volumeUuid)
                .select(VolumeVO_.type)
                .findValue();
        cmd.format = msg.hasSystemTag(VolumeSystemTags.FORMAT_QCOW2.getTagFormat()) ?
                VolumeConstant.VOLUME_FORMAT_QCOW2 :
                VolumeConstant.VOLUME_FORMAT_RAW ;

        final InstantiateVolumeOnPrimaryStorageReply reply = new InstantiateVolumeOnPrimaryStorageReply();

        httpCall(CREATE_VOLUME_PATH, cmd, CreateEmptyVolumeRsp.class, new ReturnValueCompletion<CreateEmptyVolumeRsp>(msg) {
            @Override
            public void fail(ErrorCode err) {
                reply.setError(err);
                bus.reply(msg, reply);
            }

            @Override
            public void success(CreateEmptyVolumeRsp ret) {
                VolumeInventory vol = msg.getVolume();
                vol.setInstallPath(buildEmptyVolumeInstallPath(finalPoolName, cmd.installPath, ret.getInstallPath()));
                vol.setFormat(VolumeConstant.VOLUME_FORMAT_RAW);
                vol.setActualSize(ret.actualSize);
                reply.setVolume(vol);
                bus.reply(msg, reply);
            }
        });
    }

    protected String buildEmptyVolumeInstallPath(String targetCephPoolName,String canonicalPath, String installPath) {
        if (StringUtils.isEmpty(installPath)) {
            return canonicalPath;
        }

        return makeVolumeInstallPathByTargetPool(installPath, targetCephPoolName);
    }

    private void cleanTrash(Long trashId, final ReturnValueCompletion<TrashCleanupResult> completion) {
        InstallPathRecycleInventory inv = trash.getTrash(trashId);
        if (inv == null) {
            completion.success(new TrashCleanupResult(trashId));
            return;
        }

        String details = trash.makeSureInstallPathNotUsed(inv);
        if (details != null) {
            completion.success(new TrashCleanupResult(inv.getResourceUuid(), inv.getTrashId(), operr(ORG_ZSTACK_STORAGE_CEPH_PRIMARY_10002, details)));
            return;
        }

        FlowChain chain = FlowChainBuilder.newSimpleFlowChain();
        chain.setName(String.format("clean-trash-on-volume-%s", inv.getInstallPath()));
        chain.then(new NoRollbackFlow() {
            @Override
            public void run(FlowTrigger trigger, Map data) {
                PurgeSnapshotOnPrimaryStorageMsg msg = new PurgeSnapshotOnPrimaryStorageMsg();
                msg.setPrimaryStorageUuid(self.getUuid());
                msg.setVolumePath(inv.getInstallPath());
                bus.makeTargetServiceIdByResourceUuid(msg, PrimaryStorageConstant.SERVICE_ID, self.getUuid());
                bus.send(msg, new CloudBusCallBack(trigger) {
                    @Override
                    public void run(MessageReply reply) {
                        if (reply.isSuccess()) {
                            logger.info(String.format("Purged all snapshots of volume %s.", inv.getInstallPath()));
                        } else {
                            logger.warn(String.format("Failed to purge snapshots of volume %s.", inv.getInstallPath()));
                        }
                        trigger.next();
                    }
                });
            }
        }).then(new NoRollbackFlow() {
            @Override
            public void run(FlowTrigger trigger, Map data) {
                DeleteVolumeBitsOnPrimaryStorageMsg msg = new DeleteVolumeBitsOnPrimaryStorageMsg();
                msg.setPrimaryStorageUuid(self.getUuid());
                msg.setInstallPath(inv.getInstallPath());
                msg.setSize(inv.getSize());
                bus.makeTargetServiceIdByResourceUuid(msg, PrimaryStorageConstant.SERVICE_ID, self.getUuid());
                bus.send(msg, new CloudBusCallBack(trigger) {
                    @Override
                    public void run(MessageReply reply) {
                        if (reply.isSuccess()) {
                            logger.info(String.format("Deleted volume %s in Trash.", inv.getInstallPath()));
                        } else {
                            logger.warn(String.format("Failed to delete volume %s in Trash.", inv.getInstallPath()));
                            submitCephDeleteVolumeGC(inv, self);
                        }
                        trigger.next();
                    }
                });
            }
        });

        chain.done(new FlowDoneHandler(completion) {
            @Override
            public void handle(Map data) {
                //TODO: replace with ReleasePrimaryStorageSpaceMsg
                IncreasePrimaryStorageCapacityMsg imsg = new IncreasePrimaryStorageCapacityMsg();
                imsg.setPrimaryStorageUuid(self.getUuid());
                imsg.setDiskSize(inv.getSize());
                bus.makeTargetServiceIdByResourceUuid(imsg, PrimaryStorageConstant.SERVICE_ID, self.getUuid());
                bus.send(imsg);
                logger.info(String.format("Returned space[size:%s] to PS %s after volume migration", inv.getSize(), self.getUuid()));
                trash.removeFromDb(trashId);

                completion.success(new TrashCleanupResult(inv.getResourceUuid(), inv.getTrashId(), inv.getSize()));
            }
        }).error(new FlowErrorHandler(completion) {
            @Override
            public void handle(ErrorCode errCode, Map data) {
                completion.fail(errCode);
            }
        }).start();
    }

    private void cleanUpTrash(Long trashId, final ReturnValueCompletion<List<TrashCleanupResult>> completion) {
        if (trashId != null) {
            cleanTrash(trashId, new ReturnValueCompletion<TrashCleanupResult>(completion) {
                @Override
                public void success(TrashCleanupResult res) {
                    completion.success(CollectionDSL.list(res));
                }

                @Override
                public void fail(ErrorCode errorCode) {
                    completion.fail(errorCode);
                }
            });
            return;
        }

        List<TrashCleanupResult> results = Collections.synchronizedList(new ArrayList<>());
        List<InstallPathRecycleInventory> trashs = trash.getTrashList(self.getUuid(), trashLists);
        if (trashs.isEmpty()) {
            completion.success(results);
            return;
        }

        new While<>(trashs).step((inv, coml) -> {
            String details = trash.makeSureInstallPathNotUsed(inv);
            if (details != null) {
                results.add(new TrashCleanupResult(inv.getResourceUuid(), inv.getTrashId(), operr(ORG_ZSTACK_STORAGE_CEPH_PRIMARY_10003, details)));
                coml.done();
                return;
            }

            FlowChain chain = FlowChainBuilder.newSimpleFlowChain();
            chain.setName(String.format("clean-trash-on-volume-%s", inv.getInstallPath()));
            chain.then(new NoRollbackFlow() {
                @Override
                public void run(FlowTrigger trigger, Map data) {
                    PurgeSnapshotOnPrimaryStorageMsg msg = new PurgeSnapshotOnPrimaryStorageMsg();
                    msg.setPrimaryStorageUuid(self.getUuid());
                    msg.setVolumePath(inv.getInstallPath());
                    bus.makeTargetServiceIdByResourceUuid(msg, PrimaryStorageConstant.SERVICE_ID, self.getUuid());
                    bus.send(msg, new CloudBusCallBack(trigger) {
                        @Override
                        public void run(MessageReply reply) {
                            if (reply.isSuccess()) {
                                logger.info(String.format("Purged all snapshots of volume %s.", inv.getInstallPath()));
                            } else {
                                logger.warn(String.format("Failed to purge snapshots of volume %s.", inv.getInstallPath()));
                            }
                            trigger.next();
                        }
                    });
                }
            }).then(new NoRollbackFlow() {
                @Override
                public void run(FlowTrigger trigger, Map data) {
                    DeleteVolumeBitsOnPrimaryStorageMsg msg = new DeleteVolumeBitsOnPrimaryStorageMsg();
                    msg.setPrimaryStorageUuid(self.getUuid());
                    msg.setInstallPath(inv.getInstallPath());
                    msg.setSize(inv.getSize());
                    bus.makeTargetServiceIdByResourceUuid(msg, PrimaryStorageConstant.SERVICE_ID, self.getUuid());
                    bus.send(msg, new CloudBusCallBack(trigger) {
                        @Override
                        public void run(MessageReply reply) {
                            if (reply.isSuccess()) {
                                logger.info(String.format("Deleted volume %s in Trash.", inv.getInstallPath()));
                            } else {
                                logger.warn(String.format("Failed to delete volume %s in Trash.", inv.getInstallPath()));
                                submitCephDeleteVolumeGC(inv, self);
                            }
                            trigger.next();
                        }
                    });
                }
            });

            chain.done(new FlowDoneHandler(coml) {
                @Override
                public void handle(Map data) {
                    // TODO: replace with ReleasePrimaryStorageSpaceMsg
                    IncreasePrimaryStorageCapacityMsg imsg = new IncreasePrimaryStorageCapacityMsg();
                    imsg.setPrimaryStorageUuid(self.getUuid());
                    imsg.setDiskSize(inv.getSize());
                    bus.makeTargetServiceIdByResourceUuid(imsg, PrimaryStorageConstant.SERVICE_ID, self.getUuid());
                    bus.send(imsg);
                    logger.info(String.format("Returned space[size:%s] to PS %s after volume migration", inv.getSize(), self.getUuid()));

                    results.add(new TrashCleanupResult(inv.getResourceUuid(), inv.getTrashId(), inv.getSize()));
                    trash.removeFromDb(inv.getTrashId());
                    coml.done();
                }
            }).error(new FlowErrorHandler(coml) {
                @Override
                public void handle(ErrorCode errCode, Map data) {
                    coml.addError(errCode);
                    coml.done();
                }
            }).start();
        }, 5).run(new WhileDoneCompletion(completion) {
            @Override
            public void done(ErrorCodeList errorCodeList) {
                if (errorCodeList.getCauses().isEmpty()) {
                    completion.success(results);
                } else {
                    completion.fail(errorCodeList.getCauses().get(0));
                }
            }
        });
    }

    private void submitCephDeleteVolumeGC(InstallPathRecycleInventory inv, PrimaryStorageVO self) {
        CephDeleteVolumeGC gc = new CephDeleteVolumeGC();
        gc.NAME = String.format("gc-ceph-%s-volume-path-%s", self.getUuid(), inv.getInstallPath());
        gc.primaryStorageUuid = self.getUuid();
        VolumeInventory volume = new VolumeInventory();
        volume.setUuid(inv.getResourceUuid());
        volume.setInstallPath(inv.getInstallPath());
        volume.setSize(inv.getSize());
        gc.volume = volume;
        gc.deduplicateSubmit(CephGlobalConfig.GC_INTERVAL.value(Long.class), TimeUnit.SECONDS);
    }

    protected void handle(final CleanUpTrashOnPrimaryStroageMsg msg) {
        MessageReply reply = new MessageReply();
        thdf.chainSubmit(new ChainTask(msg) {
            private String name = String.format("cleanup-trash-on-%s", self.getUuid());

            @Override
            public String getSyncSignature() {
                return name;
            }

            @Override
            public void run(SyncTaskChain chain) {
                cleanUpTrash(msg.getTrashId(), new ReturnValueCompletion<List<TrashCleanupResult>>(msg) {
                    @Override
                    public void success(List<TrashCleanupResult> returnValues) {
                        bus.reply(msg, reply);
                        chain.next();
                    }

                    @Override
                    public void fail(ErrorCode errorCode) {
                        reply.setError(errorCode);
                        bus.reply(msg, reply);
                        chain.next();
                    }
                });
            }

            @Override
            public String getName() {
                return name;
            }
        });
    }

    private PrimaryStorageLicenseInfoFactory getPrimaryStorageLicenseInfoFactory(String vendor) {
        for(PrimaryStorageLicenseInfoFactory ext: licenseExts) {
            if (ext.getPrimaryStorageVendor().equals(vendor)) {
                return ext;
            }
        }
        return null;
    }

    private void createPrimaryStorageLicenseVendor(String type) {
        for(PrimaryStorageLicenseInfoFactory ext: licenseExts) {
            ext.createPrimaryStorageVendorSystemTag(self.getUuid(), type);
        }
    }

    private void handle(GetPrimaryStorageLicenseInfoMsg msg) {
        GetPrimaryStorageLicenseInfoReply reply = new GetPrimaryStorageLicenseInfoReply();

        if (!PrimaryStorageSystemTags.PRIMARY_STORAGE_VENDOR.hasTag(msg.getPrimaryStorageUuid())) {
            bus.reply(msg, reply);
            return;
        }
        String vendor = PrimaryStorageSystemTags.PRIMARY_STORAGE_VENDOR.getTokenByResourceUuid(msg.getPrimaryStorageUuid(), PrimaryStorageSystemTags.PRIMARY_STORAGE_VENDOR_TOKEN);
        final PrimaryStorageLicenseInfoFactory factory = getPrimaryStorageLicenseInfoFactory(vendor);
        if (factory == null) {
            bus.reply(msg, reply);
            return;
        }
        factory.getPrimaryStorageLicenseInfo(msg.getPrimaryStorageUuid(), new ReturnValueCompletion<PrimaryStorageLicenseInfo>(msg) {
            @Override
            public void success(PrimaryStorageLicenseInfo primaryStorageLicenseInfo) {
                reply.setPrimaryStorageLicenseInfo(primaryStorageLicenseInfo);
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
    protected void handle(final APICleanUpTrashOnPrimaryStorageMsg msg) {
        APICleanUpTrashOnPrimaryStorageEvent evt = new APICleanUpTrashOnPrimaryStorageEvent(msg.getId());
        thdf.chainSubmit(new ChainTask(msg) {
            private String name = String.format("cleanup-trash-on-%s", self.getUuid());

            @Override
            public String getSyncSignature() {
                return name;
            }

            @Override
            public void run(SyncTaskChain chain) {
                cleanUpTrash(msg.getTrashId(), new ReturnValueCompletion<List<TrashCleanupResult>>(chain) {
                    @Override
                    public void success(List<TrashCleanupResult> results) {
                        evt.setResult(TrashCleanupResult.buildCleanTrashResult(results));
                        evt.setResults(results);
                        bus.publish(evt);
                        chain.next();
                    }
                    @Override
                    public void fail(ErrorCode errorCode) {
                        evt.setError(errorCode);
                        bus.publish(evt);
                        chain.next();
                    }
                });
            }

            @Override
            public String getName() {
                return name;
            }
        });
    }

    protected void handle(final APICleanUpStorageTrashOnPrimaryStorageMsg msg) {
        thdf.singleFlightSubmit(new SingleFlightTask(msg)
            .setSyncSignature("cleanup-ceph-trash-for-ps-" + msg.getPrimaryStorageUuid())
            .run(comp -> {
                cleanUpStorageTrash(new ReturnValueCompletion<Map>(comp) {
                    @Override
                    public void success(Map result) {
                        comp.success(result);
                    }

                    @Override
                    public void fail(ErrorCode errorCode) {
                        comp.fail(errorCode);
                    }
                }, msg.isForce());
            })
            .done(result -> {
                APICleanUpStorageTrashOnPrimaryStorageEvent event = new APICleanUpStorageTrashOnPrimaryStorageEvent(msg.getId());
                if (result.isSuccess()) {
                    Map<String, List<String>> res = (Map<String, List<String>>) result.getResult();
                    event.setResult(res);
                    event.setTotal(res.values().stream().mapToInt(List::size).sum());
                    bus.publish(event);
                } else {
                    event.setError(result.getErrorCode());
                    bus.publish(event);
                }
            }));
    }

    @Override
    protected void handle(APICleanUpImageCacheOnPrimaryStorageMsg msg) {
        APICleanUpImageCacheOnPrimaryStorageEvent evt = new APICleanUpImageCacheOnPrimaryStorageEvent(msg.getId());
        imageCacheCleaner.cleanup(msg.getUuid(), new ImageCacheCleanParam(true, msg.isForce()));
        bus.publish(evt);
    }

    @Override
    protected void handle(final InstantiateVolumeOnPrimaryStorageMsg msg) {
        if (msg instanceof InstantiateRootVolumeFromTemplateOnPrimaryStorageMsg) {
            createVolumeFromTemplate((InstantiateRootVolumeFromTemplateOnPrimaryStorageMsg) msg);
        } else {
            createEmptyVolume(msg);
        }
    }

    private CephImageCachePoolSelector getImageCachePoolSelector() {
        return new CephImageCachePoolSelector(self.getUuid(), getDefaultImageCachePoolName());
    }

    private void checkImageCacheBits(ImageCacheVO cache, ReturnValueCompletion<Boolean> completion) {
        CheckIsBitsExistingCmd cmd = new CheckIsBitsExistingCmd();
        cmd.setInstallPath(ImageCacheUtil.getImageCachePath(cache.getInstallUrl()));
        httpCall(CHECK_BITS_PATH, cmd, CheckIsBitsExistingRsp.class, new ReturnValueCompletion<CheckIsBitsExistingRsp>(completion) {
            @Override
            public void success(CheckIsBitsExistingRsp returnValue) {
                completion.success(returnValue.isExisting());
            }

            @Override
            public void fail(ErrorCode errorCode) {
                completion.fail(errorCode);
            }
        });
    }

    private void removeImageCacheRecord(ImageCacheVO cache) {
        logger.debug(String.format("remove stale ceph image cache[imageUuid:%s, installUrl:%s]", cache.getImageUuid(), cache.getInstallUrl()));
        new SQLBatch() {
            @Override
            protected void scripts() {
                sql(ImageCacheVolumeRefVO.class).eq(ImageCacheVolumeRefVO_.imageCacheId, cache.getId()).delete();
                boolean deleted = sql("delete from ImageCacheVO c where c.id = :id")
                        .param("id", cache.getId()).execute() > 0;
                if (deleted && CephImageCachePoolSelector.isCephImageCacheRecord(cache)) {
                    osdHelper.releaseAvailableCapacity(cache.getInstallUrl(), cache.getSize());
                }
            }
        }.execute();
    }

    private void findUsableSourceCache(List<ImageCacheVO> candidates, int index, boolean cleanupStale,
                                       ReturnValueCompletion<ImageCacheVO> completion) {
        if (index >= candidates.size()) {
            completion.success(null);
            return;
        }

        ImageCacheVO candidate = candidates.get(index);
        checkImageCacheBits(candidate, new ReturnValueCompletion<Boolean>(completion) {
            @Override
            public void success(Boolean existing) {
                if (existing) {
                    completion.success(candidate);
                } else {
                    if (cleanupStale) {
                        removeImageCacheRecord(candidate);
                    }
                    findUsableSourceCache(candidates, index + 1, cleanupStale, completion);
                }
            }

            @Override
            public void fail(ErrorCode errorCode) {
                completion.fail(errorCode);
            }
        });
    }

    private boolean shouldCopyCephBackupStorageImageToSelectedPool(String backupStorageUuid, String backupStorageInstallPath,
                                                                   String selectedImageCachePoolName) {
        String backupStoragePoolName = CephImageCachePoolSelector.getPoolName(backupStorageInstallPath);
        if (StringUtils.isBlank(backupStoragePoolName) || StringUtils.isBlank(selectedImageCachePoolName)
                || backupStoragePoolName.equals(selectedImageCachePoolName)) {
            return false;
        }

        CephBackupStorageVO cephBS = dbf.findByUuid(backupStorageUuid, CephBackupStorageVO.class);
        return cephBS != null && getSelf().getFsid().equals(cephBS.getFsid());
    }

    class DownloadToCache {
        ImageSpec image;
        VolumeSnapshotInventory snapshot;
        boolean incremental;
        String targetVolumeInstallUrl;

        private void doDownload(String selectedImageCachePoolName, ImageCacheVO sourceCache, final ReturnValueCompletion<ImageCacheVO> completion) {
            final FlowChain chain = FlowChainBuilder.newShareFlowChain();
            chain.setName(String.format("prepare-image-cache-ceph-%s-%s", self.getUuid(), selectedImageCachePoolName));
            chain.then(new ShareFlow() {
                String cachePath;
                String snapshotPath;
                long actualSize = image.getInventory().getActualSize();
                String allocatedInstall;

                @Override
                public void setup() {
                    flow(new Flow() {
                        String __name__ = "allocate-primary-storage-capacity-for-image-cache";

                        boolean s = false;

                        @Override
                        public void run(final FlowTrigger trigger, Map data) {
                            AllocatePrimaryStorageSpaceMsg amsg = new AllocatePrimaryStorageSpaceMsg();
                            amsg.setRequiredPrimaryStorageUuid(self.getUuid());
                            amsg.setSize(image.getInventory().getActualSize());
                            amsg.setPurpose(PrimaryStorageAllocationPurpose.DownloadImage.toString());
                            amsg.setImageUuid(image.getInventory().getUuid());
                            amsg.setNoOverProvisioning(true);
                            if (StringUtils.isNotBlank(selectedImageCachePoolName)) {
                                amsg.setRequiredInstallUri(String.format("ceph://%s/", selectedImageCachePoolName));
                            }
                            bus.makeLocalServiceId(amsg, PrimaryStorageConstant.SERVICE_ID);
                            bus.send(amsg, new CloudBusCallBack(trigger) {
                                @Override
                                public void run(MessageReply reply) {
                                    if (!reply.isSuccess()) {
                                        trigger.fail(reply.getError());
                                    } else {
                                        s = true;
                                        AllocatePrimaryStorageSpaceReply ar = (AllocatePrimaryStorageSpaceReply) reply;
                                        allocatedInstall = ar.getAllocatedInstallUrl();
                                        trigger.next();
                                    }
                                }
                            });
                        }

                        @Override
                        public void rollback(FlowRollback trigger, Map data) {
                            if (s) {
                                ReleasePrimaryStorageSpaceMsg rmsg = new ReleasePrimaryStorageSpaceMsg();
                                rmsg.setNoOverProvisioning(true);
                                rmsg.setAllocatedInstallUrl(allocatedInstall);
                                rmsg.setPrimaryStorageUuid(self.getUuid());
                                rmsg.setDiskSize(image.getInventory().getActualSize());
                                bus.makeLocalServiceId(rmsg, PrimaryStorageConstant.SERVICE_ID);
                                bus.send(rmsg);
                            }

                            trigger.rollback();
                        }
                    });

                    flow(new Flow() {
                        String __name__ = "download-from-" + (sourceCache != null ? "image-cache" : (snapshot != null ? "volume" : "backup-storage"));

                        boolean deleteOnRollback;
                        String dstPath;

                        @Override
                        public void run(final FlowTrigger trigger, Map data) {
                            dstPath = makeVolumeInstallPathByTargetPool(image.getInventory().getUuid(),
                                    getTargetPoolNameFromAllocatedUrl(allocatedInstall));
                            if (sourceCache != null) {
                                copyFromImageCache(trigger);
                            } else if (snapshot != null) {
                                if (incremental) {
                                    incrementalCreateFromVolumeSnapshot(trigger);
                                } else {
                                    createFromVolumeSnapshot(trigger);
                                }
                            } else {
                                downloadFromBackupStorage(trigger);
                            }
                        }

                        private void incrementalCreateFromVolumeSnapshot(FlowTrigger trigger) {
                            cloneAndProtectSnaphost(snapshot.getPrimaryStorageInstallPath(), dstPath, new ReturnValueCompletion<CloneRsp>(trigger) {
                                @Override
                                public void success(CloneRsp rsp) {
                                    if (rsp.actualSize != null) {
                                        actualSize = rsp.actualSize;
                                    }
                                    cachePath = rsp.installPath;
                                    trigger.next();
                                }

                                @Override
                                public void fail(ErrorCode errorCode) {
                                    trigger.fail(errorCode);
                                }
                            });
                        }

                        private void copyFromImageCache(FlowTrigger trigger) {
                            String destPoolName = CephImageCachePoolSelector.getPoolName(dstPath);
                            boolean imageShouldExistsOnCephBs = destPoolName != null && destPoolName.equals(Q.New(CephBackupStorageVO.class)
                                    .eq(CephBackupStorageVO_.fsid, getSelf().getFsid())
                                    .select(CephBackupStorageVO_.poolName)
                                    .findValue());
                            copyToCache(trigger, ImageCacheUtil.getImageCachePath(sourceCache.getInstallUrl()), imageShouldExistsOnCephBs);
                        }


                        private void createFromVolumeSnapshot(FlowTrigger trigger) {
                            copyToCache(trigger, snapshot.getPrimaryStorageInstallPath(), false);
                        }

                        private void downloadFromBackupStorage(FlowTrigger trigger) {
                            if (image.getSelectedBackupStorage() == null) {
                                trigger.fail(operr(ORG_ZSTACK_STORAGE_CEPH_PRIMARY_10030, "cannot find backupstorage to download image [%s] to primarystorage [%s] due to lack of Ready and accessible image",
                                        image.getInventory().getUuid(), getSelf().getUuid()));
                                return;
                            }

                            String backupStorageUuid = image.getSelectedBackupStorage().getBackupStorageUuid();
                            String backupStorageInstallPath = image.getSelectedBackupStorage().getInstallPath();
                            if (shouldCopyCephBackupStorageImageToSelectedPool(backupStorageUuid, backupStorageInstallPath, selectedImageCachePoolName)) {
                                copyToCache(trigger, backupStorageInstallPath, false);
                                return;
                            }

                            MediatorDownloadParam param = new MediatorDownloadParam();
                            param.setImage(image);
                            param.setInstallPath(dstPath);
                            param.setPrimaryStorageUuid(self.getUuid());
                            BackupStorageMediator mediator = getBackupStorageMediator(backupStorageUuid);
                            mediator.param = param;

                            deleteOnRollback = mediator.deleteWhenRollbackDownload();
                            mediator.download(new ReturnValueCompletion<VolumeStats>(trigger) {
                                @Override
                                public void success(VolumeStats stats) {
                                    cachePath = stats.getInstallPath();
                                    trigger.next();
                                }

                                @Override
                                public void fail(ErrorCode errorCode) {
                                    trigger.fail(errorCode);
                                }
                            });
                        }

                        private void copyToCache(FlowTrigger trigger, String srcPath, boolean skipIfExisting) {
                            deleteOnRollback = !skipIfExisting;
                            CpCmd cmd = new CpCmd();
                            cmd.resourceUuid = image.getInventory().getUuid();
                            cmd.srcPath = srcPath;
                            cmd.dstPath = dstPath;
                            cmd.shareable = false;
                            cmd.skipIfExisting = skipIfExisting;
                            httpCall(CP_PATH, cmd, CpRsp.class, new ReturnValueCompletion<CpRsp>(trigger) {
                                @Override
                                public void success(CpRsp rsp) {
                                    if (rsp.actualSize != null) {
                                        actualSize = rsp.actualSize;
                                    }
                                    cachePath = StringUtils.isNotBlank(rsp.installPath) ? rsp.installPath : dstPath;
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
                            if (deleteOnRollback && cachePath != null) {
                                DeleteCmd cmd = new DeleteCmd();
                                cmd.installPath = cachePath;
                                httpCall(DELETE_PATH, cmd, DeleteRsp.class, new ReturnValueCompletion<DeleteRsp>(null) {
                                    @Override
                                    public void success(DeleteRsp returnValue) {
                                        logger.debug(String.format("successfully deleted %s", cachePath));
                                    }

                                    @Override
                                    public void fail(ErrorCode errorCode) {
                                        //TODO GC
                                        logger.warn(String.format("unable to delete %s, %s. Need a cleanup", cachePath, errorCode));
                                    }
                                });
                            }

                            trigger.rollback();
                        }
                    });

                    flow(new Flow() {
                        String __name__ = "create-snapshot";

                        boolean needCleanup = false;

                        @Override
                        public void run(final FlowTrigger trigger, Map data) {
                            snapshotPath = String.format("%s@%s", cachePath, image.getInventory().getUuid());
                            CreateSnapshotCmd cmd = new CreateSnapshotCmd();
                            cmd.skipOnExisting = true;
                            cmd.snapshotPath = snapshotPath;
                            httpCall(CREATE_SNAPSHOT_PATH, cmd, CreateSnapshotRsp.class, new ReturnValueCompletion<CreateSnapshotRsp>(trigger) {
                                @Override
                                public void success(CreateSnapshotRsp rsp) {
                                    needCleanup = true;
                                    snapshotPath = rsp.getInstallPath();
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
                            if (needCleanup) {
                                DeleteSnapshotCmd cmd = new DeleteSnapshotCmd();
                                cmd.snapshotPath = snapshotPath;
                                httpCall(DELETE_SNAPSHOT_PATH, cmd, DeleteSnapshotRsp.class, new ReturnValueCompletion<DeleteSnapshotRsp>(null) {
                                    @Override
                                    public void success(DeleteSnapshotRsp returnValue) {
                                        logger.debug(String.format("successfully deleted the snapshot %s", snapshotPath));
                                    }

                                    @Override
                                    public void fail(ErrorCode errorCode) {
                                        //TODO
                                        logger.warn(String.format("unable to delete the snapshot %s, %s. Need a cleanup", snapshotPath, errorCode));
                                    }
                                });
                            }

                            trigger.rollback();
                        }
                    });

                    flow(new NoRollbackFlow() {
                        String __name__ = "protect-snapshot";

                        @Override
                        public void run(final FlowTrigger trigger, Map data) {
                            ProtectSnapshotCmd cmd = new ProtectSnapshotCmd();
                            cmd.snapshotPath = snapshotPath;
                            cmd.ignoreError = true;
                            httpCall(PROTECT_SNAPSHOT_PATH, cmd, ProtectSnapshotRsp.class, new ReturnValueCompletion<ProtectSnapshotRsp>(trigger) {
                                @Override
                                public void success(ProtectSnapshotRsp returnValue) {
                                    trigger.next();
                                }

                                @Override
                                public void fail(ErrorCode errorCode) {
                                    trigger.fail(errorCode);
                                }
                            });
                        }
                    });

                    flow(new Flow() {
                        String __name__ = "persist-db";

                        ImageCacheVO cvo = new ImageCacheVO();

                        @Override
                        public void run(final FlowTrigger trigger, Map data) {
                            cvo.setMd5sum("not calculated");
                            cvo.setSize(image.getInventory().getActualSize());
                            cvo.setInstallUrl(snapshotPath);
                            cvo.setImageUuid(image.getInventory().getUuid());
                            cvo.setPrimaryStorageUuid(self.getUuid());
                            cvo.setMediaType(ImageMediaType.valueOf(image.getInventory().getMediaType()));
                            cvo.setState(ImageCacheState.ready);
                            cvo.setSize(actualSize);
                            cvo = dbf.persistAndRefresh(cvo);
                            data.put(ImageCacheVO.class.getSimpleName(),cvo);
                            trigger.next();
                        }

                        @Override
                        public void rollback(FlowRollback trigger, Map data) {
                            dbf.remove(cvo);
                            trigger.rollback();
                        }
                    });

                    flow(new NoRollbackFlow() {
                        String __name__ = "save-encryption-Integrity-after-create-image-cache";

                        @Override
                        public void run(final FlowTrigger trigger, Map data) {
                            ImageCacheVO finalCvo = (ImageCacheVO) (data.get(ImageCacheVO.class.getSimpleName()));
                            new While<>(pluginRgty.getExtensionList(AfterCreateImageCacheExtensionPoint.class)).each((ext, whileCompletion) -> {
                                ext.saveEncryptAfterCreateImageCache(null, ImageCacheInventory.valueOf(finalCvo), new Completion(whileCompletion) {
                                    @Override
                                    public void success() {
                                        whileCompletion.done();
                                    }

                                    @Override
                                    public void fail(ErrorCode errorCode) {
                                        whileCompletion.addError(errorCode);
                                        whileCompletion.allDone();
                                    }
                                });
                            }).run(new WhileDoneCompletion(completion) {
                                @Override
                                public void done(ErrorCodeList errorCodeList) {
                                    if (!errorCodeList.getCauses().isEmpty()) {
                                        trigger.fail(operr(ORG_ZSTACK_STORAGE_CEPH_PRIMARY_10004, String.format("failed to saveEncryptAfterCreateImageCache: %s", errorCodeList.getCauses().get(0))));
                                        return;
                                    }
                                    trigger.next();
                                }
                            });
                        }
                    });

                    done(new FlowDoneHandler(completion) {
                        @Override
                        public void handle(Map data) {
                            completion.success((ImageCacheVO) (data.get(ImageCacheVO.class.getSimpleName())));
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

        void download(final ReturnValueCompletion<ImageCacheVO> completion) {
            CephImageCachePoolSelector selector = getImageCachePoolSelector();
            submitDownloadTask(selector, selector.select(image.getInventory(), targetVolumeInstallUrl), completion);
        }

        private void submitDownloadTask(CephImageCachePoolSelector selector,
                                        CephImageCachePoolSelector.Selection selection,
                                        ReturnValueCompletion<ImageCacheVO> completion) {
            String syncSignature = String.format("ceph-p-%s-download-image-%s-%s", self.getUuid(),
                    image.getInventory().getUuid(), selection.poolName);
            thdf.chainSubmit(new ChainTask(completion) {
                @Override
                public String getSyncSignature() {
                    return syncSignature;
                }

                private void checkEncryptImageCache(ImageCacheVO cacheVO, final SyncTaskChain chain) {
                    List<AfterCreateImageCacheExtensionPoint> extensionList = pluginRgty.getExtensionList(AfterCreateImageCacheExtensionPoint.class);

                    if (extensionList.isEmpty()) {
                        completion.success(cacheVO);
                        chain.next();
                        return;
                    }

                    extensionList.forEach(ext -> ext.checkEncryptImageCache(null, ImageCacheInventory.valueOf(cacheVO), new Completion(chain) {
                        @Override
                        public void success() {
                            completion.success(cacheVO);
                            chain.next();
                        }

                        @Override
                        public void fail(ErrorCode errorCode) {
                            completion.fail(errorCode);
                            chain.next();
                        }
                    }));
                }


                @Override
                public void run(final SyncTaskChain chain) {
                    prepareInSelectedPool(chain, selector.selectInPool(image.getInventory(), selection.poolName,
                            selection.strategy));
                }

                private void prepareInSelectedPool(final SyncTaskChain chain,
                                                   CephImageCachePoolSelector.Selection currentSelection) {
                    if (currentSelection.cache != null) {
                        checkImageCacheBits(currentSelection.cache, new ReturnValueCompletion<Boolean>(chain) {
                            @Override
                            public void success(Boolean existing) {
                                if (existing) {
                                    logger.debug(String.format("image cache[installUrl:%s] has been existing", currentSelection.cache.getInstallUrl()));
                                    checkEncryptImageCache(currentSelection.cache, chain);
                                } else {
                                    logger.debug(String.format("image cache[installUrl:%s] not found, remove vo and re-prepare", currentSelection.cache.getInstallUrl()));
                                    removeImageCacheRecord(currentSelection.cache);
                                    submitDownloadTask(selector, selector.select(image.getInventory(), targetVolumeInstallUrl,
                                            selection.strategy), completion);
                                    chain.next();
                                }
                            }

                            @Override
                            public void fail(ErrorCode errorCode) {
                                completion.fail(errorCode);
                                chain.next();
                            }
                        });
                        return;
                    }

                    if (CephImageCachePoolSelector.isSnapshotReuseImage(image.getInventory())) {
                        completion.fail(operr("cannot find snapshot reuse image cache[imageUuid:%s, installUrl:%s] on primary storage[uuid:%s]",
                                image.getInventory().getUuid(), image.getInventory().getUrl(), self.getUuid()));
                        chain.next();
                        return;
                    }

                    List<ImageCacheVO> sourceCandidates = selector.listImageCaches(image.getInventory().getUuid()).stream()
                            .filter(CephImageCachePoolSelector::isCephImageCacheRecord)
                            .filter(c -> !StringUtils.equals(currentSelection.poolName,
                                    CephImageCachePoolSelector.getPoolName(c.getInstallUrl())))
                            .collect(Collectors.toList());
                    findUsableSourceCache(sourceCandidates, 0, true, new ReturnValueCompletion<ImageCacheVO>(chain) {
                        @Override
                        public void success(ImageCacheVO sourceCache) {
                            if (sourceCache != null && currentSelection.strategy == CephImageCachePoolStrategy.PreferExistingCache) {
                                checkEncryptImageCache(sourceCache, chain);
                                return;
                            }

                            doDownload(currentSelection.poolName, sourceCache, new ReturnValueCompletion<ImageCacheVO>(chain) {
                                @Override
                                public void success(ImageCacheVO returnValue) {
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
    }

    private void recordImageCacheVolumeReference(long cacheId, String volumeUuid) {
        ImageCacheVolumeRefVO ref = new ImageCacheVolumeRefVO();
        ref.setImageCacheId(cacheId);
        ref.setPrimaryStorageUuid(self.getUuid());
        ref.setVolumeUuid(volumeUuid);
        dbf.persist(ref);
    }

    private void createVolumeFromTemplate(final InstantiateRootVolumeFromTemplateOnPrimaryStorageMsg msg) {
        final InstantiateVolumeOnPrimaryStorageReply reply = new InstantiateVolumeOnPrimaryStorageReply();
        final VmInstanceSpec.ImageSpec ispec = msg.getTemplateSpec();
        String volumeUuid = msg.getVolume().getUuid();
        String imageUuid = ispec.getInventory().getUuid();
        boolean encrypted = tagMgr.hasSystemTag(volumeUuid, VolumeConstant.ENCRYPTED_VOLUME_TAG);
        if (!encrypted && ImageEncryptionSystemTags.ENCRYPTED.hasTag(imageUuid)) {
            reply.setError(encryptedImageRequiresEncryptedVolume(imageUuid, volumeUuid));
            bus.reply(msg, reply);
            return;
        }

        String targetCephPoolName = getTargetPoolNameFromAllocatedUrl(msg.getAllocatedInstallUrl());

        FlowChain chain = FlowChainBuilder.newShareFlowChain();
        chain.setName(String.format("create-root-volume-%s", msg.getVolume().getUuid()));
        chain.then(new ShareFlow() {
            String cloneInstallPath;
            String volumePath = makeVolumeInstallPathByTargetPool(msg.getVolume().getUuid(), targetCephPoolName);
            ImageCacheInventory cache;
            VolumeStats cloneResult;
            ConvertToLuksVolumeMsg luksMsg;
            LuksVolumeWriteReply luksReply;

            @Override
            public void setup() {
                flow(new NoRollbackFlow() {
                    String __name__ = "download-image-to-cache";

                    @Override
                    public void run(final FlowTrigger trigger, Map data) {
                        DownloadVolumeTemplateToPrimaryStorageMsg dmsg = new DownloadVolumeTemplateToPrimaryStorageMsg();
                        dmsg.setPrimaryStorageUuid(msg.getPrimaryStorageUuid());
                        dmsg.setHostUuid(msg.getDestHost() == null ? null : msg.getDestHost().getUuid());
                        dmsg.setTemplateSpec(ispec);
                        dmsg.setTargetVolumeInstallUrl(volumePath);
                        bus.makeTargetServiceIdByResourceUuid(dmsg, PrimaryStorageConstant.SERVICE_ID, dmsg.getPrimaryStorageUuid());
                        bus.send(dmsg, new CloudBusCallBack(trigger) {
                            @Override
                            public void run(MessageReply reply) {
                                if (!reply.isSuccess()) {
                                    trigger.fail(reply.getError());
                                    return;
                                }

                                cache = ((DownloadVolumeTemplateToPrimaryStorageReply) reply).getImageCache();
                                cloneInstallPath = ImageCacheUtil.getImageCachePath(cache);
                                trigger.next();
                            }
                        });
                    }
                });


                flow(new Flow() {
                    String __name__ = "clone-image";

                    @Override
                    public void run(final FlowTrigger trigger, Map data) {
                        if (encrypted) {
                            ImageInventory image = ispec.getInventory();
                            Long virtualSize = image.getSize() < msg.getVolume().getSize() ? msg.getVolume().getSize() : null;
                            luksMsg = newLuksConversionMessage(msg.getVolume().getUuid(), volumePath, virtualSize,
                                    image.getUuid(), cloneInstallPath);
                            writeLuksVolume(luksMsg, volumePath, new ReturnValueCompletion<LuksVolumeWriteReply>(trigger) {
                                @Override
                                public void success(LuksVolumeWriteReply result) {
                                    luksReply = result;
                                    cloneResult = new VolumeStats(volumePath, result.getActualSize());
                                    cloneResult.setFormat(VolumeConstant.VOLUME_FORMAT_RAW);
                                    trigger.next();
                                }

                                @Override
                                public void fail(ErrorCode errorCode) {
                                    trigger.fail(errorCode);
                                }
                            });
                            return;
                        }
                        CloneCmd cmd = new CloneCmd();
                        cmd.srcPath = cloneInstallPath;
                        cmd.dstPath = volumePath;

                        httpCall(CLONE_PATH, cmd, CloneRsp.class, new ReturnValueCompletion<CloneRsp>(trigger) {
                            @Override
                            public void fail(ErrorCode err) {
                                trigger.fail(err);
                            }

                            @Override
                            public void success(CloneRsp ret) {
                                cloneResult = new VolumeStats(volumePath, ret.actualSize);
                                cloneResult.setFormat(VolumeConstant.VOLUME_FORMAT_RAW);
                                trigger.next();
                            }
                        });
                    }

                    @Override
                    public void rollback(FlowRollback trigger, Map data) {
                        if (luksReply == null) {
                            trigger.rollback();
                            return;
                        }
                        rollbackLuksVolumeCreation(volumePath, luksMsg.getHostUuid(), luksReply.getRollbackInfo(),
                                trigger, trigger::rollback);
                    }
                });

                flow(new NoRollbackFlow() {
                    String __name__ = "resize-volume-on-primary-storage";

                    @Override
                    public boolean skip(Map data) {
                        ImageInventory image = ispec.getInventory();
                        return luksReply != null || image.getSize() >= msg.getVolume().getSize();
                    }

                    @Override
                    public void run(final FlowTrigger trigger, Map data) {
                        ResizeVolumeOnPrimaryStorageMsg rmsg = new ResizeVolumeOnPrimaryStorageMsg();
                        rmsg.setVolume(msg.getVolume());
                        rmsg.getVolume().setInstallPath(volumePath);
                        rmsg.setSize(msg.getVolume().getSize());
                        rmsg.setPrimaryStorageUuid(msg.getVolume().getPrimaryStorageUuid());
                        bus.makeTargetServiceIdByResourceUuid(rmsg, PrimaryStorageConstant.SERVICE_ID, msg.getVolume().getPrimaryStorageUuid());
                        bus.send(rmsg, new CloudBusCallBack(trigger) {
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

                flow(new NoRollbackFlow() {
                    String __name__ = "record-image-cache-volume-reference";

                    @Override
                    public boolean skip(Map data) {
                        return luksReply == null;
                    }

                    @Override
                    public void run(FlowTrigger trigger, Map data) {
                        recordImageCacheVolumeReference(cache.getId(), msg.getVolume().getUuid());
                        trigger.next();
                    }
                });

                done(new FlowDoneHandler(msg) {
                    @Override
                    public void handle(Map data) {
                        VolumeInventory vol = msg.getVolume();
                        vol.setInstallPath(cloneResult.getInstallPath());
                        vol.setFormat(cloneResult.getFormat());
                        vol.setActualSize(cloneResult.getActualSize());
                        reply.setVolume(vol);
                        if (luksReply == null) {
                            recordImageCacheVolumeReference(cache.getId(), vol.getUuid());
                        }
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
    protected void handle(final DeleteVolumeOnPrimaryStorageMsg msg) {
        inQueue().name(String.format("delete-volume-on-primarystorage-%s", self.getUuid()))
                .asyncBackup(msg)
                .run(chain -> deleteVolumeOnPrimaryStorage(msg, new NoErrorCompletion(chain) {
                    @Override
                    public void done() {
                        chain.next();
                    }
                }));
    }

    protected void deleteVolumeOnPrimaryStorage(final DeleteVolumeOnPrimaryStorageMsg msg, final NoErrorCompletion completion) {
        msg.getVolume().getUuid();
        DeleteCmd cmd = new DeleteCmd();
        cmd.installPath = msg.getVolume().getInstallPath();

        final DeleteVolumeOnPrimaryStorageReply reply = new DeleteVolumeOnPrimaryStorageReply();

        httpCall(DELETE_PATH, cmd, DeleteRsp.class, new ReturnValueCompletion<DeleteRsp>(msg) {
            @Override
            public void fail(ErrorCode err) {
                if (err.isError(VolumeErrors.VOLUME_IN_USE)) {
                    logger.debug(String.format("unable to delete volume[uuid:%s] right now, skip this GC job because it's in use", msg.getVolume().getUuid()));
                    reply.setError(err);
                    bus.reply(msg, reply);
                    completion.done();
                    return;
                }
                CephDeleteVolumeGC gc = new CephDeleteVolumeGC();
                gc.NAME = String.format("gc-ceph-%s-volume-%s", self.getUuid(), msg.getVolume().getUuid());
                gc.primaryStorageUuid = self.getUuid();
                gc.volume = msg.getVolume();
                gc.deduplicateSubmit(CephGlobalConfig.GC_INTERVAL.value(Long.class), TimeUnit.SECONDS);

                bus.reply(msg, reply);
                completion.done();
            }

            @Override
            public void success(DeleteRsp ret) {
                osdHelper.releaseAvailableCapWithRatio(msg.getVolume().getInstallPath(), msg.getVolume().getSize());
                bus.reply(msg, reply);
                completion.done();
            }
        });
    }

    @Override
    protected void handle(DownloadVolumeTemplateToPrimaryStorageMsg msg) {
        final DownloadVolumeTemplateToPrimaryStorageReply reply = new DownloadVolumeTemplateToPrimaryStorageReply();
        downloadImageToCache(msg.getTemplateSpec(), msg.getTargetVolumeInstallUrl(), new ReturnValueCompletion<ImageCacheVO>(msg) {
            @Override
            public void success(ImageCacheVO cache) {
                reply.setImageCache(ImageCacheInventory.valueOf(cache));
                bus.reply(msg, reply);
            }

            @Override
            public void fail(ErrorCode errorCode) {
                reply.setError(errorCode);
                bus.reply(msg, reply);
            }
        });
    }

    private void downloadImageToCache(ImageSpec image, String targetVolumeInstallUrl,
                                      ReturnValueCompletion<ImageCacheVO> completion) {
        DownloadToCache downloadToCache = new DownloadToCache();
        downloadToCache.image = image;
        downloadToCache.targetVolumeInstallUrl = targetVolumeInstallUrl;
        downloadToCache.download(completion);
    }

    @Override
    protected void handle(DeleteBitsOnPrimaryStorageMsg msg) {
        inQueue().name(String.format("delete-bits-on-primarystorage-%s", self.getUuid()))
                .asyncBackup(msg)
                .run(chain -> deleteBitsOnPrimaryStorage(msg, new NoErrorCompletion(chain) {
                    @Override
                    public void done() {
                        chain.next();
                    }
                }));
    }

    protected void deleteBitsOnPrimaryStorage(final DeleteBitsOnPrimaryStorageMsg msg, final NoErrorCompletion completion) {
        DeleteCmd cmd = new DeleteCmd();
        cmd.installPath = msg.getInstallPath();

        final DeleteBitsOnPrimaryStorageReply reply = new DeleteBitsOnPrimaryStorageReply();

        httpCall(DELETE_PATH, cmd, DeleteRsp.class, new ReturnValueCompletion<DeleteRsp>(msg) {
            @Override
            public void fail(ErrorCode err) {
                reply.setError(err);
                bus.reply(msg, reply);
                completion.done();
            }

            @Override
            public void success(DeleteRsp ret) {
                bus.reply(msg, reply);
                completion.done();
            }
        });
    }

    private void checkCephFsId(String psUuid, String bsUuid) {
        CephPrimaryStorageVO cephPS = dbf.findByUuid(psUuid, CephPrimaryStorageVO.class);
        DebugUtils.Assert(cephPS != null && cephPS.getFsid() != null, String.format("ceph ps: [%s] and its fsid cannot be null", psUuid));
        CephBackupStorageVO cephBS = dbf.findByUuid(bsUuid, CephBackupStorageVO.class);
        if (cephBS != null) {
            DebugUtils.Assert(cephBS.getFsid() != null, String.format("fsid cannot be null in ceph bs:[%s]", bsUuid));
            if (!cephPS.getFsid().equals(cephBS.getFsid())) {
                throw new OperationFailureException(operr(
                ORG_ZSTACK_STORAGE_CEPH_PRIMARY_10005,         "fsid is not same between ps[%s] and bs[%s], create template is forbidden.", psUuid, bsUuid));
            }
        }
    }

    @Override
    protected void check(CreateImageCacheFromVolumeOnPrimaryStorageMsg msg) {}

    @Override
    protected void handle(CreateImageCacheFromVolumeOnPrimaryStorageMsg msg) {
        final CreateImageCacheFromVolumeOnPrimaryStorageReply reply = new CreateImageCacheFromVolumeOnPrimaryStorageReply();
        final TaskProgressRange parentStage = getTaskStage();
        final TaskProgressRange CREATE_SNAPSHOT_STAGE = new TaskProgressRange(0, 10);
        final TaskProgressRange CREATE_IMAGE_CACHE_STAGE = new TaskProgressRange(10, 100);

        String volumeUuid = msg.getVolumeInventory().getUuid();
        String imageUuid = msg.getImageInventory().getUuid();

        FlowChain chain = FlowChainBuilder.newShareFlowChain();
        chain.setName(String.format("create-snapshot-and-image-from-volume-%s", volumeUuid));
        chain.preCheck(data -> buildErrIfCanceled());
        chain.then(new ShareFlow() {
            VolumeSnapshotInventory snapshot;

            @Override
            public void setup() {
                flow(new NoRollbackFlow() {
                    String __name__ = "create-volume-snapshot";

                    @Override
                    public void run(final FlowTrigger trigger, Map data) {
                        String volumeAccountUuid = acntMgr.getOwnerAccountUuidOfResource(volumeUuid);
                        TaskProgressRange stage = markTaskStage(parentStage, CREATE_SNAPSHOT_STAGE);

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
                                snapshot = createVolumeSnapshotReply.getInventory();
                                reportProgress(stage.getEnd().toString());
                                trigger.next();
                            }
                        });

                    }
                });

                flow(new NoRollbackFlow() {
                    String __name__ = "create-image-cache-from-volume-snapshot";

                    @Override
                    public void run(final FlowTrigger trigger, Map data) {
                        TaskProgressRange stage = markTaskStage(parentStage, CREATE_IMAGE_CACHE_STAGE);
                        DownloadToCache cache = new DownloadToCache();
                        cache.image = new ImageSpec();
                        cache.image.setInventory(msg.getImageInventory());
                        cache.snapshot = snapshot;
                        cache.download(new ReturnValueCompletion<ImageCacheVO>(trigger) {
                            @Override
                            public void success(ImageCacheVO cache) {
                                reply.setActualSize(cache.getSize());
                                reportProgress(stage.getEnd().toString());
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
                        logger.debug(String.format("successfully create template[uuid:%s] from volume[uuid:%s]", imageUuid, volumeUuid));
                        bus.reply(msg, reply);
                    }
                });

                error(new FlowErrorHandler(msg) {
                    @Override
                    public void handle(ErrorCode errCode, Map data) {
                        logger.warn(String.format("failed to create template from volume[uuid:%s], because %s", volumeUuid, errCode));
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
            ProtectSnapshotCmd cmd = new ProtectSnapshotCmd();
            cmd.snapshotPath = msg.getVolumeSnapshot().getPrimaryStorageInstallPath();
            cmd.ignoreError = true;
            httpCall(PROTECT_SNAPSHOT_PATH, cmd, ProtectSnapshotRsp.class, new ReturnValueCompletion<ProtectSnapshotRsp>(msg) {
                @Override
                public void success(ProtectSnapshotRsp returnValue) {
                    ImageCacheVO cache = createTemporaryImageCacheFromVolumeSnapshot(msg.getImageInventory(), msg.getVolumeSnapshot());
                    dbf.persist(cache);
                    reply.setInventory(cache.toInventory());
                    reply.setIncremental(true);
                    bus.reply(msg, reply);
                }

                @Override
                public void fail(ErrorCode errorCode) {
                    reply.setError(errorCode);
                    bus.reply(msg, reply);
                }
            });
            return;
        }

        DownloadToCache cache = new DownloadToCache();
        cache.image = new ImageSpec();
        cache.image.setInventory(msg.getImageInventory());
        cache.snapshot = msg.getVolumeSnapshot();
        cache.incremental = incremental;
        cache.download(new ReturnValueCompletion<ImageCacheVO>(msg) {
            @Override
            public void success(ImageCacheVO inv) {
                reportProgress(getTaskStage().getEnd().toString());
                reply.setIncremental(cache.incremental);
                reply.setInventory(inv.toInventory());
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
    protected void check(CreateTemplateFromVolumeOnPrimaryStorageMsg msg) {}

    @Override
    protected void handle(final CreateTemplateFromVolumeOnPrimaryStorageMsg msg) {
        final CreateTemplateFromVolumeOnPrimaryStorageReply reply = new CreateTemplateFromVolumeOnPrimaryStorageReply();
        final TaskProgressRange parentStage = getTaskStage();
        final TaskProgressRange CREATE_SNAPSHOT_STAGE = new TaskProgressRange(0, 10);
        final TaskProgressRange CREATE_IMAGE_STAGE = new TaskProgressRange(10, 90);
        final TaskProgressRange UNDO_SNAPSHOT_CREATION_STAGE = new TaskProgressRange(90, 100);

        checkCephFsId(msg.getPrimaryStorageUuid(), msg.getBackupStorageUuid());

        String volumeUuid = msg.getVolumeInventory().getUuid();
        String imageUuid = msg.getImageInventory().getUuid();

        FlowChain chain = FlowChainBuilder.newShareFlowChain();
        chain.setName(String.format("create-snapshot-and-image-from-volume-%s", volumeUuid));
        chain.preCheck(data -> buildErrIfCanceled());
        chain.then(new ShareFlow() {

            VolumeSnapshotInventory snapshot;
            CreateTemplateFromVolumeSnapshotReply imageReply;

            @Override
            public void setup() {

                flow(new Flow() {
                    String __name__ = "create-volume-snapshot";

                    @Override
                    public boolean skip(Map data) {
                        if (msg instanceof CreateTemplateFromVolumeSnapshotOnPrimaryStorageMsg) {
                            CreateTemplateFromVolumeSnapshotOnPrimaryStorageMsg vsmsg = (CreateTemplateFromVolumeSnapshotOnPrimaryStorageMsg) msg;
                            VolumeSnapshotVO snapshotVO = dbf.findByUuid(vsmsg.getSnapshotUuid(), VolumeSnapshotVO.class);
                            snapshot = VolumeSnapshotInventory.valueOf(snapshotVO);
                            return true;
                        }
                        return false;
                    }
                    @Override
                    public void run(final FlowTrigger trigger, Map data) {
                        String volumeAccountUuid = acntMgr.getOwnerAccountUuidOfResource(volumeUuid);
                        TaskProgressRange stage = markTaskStage(parentStage, CREATE_SNAPSHOT_STAGE);

                        // 1. create snapshot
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
                                snapshot = createVolumeSnapshotReply.getInventory();
                                reportProgress(stage.getEnd().toString());

                                CephPrimaryStorageCanonicalEvents.ImageInnerSnapshotCreated data = new CephPrimaryStorageCanonicalEvents.ImageInnerSnapshotCreated();
                                data.imageUuid = imageUuid;
                                data.primaryStorageUuid = self.getUuid();
                                data.snapshot = snapshot;
                                data.fire();

                                trigger.next();
                            }
                        });

                    }

                    @Override
                    public void rollback(FlowRollback trigger, Map data) {
                        if (msg instanceof CreateTemplateFromVolumeSnapshotOnPrimaryStorageMsg ||
                                !PrimaryStorageGlobalConfig.UNDO_TEMP_SNAPSHOT.value(Boolean.class)) {
                            trigger.rollback();
                            return;
                        }
                        VolumeSnapshotDeletionMsg dmsg = new VolumeSnapshotDeletionMsg();
                        dmsg.setTreeUuid(snapshot.getTreeUuid());
                        dmsg.setVolumeUuid(snapshot.getVolumeUuid());
                        dmsg.setSnapshotUuid(snapshot.getUuid());
                        dmsg.setDirection(DeleteVolumeSnapshotDirection.Commit.toString());
                        dmsg.setScope(DeleteVolumeSnapshotScope.Single.toString());
                        bus.makeTargetServiceIdByResourceUuid(dmsg, VolumeSnapshotConstant.SERVICE_ID, snapshot.getUuid());
                        bus.send(dmsg, new CloudBusCallBack(msg) {
                            @Override
                            public void run(MessageReply reply) {
                                trigger.rollback();
                            }
                        });
                    }
                });

                flow(new NoRollbackFlow() {
                    String __name__ = "create-template-from-volume-snapshot";

                    @Override
                    public void run(final FlowTrigger trigger, Map data) {
                        // 2.create image
                        TaskProgressRange stage = markTaskStage(parentStage, CREATE_IMAGE_STAGE);

                        VolumeSnapshotVO vo = dbf.findByUuid(snapshot.getUuid(), VolumeSnapshotVO.class);
                        String treeUuid = vo.getTreeUuid();

                        CreateTemplateFromVolumeSnapshotMsg cmsg = new CreateTemplateFromVolumeSnapshotMsg();
                        cmsg.setSnapshotUuid(snapshot.getUuid());
                        cmsg.setImageUuid(imageUuid);
                        cmsg.setVolumeUuid(snapshot.getVolumeUuid());
                        cmsg.setTreeUuid(treeUuid);
                        cmsg.setBackupStorageUuid(msg.getBackupStorageUuid());

                        String resourceUuid = volumeUuid != null ? volumeUuid : treeUuid;
                        bus.makeTargetServiceIdByResourceUuid(cmsg, VolumeSnapshotConstant.SERVICE_ID, resourceUuid);
                        bus.send(cmsg, new CloudBusCallBack(trigger) {
                            @Override
                            public void run(MessageReply r) {
                                if (!r.isSuccess()) {
                                    trigger.fail(r.getError());
                                    return;
                                }

                                imageReply = (CreateTemplateFromVolumeSnapshotReply)r;
                                reportProgress(stage.getEnd().toString());
                                trigger.next();
                            }
                        });
                    }
                });

                flow(new NoRollbackFlow() {
                    String __name__ = "delete-temp-snapshot";

                    @Override
                    public boolean skip(Map data) {
                        return msg instanceof CreateTemplateFromVolumeSnapshotOnPrimaryStorageMsg ||
                                !PrimaryStorageGlobalConfig.UNDO_TEMP_SNAPSHOT.value(Boolean.class);
                    }

                    @Override
                    public void run(FlowTrigger trigger, Map data) {
                        TaskProgressRange stage = markTaskStage(parentStage, UNDO_SNAPSHOT_CREATION_STAGE);

                        VolumeSnapshotDeletionMsg dmsg = new VolumeSnapshotDeletionMsg();
                        dmsg.setTreeUuid(snapshot.getTreeUuid());
                        dmsg.setVolumeUuid(snapshot.getVolumeUuid());
                        dmsg.setSnapshotUuid(snapshot.getUuid());
                        dmsg.setScope(DeleteVolumeSnapshotScope.Single.toString());
                        dmsg.setDirection(DeleteVolumeSnapshotDirection.Commit.toString());
                        bus.makeTargetServiceIdByResourceUuid(dmsg, VolumeSnapshotConstant.SERVICE_ID, snapshot.getUuid());
                        bus.send(dmsg, new CloudBusCallBack(msg) {
                            @Override
                            public void run(MessageReply reply) {
                                if (!reply.isSuccess()) {
                                    trigger.fail(reply.getError());
                                    return;
                                }

                                reportProgress(stage.getEnd().toString());
                                trigger.next();
                            }
                        });
                    }
                });

                done(new FlowDoneHandler(msg) {
                    @Override
                    public void handle(Map data) {
                        logger.debug(String.format("successfully create template[uuid:%s] from volume[uuid:%s]", imageUuid, volumeUuid));
                        reply.setTemplateBackupStorageInstallPath(imageReply.getBackupStorageInstallPath());
                        reply.setFormat(snapshot.getFormat());
                        bus.reply(msg, reply);
                    }
                });

                error(new FlowErrorHandler(msg) {
                    @Override
                    public void handle(ErrorCode errCode, Map data) {
                        logger.warn(String.format("failed to create template from volume[uuid:%s], because %s", volumeUuid, errCode));
                        reply.setError(errCode);
                        bus.reply(msg, reply);
                    }
                });
            }
        }).start();
    }

    @Override
    protected void handle(CancelJobOnPrimaryStorageMsg msg) {
        inQueue().name(String.format("cancel-job-on-primarystorage-%s", self.getUuid()))
                .asyncBackup(msg)
                .run(chain -> cancelJobOnPrimaryStorage(msg, new NoErrorCompletion(chain) {
                    @Override
                    public void done() {
                        chain.next();
                    }
                }));
    }

    protected void cancelJobOnPrimaryStorage(CancelJobOnPrimaryStorageMsg msg, final NoErrorCompletion completion) {
        final CancelJobOnPrimaryStorageReply reply = new CancelJobOnPrimaryStorageReply();
        CancelCmd cmd = new CancelCmd();
        cmd.setCancellationApiId(msg.getCancellationApiId());
        new HttpCaller<>(AgentConstant.CANCEL_JOB, cmd, AgentResponse.class, new ReturnValueCompletion<AgentResponse>(msg) {
            @Override
            public void success(AgentResponse rsp) {
                bus.reply(msg, reply);
                completion.done();
            }

            @Override
            public void fail(ErrorCode errorCode) {
                reply.setError(errorCode);
                bus.reply(msg, reply);
                completion.done();
            }
        }).specifyOrder(msg.getCancellationApiId()).tryNext().call();
    }

    @Override
    protected void handle(DownloadDataVolumeToPrimaryStorageMsg msg) {
        inQueue().name(String.format("download-data-volume-to-primarystorage-%s", self.getUuid()))
                .asyncBackup(msg)
                .run(chain -> downloadDataVolumeToPrimaryStorage(msg, new NoErrorCompletion(chain) {
                    @Override
                    public void done() {
                        chain.next();
                    }
                }));
    }

    protected void downloadDataVolumeToPrimaryStorage(final DownloadDataVolumeToPrimaryStorageMsg msg, final NoErrorCompletion completion) {
        final DownloadDataVolumeToPrimaryStorageReply reply = new DownloadDataVolumeToPrimaryStorageReply();

        ImageSpec spec = new ImageSpec();
        spec.setInventory(msg.getImage());
        spec.setSelectedBackupStorage(msg.getBackupStorageRef());
        String volumePath = makeVolumeInstallPathByTargetPool(msg.getVolumeUuid(),
                getTargetPoolNameFromAllocatedUrl(msg.getAllocatedInstallUrl()));
        ReturnValueCompletion<VolumeStats> downloaded = new ReturnValueCompletion<VolumeStats>(msg) {
            @Override
            public void success(VolumeStats returnValue) {
                reply.setInstallPath(returnValue.getInstallPath());
                reply.setFormat(returnValue.getFormat() == null ? VolumeConstant.VOLUME_FORMAT_RAW : returnValue.getFormat());
                reply.setSize(returnValue.getSize());
                reply.setActualSize(returnValue.getActualSize());
                bus.reply(msg, reply);
                completion.done();
            }

            @Override
            public void fail(ErrorCode errorCode) {
                reply.setError(errorCode);
                bus.reply(msg, reply);
                completion.done();
            }
        };

        if (tagMgr.hasSystemTag(msg.getVolumeUuid(), VolumeConstant.ENCRYPTED_VOLUME_TAG)) {
            downloadEncryptedDataVolume(msg.getVolumeUuid(), volumePath, spec, downloaded);
            return;
        }
        if (ImageEncryptionSystemTags.ENCRYPTED.hasTag(msg.getImage().getUuid())) {
            downloaded.fail(encryptedImageRequiresEncryptedVolume(msg.getImage().getUuid(), msg.getVolumeUuid()));
            return;
        }

        BackupStorageMediator mediator = getBackupStorageMediator(msg.getBackupStorageRef().getBackupStorageUuid());
        MediatorDownloadParam param = new MediatorDownloadParam();
        param.setImage(spec);
        param.setInstallPath(volumePath);
        param.setPrimaryStorageUuid(self.getUuid());
        Boolean shareable = Q.New(VolumeVO.class).select(VolumeVO_.isShareable)
                .eq(VolumeVO_.uuid, msg.getVolumeUuid()).findValue();
        param.setShareable(Objects.requireNonNull(shareable, "target volume no longer exists"));
        mediator.param = param;
        mediator.download(downloaded);
    }

    private ErrorCode encryptedImageRequiresEncryptedVolume(String imageUuid, String volumeUuid) {
        return operr(ORG_ZSTACK_STORAGE_CEPH_PRIMARY_ENCRYPTION_10001,
                "encrypted image[uuid:%s] requires an encrypted Ceph target volume[uuid:%s]", imageUuid, volumeUuid);
    }

    private void downloadEncryptedDataVolume(String volumeUuid, String volumePath, ImageSpec spec,
                                             ReturnValueCompletion<VolumeStats> completion) {
        DownloadToCache downloadToCache = new DownloadToCache();
        downloadToCache.image = spec;
        downloadToCache.download(new ReturnValueCompletion<ImageCacheVO>(completion) {
            @Override
            public void success(ImageCacheVO cache) {
                ImageInventory image = spec.getInventory();
                ConvertToLuksVolumeMsg msg = newLuksConversionMessage(volumeUuid, volumePath, null,
                        image.getUuid(), ImageCacheUtil.getImageCachePath(cache.getInstallUrl()));
                writeLuksVolume(msg, volumePath, new ReturnValueCompletion<LuksVolumeWriteReply>(completion) {
                    @Override
                    public void success(LuksVolumeWriteReply result) {
                        Long actualSize = result.getActualSize() == null ? image.getActualSize() : result.getActualSize();
                        VolumeStats stats = new VolumeStats(volumePath, actualSize, image.getSize());
                        stats.setFormat(VolumeConstant.VOLUME_FORMAT_RAW);
                        completion.success(stats);
                    }

                    @Override
                    public void fail(ErrorCode errorCode) {
                        completion.fail(errorCode);
                    }
                });
            }

            @Override
            public void fail(ErrorCode errorCode) {
                completion.fail(errorCode);
            }
        });
    }

    @Override
    protected void handle(GetInstallPathForDataVolumeDownloadMsg msg) {
        GetInstallPathForDataVolumeDownloadReply reply = new GetInstallPathForDataVolumeDownloadReply();
        reply.setInstallPath(makeVolumeInstallPathByTargetPool(msg.getVolumeUuid(),
                getTargetPoolNameFromAllocatedUrl(msg.getAllocatedInstallUrl())));
        bus.reply(msg, reply);
    }

    @Override
    protected void handle(DeleteVolumeBitsOnPrimaryStorageMsg msg) {
        inQueue().name(String.format("delete-volume-bits-on-primarystorage-%s", self.getUuid()))
                .asyncBackup(msg)
                .run(chain -> deleteVolumeBitsOnPrimaryStorage(msg, new NoErrorCompletion(chain) {
                    @Override
                    public void done() {
                        chain.next();
                    }
                }));
    }

    protected void deleteVolumeBitsOnPrimaryStorage(final DeleteVolumeBitsOnPrimaryStorageMsg msg, final NoErrorCompletion completion) {
        DeleteCmd cmd = new DeleteCmd();
        cmd.installPath = msg.getInstallPath();

        final DeleteVolumeBitsOnPrimaryStorageReply reply = new DeleteVolumeBitsOnPrimaryStorageReply();

        httpCall(DELETE_PATH, cmd, DeleteRsp.class, new ReturnValueCompletion<DeleteRsp>(msg) {
            @Override
            public void fail(ErrorCode err) {
                reply.setError(err);
                bus.reply(msg, reply);
                completion.done();
            }

            @Override
            public void success(DeleteRsp ret) {
                osdHelper.releaseAvailableCapWithRatio(msg.getInstallPath(), msg.getSize());
                bus.reply(msg, reply);
                completion.done();
            }
        });
    }

    @Override
    protected void handle(final DownloadIsoToPrimaryStorageMsg msg) {
        final DownloadIsoToPrimaryStorageReply reply = new DownloadIsoToPrimaryStorageReply();
        DownloadToCache downloadToCache = new DownloadToCache();
        downloadToCache.image = msg.getIsoSpec();
        downloadToCache.download(new ReturnValueCompletion<ImageCacheVO>(msg) {
            @Override
            public void success(ImageCacheVO returnValue) {
                reply.setInstallPath(returnValue.getInstallUrl());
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
    protected void handle(DeleteIsoFromPrimaryStorageMsg msg) {
        DeleteIsoFromPrimaryStorageReply reply = new DeleteIsoFromPrimaryStorageReply();
        bus.reply(msg, reply);
    }

    @Override
    protected void handle(AskVolumeSnapshotCapabilityMsg msg) {
        AskVolumeSnapshotCapabilityReply reply = new AskVolumeSnapshotCapabilityReply();
        VolumeSnapshotCapability cap = new VolumeSnapshotCapability();

        String volumeType = msg.getVolume().getType();
        if (VolumeType.Data.toString().equals(volumeType) || VolumeType.Root.toString().equals(volumeType)) {
            cap.setSupport(true);
            cap.setArrangementType(VolumeSnapshotArrangementType.INDIVIDUAL);
            cap.setPlacementType(VolumeSnapshotCapability.VolumeSnapshotPlacementType.INTERNAL);
            cap.setVolumePathFromInternalSnapshotRegex("^[^@]+");
        } else if (VolumeType.Memory.toString().equals(volumeType)) {
            cap.setSupport(false);
        } else {
            throw new CloudRuntimeException(String.format("unknown volume type %s", volumeType));
        }

        reply.setCapability(cap);
        bus.reply(msg, reply);
    }

    @Override
    protected void handle(SyncVolumeSizeOnPrimaryStorageMsg msg) {
        SyncVolumeSizeOnPrimaryStorageReply reply = new SyncVolumeSizeOnPrimaryStorageReply();
        syncVolumeSize(msg.getVolumeUuid(), msg.getInstallPath(), new ReturnValueCompletion<GetVolumeSizeRsp>(msg) {
            @Override
            public void success(GetVolumeSizeRsp rsp) {
                markVolumeActualSize(msg.getVolumeUuid(), rsp.actualSize);

                // some ceph version has no way to get actual size
                long asize = rsp.actualSize != null ? rsp.actualSize : Q.New(VolumeVO.class)
                        .select(VolumeVO_.actualSize)
                        .eq(VolumeVO_.uuid, msg.getVolumeUuid())
                        .findValue();
                reply.setActualSize(asize);
                reply.setSize(rsp.size);
                reply.setWithInternalSnapshot(true);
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
        // TODO: estimate template size
        syncVolumeSize(msg.getVolumeUuid(), msg.getInstallPath(), new ReturnValueCompletion<GetVolumeSizeRsp>(msg) {
            @Override
            public void success(GetVolumeSizeRsp rsp) {
                markVolumeActualSize(msg.getVolumeUuid(), rsp.actualSize);

                // some ceph version has no way to get actual size
                long asize = rsp.actualSize != null ? rsp.actualSize : Q.New(VolumeVO.class)
                        .select(VolumeVO_.actualSize)
                        .eq(VolumeVO_.uuid, msg.getVolumeUuid())
                        .findValue();
                reply.setActualSize(asize);
                reply.setSize(rsp.size);
                reply.setWithInternalSnapshot(true);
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
        inQueue().name(String.format("batch-sync-volume-size-on-primarystorage-%s", self.getUuid()))
                .asyncBackup(msg)
                .run(chain -> BatchSyncVolumeSizeOnPrimaryStorage(msg, new NoErrorCompletion(chain) {
                    @Override
                    public void done() {
                        chain.next();
                    }
                }));
    }

    private GetVolumeSizeCmd getVolumeSizeCmd(String volumeUuid, String installPath) {
        GetVolumeSizeCmd cmd = new GetVolumeSizeCmd();
        cmd.fsId = getSelf().getFsid();
        cmd.uuid = self.getUuid();
        cmd.volumeUuid = volumeUuid;
        cmd.installPath = installPath;
        return cmd;
    }

    protected void syncVolumeSize(String volumeUuid, String installPath, final ReturnValueCompletion<GetVolumeSizeRsp> completion) {
        GetVolumeSizeCmd cmd = getVolumeSizeCmd(volumeUuid, installPath);
        if (!VolumeSystemTags.ENCRYPTED.hasTag(volumeUuid)) {
            httpCall(GET_VOLUME_SIZE_PATH, cmd, GetVolumeSizeRsp.class, completion);
            return;
        }

        httpCall(GET_VOLUME_SIZE_PATH, cmd, GetVolumeSizeRsp.class, new ReturnValueCompletion<GetVolumeSizeRsp>(completion) {
            @Override
            public void success(GetVolumeSizeRsp stats) {
                readLuksVolumeSize(cmd, stats, completion);
            }

            @Override
            public void fail(ErrorCode errorCode) {
                completion.fail(errorCode);
            }
        });
    }

    private void readLuksVolumeSize(GetVolumeSizeCmd cmd, GetVolumeSizeRsp stats, ReturnValueCompletion<GetVolumeSizeRsp> completion) {
        httpCall(GET_LUKS_VOLUME_SIZE_PATH, cmd, GetVolumeSizeRsp.class, new ReturnValueCompletion<GetVolumeSizeRsp>(completion) {
            @Override
            public void success(GetVolumeSizeRsp luks) {
                stats.size = luks.size;
                completion.success(stats);
            }

            @Override
            public void fail(ErrorCode errorCode) {
                completion.fail(errorCode);
            }
        });
    }

    private void BatchSyncVolumeSizeOnPrimaryStorage(BatchSyncVolumeSizeOnPrimaryStorageMsg msg, NoErrorCompletion completion) {
        BatchSyncVolumeSizeOnPrimaryStorageReply reply = new BatchSyncVolumeSizeOnPrimaryStorageReply();

        GetBatchVolumeSizeCmd cmd = new GetBatchVolumeSizeCmd();
        cmd.volumeUuidInstallPaths = msg.getVolumeUuidInstallPaths();
        cmd.fsId = getSelf().getFsid();
        cmd.uuid = self.getUuid();

        httpCall(BATCH_GET_VOLUME_SIZE_PATH, cmd, GetBatchVolumeSizeRsp.class, new ReturnValueCompletion<GetBatchVolumeSizeRsp>(msg) {
            @Override
            public void success(GetBatchVolumeSizeRsp rsp) {
                for (Map.Entry<String, Long> e : rsp.actualSizes.entrySet()) {
                    String volumeUuid = e.getKey();
                    Long actualSize = e.getValue();
                    markVolumeActualSize(volumeUuid, actualSize);
                }

                reply.setActualSizes(rsp.actualSizes);
                bus.reply(msg, reply);
                completion.done();
            }

            @Override
            public void fail(ErrorCode errorCode) {
                reply.setError(errorCode);
                bus.reply(msg, reply);
                completion.done();
            }
        });

    }

    private void markVolumeActualSize(String volumeUuid, Long actualSize) {
        boolean flag = VolumeSystemTags.NOT_SUPPORT_ACTUAL_SIZE_FLAG.hasTag(volumeUuid);

        if (actualSize == null && flag) {
            return;
        }

        if (actualSize == null) {
            SystemTagCreator creator = VolumeSystemTags.NOT_SUPPORT_ACTUAL_SIZE_FLAG.newSystemTagCreator(volumeUuid);
            creator.setTagByTokens(map(e( VolumeSystemTags.NOT_SUPPORT_ACTUAL_SIZE_FLAG_TOKEN, true)));
            creator.unique = true;
            creator.create();
            return;
        }

        if (flag) {
            VolumeSystemTags.NOT_SUPPORT_ACTUAL_SIZE_FLAG.delete(volumeUuid);
        }
    }

    protected <T extends AgentResponse> void httpCall(final String path, final AgentCommand cmd, final Class<T> retClass, final ReturnValueCompletion<T> callback) {
        httpCall(path, cmd, retClass, callback, null, 0);
    }

    protected <T extends AgentResponse> void httpCall(final String path, final AgentCommand cmd, final Class<T> retClass, final ReturnValueCompletion<T> callback, TimeUnit unit, long timeout) {
        new HttpCaller<>(path, cmd, retClass, callback, unit, timeout).call();
    }

    public class HttpCaller<T extends AgentResponse> {
        private Iterator<CephPrimaryStorageMonBase> it;
        private final List<CephPrimaryStorageMonVO> monVOs;
        private final ErrorCodeList errorCodes = new ErrorCodeList();

        private final String path;
        private final AgentCommand cmd;
        private final Class<T> retClass;
        private final ReturnValueCompletion<T> callback;
        private final TimeUnit unit;
        private final long timeout;

        private boolean tryNext = false;

        public HttpCaller(String path, AgentCommand cmd, Class<T> retClass, ReturnValueCompletion<T> callback) {
            this(path, cmd, retClass, callback, null, 0);
        }

        public HttpCaller(String path, AgentCommand cmd, Class<T> retClass, ReturnValueCompletion<T> callback, TimeUnit unit, long timeout) {
            this.path = path;
            this.cmd = cmd;
            this.retClass = retClass;
            this.callback = callback;
            this.unit = unit;
            this.timeout = timeout;
            this.monVOs = prepareMons();
        }

        public void call() {
            prepareMonsIterator();
            prepareCmd();
            doCall();
        }

        // specify mons order by randomFactor to ensure that the same mon receive cmd every time.
        HttpCaller<T> specifyOrder(String randomFactor) {
            CollectionUtils.shuffleByKeySeed(monVOs, randomFactor, ResourceVO::getUuid);
            return this;
        }

        HttpCaller<T> specifyOrder(Comparator<? super CephPrimaryStorageMonVO> c) {
            monVOs.sort(c);
            return this;
        }

        HttpCaller<T> tryNext() {
            this.tryNext = true;
            return this;
        }

        HttpCaller<T> setAvoidMonUuids(List<String> avoidMonUuids) {
            if (monVOs.size() > 1 && avoidMonUuids != null) {
                monVOs.removeIf(it -> avoidMonUuids.contains(it.getUuid()));
            }
            return this;
        }

        private void prepareCmd() {
            if (cmd instanceof CpCmd) {
                ((CpCmd) cmd).rbdConcurrentManagementOps = rcf.getResourceConfigValue(
                        CephGlobalConfig.RBD_CONCURRENT_MANAGEMENT_OPS, self.getUuid(), Integer.class);
            }
            if (cmd instanceof DeleteCmd) {
                ((DeleteCmd) cmd).setExpirationTime(CephGlobalConfig.IMAGE_EXPIRATION_TIME.value(Long.class));
            }
            cmd.setUuid(self.getUuid());
            cmd.setFsId(getSelf().getFsid());
        }

        private List<CephPrimaryStorageMonVO> prepareMons() {
            final List<CephPrimaryStorageMonVO> mons = new ArrayList<>(getSelf().getMons());

            Collections.shuffle(mons);

            mons.removeIf(it -> it.getStatus() != MonStatus.Connected);
            if (mons.isEmpty()) {
                throw new OperationFailureException(operr(
                ORG_ZSTACK_STORAGE_CEPH_PRIMARY_10006,         "all ceph mons of primary storage[uuid:%s] are not in Connected state", self.getUuid())
                );
            }

            return mons;
        }

        private void prepareMonsIterator() {
            it = monVOs.stream().map(CephPrimaryStorageMonBase::new).collect(Collectors.toList()).iterator();
        }

        private void doCall() {
            if (!it.hasNext()) {
                callback.fail(operr(ORG_ZSTACK_STORAGE_CEPH_PRIMARY_10007, errorCodes, "all monitors cannot execute http call[%s]", path)
                );

                return;
            }

            CephPrimaryStorageMonBase base = it.next();
            cmd.monUuid = base.getSelf().getUuid();
            cmd.monIp = base.getSelf().getHostname();

            ReturnValueCompletion<T> completion = new ReturnValueCompletion<T>(callback) {
                @Override
                public void success(T ret) {
                    if (!(cmd instanceof InitCmd)) {
                        updateCapacityIfNeeded(ret);
                    }

                    callback.success(ret);
                }

                @Override
                public void fail(ErrorCode errorCode) {
                    if (!errorCode.isError(SysErrors.OPERATION_ERROR) && !errorCode.isError(VolumeErrors.VOLUME_IN_USE)
                            && !errorCode.isError(SysErrors.TIMEOUT)) {
                        logger.warn(String.format("mon[%s] failed to execute http call[%s], error is: %s",
                                base.getSelf().getHostname(), path, JSONObjectUtil.toJsonString(errorCode)));
                        errorCodes.getCauses().add(errorCode);
                        doCall();
                        return;
                    }

                    if (tryNext) {
                        doCall();
                    } else {
                        callback.fail(errorCode);
                    }
                }
            };

            if (unit == null) {
                base.httpCall(path, cmd, retClass, completion);
            } else {
                base.httpCall(path, cmd, retClass, completion, unit, timeout);
            }
        }

        private void updateCapacityIfNeeded(AgentResponse rsp) {
            if (rsp.totalCapacity != null && rsp.availableCapacity != null) {
                CephCapacity cephCapacity = new CephCapacity(getSelf().getFsid(), rsp);
                new CephCapacityUpdater().update(cephCapacity);
            }
        }
    }

    private void connect(final boolean newAdded, final Completion completion) {
        final List<CephPrimaryStorageMonBase> mons = CollectionUtils.transformToList(getSelf().getMons(),
                CephPrimaryStorageMonBase::new);

        class Connector {
            private final ErrorCodeList errorCodes = new ErrorCodeList();
            private final Iterator<CephPrimaryStorageMonBase> it = mons.iterator();

            void connect(final FlowTrigger trigger) {
                if (!it.hasNext()) {
                    if (errorCodes.getCauses().size() == mons.size()) {
                        if (errorCodes.getCauses().isEmpty()) {
                            trigger.fail(operr(ORG_ZSTACK_STORAGE_CEPH_PRIMARY_10008, "unable to connect to the ceph primary storage[uuid:%s]," +
                                    " failed to connect all ceph monitors.", self.getUuid()));
                        } else {
                            trigger.fail(operr(ORG_ZSTACK_STORAGE_CEPH_PRIMARY_10009, errorCodes, "unable to connect to the ceph primary storage[uuid:%s]," +
                                            " failed to connect all ceph monitors.",
                                    self.getUuid()));
                        }
                    } else {
                        // reload because mon status changed
                        PrimaryStorageVO vo = dbf.reload(self);
                        if (vo == null) {
                            if (newAdded) {
                                if (!getSelf().getMons().isEmpty()) {
                                    dbf.removeCollection(getSelf().getMons(), CephPrimaryStorageMonVO.class);
                                }
                            }
                            trigger.fail(operr(ORG_ZSTACK_STORAGE_CEPH_PRIMARY_10010, "ceph primary storage[uuid:%s] may have been deleted.", self.getUuid()));
                        } else {
                            self = vo;
                            trigger.next();
                        }
                    }

                    return;
                }

                final CephPrimaryStorageMonBase base = it.next();
                base.connect(newAdded, new Completion(trigger) {
                    @Override
                    public void success() {
                        connect(trigger);
                    }

                    @Override
                    public void fail(ErrorCode errorCode) {
                        errorCodes.getCauses().add(errorCode);

                        if (newAdded) {
                            // the mon fails to connect, remove it
                            dbf.remove(base.getSelf());
                        }

                        connect(trigger);
                    }
                });
            }
        }

        FlowChain chain = FlowChainBuilder.newShareFlowChain();
        chain.setName(String.format("connect-ceph-primary-storage-%s", self.getUuid()));
        chain.then(new ShareFlow() {
            @Override
            public void setup() {
                flow(new NoRollbackFlow() {
                    String __name__ = "connect-monitor";

                    @Override
                    public void run(FlowTrigger trigger, Map data) {
                        new Connector().connect(trigger);
                    }
                });

                flow(new NoRollbackFlow() {
                    String __name__ = "check-mon-integrity";

                    @Override
                    public void run(final FlowTrigger trigger, Map data) {
                        final Map<String, String> fsids = new HashMap<String, String>();

                        final List<CephPrimaryStorageMonBase> mons = CollectionUtils.transformToList(getSelf().getMons(), new Function<CephPrimaryStorageMonBase, CephPrimaryStorageMonVO>() {
                            @Override
                            public CephPrimaryStorageMonBase call(CephPrimaryStorageMonVO arg) {
                                return arg.getStatus() == MonStatus.Connected ? new CephPrimaryStorageMonBase(arg) : null;
                            }
                        });

                        DebugUtils.Assert(!mons.isEmpty(), "how can be no connected MON !!!???");

                        List<ErrorCode> errors = new ArrayList<>();
                        new While<>(mons).each((mon, compl) -> {
                            GetFactsCmd cmd = new GetFactsCmd();
                            cmd.uuid = self.getUuid();
                            cmd.monUuid = mon.getSelf().getUuid();
                            mon.httpCall(GET_FACTS, cmd, GetFactsRsp.class, new ReturnValueCompletion<GetFactsRsp>(compl) {
                                @Override
                                public void success(GetFactsRsp rsp) {
                                    CephPrimaryStorageMonVO monVO = dbf.reload(mon.getSelf());
                                    if (monVO != null) {
                                        fsids.put(monVO.getUuid(), rsp.fsid);
                                        monVO.setMonAddr(rsp.monAddr == null ? monVO.getHostname() : rsp.monAddr);
                                        dbf.update(monVO);

                                        if (rsp.ipAddresses != null) {
                                            updateMonExtraIps(monVO, rsp.ipAddresses);
                                        }
                                    }
                                    compl.done();
                                }

                                @Override
                                public void fail(ErrorCode errorCode) {
                                    // one mon cannot get the facts, directly error out
                                    errors.add(errorCode);
                                    compl.allDone();
                                }
                            });
                        }).run(new WhileDoneCompletion(trigger) {
                            @Override
                            public void done(ErrorCodeList errorCodeList) {
                                if (!errors.isEmpty()) {
                                    trigger.fail(errors.get(0));
                                    return;
                                }

                                Set<String> set = new HashSet<>(fsids.values());

                                if (set.size() != 1) {
                                    StringBuilder sb = new StringBuilder(i18n("the fsid returned by mons are mismatching, it seems the mons belong to different ceph clusters:\n"));
                                    for (CephPrimaryStorageMonBase mon : mons) {
                                        String fsid = fsids.get(mon.getSelf().getUuid());
                                        sb.append(String.format("%s (mon ip) --> %s (fsid)\n", mon.getSelf().getHostname(), fsid));
                                    }

                                    throw new OperationFailureException(operr(ORG_ZSTACK_STORAGE_CEPH_PRIMARY_10011, sb.toString()));
                                }

                                // check if there is another ceph setup having the same fsid
                                String fsId = set.iterator().next();

                                SimpleQuery<CephPrimaryStorageVO> q = dbf.createQuery(CephPrimaryStorageVO.class);
                                q.add(CephPrimaryStorageVO_.fsid, Op.EQ, fsId);
                                q.add(CephPrimaryStorageVO_.uuid, Op.NOT_EQ, self.getUuid());
                                CephPrimaryStorageVO otherCeph = q.find();
                                if (otherCeph != null) {
                                    throw new OperationFailureException(
                                            operr(ORG_ZSTACK_STORAGE_CEPH_PRIMARY_10012, "there is another CEPH primary storage[name:%s, uuid:%s] with the same" +
                                                            " FSID[%s], you cannot add the same CEPH setup as two different primary storage",
                                                    otherCeph.getName(), otherCeph.getUuid(), fsId)
                                    );
                                }

                                trigger.next();
                            }
                        });
                    }
                });

                flow(new NoRollbackFlow() {
                    String __name__ = "check_pool";

                    @Override
                    public void run(FlowTrigger trigger, Map data) {
                        List<Pool> pools = new ArrayList<Pool>();
                        String primaryStorageUuid = self.getUuid();

                        Pool p = new Pool();
                        p.name = getDefaultImageCachePoolName();
                        p.predefined = CephSystemTags.PREDEFINED_PRIMARY_STORAGE_IMAGE_CACHE_POOL.hasTag(primaryStorageUuid);
                        pools.add(p);

                        p = new Pool();
                        p.name = getDefaultRootVolumePoolName();
                        p.predefined = CephSystemTags.PREDEFINED_PRIMARY_STORAGE_ROOT_VOLUME_POOL.hasTag(primaryStorageUuid);
                        pools.add(p);

                        p = new Pool();
                        p.name = getDefaultDataVolumePoolName();
                        p.predefined = CephSystemTags.PREDEFINED_PRIMARY_STORAGE_DATA_VOLUME_POOL.hasTag(primaryStorageUuid);
                        pools.add(p);

                        if(!newAdded){
                            CheckCmd check = new CheckCmd();
                            check.setPools(pools);
                            httpCall(CHECK_POOL_PATH, check, CheckRsp.class, new ReturnValueCompletion<CheckRsp>(trigger) {
                                @Override
                                public void fail(ErrorCode err) {
                                    trigger.fail(err);
                                }

                                @Override
                                public void success(CheckRsp ret) {
                                    trigger.next();
                                }
                            });
                        }else {
                            trigger.next();
                        }
                    }
                });
                flow(new NoRollbackFlow() {
                    String __name__ = "init";

                    @Override
                    public void run(final FlowTrigger trigger, Map data) {
                        List<Pool> pools = new ArrayList<Pool>();
                        String primaryStorageUuid = self.getUuid();

                        Pool p = new Pool();
                        p.name = getDefaultImageCachePoolName();
                        p.predefined = CephSystemTags.PREDEFINED_PRIMARY_STORAGE_IMAGE_CACHE_POOL.hasTag(primaryStorageUuid);
                        pools.add(p);

                        p = new Pool();
                        p.name = getDefaultRootVolumePoolName();
                        p.predefined = CephSystemTags.PREDEFINED_PRIMARY_STORAGE_ROOT_VOLUME_POOL.hasTag(primaryStorageUuid);
                        pools.add(p);

                        p = new Pool();
                        p.name = getDefaultDataVolumePoolName();
                        p.predefined = CephSystemTags.PREDEFINED_PRIMARY_STORAGE_DATA_VOLUME_POOL.hasTag(primaryStorageUuid);
                        pools.add(p);

                        InitCmd cmd = new InitCmd();
                        if (CephSystemTags.NO_CEPHX.hasTag(primaryStorageUuid)) {
                            cmd.nocephx = true;
                        }
                        cmd.pools = pools;
                        httpCall(INIT_PATH, cmd, InitRsp.class, new ReturnValueCompletion<InitRsp>(trigger) {
                            @Override
                            public void fail(ErrorCode err) {
                                trigger.fail(err);
                            }

                            @Override
                            public void success(InitRsp ret) {
                                if (getSelf().getFsid() == null) {
                                    getSelf().setFsid(ret.fsid);
                                }

                                getSelf().setUserKey(ret.userKey);
                                self = dbf.updateAndRefresh(self);

                                if (!Strings.isEmpty(ret.manufacturer)) {
                                    SystemTagCreator creator = CephSystemTags.CEPH_MANUFACTURER.newSystemTagCreator(self.getUuid());
                                    creator.setTagByTokens(map(e(CephSystemTags.CEPH_MANUFACTURER_TOKEN, ret.manufacturer)));
                                    creator.inherent = true;
                                    creator.ignoreIfExisting = true;
                                    creator.recreate = true;
                                    creator.create();
                                }

                                CephCapacityUpdater updater = new CephCapacityUpdater();
                                CephCapacity cephCapacity = new CephCapacity(ret.fsid, ret);
                                updater.update(cephCapacity, true);
                                osdHelper.recalculateAvailableCapacity();
                                createPrimaryStorageLicenseVendor(ret.getType());
                                trigger.next();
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
                        if (newAdded) {
                            PrimaryStorageVO vo = dbf.reload(self);
                            if (vo != null) {
                                self = vo;
                            }
                            if (!getSelf().getMons().isEmpty()) {
                                dbf.removeCollection(getSelf().getMons(), CephPrimaryStorageMonVO.class);
                            }

                            if (!getSelf().getPools().isEmpty()) {
                                dbf.removeCollection(getSelf().getPools(), CephPrimaryStoragePoolVO.class);
                            }
                        }

                        completion.fail(errCode);
                    }
                });
            }
        }).start();
    }

    private void updateMonExtraIps(CephPrimaryStorageMonVO mon, List<String> ips) {
        ips.remove(mon.getHostname());
        if (CoreGlobalProperty.MN_VIP != null) {
            ips.remove(CoreGlobalProperty.MN_VIP);
        }
        if (ips.isEmpty()) {
            CephMonSystemTags.EXTRA_IPS.delete(mon.getUuid());
            return;
        }
        recreateNonInherentTag(
                CephMonSystemTags.EXTRA_IPS, CephMonSystemTags.EXTRA_IPS_TOKEN,
                StringUtils.join(ips, ","), mon.getUuid());
    }

    @Override
    protected void connectHook(ConnectParam param, final Completion completion) {
        connect(param.isNewAdded(), completion);
    }

    @Override
    protected void pingHook(final Completion completion) {
        final List<CephPrimaryStorageMonBase> mons = getSelf().getMons().stream()
                .filter(mon -> !mon.getStatus().equals(MonStatus.Connecting)).map(CephPrimaryStorageMonBase::new).collect(Collectors.toList());
        final List<ErrorCode> errors = new ArrayList<ErrorCode>();

        class Ping {
            final private AtomicBoolean replied = new AtomicBoolean(false);

            @AsyncThread
            private void reconnectMon(final CephPrimaryStorageMonBase mon, boolean delay) {
                if (!CephGlobalConfig.PRIMARY_STORAGE_MON_AUTO_RECONNECT.value(Boolean.class)) {
                    logger.debug(String.format("do not reconnect the ceph primary storage mon[uuid:%s] as the global config[%s] is set to false",
                            self.getUuid(), CephGlobalConfig.PRIMARY_STORAGE_MON_AUTO_RECONNECT.getCanonicalName()));
                    return;
                }

                // there has been a reconnection in process
                if (!reconnectMonLock.lock()) {
                    logger.debug(String.format("ignore this call, reconnect ceph primary storage mon[uuid:%s] is in process", self.getUuid()));
                    return;
                }

                final NoErrorCompletion releaseLock = new NoErrorCompletion() {
                    @Override
                    public void done() {
                        reconnectMonLock.unlock();
                    }
                };

                try {
                    if (delay) {
                        try {
                            TimeUnit.SECONDS.sleep(CephGlobalConfig.PRIMARY_STORAGE_MON_RECONNECT_DELAY.value(Long.class));
                        } catch (InterruptedException ignored) {
                            Thread.currentThread().interrupt();
                        }
                    }

                    mon.connect(new Completion(releaseLock) {
                        @Override
                        public void success() {
                            String monUuid = mon.getSelf() == null ? "unknown" : mon.getSelf().getUuid();
                            logger.debug(String.format("successfully reconnected the mon[uuid:%s] of the ceph primary" +
                                    " storage[uuid:%s, name:%s]", monUuid, self.getUuid(), self.getName()));
                            releaseLock.done();
                        }

                        @Override
                        public void fail(ErrorCode errorCode) {
                            String monUuid = mon.getSelf() == null ? "unknown" : mon.getSelf().getUuid();
                            logger.warn(String.format("failed to reconnect the mon[uuid:%s] server of the ceph primary" +
                                    " storage[uuid:%s, name:%s], %s", monUuid, self.getUuid(), self.getName(), errorCode));
                            releaseLock.done();
                        }
                    });
                } catch (Throwable t) {
                    releaseLock.done();
                    logger.warn(t.getMessage(), t);
                    Thread.currentThread().interrupt();
                }
            }

            private void ping() {
                final List<String> monUuids = mons.stream()
                        .map(m -> m.getSelf().getMonAddr())
                        .collect(Collectors.toList());
                logger.info(String.format("ceph-ps-ping-mon: %s", String.join(",", monUuids)));

                // this is only called when all mons are disconnected
                final AsyncLatch latch = new AsyncLatch(mons.size(), new NoErrorCompletion() {
                    @Override
                    public void done() {
                        if (!replied.compareAndSet(false, true)) {
                            return;
                        }

                        ErrorCode err = errf.stringToOperationError(String.format("failed to ping the ceph primary storage[uuid:%s, name:%s]",
                                self.getUuid(), self.getName()), errors);
                        completion.fail(err);
                    }
                });

                for (final CephPrimaryStorageMonBase mon : mons) {
                    mon.ping(new ReturnValueCompletion<PingResult>(latch) {
                        private void thisMonIsDown(ErrorCode err) {
                            //TODO
                            logger.warn(String.format("cannot ping mon[uuid:%s] of the ceph primary storage[uuid:%s, name:%s], %s",
                                    mon.getSelf().getUuid(), self.getUuid(), self.getName(), err));
                            errors.add(err);
                            mon.changeStatus(MonStatus.Disconnected);
                            reconnectMon(mon, true);
                            latch.ack();
                        }

                        @Override
                        public void success(PingResult res) {
                            if (res.success) {
                                // as long as there is one mon working, the primary storage works
                                pingSuccess();

                                if (mon.getSelf().getStatus() == MonStatus.Disconnected) {
                                    reconnectMon(mon, false);
                                }

                            } else if (PingOperationFailure.UnableToCreateFile.toString().equals(res.failure)) {
                                // as long as there is one mon saying the ceph not working, the primary storage goes down
                                ErrorCode err = operr(ORG_ZSTACK_STORAGE_CEPH_PRIMARY_10013, "the ceph primary storage[uuid:%s, name:%s] is down, as one mon[uuid:%s] reports" +
                                        " an operation failure[%s]", self.getUuid(), self.getName(), mon.getSelf().getUuid(), res.error);
                                errors.add(err);
                                primaryStorageDown();
                            } else if (!res.success || PingOperationFailure.MonAddrChanged.toString().equals(res.failure)) {
                                // this mon is down(success == false, operationFailure == false), but the primary storage may still work as other mons may work
                                ErrorCode errorCode = operr(ORG_ZSTACK_STORAGE_CEPH_PRIMARY_10014, "operation error, because:%s", res.error);
                                thisMonIsDown(errorCode);
                            } else {
                                throw new CloudRuntimeException("should not be here");
                            }
                        }

                        @Override
                        public void fail(ErrorCode errorCode) {
                            thisMonIsDown(errorCode);
                        }
                    });
                }
            }

            // this is called once a mon return an operation failure
            private void primaryStorageDown() {
                if (!replied.compareAndSet(false, true)) {
                    return;
                }

                // set all mons to be disconnected
                for (CephPrimaryStorageMonBase base : mons) {
                    base.changeStatus(MonStatus.Disconnected);
                }

                ErrorCode err = errf.stringToOperationError(String.format("failed to ping the ceph primary storage[uuid:%s, name:%s]",
                        self.getUuid(), self.getName()), errors);
                completion.fail(err);
            }


            private void pingSuccess() {
                if (!replied.compareAndSet(false, true)) {
                    return;
                }

                completion.success();
            }
        }

        new Ping().ping();
    }

    @Override
    protected void syncPhysicalCapacity(ReturnValueCompletion<PhysicalCapacityUsage> completion) {
        PrimaryStorageCapacityVO cap = dbf.findByUuid(self.getUuid(), PrimaryStorageCapacityVO.class);
        PhysicalCapacityUsage usage = new PhysicalCapacityUsage();
        usage.availablePhysicalSize = cap.getAvailablePhysicalCapacity();
        usage.totalPhysicalSize = cap.getTotalPhysicalCapacity();
        completion.success(usage);
    }

    @Override
    protected void handle(ShrinkVolumeSnapshotOnPrimaryStorageMsg msg) {
        bus.dealWithUnknownMessage(msg);
    }

    @Override
    protected void handle(GetVolumeSnapshotEncryptedOnPrimaryStorageMsg msg) {
        GetVolumeSnapshotEncryptedOnPrimaryStorageReply reply = new GetVolumeSnapshotEncryptedOnPrimaryStorageReply();
        reply.setEncrypt(msg.getPrimaryStorageInstallPath());
        reply.setSnapshotUuid(msg.getSnapshotUuid());
        bus.reply(msg, reply);
    }

    @Override
    protected void handle(APIReconnectPrimaryStorageMsg msg) {
        final APIReconnectPrimaryStorageEvent evt = new APIReconnectPrimaryStorageEvent(msg.getId());

        ReconnectPrimaryStorageMsg rmsg = new ReconnectPrimaryStorageMsg();
        rmsg.setPrimaryStorageUuid(msg.getPrimaryStorageUuid());
        bus.makeTargetServiceIdByResourceUuid(rmsg, PrimaryStorageConstant.SERVICE_ID, rmsg.getPrimaryStorageUuid());
        bus.send(rmsg, new CloudBusCallBack(msg) {
            @Override
            public void run(MessageReply reply) {
                if (!reply.isSuccess()) {
                    evt.setError(reply.getError());
                } else {
                    self = dbf.reload(self);
                    evt.setInventory(getSelfInventory());
                }

                bus.publish(evt);
            }
        });
    }

    @Override
    protected void handleApiMessage(APIMessage msg) {
        if (msg instanceof APIAddMonToCephPrimaryStorageMsg) {
            handle((APIAddMonToCephPrimaryStorageMsg) msg);
        } else if (msg instanceof APIRemoveMonFromCephPrimaryStorageMsg) {
            handle((APIRemoveMonFromCephPrimaryStorageMsg) msg);
        } else if (msg instanceof APIUpdateCephPrimaryStorageMonMsg) {
            handle((APIUpdateCephPrimaryStorageMonMsg) msg);
        } else if (msg instanceof APIAddCephPrimaryStoragePoolMsg) {
            handle((APIAddCephPrimaryStoragePoolMsg) msg);
        } else if (msg instanceof APIDeleteCephPrimaryStoragePoolMsg) {
            handle((APIDeleteCephPrimaryStoragePoolMsg) msg);
        } else if (msg instanceof APIUpdateCephPrimaryStoragePoolMsg) {
            handle((APIUpdateCephPrimaryStoragePoolMsg) msg);
        } else if (msg instanceof APICleanUpTrashOnPrimaryStorageMsg) {
            handle((APICleanUpTrashOnPrimaryStorageMsg) msg);
        } else if (msg instanceof APICleanUpStorageTrashOnPrimaryStorageMsg) {
            handle((APICleanUpStorageTrashOnPrimaryStorageMsg) msg);
        } else {
            super.handleApiMessage(msg);
        }
    }

    private void handle(APIUpdateCephPrimaryStoragePoolMsg msg) {
        APIUpdateCephPrimaryStoragePoolEvent evt = new APIUpdateCephPrimaryStoragePoolEvent(msg.getId());

        CephPrimaryStoragePoolVO vo = dbf.findByUuid(msg.getUuid(), CephPrimaryStoragePoolVO.class);
        if (msg.getAliasName() != null) {
            vo.setAliasName(msg.getAliasName());
        }

        if (msg.getDescription() != null) {
            vo.setDescription(msg.getDescription());
        }

        dbf.update(vo);
        evt.setInventory(CephPrimaryStoragePoolInventory.valueOf(vo));
        bus.publish(evt);
    }

    private void handle(APIDeleteCephPrimaryStoragePoolMsg msg) {
        APIDeleteCephPrimaryStoragePoolEvent evt = new APIDeleteCephPrimaryStoragePoolEvent(msg.getId());

        CephPrimaryStoragePoolVO vo = dbf.findByUuid(msg.getUuid(), CephPrimaryStoragePoolVO.class);
        dbf.remove(vo);
        osdHelper.recalculateAvailableCapacity();

        for(CephPrimaryStorageMonAfterModifiedExtensionPoint ext : pluginRgty.getExtensionList(CephPrimaryStorageMonAfterModifiedExtensionPoint.class)) {
            ext.afterModified(getSelf());
        }

        bus.publish(evt);
    }

    private void handle(APIAddCephPrimaryStoragePoolMsg msg) {
        inQueue().name(String.format("add-ceph-primarystorage-pool-%s", self.getUuid()))
                .asyncBackup(msg)
                .run(chain -> addCephPrimaryStoragePool(msg, new NoErrorCompletion(chain) {
                    @Override
                    public void done() {
                        chain.next();
                    }
                }));
    }

    private void addCephPrimaryStoragePool(APIAddCephPrimaryStoragePoolMsg msg, final NoErrorCompletion completion) {
        CephPrimaryStoragePoolVO vo = new CephPrimaryStoragePoolVO();
        vo.setUuid(msg.getResourceUuid() == null ? Platform.getUuid() : msg.getResourceUuid());
        vo.setDescription(msg.getDescription());
        vo.setPoolName(msg.getPoolName());
        if (msg.getAliasName() != null) {
            vo.setAliasName(msg.getAliasName());
        }
        if (msg.getDescription() != null) {
            vo.setDescription(msg.getDescription());
        }
        vo.setType(msg.getType());
        vo.setPrimaryStorageUuid(self.getUuid());
        vo = dbf.persistAndRefresh(vo);

        AddPoolCmd cmd = new AddPoolCmd();
        cmd.isCreate = msg.isCreate();
        cmd.poolName = msg.getPoolName();

        APIAddCephPrimaryStoragePoolEvent evt = new APIAddCephPrimaryStoragePoolEvent(msg.getId());
        CephPrimaryStoragePoolVO finalVo = vo;
        httpCall(ADD_POOL_PATH, cmd, AddPoolRsp.class, new ReturnValueCompletion<AddPoolRsp>(msg) {
            @Override
            public void success(AddPoolRsp rsp) {
                osdHelper.recalculateAvailableCapacity();

                for(CephPrimaryStorageMonAfterModifiedExtensionPoint ext : pluginRgty.getExtensionList(CephPrimaryStorageMonAfterModifiedExtensionPoint.class)) {
                    ext.afterModified(getSelf());
                }

                evt.setInventory(CephPrimaryStoragePoolInventory.valueOf(finalVo));
                bus.publish(evt);
                completion.done();
            }

            @Override
            public void fail(ErrorCode errorCode) {
                dbf.remove(finalVo);
                evt.setError(errorCode);
                bus.publish(evt);
                completion.done();
            }
        });
    }

    private void handle(APIRemoveMonFromCephPrimaryStorageMsg msg) {
        APIRemoveMonFromCephPrimaryStorageEvent evt = new APIRemoveMonFromCephPrimaryStorageEvent(msg.getId());

        SimpleQuery<CephPrimaryStorageMonVO> q = dbf.createQuery(CephPrimaryStorageMonVO.class);
        q.add(CephPrimaryStorageMonVO_.hostname, Op.IN, msg.getMonHostnames());
        List<CephPrimaryStorageMonVO> vos = q.list();

        dbf.removeCollection(vos, CephPrimaryStorageMonVO.class);
        evt.setInventory(CephPrimaryStorageInventory.valueOf(dbf.reload(getSelf())));
        bus.publish(evt);
    }

    private void handle(APIUpdateCephPrimaryStorageMonMsg msg) {
        final APIUpdateCephPrimaryStorageMonEvent evt = new APIUpdateCephPrimaryStorageMonEvent(msg.getId());
        CephPrimaryStorageMonVO monvo = dbf.findByUuid(msg.getMonUuid(), CephPrimaryStorageMonVO.class);
        boolean monParameterChanged = false;
        if (msg.getHostname() != null) {
            monvo.setHostname(msg.getHostname());
            monParameterChanged = true;
        }
        if (msg.getMonPort() != null && msg.getMonPort() > 0 && msg.getMonPort() <= 65535) {
            monvo.setMonPort(msg.getMonPort());
            monParameterChanged = true;
        }
        if (msg.getSshPort() != null && msg.getSshPort() > 0 && msg.getSshPort() <= 65535) {
            monvo.setSshPort(msg.getSshPort());
        }
        if (msg.getSshUsername() != null) {
            monvo.setSshUsername(msg.getSshUsername());
        }
        if (msg.getSshPassword() != null) {
            monvo.setSshPassword(msg.getSshPassword());
        }
        dbf.update(monvo);
        evt.setInventory(CephPrimaryStorageInventory.valueOf((dbf.reload(getSelf()))));
        bus.publish(evt);
        if (monParameterChanged) {
            for(CephPrimaryStorageMonAfterModifiedExtensionPoint ext : pluginRgty.getExtensionList(CephPrimaryStorageMonAfterModifiedExtensionPoint.class)) {
                ext.afterModified(getSelf());
            }
        }
    }

    private void handle(final APIAddMonToCephPrimaryStorageMsg msg) {
        final APIAddMonToCephPrimaryStorageEvent evt = new APIAddMonToCephPrimaryStorageEvent(msg.getId());

        FlowChain chain = FlowChainBuilder.newShareFlowChain();
        chain.setName(String.format("add-mon-ceph-primary-storage-%s", self.getUuid()));
        chain.then(new ShareFlow() {
            final List<CephPrimaryStorageMonVO> monVOs = new ArrayList<CephPrimaryStorageMonVO>();

            @Override
            public void setup() {
                flow(new Flow() {
                    String __name__ = "create-mon-in-db";

                    @Override
                    public void run(FlowTrigger trigger, Map data) {
                        for (String url : msg.getMonUrls()) {
                            CephPrimaryStorageMonVO monvo = new CephPrimaryStorageMonVO();
                            MonUri uri = new MonUri(url);
                            monvo.setUuid(Platform.getUuid());
                            monvo.setStatus(MonStatus.Connecting);
                            monvo.setHostname(uri.getHostname());
                            monvo.setMonAddr(monvo.getHostname());
                            monvo.setMonPort(uri.getMonPort());
                            monvo.setSshPort(uri.getSshPort());
                            monvo.setSshUsername(uri.getSshUsername());
                            monvo.setSshPassword(uri.getSshPassword());
                            monvo.setPrimaryStorageUuid(self.getUuid());
                            monVOs.add(monvo);
                        }

                        dbf.persistCollection(monVOs);
                        trigger.next();
                    }

                    @Override
                    public void rollback(FlowRollback trigger, Map data) {
                        dbf.removeCollection(monVOs, CephPrimaryStorageMonVO.class);
                        trigger.rollback();
                    }
                });

                flow(new NoRollbackFlow() {
                    String __name__ = "connect-mons";

                    @Override
                    public void run(final FlowTrigger trigger, Map data) {
                        List<CephPrimaryStorageMonBase> bases = CollectionUtils.transformToList(monVOs, CephPrimaryStorageMonBase::new);

                        final List<ErrorCode> errorCodes = new ArrayList<ErrorCode>();
                        final AsyncLatch latch = new AsyncLatch(bases.size(), new NoErrorCompletion(trigger) {
                            @Override
                            public void done() {
                                if (!errorCodes.isEmpty()) {
                                    trigger.fail(operr(ORG_ZSTACK_STORAGE_CEPH_PRIMARY_10015,  new ErrorCodeList().causedBy(errorCodes), "unable to connect mons"));
                                } else {
                                    trigger.next();
                                }
                            }
                        });

                        for (CephPrimaryStorageMonBase base : bases) {
                            base.connect(new Completion(trigger) {
                                @Override
                                public void success() {
                                    latch.ack();
                                }

                                @Override
                                public void fail(ErrorCode errorCode) {
                                    // one fails, all fail
                                    errorCodes.add(errorCode);
                                    latch.ack();
                                }
                            });
                        }
                    }
                });

                flow(new NoRollbackFlow() {
                    String __name__ = "check-mon-integrity";

                    @Override
                    public void run(final FlowTrigger trigger, Map data) {
                        List<CephPrimaryStorageMonBase> bases = CollectionUtils.transformToList(monVOs, CephPrimaryStorageMonBase::new);

                        final List<ErrorCode> errors = new ArrayList<ErrorCode>();

                        final AsyncLatch latch = new AsyncLatch(bases.size(), new NoErrorCompletion(trigger) {
                            @Override
                            public void done() {
                                // one fail, all fail
                                if (!errors.isEmpty()) {
                                    trigger.fail(operr(ORG_ZSTACK_STORAGE_CEPH_PRIMARY_10016, new ErrorCodeList().causedBy(errors), "unable to add mon to ceph primary storage"));
                                } else {
                                    trigger.next();
                                }
                            }
                        });

                        for (final CephPrimaryStorageMonBase base : bases) {
                            GetFactsCmd cmd = new GetFactsCmd();
                            cmd.uuid = self.getUuid();
                            cmd.monUuid = base.getSelf().getUuid();
                            base.httpCall(GET_FACTS, cmd, GetFactsRsp.class, new ReturnValueCompletion<GetFactsRsp>(latch) {
                                @Override
                                public void success(GetFactsRsp rsp) {
                                    String fsid = rsp.fsid;
                                    if (!getSelf().getFsid().equals(fsid)) {
                                        errors.add(operr(ORG_ZSTACK_STORAGE_CEPH_PRIMARY_10017, "the mon[ip:%s] returns a fsid[%s] different from the current fsid[%s] of the cep cluster," +
                                                "are you adding a mon not belonging to current cluster mistakenly?", base.getSelf().getHostname(), fsid, getSelf().getFsid())
                                        );
                                    }
                                    CephPrimaryStorageMonVO monVO = dbf.reload(base.getSelf());
                                    if (monVO != null) {
                                        monVO.setMonAddr(rsp.monAddr == null ? monVO.getHostname() : rsp.monAddr);
                                        dbf.update(monVO);

                                        if (rsp.ipAddresses != null) {
                                            updateMonExtraIps(monVO, rsp.ipAddresses);
                                        }
                                    }

                                    latch.ack();
                                }

                                @Override
                                public void fail(ErrorCode errorCode) {
                                    errors.add(errorCode);
                                    latch.ack();
                                }
                            });
                        }
                    }
                });

                done(new FlowDoneHandler(msg) {
                    @Override
                    public void handle(Map data) {
                        evt.setInventory(CephPrimaryStorageInventory.valueOf(dbf.reload(getSelf())));
                        bus.publish(evt);

                        for(CephPrimaryStorageMonAfterModifiedExtensionPoint ext : pluginRgty.getExtensionList(CephPrimaryStorageMonAfterModifiedExtensionPoint.class)) {
                            ext.afterModified(getSelf());
                        }
                    }
                });

                error(new FlowErrorHandler(msg) {
                    @Override
                    public void handle(ErrorCode errCode, Map data) {
                        evt.setError(errCode);
                        bus.publish(evt);
                    }
                });
            }
        }).start();
    }

    private void recreateNonInherentTag(SystemTag tag, String token, String value, String resourceUuid) {
        recreateTag(tag, token, value, resourceUuid, false);
    }

    private void recreateTag(SystemTag tag, String token, String value, String resourceUuid, boolean inherent) {
        SystemTagCreator creator = tag.newSystemTagCreator(resourceUuid);
        Optional.ofNullable(token).ifPresent(it -> creator.setTagByTokens(Collections.singletonMap(token, value)));
        creator.inherent = inherent;
        creator.recreate = true;
        creator.create();
    }

    protected void handle(final ResizeVolumeOnPrimaryStorageMsg msg) {
        final ResizeVolumeOnPrimaryStorageReply reply = new ResizeVolumeOnPrimaryStorageReply();
        final VolumeInventory volume = msg.getVolume();
        ResizeVolumeCmd cmd = new ResizeVolumeCmd();
        cmd.setInstallPath(volume.getInstallPath());
        cmd.setSize(msg.getSize());
        cmd.setForce(msg.isForce());

        httpCall(RESIZE_VOLUME_PATH, cmd, ResizeVolumeRsp.class, new ReturnValueCompletion<ResizeVolumeRsp>(null) {
            @Override
            public void success(ResizeVolumeRsp returnValue) {
                logger.debug(String.format("successfully resize the volume[uuid:%s] to %d", volume.getUuid(), returnValue.getSize()));
                volume.setSize(returnValue.getSize());
                reply.setVolume(volume);
                bus.reply(msg, reply);
            }

            @Override
            public void fail(ErrorCode errorCode) {
                logger.error(String.format("fail to resize volume[uuid:%s] to %d", volume.getUuid(), msg.getSize()));
                reply.setError(errorCode);
                bus.reply(msg, reply);
            }
        });
    }

    @Override
    protected void handleLocalMessage(Message msg) {
        if (msg instanceof ConvertVolumeSnapshotTreeEncryptionOnPrimaryStorageMsg) {
            handle((ConvertVolumeSnapshotTreeEncryptionOnPrimaryStorageMsg) msg);
        } else if (msg instanceof ConvertVolumeEncryptionOnPrimaryStorageMsg) {
            handle((ConvertVolumeEncryptionOnPrimaryStorageMsg) msg);
        } else if (msg instanceof ResizeVolumeOnPrimaryStorageMsg) {
            handle((ResizeVolumeOnPrimaryStorageMsg) msg);
        } else if (msg instanceof TakeSnapshotMsg) {
            handle((TakeSnapshotMsg) msg);
        } else if (msg instanceof CheckSnapshotMsg) {
            handle((CheckSnapshotMsg) msg);
        } else if (msg instanceof CreateVolumeFromVolumeSnapshotOnPrimaryStorageMsg) {
            handle((CreateVolumeFromVolumeSnapshotOnPrimaryStorageMsg) msg);
        } else if (msg instanceof BackupVolumeSnapshotFromPrimaryStorageToBackupStorageMsg) {
            handle((BackupVolumeSnapshotFromPrimaryStorageToBackupStorageMsg) msg);
        } else if (msg instanceof CreateKvmSecretMsg) {
            handle((CreateKvmSecretMsg) msg);
        } else if (msg instanceof CheckHostStorageConnectionMsg) {
            handle((CheckHostStorageConnectionMsg) msg);
        } else if (msg instanceof UploadBitsToBackupStorageMsg) {
            handle((UploadBitsToBackupStorageMsg) msg);
        } else if (msg instanceof SetupSelfFencerOnKvmHostMsg) {
            handle((SetupSelfFencerOnKvmHostMsg) msg);
        } else if (msg instanceof CancelSelfFencerOnKvmHostMsg) {
            handle((CancelSelfFencerOnKvmHostMsg) msg);
        } else if (msg instanceof DeleteImageCacheOnPrimaryStorageMsg) {
            handle((DeleteImageCacheOnPrimaryStorageMsg) msg);
        } else if (msg instanceof PurgeSnapshotOnPrimaryStorageMsg) {
            handle((PurgeSnapshotOnPrimaryStorageMsg) msg);
        } else if (msg instanceof CreateEmptyVolumeMsg) {
            handle((CreateEmptyVolumeMsg) msg);
        } else if (msg instanceof CephToCephMigrateVolumeSegmentMsg) {
            handle((CephToCephMigrateVolumeSegmentMsg) msg);
        } else if (msg instanceof GetVolumeSnapshotInfoMsg) {
            handle((GetVolumeSnapshotInfoMsg) msg);
        } else if (msg instanceof DownloadBitsFromKVMHostToPrimaryStorageMsg) {
            handle((DownloadBitsFromKVMHostToPrimaryStorageMsg) msg);
        } else if (msg instanceof DownloadBitsFromNbdToPrimaryStorageMsg) {
            handle((DownloadBitsFromNbdToPrimaryStorageMsg) msg);
        } else if (msg instanceof DownloadBitsFromRemoteTargetOnPrimaryStorageMsg) {
            handle((DownloadBitsFromRemoteTargetOnPrimaryStorageMsg) msg);
        } else if (msg instanceof CancelDownloadBitsFromKVMHostToPrimaryStorageMsg) {
            handle((CancelDownloadBitsFromKVMHostToPrimaryStorageMsg) msg);
        } else if ((msg instanceof CleanUpTrashOnPrimaryStroageMsg)) {
            handle((CleanUpTrashOnPrimaryStroageMsg) msg);
        } else if ((msg instanceof GetPrimaryStorageLicenseInfoMsg)) {
            handle((GetPrimaryStorageLicenseInfoMsg) msg);
        } else if ((msg instanceof GetDownloadBitsFromKVMHostProgressMsg)) {
            handle((GetDownloadBitsFromKVMHostProgressMsg) msg);
        } else if (msg instanceof GetVolumeWatchersMsg) {
            handle((GetVolumeWatchersMsg) msg);
        } else if (msg instanceof GetVolumeBackingChainFromPrimaryStorageMsg) {
            handle((GetVolumeBackingChainFromPrimaryStorageMsg) msg);
        } else if (msg instanceof DeleteVolumeChainOnPrimaryStorageMsg) {
            handle((DeleteVolumeChainOnPrimaryStorageMsg) msg);
        } else if (msg instanceof GetPrimaryStorageUsageReportMsg) {
            handle((GetPrimaryStorageUsageReportMsg) msg);
        } else if (msg instanceof CleanUpStorageTrashOnPrimaryStorageMsg) {
            handle((CleanUpStorageTrashOnPrimaryStorageMsg)msg);
        } else {
            super.handleLocalMessage(msg);
        }

    }

    public static class CheckIsBitsExistingRsp extends AgentResponse {
        private boolean existing;

        public void setExisting(boolean existing) {
            this.existing = existing;
        }

        public boolean isExisting() {
            return existing;
        }
    }

    private void handle(DownloadBitsFromKVMHostToPrimaryStorageMsg msg) {
        inQueue().name(String.format("download-bits-from-kvm-host-to-primarystorage-%s", self.getUuid()))
                .asyncBackup(msg)
                .run(chain -> downloadBitsFromKVMHostToPrimaryStorage(msg, new NoErrorCompletion(chain) {
                    @Override
                    public void done() {
                        chain.next();
                    }
                }));
    }

    private void downloadBitsFromKVMHostToPrimaryStorage(DownloadBitsFromKVMHostToPrimaryStorageMsg msg, final NoErrorCompletion completion) {
        DownloadBitsFromKVMHostToPrimaryStorageReply reply = new DownloadBitsFromKVMHostToPrimaryStorageReply();

        GetKVMHostDownloadCredentialMsg gmsg = new GetKVMHostDownloadCredentialMsg();
        gmsg.setHostUuid(msg.getSrcHostUuid());

        if (PrimaryStorageSystemTags.PRIMARY_STORAGE_GATEWAY.hasTag(self.getUuid())) {
            gmsg.setDataNetworkCidr(PrimaryStorageSystemTags.PRIMARY_STORAGE_GATEWAY.getTokenByResourceUuid(self.getUuid(), PrimaryStorageSystemTags.PRIMARY_STORAGE_GATEWAY_TOKEN));
        }

        bus.makeTargetServiceIdByResourceUuid(gmsg, HostConstant.SERVICE_ID, msg.getSrcHostUuid());
        bus.send(gmsg, new CloudBusCallBack(reply) {
            @Override
            public void run(MessageReply rly) {
                if (!rly.isSuccess()) {
                    reply.setError(rly.getError());
                    bus.reply(msg, reply);
                    return;
                }

                GetKVMHostDownloadCredentialReply grly = rly.castReply();
                DownloadBitsFromKVMHostCmd cmd = new DownloadBitsFromKVMHostCmd();
                cmd.setHostname(grly.getHostname());
                cmd.setUsername(grly.getUsername());
                cmd.setSshKey(grly.getSshKey());
                cmd.setSshPort(grly.getSshPort());
                cmd.setBackupStorageInstallPath(msg.getHostInstallPath());
                cmd.setPrimaryStorageInstallPath(msg.getPrimaryStorageInstallPath());
                cmd.setBandWidth(msg.getBandWidth());
                cmd.setIdentificationCode(msg.getLongJobUuid() + msg.getPrimaryStorageInstallPath());
                String randomFactor = msg.getLongJobUuid();

                new HttpCaller<>(DOWNLOAD_BITS_FROM_KVM_HOST_PATH, cmd, DownloadBitsFromKVMHostRsp.class, new ReturnValueCompletion<DownloadBitsFromKVMHostRsp>(reply) {
                    @Override
                    public void success(DownloadBitsFromKVMHostRsp returnValue) {
                        if (returnValue.isSuccess()) {
                            logger.info(String.format("successfully downloaded bits %s from kvm host %s to primary storage %s", cmd.getBackupStorageInstallPath(), msg.getSrcHostUuid(), msg.getPrimaryStorageUuid()));
                            reply.setFormat(returnValue.format);
                        } else {
                            logger.error(String.format("failed to download bits %s from kvm host %s to primary storage %s", cmd.getBackupStorageInstallPath(), msg.getSrcHostUuid(), msg.getPrimaryStorageUuid()));
                            reply.setError(Platform.operr(ORG_ZSTACK_STORAGE_CEPH_PRIMARY_10018, "operation error, because:%s", returnValue.getError()));
                        }
                        bus.reply(msg, reply);
                        completion.done();
                    }

                    @Override
                    public void fail(ErrorCode errorCode) {
                        logger.error(String.format("failed to download bits %s from kvm host %s to primary storage %s", cmd.getBackupStorageInstallPath(), msg.getSrcHostUuid(), msg.getPrimaryStorageUuid()));
                        reply.setError(errorCode);
                        bus.reply(msg, reply);
                        completion.done();
                    }
                }).specifyOrder(randomFactor).call();
            }
        });
    }

    private void handle(CancelDownloadBitsFromKVMHostToPrimaryStorageMsg msg) {
        inQueue().name(String.format("cancel-download-bits-from-kvm-host-to-primary-storage-%s", self.getUuid()))
                .asyncBackup(msg)
                .run(chain -> cancelDownloadBitsFromKVMHostToPrimaryStorage(msg, new NoErrorCompletion(chain) {
                    @Override
                    public void done() {
                        chain.next();
                    }
                }));
    }

    private void cancelDownloadBitsFromKVMHostToPrimaryStorage(CancelDownloadBitsFromKVMHostToPrimaryStorageMsg msg, final NoErrorCompletion completion) {
        CancelDownloadBitsFromKVMHostToPrimaryStorageReply reply = new CancelDownloadBitsFromKVMHostToPrimaryStorageReply();
        CancelDownloadBitsFromKVMHostCmd cmd = new CancelDownloadBitsFromKVMHostCmd();
        cmd.setPrimaryStorageInstallPath(msg.getPrimaryStorageInstallPath());
        String randomFactor = msg.getLongJobUuid();
        new HttpCaller<>(CANCEL_DOWNLOAD_BITS_FROM_KVM_HOST_PATH, cmd, AgentResponse.class, new ReturnValueCompletion<AgentResponse>(reply) {
            @Override
            public void success(AgentResponse returnValue) {
                if (returnValue.isSuccess()) {
                    logger.info(String.format("successfully cancel downloaded bits to primary storage %s", msg.getPrimaryStorageUuid()));
                } else {
                    logger.error(String.format("failed to cancel download bits to primary storage %s",msg.getPrimaryStorageUuid()));
                    reply.setError(Platform.operr(ORG_ZSTACK_STORAGE_CEPH_PRIMARY_10019, "operation error, because:%s", returnValue.getError()));
                }
                bus.reply(msg, reply);
                completion.done();
            }

            @Override
            public void fail(ErrorCode errorCode) {
                logger.error(String.format("failed to cancel download bits to primary storage %s", msg.getPrimaryStorageUuid()));
                reply.setError(errorCode);
                bus.reply(msg, reply);
                completion.done();
            }
        }).specifyOrder(randomFactor).tryNext().call();
    }

    private void handle(GetDownloadBitsFromKVMHostProgressMsg msg) {
        GetDownloadBitsFromKVMHostProgressReply reply = new GetDownloadBitsFromKVMHostProgressReply();
        GetDownloadBitsFromKVMHostProgressCmd cmd = new GetDownloadBitsFromKVMHostProgressCmd();
        cmd.volumePaths = msg.getVolumePaths();
        final String apiId = ThreadContext.get(Constants.THREAD_CONTEXT_API);
        new HttpCaller<>(GET_DOWNLOAD_BITS_FROM_KVM_HOST_PROGRESS_PATH, cmd, GetDownloadBitsFromKVMHostProgressRsp.class, new ReturnValueCompletion<GetDownloadBitsFromKVMHostProgressRsp>(reply) {
            @Override
            public void success(GetDownloadBitsFromKVMHostProgressRsp rsp) {
                if (rsp.isSuccess()) {
                    logger.info(String.format("successfully get download progress from primary storage %s", msg.getPrimaryStorageUuid()));
                    reply.setTotalSize(rsp.totalSize);
                } else {
                    logger.error(String.format("failed to get download progress from primary storage %s",msg.getPrimaryStorageUuid()));
                    reply.setError(Platform.operr(ORG_ZSTACK_STORAGE_CEPH_PRIMARY_10020, "operation error, because:%s", rsp.getError()));
                }
                bus.reply(msg, reply);
            }

            @Override
            public void fail(ErrorCode errorCode) {
                logger.error(String.format("failed to get download progress from primary storage %s", msg.getPrimaryStorageUuid()));
                reply.setError(errorCode);
                bus.reply(msg, reply);
            }
        }).specifyOrder(apiId).tryNext().call();
    }

    private void handle(DownloadBitsFromNbdToPrimaryStorageMsg msg) {
        DownloadBitsFromNbdToPrimaryStorageReply reply = new DownloadBitsFromNbdToPrimaryStorageReply();
        DownloadBitsFromNbdCmd cmd = new DownloadBitsFromNbdCmd();
        cmd.setSendCommandUrl(restf.getSendCommandUrl());
        cmd.setBandwidth(msg.getBandWidth());
        cmd.setPrimaryStorageInstallPath(msg.getPrimaryStorageInstallPath());
        cmd.setNbdExportUrl(msg.getNbdExportUrl());

        httpCall(DOWNLOAD_BITS_FROM_NBD_EXPT_PATH, cmd, DownloadBitsFromNbdRsp.class, new ReturnValueCompletion<DownloadBitsFromNbdRsp>(msg) {
            @Override
            public void success(DownloadBitsFromNbdRsp rsp) {
                if (!rsp.isSuccess()) {
                    reply.setError(operr(ORG_ZSTACK_STORAGE_CEPH_PRIMARY_10021, "%s", rsp.getError()));
                } else {
                    reply.setDiskSize(rsp.diskSize);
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

    private void handle(DownloadBitsFromRemoteTargetOnPrimaryStorageMsg msg) {
        DownloadBitsFromNbdToPrimaryStorageReply reply = new DownloadBitsFromNbdToPrimaryStorageReply();
        DownloadBitsFromRemoteTargetCmd cmd = new DownloadBitsFromRemoteTargetCmd();
        cmd.setSendCommandUrl(restf.getSendCommandUrl());
        cmd.setPrimaryStorageInstallPath(msg.getPrimaryStorageInstallPath());
        cmd.setRemoteTargetUri(msg.getRemoteTargetUri());

        httpCall(DOWNLOAD_BITS_FROM_REMOTE_TARGET_PATH, cmd, DownloadBitsFromRemoteTargetRsp.class, new ReturnValueCompletion<DownloadBitsFromRemoteTargetRsp>(msg) {
            @Override
            public void success(DownloadBitsFromRemoteTargetRsp rsp) {
                if (!rsp.isSuccess()) {
                    reply.setError(operr(ORG_ZSTACK_STORAGE_CEPH_PRIMARY_10022, "%s", rsp.getError()));
                } else {
                    reply.setDiskSize(rsp.diskSize);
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

    private void handle(DeleteImageCacheOnPrimaryStorageMsg msg) {
        inQueue().name(String.format("delete-image-cache-on-primarystorage-%s", self.getUuid()))
                .asyncBackup(msg)
                .run(chain -> deleteImageCacheOnPrimaryStorage(msg, new NoErrorCompletion(chain) {
                    @Override
                    public void done() {
                        chain.next();
                    }
                }));
    }

    private void deleteImageCacheOnPrimaryStorage(DeleteImageCacheOnPrimaryStorageMsg msg, final NoErrorCompletion completion) {
        DeleteImageCacheOnPrimaryStorageReply reply = new DeleteImageCacheOnPrimaryStorageReply();
        String installPath = msg.getInstallPath();
        if (StringUtils.isBlank(installPath) || !installPath.startsWith("ceph://")) {
            logger.debug(String.format("skip deleting non-ceph image cache[installUrl:%s] on ceph primary storage[uuid:%s]", installPath, self.getUuid()));
            bus.reply(msg, reply);
            completion.done();
            return;
        }

        DeleteImageCacheCmd cmd = new DeleteImageCacheCmd();
        cmd.setFsId(getSelf().getFsid());
        cmd.setUuid(self.getUuid());
        cmd.imagePath = getVolumePathFromSnapshot(installPath);
        cmd.snapshotPath = installPath;
        httpCall(DELETE_IMAGE_CACHE, cmd, AgentResponse.class, new ReturnValueCompletion<AgentResponse>(msg) {
            @Override
            public void success(AgentResponse rsp) {
                if (!rsp.isSuccess()) {
                    reply.setError(operr(ORG_ZSTACK_STORAGE_CEPH_PRIMARY_10023, "operation error, because:%s", rsp.getError()));
                }

                bus.reply(msg, reply);
                completion.done();
            }

            @Override
            public void fail(ErrorCode errorCode) {
                reply.setError(errorCode);
                bus.reply(msg, reply);
                completion.done();
            }
        });
    }

    private void handle(CancelSelfFencerOnKvmHostMsg msg) {
        inQueue().name(String.format("cancel-self-fencer-on-kvmHost-%s", self.getUuid()))
                .asyncBackup(msg)
                .run(chain -> cancelSelfFencerOnKvmHost(msg, new NoErrorCompletion(chain) {
                    @Override
                    public void done() {
                        chain.next();
                    }
                }));
    }

    private void cancelSelfFencerOnKvmHost(CancelSelfFencerOnKvmHostMsg msg, final NoErrorCompletion completion) {
        KvmCancelSelfFencerParam param = msg.getParam();
        KvmCancelSelfFencerCmd cmd = new KvmCancelSelfFencerCmd();
        cmd.uuid = self.getUuid();
        cmd.fsId = getSelf().getFsid();
        cmd.hostUuid = param.getHostUuid();

        CancelSelfFencerOnKvmHostReply reply = new CancelSelfFencerOnKvmHostReply();
        new KvmCommandSender(param.getHostUuid()).send(cmd, KVM_HA_CANCEL_SELF_FENCER, wrapper -> {
            AgentResponse rsp = wrapper.getResponse(AgentResponse.class);
            return rsp.isSuccess() ? null : operr(ORG_ZSTACK_STORAGE_CEPH_PRIMARY_10024, "operation error, because:%s", rsp.getError());
        }, new ReturnValueCompletion<KvmResponseWrapper>(msg) {
            @Override
            public void success(KvmResponseWrapper w) {
                bus.reply(msg, reply);
                completion.done();
            }

            @Override
            public void fail(ErrorCode errorCode) {
                reply.setError(errorCode);
                bus.reply(msg, reply);
                completion.done();
            }
        });
    }

    private void handle(SetupSelfFencerOnKvmHostMsg msg) {
        inQueue().name(String.format("setup-self-fencer-on-kvm-host-%s", self.getUuid()))
                .asyncBackup(msg)
                .run(chain -> setupSelfFencerOnKvmHost(msg, new NoErrorCompletion(chain) {
                    @Override
                    public void done() {
                        chain.next();
                    }
                }));
    }

    private void setupSelfFencerOnKvmHost(final SetupSelfFencerOnKvmHostMsg msg, final NoErrorCompletion completion) {
        KvmSetupSelfFencerParam param = msg.getParam();
        KvmSetupSelfFencerCmd cmd = new KvmSetupSelfFencerCmd();
        cmd.uuid = self.getUuid();
        cmd.fsId = getSelf().getFsid();
        cmd.hostUuid = param.getHostUuid();
        cmd.interval = param.getInterval();
        cmd.maxAttempts = param.getMaxAttempts();
        cmd.storageCheckerTimeout = param.getStorageCheckerTimeout();
        cmd.userKey = getSelf().getUserKey();
        cmd.poolNames = Q.New(CephPrimaryStoragePoolVO.class)
                .select(CephPrimaryStoragePoolVO_.poolName)
                .eq(CephPrimaryStoragePoolVO_.type, CephPrimaryStoragePoolType.Root.toString())
                .eq(CephPrimaryStoragePoolVO_.primaryStorageUuid, self.getUuid())
                .listValues();
        cmd.monUrls = CollectionUtils.transformToList(getSelf().getMons(), new Function<String, CephPrimaryStorageMonVO>() {
            @Override
            public String call(CephPrimaryStorageMonVO arg) {
                return IPv6NetworkUtils.formatHostPort(arg.getMonAddr(), arg.getMonPort());
            }
        });
        cmd.strategy = param.getStrategy();
        cmd.fencers = param.getFencers();

        if (CephSystemTags.CEPH_MANUFACTURER.hasTag(self.getUuid())) {
            cmd.manufacturer = CephSystemTags.CEPH_MANUFACTURER.getTokenByResourceUuid(self.getUuid(), CephSystemTags.CEPH_MANUFACTURER_TOKEN);
        }

        final SetupSelfFencerOnKvmHostReply reply = new SetupSelfFencerOnKvmHostReply();
        new KvmCommandSender(param.getHostUuid(), param.isNoStatusCheck()).send(cmd, KVM_HA_SETUP_SELF_FENCER, new KvmCommandFailureChecker() {
            @Override
            public ErrorCode getError(KvmResponseWrapper wrapper) {
                AgentResponse rsp = wrapper.getResponse(AgentResponse.class);
                return rsp.isSuccess() ? null : operr(ORG_ZSTACK_STORAGE_CEPH_PRIMARY_10025, "%s", rsp.getError());
            }
        }, new ReturnValueCompletion<KvmResponseWrapper>(msg) {
            @Override
            public void success(KvmResponseWrapper wrapper) {
                bus.reply(msg, reply);
                completion.done();
            }

            @Override
            public void fail(ErrorCode errorCode) {
                reply.setError(errorCode);
                bus.reply(msg, reply);
                completion.done();
            }
        });
    }

    private void handle(UploadBitsToBackupStorageMsg msg) {
        inQueue().name(String.format("upload-bits-to-backupstorage-%s", self.getUuid()))
                .asyncBackup(msg)
                .run(chain -> uploadBitsToBackupStorage(msg, new NoErrorCompletion(chain) {
                    @Override
                    public void done() {
                        chain.next();
                    }
                }));
    }

    private void uploadBitsToBackupStorage(final UploadBitsToBackupStorageMsg msg, final NoErrorCompletion completion) {
        UploadBitsToBackupStorageReply reply = new UploadBitsToBackupStorageReply();
        BackupStorageMediator mediator = getBackupStorageMediator(msg.getBackupStorageUuid());

        MediatorUploadParam param = new MediatorUploadParam();
        param.image = dbf.findByUuid(msg.getImageUuid(), ImageVO.class).toInventory();
        param.primaryStorageUuid = msg.getPrimaryStorageUuid();
        param.primaryStorageInstallPath = msg.getPrimaryStorageInstallPath();
        param.backupStorageInstallPath = msg.getBackupStorageInstallPath();
        mediator.param = param;
        mediator.upload(new ReturnValueCompletion<String>(msg) {
            @Override
            public void success(String installPath) {
                reply.setInstallPath(installPath);
                bus.reply(msg, reply);
                completion.done();
            }

            @Override
            public void fail(ErrorCode errorCode) {
                reply.setError(errorCode);
                bus.reply(msg, reply);
                completion.done();
            }
        });
    }

    private void handle(final CheckHostStorageConnectionMsg msg) {
        thdf.chainSubmit(new ChainTask(msg) {
            @Override
            public String getSyncSignature() {
                return String.format("check-storage-%s-host-connection", msg.getPrimaryStorageUuid());
            }

            @Override
            protected int getSyncLevel() {
                return 10;
            }

            @Override
            public void run(SyncTaskChain chain) {
                CheckHostStorageConnectionReply reply = new CheckHostStorageConnectionReply();
                checkHostStorageConnection(msg.getHostUuids(), new Completion(chain) {
                    @Override
                    public void success() {
                        bus.reply(msg, reply);
                        chain.next();
                    }

                    @Override
                    public void fail(ErrorCode errorCode) {
                        reply.setError(errorCode);
                        bus.reply(msg, reply);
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

    private static class CheckHostStorageConnectionCmdBuilder {
        private String uuid;
        private List<String> poolNames;
        private String hostUuid;
        private String userKey;
        private List<String> monUrls;
        private String fsId;

        public CheckHostStorageConnectionCmdBuilder uuid(String uuid) {
            this.uuid = uuid;
            return this;
        }

        public CheckHostStorageConnectionCmdBuilder poolNames(List<String> poolNames) {
            this.poolNames = poolNames;
            return this;
        }

        public CheckHostStorageConnectionCmdBuilder hostUuid(String hostUuid) {
            this.hostUuid = hostUuid;
            return this;
        }

        public CheckHostStorageConnectionCmdBuilder userKey(String userKey) {
            this.userKey = userKey;
            return this;
        }

        public CheckHostStorageConnectionCmdBuilder monUrls(List<String> monUrls) {
            this.monUrls = monUrls;
            return this;
        }

        public CheckHostStorageConnectionCmdBuilder fsId(String fsId) {
            this.fsId = fsId;
            return this;
        }

        public CheckHostStorageConnectionCmd build() {
            final CheckHostStorageConnectionCmd cmd = new CheckHostStorageConnectionCmd();
            cmd.uuid = this.uuid;
            cmd.fsId = this.fsId;
            cmd.userKey = this.userKey;
            cmd.poolNames = this.poolNames;
            cmd.monUrls = this.monUrls;
            cmd.hostUuid = this.hostUuid;
            return cmd;
        }
    }

    private void checkHostStorageConnection(List<String> hostUuids, final Completion completion) {
        CheckHostStorageConnectionCmdBuilder builder = new CheckHostStorageConnectionCmdBuilder();
        builder.uuid(self.getUuid())
                .fsId(getSelf().getFsid())
                .userKey(getSelf().getUserKey())
                .poolNames(Q.New(CephPrimaryStoragePoolVO.class)
                        .select(CephPrimaryStoragePoolVO_.poolName)
                        .eq(CephPrimaryStoragePoolVO_.type, CephPrimaryStoragePoolType.Root.toString())
                        .eq(CephPrimaryStoragePoolVO_.primaryStorageUuid, self.getUuid())
                        .listValues())
                .monUrls(CollectionUtils.transformToList(getSelf().getMons(), (Function<String, CephPrimaryStorageMonVO>) arg
                        -> IPv6NetworkUtils.formatHostPort(arg.getMonAddr(), arg.getMonPort())));

        List<KVMHostAsyncHttpCallMsg> msgs = CollectionUtils.transformToList(hostUuids, (Function<KVMHostAsyncHttpCallMsg, String>) huuid -> {
            KVMHostAsyncHttpCallMsg msg = new KVMHostAsyncHttpCallMsg();
            builder.hostUuid(huuid);
            msg.setCommand(builder.build());
            msg.setPath(CHECK_HOST_STORAGE_CONNECTION_PATH);
            msg.setHostUuid(huuid);
            msg.setNoStatusCheck(true);
            bus.makeTargetServiceIdByResourceUuid(msg, HostConstant.SERVICE_ID, huuid);
            return msg;
        });

        new While<>(msgs).each((msg, wc) -> bus.send(msg, new CloudBusCallBack(wc) {
            @Override
            public void run(MessageReply reply) {
                UpdatePrimaryStorageHostStatusMsg umsg = new UpdatePrimaryStorageHostStatusMsg();
                umsg.setHostUuid(msg.getHostUuid());
                umsg.setPrimaryStorageUuid(self.getUuid());
                if (!reply.isSuccess()) {
                    wc.addError(reply.getError());
                    umsg.setStatus(PrimaryStorageHostStatus.Disconnected);
                } else {
                    KVMHostAsyncHttpCallReply kr = reply.castReply();
                    CheckHostStorageConnectionRsp rsp = kr.toResponse(CheckHostStorageConnectionRsp.class);

                    if (rsp == null) {
                        wc.addError(operr(ORG_ZSTACK_STORAGE_CEPH_PRIMARY_10026, "operation error, because: failed to get response"));
                        umsg.setStatus(PrimaryStorageHostStatus.Disconnected);
                    } else {
                        ErrorCode errorCode = rsp.buildErrorCode();
                        if (errorCode != null) {
                            wc.addError(operr(ORG_ZSTACK_STORAGE_CEPH_PRIMARY_10027, "operation error, because:%s", errorCode));
                            umsg.setStatus(PrimaryStorageHostStatus.Disconnected);
                        } else {
                            umsg.setStatus(PrimaryStorageHostStatus.Connected);
                        }
                    }
                }

                bus.makeTargetServiceIdByResourceUuid(umsg, PrimaryStorageConstant.SERVICE_ID, umsg.getPrimaryStorageUuid());
                bus.send(umsg);
                wc.done();
            }
        })).run(new WhileDoneCompletion(completion) {
            @Override
            public void done(ErrorCodeList errorCodeList) {
                if (!errorCodeList.getCauses().isEmpty()) {
                    logger.warn(String.format("check host storage connection failed, because: %s", errorCodeList.getCauses()));
                }

                completion.success();
            }
        });

    }

    private void handle(final CreateKvmSecretMsg msg) {
        final CreateKvmSecretReply reply = new CreateKvmSecretReply();
        createSecretOnKvmHosts(msg.getHostUuids(), new Completion(msg) {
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

    private void handle(BackupVolumeSnapshotFromPrimaryStorageToBackupStorageMsg msg) {
        BackupVolumeSnapshotFromPrimaryStorageToBackupStorageReply reply = new BackupVolumeSnapshotFromPrimaryStorageToBackupStorageReply();
        reply.setError(operr(ORG_ZSTACK_STORAGE_CEPH_PRIMARY_10028, "backing up snapshots to backup storage is a depreciated feature, which will be removed in future version"));
        bus.reply(msg, reply);
    }

    private void handle(final CreateVolumeFromVolumeSnapshotOnPrimaryStorageMsg msg) {
        if (msg.hasSystemTag(VolumeSystemTags.FAST_CREATE::isMatch)) {
            inQueue().name(String.format("create-volume-from-volume-snapshot-on-primarystorage-%s", self.getUuid()))
                    .asyncBackup(msg)
                    .run(chain -> fastCreateVolumeFromSnapshot(msg, new NoErrorCompletion(chain) {
                        @Override
                        public void done() {
                            chain.next();
                        }
                    }));
        } else {
            inQueue().name(String.format("create-volume-from-volume-snapshot-on-primarystorage-%s", self.getUuid()))
                    .asyncBackup(msg)
                    .run(chain -> createVolumeFromSnapshot(msg, new NoErrorCompletion(chain) {
                        @Override
                        public void done() {
                            chain.next();
                        }
                    }));
        }
    }

    private void fastCreateVolumeFromSnapshot(final CreateVolumeFromVolumeSnapshotOnPrimaryStorageMsg msg, final NoErrorCompletion completion) {
        final CreateVolumeFromVolumeSnapshotOnPrimaryStorageReply reply = new CreateVolumeFromVolumeSnapshotOnPrimaryStorageReply();
        // create volume first, then reserve size for it, so we use snapshot poolName for volume create
        String snapShotPath = msg.getSnapshot().getPrimaryStorageInstallPath();
        final String volPath = makeVolumeInstallPathByTargetPool(msg.getVolumeUuid(), getTargetPoolNameFromAllocatedUrl(snapShotPath));
        VolumeSnapshotInventory sp = msg.getSnapshot();
        cloneAndProtectSnaphost(sp.getPrimaryStorageInstallPath(), volPath, new ReturnValueCompletion<CloneRsp>(completion) {
            @Override
            public void success(CloneRsp rsp) {
                reply.setInstallPath(volPath);
                reply.setSize(rsp.size);
                // current ceph has no way to get the actual size
                long asize = rsp.actualSize == null ? 1 : rsp.actualSize;
                reply.setActualSize(asize);
                reply.setIncremental(true);
                bus.reply(msg, reply);
                completion.done();
            }

            @Override
            public void fail(ErrorCode errorCode) {
                reply.setError(errorCode);
                bus.reply(msg, reply);
                completion.done();
            }
        });

    }

    private void cloneAndProtectSnaphost(String snapshotPath, String dstPath, ReturnValueCompletion<CloneRsp> completion) {
        ProtectSnapshotCmd cmd = new ProtectSnapshotCmd();
        cmd.snapshotPath = snapshotPath;
        cmd.ignoreError = true;
        httpCall(PROTECT_SNAPSHOT_PATH, cmd, ProtectSnapshotRsp.class, new ReturnValueCompletion<ProtectSnapshotRsp>(completion) {
            @Override
            public void success(ProtectSnapshotRsp returnValue) {
                CloneCmd cmd = new CloneCmd();
                cmd.srcPath = snapshotPath;
                cmd.dstPath = dstPath;
                httpCall(CLONE_PATH, cmd, CloneRsp.class, completion);
            }

            @Override
            public void fail(ErrorCode errorCode) {
                completion.fail(errorCode);
            }
        });
    }

    private void createVolumeFromSnapshot(final CreateVolumeFromVolumeSnapshotOnPrimaryStorageMsg msg, final NoErrorCompletion completion) {
        final CreateVolumeFromVolumeSnapshotOnPrimaryStorageReply reply = new CreateVolumeFromVolumeSnapshotOnPrimaryStorageReply();
        String snapShotPath = msg.getSnapshot().getPrimaryStorageInstallPath();
        final String volPath =  makeVolumeInstallPathByTargetPool(msg.getVolumeUuid(), getTargetPoolNameFromAllocatedUrl(snapShotPath));
        VolumeSnapshotInventory sp = msg.getSnapshot();
        CpCmd cmd = new CpCmd();
        cmd.resourceUuid = msg.getSnapshot().getVolumeUuid();
        cmd.srcPath = sp.getPrimaryStorageInstallPath();
        cmd.dstPath = volPath;
        httpCall(CP_PATH, cmd, CpRsp.class, new ReturnValueCompletion<CpRsp>(msg) {
            @Override
            public void success(CpRsp rsp) {
                reply.setInstallPath(volPath);
                reply.setSize(rsp.size);
                // current ceph has no way to get the actual size
                long asize = rsp.actualSize == null ? 1 : rsp.actualSize;
                reply.setActualSize(asize);
                bus.reply(msg, reply);
                completion.done();
            }

            @Override
            public void fail(ErrorCode errorCode) {
                reply.setError(errorCode);
                bus.reply(msg, reply);
                completion.done();
            }
        });
    }

    protected void handle(final RevertVolumeFromSnapshotOnPrimaryStorageMsg msg) {
        final RevertVolumeFromSnapshotOnPrimaryStorageReply reply = new RevertVolumeFromSnapshotOnPrimaryStorageReply();

        final TaskProgressRange parentStage = getTaskStage();
        final TaskProgressRange UNDO_SNAPSHOT_CREATION_STAGE = new TaskProgressRange(0, 70);
        final TaskProgressRange DELETE_ORIGINAL_SNAPSHOT_STAGE = new TaskProgressRange(30, 100);

        final FlowChain chain = FlowChainBuilder.newShareFlowChain();
        chain.setName(String.format("revert-volume-[uuid:%s]-from-snapshot-[uuid:%s]-on-ceph-primary-storage",
                msg.getVolume().getUuid(), msg.getSnapshot().getUuid()));
        chain.then(new ShareFlow() {
            @Override
            public void setup() {
                boolean fastRevert = VolumeSnapshotGlobalConfig.ENABLE_FAST_REVERT.value(Boolean.class);
                String snapShotPath = msg.getSnapshot().getPrimaryStorageInstallPath();
                // get volume path from snapshot path, just split @
                String volumePath = getVolumePathFromSnapshot(snapShotPath);
                final String newVolumePath = makeVolumeInstallPathByTargetPool(Platform.getUuid(), getTargetPoolNameFromAllocatedUrl(snapShotPath));

                flow(new NoRollbackFlow() {
                    String __name__ = "revert-volume-from-snapshot";

                    @Override
                    public boolean skip(Map data) {
                        return fastRevert;
                    }

                    @Override
                    public void run(FlowTrigger trigger, Map data) {
                        TaskProgressRange stage = markTaskStage(parentStage, UNDO_SNAPSHOT_CREATION_STAGE);

                        RollbackSnapshotCmd cmd = new RollbackSnapshotCmd();
                        cmd.snapshotPath = snapShotPath;
                        cmd.capacityThreshold = psPhysicalCapacityMgr.getRatio(getSelf().getUuid());
                        httpCall(ROLLBACK_SNAPSHOT_PATH, cmd, RollbackSnapshotRsp.class, new ReturnValueCompletion<RollbackSnapshotRsp>(msg) {
                            @Override
                            public void success(RollbackSnapshotRsp returnValue) {
                                Long trashId = trash.getTrashId(self.getUuid(), volumePath);
                                if (trashId != null) {
                                    trash.removeFromDb(trashId);
                                }
                                reply.setSize(returnValue.getSize());
                                reply.setNewVolumeInstallPath(volumePath);
                                reportProgress(stage.getEnd().toString());
                                trigger.next();
                            }

                            @Override
                            public void fail(ErrorCode errorCode) {
                                trigger.fail(errorCode);
                            }
                        }, TimeUnit.MILLISECONDS, msg.getTimeout());
                    }
                });


                flow(new NoRollbackFlow() {
                    String __name__ = "fast-revert-volume-from-snapshot";

                    @Override
                    public boolean skip(Map data) {
                        return !fastRevert;
                    }

                    @Override
                    public void run(final FlowTrigger trigger, Map data) {
                        TaskProgressRange stage = markTaskStage(parentStage, UNDO_SNAPSHOT_CREATION_STAGE);

                        VolumeSnapshotInventory sp = msg.getSnapshot();
                        cloneAndProtectSnaphost(sp.getPrimaryStorageInstallPath(), newVolumePath, new ReturnValueCompletion<CloneRsp>(trigger) {
                            @Override
                            public void success(CloneRsp rsp) {
                                reply.setNewVolumeInstallPath(newVolumePath);
                                reply.setSize(rsp.size);
                                tagMgr.createNonInherentSystemTag(sp.getVolumeUuid(), VolumeSystemTags.FAST_REVERT.getTagFormat(), VolumeVO.class.getSimpleName());
                                reportProgress(stage.getEnd().toString());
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

    private ImageSpec makeImageSpec(String imageUuid, ImageCacheVO sourceCache) {
        ImageInventory inventory = new ImageInventory();
        inventory.setUuid(imageUuid);
        inventory.setActualSize(sourceCache.getSize());
        inventory.setSize(sourceCache.getSize());
        inventory.setMediaType(sourceCache.getMediaType() == null ?
                ImageMediaType.RootVolumeTemplate.toString() : sourceCache.getMediaType().toString());

        ImageSpec imageSpec = new ImageSpec();
        imageSpec.setInventory(inventory);
        return imageSpec;
    }

    private ImageSpec makeImageSpec(VolumeInventory volume) {
        ImageVO image = dbf.findByUuid(volume.getRootImageUuid(), ImageVO.class);
        if (image == null) {
            throw new OperationFailureException(operr(ORG_ZSTACK_STORAGE_CEPH_PRIMARY_10029, "cannot reinit rootvolume [%s] because image [%s] has been deleted and imagecache cannot be found",
                    volume.getUuid(), volume.getRootImageUuid()));
        }

        ImageSpec imageSpec = new ImageSpec();
        imageSpec.setInventory(ImageInventory.valueOf(image));

        // mismatch fsid means the image is not available for this primary storage.
        // normally this happens due to primary storage migration which do
        // not migrate images stored in ceph backup storage.
        List<String> sameCephBsUuids = Q.New(CephBackupStorageVO.class).select(CephBackupStorageVO_.uuid)
                .eq(CephBackupStorageVO_.fsid, getSelf().getFsid())
                .listValues();
        List<String> supportBsUuids = Q.New(BackupStorageVO.class).select(BackupStorageVO_.uuid)
                .in(BackupStorageVO_.type, backupStorageMediators.keySet())
                .listValues();

        ImageBackupStorageRefInventory ref = imageSpec.getInventory().getBackupStorageRefs().stream()
                .filter(it -> ImageStatus.Ready.toString().equals(it.getStatus()))
                .filter(it -> supportBsUuids.contains(it.getBackupStorageUuid()))
                .filter(it -> !it.getInstallPath().startsWith("ceph://") || sameCephBsUuids.contains(it.getBackupStorageUuid()))
                .min(Comparator.comparing(it -> {
                    if (it.getInstallPath().startsWith("ceph://")) {
                        return -1;
                    } else {
                        return 1;
                    }
                })).orElseThrow(() -> new OperationFailureException(operr(ORG_ZSTACK_STORAGE_CEPH_PRIMARY_10030, "cannot find backupstorage to download image [%s] " +
                        "to primarystorage [%s] due to lack of Ready and accessible image", volume.getRootImageUuid(), getSelf().getUuid())));

        imageSpec.setSelectedBackupStorage(ref);
        return imageSpec;
    }

    private void prepareImageCacheForReinitRootVolume(VolumeInventory volume, String targetVolumeInstallUrl,
                                                       ReturnValueCompletion<ImageCacheVO> completion) {
        CephImageCachePoolSelector selector = getImageCachePoolSelector();
        CephImageCachePoolSelector.Selection selection = selector.select(volume.getRootImageUuid(), targetVolumeInstallUrl);
        if (selection.cache == null) {
            downloadImageCacheForReinitRootVolume(volume, targetVolumeInstallUrl, completion);
            return;
        }

        checkImageCacheBits(selection.cache, new ReturnValueCompletion<Boolean>(completion) {
            @Override
            public void success(Boolean existing) {
                if (existing) {
                    completion.success(selection.cache);
                } else {
                    downloadImageCacheForReinitRootVolume(volume, targetVolumeInstallUrl, completion);
                }
            }

            @Override
            public void fail(ErrorCode errorCode) {
                completion.fail(errorCode);
            }
        });
    }

    private void downloadImageCacheForReinitRootVolume(VolumeInventory volume, String targetVolumeInstallUrl,
                                                        ReturnValueCompletion<ImageCacheVO> completion) {
        CephImageCachePoolSelector selector = getImageCachePoolSelector();
        CephImageCachePoolSelector.Selection selection = selector.select(volume.getRootImageUuid(), targetVolumeInstallUrl);
        List<ImageCacheVO> sourceCandidates = selector.listImageCaches(volume.getRootImageUuid()).stream()
                .filter(CephImageCachePoolSelector::isCephImageCacheRecord)
                .filter(c -> !StringUtils.equals(selection.poolName,
                        CephImageCachePoolSelector.getPoolName(c.getInstallUrl())))
                .collect(Collectors.toList());
        findUsableSourceCache(sourceCandidates, 0, false, new ReturnValueCompletion<ImageCacheVO>(completion) {
            @Override
            public void success(ImageCacheVO sourceCache) {
                ImageSpec imageSpec;
                if (sourceCache != null) {
                    imageSpec = makeImageSpec(volume.getRootImageUuid(), sourceCache);
                } else {
                    try {
                        imageSpec = makeImageSpec(volume);
                    } catch (OperationFailureException e) {
                        completion.fail(e.getErrorCode());
                        return;
                    }
                }

                downloadImageToCache(imageSpec, targetVolumeInstallUrl, completion);
            }

            @Override
            public void fail(ErrorCode errorCode) {
                completion.fail(errorCode);
            }
        });
    }

    protected void handle(final ReInitRootVolumeFromTemplateOnPrimaryStorageMsg msg) {
        final ReInitRootVolumeFromTemplateOnPrimaryStorageReply reply = new ReInitRootVolumeFromTemplateOnPrimaryStorageReply();

        final FlowChain chain = FlowChainBuilder.newShareFlowChain();
        chain.setName(String.format("reimage-vm-root-volume-%s", msg.getVolume().getUuid()));
        chain.then(new ShareFlow() {
            final String originalVolumePath = msg.getVolume().getInstallPath();
            final String targetPoolName = getTargetPoolNameFromAllocatedUrl(msg.getAllocatedInstallUrl());
            String volumePath = makeResetImageRootVolumeInstallPath(msg.getVolume().getUuid(), targetPoolName);
            final boolean encrypted = VolumeSystemTags.ENCRYPTED.hasTag(msg.getVolume().getUuid());
            String conversionSource;
            String installUrl;
            long imageCacheId;

            @Override
            public void setup() {
                flow(new NoRollbackFlow() {
                    String __name__ = "download-image-to-cache";

                    @Override
                    public void run(final FlowTrigger trigger, Map data) {
                        prepareImageCacheForReinitRootVolume(msg.getVolume(), volumePath,
                                new ReturnValueCompletion<ImageCacheVO>(trigger) {
                                    @Override
                                    public void success(ImageCacheVO cache) {
                                        installUrl = ImageCacheUtil.getImageCachePath(cache.getInstallUrl());
                                        imageCacheId = cache.getId();
                                        trigger.next();
                                    }

                                    @Override
                                    public void fail(ErrorCode errorCode) {
                                        trigger.fail(errorCode);
                                    }
                                });
                    }
                });

                flow(new Flow() {
                    String __name__ = "clone-image";

                    @Override
                    public void run(final FlowTrigger trigger, Map data) {
                        CloneCmd cmd = new CloneCmd();
                        cmd.srcPath = installUrl;
                        cmd.dstPath = encrypted ? volumePath + "-source" : volumePath;
                        httpCall(CLONE_PATH, cmd, CloneRsp.class, new ReturnValueCompletion<CloneRsp>(trigger) {
                            @Override
                            public void fail(ErrorCode err) {
                                trigger.fail(err);
                            }

                            @Override
                            public void success(CloneRsp ret) {
                                if (encrypted) {
                                    conversionSource = cmd.dstPath;
                                }
                                trigger.next();
                            }
                        });
                    }

                    @Override
                    public void rollback(FlowRollback trigger, Map data) {
                        if (conversionSource == null) {
                            trigger.rollback();
                            return;
                        }
                        deleteFailedLuksTarget(conversionSource, msg.getVolume().getUuid(), trigger, trigger::rollback);
                    }
                });

                flow(Flow.of("convert-cloned-image-for-encrypted-root-volume")
                        .runIf(data -> encrypted)
                        .handle(trigger -> {
                            ConvertToLuksVolumeMsg convert = newLuksConversionMessage(msg.getVolume().getUuid(), volumePath, null,
                                    msg.getVolume().getRootImageUuid(), conversionSource);
                            writeLuksVolume(convert, volumePath, new ReturnValueCompletion<LuksVolumeWriteReply>(trigger) {
                                @Override
                                public void success(LuksVolumeWriteReply result) {
                                    deleteFailedLuksTarget(conversionSource, msg.getVolume().getUuid(), trigger, () -> {
                                        conversionSource = null;
                                        trigger.next();
                                    });
                                }

                                @Override
                                public void fail(ErrorCode errorCode) {
                                    trigger.fail(errorCode);
                                }
                            });
                        }).build());

                flow(new NoRollbackFlow() {
                    String __name__ = "delete-origin-root-volume-which-has-no-snapshot";

                    @Override
                    public void run(FlowTrigger trigger, Map data) {
                        SimpleQuery<VolumeSnapshotVO> sq = dbf.createQuery(VolumeSnapshotVO.class);
                        sq.add(VolumeSnapshotVO_.primaryStorageInstallPath, Op.LIKE,
                                String.format("%s%%", originalVolumePath));
                        sq.count();
                        if (sq.count() == 0) {
                            DeleteCmd cmd = new DeleteCmd();
                            cmd.installPath = originalVolumePath;
                            httpCall(DELETE_PATH, cmd, DeleteRsp.class, new ReturnValueCompletion<DeleteRsp>(null) {
                                @Override
                                public void success(DeleteRsp returnValue) {
                                    logger.debug(String.format("successfully deleted %s", originalVolumePath));
                                }

                                @Override
                                public void fail(ErrorCode errorCode) {
                                    //TODO GC
                                    logger.warn(String.format("unable to delete %s, %s. Need a cleanup",
                                            originalVolumePath, errorCode));
                                }
                            });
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
                        reply.setImageCacheId(imageCacheId);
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
    protected void handle(final ReInitDataVolumeOnPrimaryStorageMsg msg) {
        final ReInitDataVolumeOnPrimaryStorageReply reply = new ReInitDataVolumeOnPrimaryStorageReply();

        final FlowChain chain = FlowChainBuilder.newShareFlowChain();
        chain.setName(String.format("reinit-data-volume-%s", msg.getVolume().getUuid()));
        chain.then(new ShareFlow() {
            final String originalVolumePath = msg.getVolume().getInstallPath();
            final String targetPoolName = getTargetPoolNameFromAllocatedUrl(msg.getAllocatedInstallUrl());
            String newVolumePath = makeReInitDataVolumeInstallPath(msg.getVolume().getUuid(), targetPoolName);
            boolean newVolumeCreated;

            @Override
            public void setup() {
                flow(new NoRollbackFlow() {
                    String __name__ = "create-empty-data-volume";

                    @Override
                    public void run(final FlowTrigger trigger, Map data) {
                        CreateEmptyVolumeCmd cmd = new CreateEmptyVolumeCmd();
                        cmd.installPath = newVolumePath;
                        cmd.size = msg.getVolume().getSize();
                        cmd.setShareable(msg.getVolume().isShareable());
                        httpCall(CREATE_VOLUME_PATH, cmd, CreateEmptyVolumeRsp.class, new ReturnValueCompletion<CreateEmptyVolumeRsp>(trigger) {
                            @Override
                            public void success(CreateEmptyVolumeRsp ret) {
                                newVolumeCreated = true;
                                trigger.next();
                            }

                            @Override
                            public void fail(ErrorCode err) {
                                trigger.fail(err);
                            }
                        });
                    }
                });

                flow(new NoRollbackFlow() {
                    String __name__ = "delete-origin-data-volume-which-has-no-snapshot";

                    @Override
                    public void run(FlowTrigger trigger, Map data) {
                        long snapshotCount = Q.New(VolumeSnapshotVO.class)
                                .like(VolumeSnapshotVO_.primaryStorageInstallPath,
                                        String.format("%s@%%", originalVolumePath))
                                .count();
                        if (snapshotCount == 0) {
                            DeleteCmd cmd = new DeleteCmd();
                            cmd.installPath = originalVolumePath;
                            httpCall(DELETE_PATH, cmd, DeleteRsp.class, new ReturnValueCompletion<DeleteRsp>(null) {
                                @Override
                                public void success(DeleteRsp returnValue) {
                                    logger.debug(String.format("successfully deleted %s", originalVolumePath));
                                }

                                @Override
                                public void fail(ErrorCode errorCode) {
                                    logger.warn(String.format("unable to delete %s, %s. Need a cleanup",
                                            originalVolumePath, errorCode));
                                    trash.createTrash(TrashType.ReInitDataVolume, false, msg.getVolume());
                                }
                            });
                        } else {
                            trash.createTrash(TrashType.ReInitDataVolume, false, msg.getVolume());
                        }
                        trigger.next();
                    }
                });

                done(new FlowDoneHandler(msg) {
                    @Override
                    public void handle(Map data) {
                        reply.setNewVolumeInstallPath(newVolumePath);
                        bus.reply(msg, reply);
                    }
                });

                error(new FlowErrorHandler(msg) {
                    @Override
                    public void handle(ErrorCode errCode, Map data) {
                        if (newVolumeCreated) {
                            cleanupNewReInitDataVolumeBits(newVolumePath, msg.getVolume());
                        }
                        reply.setError(errCode);
                        bus.reply(msg, reply);
                    }
                });
            }
        }).start();
    }

    private void cleanupNewReInitDataVolumeBits(String installPath, VolumeInventory volume) {
        DeleteCmd cmd = new DeleteCmd();
        cmd.installPath = installPath;
        httpCall(DELETE_PATH, cmd, DeleteRsp.class, new ReturnValueCompletion<DeleteRsp>(null) {
            @Override
            public void success(DeleteRsp returnValue) {
                logger.debug(String.format("successfully deleted reinit new volume bits[path:%s, volumeUuid:%s]",
                        installPath, volume.getUuid()));
            }

            @Override
            public void fail(ErrorCode errorCode) {
                logger.warn(String.format("unable to delete reinit new volume bits[path:%s, volumeUuid:%s], submit GC. %s",
                        installPath, volume.getUuid(), errorCode));
                submitNewReInitDataVolumeBitsGC(installPath, volume);
            }
        });
    }

    private void submitNewReInitDataVolumeBitsGC(String installPath, VolumeInventory volume) {
        VolumeInventory cleanupVolume = new VolumeInventory();
        cleanupVolume.setUuid(volume.getUuid());
        cleanupVolume.setInstallPath(installPath);
        cleanupVolume.setPrimaryStorageUuid(volume.getPrimaryStorageUuid());
        cleanupVolume.setFormat(volume.getFormat());
        cleanupVolume.setSize(0L);

        CephDeleteVolumeGC gc = new CephDeleteVolumeGC();
        gc.NAME = String.format("gc-ceph-%s-reinit-volume-%s-new-bits", self.getUuid(), volume.getUuid());
        gc.primaryStorageUuid = self.getUuid();
        gc.volume = cleanupVolume;
        gc.deduplicateSubmit(CephGlobalConfig.GC_INTERVAL.value(Long.class), TimeUnit.SECONDS);
    }

    private String makeReInitDataVolumeInstallPath(String volUuid, String targetPoolName) {
        return String.format("ceph://%s/reinit-%s-%s",
                targetPoolName,
                volUuid,
                System.currentTimeMillis());
    }

    @Override
    protected void handle(DeleteSnapshotOnPrimaryStorageMsg msg) {
        inQueue().name(String.format("delete-snapshot-on-primarystorage-%s", self.getUuid()))
                .asyncBackup(msg)
                .run(chain -> deleteSnapshotOnPrimaryStorage(msg, new NoErrorCompletion(chain) {
                    @Override
                    public void done() {
                        chain.next();
                    }
                }));
    }

    private void deleteSnapshotOnPrimaryStorage(final DeleteSnapshotOnPrimaryStorageMsg msg, final NoErrorCompletion completion) {
        final DeleteSnapshotOnPrimaryStorageReply reply = new DeleteSnapshotOnPrimaryStorageReply();
        DeleteSnapshotCmd cmd = new DeleteSnapshotCmd();
        cmd.snapshotPath = msg.getSnapshot().getPrimaryStorageInstallPath();
        httpCall(DELETE_SNAPSHOT_PATH, cmd, DeleteSnapshotRsp.class, new ReturnValueCompletion<DeleteSnapshotRsp>(msg) {
            @Override
            public void success(DeleteSnapshotRsp returnValue) {
                osdHelper.releaseAvailableCapacity(msg.getSnapshot().getPrimaryStorageInstallPath(), msg.getSnapshot().getSize());
                bus.reply(msg, reply);
                completion.done();
            }

            @Override
            public void fail(ErrorCode errorCode) {
                if (!msg.isGcOnFailure()) {
                    reply.setError(errorCode);
                    bus.reply(msg, reply);
                    completion.done();
                    return;
                }

                // ceph has trash, so children may not be deleted immediately.
                DeleteVolumeSnapshotGC snapshotGC = new DeleteVolumeSnapshotGC();
                snapshotGC.NAME = String.format("gc-ceph-%s-volumesnapshot-path-%s", self.getUuid(), cmd.snapshotPath);
                snapshotGC.primaryStorageUuid = self.getUuid();
                snapshotGC.volumeSnapshot = msg.getSnapshot();
                snapshotGC.deduplicateSubmit(CephGlobalConfig.GC_INTERVAL.value(Long.class), TimeUnit.SECONDS);
                reply.setGcSubmitted(true);
                bus.reply(msg, reply);
                completion.done();
            }
        }, TimeUnit.MILLISECONDS, msg.getTimeout());
    }

    private void handle(PurgeSnapshotOnPrimaryStorageMsg msg) {
        inQueue().name(String.format("purge-snapshot-on-primarystorage-%s", self.getUuid()))
                .asyncBackup(msg)
                .run(chain -> purgeSnapshotOnPrimaryStorage(msg, new NoErrorCompletion(chain) {
                    @Override
                    public void done() {
                        chain.next();
                    }
                }));
    }

    protected void purgeSnapshotOnPrimaryStorage(final PurgeSnapshotOnPrimaryStorageMsg msg, final NoErrorCompletion completion) {
        final PurgeSnapshotOnPrimaryStorageReply reply = new PurgeSnapshotOnPrimaryStorageReply();
        PurgeSnapshotCmd cmd = new PurgeSnapshotCmd();
        cmd.volumePath = msg.getVolumePath();
        httpCall(PURGE_SNAPSHOT_PATH, cmd, PurgeSnapshotRsp.class, new ReturnValueCompletion<PurgeSnapshotRsp>(msg) {
            @Override
            public void success(PurgeSnapshotRsp returnValue) {
                bus.reply(msg, reply);
                completion.done();
            }

            @Override
            public void fail(ErrorCode errorCode) {
                reply.setError(errorCode);
                bus.reply(msg, reply);
                completion.done();
            }
        });
    }

    @Override
    protected void handle(MergeVolumeSnapshotOnPrimaryStorageMsg msg) {
        MergeVolumeSnapshotOnPrimaryStorageReply reply = new MergeVolumeSnapshotOnPrimaryStorageReply();
        bus.reply(msg, reply);
    }

    @Override
    protected void handle(FlattenVolumeOnPrimaryStorageMsg msg) {
        FlattenVolumeOnPrimaryStorageReply reply = new FlattenVolumeOnPrimaryStorageReply();
        FlattenCmd cmd = new FlattenCmd();
        cmd.path = msg.getVolume().getInstallPath();

        // TODO unprotect snapshot
        httpCall(FLATTEN_PATH, cmd, FlattenRsp.class, new ReturnValueCompletion<FlattenRsp>(msg) {
            @Override
            public void fail(ErrorCode err) {
                reply.setError(err);
                bus.reply(msg, reply);
            }

            @Override
            public void success(FlattenRsp rsp) {
                bus.reply(msg, reply);
            }
        });
    }

    private void handle(CheckSnapshotMsg msg) {
        CheckSnapshotReply reply = new CheckSnapshotReply();
        bus.reply(msg, reply);
    }

    protected void handle(TakeSnapshotMsg msg) {
        inQueue().name(String.format("take-snapshot-%s", self.getUuid()))
                .asyncBackup(msg)
                .run(chain -> takeSnapshot(msg, new NoErrorCompletion(chain) {
                    @Override
                    public void done() {
                        chain.next();
                    }
                }));
    }

    private void takeSnapshot(final TakeSnapshotMsg msg, final NoErrorCompletion completion) {
        final TakeSnapshotReply reply = new TakeSnapshotReply();

        final VolumeSnapshotInventory sp = msg.getStruct().getCurrent();
        SimpleQuery<VolumeVO> q = dbf.createQuery(VolumeVO.class);
        q.select(VolumeVO_.installPath);
        q.add(VolumeVO_.uuid, Op.EQ, sp.getVolumeUuid());
        String volumePath = q.findValue();

        final String spPath = String.format("%s@%s", volumePath, sp.getUuid());
        CreateSnapshotCmd cmd = new CreateSnapshotCmd();
        cmd.volumeUuid = sp.getVolumeUuid();
        cmd.snapshotPath = spPath;
        cmd.name = msg.getName();
        cmd.description = msg.getName();
        httpCall(CREATE_SNAPSHOT_PATH, cmd, CreateSnapshotRsp.class, new ReturnValueCompletion<CreateSnapshotRsp>(msg) {
            @Override
            public void success(CreateSnapshotRsp rsp) {
                // current ceph has no way to get actual size
                long asize = rsp.getActualSize() == null ? 0 : rsp.getActualSize();
                sp.setSize(asize);
                sp.setPrimaryStorageUuid(self.getUuid());
                sp.setPrimaryStorageInstallPath(rsp.getInstallPath());
                sp.setType(VolumeSnapshotConstant.STORAGE_SNAPSHOT_TYPE.toString());
                sp.setFormat(VolumeConstant.VOLUME_FORMAT_RAW);
                reply.setInventory(sp);
                bus.reply(msg, reply);
                completion.done();
            }

            @Override
            public void fail(ErrorCode errorCode) {
                reply.setError(errorCode);
                bus.reply(msg, reply);
                completion.done();
            }
        });
    }

    @Override
    public void attachHook(String clusterUuid, Completion completion) {
        SimpleQuery<ClusterVO> q = dbf.createQuery(ClusterVO.class);
        q.select(ClusterVO_.hypervisorType);
        q.add(ClusterVO_.uuid, Op.EQ, clusterUuid);
        String hvType = q.findValue();

        FlowChain chain = FlowChainBuilder.newSimpleFlowChain();
        if (KVMConstant.KVM_HYPERVISOR_TYPE.equals(hvType)) {
            chain.then(attachToKvmCluster(clusterUuid));
        }

        chain.then(new NoRollbackFlow() {
            String __name__ = String.format("create-primary-storage-%s-host-in-cluster-%s-refs", self.getUuid(), clusterUuid);

            @Override
            public void run(FlowTrigger trigger, Map data) {
                long total = Q.New(HostVO.class)
                        .eq(HostVO_.clusterUuid, clusterUuid)
                        .eq(HostVO_.status, HostStatus.Connected)
                        .notIn(HostVO_.state, list(HostState.PreMaintenance, HostState.Maintenance))
                        .count();

                if (total == 0) {
                    logger.debug(String.format("no hosts in cluster[uuid: %s] need to create PrimaryStorageHostRef", clusterUuid));
                    trigger.next();
                    return;
                }

                SQL.New("select host.uuid from HostVO host where host.clusterUuid = :clusterUuid and" +
                        " host.status = :status and host.state not in (:hostStates)")
                        .param("clusterUuid", clusterUuid)
                        .param("status", HostStatus.Connected)
                        .param("hostStates", list(HostState.PreMaintenance, HostState.Maintenance))
                        .limit(500)
                        .paginate(total, (List<String> hostUuids, PaginateCompletion paginateCompletion) -> {
                            for (String hostUuid : hostUuids) {
                                updatePrimaryStorageHostStatus(self.getUuid(), hostUuid, PrimaryStorageHostStatus.Connected, null);
                            }

                            paginateCompletion.done();
                        }, new NoErrorCompletion(trigger) {
                            @Override
                            public void done() {
                                logger.debug(String.format("succeed add PrimaryStorageHostRef record to primary storage[uuid: %s]" +
                                        " and hosts in cluster[uuid: %s]", self.getUuid(), clusterUuid));
                                trigger.next();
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

    private void createSecretOnKvmHosts(List<String> hostUuids, final Completion completion) {
        final CreateKvmSecretCmd cmd = new CreateKvmSecretCmd();
        cmd.setUserKey(getSelf().getUserKey());
        String suuid = CephSystemTags.KVM_SECRET_UUID.getTokenByResourceUuid(self.getUuid(), CephSystemTags.KVM_SECRET_UUID_TOKEN);
        DebugUtils.Assert(suuid != null, String.format("cannot find system tag[%s] for ceph primary storage[uuid:%s]", CephSystemTags.KVM_SECRET_UUID.getTagFormat(), self.getUuid()));
        cmd.setUuid(suuid);

        List<KVMHostAsyncHttpCallMsg> msgs = CollectionUtils.transformToList(hostUuids, new Function<KVMHostAsyncHttpCallMsg, String>() {
            @Override
            public KVMHostAsyncHttpCallMsg call(String huuid) {
                KVMHostAsyncHttpCallMsg msg = new KVMHostAsyncHttpCallMsg();
                msg.setCommand(cmd);
                msg.setPath(KVM_CREATE_SECRET_PATH);
                msg.setHostUuid(huuid);
                msg.setNoStatusCheck(true);
                bus.makeTargetServiceIdByResourceUuid(msg, HostConstant.SERVICE_ID, huuid);
                return msg;
            }
        });

        bus.send(msgs, new CloudBusListCallBack(completion) {
            @Override
            public void run(List<MessageReply> replies) {
                for (MessageReply r : replies) {
                    if (!r.isSuccess()) {
                        completion.fail(r.getError());
                        return;
                    }

                    KVMHostAsyncHttpCallReply kr = r.castReply();
                    CreateKvmSecretRsp rsp = kr.toResponse(CreateKvmSecretRsp.class);
                    if (!rsp.isSuccess()) {
                        completion.fail(operr(ORG_ZSTACK_STORAGE_CEPH_PRIMARY_10031, "operation error, because:%s", rsp.getError()));
                        return;
                    }
                }

                completion.success();
            }
        });
    }

    private Flow attachToKvmCluster(String clusterUuid) {
        return new NoRollbackFlow() {
            String __name__ = String.format("create-secret-on-kvm-hosts-in-cluster-%s", clusterUuid);

            @Override
            public void run(FlowTrigger trigger, Map data) {
                SimpleQuery<HostVO> q = dbf.createQuery(HostVO.class);
                q.select(HostVO_.uuid);
                q.add(HostVO_.clusterUuid, Op.EQ, clusterUuid);
                q.add(HostVO_.status, Op.EQ, HostStatus.Connected);
                List<String> hostUuids = q.listValue();
                if (hostUuids.isEmpty()) {
                    trigger.next();
                    return;
                }

                createSecretOnKvmHosts(hostUuids, new Completion(trigger) {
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
        };
    }

    @Override
    public void deleteHook() {
        List<String> poolNameLists = list(
                getDefaultRootVolumePoolName(),
                getDefaultDataVolumePoolName(),
                getDefaultImageCachePoolName()
        );

        SQL.New(CephPrimaryStoragePoolVO.class)
                .in(CephPrimaryStoragePoolVO_.poolName, poolNameLists).delete();

        if (CephGlobalConfig.PRIMARY_STORAGE_DELETE_POOL.value(Boolean.class)) {


            DeletePoolCmd cmd = new DeletePoolCmd();
            cmd.poolNames = poolNameLists;
            FutureReturnValueCompletion completion = new FutureReturnValueCompletion(null);
            httpCall(DELETE_POOL_PATH, cmd, DeletePoolRsp.class, completion);
            completion.await(TimeUnit.MINUTES.toMillis(30));
            if (!completion.isSuccess()) {
                throw new OperationFailureException(completion.getErrorCode());
            }
        }
        String fsid = getSelf().getFsid();
        new SQLBatch(){

            @Override
            protected void scripts() {
                if(Q.New(CephBackupStorageVO.class).eq(CephBackupStorageVO_.fsid, fsid).find() == null){
                    SQL.New(CephCapacityVO.class).eq(CephCapacityVO_.fsid, fsid).delete();
                }
            }
        }.execute();
        dbf.removeCollection(getSelf().getMons(), CephPrimaryStorageMonVO.class);
    }

    private void handle(CreateEmptyVolumeMsg msg) {
        inQueue().name(String.format("create-empty-volume-%s", self.getUuid()))
                .asyncBackup(msg)
                .run(chain -> createEmptyVolume(msg, new NoErrorCompletion(chain) {
                    @Override
                    public void done() {
                        chain.next();
                    }
                }));
    }

    private void createEmptyVolume(CreateEmptyVolumeMsg msg, final NoErrorCompletion completion) {
        final CreateEmptyVolumeReply reply = new CreateEmptyVolumeReply();
        final CreateEmptyVolumeCmd cmd = new CreateEmptyVolumeCmd();
        cmd.installPath = msg.getInstallPath();
        cmd.size = msg.getSize();
        cmd.shareable = msg.isShareable();
        cmd.skipIfExisting = msg.isSkipIfExisting();

        httpCall(CREATE_VOLUME_PATH, cmd, CreateEmptyVolumeRsp.class, new ReturnValueCompletion<CreateEmptyVolumeRsp>(msg) {
            @Override
            public void fail(ErrorCode err) {
                reply.setError(err);
                bus.reply(msg, reply);
                completion.done();
            }

            @Override
            public void success(CreateEmptyVolumeRsp ret) {
                bus.reply(msg, reply);
                completion.done();
            }
        });
    }

    private void handle(CephToCephMigrateVolumeSegmentMsg msg) {
        inQueue().name(String.format("ceph-to-ceph-migrate-volume-segment-%s", self.getUuid()))
                .asyncBackup(msg)
                .run(chain -> cephToCephMigrateVolumeSegment(msg, new NoErrorCompletion(chain) {
                    @Override
                    public void done() {
                        chain.next();
                    }
                }));
    }

    private void cephToCephMigrateVolumeSegment(CephToCephMigrateVolumeSegmentMsg msg, final NoErrorCompletion completion) {
        final CephToCephMigrateVolumeSegmentCmd cmd = new CephToCephMigrateVolumeSegmentCmd();
        cmd.setParentUuid(msg.getParentUuid());
        cmd.setResourceUuid(msg.getResourceUuid());
        cmd.setSrcInstallPath(msg.getSrcInstallPath());
        cmd.setDstInstallPath(msg.getDstInstallPath());

        MonMigrateIpInfo dstMonMigrateIpInfo = new MonMigrateIpInfo(msg.getDstPrimaryStorageUuid());
        cmd.dstMonCandidates = dstMonMigrateIpInfo.getCandidates();
        if (cmd.dstMonCandidates.isEmpty()) {
            CephToCephMigrateVolumeSegmentReply reply = new CephToCephMigrateVolumeSegmentReply();
            reply.setError(operr(ORG_ZSTACK_STORAGE_CEPH_PRIMARY_10006,
                    "all ceph mons of primary storage[uuid:%s] are not in Connected state", msg.getDstPrimaryStorageUuid()));
            bus.reply(msg, reply);
            completion.done();
            return;
        }
        MigrationMonCandidate first = cmd.dstMonCandidates.get(0);
        cmd.setDstMonHostname(first.ip);
        cmd.setDstMonSshUsername(first.sshUsername);
        cmd.setDstMonSshPassword(first.sshPassword);
        cmd.setDstMonSshPort(first.sshPort);

        final MonMigrateIpInfo srcMonMigrateIpInfo = new MonMigrateIpInfo(msg.getPrimaryStorageUuid());
        List<String> srcMonsWithMigrateIp = new ArrayList<>();
        if (!srcMonMigrateIpInfo.monMigrateIpMap.isEmpty()) {
            srcMonsWithMigrateIp.addAll(srcMonMigrateIpInfo.monMigrateIpMap.keySet());
        }
        Comparator<CephPrimaryStorageMonVO> containFirst = Comparator.comparing(mon -> !srcMonsWithMigrateIp.contains(mon.getUuid()));

        final String apiId = ThreadContext.get(Constants.THREAD_CONTEXT_API);
        final CephToCephMigrateVolumeSegmentReply reply = new CephToCephMigrateVolumeSegmentReply();
        new HttpCaller<>(CEPH_TO_CEPH_MIGRATE_VOLUME_SEGMENT_PATH, cmd, StorageMigrationRsp.class, new ReturnValueCompletion<StorageMigrationRsp>(msg) {
            @Override
            public void success(StorageMigrationRsp returnValue) {
                bus.reply(msg, reply);
                completion.done();
            }

            @Override
            public void fail(ErrorCode errorCode) {
                reply.setError(errorCode);
                bus.reply(msg, reply);
                completion.done();
            }
        }, TimeUnit.MILLISECONDS, msg.getTimeout()).specifyOrder(apiId).specifyOrder(containFirst).call();
    }

    static class MonMigrateIpInfo {
        private final Map<String, CephPrimaryStorageMonVO> monMap;

        private final Map<String, List<String>> monMigrateIpMap = new LinkedHashMap<>();

        public MonMigrateIpInfo(String psUuid) {
            CephPrimaryStorageVO psVO = Q.New(CephPrimaryStorageVO.class)
                    .eq(CephPrimaryStorageVO_.uuid, psUuid).find();
            List<CephPrimaryStorageMonVO> monVOS = new ArrayList<>(psVO.getMons());
            monVOS.removeIf(mon -> mon.getStatus() != MonStatus.Connected);
            Collections.shuffle(monVOS);
            this.monMap = monVOS.stream().collect(
                    Collectors.toMap(CephPrimaryStorageMonVO::getUuid, mon -> mon, (a, b) -> a, LinkedHashMap::new));

            String migrateCidr = PrimaryStorageSystemTags.PRIMARY_STORAGE_MIGRATE_NETWORK_CIDR
                    .getTokenByResourceUuid(psUuid, PrimaryStorageSystemTags.PRIMARY_STORAGE_MIGRATE_NETWORK_CIDR_TOKEN);
            if (migrateCidr == null) {
                return;
            }

            for (CephPrimaryStorageMonVO mon : monVOS) {
                List<String> ips = new ArrayList<>();
                ips.add(mon.getHostname());
                final String extraIps = CephMonSystemTags.EXTRA_IPS
                        .getTokenByResourceUuid(mon.getUuid(), CephMonSystemTags.EXTRA_IPS_TOKEN);
                Optional.ofNullable(extraIps).ifPresent(it -> ips.addAll(Arrays.asList(it.split(","))));
                List<String> cidrIps = NetworkUtils.filterIpsInCidr(ips, migrateCidr);
                if (!cidrIps.isEmpty()) {
                    monMigrateIpMap.put(mon.getUuid(), cidrIps);
                }
            }
        }

        public List<MigrationMonCandidate> getCandidates() {
            Map<String, MigrationMonCandidate> candidates = new LinkedHashMap<>();
            if (!monMigrateIpMap.isEmpty()) {
                monMigrateIpMap.forEach((uuid, ips) -> ips.forEach(ip ->
                        addCandidate(candidates, monMap.get(uuid), ip, "migration")));
            } else {
                monMap.values().forEach(mon -> addCandidate(candidates, mon, mon.getMonAddr(), "monAddr"));
                monMap.values().forEach(mon -> addCandidate(candidates, mon, mon.getHostname(), "hostname"));
            }
            return new ArrayList<>(candidates.values());
        }

        private void addCandidate(Map<String, MigrationMonCandidate> candidates, CephPrimaryStorageMonVO mon,
                                  String ip, String networkType) {
            if (StringUtils.isNotBlank(ip)) {
                candidates.putIfAbsent(ip + ":" + mon.getSshPort(), new MigrationMonCandidate(mon, ip, networkType));
            }
        }
    }

    private void handle(GetVolumeSnapshotInfoMsg msg) {
        final GetVolumeSnapInfosCmd cmd = new GetVolumeSnapInfosCmd();
        cmd.setVolumePath(msg.getVolumePath());

        final GetVolumeSnapshotInfoReply reply = new GetVolumeSnapshotInfoReply();
        httpCall(GET_VOLUME_SNAPINFOS_PATH, cmd, GetVolumeSnapInfosRsp.class, new ReturnValueCompletion<GetVolumeSnapInfosRsp>(msg) {
            @Override
            public void success(GetVolumeSnapInfosRsp returnValue) {
                reply.setSnapInfos(returnValue.getSnapInfos());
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
    public void handle(AskInstallPathForNewSnapshotMsg msg) {
        AskInstallPathForNewSnapshotReply reply = new AskInstallPathForNewSnapshotReply();
        bus.reply(msg, reply);
    }

    @Override
    protected void handle(GetPrimaryStorageResourceLocationMsg msg) {
        bus.reply(msg, new GetPrimaryStorageResourceLocationReply());
    }

    @Override
    protected void handle(GetVolumeSnapshotSizeOnPrimaryStorageMsg msg) {
        inQueue().name(String.format("get-volume-snapshot-size-on-primarystorage-%s", self.getUuid()))
                .asyncBackup(msg)
                .run(chain -> getVolumeSnapshotSizeOnPrimaryStorage(msg, new NoErrorCompletion(chain) {
                    @Override
                    public void done() {
                        chain.next();
                    }
                }));
    }

    protected void getVolumeSnapshotSizeOnPrimaryStorage(GetVolumeSnapshotSizeOnPrimaryStorageMsg msg, final NoErrorCompletion completion) {
        GetVolumeSnapshotSizeOnPrimaryStorageReply reply = new GetVolumeSnapshotSizeOnPrimaryStorageReply();
        VolumeSnapshotVO snapshotVO = dbf.findByUuid(msg.getSnapshotUuid(), VolumeSnapshotVO.class);

        String installPath = snapshotVO.getPrimaryStorageInstallPath();
        GetVolumeSnapshotSizeCmd cmd = new GetVolumeSnapshotSizeCmd();
        cmd.fsId = getSelf().getFsid();
        cmd.uuid = self.getUuid();
        cmd.volumeSnapshotUuid = snapshotVO.getUuid();
        cmd.installPath = installPath;

        httpCall(GET_VOLUME_SNAPSHOT_SIZE_PATH, cmd, GetVolumeSnapshotSizeRsp.class, new ReturnValueCompletion<GetVolumeSnapshotSizeRsp>(msg) {
            @Override
            public void success(GetVolumeSnapshotSizeRsp rsp) {
                reply.setActualSize(rsp.actualSize);
                reply.setSize(rsp.size);
                bus.reply(msg, reply);
                completion.done();
            }

            @Override
            public void fail(ErrorCode errorCode) {
                reply.setError(errorCode);
                bus.reply(msg, reply);
                completion.done();
            }
        });
    }

    @Override
    protected void handle(CheckVolumeSnapshotOperationOnPrimaryStorageMsg msg) {
        bus.reply(msg, new CheckVolumeSnapshotOperationOnPrimaryStorageReply());
    }

    protected void handle(GetVolumeWatchersMsg msg) {
        GetVolumeWatchersReply reply = new GetVolumeWatchersReply();

        String installPath = Q.New(VolumeVO.class)
                .eq(VolumeVO_.uuid, msg.getVolumeUuid())
                .select(VolumeVO_.installPath)
                .findValue();

        // volume might be recovering
        try {
            final String query = new URI(installPath).getQuery();
            if (query != null) {
                installPath = StringUtils.removeEnd(installPath, '?' + query);
            }
        } catch (URISyntaxException ignored) {
        }

        GetVolumeWatchersCmd cmd = new GetVolumeWatchersCmd();
        cmd.volumePath = installPath;

        new HttpCaller<>(GET_IMAGE_WATCHERS_PATH, cmd, GetVolumeWatchersRsp.class, new ReturnValueCompletion<GetVolumeWatchersRsp>(msg) {
            @Override
            public void success(GetVolumeWatchersRsp returnValue) {
                reply.setWatchers(returnValue.watchers);
                bus.reply(msg, reply);
            }

            @Override
            public void fail(ErrorCode errorCode) {
                reply.setError(errorCode);
                bus.reply(msg, reply);
            }
        }).setAvoidMonUuids(msg.getAvoidCephMonUuids()).tryNext().call();
    }

    protected void handle(GetVolumeBackingChainFromPrimaryStorageMsg msg) {
        GetVolumeBackingChainFromPrimaryStorageReply reply = new GetVolumeBackingChainFromPrimaryStorageReply();
        new While<>(msg.getRootInstallPaths()).each((installPath, compl) -> {
            GetBackingChainCmd cmd = new GetBackingChainCmd();
            cmd.volumePath = installPath;
            new HttpCaller<>(GET_BACKING_CHAIN_PATH, cmd, GetBackingChainRsp.class, new ReturnValueCompletion<GetBackingChainRsp>(msg) {
                @Override
                public void success(GetBackingChainRsp rsp) {
                    if (CollectionUtils.isEmpty(rsp.backingChain)) {
                        reply.putBackingChainInstallPath(installPath, Collections.emptyList());
                        reply.putBackingChainSize(installPath, 0L);
                    } else {
                        reply.putBackingChainInstallPath(installPath, rsp.backingChain.stream()
                                .map(it -> makeCephPath(it)).collect(Collectors.toList()));
                        reply.putBackingChainSize(installPath, rsp.totalSize);
                    }

                    compl.done();
                }

                @Override
                public void fail(ErrorCode errorCode) {
                    compl.addError(errorCode);
                    compl.done();
                }
            }).call();
        }).run(new WhileDoneCompletion(msg) {
            @Override
            public void done(ErrorCodeList errorCodeList) {
                if (!errorCodeList.getCauses().isEmpty()) {
                    reply.setError(errorCodeList.getCauses().get(0));
                }

                bus.reply(msg, reply);
            }
        });
    }

    @Override
    protected void handle(DeleteVolumeChainOnPrimaryStorageMsg msg) {
        DeleteVolumeChainOnPrimaryStorageReply reply = new DeleteVolumeChainOnPrimaryStorageReply();
        DeleteVolumeChainCmd cmd = new DeleteVolumeChainCmd();
        cmd.installPaths = msg.getInstallPaths();
        new HttpCaller<>(DELETE_VOLUME_CHAIN_PATH, cmd, DeleteVolumeChainRsp.class, new ReturnValueCompletion<DeleteVolumeChainRsp>(msg) {
            private void submitGcForUndeletedInstallPaths(List<String> undeletedInstallPaths) {
                CephDeleteVolumeChainGC volumeChainGC = new CephDeleteVolumeChainGC();
                volumeChainGC.primaryStorageUuid = self.getUuid();
                volumeChainGC.installPaths = undeletedInstallPaths;
                volumeChainGC.NAME = String.format("gc-ceph-%s-volume-chain-%s", self.getUuid(), msg.getChainTop());
                volumeChainGC.chainTop = msg.getChainTop();
                volumeChainGC.deduplicateSubmit(CephGlobalConfig.GC_INTERVAL.value(Long.class), TimeUnit.SECONDS);
                logger.debug(String.format("unable to delete installPaths %s, now add GC to delete", undeletedInstallPaths));
            }

            @Override
            public void success(DeleteVolumeChainRsp rsp) {
                if (CollectionUtils.isEmpty(rsp.undeletedInstallPaths)) {
                    bus.reply(msg, reply);
                    return;
                }
                submitGcForUndeletedInstallPaths(rsp.undeletedInstallPaths);
                reply.setUndeletedInstallPaths(rsp.undeletedInstallPaths);
                bus.reply(msg, reply);
            }

            @Override
            public void fail(ErrorCode errorCode) {
                submitGcForUndeletedInstallPaths(cmd.installPaths);
                reply.setError(errorCode);
                bus.reply(msg, reply);
            }
        }).call();
    }

    private void handle(GetPrimaryStorageUsageReportMsg msg) {
        GetPrimaryStorageUsedPhysicalCapacityForecastReply reply = new GetPrimaryStorageUsedPhysicalCapacityForecastReply();
        List<CephPrimaryStoragePoolVO> poolVOs = Q.New(CephPrimaryStoragePoolVO.class)
                .in(CephPrimaryStoragePoolVO_.uuid, getPoolUuidsFromPoolUris(msg.getUris())).list();

        Map<String, UsageReport> osdUsageReport = poolUsageCollector
                .getUsageReportByResourceUuids(poolVOs.stream().map(vo -> vo.getOsdGroup().getUuid()).collect(Collectors.toList()));

        Map<String, UsageReport> poolUsageReport = new HashMap<>();
        poolVOs.forEach(poolVO -> poolUsageReport.put(poolVO.getUuid(), osdUsageReport.get(poolVO.getOsdGroup().getUuid())));

        reply.setUsageReportMap(poolUsageReport);
        bus.reply(msg, reply);
    }

    @Override
    protected void handle(GetOwningVolumePathFromInternalSnapshotMsg msg) {
        GetOwningVolumePathFromInternalSnapshotReply reply = new GetOwningVolumePathFromInternalSnapshotReply();
        if (msg.getSnapshotPaths() != null) {
            for (String snapshotPath : msg.getSnapshotPaths()) {
                reply.putOwningVolumePath(snapshotPath, getVolumePathFromSnapshot(snapshotPath));
            }
        }

        bus.reply(msg, reply);
    }

    protected void handle(CleanUpStorageTrashOnPrimaryStorageMsg msg) {
        CleanUpStorageTrashOnPrimaryStorageReply reply = new CleanUpStorageTrashOnPrimaryStorageReply();
        thdf.singleFlightSubmit(new SingleFlightTask(msg)
            .setSyncSignature("cleanup-ceph-trash-for-ps-" + msg.getPrimaryStorageUuid())
            .run(completion ->
                cleanUpStorageTrash(new ReturnValueCompletion<Map>(completion) {
                    @Override
                    public void success(Map result) {
                        completion.success(result);
                    }

                    @Override
                    public void fail(ErrorCode errorCode) {
                        completion.fail(errorCode);
                    }
                }, msg.isForce())
            ).done(result -> {
                if (result.isSuccess()) {
                    reply.setResult((Map) result.getResult());
                    bus.reply(msg, reply);
                } else {
                    reply.setError(result.getErrorCode());
                    bus.reply(msg, reply);
                }
            }));
    }

    private void cleanUpStorageTrash(ReturnValueCompletion<Map> completion, boolean force) {
        List<String> pools = Q.New(CephPrimaryStoragePoolVO.class)
                .eq(CephPrimaryStoragePoolVO_.primaryStorageUuid, self.getUuid())
                .select(CephPrimaryStoragePoolVO_.poolName)
                .listValues();
        CleanTrashCmd cmd = new CleanTrashCmd();
        cmd.pools = pools;
        cmd.force = force;
        new HttpCaller<>(CLAEN_TRASH_PATH, cmd, CleanTrashRsp.class, new ReturnValueCompletion<CleanTrashRsp>(completion) {
            @Override
            public void success(CleanTrashRsp rsp) {
                completion.success(rsp.pool2TrashResult);
            }

            @Override
            public void fail(ErrorCode errorCode) {
                completion.fail(errorCode);
            }
        }).call();
    }

    private List<String> getPoolUuidsFromPoolUris(List<String> poolUris) {
        return poolUris.stream().map(uri -> uri.replace("ceph://", "")).collect(Collectors.toList());
    }

    protected String makeVolumeInstallPathByTargetPool(String volUuid, String targetPoolName) {
        return String.format("ceph://%s/%s", targetPoolName, volUuid);
    }

    private String makeCephPath(String originPath) {
        if (originPath.startsWith("ceph://")) {
            return originPath;
        }

        return String.format("ceph://%s", originPath);
    }

    private static String getVolumePathFromSnapshot(String snapshotPath) {
        return snapshotPath.split("@")[0];
    }

    public String getTargetPoolNameFromAllocatedUrl(String allocatedUrl) {
        if (allocatedUrl == null) {
            throw new OperationFailureException(operr(ORG_ZSTACK_STORAGE_CEPH_PRIMARY_10032, "allocated url not found"));
        }


        if (!allocatedUrl.startsWith("ceph://")) {
            throw new OperationFailureException(operr(ORG_ZSTACK_STORAGE_CEPH_PRIMARY_10033, "invalid allocated url:%s", allocatedUrl));
        }

        String path = allocatedUrl.replaceFirst("ceph://", "");
        return path.substring(0, path.lastIndexOf("/"));
    }

    private String makeResetImageRootVolumeInstallPath(String volUuid, String targetPoolName) {
        return String.format("ceph://%s/reset-image-%s-%s",
                targetPoolName,
                volUuid,
                System.currentTimeMillis());
    }

    private String getDefaultImageCachePoolName() {
        return CephSystemTags.DEFAULT_CEPH_PRIMARY_STORAGE_IMAGE_CACHE_POOL.getTokenByResourceUuid(self.getUuid(), CephSystemTags.DEFAULT_CEPH_PRIMARY_STORAGE_IMAGE_CACHE_POOL_TOKEN);
    }

    private String getDefaultDataVolumePoolName() {
        return CephSystemTags.DEFAULT_CEPH_PRIMARY_STORAGE_DATA_VOLUME_POOL.getTokenByResourceUuid(self.getUuid(), CephSystemTags.DEFAULT_CEPH_PRIMARY_STORAGE_DATA_VOLUME_POOL_TOKEN);
    }

    private String getDefaultRootVolumePoolName() {
        return CephSystemTags.DEFAULT_CEPH_PRIMARY_STORAGE_ROOT_VOLUME_POOL.getTokenByResourceUuid(self.getUuid(), CephSystemTags.DEFAULT_CEPH_PRIMARY_STORAGE_ROOT_VOLUME_POOL_TOKEN);
    }
}
