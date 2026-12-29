package org.zstack.kvm;

import okhttp3.Response;

import org.apache.commons.lang.StringUtils;
import org.apache.maven.artifact.versioning.ComparableVersion;
import org.apache.logging.log4j.util.Strings;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.client.RestClientException;
import org.springframework.web.util.UriComponentsBuilder;
import org.zstack.compute.cluster.ClusterGlobalConfig;
import org.zstack.compute.cluster.arch.ClusterResourceConfigInitializer;
import org.zstack.compute.host.*;
import org.zstack.compute.vm.*;
import org.zstack.core.timeout.TimeHelper;
import org.zstack.header.core.*;
import org.zstack.header.vm.devices.VirtualDeviceInfo;
import org.zstack.header.vm.devices.VmInstanceDeviceManager;
import org.zstack.core.CoreGlobalProperty;
import org.zstack.core.ManagedComponentEndpoint;
import org.zstack.core.MessageCommandRecorder;
import org.zstack.core.Platform;
import org.zstack.core.agent.AgentConstant;
import org.zstack.core.ansible.*;
import org.zstack.core.asyncbatch.While;
import org.zstack.core.cloudbus.CloudBusCallBack;
import org.zstack.core.cloudbus.CloudBusGlobalProperty;
import org.zstack.core.cloudbus.ResourceDestinationMaker;
import org.zstack.core.componentloader.PluginRegistry;
import org.zstack.core.config.GlobalConfigFacade;
import org.zstack.core.config.GuestOsHelper;
import org.zstack.core.config.schema.GuestOsCharacter;
import org.zstack.core.db.Q;
import org.zstack.kvm.xmlhook.XmlHookVmInstanceRefVO;
import org.zstack.kvm.xmlhook.XmlHookVmInstanceRefVO_;
import org.zstack.core.db.SQL;
import org.zstack.core.db.SQLBatch;
import org.zstack.core.db.SimpleQuery;
import org.zstack.core.db.SimpleQuery.Op;
import org.zstack.core.jsonlabel.JsonLabel;
import org.zstack.core.thread.*;
import org.zstack.core.timeout.ApiTimeoutManager;
import org.zstack.core.timeout.ApiTimeoutManagerImpl;
import org.zstack.core.timeout.TimeHelper;
import org.zstack.core.upgrade.UpgradeChecker;
import org.zstack.core.upgrade.UpgradeGlobalConfig;
import org.zstack.core.workflow.FlowChainBuilder;
import org.zstack.core.workflow.ShareFlow;
import org.zstack.core.workflow.SimpleFlowChain;
import org.zstack.header.Constants;
import org.zstack.header.longjob.LongJobConstants;
import org.zstack.header.allocator.DesignatedAllocateHostMsg;
import org.zstack.header.allocator.HostAllocatorConstant;
import org.zstack.header.allocator.ReturnHostCapacityMsg;
import org.zstack.header.cluster.ClusterInventory;
import org.zstack.header.cluster.ClusterVO;
import org.zstack.header.cluster.ReportHostCapacityMessage;
import org.zstack.header.core.*;
import org.zstack.header.core.progress.ChainInfo;
import org.zstack.header.core.progress.TaskInfo;
import org.zstack.header.core.progress.TaskProgressRange;
import org.zstack.header.core.workflow.*;
import org.zstack.header.errorcode.ErrorCode;
import org.zstack.header.errorcode.ErrorCodeList;
import org.zstack.header.errorcode.ErrorableValue;
import org.zstack.header.errorcode.OperationFailureException;
import org.zstack.header.errorcode.SysErrors;
import org.zstack.header.exception.CloudRuntimeException;
import org.zstack.header.host.*;
import org.zstack.header.host.MigrateVmOnHypervisorMsg.StorageMigrationPolicy;
import org.zstack.header.image.*;
import org.zstack.header.secret.SecretHostDefineMsg;
import org.zstack.header.secret.SecretHostDefineReply;
import org.zstack.header.secret.SecretHostDeleteMsg;
import org.zstack.header.secret.SecretHostDeleteReply;
import org.zstack.header.secret.SecretHostGetMsg;
import org.zstack.header.secret.SecretHostGetReply;
import org.zstack.header.secret.ResolveVtpmLibvirtSecretOnHypervisorMsg;
import org.zstack.header.secret.ResolveVtpmLibvirtSecretOnHypervisorReply;
import org.zstack.header.message.APIMessage;
import org.zstack.header.message.Message;
import org.zstack.header.message.MessageReply;
import org.zstack.header.message.NeedReplyMessage;
import org.zstack.header.network.l2.*;
import org.zstack.header.os.OSArchitecture;
import org.zstack.header.physicalserver.PhysicalServerResourceAssignmentConfig;
import org.zstack.header.physicalserver.ResourceConsumerHandle;
import org.zstack.header.physicalserver.RoleServiceManifest;
import org.zstack.header.network.l3.L3NetworkInventory;
import org.zstack.header.network.l3.L3NetworkVO;
import org.zstack.header.rest.JsonAsyncRESTCallback;
import org.zstack.header.rest.RESTFacade;
import org.zstack.header.storage.primary.*;
import org.zstack.header.storage.snapshot.*;
import org.zstack.header.tag.SystemTagInventory;
import org.zstack.header.vm.*;
import org.zstack.header.vm.devices.DeviceAddress;
import org.zstack.header.vm.devices.VirtualDeviceInfo;
import org.zstack.header.vm.devices.VmInstanceDeviceManager;
import org.zstack.header.volume.*;
import org.zstack.identity.AccountManager;
import org.zstack.kvm.KVMAgentCommands.*;
import org.zstack.kvm.KVMConstant.KvmVmState;
import org.zstack.kvm.hypervisor.KvmHypervisorInfoHelper;
import org.zstack.kvm.hypervisor.KvmHypervisorInfoManager;
import org.zstack.kvm.memory.MemoryLifecycleHooks;
import org.zstack.network.l3.NetworkGlobalProperty;
import org.zstack.resourceconfig.ResourceConfig;
import org.zstack.resourceconfig.ResourceConfigFacade;
import org.zstack.resourceconfig.ResourceConfigVO;
import org.zstack.resourceconfig.ResourceConfigVO_;
import org.zstack.tag.PatternedSystemTag;
import org.zstack.tag.SystemTag;
import org.zstack.tag.SystemTagCreator;
import org.zstack.tag.TagManager;
import org.zstack.utils.*;
import org.zstack.utils.data.SizeUnit;
import org.zstack.utils.gson.JSONObjectUtil;
import org.zstack.utils.logging.CLogger;
import org.zstack.utils.message.OperationChecker;
import org.zstack.utils.network.IPv6NetworkUtils;
import org.zstack.utils.network.NetworkUtils;
import org.zstack.utils.path.PathUtil;
import org.zstack.utils.ssh.Ssh;
import org.zstack.utils.ssh.SshException;
import org.zstack.utils.ssh.SshResult;
import org.zstack.utils.ssh.SshShell;
import org.zstack.utils.tester.ZTester;

import javax.persistence.TypedQuery;
import java.io.IOException;
import java.net.InetAddress;
import java.net.URI;
import java.net.URISyntaxException;
import java.net.UnknownHostException;
import java.util.*;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Consumer;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

import static org.zstack.core.Platform.*;
import static org.zstack.core.progress.ProgressReportService.*;
import static org.zstack.header.host.GetVirtualizerInfoReply.VmVirtualizerInfo;
import static org.zstack.kvm.KvmHostUpdateOsExtensionPoint.UPDATE_OS_RSP;
import static org.zstack.kvm.KVMSystemTags.KVM_EPT_TOKEN;
import static org.zstack.kvm.KVMSystemTags.KVM_NESTED_TOKEN;
import static org.zstack.utils.CollectionDSL.e;
import static org.zstack.utils.CollectionDSL.map;
import static org.zstack.utils.clouderrorcode.CloudOperationsErrorCode.*;

public class KVMHost extends HostBase implements Host {
    private static final CLogger logger = Utils.getLogger(KVMHost.class);
    private static final ZTester tester = Utils.getTester();
    private static final String EXTRA_IP_SEPARATOR = ",";
    private static final String MANAGEMENT_NODE_CALLBACK_CHECK_COMMAND =
            "curl --connect-timeout 10 --max-time 15 %s"
                    + "|| wget --spider -q --connect-timeout=10 --read-timeout=10 --tries=1 %s"
                    + "|| test $? -eq 8";
    protected static OperationChecker allowedOperations = new OperationChecker(true);
    protected static OperationChecker skipOperations = new OperationChecker(true);
    private static final Pattern NUMERIC_VERSION_TOKEN = Pattern.compile("\\d+(?:\\.\\d+)*");

    private static boolean isIothreadVqMappingSupported(String architecture, String qemuKvmPackageVersion, String libvirtPackageVersion) {
        return versionAtLeast(qemuKvmPackageVersion, minQemuKvmIothreadVqMappingPackageVersion(architecture))
                && versionAtLeast(libvirtPackageVersion, minLibvirtIothreadVqMappingPackageVersion(architecture));
    }

    private static String minQemuKvmIothreadVqMappingPackageVersion(String architecture) {
        if (CpuArchitecture.x86_64.name().equals(architecture)) {
            return KVMConstant.MIN_X86_64_QEMU_KVM_IOTHREAD_VQ_MAPPING_PACKAGE_VERSION;
        } else if (CpuArchitecture.aarch64.name().equals(architecture)) {
            return KVMConstant.MIN_AARCH64_QEMU_KVM_IOTHREAD_VQ_MAPPING_PACKAGE_VERSION;
        }
        return null;
    }

    private static String minLibvirtIothreadVqMappingPackageVersion(String architecture) {
        if (CpuArchitecture.x86_64.name().equals(architecture)) {
            return KVMConstant.MIN_X86_64_LIBVIRT_IOTHREAD_VQ_MAPPING_PACKAGE_VERSION;
        } else if (CpuArchitecture.aarch64.name().equals(architecture)) {
            return KVMConstant.MIN_AARCH64_LIBVIRT_IOTHREAD_VQ_MAPPING_PACKAGE_VERSION;
        }
        return null;
    }

    private static boolean versionAtLeast(String current, String required) {
        if (StringUtils.isBlank(required)) {
            return false;
        }

        String normalized = normalizePackageVersion(current);
        if (normalized == null) {
            return false;
        }

        return new ComparableVersion(normalized).compareTo(new ComparableVersion(required)) >= 0;
    }

    private static String normalizePackageVersion(String version) {
        if (StringUtils.isBlank(version)) {
            return null;
        }

        String normalized = Arrays.stream(version.trim().split("\\s+")[0].split("-"))
                .map(KVMHost::numericPrefix)
                .filter(StringUtils::isNotBlank)
                .collect(Collectors.joining("-"));
        return StringUtils.isBlank(normalized) ? null : normalized;
    }

    private static String numericPrefix(String versionSegment) {
        Matcher matcher = NUMERIC_VERSION_TOKEN.matcher(versionSegment);
        return matcher.lookingAt() ? matcher.group() : null;
    }

    public static Set<String> parseSanIps(String sanOutput) {
        Set<String> sanIps = new HashSet<>();
        if (sanOutput == null || sanOutput.isEmpty()) {
            return sanIps;
        }
        for (String line : sanOutput.split(",|\n")) {
            String trimmed = line.trim();
            if (trimmed.startsWith("IP Address:")) {
                sanIps.add(trimmed.substring("IP Address:".length()).trim());
            }
        }
        return sanIps;
    }

    @Autowired
    @Qualifier("KVMHostFactory")
    protected KVMHostFactory factory;
    @Autowired
    private RESTFacade restf;
    @Autowired
    private KVMExtensionEmitter extEmitter;
    @Autowired
    private org.zstack.kvm.memory.MemoryLifecycleHooks memoryLifecycleHooks;
    @Autowired
    private TagManager tagmgr;
    @Autowired
    private ApiTimeoutManager timeoutManager;
    @Autowired
    private PluginRegistry pluginRegistry;
    @Autowired
    private ThreadFacade thdf;
    @Autowired
    private AnsibleFacade asf;
    @Autowired
    private ResourceConfigFacade rcf;
    @Autowired
    private GlobalConfigFacade gcf;
    @Autowired
    private DeviceBootOrderOperator deviceBootOrderOperator;
    @Autowired
    private VmNicManager nicManager;
    @Autowired
    private ClusterResourceConfigInitializer crci;
    @Autowired
    private VmInstanceDeviceManager vidm;
    @Autowired
    private KvmHypervisorInfoManager hypervisorManager;
    @Autowired
    private KvmHostIpmiPowerExecutor kvmHostIpmiPowerExecutor;
    @Autowired
    private TimeHelper timeHelper;
    @Autowired
    private AccountManager accountMgr;
    @Autowired
    private UpgradeChecker upgradeChecker;
    @Autowired
    private ResourceDestinationMaker destMaker;

    private KVMHostContext context;

    // ///////////////////// REST URL //////////////////////////
    private String baseUrl;
    private String connectPath;
    private String pingPath;
    private String updateHostConfigurationPath;
    private String checkPhysicalNetworkInterfacePath;
    private String startVmPath;
    private String stopVmPath;
    private String pauseVmPath;
    private String resumeVmPath;
    private String rebootVmPath;
    private String destroyVmPath;
    private String attachDataVolumePath;
    private String detachDataVolumePath;
    private String echoPath;
    private String attachNicPath;
    private String detachNicPath;
    private String changeNicStatePath;
    private String migrateVmPath;
    private String getCpuXmlPath;
    private String compareCpuFunctionPath;
    private String snapshotPath;
    private String checkSnapshotPath;
    private String mergeSnapshotPath;
    private String hostFactPath;
    private String hostCheckFilePath;
    private String attachIsoPath;
    private String detachIsoPath;
    private String updateNicPath;
    private String checkVmStatePath;
    private String getConsolePortPath;
    private String onlineIncreaseCpuPath;
    private String onlineIncreaseMemPath;
    private String deleteConsoleFirewall;
    private String updateHostOSPath;
    private String updateDependencyPath;
    private String shutdownHost;
    private String rebootHost;
    private String updateVmPriorityPath;
    private String updateSpiceChannelConfigPath;
    private String cancelJob;
    private String getVmFirstBootDevicePath;
    private String getVmDeviceAddressPath;
    private String getVirtualizerInfo;
    private String scanVmPortPath;
    private String getDevCapacityPath;
    private String getBlockDevicesPath;
    private String configPrimaryVmPath;
    private String configSecondaryVmPath;
    private String startColoSyncPath;
    private String registerPrimaryVmHeartbeatPath;
    private String getHostNumaPath;
    private String syncVmDeviceInfo;
    private String attachVolumePath;
    private String detachVolumePath;
    private String vmFstrimPath;
    private String blockCommitPath;
    private String blockPullPath;
    private String agentPackageName = KVMGlobalProperty.AGENT_PACKAGE_NAME;
    private String hostTakeOverFlagPath = KVMGlobalProperty.TAKEVOERFLAGPATH;
    private String readVmHostFilePath;
    private String writeVmHostFilePath;

    public KVMHost(KVMHostVO self, KVMHostContext context) {
        super(self);

        this.context = context;
        baseUrl = context.getBaseUrl();

        UriComponentsBuilder ub = UriComponentsBuilder.fromHttpUrl(baseUrl);
        ub.path(KVMConstant.KVM_CONNECT_PATH);
        connectPath = ub.build().toUriString();

        ub = UriComponentsBuilder.fromHttpUrl(baseUrl);
        ub.path(KVMConstant.KVM_PING_PATH);
        pingPath = ub.build().toUriString();

        ub = UriComponentsBuilder.fromHttpUrl(baseUrl);
        ub.path(KVMConstant.KVM_UPDATE_HOST_CONFIGURATION_PATH);
        updateHostConfigurationPath = ub.build().toUriString();

        ub = UriComponentsBuilder.fromHttpUrl(baseUrl);
        ub.path(KVMConstant.KVM_CHECK_PHYSICAL_NETWORK_INTERFACE_PATH);
        checkPhysicalNetworkInterfacePath = ub.build().toUriString();

        ub = UriComponentsBuilder.fromHttpUrl(baseUrl);
        ub.path(KVMConstant.KVM_START_VM_PATH);
        startVmPath = ub.build().toString();

        ub = UriComponentsBuilder.fromHttpUrl(baseUrl);
        ub.path(KVMConstant.KVM_STOP_VM_PATH);
        stopVmPath = ub.build().toString();

        ub = UriComponentsBuilder.fromHttpUrl(baseUrl);
        ub.path(KVMConstant.KVM_PAUSE_VM_PATH);
        pauseVmPath = ub.build().toString();

        ub = UriComponentsBuilder.fromHttpUrl(baseUrl);
        ub.path(KVMConstant.KVM_RESUME_VM_PATH);
        resumeVmPath = ub.build().toString();

        ub = UriComponentsBuilder.fromHttpUrl(baseUrl);
        ub.path(KVMConstant.KVM_REBOOT_VM_PATH);
        rebootVmPath = ub.build().toString();

        ub = UriComponentsBuilder.fromHttpUrl(baseUrl);
        ub.path(KVMConstant.KVM_DESTROY_VM_PATH);
        destroyVmPath = ub.build().toString();

        ub = UriComponentsBuilder.fromHttpUrl(baseUrl);
        ub.path(KVMConstant.KVM_ATTACH_VOLUME);
        attachDataVolumePath = ub.build().toString();

        ub = UriComponentsBuilder.fromHttpUrl(baseUrl);
        ub.path(KVMConstant.KVM_DETACH_VOLUME);
        detachDataVolumePath = ub.build().toString();

        ub = UriComponentsBuilder.fromHttpUrl(baseUrl);
        ub.path(KVMConstant.KVM_ECHO_PATH);
        echoPath = ub.build().toString();

        ub = UriComponentsBuilder.fromHttpUrl(baseUrl);
        ub.path(KVMConstant.KVM_ATTACH_NIC_PATH);
        attachNicPath = ub.build().toString();

        ub = UriComponentsBuilder.fromHttpUrl(baseUrl);
        ub.path(KVMConstant.KVM_DETACH_NIC_PATH);
        detachNicPath = ub.build().toString();

        ub = UriComponentsBuilder.fromHttpUrl(baseUrl);
        ub.path(KVMConstant.KVM_CHANGE_NIC_STATE_PATH);
        changeNicStatePath = ub.build().toString();

        ub = UriComponentsBuilder.fromHttpUrl(baseUrl);
        ub.path(KVMConstant.KVM_MIGRATE_VM_PATH);
        migrateVmPath = ub.build().toString();

        ub = UriComponentsBuilder.fromHttpUrl(baseUrl);
        ub.path(KVMConstant.KVM_GET_CPU_XML_PATH);
        getCpuXmlPath = ub.build().toString();

        ub = UriComponentsBuilder.fromHttpUrl(baseUrl);
        ub.path(KVMConstant.KVM_COMPARE_CPU_FUNCTION_PATH);
        compareCpuFunctionPath = ub.build().toString();

        ub = UriComponentsBuilder.fromHttpUrl(baseUrl);
        ub.path(KVMConstant.KVM_TAKE_VOLUME_SNAPSHOT_PATH);
        snapshotPath = ub.build().toString();

        ub = UriComponentsBuilder.fromHttpUrl(baseUrl);
        ub.path(KVMConstant.KVM_CHECK_VOLUME_SNAPSHOT_PATH);
        checkSnapshotPath = ub.build().toString();

        ub = UriComponentsBuilder.fromHttpUrl(baseUrl);
        ub.path(KVMConstant.KVM_MERGE_SNAPSHOT_PATH);
        mergeSnapshotPath = ub.build().toString();

        ub = UriComponentsBuilder.fromHttpUrl(baseUrl);
        ub.path(KVMConstant.KVM_HOST_FACT_PATH);
        hostFactPath = ub.build().toString();

        ub = UriComponentsBuilder.fromHttpUrl(baseUrl);
        ub.path(KVMConstant.KVM_HOST_CHECK_FILE_PATH);
        hostCheckFilePath = ub.build().toString();

        ub = UriComponentsBuilder.fromHttpUrl(baseUrl);
        ub.path(KVMConstant.KVM_ATTACH_ISO_PATH);
        attachIsoPath = ub.build().toString();

        ub = UriComponentsBuilder.fromHttpUrl(baseUrl);
        ub.path(KVMConstant.KVM_DETACH_ISO_PATH);
        detachIsoPath = ub.build().toString();

        ub = UriComponentsBuilder.fromHttpUrl(baseUrl);
        ub.path(KVMConstant.KVM_UPDATE_NIC_PATH);
        updateNicPath = ub.build().toString();

        ub = UriComponentsBuilder.fromHttpUrl(baseUrl);
        ub.path(KVMConstant.KVM_VM_CHECK_STATE);
        checkVmStatePath = ub.build().toString();

        ub = UriComponentsBuilder.fromHttpUrl(baseUrl);
        ub.path(KVMConstant.KVM_GET_VNC_PORT_PATH);
        getConsolePortPath = ub.build().toString();

        ub = UriComponentsBuilder.fromHttpUrl(baseUrl);
        ub.path(KVMConstant.KVM_VM_ONLINE_INCREASE_CPU);
        onlineIncreaseCpuPath = ub.build().toString();

        ub = UriComponentsBuilder.fromHttpUrl(baseUrl);
        ub.path(KVMConstant.KVM_VM_ONLINE_INCREASE_MEMORY);
        onlineIncreaseMemPath = ub.build().toString();

        ub = UriComponentsBuilder.fromHttpUrl(baseUrl);
        ub.path(KVMConstant.KVM_DELETE_CONSOLE_FIREWALL_PATH);
        deleteConsoleFirewall = ub.build().toString();

        ub = UriComponentsBuilder.fromHttpUrl(baseUrl);
        ub.path(KVMConstant.KVM_UPDATE_HOST_OS_PATH);
        updateHostOSPath = ub.build().toString();

        ub = UriComponentsBuilder.fromHttpUrl(baseUrl);
        ub.path(KVMConstant.KVM_HOST_UPDATE_DEPENDENCY_PATH);
        updateDependencyPath = ub.build().toString();

        ub = UriComponentsBuilder.fromHttpUrl(baseUrl);
        ub.path(KVMConstant.HOST_SHUTDOWN);
        shutdownHost = ub.build().toString();

        ub = UriComponentsBuilder.fromHttpUrl(baseUrl);
        ub.path(KVMConstant.HOST_REBOOT);
        rebootHost = ub.build().toString();

        ub = UriComponentsBuilder.fromHttpUrl(baseUrl);
        ub.path(KVMConstant.KVM_VM_UPDATE_PRIORITY_PATH);
        updateVmPriorityPath = ub.build().toString();

        ub = UriComponentsBuilder.fromHttpUrl(baseUrl);
        ub.path(KVMConstant.HOST_UPDATE_SPICE_CHANNEL_CONFIG_PATH);
        updateSpiceChannelConfigPath = ub.build().toString();

        ub = UriComponentsBuilder.fromHttpUrl(baseUrl);
        ub.path(AgentConstant.CANCEL_JOB);
        cancelJob = ub.build().toString();

        ub = UriComponentsBuilder.fromHttpUrl(baseUrl);
        ub.path(KVMConstant.KVM_GET_VM_FIRST_BOOT_DEVICE_PATH);
        getVmFirstBootDevicePath = ub.build().toString();

        ub = UriComponentsBuilder.fromHttpUrl(baseUrl);
        ub.path(KVMConstant.GET_VM_DEVICE_ADDRESS_PATH);
        getVmDeviceAddressPath = ub.build().toString();

        ub = UriComponentsBuilder.fromHttpUrl(baseUrl);
        ub.path(KVMConstant.GET_VIRTUALIZER_INFO_PATH);
        getVirtualizerInfo = ub.build().toString();

        ub = UriComponentsBuilder.fromHttpUrl(baseUrl);
        ub.path(KVMConstant.KVM_SCAN_VM_PORT_STATUS);
        scanVmPortPath = ub.build().toString();

        ub = UriComponentsBuilder.fromHttpUrl(baseUrl);
        ub.path(KVMConstant.GET_DEV_CAPACITY);
        getDevCapacityPath = ub.build().toString();

        ub = UriComponentsBuilder.fromHttpUrl(baseUrl);
        ub.path(KVMConstant.KVM_GET_BLOCK_DEVICES_PATH);
        getBlockDevicesPath = ub.build().toString();

        ub = UriComponentsBuilder.fromHttpUrl(baseUrl);
        ub.path(KVMConstant.KVM_CONFIG_PRIMARY_VM_PATH);
        configPrimaryVmPath = ub.build().toString();

        ub = UriComponentsBuilder.fromHttpUrl(baseUrl);
        ub.path(KVMConstant.KVM_CONFIG_SECONDARY_VM_PATH);
        configSecondaryVmPath = ub.build().toString();

        ub = UriComponentsBuilder.fromHttpUrl(baseUrl);
        ub.path(KVMConstant.KVM_START_COLO_SYNC_PATH);
        startColoSyncPath = ub.build().toString();

        ub = UriComponentsBuilder.fromHttpUrl(baseUrl);
        ub.path(KVMConstant.KVM_REGISTER_PRIMARY_VM_HEARTBEAT);
        registerPrimaryVmHeartbeatPath = ub.build().toString();

        ub = UriComponentsBuilder.fromHttpUrl(baseUrl);
        ub.path(KVMConstant.KVM_HOST_NUMA_PATH);
        getHostNumaPath = ub.build().toString();

        ub = UriComponentsBuilder.fromHttpUrl(baseUrl);
        ub.path(KVMConstant.KVM_SYNC_VM_DEVICEINFO_PATH);
        syncVmDeviceInfo = ub.build().toString();

        ub = UriComponentsBuilder.fromHttpUrl(baseUrl);
        ub.path(KVMConstant.KVM_HOST_ATTACH_VOLUME_PATH);
        attachVolumePath = ub.build().toString();

        ub = UriComponentsBuilder.fromHttpUrl(baseUrl);
        ub.path(KVMConstant.KVM_HOST_DETACH_VOLUME_PATH);
        detachVolumePath = ub.build().toString();

        ub = UriComponentsBuilder.fromHttpUrl(baseUrl);
        ub.path(KVMConstant.FSTRIM_VM_PATH);
        vmFstrimPath = ub.build().toString();

        ub = UriComponentsBuilder.fromHttpUrl(baseUrl);
        ub.path(KVMConstant.KVM_BLOCK_COMMIT_VOLUME_PATH);
        blockCommitPath = ub.build().toString();

        ub = UriComponentsBuilder.fromHttpUrl(baseUrl);
        ub.path(KVMConstant.KVM_BLOCK_PULL_VOLUME_PATH);
        blockPullPath = ub.build().toString();

        ub = UriComponentsBuilder.fromHttpUrl(baseUrl);
        ub.path(KVMConstant.READ_VM_HOST_FILE_PATH);
        readVmHostFilePath = ub.build().toString();

        ub = UriComponentsBuilder.fromHttpUrl(baseUrl);
        ub.path(KVMConstant.WRITE_VM_HOST_FILE_PATH);
        writeVmHostFilePath = ub.build().toString();
    }

    static {
        allowedOperations
                .addState(VmInstanceState.Running, AttachVolumeToVmOnHypervisorMsg.class.getName())
                .addState(VmInstanceState.Paused, AttachVolumeToVmOnHypervisorMsg.class.getName());
        skipOperations
                .addState(VmInstanceState.Stopped, AttachVolumeToVmOnHypervisorMsg.class.getName())
                .addState(VmInstanceState.Recovering, AttachVolumeToVmOnHypervisorMsg.class.getName());
    }

    class Http<T> {
        String path;
        AgentCommand cmd;
        Class<T> responseClass;
        String commandStr;
        String commandName;
        long timeout = -1;

        Http<T> timeout(long timeout) {
            this.timeout = timeout;
            return this;
        }

        public Http(String path, String cmd, String commandName, Class<T> rspClz) {
            this.path = path;
            this.commandStr = cmd;
            this.commandName = commandName;
            this.responseClass = rspClz;
        }

        public Http(String path, AgentCommand cmd, Class<T> rspClz) {
            this.path = path;
            this.cmd = cmd;
            this.responseClass = rspClz;
            this.commandName = cmd.getClass().getName();
        }

        void call(ReturnValueCompletion<T> completion) {
            call(null, completion);
        }

        void call(String resourceUuid, ReturnValueCompletion<T> completion) {
            String agentUuid = cmd instanceof MigrateVmCmd && resourceUuid != null ? resourceUuid : self.getUuid();
            ErrorCode errorCode = upgradeChecker.checkAgentHttpParamChanges(agentUuid, commandName, commandStr != null ? commandStr : cmd);
            if (errorCode != null) {
                completion.fail(errorCode);
                return;
            }

            Map<String, String> header = new HashMap<>();
            header.put(Constants.AGENT_HTTP_HEADER_RESOURCE_UUID, resourceUuid == null ? self.getUuid() : resourceUuid);
            runBeforeAsyncJsonPostExts(header);
            if (commandStr != null) {
                long overall = timeoutManager.getTimeout();
                long effectiveTimeout = timeout > 0 ? Math.min(timeout, overall) : overall;
                long agentTimeout = factory.getAgentHttpShortTimeout(URI.create(path).getPath());
                if (agentTimeout > 0) {
                    effectiveTimeout = Math.min(effectiveTimeout, agentTimeout);
                    if (TaskContext.containsTaskContext(ApiTimeoutManagerImpl.TASK_CONTEXT_MESSAGE_DEADLINE)) {
                        long deadline = Long.parseLong((String) TaskContext.getTaskContext()
                                .get(ApiTimeoutManagerImpl.TASK_CONTEXT_MESSAGE_DEADLINE));
                        if (deadline != -1) {
                            effectiveTimeout = Math.min(effectiveTimeout,
                                    Math.max(1L, deadline - System.currentTimeMillis()));
                        }
                    }
                }
                restf.asyncJsonPost(path, commandStr, header, new JsonAsyncRESTCallback<T>(completion) {
                    @Override
                    public void fail(ErrorCode err) {
                        completion.fail(err);
                    }

                    @Override
                    public void success(T ret) {
                        if (dbf.isExist(self.getUuid(), HostVO.class)) {
                            completion.success(ret);
                        } else {
                            completion.fail(operr(ORG_ZSTACK_KVM_10012, "host[uuid:%s] has been deleted", self.getUuid()));
                        }
                    }

                    @Override
                    public Class<T> getReturnClass() {
                        return responseClass;
                    }
                }, TimeUnit.MILLISECONDS, effectiveTimeout);
            } else {
                restf.asyncJsonPost(path, cmd, header, new JsonAsyncRESTCallback<T>(completion) {
                    @Override
                    public void fail(ErrorCode err) {
                        completion.fail(err);
                    }

                    @Override
                    public void success(T ret) {
                        if (dbf.isExist(self.getUuid(), HostVO.class)) {
                            completion.success(ret);
                        } else {
                            completion.fail(operr(ORG_ZSTACK_KVM_10013, "host[uuid:%s] has been deleted", self.getUuid()));
                        }
                    }

                    @Override
                    public Class<T> getReturnClass() {
                        return responseClass;
                    }
                }); // DO NOT pass unit, timeout here, they are null
            }
        }

        void runBeforeAsyncJsonPostExts(Map<String, String> header) {
            if (commandStr == null) {
                commandStr = JSONObjectUtil.toJsonString(cmd);
            }

            if (commandStr == null || commandStr.isEmpty()) {
                logger.warn(String.format("commandStr is empty, path: %s, header: %s", path, header));
                return;
            }

            LinkedHashMap commandMap = JSONObjectUtil.toObject(commandStr, LinkedHashMap.class);
            LinkedHashMap kvmHostAddon = new LinkedHashMap();
            for (KVMBeforeAsyncJsonPostExtensionPoint extp : pluginRegistry.getExtensionList(KVMBeforeAsyncJsonPostExtensionPoint.class)) {
                LinkedHashMap tmpHashMap = extp.kvmBeforeAsyncJsonPostExtensionPoint(path, commandMap, header);

                if (tmpHashMap != null && !tmpHashMap.isEmpty()) {
                    tmpHashMap.keySet().stream().forEachOrdered((key -> {
                        kvmHostAddon.put(key, tmpHashMap.get(key));
                    }));
                }
            }

            commandMap.put(KVMConstant.KVM_HOST_ADDONS, kvmHostAddon);
            commandStr = JSONObjectUtil.toJsonString(commandMap);
        }
    }

    @Override
    protected void handleApiMessage(APIMessage msg) {
        super.handleApiMessage(msg);
    }

    @Override
    protected void handleLocalMessage(Message msg) {
        if (msg instanceof CheckNetworkPhysicalInterfaceMsg) {
            handle((CheckNetworkPhysicalInterfaceMsg) msg);
        } else if (msg instanceof BatchCheckNetworkPhysicalInterfaceMsg) {
            handle((BatchCheckNetworkPhysicalInterfaceMsg) msg);
        } else if (msg instanceof StartVmOnHypervisorMsg) {
            handle((StartVmOnHypervisorMsg) msg);
        } else if (msg instanceof CreateVmOnHypervisorMsg) {
            handle((CreateVmOnHypervisorMsg) msg);
        } else if (msg instanceof UpdateVmOnHypervisorMsg) {
            handle((UpdateVmOnHypervisorMsg) msg);
        } else if (msg instanceof UpdateSpiceChannelConfigMsg) {
            handle((UpdateSpiceChannelConfigMsg) msg);
        } else if (msg instanceof StopVmOnHypervisorMsg) {
            handle((StopVmOnHypervisorMsg) msg);
        } else if (msg instanceof RebootVmOnHypervisorMsg) {
            handle((RebootVmOnHypervisorMsg) msg);
        } else if (msg instanceof DestroyVmOnHypervisorMsg) {
            handle((DestroyVmOnHypervisorMsg) msg);
        } else if (msg instanceof AttachVolumeToVmOnHypervisorMsg) {
            handle((AttachVolumeToVmOnHypervisorMsg) msg);
        } else if (msg instanceof DetachVolumeFromVmOnHypervisorMsg) {
            handle((DetachVolumeFromVmOnHypervisorMsg) msg);
        } else if (msg instanceof VmAttachNicOnHypervisorMsg) {
            handle((VmAttachNicOnHypervisorMsg) msg);
        } else if (msg instanceof VmUpdateNicOnHypervisorMsg) {
            handle((VmUpdateNicOnHypervisorMsg) msg);
        } else if (msg instanceof MigrateVmOnHypervisorMsg) {
            handle((MigrateVmOnHypervisorMsg) msg);
        } else if (msg instanceof GetCpuFunctionXmlOnHostMsg) {
            handle((GetCpuFunctionXmlOnHostMsg) msg);
        } else if (msg instanceof CompareCpuFunctionOnHostMsg) {
            handle((CompareCpuFunctionOnHostMsg) msg);
        } else if (msg instanceof CreateCpuFeaturesHistoryMsg) {
            handle((CreateCpuFeaturesHistoryMsg) msg);
        } else if (msg instanceof TakeSnapshotOnHypervisorMsg) {
            handle((TakeSnapshotOnHypervisorMsg) msg);
        } else if (msg instanceof CheckSnapshotOnHypervisorMsg) {
            handle((CheckSnapshotOnHypervisorMsg) msg);
        } else if (msg instanceof MergeVolumeSnapshotOnKvmMsg) {
            handle((MergeVolumeSnapshotOnKvmMsg) msg);
        } else if (msg instanceof KVMHotPlugVmShmemMsg) {
            handle((KVMHotPlugVmShmemMsg) msg);
        } else if (msg instanceof KVMHotUnplugVmShmemMsg) {
            handle((KVMHotUnplugVmShmemMsg) msg);
        } else if (msg instanceof KVMHostAsyncHttpCallMsg) {
            handle((KVMHostAsyncHttpCallMsg) msg);
        } else if (msg instanceof KVMHostSyncHttpCallMsg) {
            handle((KVMHostSyncHttpCallMsg) msg);
        } else if (msg instanceof DetachNicFromVmOnHypervisorMsg) {
            handle((DetachNicFromVmOnHypervisorMsg) msg);
        } else if (msg instanceof ChangeVmNicStateOnHypervisorMsg) {
            handle((ChangeVmNicStateOnHypervisorMsg) msg);
        } else if (msg instanceof AttachIsoOnHypervisorMsg) {
            handle((AttachIsoOnHypervisorMsg) msg);
        } else if (msg instanceof DetachIsoOnHypervisorMsg) {
            handle((DetachIsoOnHypervisorMsg) msg);
        } else if (msg instanceof CheckVmStateOnHypervisorMsg) {
            handle((CheckVmStateOnHypervisorMsg) msg);
        } else if (msg instanceof UpdateVmPriorityMsg) {
            handle((UpdateVmPriorityMsg) msg);
        } else if (msg instanceof GetVmConsoleAddressFromHostMsg) {
            handle((GetVmConsoleAddressFromHostMsg) msg);
        } else if (msg instanceof KvmRunShellMsg) {
            handle((KvmRunShellMsg) msg);
        } else if (msg instanceof VmDirectlyDestroyOnHypervisorMsg) {
            handle((VmDirectlyDestroyOnHypervisorMsg) msg);
        } else if (msg instanceof IncreaseVmCpuMsg) {
            handle((IncreaseVmCpuMsg) msg);
        } else if (msg instanceof IncreaseVmMemoryMsg) {
            handle((IncreaseVmMemoryMsg) msg);
        } else if (msg instanceof PauseVmOnHypervisorMsg) {
            handle((PauseVmOnHypervisorMsg) msg);
        } else if (msg instanceof ResumeVmOnHypervisorMsg) {
            handle((ResumeVmOnHypervisorMsg) msg);
        } else if (msg instanceof GetKVMHostDownloadCredentialMsg) {
            handle((GetKVMHostDownloadCredentialMsg) msg);
        } else if (msg instanceof ShutdownHostMsg) {
            handle((ShutdownHostMsg) msg);
        } else if (msg instanceof RebootHostMsg) {
            handle((RebootHostMsg) msg);
        } else if (msg instanceof PowerOnHostMsg) {
            handle((PowerOnHostMsg) msg);
        }else if (msg instanceof CancelHostTaskMsg) {
            handle((CancelHostTaskMsg) msg);
        } else if (msg instanceof GetVmFirstBootDeviceOnHypervisorMsg) {
            handle((GetVmFirstBootDeviceOnHypervisorMsg) msg);
        } else if (msg instanceof GetVmDeviceAddressMsg) {
            handle((GetVmDeviceAddressMsg) msg);
        } else if (msg instanceof GetVirtualizerInfoMsg) {
            handle((GetVirtualizerInfoMsg) msg);
        } else if (msg instanceof CheckHostCapacityMsg) {
            handle((CheckHostCapacityMsg) msg);
        } else if (msg instanceof ConfigPrimaryVmMsg) {
            handle((ConfigPrimaryVmMsg) msg);
        } else if (msg instanceof ConfigSecondaryVmMsg) {
            handle((ConfigSecondaryVmMsg) msg);
        } else if (msg instanceof StartColoSyncMsg) {
            handle((StartColoSyncMsg) msg);
        } else if (msg instanceof RegisterColoPrimaryCheckMsg) {
            handle((RegisterColoPrimaryCheckMsg) msg);
        } else if (msg instanceof AllocateHostPortMsg) {
            handle((AllocateHostPortMsg) msg);
        } else if (msg instanceof CheckFileOnHostMsg) {
            handle((CheckFileOnHostMsg) msg);
        } else if (msg instanceof GetHostNumaTopologyMsg) {
            handle((GetHostNumaTopologyMsg) msg);
        } else if (msg instanceof SyncVmDeviceInfoMsg) {
            handle((SyncVmDeviceInfoMsg) msg);
        } else if (msg instanceof AttachDataVolumeToHostMsg) {
            handle((AttachDataVolumeToHostMsg) msg);
        } else if (msg instanceof DetachDataVolumeFromHostMsg) {
            handle((DetachDataVolumeFromHostMsg) msg);
        } else if (msg instanceof GetHostWebSshUrlMsg) {
            handle((GetHostWebSshUrlMsg) msg);
        } else if (msg instanceof GetHostPowerStatusMsg) {
            handle((GetHostPowerStatusMsg) msg);
        } else if (msg instanceof FstrimVmMsg) {
            handle((FstrimVmMsg) msg);
        } else if (msg instanceof CommitVolumeSnapshotOnHypervisorMsg) {
            handle((CommitVolumeSnapshotOnHypervisorMsg) msg);
        } else if (msg instanceof PullVolumeSnapshotOnHypervisorMsg) {
            handle((PullVolumeSnapshotOnHypervisorMsg) msg);
        } else if (msg instanceof TakeVmConsoleScreenshotMsg) {
            handle((TakeVmConsoleScreenshotMsg) msg);
        } else if (msg instanceof RestartKvmAgentMsg) {
            handle((RestartKvmAgentMsg) msg);
        } else if (msg instanceof UpdateVmConsolePasswordOnHypervisorMsg) {
            handle((UpdateVmConsolePasswordOnHypervisorMsg) msg);
        } else if (msg instanceof GetBlockDevicesOnHostMsg) {
            handle((GetBlockDevicesOnHostMsg) msg);
        } else if (msg instanceof SecretHostGetMsg) {
            handle((SecretHostGetMsg) msg);
        } else if (msg instanceof ResolveVtpmLibvirtSecretOnHypervisorMsg) {
            handle((ResolveVtpmLibvirtSecretOnHypervisorMsg) msg);
        } else if (msg instanceof SecretHostDefineMsg) {
            handle((SecretHostDefineMsg) msg);
        } else if (msg instanceof SecretHostDeleteMsg) {
            handle((SecretHostDeleteMsg) msg);
        } else {
            super.handleLocalMessage(msg);
        }
    }

    private void handle(GetBlockDevicesOnHostMsg msg) {
        GetBlockDevicesOnHostReply reply = new GetBlockDevicesOnHostReply();
        KVMAgentCommands.GetBlockDevicesCmd cmd = new KVMAgentCommands.GetBlockDevicesCmd();
        cmd.setIncludeInUse(msg.isIncludeInUse());
        new Http<>(getBlockDevicesPath, cmd, KVMAgentCommands.GetBlockDevicesRsp.class)
                .call(new ReturnValueCompletion<KVMAgentCommands.GetBlockDevicesRsp>(msg) {
            @Override
            public void success(KVMAgentCommands.GetBlockDevicesRsp rsp) {
                if (!rsp.isSuccess()) {
                    reply.setError(operr("operation error, because:%s", rsp.getError()));
                } else {
                    reply.setBlockDevices(rsp.getBlockDevices());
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

    private void handle(RestartKvmAgentMsg msg) {
        RestartKvmAgentReply reply = new RestartKvmAgentReply();
        thdf.singleFlightSubmit(new SingleFlightTask(msg)
                .setSyncSignature(String.format("restart-kvmagent-on-host-%s", msg.getHostUuid()))
                .run(completion -> {
                    if (!destMaker.isManagedByUs(msg.getHostUuid())) {
                        completion.fail(operr(ORG_ZSTACK_KVM_10014, "host %s is not managed by current mn node", msg.getHostUuid()));
                        return;
                    }

                    restartKvmAgentOnHost(msg.isForce(), new Completion(completion) {
                        @Override
                        public void success() {
                            completion.success(null);
                        }

                        @Override
                        public void fail(ErrorCode errorCode) {
                            completion.fail(errorCode);
                        }
                    });
                }).done(result -> {
                    if (!result.isSuccess()) {
                        reply.setError(result.getErrorCode());
                    }
                    bus.reply(msg, reply);
                })
        );
    }

    private void noRunningTaskOnHost(ReturnValueCompletion<Boolean> completion) {
        String syncSignature = Host.buildId(self.getUuid());
        List<String> nodeUuids = destMaker.getAllNodeInfo().stream().map(ResourceDestinationMaker.NodeInfo::getNodeUuid)
                .collect(Collectors.toList());

        AtomicBoolean queueIsEmpty = new AtomicBoolean(true);
        new While<>(nodeUuids).step((mnId, compl) -> {
            GetLocalTaskMsg gmsg = new GetLocalTaskMsg();
            gmsg.setOnlyRunningTask(true);
            gmsg.setSyncSignatures(Collections.singletonList(syncSignature));
            bus.makeServiceIdByManagementNodeId(gmsg, CoreConstant.SERVICE_ID, mnId);
            bus.send(gmsg, new CloudBusCallBack(compl) {
                private String buildTaskInfo(List<? extends TaskInfo> tasks) {
                    return tasks.stream().map(TaskInfo::getContext).collect(Collectors.joining("\n"));
                }

                @Override
                public void run(MessageReply r) {
                    if (!r.isSuccess()) {
                        compl.addError(r.getError());
                        compl.allDone();
                        return;
                    }
                    GetLocalTaskReply gr = r.castReply();
                    ChainInfo chainInfo = gr.getResults().get(syncSignature);
                    if (!chainInfo.getRunningTask().isEmpty()) {
                        logger.debug(String.format("%s tasks exist on the running task of host %s, mnNodeId %s: %s...", chainInfo.getRunningTask().size(),
                                self.getUuid(), mnId, buildTaskInfo(chainInfo.getRunningTask())));
                        queueIsEmpty.set(false);
                        compl.allDone();
                        return;
                    }
                    compl.done();
                }
            });
        }, 2).run(new WhileDoneCompletion(completion) {
            @Override
            public void done(ErrorCodeList errorCodeList) {
                if (!errorCodeList.getCauses().isEmpty()) {
                    completion.fail(errorCodeList);
                    return;
                }
                completion.success(queueIsEmpty.get());
            }
        });
    }

    private void restartKvmAgentOnHost(boolean force, Completion completion) {
        SimpleFlowChain chain = new SimpleFlowChain();
        chain.setChainName("try-restart-kvmagent-on-host-" + self.getUuid());
        chain.then(new Flow() {
            // changing the host connection status to 'Connecting' is to prevent sending HTTP requests to the kvmagent,
            // which needs to be done before checking the host task queue
            String __name__ = "change host state to connecting";

            @Override
            public void run(FlowTrigger trigger, Map data) {
                if (self.getStatus() != HostStatus.Connected) {
                    trigger.fail(operr(ORG_ZSTACK_KVM_10015, "host %s is not connected, skip to restart kvmagent", self.getUuid()));
                    return;
                }
                changeConnectionState(HostStatusEvent.connecting);
                trigger.next();
            }

            @Override
            public void rollback(FlowRollback trigger, Map data) {
                if (self.getStatus() == HostStatus.Connecting) {
                    changeConnectionState(HostStatusEvent.connected);
                }
                trigger.rollback();
            }
        }).then(new NoRollbackFlow() {
            String __name__ = "check if the host task queue is empty";
            @Override
            public boolean skip(Map data) {
                return force;
            }

            @Override
            public void run(FlowTrigger trigger, Map data) {
                noRunningTaskOnHost(new ReturnValueCompletion<Boolean>(trigger) {
                    @Override
                    public void success(Boolean noTask) {
                        if (noTask) {
                            trigger.next();
                        } else {
                            trigger.fail(operr(ORG_ZSTACK_KVM_10016, "running task exists on host %s", self.getUuid()));
                        }
                    }

                    @Override
                    public void fail(ErrorCode errorCode) {
                        trigger.fail(errorCode);
                    }
                });
            }
        }).then(new NoRollbackFlow() {
            String __name__ = "restart kvmagent on host " + self.getUuid();
            @Override
            public boolean skip(Map data) {
                return CoreGlobalProperty.UNIT_TEST_ON;
            }

            @Override
            public void run(FlowTrigger trigger, Map data) {
                SshShell sshShell = Platform.New(() -> new SshShell());
                sshShell.setHostname(getSelf().getManagementIp());
                sshShell.setUsername(getSelf().getUsername());
                sshShell.setPassword(getSelf().getPassword());
                sshShell.setPort(getSelf().getPort());
                SshResult ret = sshShell.runCommandWithPseudoTty("sudo service zstack-kvmagent restart");

                if (ret.isSshFailure() || ret.getReturnCode() != 0) {
                    trigger.fail(operr(ORG_ZSTACK_KVM_10017, ret.getExitErrorMessage()));
                } else {
                    trigger.next();
                }
            }
        }).then(new NoRollbackFlow() {
            String __name__ = "wait for kvmagent to be ready";

            @Override
            public void run(FlowTrigger trigger, Map data) {
                int retryCount = 60;
                While.makeRetryWhile(retryCount).each((currentStep, compl) -> {
                    PingCmd cmd = new PingCmd();
                    cmd.hostUuid = self.getUuid();
                    restf.asyncJsonPost(pingPath, cmd, new JsonAsyncRESTCallback<PingResponse>(compl) {
                        @Override
                        public void fail(ErrorCode err) {
                            try {
                                if (currentStep < retryCount) {
                                    TimeUnit.SECONDS.sleep(1);
                                }
                            } catch (InterruptedException e) {
                                Thread.currentThread().interrupt();
                            } finally {
                                compl.addError(err);
                                compl.done();
                            }
                        }

                        @Override
                        public void success(PingResponse ret) {
                            compl.allDone();
                        }

                        @Override
                        public Class<PingResponse> getReturnClass() {
                            return PingResponse.class;
                        }
                    }, TimeUnit.SECONDS, HostGlobalConfig.PING_HOST_TIMEOUT.value(Long.class));
                }).run(new WhileDoneCompletion(trigger) {
                    @Override
                    public void done(ErrorCodeList errorCodeList) {
                        if (errorCodeList.getCauses().size() == retryCount) {
                            logger.debug("waiting for kvmagent to start timeout: " + errorCodeList.getCauses().get(0).getDetails());
                        }
                        trigger.next();
                    }
                });
            }
        }).then(new NoRollbackFlow() {
            String __name__ = String.format("reconnect host %s after restart kvmagent", self.getUuid());

            public void run(FlowTrigger trigger, Map data) {
                ReconnectHostMsg rmsg = new ReconnectHostMsg();
                rmsg.setHostUuid(self.getUuid());
                bus.makeTargetServiceIdByResourceUuid(rmsg, HostConstant.SERVICE_ID, self.getUuid());
                bus.send(rmsg);
                trigger.next();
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

    private void handle(TakeVmConsoleScreenshotMsg msg) {
        TakeVmConsoleScreenshotReply reply = new TakeVmConsoleScreenshotReply();
        thdf.singleFlightSubmit(new SingleFlightTask(msg)
                .setSyncSignature(String.format("take-vm-%s-console-screenshot-on-host-%s", msg.getVmInstanceUuid(), msg.getHostUuid()))
                .run(completion -> {
                    takeVmConsoleScreenshot(msg.getVmInstanceUuid(), msg.getHostUuid(), new ReturnValueCompletion<TakeVmConsoleScreenshotRsp>(completion) {
                        @Override
                        public void success(TakeVmConsoleScreenshotRsp returnValue) {
                            completion.success(returnValue.getImageData());
                        }

                        @Override
                        public void fail(ErrorCode errorCode) {
                            completion.fail(errorCode);
                        }
                    });
                })
                .done(result -> {
                    if (result.isSuccess()) {
                        String returnValue = (String)result.getResult();
                        reply.setImageData(returnValue);
                    } else {
                        reply.setError(result.getErrorCode());
                    }
                    bus.reply(msg, reply);
                })
        );
    }

    private void takeVmConsoleScreenshot(String vmInstanceUuid, String hostUuid, ReturnValueCompletion<TakeVmConsoleScreenshotRsp> completion) {
        TakeVmConsoleScreenshotCmd cmd = new TakeVmConsoleScreenshotCmd();
        cmd.setVmUuid(vmInstanceUuid);

        KVMHostAsyncHttpCallMsg kmsg = new KVMHostAsyncHttpCallMsg();
        kmsg.setCommand(cmd);
        kmsg.setPath(KVMConstant.TAKE_VM_CONSOLE_SCREENSHOT_PATH);
        kmsg.setHostUuid(hostUuid);
        bus.makeTargetServiceIdByResourceUuid(kmsg, HostConstant.SERVICE_ID, hostUuid);
        bus.send(kmsg, new CloudBusCallBack(completion) {
            @Override
            public void run(MessageReply reply) {
                if (!reply.isSuccess()) {
                    completion.fail(reply.getError());
                    return;
                }

                KVMHostAsyncHttpCallReply r = reply.castReply();
                TakeVmConsoleScreenshotRsp rsp = r.toResponse(TakeVmConsoleScreenshotRsp.class);
                if (!rsp.isSuccess()) {
                    completion.fail(operr(ORG_ZSTACK_KVM_10018, rsp.getError()));
                } else {
                    completion.success(r.toResponse(TakeVmConsoleScreenshotRsp.class));
                }
            }
        });
    }

    private void handle(CommitVolumeSnapshotOnHypervisorMsg msg) {
        inQueue().name(String.format("commit-volume-snapshot-on-kvm-%s", self.getUuid()))
                .asyncBackup(msg)
                .run(chain -> commitVolumeSnapshot(msg, new NoErrorCompletion(chain) {
                    @Override
                    public void done() {
                        chain.next();
                    }
                }));
    }

    private void commitVolumeSnapshot(final CommitVolumeSnapshotOnHypervisorMsg msg, final NoErrorCompletion completion) {
        checkStateAndStatus();

        CommitVolumeSnapshotOnHypervisorReply reply = new CommitVolumeSnapshotOnHypervisorReply();
        BlockCommitCmd cmd = new BlockCommitCmd();
        cmd.setVmUuid(msg.getVolume().getVmInstanceUuid());
        cmd.setVolume(VolumeTO.valueOf(msg.getVolume(), (KVMHostInventory) getSelfInventory()));
        cmd.setTop(msg.getSrcSnapshot().getPrimaryStorageInstallPath());
        cmd.setBase(msg.getDstSnapshot().getPrimaryStorageInstallPath());
        cmd.setTopChildrenInstallPathInDb(msg.getSrcChildrenInstallPathInDb());

        FlowChain chain = FlowChainBuilder.newShareFlowChain();
        chain.setName(String.format("block-commit-for-volume-%s", msg.getVolume().getUuid()));
        chain.then(new ShareFlow() {
            @Override
            public void setup() {
                flow(new NoRollbackFlow() {
                    String __name__ = String.format("before-block-commit-for-volume-%s", msg.getVolume().getUuid());

                    @Override
                    public void run(FlowTrigger trigger, Map data) {
                        extEmitter.beforeCommitVolume((KVMHostInventory) getSelfInventory(), msg, cmd, new Completion(trigger) {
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
                });

                flow(new NoRollbackFlow() {
                    String __name__ = String.format("do-block-commit-for-volume-%s", msg.getVolume().getUuid());

                    @Override
                    public void run(FlowTrigger trigger, Map data) {
                        new Http<>(blockCommitPath, cmd, BlockCommitResponse.class).call(new ReturnValueCompletion<BlockCommitResponse>(msg, completion) {
                            @Override
                            public void success(BlockCommitResponse ret) {
                                if (!ret.isSuccess()) {
                                    ErrorCode err = operr(ORG_ZSTACK_KVM_10019, "operation error, because:%s", ret.getError());
                                    extEmitter.failedToCommitVolume((KVMHostInventory) getSelfInventory(), msg, cmd, ret, err);
                                    trigger.fail(err);
                                    return;
                                }

                                reply.setSize(ret.getSize());
                                trigger.next();
                            }

                            @Override
                            public void fail(ErrorCode errorCode) {
                                extEmitter.failedToCommitVolume((KVMHostInventory) getSelfInventory(), msg, cmd, null, errorCode);
                                reply.setError(errorCode);
                                trigger.fail(errorCode);
                            }
                        });
                    }
                });

                flow(new NoRollbackFlow() {
                    String __name__ = String.format("after-block-commit-for-volume-%s", msg.getVolume().getUuid());

                    @Override
                    public void run(FlowTrigger trigger, Map data) {
                        extEmitter.afterCommitVolume((KVMHostInventory) getSelfInventory(), msg, cmd, reply, new Completion(trigger) {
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
                });

                done(new FlowDoneHandler(completion) {
                    @Override
                    public void handle(Map data) {
                        bus.reply(msg, reply);
                        completion.done();
                    }
                });

                error(new FlowErrorHandler(completion) {
                    @Override
                    public void handle(ErrorCode errCode, Map data) {
                        reply.setError(errCode);
                        bus.reply(msg, reply);
                        completion.done();
                    }
                });
            }
        }).start();
    }

    private void handle(final PullVolumeSnapshotOnHypervisorMsg msg) {
        inQueue().name(String.format("pull-volume-snapshot-on-kvm-%s", self.getUuid()))
                .asyncBackup(msg)
                .run(chain -> pullVolumeSnapshot(msg, new NoErrorCompletion(chain) {
                    @Override
                    public void done() {
                        chain.next();
                    }
                }));
    }

    private void pullVolumeSnapshot(PullVolumeSnapshotOnHypervisorMsg msg, final NoErrorCompletion completion) {
        checkStateAndStatus();

        final PullVolumeSnapshotOnHypervisorReply reply = new PullVolumeSnapshotOnHypervisorReply();
        BlockPullCmd cmd = new BlockPullCmd();
        cmd.setBase(msg.getSrcSnapshotParentPath());
        cmd.setVmUuid(msg.getVolume().getVmInstanceUuid());
        cmd.setVolume(VolumeTO.valueOf(msg.getVolume(), (KVMHostInventory) getSelfInventory()));

        FlowChain chain = FlowChainBuilder.newShareFlowChain();
        chain.setName(String.format("block-pull-for-volume-%s", msg.getVolume().getUuid()));
        chain.then(new ShareFlow() {
            @Override
            public void setup() {
                flow(new NoRollbackFlow() {
                    String __name__ = String.format("before-block-pull-for-volume-%s", msg.getVolume().getUuid());

                    @Override
                    public void run(FlowTrigger trigger, Map data) {
                        extEmitter.beforePullVolume((KVMHostInventory) getSelfInventory(), msg, cmd, new Completion(trigger) {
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
                });

                flow(new NoRollbackFlow() {
                    String __name__ = String.format("do-block-pull-for-volume-%s", msg.getVolume().getUuid());

                    @Override
                    public void run(FlowTrigger trigger, Map data) {
                        new Http<>(blockPullPath, cmd, BlockPullResponse.class).call(new ReturnValueCompletion<BlockPullResponse>(msg, completion) {
                            @Override
                            public void success(BlockPullResponse ret) {
                                if (!ret.isSuccess()) {
                                    ErrorCode err = operr(ORG_ZSTACK_KVM_10020, "operation error, because:%s", ret.getError());
                                    extEmitter.failedToPullVolume((KVMHostInventory) getSelfInventory(), msg, cmd, ret, err);
                                    trigger.fail(err);
                                    return;
                                }

                                reply.setSize(ret.getSize());
                                trigger.next();
                            }

                            @Override
                            public void fail(ErrorCode errorCode) {
                                extEmitter.failedToPullVolume((KVMHostInventory) getSelfInventory(), msg, cmd, null, errorCode);
                                reply.setError(errorCode);
                                trigger.fail(errorCode);
                            }
                        });
                    }
                });

                flow(new NoRollbackFlow() {
                    String __name__ = String.format("after-block-pull-for-volume-%s", msg.getVolume().getUuid());

                    @Override
                    public void run(FlowTrigger trigger, Map data) {
                        extEmitter.afterPullVolume((KVMHostInventory) getSelfInventory(), msg, cmd, reply, new Completion(trigger) {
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
                });

                done(new FlowDoneHandler(completion) {
                    @Override
                    public void handle(Map data) {
                        bus.reply(msg, reply);
                        completion.done();
                    }
                });

                error(new FlowErrorHandler(completion) {
                    @Override
                    public void handle(ErrorCode errCode, Map data) {
                        reply.setError(errCode);
                        bus.reply(msg, reply);
                        completion.done();
                    }
                });
            }
        }).start();
    }

    private void handle(GetHostPowerStatusMsg msg) {
        handleGetPowerStatusByIpmi(msg);
    }

    private void handleGetPowerStatusByIpmi(GetHostPowerStatusMsg msg) {
        GetHostPowerStatusReply reply = new GetHostPowerStatusReply();
        HostVO host = dbf.findByUuid(msg.getUuid(), HostVO.class);
        HostIpmiVO ipmi = kvmHostIpmiPowerExecutor.refreshHostPowerStatus(host);
        reply.setInventory(HostIpmiInventory.valueOf(ipmi));
        bus.reply(msg, reply);
    }

    class WebSshResponseStruct {
        String id;
        String status;
        String encoding;
    }

    private void handle(GetHostWebSshUrlMsg msg) {
        GetHostWebSshUrlReply reply = new GetHostWebSshUrlReply();
        String port;
        String schema;
        if (msg.getHttps()) {
            port = KVMGlobalConfig.HOST_WEBSSH_HTTPS_PORT.value();
            schema = "wss";
        } else {
            port = KVMGlobalConfig.HOST_WEBSSH_PORT.value();
            schema = "ws";
        }
        if (CoreGlobalProperty.UNIT_TEST_ON) {
            reply.setUrl(String.format("%s://{{ip}}:%s/ws?id=%s", schema, port, "mockId"));
            bus.reply(msg, reply);
            return;
        }

        KVMHostVO host = dbf.findByUuid(msg.getHostUuid(), KVMHostVO.class);

        Map<String, Object> formMap = new HashMap<>();
        formMap.put("username", msg.getUserName());
        formMap.put("hostname", host.getManagementIp());
        formMap.put("port", host.getPort().toString());
        formMap.put("password", msg.getPassword());

        HTTP.Builder hb = HTTP.post()
                .url(String.format("http://localhost:%s", KVMGlobalConfig.HOST_WEBSSH_PORT.value()))
                .formData(formMap);

        try (Response r = hb.callWithException()) {
            // 1. webssh maybe is not running
            if (!r.isSuccessful()) {
                reply.setError(inerr(ORG_ZSTACK_KVM_10021, "webssh server is unreachable for %s", r.message()));
                reply.setSuccess(false);
                bus.reply(msg, reply);
                return;
            }

            WebSshResponseStruct webSsh = JSONObjectUtil.toObject(Objects.requireNonNull(r.body()).string(), WebSshResponseStruct.class);
            // 2. return id is null, because authentication fail or connections is full
            if (null == webSsh.id) {
                reply.setError(operr(ORG_ZSTACK_KVM_10022, "ssh connect to host[%s] username[%s] on port[%s] failed, because %s", host.getUuid(), host.getUsername(), host.getPort(), webSsh.status));
                reply.setSuccess(false);
                bus.reply(msg, reply);
                return;
            }

            reply.setUrl(String.format("%s://{{ip}}:%s/ws?id=%s", schema, port, webSsh.id));
            bus.reply(msg, reply);
        } catch (IOException | NullPointerException e) {
            throw new CloudRuntimeException(
                    String.format("get host[%s] webssh url failed. because %s", host.getUuid(), e.getMessage())
            );
        }
    }

    private void handleRebootHostByIpmi(RebootHostMsg msg, NoErrorCompletion completion) {
        RebootHostReply reply = new RebootHostReply();
        kvmHostIpmiPowerExecutor.powerReset(self, new Completion(msg, completion) {
            @Override
            public void success() {
                changeConnectionState(HostStatusEvent.disconnected);
                bus.reply(msg, reply);
                completion.done();
            }

            @Override
            public void fail(ErrorCode errorCode) {
                if (msg.isReturnEarly()) {
                    return;
                }
                reply.setSuccess(false);
                reply.setError(errorCode);
                bus.reply(msg, reply);
                completion.done();
            }
        }, msg.isReturnEarly());
    }

    private void handle(PowerOnHostMsg msg) {
        inQueue().name(String.format("power-on-kvm-host-%s", self.getUuid()))
                .asyncBackup(msg)
                .run(chain -> handlePowerOnHost(msg, new NoErrorCompletion(chain) {
                    @Override
                    public void done() {
                        chain.next();
                    }
                }));
    }

    private void handlePowerOnHost(PowerOnHostMsg msg, NoErrorCompletion completion) {
        PowerOnHostReply reply = new PowerOnHostReply();
        Completion c = new Completion(msg, completion) {
            @Override
            public void success() {
                if (msg.isReturnEarly()) {
                    bus.reply(msg, reply);
                } else {
                    submitTaskWaitHostPowerOnByIpmi();
                }
                completion.done();
            }

            private void submitTaskWaitHostPowerOnByIpmi() {
                HostVO host = dbf.findByUuid(msg.getHostUuid(), HostVO.class);
                long timeoutInSec = KVMConstant.KVM_HOST_POWER_OPERATION_TIMEOUT_SECONDS;
                long ctimeout = TimeUnit.SECONDS.toMillis(timeoutInSec);
                Long deadline = timeHelper.getCurrentTimeMillis() + ctimeout;
                thdf.submitCancelablePeriodicTask(new CancelablePeriodicTask() {
                    @Override
                    public boolean run() {
                        if (timeHelper.getCurrentTimeMillis() > deadline) {
                            reply.setError(operr(ORG_ZSTACK_KVM_10023, String.format("Host[%s] has not been power on within %d seconds for an unknown reason. Please check host status in BMC[%s]", msg.getHostUuid(), timeoutInSec, host.getIpmi().getIpmiAddress())));
                            reply.setSuccess(false);
                            bus.reply(msg, reply);
                            HostIpmiVO ipmi = host.getIpmi();
                            kvmHostIpmiPowerExecutor.updateIpmiPowerStatusInDB(ipmi, HostPowerStatus.POWER_OFF);
                            return true;
                        }
                        HostPowerStatus status = kvmHostIpmiPowerExecutor.refreshHostPowerStatus(host).getIpmiPowerStatus();
                        if (HostPowerStatus.POWER_ON.equals(status)) {
                            bus.reply(msg, reply);
                            return true;
                        }
                        if (HostPowerStatus.POWER_OFF.equals(status)) {
                            HostIpmiVO ipmi = host.getIpmi();
                            kvmHostIpmiPowerExecutor.updateIpmiPowerStatusInDB(ipmi,
                                    HostPowerStatus.POWER_OFF.nextStatus(HostPowerStatusEvent.on));
                        }
                        return false;
                    }

                    @Override
                    public TimeUnit getTimeUnit() {
                        return TimeUnit.SECONDS;
                    }

                    @Override
                    public long getInterval() {
                        return 2;
                    }

                    @Override
                    public String getName() {
                        return String.format("wait-host[%s]-power-on", msg.getHostUuid());
                    }
                });
            }

            @Override
            public void fail(ErrorCode err) {
                reply.setSuccess(false);
                reply.setError(err);
                bus.reply(msg, reply);
                completion.done();
            }
        };

        kvmHostIpmiPowerExecutor.powerOn(self, c);
    }

    private void handleShutdownHostByIpmi(ShutdownHostMsg msg, NoErrorCompletion completion) {
        ShutdownHostReply reply = new ShutdownHostReply();
        Completion c = new Completion(msg, completion) {
            @Override
            public void success() {
                if (msg.isReturnEarly()) {
                    bus.reply(msg, reply);
                }

                submitTaskWaitHostShutdownByIpmi();
                completion.done();
            }

            @Override
            public void fail(ErrorCode errorCode) {
                if (msg.isReturnEarly()) {
                    return;
                }
                reply.setSuccess(false);
                reply.setError(errorCode);
                bus.reply(msg, reply);
                completion.done();
            }

            private void submitTaskWaitHostShutdownByIpmi() {
                long timeoutInSec = KVMConstant.KVM_HOST_POWER_OPERATION_TIMEOUT_SECONDS;
                long ctimeout = TimeUnit.SECONDS.toMillis(timeoutInSec);
                Long deadline = timeHelper.getCurrentTimeMillis() + ctimeout;
                thdf.submitCancelablePeriodicTask(new CancelablePeriodicTask() {
                    @Override
                    public boolean run() {
                        HostVO host = dbf.findByUuid(msg.getHostUuid(), HostVO.class);

                        if (timeHelper.getCurrentTimeMillis() > deadline) {
                            HostIpmiVO ipmi = host.getIpmi();
                            kvmHostIpmiPowerExecutor.updateIpmiPowerStatusInDB(ipmi, HostPowerStatus.POWER_ON);
                            if (!msg.isReturnEarly()) {
                                reply.setError(operr(ORG_ZSTACK_KVM_10024, String.format("Host[%s] has not been shut down within %d seconds for an unknown reason. Please check host status in BMC[%s]", msg.getHostUuid(), timeoutInSec, host.getIpmi().getIpmiAddress())));
                                reply.setSuccess(false);
                                bus.reply(msg, reply);
                            }
                            return true;
                        }
                        HostPowerStatus status = kvmHostIpmiPowerExecutor.refreshHostPowerStatus(host).getIpmiPowerStatus();
                        if (HostPowerStatus.POWER_OFF.equals(status)) {
                            Consumer<HostVO> c = msg.getOriginState() == null ? null : h -> {
                                logger.debug(String.format("host[uuid:%s, name:%s, ip:%s] is power off, set it to origin state %s",
                                        h.getUuid(), h.getName(), h.getManagementIp(), msg.getOriginState()));
                                h.setState(HostState.valueOf(msg.getOriginState()));
                            };
                            changeConnectionState(HostStatusEvent.disconnected, c);
                            if (!msg.isReturnEarly()) {
                                bus.reply(msg, reply);
                            }
                            return true;
                        }
                        if (HostPowerStatus.POWER_ON.equals(status)) {
                            HostIpmiVO ipmi = host.getIpmi();
                            kvmHostIpmiPowerExecutor.updateIpmiPowerStatusInDB(ipmi,
                                    HostPowerStatus.POWER_ON.nextStatus(HostPowerStatusEvent.off));
                        }
                        return false;
                    }

                    @Override
                    public TimeUnit getTimeUnit() {
                        return TimeUnit.SECONDS;
                    }

                    @Override
                    public long getInterval() {
                        return 2;
                    }

                    @Override
                    public String getName() {
                        return String.format("wait-host[%s]-power-off", msg.getHostUuid());
                    }
                });
            }
        };
        kvmHostIpmiPowerExecutor.powerOff(self, msg.isForce(), c, msg.isReturnEarly());
    }

    private void handle(RebootHostMsg msg) {
        inQueue().name(String.format("reboot-kvm-host-%s", self.getUuid()))
                .asyncBackup(msg)
                .run(chain -> handleRebootMsg(msg, new NoErrorCompletion(chain) {
                    @Override
                    public void done() {
                        chain.next();
                    }
                }));
    }

    private void handleRebootMsg(RebootHostMsg msg, NoErrorCompletion completion) {
        switch (msg.getMethod()) {
            case AGENT:
                handleRebootHostByAgent(msg, completion);
                break;
            case IPMI:
                handleRebootHostByIpmi(msg, completion);
                break;
            default:
                HostIpmiVO ipmi = dbf.findByUuid(msg.getHostUuid(), HostIpmiVO.class);
                if (null != ipmi && null != ipmi.getIpmiAddress() && null != ipmi.getIpmiUsername() && null != ipmi.getIpmiPassword()) {
                    handleRebootHostByIpmi(msg, completion);
                } else {
                    handleRebootHostByAgent(msg, completion);
                }
        }
    }

    private void handleRebootHostByAgent(RebootHostMsg msg, NoErrorCompletion completion) {
        RebootHostReply reply = new RebootHostReply();
        KVMAgentCommands.RebootHostCmd cmd = new KVMAgentCommands.RebootHostCmd();
        new Http<>(rebootHost, cmd, RebootHostResponse.class).call(new ReturnValueCompletion<RebootHostResponse>(msg, completion) {
            @Override
            public void success(RebootHostResponse returnValue) {
                if (!returnValue.isSuccess()) {
                    reply.setError(operr(ORG_ZSTACK_KVM_10025, "operation error, because:%s", returnValue.getError()));
                    bus.reply(msg, reply);
                    completion.done();
                    return;
                }
                changeConnectionState(HostStatusEvent.disconnected);
                bus.reply(msg, reply);
                completion.done();
            }

            @Override
            public void fail(ErrorCode err) {
                reply.setError(err);
                bus.reply(msg, reply);
                completion.done();
            }
        });
    }

    private void handle(SyncVmDeviceInfoMsg msg) {
        SyncVmDeviceInfoReply reply = new SyncVmDeviceInfoReply();

        SyncVmDeviceInfoCmd cmd = new SyncVmDeviceInfoCmd();
        cmd.setVmInstanceUuid(msg.getVmInstanceUuid());
        new Http<>(syncVmDeviceInfo, cmd, SyncVmDeviceInfoResponse.class)
                .call(msg.getHostUuid(), new ReturnValueCompletion<SyncVmDeviceInfoResponse>(msg) {
            @Override
            public void success(SyncVmDeviceInfoResponse ret) {
                if (!ret.isSuccess()) {
                    ErrorCode err = Platform.err(ORG_ZSTACK_KVM_10026, SysErrors.OPERATION_ERROR, ret.getError());
                    reply.setError(err);
                }

                extEmitter.afterReceiveSyncVmDeviceInfoResponse(VmInstanceInventory.valueOf(dbf.findByUuid(msg.getVmInstanceUuid(), VmInstanceVO.class)), ret, null);
                bus.reply(msg, reply);
            }

            @Override
            public void fail(ErrorCode errorCode) {
                reply.setError(errorCode);
                bus.reply(msg, reply);
            }
        });

    }

    private void handle(GetHostNumaTopologyMsg msg) {
        GetHostNumaTopologyReply reply = new GetHostNumaTopologyReply();
        FlowChain chain = FlowChainBuilder.newSimpleFlowChain();

        GetHostNUMATopologyCmd cmd = new GetHostNUMATopologyCmd();
        cmd.setHostUuid(msg.getHostUuid());

        new Http<>(getHostNumaPath, cmd, GetHostNUMATopologyResponse.class).call(msg.getHostUuid(), new ReturnValueCompletion<GetHostNUMATopologyResponse>(msg) {
            @Override
            public void success(GetHostNUMATopologyResponse ret) {
                if (!ret.isSuccess()) {
                    ErrorCode err = Platform.err(ORG_ZSTACK_KVM_10027, SysErrors.OPERATION_ERROR, ret.getError());
                    reply.setError(err);
                } else {
                    reply.setNuma(ret.getTopology());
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

    private void handle(CompareCpuFunctionOnHostMsg msg) {
        thdf.singleFlightSubmit(new SingleFlightTask(msg)
                .setSyncSignature(String.format("compare-host-%s-cpu-function-xml-on-host-%s", msg.getSrcHostUuid(), msg.getDstHostUuid()))
                .run((com) -> compareCpuFunctionOnHost(msg, new ReturnValueCompletion<VmCompareCpuFunctionResponse>(com) {
                    @Override
                    public void success(VmCompareCpuFunctionResponse resp) {
                        com.success(resp);
                    }

                    @Override
                    public void fail(ErrorCode errorCode) {
                        com.fail(errorCode);
                    }
                }))
                .done(((result) -> {
                    CompareCpuFunctionOnHostReply reply = new CompareCpuFunctionOnHostReply();
                    if (!result.isSuccess()) {
                        reply.setError(result.getErrorCode());
                        bus.reply(msg, reply);
                        return;
                    }
                    VmCompareCpuFunctionResponse resp = (VmCompareCpuFunctionResponse)result.getResult();
                    reply.setMatch(resp.isMatch());
                    reply.setCompareError(resp.getCompareError());
                    bus.reply(msg, reply);
                })));
    }

    private void compareCpuFunctionOnHost(final CompareCpuFunctionOnHostMsg msg, ReturnValueCompletion<VmCompareCpuFunctionResponse> completion) {
        VmCompareCpuFunctionCmd cmd = new VmCompareCpuFunctionCmd();
        cmd.setCpuXml(msg.getCpuXml());
        restf.asyncJsonPost(compareCpuFunctionPath, cmd, new JsonAsyncRESTCallback<VmCompareCpuFunctionResponse>(completion) {
            @Override
            public void success(VmCompareCpuFunctionResponse ret) {
                if (!ret.isSuccess()) {
                    completion.fail(operr(ORG_ZSTACK_KVM_10028, ret.getError()));
                    return;
                }
                completion.success(ret);
            }

            @Override
            public Class<VmCompareCpuFunctionResponse> getReturnClass() {
                return VmCompareCpuFunctionResponse.class;
            }

            @Override
            public void fail(ErrorCode errorCode) {
                completion.fail(errorCode);
            }
        });
    }

    private void getCpuFunctionXml(final GetCpuFunctionXmlOnHostMsg msg, ReturnValueCompletion<GetCpuFunctionXmlOnHostReply> completion) {
        GetCpuFunctionXmlOnHostReply reply = new GetCpuFunctionXmlOnHostReply();
        restf.asyncJsonPost(getCpuXmlPath, new VmGetCpuXmlCmd(), new JsonAsyncRESTCallback<VmGetCpuXmlResponse>(completion) {
            @Override
            public void success(VmGetCpuXmlResponse ret) {
                if (!ret.isSuccess()) {
                    completion.fail(operr(ORG_ZSTACK_KVM_10029, ret.getError()));
                    return;
                }
                reply.setCpuXml(ret.getCpuXml());
                reply.setCpuModelName(ret.getCpuModelName());
                completion.success(reply);
            }

            @Override
            public Class<VmGetCpuXmlResponse> getReturnClass() {
                return VmGetCpuXmlResponse.class;
            }

            @Override
            public void fail(ErrorCode errorCode) {
                completion.fail(errorCode);
            }
        });
    }

    private void handle(GetCpuFunctionXmlOnHostMsg msg) {
        GetCpuFunctionXmlOnHostReply reply = new GetCpuFunctionXmlOnHostReply();
        thdf.singleFlightSubmit(new SingleFlightTask(msg)
                .setSyncSignature(String.format("get-cpu-function-xml-on-host-%s", self.getUuid()))
                .run((com) -> getCpuFunctionXml(msg, new ReturnValueCompletion<GetCpuFunctionXmlOnHostReply>(msg) {
                    @Override
                    public void success(GetCpuFunctionXmlOnHostReply returnValue) {
                        com.success(returnValue);
                    }

                    @Override
                    public void fail(ErrorCode errorCode) {
                        com.fail(errorCode);
                    }
                }))
                .done(((result) -> {
                    if (!result.isSuccess()) {
                        reply.setError(result.getErrorCode());
                        bus.reply(msg, reply);
                        return;
                    }

                    reply.setCpuModelName(((GetCpuFunctionXmlOnHostReply) result.getResult()).getCpuModelName());
                    reply.setCpuXml(((GetCpuFunctionXmlOnHostReply) result.getResult()).getCpuXml());
                    bus.reply(msg, reply);
                })));
    }

    private void handle(CreateCpuFeaturesHistoryMsg msg) {
        CreateCpuFeaturesHistoryReply reply = new CreateCpuFeaturesHistoryReply();
        thdf.chainSubmit(new ChainTask(msg) {
            @Override
            public String getSyncSignature() {
                return String.format("create-migration-cpu-function-history-from-src-%s-to-dst-%s", msg.getHostUuid(), msg.getDstHostUuid());
            }

            @Override
            public void run(SyncTaskChain chain) {
                CpuFeaturesHistoryVO vo = Q.New(CpuFeaturesHistoryVO.class)
                        .eq(CpuFeaturesHistoryVO_.srcHostUuid, msg.getHostUuid())
                        .eq(CpuFeaturesHistoryVO_.dstHostUuid, msg.getDstHostUuid())
                        .find();

                if (vo == null) {
                    CpuFeaturesHistoryVO cfVO = new CpuFeaturesHistoryVO();
                    cfVO.setSrcHostUuid(msg.getHostUuid());
                    cfVO.setDstHostUuid(msg.getDstHostUuid());
                    cfVO.setSupportLiveMigration(msg.isSupportLiveMigration());
                    cfVO.setSrcCpuModelName(msg.getSrcCpuModelName());
                    dbf.persist(cfVO);
                    logger.debug(String.format("successfully persist cpuFeaturesHistory info[src: %s, dst: %s]", msg.getSrcHostUuid(), msg.getDstHostUuid()));
                    bus.reply(msg, reply);
                    chain.next();
                    return;
                }

                vo.setSrcCpuModelName(msg.getSrcCpuModelName());
                vo.setSupportLiveMigration(msg.isSupportLiveMigration());
                dbf.update(vo);
                logger.debug(String.format("successfully update cpuFeaturesHistory info[cpuModelName: %s, support: %s]", msg.getSrcCpuModelName(), msg.isSupportLiveMigration()));
                bus.reply(msg, reply);
                chain.next();
            }


            @Override
            public String getName() {
                return getSyncSignature();
            }
        });
    }


    private void handle(AllocateHostPortMsg msg) {
        thdf.chainSubmit(new ChainTask(msg) {
            @Override
            public String getSyncSignature() {
                return String.format("allocate-host-%s-port", msg.getHostUuid());
            }

            @Override
            public void run(SyncTaskChain chain) {
                AllocateHostPortReply reply = new AllocateHostPortReply();
                reply.setHostPortIds(new ArrayList<>());
                HostPortGetter portGetter = new HostPortGetter();
                for (int i = 0; i < msg.getAllocateCount(); i++) {
                    HostPortVO vo = portGetter.getNextHostPort(msg.getHostUuid(), "");
                    reply.getHostPortIds().add(vo.getId());
                }

                bus.reply(msg, reply);
                chain.next();
            }

            @Override
            public String getName() {
                return String.format("allocate-host-%s-port", msg.getHostUuid());
            }
        });
    }

    private void handle(CheckHostCapacityMsg msg) {
        CheckHostCapacityReply re = new CheckHostCapacityReply();
        KVMHostAsyncHttpCallMsg kmsg = new KVMHostAsyncHttpCallMsg();
        kmsg.setHostUuid(msg.getHostUuid());
        kmsg.setPath(KVMConstant.KVM_HOST_CAPACITY_PATH);
        kmsg.setNoStatusCheck(true);
        kmsg.setCommand(new HostCapacityCmd());
        bus.makeTargetServiceIdByResourceUuid(kmsg, HostConstant.SERVICE_ID, msg.getHostUuid());
        bus.send(kmsg, new CloudBusCallBack(msg) {
            @Override
            public void run(MessageReply reply) {
                if (!reply.isSuccess()) {
                    throw new OperationFailureException(operr(ORG_ZSTACK_KVM_10030, "check host capacity failed, because:%s", reply.getError()));
                }

                KVMHostAsyncHttpCallReply r = reply.castReply();
                HostCapacityResponse rsp = r.toResponse(HostCapacityResponse.class);
                if (!rsp.isSuccess()) {
                    throw new OperationFailureException(operr(ORG_ZSTACK_KVM_10031, "operation error, because:%s", rsp.getError()));
                }

                long reservedSize = SizeUtils.sizeStringToBytes(rcf.getResourceConfigValue(KVMGlobalConfig.RESERVED_MEMORY_CAPACITY, msg.getHostUuid(), String.class));
                if (rsp.getTotalMemory() < reservedSize) {
                    throw new OperationFailureException(operr(ORG_ZSTACK_KVM_10032, "The host[uuid:%s]'s available memory capacity[%s] is lower than the reserved capacity[%s]",
                            msg.getHostUuid(), rsp.getTotalMemory(), reservedSize));
                }

                ReportHostCapacityMessage rmsg = new ReportHostCapacityMessage();
                rmsg.setHostUuid(msg.getHostUuid());
                rmsg.setCpuNum((int) rsp.getCpuNum());
                rmsg.setUsedCpu(rsp.getUsedCpu());
                rmsg.setTotalMemory(rsp.getTotalMemory());
                rmsg.setUsedMemory(rsp.getUsedMemory());
                rmsg.setCpuSockets(rsp.getCpuSockets());
                rmsg.setCpuCoreNum(rsp.getCpuCoreNum());
                rmsg.setServiceId(bus.makeLocalServiceId(HostAllocatorConstant.SERVICE_ID));
                bus.send(rmsg, new CloudBusCallBack(msg) {
                    @Override
                    public void run(MessageReply reply) {
                        if (!reply.isSuccess()) {
                            re.setError(reply.getError());
                        }

                        bus.reply(msg, re);
                    }
                });
            }
        });
    }

    private void handle(RegisterColoPrimaryCheckMsg msg) {
        inQueue().name(String.format("register-vm-heart-beat-on-%s", self.getUuid()))
                .asyncBackup(msg)
                .run(chain -> registerPrimaryVmHeartbeat(msg, new NoErrorCompletion(chain) {
                    @Override
                    public void done() {
                        chain.next();
                    }
                }));
    }

    private void registerPrimaryVmHeartbeat(RegisterColoPrimaryCheckMsg msg, NoErrorCompletion completion) {
        RegisterPrimaryVmHeartbeatCmd cmd = new RegisterPrimaryVmHeartbeatCmd();
        cmd.setHostUuid(msg.getHostUuid());
        cmd.setVmInstanceUuid(msg.getVmInstanceUuid());
        cmd.setHeartbeatPort(msg.getHeartbeatPort());
        cmd.setTargetHostIp(msg.getTargetHostIp());
        cmd.setColoPrimary(msg.isColoPrimary());
        cmd.setRedirectNum(msg.getRedirectNum());

        VmInstanceVO vm = dbf.findByUuid(msg.getVmInstanceUuid(), VmInstanceVO.class);
        List<VolumeInventory> volumes = vm.getAllVolumes().stream().filter(v -> v.getType() == VolumeType.Data || v.getType() == VolumeType.Root).map(VolumeInventory::valueOf).collect(Collectors.toList());
        cmd.setVolumes(VolumeTO.valueOf(volumes, KVMHostInventory.valueOf(getSelf())));

        new Http<>(registerPrimaryVmHeartbeatPath, cmd, AgentResponse.class).call(new ReturnValueCompletion<AgentResponse>(msg, completion) {
            @Override
            public void success(AgentResponse ret) {
                final StartColoSyncReply reply = new StartColoSyncReply();
                if (!ret.isSuccess()) {
                    reply.setError(operr(ORG_ZSTACK_KVM_10033, "unable to register colo heartbeat for vm[uuid:%s] on kvm host [uuid:%s, ip:%s], because %s",
                            msg.getVmInstanceUuid(), self.getUuid(), self.getManagementIp(), ret.getError()));
                } else {
                    logger.debug(String.format("unable to register colo heartbeat for vm[uuid:%s] on kvm host[uuid:%s] success", msg.getVmInstanceUuid(), self.getUuid()));
                }

                bus.reply(msg, reply);
                completion.done();
            }

            @Override
            public void fail(ErrorCode err) {
                final StartColoSyncReply reply = new StartColoSyncReply();
                reply.setError(err);
                bus.reply(msg, reply);
                completion.done();
            }
        });
    }

    private void handle(StartColoSyncMsg msg) {
        inQueue().name(String.format("start-colo-sync-vm-%s-on-%s", msg.getVmInstanceUuid(), self.getUuid()))
                .asyncBackup(msg)
                .run(chain -> startColoSync(msg, new NoErrorCompletion(chain) {
                    @Override
                    public void done() {
                        chain.next();
                    }
                }));
    }

    private void startColoSync(StartColoSyncMsg msg, NoErrorCompletion completion) {
        StartColoSyncCmd cmd = new StartColoSyncCmd();
        cmd.setVmInstanceUuid(msg.getVmInstanceUuid());
        cmd.setBlockReplicationPort(msg.getBlockReplicationPort());
        cmd.setNbdServerPort(msg.getNbdServerPort());
        cmd.setSecondaryVmHostIp(msg.getSecondaryVmHostIp());
        cmd.setCheckpointDelay(msg.getCheckpointDelay());
        cmd.setFullSync(msg.isFullSync());

        VmInstanceVO vm = dbf.findByUuid(msg.getVmInstanceUuid(), VmInstanceVO.class);
        List<VolumeInventory> volumes = vm.getAllVolumes().stream().filter(v -> v.getType() == VolumeType.Data || v.getType() == VolumeType.Root).map(VolumeInventory::valueOf).collect(Collectors.toList());
        cmd.setVolumes(VolumeTO.valueOf(volumes, KVMHostInventory.valueOf(getSelf())));

        checkCleanTraffic(msg.getVmInstanceUuid());

        List<NicTO> nics = new ArrayList<>();
        for (VmNicInventory nic : msg.getNics()) {
            NicTO to = completeNicInfo(nic);
            nics.add(to);
        }
        nics = nics.stream().sorted(Comparator.comparing(NicTO::getDeviceId)).collect(Collectors.toList());
        cmd.setNics(nics);
        new Http<>(startColoSyncPath, cmd, AgentResponse.class).call(new ReturnValueCompletion<AgentResponse>(msg, completion) {
            @Override
            public void success(AgentResponse ret) {
                final StartColoSyncReply reply = new StartColoSyncReply();
                if (!ret.isSuccess()) {
                    reply.setError(operr(ORG_ZSTACK_KVM_10034, "unable to start colo sync vm[uuid:%s] on kvm host [uuid:%s, ip:%s], because %s",
                            msg.getVmInstanceUuid(), self.getUuid(), self.getManagementIp(), ret.getError()));
                } else {
                    logger.debug(String.format("unable to start colo sync vm[uuid:%s] on kvm host[uuid:%s] success", msg.getVmInstanceUuid(), self.getUuid()));
                }

                bus.reply(msg, reply);
                completion.done();
            }

            @Override
            public void fail(ErrorCode err) {
                final StartColoSyncReply reply = new StartColoSyncReply();
                reply.setError(err);
                bus.reply(msg, reply);
                completion.done();
            }
        });

    }

    private void handle(ConfigSecondaryVmMsg msg) {
        inQueue().name(String.format("config-secondary-vm-%s-on-%s", msg.getVmInstanceUuid(), self.getUuid()))
                .asyncBackup(msg)
                .run(chain -> configSecondaryVm(msg, new NoErrorCompletion(chain) {
                    @Override
                    public void done() {
                        chain.next();
                    }
                }));
    }

    private void handle(ConfigPrimaryVmMsg msg) {
        inQueue().name(String.format("config-primary-vm-%s-on-%s", msg.getVmInstanceUuid(), self.getUuid()))
                .asyncBackup(msg)
                .run(chain -> configPrimaryVm(msg, new NoErrorCompletion(chain) {
                    @Override
                    public void done() {
                        chain.next();
                    }
                }));
    }

    private void configSecondaryVm(ConfigSecondaryVmMsg msg, NoErrorCompletion completion) {
        checkStatus();

        ConfigSecondaryVmCmd cmd = new ConfigSecondaryVmCmd();
        cmd.setVmInstanceUuid(msg.getVmInstanceUuid());
        cmd.setPrimaryVmHostIp(msg.getPrimaryVmHostIp());
        cmd.setNbdServerPort(msg.getNbdServerPort());
        new Http<>(configSecondaryVmPath, cmd, AgentResponse.class).call(new ReturnValueCompletion<AgentResponse>(msg, completion) {
            @Override
            public void success(AgentResponse ret) {
                final ConfigPrimaryVmReply reply = new ConfigPrimaryVmReply();
                if (!ret.isSuccess()) {
                    reply.setError(operr(ORG_ZSTACK_KVM_10035, "unable to config secondary vm[uuid:%s] on kvm host [uuid:%s, ip:%s], because %s",
                            msg.getVmInstanceUuid(), self.getUuid(), self.getManagementIp(), ret.getError()));
                } else {
                    logger.debug(String.format("config secondary vm[uuid:%s] on kvm host[uuid:%s] success", msg.getVmInstanceUuid(), self.getUuid()));
                }

                bus.reply(msg, reply);
                completion.done();
            }

            @Override
            public void fail(ErrorCode err) {
                final ConfigPrimaryVmReply reply = new ConfigPrimaryVmReply();
                reply.setError(err);
                bus.reply(msg, reply);
                completion.done();
            }
        });
    }

    private void configPrimaryVm(ConfigPrimaryVmMsg msg, NoErrorCompletion completion) {
        checkStatus();

        ConfigPrimaryVmCmd cmd = new ConfigPrimaryVmCmd();
        cmd.setConfigs(msg.getConfigs().stream().sorted(Comparator.comparing(VmNicRedirectConfig::getDeviceId)).collect(Collectors.toList()));
        cmd.setHostIp(msg.getHostIp());
        cmd.setVmInstanceUuid(msg.getVmInstanceUuid());
        new Http<>(configPrimaryVmPath, cmd, AgentResponse.class).call(new ReturnValueCompletion<AgentResponse>(msg, completion) {
            @Override
            public void success(AgentResponse ret) {
                final ConfigPrimaryVmReply reply = new ConfigPrimaryVmReply();
                if (!ret.isSuccess()) {
                    reply.setError(operr(ORG_ZSTACK_KVM_10036, "unable to config primary vm[uuid:%s] on kvm host [uuid:%s, ip:%s], because %s",
                            msg.getVmInstanceUuid(), self.getUuid(), self.getManagementIp(), ret.getError()));
                } else {
                    logger.debug(String.format("config primary vm[uuid:%s] on kvm host[uuid:%s] success", msg.getVmInstanceUuid(), self.getUuid()));
                }

                bus.reply(msg, reply);
                completion.done();
            }

            @Override
            public void fail(ErrorCode err) {
                final ConfigPrimaryVmReply reply = new ConfigPrimaryVmReply();
                reply.setError(err);
                bus.reply(msg, reply);
                completion.done();
            }
        });
    }

    private void handle(GetVmFirstBootDeviceOnHypervisorMsg msg) {
        inQueue().name(String.format("get-first-boot-device-of-vm-%s-on-kvm-%s", msg.getVmInstanceUuid(), self.getUuid()))
                .asyncBackup(msg)
                .run(chain -> getVmFirstBootDevice(msg, new NoErrorCompletion(chain) {
                    @Override
                    public void done() {
                        chain.next();
                    }
                }));
    }

    private void getVmFirstBootDevice(final GetVmFirstBootDeviceOnHypervisorMsg msg, final NoErrorCompletion completion) {
        checkStatus();

        GetVmFirstBootDeviceCmd cmd = new GetVmFirstBootDeviceCmd();
        cmd.setUuid(msg.getVmInstanceUuid());
        new Http<>(getVmFirstBootDevicePath, cmd, GetVmFirstBootDeviceResponse.class).call(new ReturnValueCompletion<GetVmFirstBootDeviceResponse>(msg, completion) {
            @Override
            public void success(GetVmFirstBootDeviceResponse ret) {
                final GetVmFirstBootDeviceOnHypervisorReply reply = new GetVmFirstBootDeviceOnHypervisorReply();
                if (!ret.isSuccess()) {
                    reply.setError(operr(ORG_ZSTACK_KVM_10037, "unable to get first boot dev of vm[uuid:%s] on kvm host [uuid:%s, ip:%s], because %s",
                            msg.getVmInstanceUuid(), self.getUuid(), self.getManagementIp(), ret.getError()));
                } else {
                    reply.setFirstBootDevice(ret.getFirstBootDevice());
                    logger.debug(String.format("first boot dev of vm[uuid:%s] on kvm host[uuid:%s] is %s",
                            msg.getVmInstanceUuid(), self.getUuid(), ret.getFirstBootDevice()));
                }

                bus.reply(msg, reply);
                completion.done();
            }

            @Override
            public void fail(ErrorCode err) {
                final GetVmFirstBootDeviceOnHypervisorReply reply = new GetVmFirstBootDeviceOnHypervisorReply();
                reply.setError(err);
                bus.reply(msg, reply);
                completion.done();
            }
        });
    }

    private void handle(GetVmDeviceAddressMsg msg) {
        inQueue().name(String.format("get-device-address-of-vm-%s-on-kvm-%s", msg.getVmInstanceUuid(), self.getUuid()))
                .asyncBackup(msg)
                .run(chain -> getVmDeviceAddress(msg, new NoErrorCompletion(chain) {
                    @Override
                    public void done() {
                        chain.next();
                    }
                }));
    }

    private void getVmDeviceAddress(final GetVmDeviceAddressMsg msg, final NoErrorCompletion completion) {
        checkStatus();

        GetVmDeviceAddressReply reply = new GetVmDeviceAddressReply();
        GetVmDeviceAddressCmd cmd = new GetVmDeviceAddressCmd();
        cmd.setUuid(msg.getVmInstanceUuid());
        for (Map.Entry<String, List> e : msg.getInventories().entrySet()) {
            String resourceType = e.getKey();
            cmd.putDevice(resourceType, KVMVmDeviceType.fromResourceType(resourceType)
                    .getDeviceTOs(e.getValue(), KVMHostInventory.valueOf(getSelf()))
            );
        }
        new Http<>(getVmDeviceAddressPath, cmd, GetVmDeviceAddressRsp.class).call(new ReturnValueCompletion<GetVmDeviceAddressRsp>(msg, completion) {
            @Override
            public void success(GetVmDeviceAddressRsp rsp) {
                if (!rsp.isSuccess()) {
                    reply.setError(operr(ORG_ZSTACK_KVM_10038, "failed to get vm[uuid:%s] device address, because:%s", msg.getVmInstanceUuid(), rsp.getError()));
                    bus.reply(msg, reply);
                    completion.done();
                    return;
                }

                for (String resourceType : msg.getInventories().keySet()) {
                    reply.putAddresses(resourceType, rsp.getAddresses(resourceType).stream().map(it -> {
                        VmDeviceAddress address = new VmDeviceAddress();
                        address.setAddress(it.getAddress());
                        address.setAddressType(it.getAddressType());
                        address.setDeviceType(it.getDeviceType());
                        address.setResourceUuid(it.getUuid());
                        address.setResourceType(resourceType);
                        return address;
                    }).collect(Collectors.toList()));
                }

                bus.reply(msg, reply);
                completion.done();
            }

            @Override
            public void fail(ErrorCode err) {
                reply.setError(err);
                bus.reply(msg, reply);
                completion.done();
            }
        });
    }

    private void handle(GetVirtualizerInfoMsg msg) {
        inQueue().name(String.format("get-virtualizer-info-on-kvm-%s", self.getUuid()))
                .asyncBackup(msg)
                .run(chain -> getVirtualizerInfo(msg, new NoErrorCompletion(chain) {
                    @Override
                    public void done() {
                        chain.next();
                    }
                }));
    }

    /**
     * This command will send when host is connecting.
     *
     * DO NOT need to checkStatus()
     */
    private void getVirtualizerInfo(final GetVirtualizerInfoMsg msg, final NoErrorCompletion completion) {
        GetVirtualizerInfoReply reply = new GetVirtualizerInfoReply();
        GetVirtualizerInfoCmd cmd = new GetVirtualizerInfoCmd();
        cmd.setVmUuids(msg.getVmInstanceUuids());
        new Http<>(getVirtualizerInfo, cmd, GetVirtualizerInfoRsp.class).call(new ReturnValueCompletion<GetVirtualizerInfoRsp>(msg, completion) {
            @Override
            public void success(GetVirtualizerInfoRsp rsp) {
                if (!rsp.isSuccess()) {
                    reply.setError(operr(ORG_ZSTACK_KVM_10039, "failed to get host[uuid:%s] virtualizer info, because:%s", msg.getHostUuid(), rsp.getError()));
                    bus.reply(msg, reply);
                    completion.done();
                    return;
                }

                hypervisorManager.save(rsp);

                reply.setHostVirtualizer(rsp.getHostInfo().getVirtualizer());
                reply.setHostInstalledQemuVersion(rsp.getHostInfo().getVersion());
                reply.setVmInfoList(rsp.getVmInfoList().stream()
                        .map(info -> {
                            VmVirtualizerInfo to = new VmVirtualizerInfo();
                            to.setVmInstanceUuid(info.getUuid());
                            if (KvmHypervisorInfoHelper.isQemuBased(info.getVirtualizer())) {
                                to.setCurrentQemuVersion(info.getVersion());
                            }
                            return to;
                        }).collect(Collectors.toList()));

                bus.reply(msg, reply);
                completion.done();
            }

            @Override
            public void fail(ErrorCode err) {
                reply.setError(err);
                bus.reply(msg, reply);
                completion.done();
            }
        });
    }

    private void handle(GetKVMHostDownloadCredentialMsg msg) {
        final GetKVMHostDownloadCredentialReply reply = new GetKVMHostDownloadCredentialReply();

        String key = asf.getPrivateKey();

        String hostname = null;
        if (Strings.isNotEmpty(msg.getDataNetworkCidr())) {
            String dataNetworkAddress = getDataNetworkAddress(self.getUuid(), msg.getDataNetworkCidr());

            if (dataNetworkAddress != null) {
                hostname = dataNetworkAddress;
            }
        }

        reply.setHostname(hostname == null ? getSelf().getManagementIp() : hostname);
        reply.setUsername(getSelf().getUsername());
        reply.setSshPort(getSelf().getPort());
        reply.setSshKey(key);
        bus.reply(msg, reply);
    }

    protected static String getDataNetworkAddress(String hostUuid, String cidr) {
        final String extraIps = HostSystemTags.EXTRA_IPS.getTokenByResourceUuid(
                hostUuid, HostSystemTags.EXTRA_IPS_TOKEN);
        if (extraIps == null) {
            logger.debug(String.format("Host [uuid:%s] has no IPs in data network", hostUuid));
            return null;
        }

        return selectIpInCidr(extraIps, cidr);
    }

    public static String selectIpInCidr(String ips, String cidr) {
        if (ips == null) {
            return null;
        }

        final String[] ipList = ips.split(EXTRA_IP_SEPARATOR);
        for (String ip: ipList) {
            String trimmedIp = ip.trim();
            if (StringUtils.isBlank(trimmedIp)) {
                continue;
            }

            try {
                if (NetworkUtils.isIpInCidr(trimmedIp, cidr)) {
                    return trimmedIp;
                }
            } catch (RuntimeException e) {
                logger.warn(String.format("skip invalid host extra IP[%s] when matching CIDR[%s]: %s", trimmedIp, cidr, e.getMessage()));
            }
        }

        return null;
    }

    private void handle(final IncreaseVmCpuMsg msg) {
        IncreaseVmCpuReply reply = new IncreaseVmCpuReply();

        IncreaseCpuCmd cmd = new IncreaseCpuCmd();
        cmd.setVmUuid(msg.getVmInstanceUuid());
        cmd.setCpuNum(msg.getCpuNum());
        new Http<>(onlineIncreaseCpuPath, cmd, IncreaseCpuResponse.class).call(new ReturnValueCompletion<IncreaseCpuResponse>(msg) {
            @Override
            public void success(IncreaseCpuResponse ret) {
                if (!ret.isSuccess()) {
                    reply.setError(operr(ORG_ZSTACK_KVM_10040, "failed to increase vm cpu, error details: %s", ret.getError()));
                } else {
                    reply.setCpuNum(ret.getCpuNum());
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

    private void handle(final IncreaseVmMemoryMsg msg) {
        IncreaseVmMemoryReply reply = new IncreaseVmMemoryReply();

        IncreaseMemoryCmd cmd = new IncreaseMemoryCmd();
        cmd.setVmUuid(msg.getVmInstanceUuid());
        cmd.setMemorySize(msg.getMemorySize());
        new Http<>(onlineIncreaseMemPath, cmd, IncreaseMemoryResponse.class).call(new ReturnValueCompletion<IncreaseMemoryResponse>(msg) {
            @Override
            public void success(IncreaseMemoryResponse ret) {
                if (!ret.isSuccess()) {
                    reply.setError(operr(ORG_ZSTACK_KVM_10041, "operation error, because:%s", ret.getError()));
                } else {
                    reply.setMemorySize(ret.getMemorySize());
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

    private void directlyDestroy(final VmDirectlyDestroyOnHypervisorMsg msg, final NoErrorCompletion completion) {
        checkStatus();

        final VmDirectlyDestroyOnHypervisorReply reply = new VmDirectlyDestroyOnHypervisorReply();
        DestroyVmCmd cmd = new DestroyVmCmd();
        cmd.setUuid(msg.getVmUuid());
        if (msg.isKeepNvram()) {
            cmd.keepNvram = true;
        }

        extEmitter.beforeDirectlyDestroyVmOnKvm(cmd);
        new Http<>(destroyVmPath, cmd, DestroyVmResponse.class).call(new ReturnValueCompletion<DestroyVmResponse>(completion) {
            @Override
            public void success(DestroyVmResponse ret) {
                if (!ret.isSuccess()) {
                    reply.setError(err(ORG_ZSTACK_KVM_10042, HostErrors.FAILED_TO_DESTROY_VM_ON_HYPERVISOR, ret.getError()));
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

    protected RunInQueue inQueue() {
        return new RunInQueue(id, thdf, getHostSyncLevel());
    }

    protected RunInQueue inQueue(int level) {
        return new RunInQueue(id, thdf, level);
    }

    private void handle(final VmDirectlyDestroyOnHypervisorMsg msg) {
        inQueue().name(String.format("directly-delete-vm-%s-msg-on-kvm-%s", msg.getVmUuid(), self.getUuid()))
                .asyncBackup(msg)
                .run(chain -> directlyDestroy(msg, new NoErrorCompletion(chain) {
                    @Override
                    public void done() {
                        chain.next();
                    }
                }));
    }

    private SshResult runShell(String script) {
        Ssh ssh = new Ssh();
        ssh.setHostname(self.getManagementIp());
        ssh.setPort(getSelf().getPort());
        ssh.setUsername(getSelf().getUsername());
        ssh.setPassword(getSelf().getPassword());
        ssh.shell(script);
        return ssh.runAndClose();
    }

    private void handle(KvmRunShellMsg msg) {
        SshResult result = runShell(msg.getScript());

        KvmRunShellReply reply = new KvmRunShellReply();
        if (result.isSshFailure()) {
            reply.setError(operr(ORG_ZSTACK_KVM_10043, "unable to connect to KVM[ip:%s, username:%s, sshPort:%d ] to do DNS check," +
                            " please check if username/password is wrong; %s",
                    self.getManagementIp(), getSelf().getUsername(),
                    getSelf().getPort(), result.getExitErrorMessage()));
        } else {
            reply.setStdout(result.getStdout());
            reply.setStderr(result.getStderr());
            reply.setReturnCode(result.getReturnCode());
        }

        bus.reply(msg, reply);
    }

    private void handle(final GetVmConsoleAddressFromHostMsg msg) {
        final GetVmConsoleAddressFromHostReply reply = new GetVmConsoleAddressFromHostReply();

        GetVncPortCmd cmd = new GetVncPortCmd();
        cmd.setVmUuid(msg.getVmInstanceUuid());
        new Http<>(getConsolePortPath, cmd, GetVncPortResponse.class).call(new ReturnValueCompletion<GetVncPortResponse>(msg) {
            @Override
            public void success(GetVncPortResponse ret) {
                if (!ret.isSuccess()) {
                    reply.setError(operr(ORG_ZSTACK_KVM_10044, "operation error, because:%s", ret.getError()));
                } else {
                    reply.setHostIp(self.getManagementIp());
                    reply.setProtocol(ret.getProtocol());
                    reply.setPort(ret.getPort());

                    VdiPortInfo vdiPortInfo = new VdiPortInfo();
                    if (ret.getVncPort() != null) {
                        vdiPortInfo.setVncPort(ret.getVncPort());
                    }
                    if (ret.getSpicePort() != null) {
                        vdiPortInfo.setSpicePort(ret.getSpicePort());
                    }
                    if (ret.getSpiceTlsPort() != null) {
                        vdiPortInfo.setSpiceTlsPort(ret.getSpiceTlsPort());
                    }
                    reply.setVdiPortInfo(vdiPortInfo);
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

    private void handle(final UpdateVmPriorityMsg msg) {
        final UpdateVmPriorityReply reply = new UpdateVmPriorityReply();
        if (self.getStatus() != HostStatus.Connected) {
            reply.setError(operr(ORG_ZSTACK_KVM_10045, "the host[uuid:%s, status:%s] is not Connected", self.getUuid(), self.getStatus()));
            bus.reply(msg, reply);
            return;
        }

        UpdateVmPriorityCmd cmd = new UpdateVmPriorityCmd();
        cmd.priorityConfigStructs = msg.getPriorityConfigStructs();
        new Http<>(updateVmPriorityPath, cmd, UpdateVmPriorityRsp.class).call(new ReturnValueCompletion<UpdateVmPriorityRsp>(msg) {
            @Override
            public void success(UpdateVmPriorityRsp ret) {
                if (!ret.isSuccess()) {
                    reply.setError(operr(ORG_ZSTACK_KVM_10046, "operation error, because:%s", ret.getError()));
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

    protected void handle(final CheckVmStateOnHypervisorMsg msg) {
        final CheckVmStateOnHypervisorReply reply = new CheckVmStateOnHypervisorReply();
        if (!msg.isNoStatusCheck() && self.getStatus() != HostStatus.Connected) {
            reply.setError(operr(ORG_ZSTACK_KVM_10047, "the host[uuid:%s, status:%s] is not Connected", self.getUuid(), self.getStatus()));
            bus.reply(msg, reply);
            return;
        }

        // NOTE: don't run this message in the sync task
        // there can be many such kind of messages
        // running in the sync task may cause other tasks starved
        CheckVmStateCmd cmd = new CheckVmStateCmd();
        cmd.vmUuids = msg.getVmInstanceUuids();
        cmd.hostUuid = self.getUuid();

        extEmitter.beforeCheckVmState((KVMHostInventory) getSelfInventory(), msg, cmd);

        new Http<>(checkVmStatePath, cmd, CheckVmStateRsp.class).call(new ReturnValueCompletion<CheckVmStateRsp>(msg) {
            @Override
            public void success(CheckVmStateRsp ret) {
                if (!ret.isSuccess()) {
                    reply.setError(operr(ORG_ZSTACK_KVM_10048, "operation error, because:%s", ret.getError()));
                } else {
                    Map<String, String> m = new HashMap<>();
                    for (Map.Entry<String, String> e : ret.states.entrySet()) {
                        m.put(e.getKey(), KvmVmState.valueOf(e.getValue()).toVmInstanceState().toString());
                    }

                    extEmitter.afterCheckVmState((KVMHostInventory) getSelfInventory(), m);

                    reply.setStates(m);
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

    private void handle(final DetachIsoOnHypervisorMsg msg) {
        inQueue().asyncBackup(msg)
                .name(String.format("detach-iso-%s-on-host-%s", msg.getIsoUuid(), self.getUuid()))
                .run(chain -> detachIso(msg, new NoErrorCompletion(msg, chain) {
                    @Override
                    public void done() {
                        chain.next();
                    }
                }));
    }

    private void detachIso(final DetachIsoOnHypervisorMsg msg, final NoErrorCompletion completion) {
        final DetachIsoOnHypervisorReply reply = new DetachIsoOnHypervisorReply();
        DetachIsoCmd cmd = new DetachIsoCmd();
        cmd.isoUuid = msg.getIsoUuid();
        cmd.vmUuid = msg.getVmInstanceUuid();
        Integer deviceId = IsoOperator.getIsoDeviceId(msg.getVmInstanceUuid(), msg.getIsoUuid());
        assert deviceId != null;
        cmd.deviceId = deviceId;

        KVMHostInventory inv = (KVMHostInventory) getSelfInventory();
        for (KVMPreDetachIsoExtensionPoint ext : pluginRgty.getExtensionList(KVMPreDetachIsoExtensionPoint.class)) {
            ext.preDetachIsoExtensionPoint(inv, cmd);
        }

        new Http<>(detachIsoPath, cmd, DetachIsoRsp.class).call(new ReturnValueCompletion<DetachIsoRsp>(msg, completion) {
            @Override
            public void success(DetachIsoRsp ret) {
                if (!ret.isSuccess()) {
                    reply.setError(operr(ORG_ZSTACK_KVM_10049, "operation error, because:%s", ret.getError()));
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

    private void handle(final AttachIsoOnHypervisorMsg msg) {
        inQueue().asyncBackup(msg)
                .name(String.format("attach-iso-%s-on-host-%s", msg.getIsoSpec().getImageUuid(), self.getUuid()))
                .run(chain -> attachIso(msg, new NoErrorCompletion(msg, chain) {
                    @Override
                    public void done() {
                        chain.next();
                    }
                }));
    }

    private void attachIso(final AttachIsoOnHypervisorMsg msg, final NoErrorCompletion completion) {
        checkStatus();

        final AttachIsoOnHypervisorReply reply = new AttachIsoOnHypervisorReply();

        IsoTO iso = new IsoTO();
        iso.setImageUuid(msg.getIsoSpec().getImageUuid());
        iso.setPath(msg.getIsoSpec().getInstallPath());
        iso.setDeviceId(msg.getIsoSpec().getDeviceId());
        iso.setPrimaryStorageUuid(msg.getIsoSpec().getPrimaryStorageUuid());
        iso.setProtocol(msg.getIsoSpec().getProtocol());

        AttachIsoCmd cmd = new AttachIsoCmd();
        cmd.vmUuid = msg.getVmInstanceUuid();
        cmd.iso = iso;

        KVMHostInventory inv = (KVMHostInventory) getSelfInventory();
        for (KVMPreAttachIsoExtensionPoint ext : pluginRgty.getExtensionList(KVMPreAttachIsoExtensionPoint.class)) {
            ext.preAttachIsoExtensionPoint(inv, cmd);
        }

        new Http<>(attachIsoPath, cmd, AttachIsoRsp.class).call(new ReturnValueCompletion<AttachIsoRsp>(msg, completion) {
            @Override
            public void success(AttachIsoRsp ret) {
                if (!ret.isSuccess()) {
                    reply.setError(operr(ORG_ZSTACK_KVM_10050, "operation error, because:%s", ret.getError()));
                }

                bus.reply(msg, reply);
                completion.done();
            }

            @Override
            public void fail(ErrorCode err) {
                reply.setError(err);
                bus.reply(msg, reply);
                completion.done();
            }
        });
    }

    private void handle(final ChangeVmNicStateOnHypervisorMsg msg) {
        inQueue().name("set-nic-state-on-kvm-host-" + self.getUuid())
                .asyncBackup(msg)
                .run(chain -> changeVmNicState(msg, new NoErrorCompletion(chain) {
                    @Override
                    public void done() {
                        chain.next();
                    }
                }));
    }
    protected void changeVmNicState(final ChangeVmNicStateOnHypervisorMsg msg, final NoErrorCompletion completion) {
        final ChangeVmNicStateOnHypervisorReply reply = new ChangeVmNicStateOnHypervisorReply();
        checkCleanTraffic(msg.getVmInstanceUuid());

        NicTO to = completeNicInfo(msg.getNic());
        ChangeVmNicStateCommand cmd = new ChangeVmNicStateCommand();
        cmd.setVmUuid(msg.getVmInstanceUuid());
        cmd.setNic(to);
        cmd.setState(msg.getState());
        new Http<>(changeNicStatePath, cmd, ChangeVmNicStateRsp.class).call(new ReturnValueCompletion<ChangeVmNicStateRsp>(msg, completion) {
            @Override
            public void success(ChangeVmNicStateRsp ret) {
                if (!ret.isSuccess()) {
                    reply.setError(operr(ORG_ZSTACK_KVM_10051, "operation error, because:%s", ret.getError()));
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

    private void handle(final DetachNicFromVmOnHypervisorMsg msg) {
        if (msg.getNic().getL3NetworkUuid() == null) {
            logger.debug(String.format("Skip detach nic[uuid=%s] on hypervisor: This nic is not attach any networks",
                    msg.getNic().getUuid()));
            bus.reply(msg, new DetachNicFromVmOnHypervisorReply());
        }

        boolean running = Q.New(VmInstanceVO.class)
                .eq(VmInstanceVO_.uuid, msg.getVmInstanceUuid())
                .notNull(VmInstanceVO_.hostUuid)
                .notEq(VmInstanceVO_.state, VmInstanceState.Recovering)
                .isExists();
        if (!running) {
            logger.debug(String.format("Skip detach nic[uuid=%s] on hypervisor: VM[uuid=%s] is not running",
                    msg.getNic().getUuid(), msg.getVmInstanceUuid()));
            bus.reply(msg, new DetachNicFromVmOnHypervisorReply());
            return;
        }

        inQueue().name("detach-nic-on-kvm-host-" + self.getUuid())
                .asyncBackup(msg)
                .run(chain -> detachNic(msg, new NoErrorCompletion(chain) {
                    @Override
                    public void done() {
                        chain.next();
                    }
                }));
    }

    protected void detachNic(final DetachNicFromVmOnHypervisorMsg msg, final NoErrorCompletion completion) {
        final DetachNicFromVmOnHypervisorReply reply = new DetachNicFromVmOnHypervisorReply();

        checkCleanTraffic(msg.getVmInstanceUuid());

        NicTO to = completeNicInfo(msg.getNic());

        DetachNicCommand cmd = new DetachNicCommand();
        cmd.setVmUuid(msg.getVmInstanceUuid());
        cmd.setNic(to);

        KVMHostInventory inv = (KVMHostInventory) getSelfInventory();
        for (KvmPreDetachNicExtensionPoint ext : pluginRgty.getExtensionList(KvmPreDetachNicExtensionPoint.class)) {
            ext.preDetachNicExtensionPoint(inv, cmd);
        }

        new Http<>(detachNicPath, cmd, DetachNicRsp.class).call(new ReturnValueCompletion<DetachNicRsp>(msg, completion) {
            @Override
            public void success(DetachNicRsp ret) {
                if (!ret.isSuccess()) {
                    reply.setError(operr(ORG_ZSTACK_KVM_10052, "operation error, because:%s", ret.getError()));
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

    private static int getHostMaxThreadsNum() {
        int n = (int)(KVMGlobalProperty.KVM_HOST_MAX_THREDS_RATIO * ThreadGlobalProperty.MAX_THREAD_NUM);
        int m = ThreadGlobalProperty.MAX_THREAD_NUM / 5;
        return Math.max(n, m);
    }

    private void handle(final KVMHostSyncHttpCallMsg msg) {
        inQueue().name(String.format("execute-sync-http-call-on-kvm-host-%s", self.getUuid()))
                .asyncBackup(msg)
                .run(outer -> new RunInQueue("host-sync-control", thdf, getHostMaxThreadsNum())
                        .name("sync-call-on-kvm-" + self.getUuid())
                        .asyncBackup(msg)
                        .asyncBackup(outer)
                        .run((chain) -> executeSyncHttpCall(msg, new NoErrorCompletion(chain, outer) {
                            @Override
                            public void done() {
                                chain.next();
                                outer.next();
                            }
                        }))
                );
    }

    private void executeSyncHttpCall(KVMHostSyncHttpCallMsg msg, NoErrorCompletion completion) {
        if (!msg.isNoStatusCheck()) {
            checkStatus();
        }

        ErrorCode errorCode = upgradeChecker.checkAgentHttpParamChanges(self.getUuid(), msg.getCommandClassName(), msg.getCommand());
        if (errorCode != null) {
            throw new OperationFailureException(errorCode);
        }
        String url = buildUrl(msg.getPath());
        MessageCommandRecorder.record(msg.getCommandClassName());
        Map<String, String> headers = new HashMap<>();
        headers.put(Constants.AGENT_HTTP_HEADER_RESOURCE_UUID, self.getUuid());
        LinkedHashMap rsp = restf.syncJsonPost(url, msg.getCommand(), headers, LinkedHashMap.class);
        KVMHostSyncHttpCallReply reply = new KVMHostSyncHttpCallReply();
        reply.setResponse(rsp);
        bus.reply(msg, reply);
        completion.done();
    }

    private void handle(final KVMHostAsyncHttpCallMsg msg) {
        inQueue().name(String.format("execute-async-http-call-on-kvm-host-%s", self.getUuid()))
                .asyncBackup(msg)
                .run(outer -> new RunInQueue("host-sync-control", thdf, getHostMaxThreadsNum())
                        .name("async-call-on-kvm-" + self.getUuid())
                        .asyncBackup(msg)
                        .asyncBackup(outer)
                        .run((chain) -> executeAsyncHttpCall(msg, new NoErrorCompletion(chain, outer) {
                            @Override
                            public void done() {
                                chain.next();
                                outer.next();
                            }
                        }))
                );
    }

    private void handle(final KVMHotPlugVmShmemMsg msg) {
        KVMAgentCommands.HotPlugVmShmemCmd cmd = new KVMAgentCommands.HotPlugVmShmemCmd();
        cmd.vmUuid = msg.getVmUuid();
        cmd.shmem = buildVmShmemDevice(msg.getShmemName(), msg.getShmemPath(), msg.getShmemSize());

        sendVmShmemCommand(msg, cmd, KVMConstant.KVM_VM_SHMEM_HOTPLUG_PATH,
                KVMAgentCommands.HotPlugVmShmemRsp.class);
    }

    private void handle(final KVMHotUnplugVmShmemMsg msg) {
        KVMAgentCommands.HotUnplugVmShmemCmd cmd = new KVMAgentCommands.HotUnplugVmShmemCmd();
        cmd.vmUuid = msg.getVmUuid();
        cmd.shmem = buildVmShmemDevice(msg.getShmemName(), msg.getShmemPath(), msg.getShmemSize());

        sendVmShmemCommand(msg, cmd, KVMConstant.KVM_VM_SHMEM_HOTUNPLUG_PATH,
                KVMAgentCommands.HotUnplugVmShmemRsp.class);
    }

    private KVMAgentCommands.VmShmemDevice buildVmShmemDevice(String name, String path, long size) {
        KVMAgentCommands.VmShmemDevice shmem = new KVMAgentCommands.VmShmemDevice();
        shmem.name = name;
        shmem.path = path;
        shmem.size = size;
        return shmem;
    }

    private <T extends AgentResponse> void sendVmShmemCommand(NeedReplyMessage origin,
                                                             Object cmd,
                                                             String path,
                                                             Class<T> responseClass) {
        KVMHostAsyncHttpCallMsg kmsg = new KVMHostAsyncHttpCallMsg();
        kmsg.setCommand(cmd);
        kmsg.setHostUuid(((HostMessage) origin).getHostUuid());
        kmsg.setPath(path);
        bus.makeTargetServiceIdByResourceUuid(kmsg, HostConstant.SERVICE_ID, ((HostMessage) origin).getHostUuid());
        bus.send(kmsg, new CloudBusCallBack(origin) {
            @Override
            public void run(MessageReply reply) {
                ErrorableValue<T> response = KVMHostAsyncHttpCallReply.unwrap(reply, responseClass);
                MessageReply ret = new MessageReply();
                if (!response.isSuccess()) {
                    ret.setError(response.error);
                }
                bus.reply(origin, ret);
            }
        });
    }

    public static String buildAgentUrl(String host, String path) {
        try {
            return new URI(
                    KVMGlobalProperty.AGENT_URL_SCHEME,
                    null,
                    IPv6NetworkUtils.stripHostUrlBrackets(host),
                    KVMGlobalProperty.AGENT_PORT,
                    joinAgentPath(KVMGlobalProperty.AGENT_URL_ROOT_PATH, path),
                    null,
                    null).toString();
        } catch (URISyntaxException e) {
            throw new CloudRuntimeException(String.format("failed to build KVM agent url for host[%s], path[%s]", host, path), e);
        }
    }

    public static String buildManagementNodeCallbackCheckCommand(String callbackUrl) {
        return String.format(MANAGEMENT_NODE_CALLBACK_CHECK_COMMAND, callbackUrl, callbackUrl);
    }

    public static ErrorableValue<String> buildManagementNodeCallbackCheckCommand(String hostManagementIp, RESTFacade restf) {
        ErrorableValue<List<ManagedComponentEndpoint>> endpoints =
                Platform.resolveManagedComponentEndpointCandidates(hostManagementIp);
        if (!endpoints.isSuccess()) {
            return ErrorableValue.ofErrorCode(endpoints.error);
        }
        return ErrorableValue.of(buildManagementNodeCallbackCheckCommand(
                restf.buildCallbackUrl(endpoints.result.get(0).getCurrentManagementNodeAddress())));
    }

    public static final class TargetAwareAgentEndpoint {
        private final String requestUrl;
        private final String sendCommandUrl;

        public TargetAwareAgentEndpoint(String requestUrl, String sendCommandUrl) {
            this.requestUrl = requestUrl;
            this.sendCommandUrl = sendCommandUrl;
        }

        public String getRequestUrl() {
            return requestUrl;
        }

        public String getSendCommandUrl() {
            return sendCommandUrl;
        }
    }

    /**
     * Resolves the KVM request URL and the paired MN send-command URL.
     *
     * @param hostManagementIp Host IP or hostname used to select the address family
     * @param requestUrl original KVM agent request URL
     * @param restf REST facade used to read legacy URLs and build the selected MN URL
     * @return the selected request/send-command URL pair, or the endpoint resolution error when neither
     * configured management addresses nor the legacy REST configuration can reach the Host address family
     */
    public static ErrorableValue<TargetAwareAgentEndpoint> resolveTargetAwareAgentEndpoint(
            String hostManagementIp, String requestUrl, RESTFacade restf) {
        ErrorableValue<List<ManagedComponentEndpoint>> resolvedEndpoints =
                Platform.resolveManagedComponentEndpointCandidates(hostManagementIp);
        if (!resolvedEndpoints.isSuccess()) {
            return resolveLegacyAgentEndpoint(
                    hostManagementIp, requestUrl, restf, resolvedEndpoints.error);
        }

        ManagedComponentEndpoint endpoint = resolvedEndpoints.result.get(0);
        return ErrorableValue.of(new TargetAwareAgentEndpoint(
                buildTargetAwareRequestUrl(requestUrl, endpoint.getRemoteAddress()),
                restf.buildSendCommandUrl(endpoint.getCurrentManagementNodeAddress())));
    }

    private static ErrorableValue<TargetAwareAgentEndpoint> resolveLegacyAgentEndpoint(
            String hostManagementIp, String requestUrl, RESTFacade restf, ErrorCode resolutionError) {
        String managementNodeAddress =
                IPv6NetworkUtils.stripHostUrlBrackets(restf.getHostName());

        if (isHostname(managementNodeAddress)) {
            return ErrorableValue.of(new TargetAwareAgentEndpoint(
                    requestUrl, restf.getSendCommandUrl()));
        }

        Optional<String> hostAddress = findAddressMatchingFamily(
                hostManagementIp, managementNodeAddress);
        if (!hostAddress.isPresent()) {
            return ErrorableValue.ofErrorCode(resolutionError);
        }

        return ErrorableValue.of(new TargetAwareAgentEndpoint(
                buildTargetAwareRequestUrl(requestUrl, hostAddress.get()),
                restf.getSendCommandUrl()));
    }

    private static Optional<String> findAddressMatchingFamily(String host, String referenceAddress) {
        if (isSameIpAddressFamily(host, referenceAddress)) {
            return Optional.of(host);
        }
        if (StringUtils.isBlank(host) || NetworkUtils.isIpAddress(host)) {
            return Optional.empty();
        }

        try {
            return Arrays.stream(InetAddress.getAllByName(host))
                    .map(InetAddress::getHostAddress)
                    .filter(address -> isSameIpAddressFamily(address, referenceAddress))
                    .findFirst();
        } catch (UnknownHostException ignored) {
            return Optional.empty();
        }
    }

    private static boolean isHostname(String host) {
        return StringUtils.isNotBlank(host) && !NetworkUtils.isIpAddress(host);
    }

    private static String buildTargetAwareRequestUrl(String requestUrl, String host) {
        try {
            URI uri = new URI(requestUrl);
            String requestHost = IPv6NetworkUtils.stripHostUrlBrackets(uri.getHost());
            if ("https".equalsIgnoreCase(uri.getScheme()) && !NetworkUtils.isIpAddress(requestHost)) {
                return requestUrl;
            }
            return new URI(uri.getScheme(), uri.getUserInfo(), IPv6NetworkUtils.stripHostUrlBrackets(host),
                    uri.getPort(), uri.getPath(), uri.getQuery(), uri.getFragment()).toString();
        } catch (URISyntaxException e) {
            throw new CloudRuntimeException(String.format(
                    "failed to build KVM agent url[%s] for selected host[%s]", requestUrl, host), e);
        }
    }

    private static boolean isSameIpAddressFamily(String first, String second) {
        String normalizedFirst = IPv6NetworkUtils.stripHostUrlBrackets(first);
        String normalizedSecond = IPv6NetworkUtils.stripHostUrlBrackets(second);
        return NetworkUtils.isIpv4Address(normalizedFirst) && NetworkUtils.isIpv4Address(normalizedSecond)
                || IPv6NetworkUtils.isIpv6Address(normalizedFirst) && IPv6NetworkUtils.isIpv6Address(normalizedSecond);
    }

    public static String buildAnsibleLogCallbackUrl(String hostUuid, String callbackAddress, RESTFacade restf) {
        UriComponentsBuilder ub = UriComponentsBuilder.fromHttpUrl(restf.buildBaseUrl(callbackAddress));
        ub.path(KVMConstant.KVM_ANSIBLE_LOG_PATH_FROMAT);
        return ub.buildAndExpand(hostUuid).toUriString();
    }

    private static String joinAgentPath(String rootPath, String path) {
        if (rootPath == null || rootPath.isEmpty()) {
            return path;
        }
        if (path == null || path.isEmpty()) {
            return rootPath.startsWith("/") ? rootPath : "/" + rootPath;
        }

        String normalizedRootPath = rootPath.startsWith("/") ? rootPath : "/" + rootPath;
        if (normalizedRootPath.endsWith("/") && path.startsWith("/")) {
            return normalizedRootPath + path.substring(1);
        }
        if (!normalizedRootPath.endsWith("/") && !path.startsWith("/")) {
            return normalizedRootPath + "/" + path;
        }
        return normalizedRootPath + path;
    }

    private String buildUrl(String path) {
        return buildAgentUrl(self.getManagementIp(), path);
    }

    private void executeAsyncHttpCall(final KVMHostAsyncHttpCallMsg msg, final NoErrorCompletion completion) {
        if (!msg.isNoStatusCheck()) {
            checkStatus();
        }

        String url = buildUrl(msg.getPath());
        MessageCommandRecorder.record(msg.getCommandClassName());
        new Http<>(url, msg.getCommand(), msg.getCommandClassName(), LinkedHashMap.class)
                .timeout(msg.getTimeout())
                .call(new ReturnValueCompletion<LinkedHashMap>(msg, completion) {
            @Override
            public void success(LinkedHashMap ret) {
                KVMHostAsyncHttpCallReply reply = new KVMHostAsyncHttpCallReply();
                reply.setResponse(ret);
                bus.reply(msg, reply);
                completion.done();
            }

            @Override
            public void fail(ErrorCode err) {
                KVMHostAsyncHttpCallReply reply = new KVMHostAsyncHttpCallReply();
                if (err.isError(SysErrors.HTTP_ERROR, SysErrors.IO_ERROR)) {
                    reply.setError(err(ORG_ZSTACK_KVM_10053, HostErrors.OPERATION_FAILURE_GC_ELIGIBLE, err, "cannot do the operation on the KVM host"));
                } else {
                    reply.setError(err);
                }

                bus.reply(msg, reply);
                completion.done();
            }
        });
    }

    private void handle(final MergeVolumeSnapshotOnKvmMsg msg) {
        inQueue().name(String.format("merge-volume-snapshot-on-kvm-%s", self.getUuid()))
                .asyncBackup(msg)
                .run(chain -> mergeVolumeSnapshot(msg, new NoErrorCompletion(chain) {
                    @Override
                    public void done() {
                        chain.next();
                    }
                }));
    }

    private void mergeVolumeSnapshot(final MergeVolumeSnapshotOnKvmMsg msg, final NoErrorCompletion completion) {
        checkStateAndStatus();

        final MergeVolumeSnapshotOnKvmReply reply = new MergeVolumeSnapshotOnKvmReply();

        VolumeInventory volume = msg.getTo();

        if (volume.getVmInstanceUuid() != null) {
            SimpleQuery<VmInstanceVO> q = dbf.createQuery(VmInstanceVO.class);
            q.select(VmInstanceVO_.state);
            q.add(VmInstanceVO_.uuid, Op.EQ, volume.getVmInstanceUuid());
            VmInstanceState state = q.findValue();
            if (state != VmInstanceState.Stopped && state != VmInstanceState.Running && state != VmInstanceState.Paused && state != VmInstanceState.Destroyed) {
                throw new OperationFailureException(operr(ORG_ZSTACK_KVM_10054, "cannot do volume snapshot merge when vm[uuid:%s] is in state of %s." +
                                " The operation is only allowed when vm is Running or Stopped", volume.getUuid(), state));
            }

            if (state == VmInstanceState.Running) {
                String libvirtVersion = KVMSystemTags.LIBVIRT_VERSION.getTokenByResourceUuid(self.getUuid(), KVMSystemTags.LIBVIRT_VERSION_TOKEN);
                if (new VersionComparator(KVMConstant.MIN_LIBVIRT_LIVE_BLOCK_COMMIT_VERSION).compare(libvirtVersion) > 0) {
                    throw new OperationFailureException(operr(ORG_ZSTACK_KVM_10055, "live volume snapshot merge needs libvirt version greater than %s," +
                                    " current libvirt version is %s. Please stop vm and redo the operation or detach the volume if it's data volume",
                            KVMConstant.MIN_LIBVIRT_LIVE_BLOCK_COMMIT_VERSION, libvirtVersion));
                }
            }
        }

        MergeSnapshotCmd cmd = new MergeSnapshotCmd();
        cmd.setFullRebase(msg.isFullRebase());
        cmd.setSrcPath(msg.getFrom() != null ? msg.getFrom().getPrimaryStorageInstallPath() : null);
        cmd.setVmUuid(volume.getVmInstanceUuid());
        cmd.setVolume(VolumeTO.valueOf(volume, (KVMHostInventory) getSelfInventory()));
        cmd.setDestPath(cmd.getVolume().getInstallPath());

        extEmitter.beforeMergeSnapshot((KVMHostInventory) getSelfInventory(), msg, cmd);
        new Http<>(mergeSnapshotPath, cmd, MergeSnapshotRsp.class)
                .call(new ReturnValueCompletion<MergeSnapshotRsp>(msg, completion) {
            @Override
            public void success(MergeSnapshotRsp ret) {
                if (!ret.isSuccess()) {
                    reply.setError(operr(ORG_ZSTACK_KVM_10056, "operation error, because:%s", ret.getError()));
                    extEmitter.afterMergeSnapshotFailed((KVMHostInventory) getSelfInventory(), msg, cmd, reply.getError());
                }
                extEmitter.afterMergeSnapshot((KVMHostInventory) getSelfInventory(), msg, cmd);
                bus.reply(msg, reply);
                completion.done();
            }

            @Override
            public void fail(ErrorCode errorCode) {
                reply.setError(errorCode);
                extEmitter.afterMergeSnapshotFailed((KVMHostInventory) getSelfInventory(), msg, cmd, reply.getError());
                bus.reply(msg, reply);
                completion.done();
            }
        });
    }

    private void handle(final CheckSnapshotOnHypervisorMsg msg) {
        inQueue().name(String.format("check-snapshot-on-kvm-%s", self.getUuid()))
                .asyncBackup(msg)
                .run(chain -> {
                    checkSnapshot(msg);
                    chain.next();
                });
    }

    private void checkSnapshot(final CheckSnapshotOnHypervisorMsg msg) {
        thdf.chainSubmit(new ChainTask(msg) {
            @Override
            public String getSyncSignature() {
                return getName();
            }

            @Override
            public void run(SyncTaskChain chain) {
                CheckSnapshotOnHypervisorReply reply = new CheckSnapshotOnHypervisorReply();
                doCheckSnapshot(msg, new Completion(chain) {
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
            protected int getSyncLevel() {
                return KVMGlobalConfig.HOST_SNAPSHOT_SYNC_LEVEL.value(Integer.class);
            }

            @Override
            public String getName() {
                return String.format("take-snapshot-on-kvm-%s", self.getUuid());
            }
        });
    }

    private void doCheckSnapshot(final CheckSnapshotOnHypervisorMsg msg, final Completion completion) {
        checkStateAndStatus();

        CheckSnapshotCmd cmd = new CheckSnapshotCmd();
        if (msg.getVmUuid() != null) {
            SimpleQuery<VmInstanceVO> q = dbf.createQuery(VmInstanceVO.class);
            q.select(VmInstanceVO_.state);
            q.add(VmInstanceVO_.uuid, SimpleQuery.Op.EQ, msg.getVmUuid());
            VmInstanceState vmState = q.findValue();
            if (vmState != VmInstanceState.Running && vmState != VmInstanceState.Stopped && vmState != VmInstanceState.Paused) {
                throw new OperationFailureException(operr(ORG_ZSTACK_KVM_10057, "vm[uuid:%s] is not Running or Stopped, current state[%s]", msg.getVmUuid(), vmState));
            }
        }

        cmd.setVolumeUuid(msg.getVolumeUuid());
        cmd.setVmUuid(msg.getVmUuid());
        cmd.setVolumeChainToCheck(msg.getVolumeChainToCheck());
        cmd.setCurrentInstallPath(msg.getCurrentInstallPath());
        cmd.setExcludeInstallPaths(msg.getExcludeInstallPaths());
        FlowChain chain = FlowChainBuilder.newSimpleFlowChain();
        chain.setName(String.format("check-volume-%s-snapshot-chain", msg.getVolumeUuid()));
        chain.then(new NoRollbackFlow() {
            String __name__ = "before-check-volume-snapshot-extension";

            @Override
            public void run(FlowTrigger trigger, Map data) {
                extEmitter.beforeCheckSnapshot((KVMHostInventory) getSelfInventory(), msg, cmd, new Completion(trigger) {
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
            String __name__ = "check-volume-snapshot";

            @Override
            public void run(FlowTrigger trigger, Map data) {
                new Http<>(checkSnapshotPath, cmd, CheckSnapshotResponse.class).call(new ReturnValueCompletion<CheckSnapshotResponse>(msg, trigger) {
                    @Override
                    public void success(CheckSnapshotResponse ret) {
                        if (!ret.isSuccess()) {
                            trigger.fail(operr(ORG_ZSTACK_KVM_10058, "operation error, because:%s", ret.getError()));
                            return;
                        }

                        trigger.next();
                    }

                    @Override
                    public void fail(ErrorCode errorCode) {
                        trigger.fail(errorCode);
                    }
                });
            }
        }).error(new FlowErrorHandler(completion) {
            @Override
            public void handle(ErrorCode errCode, Map data) {
                completion.fail(errCode);
            }
        }).done(new FlowDoneHandler(completion) {
            @Override
            public void handle(Map data) {
                completion.success();
            }
        }).start();
    }

    private void handle(final TakeSnapshotOnHypervisorMsg msg) {
        inQueue().name(String.format("take-snapshot-on-kvm-%s", self.getUuid()))
                .asyncBackup(msg)
                .run(chain -> {
                    takeSnapshot(msg);
                    chain.next();
                });
    }

    private void takeSnapshot(final TakeSnapshotOnHypervisorMsg msg) {
        thdf.chainSubmit(new ChainTask(msg) {
            @Override
            public String getSyncSignature() {
                return getName();
            }

            @Override
            public void run(SyncTaskChain chain) {
                doTakeSnapshot(msg, new NoErrorCompletion() {
                    @Override
                    public void done() {
                        chain.next();
                    }
                });
            }

            @Override
            protected int getSyncLevel() {
                return KVMGlobalConfig.HOST_SNAPSHOT_SYNC_LEVEL.value(Integer.class);
            }

            @Override
            public String getName() {
                return String.format("take-snapshot-on-kvm-%s", self.getUuid());
            }
        });
    }

    protected void completeTakeSnapshotCmd(final TakeSnapshotOnHypervisorMsg msg, final TakeSnapshotCmd cmd) {

    }

    private void doTakeSnapshot(final TakeSnapshotOnHypervisorMsg msg, final NoErrorCompletion completion) {
        checkStateAndStatus();

        final TakeSnapshotOnHypervisorReply reply = new TakeSnapshotOnHypervisorReply();
        TakeSnapshotCmd cmd = new TakeSnapshotCmd();

        if (msg.getVmUuid() != null) {
            SimpleQuery<VmInstanceVO> q = dbf.createQuery(VmInstanceVO.class);
            q.select(VmInstanceVO_.state);
            q.add(VmInstanceVO_.uuid, SimpleQuery.Op.EQ, msg.getVmUuid());
            VmInstanceState vmState = q.findValue();
            boolean online = vmState == VmInstanceState.Running || vmState == VmInstanceState.Paused;
            if (!online && vmState != VmInstanceState.Stopped && vmState != VmInstanceState.Recovering) {
                throw new OperationFailureException(operr(ORG_ZSTACK_KVM_10059, "vm[uuid:%s] is not Running or Stopped, current state[%s]", msg.getVmUuid(), vmState));
            }

            if (online && !HostSystemTags.LIVE_SNAPSHOT.hasTag(self.getUuid())) {
                reply.setError(err(ORG_ZSTACK_KVM_10060, SysErrors.NO_CAPABILITY_ERROR,
                        "kvm host[uuid:%s, name:%s, ip:%s] doesn't not support live snapshot. please stop vm[uuid:%s] and try again",
                        self.getUuid(), self.getName(), self.getManagementIp(), msg.getVmUuid()
                ));
                bus.reply(msg, reply);
                completion.done();
                return;
            }

            cmd.setOnline(online);
            cmd.setVmUuid(msg.getVmUuid());
        }

        cmd.setVolumeInstallPath(msg.getVolume().getInstallPath());
        cmd.setInstallPath(msg.getInstallPath());
        cmd.setFullSnapshot(msg.isFullSnapshot());
        cmd.setVolumeUuid(msg.getVolume().getUuid());
        cmd.setTimeout(timeoutManager.getTimeout());
        cmd.setVolume(VolumeTO.valueOf(msg.getVolume(), (KVMHostInventory) getSelfInventory()));
        cmd.primaryStorageUuid = msg.getVolume().getPrimaryStorageUuid();

        completeTakeSnapshotCmd(msg, cmd);

        FlowChain chain = FlowChainBuilder.newSimpleFlowChain();
        chain.setName(String.format("take-snapshot-%s-for-volume-%s", msg.getSnapshotName(), msg.getVolume().getUuid()));
        chain.then(new NoRollbackFlow() {
            String __name__ = String.format("before-take-snapshot-%s-for-volume-%s", msg.getSnapshotName(), msg.getVolume().getUuid());

            @Override
            public void run(FlowTrigger trigger, Map data) {
                extEmitter.beforeTakeSnapshot((KVMHostInventory) getSelfInventory(), msg, cmd, new Completion(trigger) {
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
            String __name__ = "do-take-snapshot-" + msg.getSnapshotName();

            @Override
            public void run(FlowTrigger trigger, Map data) {
                new Http<>(snapshotPath, cmd, TakeSnapshotResponse.class).call(new ReturnValueCompletion<TakeSnapshotResponse>(msg, trigger) {
                    @Override
                    public void success(TakeSnapshotResponse ret) {
                        if (ret.isSuccess()) {
                            if (Objects.equals(ret.getNewVolumeInstallPath(), ret.getSnapshotInstallPath())) {
                                throw new OperationFailureException(Platform.inerr(ORG_ZSTACK_KVM_10061, "SERIOUS BUG: the agent returns the " +
                                        "same newVolumeInstallPath and snapshotInstallPath [%s], call for support immediately otherwise" +
                                        " data corruption may happen", ret.getNewVolumeInstallPath()));
                            }

                            syncSnapshotMetadataAfterHypervisorSuccess(msg, ret);
                            extEmitter.afterTakeSnapshot((KVMHostInventory) getSelfInventory(), msg, cmd, ret);
                            reply.setNewVolumeInstallPath(ret.getNewVolumeInstallPath());
                            reply.setSnapshotInstallPath(ret.getSnapshotInstallPath());
                            reply.setSize(ret.getSize());
                        } else {
                            ErrorCode err = operr(ORG_ZSTACK_KVM_10062, "operation error, because:%s", ret.getError());
                            extEmitter.afterTakeSnapshotFailed((KVMHostInventory) getSelfInventory(), msg, cmd, ret, err);
                            reply.setError(err);
                        }
                        trigger.next();
                    }

                    @Override
                    public void fail(ErrorCode errorCode) {
                        extEmitter.afterTakeSnapshotFailed((KVMHostInventory) getSelfInventory(), msg, cmd, null, errorCode);
                        reply.setError(errorCode);
                        trigger.fail(errorCode);
                    }
                });
            }
        }).done(new FlowDoneHandler(completion) {
            @Override
            public void handle(Map data) {
                bus.reply(msg, reply);
                completion.done();
            }
        }).error(new FlowErrorHandler(completion) {
            @Override
            public void handle(ErrorCode errCode, Map data) {
                reply.setError(errCode);
                bus.reply(msg, reply);
                completion.done();
            }
        }).start();
    }

    private void syncSnapshotMetadataAfterHypervisorSuccess(TakeSnapshotOnHypervisorMsg msg, TakeSnapshotResponse ret) {
        VolumeInventory volume = msg.getVolume();
        if (volume == null || msg.getSnapshotName() == null) {
            return;
        }

        VolumeSnapshotInventory snapshot = new VolumeSnapshotInventory();
        snapshot.setUuid(msg.getSnapshotName());
        snapshot.setVolumeUuid(volume.getUuid());
        snapshot.setPrimaryStorageUuid(volume.getPrimaryStorageUuid());
        snapshot.setPrimaryStorageInstallPath(ret.getSnapshotInstallPath());
        snapshot.setType(VolumeSnapshotConstant.HYPERVISOR_SNAPSHOT_TYPE.toString());
        snapshot.setStatus(VolumeSnapshotStatus.Ready.toString());
        snapshot.setSize(ret.getSize());
        snapshot.setFormat(volume.getFormat());

        for (VolumeSnapshotDBSyncExtensionPoint ext : pluginRgty.getExtensionList(VolumeSnapshotDBSyncExtensionPoint.class)) {
            ext.syncVolumeSnapshotDBAfterTakeSnapshot(volume, snapshot, ret.getNewVolumeInstallPath());
        }
    }

    @Transactional(readOnly = true)
    private ErrorCode checkKvmModuleParametersForMigration(MigrateStruct s) {
        return new KvmMigrationCompatibility.ModuleParameters(s.vmUuid, s.srcHostUuid,
                Collections.singletonList(s.dstHostUuid)).check(s.dstHostUuid);
    }

    private void migrateVm(final MigrateStruct s, final Completion completion) {
        final TaskProgressRange parentStage = getTaskStage();
        final TaskProgressRange MIGRATE_VM_STAGE = new TaskProgressRange(0, 90);

        final String dstHostMigrateIp, dstHostMnIp, dstHostUuid;
        final String vmUuid;
        final StorageMigrationPolicy storageMigrationPolicy;
        final boolean migrateFromDestination;
        final String srcHostMigrateIp, srcHostMnIp, srcHostUuid;

        vmUuid = s.vmUuid;
        dstHostMigrateIp = s.dstHostMigrateIp;
        dstHostMnIp = s.dstHostMnIp;
        dstHostUuid = s.dstHostUuid;

        storageMigrationPolicy = s.storageMigrationPolicy;
        migrateFromDestination = s.migrateFromDestition;
        srcHostMigrateIp = s.srcHostMigrateIp;
        srcHostMnIp = s.srcHostMnIp;
        srcHostUuid = s.srcHostUuid;

        SimpleQuery<VmInstanceVO> q = dbf.createQuery(VmInstanceVO.class);
        q.select(VmInstanceVO_.internalId);
        q.add(VmInstanceVO_.uuid, Op.EQ, vmUuid);
        final Long vmInternalId = q.findValue();

        List<VmNicVO> nics = Q.New(VmNicVO.class).eq(VmNicVO_.vmInstanceUuid, s.vmUuid).list();
        List<NicTO> nicTos = VmNicInventory.valueOf(nics).stream().map(this::completeNicInfo).collect(Collectors.toList());
        // Live migration preserves the running XML, including its NIC models.
        // A pending model change in the database is applied on the next device rebuild.

        FlowChain chain = FlowChainBuilder.newShareFlowChain();
        chain.setName(String.format("migrate-vm-%s-on-kvm-host-%s", vmUuid, self.getUuid()));
        chain.then(new ShareFlow() {
            @Override
            public void setup() {
                flow(new NoRollbackFlow() {
                    String __name__ = "check-kvm-module-parameters-before-migrate";

                    @Override
                    public boolean skip(Map data) {
                        return !KvmMigrationCompatibility.isEnabled() || Objects.equals(srcHostUuid, dstHostUuid)
                                || VmInstanceState.Stopped.toString().equals(s.vmState);
                    }

                    @Override
                    public void run(FlowTrigger trigger, Map data) {
                        ErrorCode error = checkKvmModuleParametersForMigration(s);
                        if (error != null) {
                            trigger.fail(error);
                            return;
                        }
                        trigger.next();
                    }
                });

                flow(new NoRollbackFlow() {
                    String __name__ = "clean-firmware-flash-before-migrate";

                    @Override
                    public void run(final FlowTrigger trigger, Map data) {
                        CleanVmFirmwareFlashCmd cmd = new CleanVmFirmwareFlashCmd();
                        cmd.vmUuid = vmUuid;

                        String url = buildAgentUrl(dstHostMnIp, KVMConstant.CLEAN_FIRMWARE_FLASH);
                        new Http<>(url, cmd, AgentResponse.class).call(dstHostUuid, new ReturnValueCompletion<AgentResponse>(trigger) {
                            @Override
                            public void success(AgentResponse ret) {
                                if (!ret.isSuccess()) {
                                    logger.warn(String.format("failed to clean VM[uuid:%s]'s firmware flash, %s", vmUuid, ret.getError()));
                                }

                                trigger.next();
                            }

                            @Override
                            public void fail(ErrorCode errorCode) {
                                logger.warn(String.format("failed to clean VM[uuid:%s]'s firmware flash, %s", vmUuid, errorCode));
                                trigger.next();
                            }
                        });
                    }
                });

                flow(new NoRollbackFlow() {
                    String __name__ = "migrate-vm";

                    @Override
                    public void run(final FlowTrigger trigger, Map data) {
                        TaskProgressRange stage = markTaskStage(parentStage, MIGRATE_VM_STAGE);

                        boolean autoConverge;
                        if (s.strategy != null) {
                            autoConverge = s.strategy.equals("auto-converge");
                        } else {
                            autoConverge = rcf.getResourceConfigValue(KVMGlobalConfig.MIGRATE_AUTO_CONVERGE, vmUuid, Boolean.class);
                        }

                        boolean xbzrle = KVMGlobalConfig.MIGRATE_XBZRLE.value(Boolean.class);

                        String migrateAgentUuid = migrateFromDestination ? dstHostUuid : srcHostUuid;
                        MigrateVmCmd cmd = new MigrateVmCmd();
                        ResourceConfig memorySharing = rcf.getResourceConfig("vmMemory.memory.backing.share.pages");
                        if (memorySharing != null) {
                            Boolean sharing = memorySharing.getResourceConfigValue(vmUuid, Boolean.class);
                            if (sharing != null) {
                                // A user XML Hook owns its memoryBacking policy. Otherwise the
                                // current configuration replaces a stale nosharepages from start.
                                boolean hookBound = Q.New(XmlHookVmInstanceRefVO.class)
                                        .eq(XmlHookVmInstanceRefVO_.vmInstanceUuid, vmUuid).isExists();
                                if (!hookBound) {
                                    cmd.setNoSharePages(!sharing);
                                    ErrorCode compatibility = upgradeChecker.checkAgentHttpParamChanges(
                                            migrateAgentUuid, MigrateVmCmd.class.getName(), cmd);
                                    if (compatibility != null) {
                                        cmd.setNoSharePages(null);
                                    }
                                }
                            }
                        }

                        cmd.setDestHostIp(dstHostMigrateIp);
                        cmd.setSrcHostIp(srcHostMigrateIp);
                        cmd.setDestHostManagementIp(dstHostMnIp);
                        cmd.setSrcHostManagementIp(srcHostMnIp);
                        cmd.setMigrateFromDestination(migrateFromDestination);
                        cmd.setStorageMigrationPolicy(storageMigrationPolicy == null ? null : storageMigrationPolicy.toString());
                        cmd.setVmUuid(vmUuid);
                        cmd.setAutoConverge(autoConverge);
                        cmd.setXbzrle(xbzrle);
                        cmd.setVdpaPaths((List<String>) data.get("vDPA_paths"));
                        cmd.setUseNuma(rcf.getResourceConfigValue(VmGlobalConfig.NUMA, vmUuid, Boolean.class));
                        cmd.setReload(s.reload);
                        cmd.setDownTime(s.downTime);
                        cmd.setBandwidth(s.bandwidth);
                        cmd.setNics(nicTos);
                        cmd.setUseTls(KVMGlobalConfig.LIBVIRT_TLS_ENABLED.value(Boolean.class)
                                && rcf.getResourceConfigValue(KVMGlobalConfig.RECONNECT_HOST_RESTART_LIBVIRTD_SERVICE, self.getUuid(), Boolean.class));

                        if (s.diskMigrationMap != null) {
                            Map<String, VolumeTO> diskMigrationMap = new HashMap<>();
                            new SQLBatch() {
                                @Override
                                protected void scripts() {
                                    s.diskMigrationMap.forEach((oldVolumeInstallPath, newVolumeUuid) -> {
                                        VolumeVO vo = findByUuid(newVolumeUuid, VolumeVO.class);
                                        diskMigrationMap.put(oldVolumeInstallPath,
                                                VolumeTO.valueOf(VolumeInventory.valueOf(vo), (KVMHostInventory) getSelfInventory()));
                                    });
                                }
                            }.execute();
                            cmd.setDisks(diskMigrationMap);
                        }

                        KVMHostInventory srcHost = KVMHostInventory.valueOf(dbf.findByUuid(srcHostUuid, KVMHostVO.class));
                        KVMHostInventory destHost = KVMHostInventory.valueOf(dbf.findByUuid(dstHostUuid, KVMHostVO.class));
                        VmInstanceVO vm = dbf.findByUuid(vmUuid, VmInstanceVO.class);
                        Map<String, VolumeTO> notMigrateDisks = new HashMap<>();
                        for (VolumeInventory volume : VolumeInventory.valueOf(vm.getAllDiskVolumes())) {
                            String srcInstallPath = VolumeTO.valueOf(volume, srcHost).getInstallPath();
                            if (StringUtils.isEmpty(srcInstallPath) || (cmd.getDisks() != null && cmd.getDisks().containsKey(srcInstallPath))) {
                                continue;
                            }
                            notMigrateDisks.put(srcInstallPath, VolumeTO.valueOf(volume, destHost, vm.getPlatform(), true));
                        }
                        cmd.setNotMigrateDisks(notMigrateDisks);

                        String migrateUrl = buildAgentUrl(
                                migrateFromDestination ? dstHostMnIp : srcHostMnIp,
                                KVMConstant.KVM_MIGRATE_VM_PATH);
                        memoryLifecycleHooks.prepareMigrationCommand(cmd, srcHostUuid, dstHostUuid, new Completion(trigger) {
                            @Override public void success() {
                                new Http<>(migrateUrl, cmd, MigrateVmResponse.class).call(migrateAgentUuid, new ReturnValueCompletion<MigrateVmResponse>(trigger) {
                                    @Override
                                    public void success(MigrateVmResponse ret) {
                                        memoryLifecycleHooks.recordDirectMigrationResult(vmUuid, cmd.getSwapDirect(), ret.getSwapDirect(), true);
                                        boolean directFailed = MemoryLifecycleHooks.directMigrationFailed(cmd.getSwapDirect(), ret.getSwapDirect(), ret.getError());
                                        if (!ret.isSuccess() && directFailed && MemoryLifecycleHooks.sourceMemoryUnreadable(ret.getError())) {
                                            trigger.fail(err(ORG_ZSTACK_KVM_10168, HostErrors.FAILED_TO_MIGRATE_VM_ON_HYPERVISOR,
                                                    "Migration of VM [uuid:%s] from host [uuid:%s, ip:%s] to host [ip:%s] failed: %s. The swap disk or writeback disk of the source host cannot read part of the memory of the VM. The VM is still running on the source host, but it hangs or stops when it uses that memory. Back up the important data in the VM first, then check the disk, and stop and start the VM again as soon as possible. Do not set memory.swapDirect.enabled to false and migrate the VM the ordinary way: it would stop at once.",
                                                    vmUuid, srcHostUuid, srcHostMigrateIp, dstHostMigrateIp, ret.getError()));
                                        } else if (!ret.isSuccess() && directFailed) {
                                            // Failed after the cold-page direct transfer began: name it, and tell how to avoid it.
                                            trigger.fail(err(ORG_ZSTACK_KVM_10167, HostErrors.FAILED_TO_MIGRATE_VM_ON_HYPERVISOR,
                                                    "Cold-page direct migration of VM [uuid:%s] from host [uuid:%s, ip:%s] to host [ip:%s] failed: %s. The VM is still running on the source host. If it fails again, set memory.swapDirect.enabled to false for the cluster or host and migrate again; the VM will then migrate the ordinary way.",
                                                    vmUuid, srcHostUuid, srcHostMigrateIp, dstHostMigrateIp, ret.getError()));
                                        } else if (!ret.isSuccess()) {
                                            ErrorCode err = err(ORG_ZSTACK_KVM_10063, HostErrors.FAILED_TO_MIGRATE_VM_ON_HYPERVISOR,
                                                    "failed to migrate vm[uuid:%s] from kvm host[uuid:%s, ip:%s] to dest host[ip:%s], %s",
                                                    vmUuid, srcHostUuid, srcHostMigrateIp, dstHostMigrateIp, ret.getError()
                                            );

                                            trigger.fail(err);
                                        } else {
                                            String[] memory = memoryLifecycleHooks.migrationOutcome(vmUuid, cmd.getSwapDirect(), ret.getSwapDirect());
                                            if (memory != null) {
                                                s.memoryMigrationMethod = memory[0];
                                                s.memoryMigrationFallbackReason = memory[1];
                                            }
                                            String info = String.format("successfully migrated vm[uuid:%s] from kvm host[uuid:%s, ip:%s] to dest host[ip:%s]",
                                                    vmUuid, srcHostUuid, srcHostMigrateIp, dstHostMigrateIp);
                                            logger.debug(info);

                                            reportProgress(stage.getEnd().toString());
                                            trigger.next();
                                        }
                                    }

                                    @Override
                                    public void fail(ErrorCode errorCode) {
                                        // Reconcile only calls drained after agent restart or a missing agent job.
                                        if (!ORG_ZSTACK_CORE_REST_10013.equals(errorCode.getGlobalErrorCode())
                                                && !ORG_ZSTACK_KVM_10124.equals(errorCode.getGlobalErrorCode())) {
                                            trigger.fail(errorCode);
                                            return;
                                        }

                                        // The agent may have finished migrating before its callback was lost.
                                        CheckVmStateOnHypervisorMsg check = new CheckVmStateOnHypervisorMsg();
                                        check.setVmInstanceUuids(Collections.singletonList(vmUuid));
                                        check.setHostUuid(dstHostUuid);
                                        check.setTimeout(TimeUnit.SECONDS.toMillis(30));
                                        bus.makeTargetServiceIdByResourceUuid(check, HostConstant.SERVICE_ID, dstHostUuid);
                                        ErrorCode failure = err(ORG_ZSTACK_KVM_10063,
                                                HostErrors.FAILED_TO_MIGRATE_VM_ON_HYPERVISOR, errorCode,
                                                "failed to migrate vm[uuid:%s] from kvm host[uuid:%s, ip:%s] to dest host[ip:%s], %s",
                                                vmUuid, srcHostUuid, srcHostMigrateIp, dstHostMigrateIp, errorCode.getDetails());
                                        bus.send(check, new CloudBusCallBack(trigger) {
                                            @Override
                                            public void run(MessageReply reply) {
                                                if (!reply.isSuccess()) {
                                                    trigger.fail(failure);
                                                    return;
                                                }

                                                CheckVmStateOnHypervisorReply rsp = reply.castReply();
                                                String state = rsp.getStates() == null ? null : rsp.getStates().get(vmUuid);
                                                if (VmInstanceState.Running.toString().equals(state)) {
                                                    String[] memory = memoryLifecycleHooks.recoveredMigrationOutcome(vmUuid);
                                                    if (memory != null) {
                                                        s.memoryMigrationMethod = memory[0];
                                                        s.memoryMigrationFallbackReason = memory[1];
                                                    }
                                                    trigger.next();
                                                } else {
                                                    trigger.fail(failure);
                                                }
                                            }
                                        });
                                    }
                                });
                            }
                            @Override public void fail(ErrorCode errorCode) { trigger.fail(errorCode); }
                        });
                    }
                });

                flow(new NoRollbackFlow() {
                    String __name__ = "harden-vm-console-on-dst-host";

                    @Override
                    public void run(final FlowTrigger trigger, Map data) {
                        HardenVmConsoleCmd cmd = new HardenVmConsoleCmd();
                        cmd.vmInternalId = vmInternalId;
                        cmd.vmUuid = vmUuid;
                        cmd.hostManagementIp = dstHostMnIp;

                        String url = buildAgentUrl(dstHostMnIp, KVMConstant.KVM_HARDEN_CONSOLE_PATH);
                        new Http<>(url, cmd, AgentResponse.class).call(dstHostUuid, new ReturnValueCompletion<AgentResponse>(trigger) {
                            @Override
                            public void success(AgentResponse ret) {
                                if (!ret.isSuccess()) {
                                    //TODO: add GC
                                    logger.warn(String.format("failed to harden VM[uuid:%s]'s console, %s", vmUuid, ret.getError()));
                                }

                                trigger.next();
                            }

                            @Override
                            public void fail(ErrorCode errorCode) {
                                //TODO add GC
                                logger.warn(String.format("failed to harden VM[uuid:%s]'s console, %s", vmUuid, errorCode));
                                // continue
                                trigger.next();
                            }
                        });
                    }
                });

                flow(new NoRollbackFlow() {
                    String __name__ = "delete-vm-console-firewall-on-source-host";

                    @Override
                    public void run(final FlowTrigger trigger, Map data) {
                        DeleteVmConsoleFirewallCmd cmd = new DeleteVmConsoleFirewallCmd();
                        cmd.vmInternalId = vmInternalId;
                        cmd.vmUuid = vmUuid;
                        cmd.hostManagementIp = srcHostMnIp;

                        String url = buildAgentUrl(srcHostMnIp, KVMConstant.KVM_DELETE_CONSOLE_FIREWALL_PATH);
                        new Http<>(url, cmd, AgentResponse.class).call(new ReturnValueCompletion<AgentResponse>(trigger) {
                            @Override
                            public void success(AgentResponse ret) {
                                if (!ret.isSuccess()) {
                                    logger.warn(String.format("failed to delete console firewall rule for the vm[uuid:%s] on" +
                                            " the source host[uuid:%s, ip:%s], %s", vmUuid, srcHostUuid, srcHostMigrateIp, ret.getError()));
                                }

                                trigger.next();
                            }

                            @Override
                            public void fail(ErrorCode errorCode) {
                                //TODO
                                logger.warn(String.format("failed to delete console firewall rule for the vm[uuid:%s] on" +
                                        " the source host[uuid:%s, ip:%s], %s", vmUuid, srcHostUuid, srcHostMigrateIp, errorCode));
                                trigger.next();
                            }
                        });
                    }
                });

                done(new FlowDoneHandler(completion) {
                    @Override
                    public void handle(Map data) {
                        String info = String.format("successfully migrated vm[uuid:%s] from kvm host[uuid:%s, ip:%s] to dest host[ip:%s]",
                                vmUuid, srcHostUuid, srcHostMigrateIp, dstHostMigrateIp);
                        logger.debug(info);
                        reportProgress(parentStage.getEnd().toString());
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

    private void handle(final MigrateVmOnHypervisorMsg msg) {
        inQueue().name(String.format("migrate-vm-on-kvm-%s", self.getUuid()))
                .asyncBackup(msg)
                .run(chain -> migrateVm(msg, new NoErrorCompletion(chain) {
                    @Override
                    public void done() {
                        chain.next();
                    }
                }));
    }

    class MigrateStruct {
        String vmUuid;
        String vmState;
        String dstHostMigrateIp;
        String strategy;
        Integer downTime;
        String dstHostMnIp;
        String dstHostUuid;
        StorageMigrationPolicy storageMigrationPolicy;
        boolean migrateFromDestition;
        String srcHostMigrateIp;
        String srcHostMnIp;
        String srcHostUuid;
        Map<String, String> diskMigrationMap;
        boolean reload;
        long bandwidth;
        String memoryMigrationMethod;
        String memoryMigrationFallbackReason;
    }

    private MigrateStruct buildMigrateStuct(final MigrateVmOnHypervisorMsg msg){
        MigrateStruct s = new MigrateStruct();
        s.vmUuid = msg.getVmInventory().getUuid();
        s.vmState = msg.getVmInventory().getState();
        s.srcHostUuid = msg.getSrcHostUuid();
        s.dstHostUuid = msg.getDestHostInventory().getUuid();
        s.storageMigrationPolicy = msg.getStorageMigrationPolicy();
        s.migrateFromDestition = msg.isMigrateFromDestination();
        s.strategy = msg.getStrategy();
        s.downTime = msg.getDownTime();
        s.diskMigrationMap = msg.getDiskMigrationMap();
        s.reload = msg.isReload();
        s.bandwidth = msg.getBandwidth();

        MigrateNetworkExtensionPoint.MigrateInfo migrateIpInfo = null;
        for (MigrateNetworkExtensionPoint ext: pluginRgty.getExtensionList(MigrateNetworkExtensionPoint.class)) {
            MigrateNetworkExtensionPoint.MigrateInfo r = ext.getMigrationAddressForVM(s.srcHostUuid, s.dstHostUuid);
            if (r == null) {
                continue;
            }

            migrateIpInfo = r;
        }

        s.dstHostMnIp = msg.getDestHostInventory().getManagementIp();
        s.dstHostMigrateIp = migrateIpInfo == null ? s.dstHostMnIp : migrateIpInfo.dstMigrationAddress;
        s.srcHostMnIp = Q.New(HostVO.class).eq(HostVO_.uuid, msg.getSrcHostUuid()).select(HostVO_.managementIp).findValue();
        s.srcHostMigrateIp = migrateIpInfo == null ? s.srcHostMnIp : migrateIpInfo.srcMigrationAddress;
        return s;
    }

    private void migrateVm(final MigrateVmOnHypervisorMsg msg, final NoErrorCompletion completion) {
        checkStatus();

        MigrateStruct s = buildMigrateStuct(msg);

        final MigrateVmOnHypervisorReply reply = new MigrateVmOnHypervisorReply();
        migrateVm(s, new Completion(msg, completion) {
            @Override
            public void success() {
                reply.setMemoryMigrationMethod(s.memoryMigrationMethod);
                reply.setMemoryMigrationFallbackReason(s.memoryMigrationFallbackReason);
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

    private void handle(final VmUpdateNicOnHypervisorMsg msg) {
        inQueue().name(String.format("update-nic-on-kvm-%s", self.getUuid()))
                .asyncBackup(msg)
                .run(chain -> updateNic(msg, new NoErrorCompletion(chain) {
                    @Override
                    public void done() {
                        chain.next();
                    }
                }));
    }

    private void updateNic(VmUpdateNicOnHypervisorMsg msg, NoErrorCompletion completion) {
        checkStateAndStatus();
        final VmUpdateNicOnHypervisorReply reply = new VmUpdateNicOnHypervisorReply();

        List<VmNicVO> nics = new ArrayList<>();
        if (msg.getNicsUuid().isEmpty()) {
            nics = Q.New(VmNicVO.class).eq(VmNicVO_.vmInstanceUuid, msg.getVmInstanceUuid()).list();
        } else {
            for (String nicUuid : msg.getNicsUuid()) {
                nics.add(dbf.findByUuid(nicUuid, VmNicVO.class));
            }
        }


        checkCleanTraffic(msg.getVmInstanceUuid());

        UpdateNicCmd cmd = new UpdateNicCmd();
        cmd.setVmInstanceUuid(msg.getVmInstanceUuid());
        cmd.setNics(VmNicInventory.valueOf(nics).stream().map(this::completeNicInfo).collect(Collectors.toList()));
        cmd.setAccountUuid(accountMgr.getOwnerAccountUuidOfResource(cmd.getVmInstanceUuid()));

        KVMHostInventory inv = (KVMHostInventory) getSelfInventory();
        for (KVMPreUpdateNicExtensionPoint ext : pluginRgty.getExtensionList(KVMPreUpdateNicExtensionPoint.class)) {
            ext.preUpdateNic(inv, cmd);
        }

        try {
            for (NicTO nic : cmd.getNics()) {
                KVMNicDriverValidator.validate(nic, cmd.getAddons(), nicManager.getSupportNicDriverTypes());
            }
        } catch (OperationFailureException e) {
            reply.setError(e.getErrorCode());
            bus.reply(msg, reply);
            completion.done();
            return;
        }

        new Http<>(updateNicPath, cmd, AttachNicResponse.class).call(new ReturnValueCompletion<AttachNicResponse>(msg, completion) {
            @Override
            public void success(AttachNicResponse ret) {
                if (!ret.isSuccess()) {
                    reply.setError(operr(ORG_ZSTACK_KVM_10064, "failed to update nic[vm:%s] on kvm host[uuid:%s, ip:%s]," +
                                    "because %s", msg.getVmInstanceUuid(), self.getUuid(), self.getManagementIp(), ret.getError()));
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

    private void handle(final VmAttachNicOnHypervisorMsg msg) {
        boolean running = Q.New(VmInstanceVO.class)
                .eq(VmInstanceVO_.uuid, msg.getNicInventory().getVmInstanceUuid())
                .notNull(VmInstanceVO_.hostUuid)
                .notEq(VmInstanceVO_.state, VmInstanceState.Recovering)
                .isExists();
        if (!running) {
            logger.debug(String.format("Skip attach nic[uuid=%s] on hypervisor: VM[uuid=%s] is not running",
                    msg.getNicInventory().getUuid(), msg.getNicInventory().getVmInstanceUuid()));
            bus.reply(msg, new VmAttachNicOnHypervisorReply());
            return;
        }

        inQueue().name(String.format("attach-nic-on-kvm-%s", self.getUuid()))
                .asyncBackup(msg)
                .run(chain -> attachNic(msg, new NoErrorCompletion(chain) {
                    @Override
                    public void done() {
                        chain.next();
                    }
                }));
    }

    protected void attachNic(final VmAttachNicOnHypervisorMsg msg, final NoErrorCompletion completion) {
        checkStateAndStatus();

        checkCleanTraffic(msg.getNicInventory().getVmInstanceUuid());

        NicTO to = completeNicInfo(msg.getNicInventory());

        final VmAttachNicOnHypervisorReply reply = new VmAttachNicOnHypervisorReply();
        AttachNicCommand cmd = new AttachNicCommand();
        cmd.setVmUuid(msg.getNicInventory().getVmInstanceUuid());
        cmd.setNic(to);
        cmd.setAccountUuid(accountMgr.getOwnerAccountUuidOfResource(cmd.getVmUuid()));

        KVMHostInventory inv = (KVMHostInventory) getSelfInventory();
        for (KvmPreAttachNicExtensionPoint ext : pluginRgty.getExtensionList(KvmPreAttachNicExtensionPoint.class)) {
            ext.preAttachNicExtensionPoint(inv, cmd);
        }

        try {
            KVMNicDriverValidator.validate(cmd.getNic(), cmd.getAddons(), nicManager.getSupportNicDriverTypes());
        } catch (OperationFailureException e) {
            reply.setError(e.getErrorCode());
            bus.reply(msg, reply);
            completion.done();
            return;
        }

        new Http<>(attachNicPath, cmd, AttachNicResponse.class).call(new ReturnValueCompletion<AttachNicResponse>(msg, completion) {
            @Override
            public void success(AttachNicResponse ret) {
                if (ret.isSuccess() && VmSystemTags.USER_VM_VF_BOND.hasTag(to.getUuid()) &&
                        (ret.getVirtualDeviceInfoList() == null || ret.getVirtualDeviceInfoList().size() != 2 ||
                         ret.getVirtualDeviceInfoList().stream().noneMatch(info ->
                                 VmNicHelper.getVfSecondaryDeviceUuid(to.getUuid()).equals(info.getResourceUuid())))) {
                    ret.setSuccess(false);
                    ret.setError("KVM agent did not confirm both VF devices; check agent version and clean up residual devices before retrying");
                    ret.setVfBondCleanupRequired(true);
                }
                if (!ret.isSuccess()) {
                    if (ret.getError().contains("Device or resource busy")) {
                        reply.setError(operr(ORG_ZSTACK_KVM_10065, "failed to attach nic[uuid:%s, vm:%s] on kvm host[uuid:%s, ip:%s]," +
                                        "because %s, please try again or delete device[%s] by yourself", msg.getNicInventory().getUuid(), msg.getNicInventory().getVmInstanceUuid(),
                                self.getUuid(), self.getManagementIp(), ret.getError(), msg.getNicInventory().getInternalName()));
                    } else {
                        reply.setError(operr(ORG_ZSTACK_KVM_10066, "failed to attach nic[uuid:%s, vm:%s] on kvm host[uuid:%s, ip:%s]," +
                                        "because %s", msg.getNicInventory().getUuid(), msg.getNicInventory().getVmInstanceUuid(),
                                self.getUuid(), self.getManagementIp(), ret.getError()));
                    }
                }

                if (ret.isVfBondCleanupRequired()) {
                    markVfBondCleanupRequired(to.getUuid(), reply);
                }

                try {
                    if (ret.isSuccess() && ret.getVirtualDeviceInfoList() != null && !ret.getVirtualDeviceInfoList().isEmpty()) {
                        ret.getVirtualDeviceInfoList().forEach(info -> vidm.createOrUpdateVmDeviceAddress(
                                info.getResourceUuid() == null ? msg.getNicInventory().getUuid() : info.getResourceUuid(),
                                info.getDeviceAddress(), msg.getNicInventory().getVmInstanceUuid(),
                                null, null));
                    }
                } catch (Exception ex) {
                    if (!VmSystemTags.USER_VM_VF_BOND.hasTag(to.getUuid())) {
                        // Preserve the ordinary NIC's successful host-attach result.
                        logger.warn(String.format("failed to record device address for nic[uuid:%s]", to.getUuid()), ex);
                        replyAttachNic(msg, reply, completion);
                        return;
                    }
                    reply.setError(operr(ORG_ZSTACK_KVM_10066, "failed to record VF bond device addresses: %s", ex.getMessage()));
                    DetachNicCommand rollbackCmd = new DetachNicCommand();
                    rollbackCmd.setVmUuid(cmd.getVmUuid());
                    rollbackCmd.setNic(to);
                    new Http<>(detachNicPath, rollbackCmd, DetachNicRsp.class).call(new ReturnValueCompletion<DetachNicRsp>(msg, completion) {
                        @Override
                        public void success(DetachNicRsp rollbackRsp) {
                            if (!rollbackRsp.isSuccess()) {
                                markVfBondCleanupRequired(to.getUuid(), reply);
                            }
                            replyAttachNic(msg, reply, completion);
                        }

                        @Override
                        public void fail(ErrorCode errorCode) {
                            markVfBondCleanupRequired(to.getUuid(), reply);
                            replyAttachNic(msg, reply, completion);
                        }
                    });
                    return;
                }

                replyAttachNic(msg, reply, completion);
            }

            @Override
            public void fail(ErrorCode errorCode) {
                reply.setError(errorCode);
                if (to.getExtraPciDeviceAddresses() != null && !to.getExtraPciDeviceAddresses().isEmpty()) {
                    markVfBondCleanupRequired(to.getUuid(), reply);
                }
                replyAttachNic(msg, reply, completion);
            }
        });
    }


    private void markVfBondCleanupRequired(String nicUuid, VmAttachNicOnHypervisorReply reply) {
        try {
            SystemTagCreator creator = VmSystemTags.VF_BOND_CLEANUP_REQUIRED.newSystemTagCreator(nicUuid);
            creator.ignoreIfExisting = true;
            creator.create();
        } catch (Exception ex) {
            logger.warn(String.format("failed to mark VF bond nic[uuid:%s] as requiring cleanup", nicUuid), ex);
            reply.setError(operr(ORG_ZSTACK_KVM_10066,
                    "failed to mark VF bond nic[uuid:%s] as requiring cleanup: %s; check residual devices before retrying",
                    nicUuid, ex.getMessage()).causedBy(reply.getError()));
        }
    }

    private void replyAttachNic(VmAttachNicOnHypervisorMsg msg, VmAttachNicOnHypervisorReply reply,
                                NoErrorCompletion completion) {
        try {
            bus.reply(msg, reply);
        } catch (Exception ex) {
            // Do not let the HTTP wrapper re-enter fail() after this callback has completed.
            logger.warn(String.format("failed to reply to attach nic[uuid:%s]", msg.getNicInventory().getUuid()), ex);
        } finally {
            completion.done();
        }
    }

    private void handle(DetachVolumeFromVmOnHypervisorMsg msg) {
        VmInstanceState state = Q.New(VmInstanceVO.class)
                .eq(VmInstanceVO_.uuid, msg.getVmInventory().getUuid())
                .select(VmInstanceVO_.state)
                .findValue();
        if (Objects.equals(state, VmInstanceState.Stopped) || Objects.equals(state, VmInstanceState.Recovering)) {
            logger.debug(String.format("skip detach volume[uuid=%s] on hypervisor when VM[uuid=%s] is stopped",
                    msg.getInventory().getUuid(), msg.getVmInventory().getUuid()));
            bus.reply(msg, new DetachVolumeFromVmOnHypervisorReply());
            return;
        }

        inQueue().name(String.format("detach-volume-on-kvm-%s", self.getUuid()))
                .asyncBackup(msg)
                .run(chain -> detachVolume(msg, new NoErrorCompletion(chain) {
                    @Override
                    public void done() {
                        chain.next();
                    }
                }));
    }

    protected void detachVolume(final DetachVolumeFromVmOnHypervisorMsg msg, final NoErrorCompletion completion) {
        checkStateAndStatus();

        final VolumeInventory vol = msg.getInventory();
        final VmInstanceInventory vm = msg.getVmInventory();
        VolumeTO to = VolumeTO.valueOfWithOutExtension(vol, (KVMHostInventory) getSelfInventory(), vm.getPlatform());

        final DetachVolumeFromVmOnHypervisorReply reply = new DetachVolumeFromVmOnHypervisorReply();
        final DetachDataVolumeCmd cmd = new DetachDataVolumeCmd();
        cmd.setVolume(to);
        cmd.setVmUuid(vm.getUuid());
        extEmitter.beforeDetachVolume((KVMHostInventory) getSelfInventory(), vm, vol, cmd);

        new Http<>(detachDataVolumePath, cmd, DetachDataVolumeResponse.class).call(new ReturnValueCompletion<DetachDataVolumeResponse>(msg, completion) {
            @Override
            public void success(DetachDataVolumeResponse ret) {
                if (!ret.isSuccess()) {
                    ErrorCode err = operr(ORG_ZSTACK_KVM_10067, "failed to detach data volume[uuid:%s, installPath:%s] from vm[uuid:%s, name:%s] on kvm host[uuid:%s, ip:%s], because %s",
                            vol.getUuid(), vol.getInstallPath(), vm.getUuid(), vm.getName(), getSelf().getUuid(), getSelf().getManagementIp(), ret.getError());
                    reply.setError(err);
                    extEmitter.detachVolumeFailed((KVMHostInventory) getSelfInventory(), vm, vol, cmd, reply.getError());
                    bus.reply(msg, reply);
                    completion.done();
                } else {
                    extEmitter.afterDetachVolume((KVMHostInventory) getSelfInventory(), vm, vol, cmd);
                    bus.reply(msg, reply);
                    completion.done();
                }
            }

            @Override
            public void fail(ErrorCode err) {
                reply.setError(err);
                extEmitter.detachVolumeFailed((KVMHostInventory) getSelfInventory(), vm, vol, cmd, reply.getError());
                bus.reply(msg, reply);
                completion.done();
            }
        });
    }

    private void handle(final AttachVolumeToVmOnHypervisorMsg msg) {
        if (!allowToAttachVolumeOnHypervisor(msg)) {
            bus.reply(msg, new AttachVolumeToVmOnHypervisorReply());
            return;
        }

        inQueue().name(String.format("attach-volume-on-kvm-%s", self.getUuid()))
                .asyncBackup(msg)
                .run(chain -> attachVolume(msg, new NoErrorCompletion(chain) {
                    @Override
                    public void done() {
                        chain.next();
                    }
                }));
    }

    private boolean allowToAttachVolumeOnHypervisor(AttachVolumeToVmOnHypervisorMsg msg) {
        final String state = msg.getVmInventory().getState();
        final boolean skipped = skipOperations.isOperationAllowed(msg.getClass().getName(), state);
        if (skipped) {
            logger.debug(String.format(
                    "Skip attach volume[uuid=%s] on hypervisor: state of VM[uuid=%s] is %s",
                    msg.getInventory().getUuid(), msg.getVmInventory().getUuid(), state));
            return false;
        }

        boolean allowed = allowedOperations.isOperationAllowed(msg.getClass().getName(), state);
        if (!allowed) {
            ErrorCode errorCode = err(ORG_ZSTACK_KVM_10068, VmErrors.ATTACH_VOLUME_ERROR,
                        "In the hypervisorType[%s], attach volume is not allowed in the current vm instance state[%s].",
                        self.getHypervisorType(), state);
            throw new OperationFailureException(errorCode);
        }

        return true;
    }

    static String computeWwnIfAbsent(String volumeUUid) {
        String wwn;
        String tag = KVMSystemTags.VOLUME_WWN.getTag(volumeUUid);
        if (tag != null) {
            wwn = KVMSystemTags.VOLUME_WWN.getTokenByTag(tag, KVMSystemTags.VOLUME_WWN_TOKEN);
        } else {
            wwn = new WwnUtils().getRandomWwn();
            SystemTagCreator creator = KVMSystemTags.VOLUME_WWN.newSystemTagCreator(volumeUUid);
            creator.inherent = true;
            creator.setTagByTokens(Collections.singletonMap(KVMSystemTags.VOLUME_WWN_TOKEN, wwn));
            creator.create();
        }

        DebugUtils.Assert(new WwnUtils().isValidWwn(wwn), String.format("Not a valid wwn[%s] for volume[uuid:%s]", wwn, volumeUUid));
        return wwn;
    }

    private String makeAndSaveVmSystemSerialNumber(String vmUuid) {
        String serialNumber;
        String tag = VmSystemTags.VM_SYSTEM_SERIAL_NUMBER.getTag(vmUuid);
        if (tag != null) {
            serialNumber = VmSystemTags.VM_SYSTEM_SERIAL_NUMBER.getTokenByTag(tag, VmSystemTags.VM_SYSTEM_SERIAL_NUMBER_TOKEN);
        } else {
            SystemTagCreator creator = VmSystemTags.VM_SYSTEM_SERIAL_NUMBER.newSystemTagCreator(vmUuid);
            creator.ignoreIfExisting = true;
            creator.inherent = true;
            creator.setTagByTokens(map(e(VmSystemTags.VM_SYSTEM_SERIAL_NUMBER_TOKEN, UUID.randomUUID().toString())));
            SystemTagInventory inv = creator.create();
            serialNumber = VmSystemTags.VM_SYSTEM_SERIAL_NUMBER.getTokenByTag(inv.getTag(), VmSystemTags.VM_SYSTEM_SERIAL_NUMBER_TOKEN);
        }

        return serialNumber;
    }

    protected void attachVolume(final AttachVolumeToVmOnHypervisorMsg msg, final NoErrorCompletion completion) {
        checkStateAndStatus();
        KVMHostInventory host = (KVMHostInventory) getSelfInventory();

        final VolumeInventory vol = msg.getInventory();
        final VmInstanceInventory vm = msg.getVmInventory();
        VolumeTO to = VolumeTO.valueOfWithOutExtension(vol, host, vm.getPlatform());

        final AttachVolumeToVmOnHypervisorReply reply = new AttachVolumeToVmOnHypervisorReply();
        final AttachDataVolumeCmd cmd = new AttachDataVolumeCmd();
        cmd.setVolume(to);
        cmd.setVmUuid(msg.getVmInventory().getUuid());
        cmd.getAddons().put("attachedDataVolumes", VolumeTO.valueOf(msg.getAttachedDataVolumes(), host));
        Map data = new HashMap();
        extEmitter.beforeAttachVolume((KVMHostInventory) getSelfInventory(), vm, vol, cmd, data);
        new Http<>(attachDataVolumePath, cmd, AttachDataVolumeResponse.class).call(new ReturnValueCompletion<AttachDataVolumeResponse>(msg, completion) {
            @Override
            public void success(AttachDataVolumeResponse ret) {
                if (!ret.isSuccess()) {
                    reply.setError(operr(ORG_ZSTACK_KVM_10069, "failed to attach data volume[uuid:%s, installPath:%s] to vm[uuid:%s, name:%s]" +
                                    " on kvm host[uuid:%s, ip:%s], because %s", vol.getUuid(), vol.getInstallPath(), vm.getUuid(), vm.getName(),
                            getSelf().getUuid(), getSelf().getManagementIp(), ret.getError()));
                    extEmitter.attachVolumeFailed((KVMHostInventory) getSelfInventory(), vm, vol, cmd, reply.getError(), data);
                } else {
                    extEmitter.afterAttachVolume((KVMHostInventory) getSelfInventory(), vm, vol, cmd);
                    reply.setVirtualDeviceInfoList(ret.getVirtualDeviceInfoList());
                }
                bus.reply(msg, reply);
                completion.done();
            }

            @Override
            public void fail(ErrorCode err) {
                extEmitter.attachVolumeFailed((KVMHostInventory) getSelfInventory(), vm, vol, cmd, err, data);
                reply.setError(err);
                bus.reply(msg, reply);
                completion.done();
            }
        });
    }

    private void handle(final DestroyVmOnHypervisorMsg msg) {
        inQueue().name(String.format("destroy-vm-on-kvm-%s", self.getUuid()))
                .asyncBackup(msg)
                .run(chain -> destroyVm(msg, new NoErrorCompletion(chain) {
                    @Override
                    public void done() {
                        chain.next();
                    }
                }));
    }

    protected void destroyVm(final DestroyVmOnHypervisorMsg msg, final NoErrorCompletion completion) {
        checkStatus();

        final VmInstanceInventory vminv = msg.getVmInventory();

        DestroyVmCmd cmd = new DestroyVmCmd();
        cmd.setUuid(vminv.getUuid());
        cmd.setVmNics(vminv.getVmNics());
        if (msg.isKeepNvram()) {
            cmd.keepNvram = true;
            // A stray domain may be found on a host outside the VM's recorded placement.
            if (VmInstanceState.Destroyed.toString().equals(vminv.getState()) && !self.getUuid().equals(vminv.getLastHostUuid())) {
                KVMVmFirmwareFlashCleanup.recordFirmwareHosts(vminv.getUuid(), self.getUuid());
            }
        }

        try {
            extEmitter.beforeDestroyVmOnKvm(KVMHostInventory.valueOf(getSelf()), vminv, cmd);
        } catch (KVMException e) {
            ErrorCode err = operr(ORG_ZSTACK_KVM_10070, "failed to destroy vm[uuid:%s name:%s] on kvm host[uuid:%s, ip:%s], because %s", vminv.getUuid(), vminv.getName(),
                    self.getUuid(), self.getManagementIp(), e.getMessage());
            throw new OperationFailureException(err);
        }

        new Http<>(destroyVmPath, cmd, DestroyVmResponse.class).call(new ReturnValueCompletion<DestroyVmResponse>(msg, completion) {
            @Override
            public void success(DestroyVmResponse ret) {
                DestroyVmOnHypervisorReply reply = new DestroyVmOnHypervisorReply();
                if (!ret.isSuccess()) {
                    reply.setError(err(ORG_ZSTACK_KVM_10071, HostErrors.FAILED_TO_DESTROY_VM_ON_HYPERVISOR, "unable to destroy vm[uuid:%s,  name:%s] on kvm host [uuid:%s, ip:%s], because %s", vminv.getUuid(),
                            vminv.getName(), self.getUuid(), self.getManagementIp(), ret.getError()));
                    extEmitter.destroyVmOnKvmFailed(KVMHostInventory.valueOf(getSelf()), vminv, reply.getError());
                } else {
                    logger.debug(String.format("successfully destroyed vm[uuid:%s] on kvm host[uuid:%s]", vminv.getUuid(), self.getUuid()));
                    extEmitter.destroyVmOnKvmSuccess(KVMHostInventory.valueOf(getSelf()), vminv);
                }
                bus.reply(msg, reply);
                completion.done();
            }

            @Override
            public void fail(ErrorCode err) {
                DestroyVmOnHypervisorReply reply = new DestroyVmOnHypervisorReply();

                if (err.isError(SysErrors.HTTP_ERROR, SysErrors.IO_ERROR, SysErrors.TIMEOUT)) {
                    err = err(ORG_ZSTACK_KVM_10072, HostErrors.OPERATION_FAILURE_GC_ELIGIBLE, err, "unable to destroy a vm");
                }

                reply.setError(err);
                extEmitter.destroyVmOnKvmFailed(KVMHostInventory.valueOf(getSelf()), vminv, reply.getError());
                bus.reply(msg, reply);
                completion.done();
            }
        });
    }

    private void handle(final RebootVmOnHypervisorMsg msg) {
        inQueue().name(String.format("reboot-vm-on-kvm-%s", self.getUuid()))
                .asyncBackup(msg)
                .run(chain -> rebootVm(msg, new NoErrorCompletion(chain) {
                    @Override
                    public void done() {
                        chain.next();
                    }
                }));
    }

    private List<String> toKvmBootDev(List<String> order) {
        List<String> ret = new ArrayList<String>();
        for (String o : order) {
            if (VmBootDevice.HardDisk.toString().equals(o)) {
                ret.add(BootDev.hd.toString());
            } else if (VmBootDevice.CdRom.toString().equals(o)) {
                ret.add(BootDev.cdrom.toString());
            } else if (VmBootDevice.Network.toString().equals(o)) {
                ret.add(BootDev.network.toString());
            } else {
                throw new CloudRuntimeException(String.format("unknown boot device[%s]", o));
            }
        }

        return ret;
    }

    private void rebootVm(final RebootVmOnHypervisorMsg msg, final NoErrorCompletion completion) {
        checkStateAndStatus();
        final VmInstanceInventory vminv = msg.getVmInventory();

        try {
            extEmitter.beforeRebootVmOnKvm(KVMHostInventory.valueOf(getSelf()), vminv);
        } catch (KVMException e) {
            String err = String.format("failed to reboot vm[uuid:%s name:%s] on kvm host[uuid:%s, ip:%s], because %s", vminv.getUuid(), vminv.getName(),
                    self.getUuid(), self.getManagementIp(), e.getMessage());
            logger.warn(err, e);
            throw new OperationFailureException(operr(ORG_ZSTACK_KVM_10073, err));
        }

        RebootVmCmd cmd = new RebootVmCmd();
        long timeout = TimeUnit.MILLISECONDS.toSeconds(msg.getTimeout());
        cmd.setUuid(vminv.getUuid());
        cmd.setTimeout(timeout);
        cmd.setBootDev(toKvmBootDev(msg.getBootOrders()));
        new Http<>(rebootVmPath, cmd, RebootVmResponse.class).call(new ReturnValueCompletion<RebootVmResponse>(msg, completion) {
            @Override
            public void success(RebootVmResponse ret) {
                RebootVmOnHypervisorReply reply = new RebootVmOnHypervisorReply();
                if (!ret.isSuccess()) {
                    reply.setError(err(ORG_ZSTACK_KVM_10074, HostErrors.FAILED_TO_REBOOT_VM_ON_HYPERVISOR, "unable to reboot vm[uuid:%s, name:%s] on kvm host[uuid:%s, ip:%s], because %s", vminv.getUuid(),
                            vminv.getName(), self.getUuid(), self.getManagementIp(), ret.getError()));
                    extEmitter.rebootVmOnKvmFailed(KVMHostInventory.valueOf(getSelf()), vminv, reply.getError());
                } else {
                    extEmitter.rebootVmOnKvmSuccess(KVMHostInventory.valueOf(getSelf()), vminv, ret);
                }
                bus.reply(msg, reply);
                completion.done();
            }

            @Override
            public void fail(ErrorCode err) {
                RebootVmOnHypervisorReply reply = new RebootVmOnHypervisorReply();
                reply.setError(err);
                extEmitter.rebootVmOnKvmFailed(KVMHostInventory.valueOf(getSelf()), vminv, err);
                bus.reply(msg, reply);
                completion.done();
            }
        });
    }

    private void handle(final StopVmOnHypervisorMsg msg) {
        inQueue().name(String.format("stop-vm-on-kvm-%s", self.getUuid()))
                .asyncBackup(msg)
                .run(chain -> stopVm(msg, new NoErrorCompletion(chain) {
                    @Override
                    public void done() {
                        chain.next();
                    }
                }));
    }

    protected void stopVm(final StopVmOnHypervisorMsg msg, final NoErrorCompletion completion) {
        checkStatus();
        final VmInstanceInventory vminv = msg.getVmInventory();

        StopVmCmd cmd = new StopVmCmd();
        cmd.setUuid(vminv.getUuid());
        cmd.setType(msg.getType());
        cmd.setTimeout(120);
        cmd.setIgnoreNotFoundError(msg.isIgnoreNotFoundError());
        cmd.setVmNics(vminv.getVmNics());

        try {
            extEmitter.beforeStopVmOnKvm(KVMHostInventory.valueOf(getSelf()), vminv, cmd);
        } catch (KVMException e) {
            ErrorCode err = operr(ORG_ZSTACK_KVM_10075, "failed to stop vm[uuid:%s name:%s] on kvm host[uuid:%s, ip:%s], because %s", vminv.getUuid(), vminv.getName(),
                    self.getUuid(), self.getManagementIp(), e.getMessage());
            throw new OperationFailureException(err);
        }

        new Http<>(stopVmPath, cmd, StopVmResponse.class).call(new ReturnValueCompletion<StopVmResponse>(msg, completion) {
            @Override
            public void success(StopVmResponse ret) {
                StopVmOnHypervisorReply reply = new StopVmOnHypervisorReply();
                if (!ret.isSuccess()) {
                    reply.setError(err(ORG_ZSTACK_KVM_10076, HostErrors.FAILED_TO_STOP_VM_ON_HYPERVISOR, "unable to stop vm[uuid:%s,  name:%s] on kvm host[uuid:%s, ip:%s], because %s", vminv.getUuid(),
                            vminv.getName(), self.getUuid(), self.getManagementIp(), ret.getError()));
                    logger.warn(reply.getError().getDetails());
                    extEmitter.stopVmOnKvmFailed(KVMHostInventory.valueOf(getSelf()), vminv, reply.getError());
                } else {
                    extEmitter.stopVmOnKvmSuccess(KVMHostInventory.valueOf(getSelf()), vminv);
                }
                bus.reply(msg, reply);
                completion.done();
            }

            @Override
            public void fail(ErrorCode err) {
                StopVmOnHypervisorReply reply = new StopVmOnHypervisorReply();
                if (err.isError(SysErrors.IO_ERROR, SysErrors.HTTP_ERROR)) {
                    err = err(ORG_ZSTACK_KVM_10077, HostErrors.OPERATION_FAILURE_GC_ELIGIBLE, err, "unable to stop a vm");
                }

                reply.setError(err);
                extEmitter.stopVmOnKvmFailed(KVMHostInventory.valueOf(getSelf()), vminv, err);
                bus.reply(msg, reply);
                completion.done();
            }
        });
    }

    @Transactional
    private void setDataVolumeUseVirtIOSCSI(final VmInstanceSpec spec) {
        String vmUuid = spec.getVmInventory().getUuid();
        Map<String, Integer> diskOfferingUuid_Num = new HashMap<>();
        List<Map<String, String>> tokenList = KVMSystemTags.DISK_OFFERING_VIRTIO_SCSI.getTokensOfTagsByResourceUuid(vmUuid);
        for (Map<String, String> tokens : tokenList) {
            String diskOfferingUuid = tokens.get(KVMSystemTags.DISK_OFFERING_VIRTIO_SCSI_TOKEN);
            Integer num = Integer.parseInt(tokens.get(KVMSystemTags.DISK_OFFERING_VIRTIO_SCSI_NUM_TOKEN));
            diskOfferingUuid_Num.put(diskOfferingUuid, num);
        }
        for (VolumeInventory volumeInv : spec.getDestDataVolumes()) {
            if (volumeInv.getType().equals(VolumeType.Root.toString())) {
                continue;
            }
            if (diskOfferingUuid_Num.containsKey(volumeInv.getDiskOfferingUuid())
                    && diskOfferingUuid_Num.get(volumeInv.getDiskOfferingUuid()) > 0) {
                tagmgr.createNonInherentSystemTag(volumeInv.getUuid(),
                        KVMSystemTags.VOLUME_VIRTIO_SCSI.getTagFormat(),
                        VolumeVO.class.getSimpleName());
                diskOfferingUuid_Num.put(volumeInv.getDiskOfferingUuid(),
                        diskOfferingUuid_Num.get(volumeInv.getDiskOfferingUuid()) - 1);
            }
        }

    }

    @Transactional
    private void setVmNicMultiqueueNum(final VmInstanceSpec spec) {
        try {
            if (!ImagePlatform.isType(spec.getImageSpec().getInventory().getPlatform(), ImagePlatform.Linux)) {
                return;
            }

            if (!rcf.getResourceConfigValue(KVMGlobalConfig.AUTO_VM_NIC_MULTIQUEUE,
                    spec.getDestHost().getClusterUuid(), Boolean.class)) {
                return;
            }

            ResourceConfig multiQueues = rcf.getResourceConfig(VmGlobalConfig.VM_NIC_MULTIQUEUE_NUM.getIdentity());
            Integer queues = spec.getVmInventory().getCpuNum() > KVMConstant.DEFAULT_MAX_NIC_QUEUE_NUMBER ? KVMConstant.DEFAULT_MAX_NIC_QUEUE_NUMBER : spec.getVmInventory().getCpuNum();
            multiQueues.updateValue(spec.getVmInventory().getUuid(), queues.toString());

        } catch (Exception e) {
            logger.warn(String.format("got exception when trying set nic multiqueue for vm: %s, %s", spec.getVmInventory().getUuid(), e));
        }
    }

    private void handle(final CreateVmOnHypervisorMsg msg) {
        inQueue().name(String.format("start-vm-on-kvm-%s", self.getUuid()))
                .asyncBackup(msg)
                .run(chain -> {
                    setDataVolumeUseVirtIOSCSI(msg.getVmSpec());
                    setVmNicMultiqueueNum(msg.getVmSpec());
                    startVm(msg.getVmSpec(), msg, new NoErrorCompletion(chain) {
                        @Override
                        public void done() {
                            chain.next();
                        }
                    });
                });
    }

    @SuppressWarnings("rawtypes")
    private void handle(UpdateVmOnHypervisorMsg msg) {
        UpdateVmOnHypervisorReply reply = new UpdateVmOnHypervisorReply();
        final UpdateVmInstanceSpec spec = msg.getSpec();

        if (!spec.isCpuChanged() && !spec.isMemoryChanged() && !spec.isReservedMemoryChanged()) {
            logger.debug("Neither CPU and memory is changed, skip updating VM on hypervisor.");
            bus.reply(msg, reply);
            return;
        }

        final VmInstanceVO vm = dbf.findByUuid(spec.getVmInstanceUuid(), VmInstanceVO.class);

        final boolean cpuNeedChange = spec.isCpuChanged();
        final boolean memoryNeedChange = spec.isMemoryChanged();
        final int cpuChangeTo = cpuNeedChange ? spec.getCpuNum() : vm.getCpuNum();
        final long memoryChangeTo = memoryNeedChange ? spec.getMemorySize() : vm.getMemorySize();

        if (vm.getState() == VmInstanceState.Stopped) {
            if (cpuNeedChange) {
                reply.setCpuUpdatedTo(cpuChangeTo);
            }
            if (memoryNeedChange) {
                reply.setMemoryUpdatedTo(memoryChangeTo);
            }
            bus.reply(msg, reply);
            return;
        }

        final int oldCpuNum = vm.getCpuNum();
        final long oldMemorySize = vm.getMemorySize();
        final AtomicLong alignedMemory = new AtomicLong(memoryChangeTo);

        FlowChain chain = FlowChainBuilder.newSimpleFlowChain();
        chain.setName(String.format("change-cpu-and-memory-of-vm-%s-from-host-%s", vm.getUuid(), self.getUuid()));
        chain.then(new NoRollbackFlow() {
            String __name__ = "align-memory";

            @Override
            public void run(FlowTrigger chain, Map data) {
                // align memory
                long increaseMemory = memoryChangeTo - oldMemorySize;
                long remainderMemory = increaseMemory % SizeUnit.MEGABYTE.toByte(128);
                if (increaseMemory != 0 && remainderMemory != 0) {
                    if (remainderMemory < SizeUnit.MEGABYTE.toByte(128) / 2) {
                        increaseMemory = increaseMemory / SizeUnit.MEGABYTE.toByte(128) * SizeUnit.MEGABYTE.toByte(128);
                    } else {
                        increaseMemory = (increaseMemory / SizeUnit.MEGABYTE.toByte(128) + 1) * SizeUnit.MEGABYTE.toByte(128);
                    }

                    if (increaseMemory == 0) {
                        alignedMemory.set(oldMemorySize + SizeUnit.MEGABYTE.toByte(128));
                    } else {
                        alignedMemory.set(oldMemorySize + increaseMemory);
                    }

                    logger.debug(String.format("automatically align memory from %d to %d", memoryChangeTo, alignedMemory.get()));
                }
                chain.next();
            }
        }).then(new Flow() {
            String __name__ = "allocate-host-capacity-on-host";
            boolean result = false;

            @Override
            public void run(FlowTrigger chain, Map data) {
                DesignatedAllocateHostMsg msg = new DesignatedAllocateHostMsg();
                msg.setCpuCapacity(cpuNeedChange ? (long) cpuChangeTo - oldCpuNum : 0);
                msg.setMemoryCapacity(memoryNeedChange ? alignedMemory.get() - oldMemorySize : 0L);
                msg.setOldMemoryCapacity(oldMemorySize);
                msg.setAllocatorStrategy(HostAllocatorConstant.DESIGNATED_HOST_ALLOCATOR_STRATEGY_TYPE);
                msg.setVmInstance(VmInstanceInventory.valueOf(vm));
                if (vm.getImageUuid() != null && dbf.isExist(vm.getImageUuid(), ImageVO.class)) {
                    msg.setImage(ImageInventory.valueOf(dbf.findByUuid(vm.getImageUuid(), ImageVO.class)));
                }
                msg.setAllowNoL3Networks(true);
                msg.setHostUuid(self.getUuid());
                msg.setFullAllocate(false);
                msg.setL3NetworkUuids(VmNicHelper.getL3Uuids(VmNicInventory.valueOf(vm.getVmNics())));
                msg.setServiceId(bus.makeLocalServiceId(HostAllocatorConstant.SERVICE_ID));
                bus.send(msg, new CloudBusCallBack(chain) {
                    @Override
                    public void run(MessageReply reply) {
                        if (!reply.isSuccess()) {
                            ErrorCode err = operr(ORG_ZSTACK_KVM_10078, "host[uuid:%s] capacity is not enough to offer cpu[%s], memory[%s bytes]",
                                    self.getUuid(), cpuChangeTo - oldCpuNum, alignedMemory.get() - oldMemorySize);
                            err.setCause(reply.getError());
                            chain.fail(err);
                        } else {
                            result = true;
                            logger.debug(String.format("reserve memory %s bytes and cpu %s on host[uuid:%s]",
                                    memoryChangeTo - vm.getMemorySize(), cpuChangeTo - vm.getCpuNum(), self.getUuid()));
                            chain.next();
                        }
                    }
                });
            }

            @Override
            public void rollback(FlowRollback chain, Map data) {
                if (result) {
                    ReturnHostCapacityMsg msg = new ReturnHostCapacityMsg();
                    msg.setCpuCapacity(cpuNeedChange ? (long) cpuChangeTo - oldCpuNum : 0);
                    msg.setMemoryCapacity(memoryNeedChange ? alignedMemory.get() - oldMemorySize : 0L);
                    msg.setHostUuid(self.getUuid());
                    msg.setServiceId(bus.makeLocalServiceId(HostAllocatorConstant.SERVICE_ID));
                    bus.send(msg);
                }

                chain.rollback();
            }
        }).then(new NoRollbackFlow() {
            String __name__ = "change-vm-cpu";

            @Override
            public boolean skip(Map data) {
                return !cpuNeedChange;
            }

            @Override
            public void run(FlowTrigger chain, Map data) {
                IncreaseVmCpuMsg msg = new IncreaseVmCpuMsg();
                msg.setVmInstanceUuid(vm.getUuid());
                msg.setHostUuid(self.getUuid());
                msg.setCpuNum(cpuChangeTo);
                bus.makeLocalServiceId(msg, HostConstant.SERVICE_ID);
                bus.send(msg, new CloudBusCallBack(chain) {
                    @Override
                    public void run(MessageReply innerReply) {
                        if (!innerReply.isSuccess()) {
                            chain.fail(innerReply.getError());
                            return;
                        }
                        IncreaseVmCpuReply casedReply = innerReply.castReply();
                        reply.setCpuUpdatedTo(casedReply.getCpuNum());
                        chain.next();
                    }
                });
            }
        }).then(new NoRollbackFlow() {
            String __name__ = "change-vm-memory";

            @Override
            public boolean skip(Map data) {
                return !memoryNeedChange;
            }

            @Override
            public void run(FlowTrigger chain, Map data) {
                IncreaseVmMemoryMsg msg = new IncreaseVmMemoryMsg();
                msg.setVmInstanceUuid(vm.getUuid());
                msg.setHostUuid(self.getUuid());
                msg.setMemorySize(alignedMemory.get());
                bus.makeLocalServiceId(msg, HostConstant.SERVICE_ID);
                bus.send(msg, new CloudBusCallBack(chain) {
                    @Override
                    public void run(MessageReply innerReply) {
                        if (!innerReply.isSuccess()) {
                            chain.fail(innerReply.getError());
                            return;
                        }
                        IncreaseVmMemoryReply casedReply = innerReply.castReply();
                        reply.setMemoryUpdatedTo(casedReply.getMemorySize());
                        chain.next();
                    }
                });
            }
        }).done(new FlowDoneHandler(msg) {
            @Override
            public void handle(Map data) {
                bus.reply(msg, reply);
            }
        }).error(new FlowErrorHandler(msg) {
            @Override
            public void handle(ErrorCode errorCode, Map data) {
                if (reply.hasAnythingUpdated()) {
                    reply.getIgnoredErrors().add(errorCode);
                } else {
                    reply.setError(errorCode);
                }
                bus.reply(msg, reply);
            }
        }).start();
    }

    private void handle(final UpdateSpiceChannelConfigMsg msg) {
        UpdateSpiceChannelConfigReply reply = new UpdateSpiceChannelConfigReply();
        UpdateSpiceChannelConfigCmd cmd = new UpdateSpiceChannelConfigCmd();
        new Http<>(updateSpiceChannelConfigPath, cmd, UpdateSpiceChannelConfigResponse.class).call(new ReturnValueCompletion<UpdateSpiceChannelConfigResponse>(msg) {
            @Override
            public void success(UpdateSpiceChannelConfigResponse ret) {
                if (!ret.isSuccess()) {
                    reply.setError(operr(ORG_ZSTACK_KVM_10079, "Host[%s] update spice channel config faild, because %s", msg.getHostUuid(), ret.getError()));
                    logger.warn(reply.getError().getDetails());
                }
                reply.setRestartLibvirt(ret.restartLibvirt);
                bus.reply(msg, reply);
            }

            @Override
            public void fail(ErrorCode err) {
                reply.setError(err);
                bus.reply(msg, reply);
            }
        });
    }

    private L2NetworkInventory getL2NetworkTypeFromL3NetworkUuid(String l3NetworkUuid) {
        String sql = "select l2 from L2NetworkVO l2 where l2.uuid = (select l3.l2NetworkUuid from L3NetworkVO l3 where l3.uuid = :l3NetworkUuid)";
        TypedQuery<L2NetworkVO> query = dbf.getEntityManager().createQuery(sql, L2NetworkVO.class);
        query.setParameter("l3NetworkUuid", l3NetworkUuid);
        L2NetworkVO l2vo = query.getSingleResult();
        return L2NetworkInventory.valueOf(l2vo);
    }

    @Transactional(readOnly = true)
    private NicTO completeNicInfo(VmNicInventory nic) {
        /* all l3 networks of the nic has same l2 network */
        L3NetworkInventory l3Inv = L3NetworkInventory.valueOf(dbf.findByUuid(nic.getL3NetworkUuid(), L3NetworkVO.class));
        L2NetworkInventory l2inv = getL2NetworkTypeFromL3NetworkUuid(nic.getL3NetworkUuid());
        KVMCompleteNicInformationExtensionPoint extp = factory.getCompleteNicInfoExtension(L2NetworkType.valueOf(l2inv.getType()));
        NicTO to = extp.completeNicInformation(l2inv, l3Inv, nic);

        if (L2NetworkConstant.VSWITCH_TYPE_ZNS.equals(l2inv.getvSwitchType())) {
            to.setBridgeName("br-int");
            to.setBridgePortType("openvswitch");
            String ifaceId = VmSystemTags.IFACE_ID.getTokenByResourceUuid(
                    nic.getUuid(), VmSystemTags.IFACE_ID_TOKEN);
            if (ifaceId != null) {
                to.setInterfaceId(ifaceId);
            }
        }

        if (to.getUseVirtio() == null) {
            to.setUseVirtio(VmSystemTags.VIRTIO.hasTag(nic.getVmInstanceUuid()));
            to.setIps(getCleanTrafficIp(nic));
            if (to.getUseVirtio() && Q.New(VmNicVO.class)
                    .eq(VmNicVO_.uuid, nic.getUuid()).eq(VmNicVO_.driverType, VmNicDriverType.VIRTIO.toString()).isExists()) {
                to.setDriverType(VmNicDriverType.VIRTIO.toString());
            }
        }

        String tagValue = VmSystemTags.CLEAN_TRAFFIC.getTokenByResourceUuid(nic.getVmInstanceUuid(), VmSystemTags.CLEAN_TRAFFIC_TOKEN);
        to.setCleanTraffic(tagValue == null ? Boolean.FALSE : Boolean.parseBoolean(tagValue));

        DeviceAddress pci = vidm.getVmDeviceAddress(nic.getUuid(), nic.getVmInstanceUuid());
        if (pci != null) {
            to.setPci(pci);
        }
        to.setResourceUuid(nic.getUuid());
        to.setSecondaryPci(vidm.getVmDeviceAddress(VmNicHelper.getVfSecondaryDeviceUuid(nic.getUuid()), nic.getVmInstanceUuid()));

        VmNicType nicType = VmNicType.valueOf(nic.getType());
        if (!nicType.isHasAddon()) {
            return to;
        }

        // build vhost addon
        if (to.getDriverType() == null) {
            if (nic.getDriverType() != null) {
                to.setDriverType(nic.getDriverType());
            } else {
                to.setDriverType(to.getUseVirtio() ? nicManager.getDefaultPVNicDriver() : nicManager.getDefaultNicDriver());
            }
        }

        VHostAddOn vHostAddOn = new VHostAddOn();

        if (to.getDriverType().equals(nicManager.getDefaultPVNicDriver())) {
            int nicMultiQueueNum = 1;

            List<String> numInStrings = Q.New(ResourceConfigVO.class).eq(ResourceConfigVO_.name, VmGlobalConfig.VM_NIC_MULTIQUEUE_NUM.getName())
                    .eq(ResourceConfigVO_.resourceUuid, nic.getUuid())
                    .select(ResourceConfigVO_.value).listValues();
            if (!numInStrings.isEmpty()) {
                nicMultiQueueNum = TypeUtils.stringToValue(numInStrings.get(0), Integer.class);
            } else {
                nicMultiQueueNum =  rcf.getResourceConfigValue(VmGlobalConfig.VM_NIC_MULTIQUEUE_NUM, nic.getVmInstanceUuid(), Integer.class);
            }

            vHostAddOn.setQueueNum(nicMultiQueueNum);
        } else {
            vHostAddOn.setQueueNum(VmGlobalConfig.VM_NIC_MULTIQUEUE_NUM.defaultValue(Integer.class));
        }

        if (VmSystemTags.VM_VRING_BUFFER_SIZE.hasTag(nic.getVmInstanceUuid())) {
            Map<String, String> tokens = VmSystemTags.VM_VRING_BUFFER_SIZE.getTokensByResourceUuid(nic.getVmInstanceUuid());
            if (tokens.get(VmSystemTags.RX_SIZE_TOKEN) != null) {
                vHostAddOn.setRxBufferSize(tokens.get(VmSystemTags.RX_SIZE_TOKEN));
            }

            if (tokens.get(VmSystemTags.TX_SIZE_TOKEN) != null) {
                vHostAddOn.setTxBufferSize(tokens.get(VmSystemTags.TX_SIZE_TOKEN));
            }
        }

        to.setvHostAddOn(vHostAddOn);

        to.setL2NetworkUuid(l2inv.getUuid());
        to.setState(nic.getState());
        to.setIsolated(l2inv.getIsolated());
        return to;
    }

    private List<String> getCleanTrafficIp(VmNicInventory nic) {
        boolean isUserVm = Q.New(VmInstanceVO.class)
                .eq(VmInstanceVO_.uuid, nic.getVmInstanceUuid()).select(VmInstanceVO_.type)
                .findValue().equals(VmInstanceConstant.USER_VM_TYPE);

        if (!isUserVm) {
            return null;
        }

        String tagValue = VmSystemTags.CLEAN_TRAFFIC.getTokenByResourceUuid(nic.getVmInstanceUuid(), VmSystemTags.CLEAN_TRAFFIC_TOKEN);
        if (Boolean.parseBoolean(tagValue) || (tagValue == null && VmGlobalConfig.VM_CLEAN_TRAFFIC.value(Boolean.class))) {
            return VmNicHelper.getIpAddresses(nic);
        }

        return null;
    }

    static String getVolumeTOType(VolumeInventory vol) {
        if (vol.getProtocol() != null) {
            return VolumeTO.deviceTypes.get(VolumeProtocol.valueOf(vol.getProtocol()));
        }
        DebugUtils.Assert(vol.getInstallPath() != null, String.format("volume [%s] installPath is null, it has not been initialized", vol.getUuid()));
        return vol.getInstallPath().startsWith("iscsi") ? VolumeTO.ISCSI : VolumeTO.FILE;
    }

    private void checkPlatformWithOther(VmInstanceSpec spec) {
        int total = spec.getDestDataVolumes().size() + spec.getDestCacheVolumes().size() + spec.getCdRomSpecs().size();
        if (total > 3) {
            throw new OperationFailureException(operr(ORG_ZSTACK_KVM_10080, "when the vm platform is Other, the number of dataVolumes and cdroms cannot exceed 3, currently %s", total));
        }
    }

    /**
     * set cpu topology for vm, use the cpu topology from vm spec if it's not null,
     * otherwise use the cpu topology from image platform
     * <p>
     *     TODO: image should support cpu topology to use a more suitable topology for
     *     applications inside it
     * </p>
     *
     * @param spec vm spec
     * @param cmd start vm cmd
     * @param platform image platform
     */
    private void setStartVmCpuTopology(final VmInstanceSpec spec, final StartVmCmd cmd, String platform) {
        int cpuNum = cmd.getCpuNum();

        if (cmd.isUseNuma()) {
            cmd.setMaxVcpuNum(rcf.getResourceConfigValue(VmGlobalConfig.VM_MAX_VCPU, spec.getVmInventory().getUuid(), Integer.class));
        }

        if (VmHardwareSystemTags.CPU_SOCKETS.hasTag(spec.getVmInventory().getUuid())
                || VmHardwareSystemTags.CPU_CORES.hasTag(spec.getVmInventory().getUuid())
                || VmHardwareSystemTags.CPU_THREADS.hasTag(spec.getVmInventory().getUuid())) {
            String sockets = VmHardwareSystemTags.CPU_SOCKETS.getTokenByResourceUuid(spec.getVmInventory().getUuid(), VmHardwareSystemTags.CPU_SOCKETS_TOKEN);
            String cores = VmHardwareSystemTags.CPU_CORES.getTokenByResourceUuid(spec.getVmInventory().getUuid(), VmHardwareSystemTags.CPU_CORES_TOKEN);
            String threads = VmHardwareSystemTags.CPU_THREADS.getTokenByResourceUuid(spec.getVmInventory().getUuid(), VmHardwareSystemTags.CPU_THREADS_TOKEN);

            CpuTopology cpuTopology = new CpuTopology(cmd.getMaxVcpuNum() == 0 ? cpuNum : cmd.getMaxVcpuNum(), sockets, cores, threads);
            cpuTopology.calculateValidTopology(true);
            cmd.setSocketNum(cpuTopology.getCpuSockets());
            cmd.setCpuOnSocket(cpuTopology.getCpuCores());
            cmd.setThreadsPerCore(cpuTopology.getCpuThreads());

            // change max vcpu num to the real vcpu num
            if (cmd.isUseNuma()) {
                cmd.setMaxVcpuNum(cmd.getSocketNum() * cmd.getCpuOnSocket() * cmd.getThreadsPerCore());
            }
            return;
        }

        // keep back-compatible
        // cpu topology is hard-coded in agent, so we only set max vcpu num here
        // topology will be set in agent
        if (cmd.isUseNuma()) {
            return;
        }

        int socket;
        int cpuOnSocket;
        //TODO: this is a HACK!!!
        if (ImagePlatform.Windows.toString().equals(platform) || ImagePlatform.WindowsVirtio.toString().equals(platform)) {
            if (cpuNum == 1) {
                socket = 1;
                cpuOnSocket = 1;
            } else if (cpuNum % 2 == 0) {
                socket = 2;
                cpuOnSocket = cpuNum / 2;
            } else {
                socket = cpuNum;
                cpuOnSocket = 1;
            }
        } else {
            socket = 1;
            cpuOnSocket = cpuNum;
        }

        cmd.setSocketNum(socket);
        cmd.setCpuOnSocket(cpuOnSocket);
    }

    protected void startVm(final VmInstanceSpec spec, final NeedReplyMessage msg, final NoErrorCompletion completion) {
        checkStateAndStatus();

        final StartVmCmd cmd = new StartVmCmd();

        String platform = spec.getVmInventory().getPlatform() == null ? spec.getImageSpec().getInventory().getPlatform() :
                spec.getVmInventory().getPlatform();
        if(ImagePlatform.Other.toString().equals(platform)){
            checkPlatformWithOther(spec);
        }

        String architecture = spec.getDestHost().getArchitecture();

        int cpuNum = spec.getVmInventory().getCpuNum();
        cmd.setCpuNum(cpuNum);
        cmd.setUseNuma(rcf.getResourceConfigValue(VmGlobalConfig.NUMA, spec.getVmInventory().getUuid(), Boolean.class));
        setStartVmCpuTopology(spec, cmd, platform);

        String value = KVMGlobalConfig.MINIMUM_MEMORY_SIZE_BEFORE_START_VM.value();
        value = value.toUpperCase();
        if (value.endsWith("GB")) {
            value = value.substring(0, value.length() - 2);
        } else if (value.endsWith("G")) {
            value = value.substring(0, value.length() - 1);
        }

        Long minMemSize = 0L;
        try {
            minMemSize = Long.parseLong(value);
            // Convert GB to bytes (1GB = 1024 * 1024 * 1024 bytes)
            minMemSize = minMemSize * 1024 * 1024 * 1024;
        } catch (NumberFormatException e) {
            logger.warn(String.format("Invalid memory size format: %s, using default",
                    KVMGlobalConfig.MINIMUM_MEMORY_SIZE_BEFORE_START_VM.value()));
        }
        if (minMemSize != 0L) {
            cmd.setHostMinimumFreeMemorySize(minMemSize);
        }

        cmd.setImagePlatform(platform);
        cmd.setImageArchitecture(architecture);
        cmd.setVmName(spec.getVmInventory().getName());
        cmd.setVmInstanceUuid(spec.getVmInventory().getUuid());
        cmd.setCpuSpeed(spec.getVmInventory().getCpuSpeed());
        cmd.setMemory(spec.getVmInventory().getMemorySize());
        cmd.setMaxMemory(self.getCapacity().getTotalPhysicalMemory());
        cmd.setReservedMemory(spec.getVmInventory().getReservedMemorySize());
        cmd.setClock(ImagePlatform.isType(platform, ImagePlatform.Windows, ImagePlatform.WindowsVirtio) ? "localtime" : "utc");
        VmClockTrack vmClockTrack = VmClockTrack.get(rcf.getResourceConfigValue(VmGlobalConfig.VM_CLOCK_TRACK, spec.getVmInventory().getUuid(), String.class));
        if (vmClockTrack == VmClockTrack.guest) {
            cmd.setClockTrack(vmClockTrack.toString());
        }

        cmd.setVideoType(rcf.getResourceConfigValue(VmGlobalConfig.VM_VIDEO_TYPE, spec.getVmInventory().getUuid(), String.class));
        cmd.setSoundType(rcf.getResourceConfigValue(VmGlobalConfig.VM_SOUND_TYPE, spec.getVmInventory().getUuid(), String.class));
        if (VmSystemTags.QXL_MEMORY.hasTag(spec.getVmInventory().getUuid())) {
            Map<String,String> qxlMemory = VmSystemTags.QXL_MEMORY.getTokensByResourceUuid(spec.getVmInventory().getUuid());
            cmd.setQxlMemory(qxlMemory);
        }
        cmd.setInstanceOfferingOnlineChange(VmSystemTags.INSTANCEOFFERING_ONLIECHANGE.getTokenByResourceUuid(spec.getVmInventory().getUuid(), VmSystemTags.INSTANCEOFFERING_ONLINECHANGE_TOKEN) != null);
        cmd.setKvmHiddenState(rcf.getResourceConfigValue(VmGlobalConfig.KVM_HIDDEN_STATE, spec.getVmInventory().getUuid(), Boolean.class));
        cmd.setSpiceStreamingMode(rcf.getResourceConfigValue(VmGlobalConfig.VM_SPICE_STREAMING_MODE, spec.getVmInventory().getUuid(), String.class));

        boolean emulateHyperV = false;
        if (ImagePlatform.isType(platform, ImagePlatform.Windows, ImagePlatform.WindowsVirtio)
                && ImageArchitecture.x86_64.toString().equals(architecture)) {
            emulateHyperV = rcf.getResourceConfigValue(VmGlobalConfig.EMULATE_HYPERV, spec.getVmInventory().getUuid(), Boolean.class);
        }
        cmd.setEmulateHyperV(emulateHyperV);

        boolean enableHypervClock = rcf.getResourceConfigValue(
                KVMGlobalConfig.VM_HYPERV_CLOCK_FEATURE,
                spec.getVmInventory().getUuid(), Boolean.class);
        cmd.setHypervClock(enableHypervClock);

        // suspend features
        cmd.setSuspendToDisk(rcf.getResourceConfigValue(KVMGlobalConfig.SUSPEND_TO_DISK, spec.getVmInventory().getUuid(), Boolean.class));
        cmd.setSuspendToRam(rcf.getResourceConfigValue(KVMGlobalConfig.SUSPEND_TO_RAM, spec.getVmInventory().getUuid(), Boolean.class));

        cmd.setVendorId(rcf.getResourceConfigValue(VmGlobalConfig.VENDOR_ID, spec.getVmInventory().getUuid(), String.class));
        cmd.setAdditionalQmp(VmGlobalConfig.ADDITIONAL_QMP.value(Boolean.class));
        cmd.setApplianceVm(spec.getVmInventory().getType().equals("ApplianceVm"));
        cmd.setSystemSerialNumber(makeAndSaveVmSystemSerialNumber(spec.getVmInventory().getUuid()));
        cmd.setGuestOsType(spec.getVmInventory().getGuestOsType());
        if (!NetworkGlobalProperty.CHASSIS_ASSET_TAG.isEmpty()) {
            cmd.setChassisAssetTag(NetworkGlobalProperty.CHASSIS_ASSET_TAG);
        }

        if (spec.getOsSpec().getMachineType() == null) {
            String machineType = VmSystemTags.MACHINE_TYPE.getTokenByResourceUuid(cmd.getVmInstanceUuid(),
                    VmInstanceVO.class, VmSystemTags.MACHINE_TYPE_TOKEN);
            cmd.setMachineType(StringUtils.isNotEmpty(machineType) ? machineType : "pc");
            spec.getOsSpec().setMachineType(cmd.getMachineType());
        } else {
            cmd.setMachineType(spec.getOsSpec().getMachineType());
        }
        String machineType = cmd.getMachineType();

        if (KVMSystemTags.VM_PREDEFINED_PCI_BRIDGE_NUM.hasTag(spec.getVmInventory().getUuid())) {
            cmd.setPredefinedPciBridgeNum(Integer.valueOf(KVMSystemTags.VM_PREDEFINED_PCI_BRIDGE_NUM.getTokenByResourceUuid(spec.getVmInventory().getUuid(), KVMSystemTags.VM_PREDEFINED_PCI_BRIDGE_NUM_TOKEN)));
        }

        if (VmMachineType.q35.toString().equals(machineType) || VmMachineType.virt.toString().equals(machineType)) {
            cmd.setPciePortNums(VmGlobalConfig.PCIE_PORT_NUMS.value(Integer.class));

            if (cmd.getPredefinedPciBridgeNum() == null) {
                cmd.setPredefinedPciBridgeNum(1);
            }
        }

        VmPriorityLevel level = new VmPriorityOperator().getVmPriority(spec.getVmInventory().getUuid());
        VmPriorityConfigVO priorityVO = Q.New(VmPriorityConfigVO.class).eq(VmPriorityConfigVO_.level, level).find();
        cmd.setPriorityConfigStruct(new PriorityConfigStruct(priorityVO, spec.getVmInventory().getUuid()));

        VolumeTO rootVolume = new VolumeTO();
        rootVolume.setResourceUuid(spec.getDestRootVolume().getUuid());
        rootVolume.setInstallPath(spec.getDestRootVolume().getInstallPath());
        rootVolume.setDeviceId(spec.getDestRootVolume().getDeviceId());
        rootVolume.setDeviceType(getVolumeTOType(spec.getDestRootVolume()));
        rootVolume.setFormat(spec.getDestRootVolume().getFormat());
        rootVolume.setVolumeUuid(spec.getDestRootVolume().getUuid());
        rootVolume.setUseVirtio(VmSystemTags.VIRTIO.hasTag(spec.getVmInventory().getUuid()));
        rootVolume.setUseVirtioSCSI(!ImagePlatform.Other.toString().equals(platform) && KVMSystemTags.VOLUME_VIRTIO_SCSI.hasTag(spec.getDestRootVolume().getUuid()));
        rootVolume.setWwn(computeWwnIfAbsent(spec.getDestRootVolume().getUuid()));
        rootVolume.setCacheMode(rcf.getResourceConfigValue(KVMGlobalConfig.LIBVIRT_CACHE_MODE, spec.getDestRootVolume().getUuid(), String.class));

        String vmCpuMode = rcf.getResourceConfigValue(KVMGlobalConfig.NESTED_VIRTUALIZATION, spec.getVmInventory().getUuid(), String.class);
        if (vmCpuMode.equals(KVMConstant.CPU_MODE_NONE) || vmCpuMode.equals(KVMConstant.CPU_MODE_HOST_MODEL) || vmCpuMode.equals(KVMConstant.CPU_MODE_HOST_PASSTHROUGH)) {
            cmd.setNestedVirtualization(vmCpuMode);
        } else {
            cmd.setNestedVirtualization(KVMConstant.CPU_MODE_CUSTOM);
            cmd.setVmCpuModel(vmCpuMode);
        }

        cmd.setRootVolume(rootVolume);
        cmd.setUseBootMenu(VmGlobalConfig.VM_BOOT_MENU.value(Boolean.class));

        if (cmd.isUseBootMenu()) {
            cmd.setBootMenuSplashTimeout(rcf.getResourceConfigValue(
                    VmGlobalConfig.VM_BOOT_MENU_SPLASH_TIMEOUT,
                    spec.getVmInventory().getUuid(),
                    Integer.class));
        }

        List<VolumeTO> dataVolumes = new ArrayList<>(spec.getDestDataVolumes().size());
        for (VolumeInventory data : spec.getDestDataVolumes()) {
            VolumeTO v = VolumeTO.valueOfWithOutExtension(data, (KVMHostInventory) getSelfInventory(), spec.getVmInventory().getPlatform());
            // except for platform = Other, always use virtio driver for data volume
            // set bug https://github.com/zxwing/premium/issues/1050
            v.setUseVirtio(!ImagePlatform.Other.toString().equals(platform));
            dataVolumes.add(v);
        }
        dataVolumes.sort(Comparator.comparing(VolumeTO::getDeviceId));
        cmd.setDataVolumes(dataVolumes);

        List<VolumeTO> cacheVolumes = new ArrayList<>(spec.getDestCacheVolumes().size());
        for (VolumeInventory data : spec.getDestCacheVolumes()) {
            VolumeTO v = VolumeTO.valueOfWithOutExtension(data, (KVMHostInventory) getSelfInventory(), spec.getVmInventory().getPlatform());
            // except for platform = Other, always use virtio driver for data volume
            // set bug https://github.com/zxwing/premium/issues/1050
            v.setUseVirtio(!ImagePlatform.Other.toString().equals(platform));
            cacheVolumes.add(v);
        }
        cmd.setCacheVolumes(cacheVolumes);

        cmd.setVmInternalId(spec.getVmInventory().getInternalId());

        checkCleanTraffic(spec.getVmInventory().getUuid());
        List<NicTO> nics = new ArrayList<>(spec.getDestNics().size());
        for (VmNicInventory nic : spec.getDestNics()) {
            NicTO to = completeNicInfo(nic);
            nics.add(to);
        }
        nics = nics.stream().sorted(Comparator.comparing(NicTO::getDeviceId)).collect(Collectors.toList());
        cmd.setNics(nics);
        for (VmInstanceSpec.CdRomSpec cdRomSpec : spec.getCdRomSpecs()) {
            CdRomTO cdRomTO = new CdRomTO();
            cdRomTO.setResourceUuid(cdRomSpec.getUuid());
            cdRomTO.setPath(cdRomSpec.getInstallPath());
            cdRomTO.setImageUuid(cdRomSpec.getImageUuid());
            cdRomTO.setDeviceId(cdRomSpec.getDeviceId());
            cdRomTO.setEmpty(cdRomSpec.getImageUuid() == null);
            cdRomTO.setPrimaryStorageUuid(cdRomSpec.getPrimaryStorageUuid());
            cdRomTO.setProtocol(cdRomSpec.getProtocol());
            cmd.getCdRoms().add(cdRomTO);
        }

        String bootMode = VmSystemTags.BOOT_MODE.getTokenByResourceUuid(spec.getVmInventory().getUuid(), VmSystemTags.BOOT_MODE_TOKEN);
        cmd.setBootMode(bootMode == null ? ImageBootMode.Legacy.toString() : bootMode);

        deviceBootOrderOperator.updateVmDeviceBootOrder(cmd, spec);
        cmd.setBootDev(toKvmBootDev(spec.getBootOrders()));
        cmd.setHostManagementIp(self.getManagementIp());
        cmd.setConsolePassword(spec.getConsolePassword());
        cmd.setUsbRedirect(spec.isUsbRedirect());
        cmd.setEnableSecurityElement(spec.isEnableSecurityElement());
        if (spec.isEnableHygonSecurityElement() != null) {
            cmd.setEnableHygonSecurityElement(spec.isEnableHygonSecurityElement());
        }
        cmd.setVDIMonitorNumber(Integer.valueOf(spec.getVDIMonitorNumber()));
        cmd.setVmPortOff(rcf.getResourceConfigValue(VmGlobalConfig.VM_PORT_OFF, spec.getVmInventory().getUuid(), Boolean.class));
        cmd.setConsoleMode("vnc");
        cmd.setTimeout(TimeUnit.MINUTES.toSeconds(5));
        cmd.setConsoleLogToFile(rcf.getResourceConfigValue(KVMGlobalConfig.REDIRECT_CONSOLE_LOG_TO_FILE, spec.getVmInventory().getUuid(), Boolean.class));
        if (spec.isCreatePaused()) {
            cmd.setCreatePaused(true);
        }
        cmd.setAcpi(true);
        // aarch64: disable PMU by default to avoid kernel panic on new Kunpeng-920 (7270Z/5230Z)
        // where PMMIR_EL1 register is not supported by KVM. See ZSTAC-76375
        // GlobalConfig vm.pmu defaults to false; users can re-enable via ResourceConfig.
        if (OSArchitecture.AARCH64.normalizedArchName().equals(architecture)) {
            Boolean pmuEnabled = rcf.getResourceConfigValue(
                    VmGlobalConfig.VM_PMU, spec.getVmInventory().getUuid(), Boolean.class);
            cmd.setPmu(Boolean.TRUE.equals(pmuEnabled));
        }

        GuestOsCharacter.Config config = GuestOsHelper.getInstance().getGuestOsCharacter(
                spec.getVmInventory().getArchitecture(),
                spec.getVmInventory().getPlatform(),
                spec.getVmInventory().getGuestOsType());
        if (config != null) {
            cmd.setAcpi(config.getAcpi() == null || config.getAcpi());
            cmd.setX2apic(config.getX2apic() == null || config.getX2apic());
        }

        cmd.setCpuHypervisorFeature(rcf.getResourceConfigValue(KVMGlobalConfig.VM_CPU_HYPERVISOR_FEATURE,
                spec.getVmInventory().getUuid(),
                Boolean.class));
        String imageGuestOsType = spec.getImageSpec() == null || spec.getImageSpec().getInventory() == null ?
                null : spec.getImageSpec().getInventory().getGuestOsType();
        if (KVMHostUtils.isWindowsVm(platform, spec.getVmInventory().getGuestOsType(), imageGuestOsType)) {
            Boolean cpuHardwareVirtualization = rcf.getResourceConfigValue(
                    KVMGlobalConfig.VM_CPU_HARDWARE_VIRTUALIZATION,
                    spec.getVmInventory().getUuid(),
                    Boolean.class);
            if (Boolean.FALSE.equals(cpuHardwareVirtualization)) {
                if (KVMConstant.CPU_MODE_NONE.equals(vmCpuMode)) {
                    logger.info(String.format("skip disabling cpu hardware virtualization for vm[uuid:%s] because vm.cpuMode is none",
                            spec.getVmInventory().getUuid()));
                } else {
                    // Only false is sent; true and null keep the kvmagent default CPU feature behavior.
                    cmd.setCpuHardwareVirtualization(cpuHardwareVirtualization);
                }
            }
        }

        VirtualDeviceInfo memBalloon = new VirtualDeviceInfo();
        memBalloon.setResourceUuid(vidm.MEM_BALLOON_UUID);
        memBalloon.setDeviceAddress(vidm.getVmDeviceAddress(vidm.MEM_BALLOON_UUID, spec.getVmInventory().getUuid()));
        cmd.setMemBalloon(memBalloon);

        addons(spec, cmd);
        KVMHostInventory khinv = KVMHostInventory.valueOf(getSelf());
        extEmitter.beforeStartVmOnKvm(khinv, spec, cmd);

        extEmitter.addOn(khinv, spec, cmd);
        try {
            for (NicTO nic : cmd.getNics()) {
                KVMNicDriverValidator.validate(nic, cmd.getAddons(), nicManager.getSupportNicDriverTypes());
            }
        } catch (OperationFailureException e) {
            StartVmOnHypervisorReply reply = new StartVmOnHypervisorReply();
            reply.setError(e.getErrorCode());
            extEmitter.startVmOnKvmFailed(khinv, spec, e.getErrorCode());
            bus.reply(msg, reply);
            completion.done();
            return;
        }
        //Set account uuid for kvm agent call vrouter agent api
        cmd.setAccountUuid(accountMgr.getOwnerAccountUuidOfResource(cmd.getVmInstanceUuid()));

        new Http<>(startVmPath, cmd, StartVmResponse.class).call(new ReturnValueCompletion<StartVmResponse>(msg, completion) {
            @Override
            public void success(StartVmResponse ret) {
                StartVmOnHypervisorReply reply = new StartVmOnHypervisorReply();
                if (ret.isSuccess()) {
                    extEmitter.afterReceiveSyncVmDeviceInfoResponse(null, ret, spec);

                    String info = String.format("successfully start vm[uuid:%s name:%s] on kvm host[uuid:%s, ip:%s]",
                            spec.getVmInventory().getUuid(), spec.getVmInventory().getName(),
                            self.getUuid(), self.getManagementIp());
                    logger.debug(info);
                    extEmitter.startVmOnKvmSuccess(KVMHostInventory.valueOf(getSelf()), spec);
                } else {
                    reply.setError(err(ORG_ZSTACK_KVM_10081, HostErrors.FAILED_TO_START_VM_ON_HYPERVISOR, "failed to start vm[uuid:%s name:%s] on kvm host[uuid:%s, ip:%s], because %s",
                            spec.getVmInventory().getUuid(), spec.getVmInventory().getName(),
                            self.getUuid(), self.getManagementIp(), ret.getError()));
                    logger.warn(reply.getError().getDetails());
                    extEmitter.startVmOnKvmFailed(KVMHostInventory.valueOf(getSelf()), spec, reply.getError());
                }

                if (ret.getNicInfos() != null && !ret.getNicInfos().isEmpty()) {
                    List<VmNicInventory> orderedNics = spec.getDestNics().stream()
                            .sorted(Comparator.comparingInt(VmNicInventory::getDeviceId))
                            .collect(Collectors.toList());
                    Set<String> matchedNicUuids = new HashSet<>();

                    for (VmNicInfo vmNicInfo : ret.getNicInfos()) {
                        if (vmNicInfo.getAlias() != null && vmNicInfo.getAlias().endsWith("-slave1")) {
                            continue;
                        }
                        VmNicInventory nic = null;
                        if (!StringUtils.isEmpty(vmNicInfo.getNicInternalName())) {
                            nic = orderedNics.stream()
                                    .filter(n -> vmNicInfo.getNicInternalName().equals(n.getInternalName()))
                                    .findFirst()
                                    .orElse(null);
                        }
                        if (nic == null) {
                            nic = orderedNics.stream()
                                    .filter(n -> !matchedNicUuids.contains(n.getUuid())
                                            && StringUtils.equalsIgnoreCase(n.getMac(), vmNicInfo.getMacAddress()))
                                    .findFirst()
                                    .orElse(null);
                        }
                        if (nic == null) {
                            continue;
                        }

                        matchedNicUuids.add(nic.getUuid());
                        SystemTagCreator creator = KVMSystemTags.VMNIC_PCI_ADDRESS.newSystemTagCreator(nic.getUuid());
                        creator.inherent = true;
                        creator.recreate = true;
                        creator.setTagByTokens(map(e(KVMSystemTags.VMNIC_PCI_ADDRESS_TOKEN, vmNicInfo.getDeviceAddress().toString())));
                        creator.create();
                    }
                }
                bus.reply(msg, reply);
                completion.done();
            }

            @Override
            public void fail(ErrorCode err) {
                StartVmOnHypervisorReply reply = new StartVmOnHypervisorReply();
                reply.setError(err(ORG_ZSTACK_KVM_10082, HostErrors.FAILED_TO_START_VM_ON_HYPERVISOR, "failed to start vm[uuid: %s] on kvm host[uuid: %s], because %s",
                        spec.getVmInventory().getUuid(), self.getUuid(), err));
                extEmitter.startVmOnKvmFailed(KVMHostInventory.valueOf(getSelf()), spec, err);
                bus.reply(msg, reply);
                completion.done();
            }
        });
    }

    private void addons(final VmInstanceSpec spec, StartVmCmd cmd) {
        KVMAddons.Channel chan = new KVMAddons.Channel();
        chan.setSocketPath(makeChannelSocketPath(spec.getVmInventory().getUuid()));
        chan.setTargetName("org.qemu.guest_agent.0");
        cmd.getAddons().put(KVMAddons.Channel.NAME, chan);
        logger.debug(String.format("make kvm channel device[path:%s, target:%s]", chan.getSocketPath(), chan.getTargetName()));

    }

    private String makeChannelSocketPath(String apvmuuid) {
        return PathUtil.join(String.format("/var/lib/libvirt/qemu/%s", apvmuuid));
    }

    private void handle(final StartVmOnHypervisorMsg msg) {
        inQueue().name(String.format("start-vm-on-kvm-%s", self.getUuid()))
                .asyncBackup(msg)
                .run(chain -> startVmInQueue(msg, chain));
    }

    private void startVmInQueue(StartVmOnHypervisorMsg msg, SyncTaskChain outterChain) {
        thdf.chainSubmit(new ChainTask(msg, outterChain) {
            @Override
            public String getSyncSignature() {
                return getName();
            }

            @Override
            public void run(final SyncTaskChain chain) {
                startVm(msg.getVmSpec(), msg, new NoErrorCompletion(chain, outterChain) {
                    @Override
                    public void done() {
                        chain.next();
                        outterChain.next();
                    }
                });
            }

            @Override
            public String getName() {
                return String.format("start-vm-on-kvm-%s-inner-queue", self.getUuid());
            }

            @Override
            protected int getSyncLevel() {
                return KVMGlobalConfig.VM_CREATE_CONCURRENCY.value(Integer.class);
            }
        });
    }

    protected void handle(final CheckNetworkPhysicalInterfaceMsg msg) {
        inQueue().name(String.format("check-network-physical-interface-on-host-%s", self.getUuid()))
                .asyncBackup(msg)
                .run(chain -> checkPhysicalInterface(msg, new NoErrorCompletion(chain) {
                    @Override
                    public void done() {
                        chain.next();
                    }
                }));
    }

    protected void handle(final BatchCheckNetworkPhysicalInterfaceMsg msg) {
        inQueue().name(String.format("check-network-physical-interface-on-host-%s", self.getUuid()))
                .asyncBackup(msg)
                .run(chain -> batchCheckPhysicalInterface(msg, new NoErrorCompletion(chain) {
                    @Override
                    public void done() {
                        chain.next();
                    }
                }));
    }

    private void pauseVm(final PauseVmOnHypervisorMsg msg, final NoErrorCompletion completion) {
        checkStatus();
        final VmInstanceInventory vminv = msg.getVmInventory();
        PauseVmOnHypervisorReply reply = new PauseVmOnHypervisorReply();
        PauseVmCmd cmd = new PauseVmCmd();
        cmd.setUuid(vminv.getUuid());
        cmd.setTimeout(120);
        new Http<>(pauseVmPath, cmd, PauseVmResponse.class).call(new ReturnValueCompletion<PauseVmResponse>(msg, completion) {
            @Override
            public void success(PauseVmResponse ret) {
                if (!ret.isSuccess()) {
                    reply.setError(err(ORG_ZSTACK_KVM_10083, HostErrors.FAILED_TO_STOP_VM_ON_HYPERVISOR, "unable to pause vm[uuid:%s,  name:%s] on kvm host[uuid:%s, ip:%s], because %s", vminv.getUuid(),
                            vminv.getName(), self.getUuid(), self.getManagementIp(), ret.getError()));
                    logger.warn(reply.getError().getDetails());
                }
                bus.reply(msg, reply);
                completion.done();
            }

            @Override
            public void fail(ErrorCode err) {
                reply.setError(err);
                bus.reply(msg, reply);
                completion.done();
            }
        });
    }

    private void handle(final PauseVmOnHypervisorMsg msg) {
        inQueue().name(String.format("pause-vm-%s-on-host-%s", msg.getVmInventory().getUuid(), self.getUuid()))
                .asyncBackup(msg)
                .run(chain -> pauseVm(msg, new NoErrorCompletion(chain) {
                    @Override
                    public void done() {
                        chain.next();
                    }
                }));
    }

    private void handle(final ResumeVmOnHypervisorMsg msg) {
        inQueue().name(String.format("resume-vm-%s-on-host-%s", msg.getVmInventory().getUuid(), self.getUuid()))
                .asyncBackup(msg)
                .run(chain -> resumeVm(msg, new NoErrorCompletion(chain) {
                    @Override
                    public void done() {
                        chain.next();
                    }
                }));
    }

    private void resumeVm(final ResumeVmOnHypervisorMsg msg, final NoErrorCompletion completion) {
        checkStatus();
        final VmInstanceInventory vminv = msg.getVmInventory();
        ResumeVmOnHypervisorReply reply = new ResumeVmOnHypervisorReply();
        ResumeVmCmd cmd = new ResumeVmCmd();
        cmd.setUuid(vminv.getUuid());
        cmd.setTimeout(120);

        new Http<>(resumeVmPath, cmd, ResumeVmResponse.class).call(new ReturnValueCompletion<ResumeVmResponse>(msg, completion) {
            @Override
            public void success(ResumeVmResponse ret) {
                if (!ret.isSuccess()) {
                    reply.setError(err(ORG_ZSTACK_KVM_10084, HostErrors.FAILED_TO_STOP_VM_ON_HYPERVISOR, "unable to resume vm[uuid:%s,  name:%s] on kvm host[uuid:%s, ip:%s], because %s", vminv.getUuid(),
                            vminv.getName(), self.getUuid(), self.getManagementIp(), ret.getError()));
                    logger.warn(reply.getError().getDetails());
                }
                bus.reply(msg, reply);
                completion.done();
            }

            @Override
            public void fail(ErrorCode err) {
                reply.setError(err);
                bus.reply(msg, reply);
                completion.done();
            }
        });
    }

    private void batchCheckPhysicalInterface(BatchCheckNetworkPhysicalInterfaceMsg msg, NoErrorCompletion completion) {
        checkState();
        CheckPhysicalNetworkInterfaceCmd cmd = new CheckPhysicalNetworkInterfaceCmd();
        msg.getPhysicalInterfaces().forEach(cmd::addInterfaceName);
        BatchCheckNetworkPhysicalInterfaceReply reply = new BatchCheckNetworkPhysicalInterfaceReply();
        CheckPhysicalNetworkInterfaceResponse rsp = restf.syncJsonPost(checkPhysicalNetworkInterfacePath, cmd, CheckPhysicalNetworkInterfaceResponse.class);
        if (!rsp.isSuccess()) {
            if (rsp.getFailedInterfaceNames().isEmpty()) {
                reply.setError(operr(ORG_ZSTACK_KVM_10085, "operation error, because:%s", rsp.getError()));
            } else {
                reply.setError(operr(ORG_ZSTACK_KVM_10086, "failed to check physical network interfaces[names : %s] on kvm host[uuid:%s, ip:%s]",
                        rsp.getFailedInterfaceNames(), context.getInventory().getUuid(), context.getInventory().getManagementIp()));
            }
        }
        bus.reply(msg, reply);
        completion.done();
    }

    private void checkPhysicalInterface(CheckNetworkPhysicalInterfaceMsg msg, NoErrorCompletion completion) {
        checkState();
        CheckPhysicalNetworkInterfaceCmd cmd = new CheckPhysicalNetworkInterfaceCmd();
        cmd.addInterfaceName(msg.getPhysicalInterface());
        CheckNetworkPhysicalInterfaceReply reply = new CheckNetworkPhysicalInterfaceReply();
        CheckPhysicalNetworkInterfaceResponse rsp = restf.syncJsonPost(checkPhysicalNetworkInterfacePath, cmd, CheckPhysicalNetworkInterfaceResponse.class);
        if (!rsp.isSuccess()) {
            if (rsp.getFailedInterfaceNames().isEmpty()) {
                reply.setError(operr(ORG_ZSTACK_KVM_10087, "operation error, because:%s", rsp.getError()));
            } else {
                reply.setError(operr(ORG_ZSTACK_KVM_10088, "failed to check physical network interfaces[names : %s] on kvm host[uuid:%s, ip:%s]",
                        msg.getPhysicalInterface(), context.getInventory().getUuid(), context.getInventory().getManagementIp()));
            }
        }
        bus.reply(msg, reply);
        completion.done();
    }

    @Override
    public void handleMessage(Message msg) {
        try {
            if (msg instanceof APIMessage) {
                handleApiMessage((APIMessage) msg);
            } else {
                handleLocalMessage(msg);
            }
        } catch (Exception e) {
            bus.logExceptionWithMessageDump(msg, e);
            bus.replyErrorByMessageType(msg, e);
        }
    }

    @Override
    public void changeStateHook(HostState current, HostStateEvent stateEvent, HostState next) {
    }

    @Override
    public void deleteHook() {
    }

    @Override
    protected HostInventory getSelfInventory() {
        return KVMHostInventory.valueOf(getSelf());
    }

    private void doReconnectHostDueToPingResult(PingResponse ret) {
        String info = i18n("detected abnormal status[host uuid change, expected: %s but: %s or agent version change, expected: %s but: %s] of kvmagent," +
                        "it's mainly caused by kvmagent restarts behind zstack management server. Report this to ping task, it will issue a reconnect soon",
                self.getUuid(), ret.getHostUuid(), dbf.getDbVersion(), ret.getVersion());
        logger.warn(info);

        // when host is connecting, skip handling agent config changed issue
        // and agent config change will be detected by next ping
        self = dbf.reload(self);
        if (self.getStatus() == HostStatus.Connecting) {
            logger.debug("host status is %s, ignore version or host uuid changed issue");
            return;
        }

        if (UpgradeGlobalConfig.GRAYSCALE_UPGRADE.value(Boolean.class)) {
            if (!inconsistentHostUuid(ret) && ret.getVersion() != null) {
                logger.debug("skip fire host disconnected event and reconnect host during grayscale upgrade");
                return;
            }

            logger.debug(String.format("still fire host disconnected event during grayscale upgrade because hostUuid[expected:%s, actual:%s] is inconsistent or agent version[%s] is null",
                    self.getUuid(), ret.getHostUuid(), ret.getVersion()));
        }

        if (self.getStatus() == HostStatus.Disconnected) {
            logger.debug(String.format("host[uuid:%s] is already disconnected, skip firing duplicate host disconnected event", self.getUuid()));
            ReconnectHostMsg rmsg = new ReconnectHostMsg();
            rmsg.setHostUuid(self.getUuid());
            bus.makeTargetServiceIdByResourceUuid(rmsg, HostConstant.SERVICE_ID, self.getUuid());
            bus.send(rmsg);
            return;
        }

        changeConnectionState(HostStatusEvent.disconnected);
        new HostDisconnectedCanonicalEvent(self.getUuid(), argerr(ORG_ZSTACK_KVM_10089, info)).fire();

        ReconnectHostMsg rmsg = new ReconnectHostMsg();
        rmsg.setHostUuid(self.getUuid());
        bus.makeTargetServiceIdByResourceUuid(rmsg, HostConstant.SERVICE_ID, self.getUuid());
        bus.send(rmsg);
    }

    private void doUpdateHostConfiguration() {
        thdf.chainSubmit(new ChainTask(null) {
            @Override
            public String getSyncSignature() {
                return String.format("update-kvm-host-configuration-%s", self.getUuid());
            }

            @Override
            public void run(SyncTaskChain chain) {
                ErrorableValue<TargetAwareAgentEndpoint> endpoint = resolveTargetAwareAgentEndpoint(
                        self.getManagementIp(), updateHostConfigurationPath, restf);
                if (!endpoint.isSuccess()) {
                    handleUpdateHostConfigurationFailure(endpoint.error);
                    chain.next();
                    return;
                }
                UpdateHostConfigurationCmd cmd = new UpdateHostConfigurationCmd();
                cmd.hostUuid = self.getUuid();
                cmd.sendCommandUrl = endpoint.result.getSendCommandUrl();
                restf.asyncJsonPost(endpoint.result.getRequestUrl(), cmd, new JsonAsyncRESTCallback<UpdateHostConfigurationResponse>(chain) {
                    @Override
                    public void fail(ErrorCode err) {
                        handleUpdateHostConfigurationFailure(argerr(ORG_ZSTACK_KVM_10090,
                                "failed to update host configuration request for host reconnect: %s", err));
                        chain.next();
                    }

                    @Override
                    public void success(UpdateHostConfigurationResponse rsp) {
                        logger.debug("Update host configuration success");
                        chain.next();
                    }

                    @Override
                    public Class<UpdateHostConfigurationResponse> getReturnClass() {
                        return UpdateHostConfigurationResponse.class;
                    }
                }, TimeUnit.SECONDS, 30);
            }

            protected int getMaxPendingTasks() {
                return 1;
            }

            protected String getDeduplicateString() {
                return getSyncSignature();
            }

            @Override
            public String getName() {
                return getSyncSignature();
            }
        });
    }

    private void handleUpdateHostConfigurationFailure(ErrorCode error) {
        logger.warn(String.format("failed to update host[uuid:%s] configuration: %s", self.getUuid(), error));
        changeConnectionState(HostStatusEvent.disconnected);
        new HostDisconnectedCanonicalEvent(self.getUuid(), error).fire();

        ReconnectHostMsg rmsg = new ReconnectHostMsg();
        rmsg.setHostUuid(self.getUuid());
        bus.makeTargetServiceIdByResourceUuid(rmsg, HostConstant.SERVICE_ID, self.getUuid());
        bus.send(rmsg);
    }

    enum ReconnectHostAction {
        SkipPingExtensionAndReconnect,
        DoPingExtensionAndReconnect,
        DoNothing
    }

    ReconnectHostAction needReconnectHost(PingResponse rsp) {
        if (!self.getUuid().equals(rsp.getHostUuid())) {
            return ReconnectHostAction.SkipPingExtensionAndReconnect;
        }

        if (!dbf.getDbVersion().equals(rsp.getVersion())) {
            return ReconnectHostAction.DoPingExtensionAndReconnect;
        }

        return ReconnectHostAction.DoNothing;
    }

    boolean inconsistentHostUuid(PingResponse rsp) {
        return !self.getUuid().equals(rsp.getHostUuid());
    }

    @Override
    protected void connectHostFailHook(ErrorCode errorCode) {
        if (errorCode.getRootCause().isError(HostErrors.HOST_PASSWORD_HAS_BEEN_CHANGED)) {
            logger.warn(String.format("fail to connect host[uuid:%s] due to wrong SSH password", self.getUuid()));
            new HostDisconnectedCanonicalEvent(self.getUuid(), errorCode).fire();
            // stop tracking host by tracker.trackHost within the current tracking cycle
            return;
        }
        super.connectHostFailHook(errorCode);
    }

    boolean needUpdateHostConfiguration(PingResponse rsp) {
        // host uuid or send command url or version changed
        ErrorableValue<TargetAwareAgentEndpoint> endpoint = resolveTargetAwareAgentEndpoint(
                self.getManagementIp(), pingPath, restf);
        if (!endpoint.isSuccess()) {
            logger.warn(String.format("cannot resolve the management endpoint for host[uuid:%s], " +
                    "skip host configuration update in this ping round: %s", self.getUuid(), endpoint.error));
            return false;
        }
        return !endpoint.result.getSendCommandUrl().equals(rsp.getSendCommandUrl());
    }

    @Override
    protected void pingHook(final Completion completion) {
        FlowChain chain = FlowChainBuilder.newShareFlowChain();
        chain.setName(String.format("ping-kvm-host-%s", self.getUuid()));
        chain.then(new ShareFlow() {
            @Override
            public void setup() {
                flow(new NoRollbackFlow() {
                    String __name__ = "ping-host";

                    @AfterDone
                    List<Runnable> afterDone = new ArrayList<>();

                    @Override
                    public void run(FlowTrigger trigger, Map data) {
                        PingCmd cmd = new PingCmd();
                        cmd.hostUuid = self.getUuid();
                        cmd.kvmagentPhysicalMemoryUsageAlarmThreshold = gcf.getConfigValue(KVMGlobalConfig.CATEGORY, KVMGlobalConfig.KVMAGENT_PHYSICAL_MEMORY_USAGE_ALARM_THRESHOLD.getName(), Long.class);
                        cmd.kvmagentPhysicalMemoryUsageHardLimit = gcf.getConfigValue(KVMGlobalConfig.CATEGORY, KVMGlobalConfig.KVMAGENT_PHYSICAL_MEMORY_USAGE_HARD_LIMIT.getName(), Long.class);
                        restf.asyncJsonPost(pingPath, cmd, new JsonAsyncRESTCallback<PingResponse>(trigger) {
                            @Override
                            public void fail(ErrorCode err) {
                                trigger.fail(err);
                            }

                            @Override
                            public void success(PingResponse ret) {
                                if (!ret.isSuccess()) {
                                    trigger.fail(operr(ORG_ZSTACK_KVM_10091, "%s", ret.getError()));
                                    return;
                                }

                                // update host agent version when open grayScaleUpgrade
                                upgradeChecker.updateAgentVersion(self.getUuid(), AnsibleConstant.KVM_AGENT_NAME, dbf.getDbVersion(), ret.getVersion());

                                ReconnectHostAction action = needReconnectHost(ret);
                                if (!action.equals(ReconnectHostAction.DoNothing)) {
                                    // reconnect host require many steps which may influence the results
                                    // of extension points, so we skip them here and do it after next ping
                                    if (action.equals(ReconnectHostAction.SkipPingExtensionAndReconnect)) {
                                        data.put(KVMConstant.KVM_HOST_SKIP_PING_NO_FAILURE_EXTENSIONS, true);
                                    }

                                    afterDone.add(() -> doReconnectHostDueToPingResult(ret));
                                } else if (needUpdateHostConfiguration(ret)) {
                                    afterDone.add(KVMHost.this::doUpdateHostConfiguration);
                                }

                                trigger.next();
                            }

                            @Override
                            public Class<PingResponse> getReturnClass() {
                                return PingResponse.class;
                            }
                        },TimeUnit.SECONDS, HostGlobalConfig.PING_HOST_TIMEOUT.value(Long.class));
                    }
                });

                flow(new NoRollbackFlow() {
                    String __name__ = "call-ping-no-failure-plugins";

                    @Override
                    public boolean skip(Map data) {
                        return data.get(KVMConstant.KVM_HOST_SKIP_PING_NO_FAILURE_EXTENSIONS) != null;
                    }

                    @Override
                    public void run(FlowTrigger trigger, Map data) {
                        List<KVMPingAgentNoFailureExtensionPoint> exts = pluginRgty.getExtensionList(KVMPingAgentNoFailureExtensionPoint.class);
                        if (exts.isEmpty()) {
                            trigger.next();
                            return;
                        }

                        AsyncLatch latch = new AsyncLatch(exts.size(), new NoErrorCompletion(trigger) {
                            @Override
                            public void done() {
                                trigger.next();
                            }
                        });

                        KVMHostInventory inv = (KVMHostInventory) getSelfInventory();
                        for (KVMPingAgentNoFailureExtensionPoint ext : exts) {
                            ext.kvmPingAgentNoFailure(inv, new NoErrorCompletion(latch) {
                                @Override
                                public void done() {
                                    latch.ack();
                                }
                            });
                        }
                    }
                });

                flow(new NoRollbackFlow() {
                    String __name__ = "call-ping-plugins";

                    @Override
                    public boolean skip(Map data) {
                        return data.get(KVMConstant.KVM_HOST_SKIP_PING_NO_FAILURE_EXTENSIONS) != null;
                    }

                    @Override
                    public void run(FlowTrigger trigger, Map data) {
                        List<KVMPingAgentExtensionPoint> exts = pluginRgty.getExtensionList(KVMPingAgentExtensionPoint.class);
                        Iterator<KVMPingAgentExtensionPoint> it = exts.iterator();
                        callPlugin(it, trigger);
                    }

                    private void callPlugin(Iterator<KVMPingAgentExtensionPoint> it, FlowTrigger trigger) {
                        if (!it.hasNext()) {
                            trigger.next();
                            return;
                        }

                        KVMPingAgentExtensionPoint ext = it.next();
                        logger.debug(String.format("calling KVMPingAgentExtensionPoint[%s]", ext.getClass()));
                        ext.kvmPingAgent((KVMHostInventory) getSelfInventory(), new Completion(trigger) {
                            @Override
                            public void success() {
                                callPlugin(it, trigger);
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

    private void handle(SecretHostGetMsg msg) {
        SecretHostGetReply reply = new SecretHostGetReply();
        if (StringUtils.isBlank(msg.getVmUuid()) || StringUtils.isBlank(msg.getPurpose()) ||
                msg.getKeyVersion() == null || StringUtils.isBlank(msg.getUsageInstance())) {
            reply.setError(operr(ORG_ZSTACK_KVM_10165,
                    "vmUuid, purpose, keyVersion and usageInstance are required for get secret"));
            bus.reply(msg, reply);
            return;
        }

        String url = buildUrl(KVMConstant.KVM_GET_SECRET_PATH);
        KVMAgentCommands.SecretHostGetCmd cmd = new KVMAgentCommands.SecretHostGetCmd();
        cmd.setVmUuid(msg.getVmUuid());
        cmd.setPurpose(msg.getPurpose());
        cmd.setKeyVersion(msg.getKeyVersion());
        cmd.setUsageInstance(msg.getUsageInstance());
        Map<String, String> headers = new HashMap<>();
        headers.put(Constants.AGENT_HTTP_HEADER_RESOURCE_UUID, getSelf().getUuid());
        Http<KVMAgentCommands.SecretHostGetResponse> http = new Http<>(url, cmd, KVMAgentCommands.SecretHostGetResponse.class);
        http.runBeforeAsyncJsonPostExts(headers);
        restf.asyncJsonPost(url, http.commandStr, headers, new JsonAsyncRESTCallback<KVMAgentCommands.SecretHostGetResponse>(msg, reply) {
            @Override
            public void fail(ErrorCode err) {
                reply.setError(err != null ? err : operr(ORG_ZSTACK_KVM_10165, "get secret on agent failed"));
                bus.reply(msg, reply);
            }

            @Override
            public void success(KVMAgentCommands.SecretHostGetResponse rsp) {
                if (rsp != null && rsp.isSuccess() && StringUtils.isNotBlank(rsp.getSecretUuid())) {
                    reply.setSecretUuid(rsp.getSecretUuid());
                } else if (rsp != null && rsp.isSuccess()) {
                    ErrorCode err = new ErrorCode();
                    err.setCode(SecretHostGetReply.ERROR_CODE_SECRET_NOT_FOUND);
                    err.setDetails("get secret succeeded but secretUuid is empty");
                    reply.setError(err);
                } else {
                    reply.setError(buildSecretAgentError(rsp, "get secret failed"));
                }
                bus.reply(msg, reply);
            }

            @Override
            public Class<KVMAgentCommands.SecretHostGetResponse> getReturnClass() {
                return KVMAgentCommands.SecretHostGetResponse.class;
            }
        }, TimeUnit.SECONDS, KVMConstant.ENVELOPE_KEY_HTTP_TIMEOUT_SEC);
    }

    private void handle(ResolveVtpmLibvirtSecretOnHypervisorMsg msg) {
        ResolveVtpmLibvirtSecretOnHypervisorReply reply = new ResolveVtpmLibvirtSecretOnHypervisorReply();
        if (StringUtils.isBlank(msg.getVmUuid()) || StringUtils.isBlank(msg.getHostUuid())) {
            reply.setError(operr(ORG_ZSTACK_KVM_10165,
                    "vmUuid and hostUuid are required for vTPM resolve libvirt secret uuid"));
            bus.reply(msg, reply);
            return;
        }

        KVMAgentCommands.ResolveVtpmLibvirtSecretCmd cmd = new KVMAgentCommands.ResolveVtpmLibvirtSecretCmd();
        cmd.setVmUuid(msg.getVmUuid());
        KVMHostAsyncHttpCallMsg kmsg = new KVMHostAsyncHttpCallMsg();
        kmsg.setCommand(cmd);
        kmsg.setPath(KVMConstant.KVM_VTPM_RESOLVE_LIBVIRT_SECRET_UUID_PATH);
        kmsg.setHostUuid(msg.getHostUuid());
        bus.makeTargetServiceIdByResourceUuid(kmsg, HostConstant.SERVICE_ID, msg.getHostUuid());
        bus.send(kmsg, new CloudBusCallBack(msg) {
            @Override
            public void run(MessageReply r) {
                if (!r.isSuccess()) {
                    reply.setError(r.getError());
                    bus.reply(msg, reply);
                    return;
                }
                KVMHostAsyncHttpCallReply kreply = r.castReply();
                KVMAgentCommands.ResolveVtpmLibvirtSecretResponse rsp =
                        kreply.toResponse(KVMAgentCommands.ResolveVtpmLibvirtSecretResponse.class);
                if (rsp != null && rsp.isSuccess() && StringUtils.isNotBlank(rsp.getSecretUuid())) {
                    reply.setSecretUuid(rsp.getSecretUuid());
                } else if (rsp != null && rsp.isSuccess()) {
                    reply.setError(operr(ORG_ZSTACK_KVM_10165, "vTPM resolve succeeded but secretUuid is empty"));
                } else {
                    reply.setError(buildSecretAgentError(rsp, "vTPM resolve libvirt secret uuid failed"));
                }
                bus.reply(msg, reply);
            }
        });
    }

    private void handle(SecretHostDefineMsg msg) {
        SecretHostDefineReply reply = new SecretHostDefineReply();
        if (org.apache.commons.lang.StringUtils.isBlank(msg.getDekBase64())) {
            reply.setError(operr(ORG_ZSTACK_KVM_10165, "dekBase64 is required"));
            bus.reply(msg, reply);
            return;
        }
        if (StringUtils.isBlank(msg.getVmUuid()) || StringUtils.isBlank(msg.getPurpose()) ||
                msg.getKeyVersion() == null || StringUtils.isBlank(msg.getUsageInstance())) {
            reply.setError(operr(ORG_ZSTACK_KVM_10165,
                    "vmUuid, purpose, keyVersion and usageInstance are required for ensure secret"));
            bus.reply(msg, reply);
            return;
        }
        String hostUuid = getSelf().getUuid();
        HostKeyIdentityVO identity = HostKeyIdentityHelper.getHostKeyIdentity(dbf, hostUuid);
        String pubKey = identity != null ? org.apache.commons.lang.StringUtils.trimToNull(identity.getPublicKey()) : null;
        Boolean verifyOk = identity != null ? identity.getVerified() : null;
        if (pubKey == null) {
            reply.setError(operr(ORG_ZSTACK_KVM_10165, "no public key for host, connect/reconnect did not sync key"));
            bus.reply(msg, reply);
            return;
        }
        String storedFingerprint = StringUtils.trimToNull(identity.getFingerprint());
        String computed = HostKeyIdentityHelper.fingerprintFromPublicKey(pubKey);
        if (storedFingerprint == null || !StringUtils.equals(storedFingerprint, computed)) {
            reply.setError(operr(ORG_ZSTACK_KVM_10165,
                    "host public key fingerprint mismatch, key may be corrupted or tampered"));
            bus.reply(msg, reply);
            return;
        }
        if (!Boolean.TRUE.equals(verifyOk)) {
            reply.setError(operr(ORG_ZSTACK_KVM_10165, "host secret key verify not ok, not synced"));
            bus.reply(msg, reply);
            return;
        }
        byte[] dekRaw;
        try {
            dekRaw = java.util.Base64.getDecoder().decode(msg.getDekBase64().trim());
        } catch (IllegalArgumentException e) {
            reply.setError(operr(ORG_ZSTACK_KVM_10165, "invalid dekBase64: %s", e.getMessage()));
            bus.reply(msg, reply);
            return;
        }
        if (dekRaw == null || dekRaw.length == 0) {
            reply.setError(operr(ORG_ZSTACK_KVM_10165, "dekBase64 decoded to empty"));
            bus.reply(msg, reply);
            return;
        }

        if (dekRaw.length > KVMConstant.MAX_DEK_BYTES) {
            reply.setError(operr(ORG_ZSTACK_KVM_10165, "dekBase64 decoded payload is too large"));
            bus.reply(msg, reply);
            return;
        }

        byte[] pubKeyBytes;
        try {
            pubKeyBytes = java.util.Base64.getDecoder().decode(pubKey);
        } catch (IllegalArgumentException e) {
            reply.setError(operr(ORG_ZSTACK_KVM_10165, "invalid host public key in DB: %s", e.getMessage()));
            bus.reply(msg, reply);
            return;
        }
        if (pubKeyBytes == null || pubKeyBytes.length != 32) {
            reply.setError(operr(ORG_ZSTACK_KVM_10165, "host public key must be 32 bytes (X25519)"));
            bus.reply(msg, reply);
            return;
        }
        java.util.List<HostSecretEnvelopeCryptoExtensionPoint> sealers = pluginRegistry.getExtensionList(HostSecretEnvelopeCryptoExtensionPoint.class);
        if (sealers == null || sealers.isEmpty()) {
            reply.setError(operr(ORG_ZSTACK_KVM_10165,
                    "host secret envelope sealer not available (premium crypto module required)"));
            bus.reply(msg, reply);
            return;
        }
        byte[] envelope;
        try {
            envelope = sealers.get(0).seal(pubKeyBytes, dekRaw);
        } catch (Exception e) {
            reply.setError(operr(ORG_ZSTACK_KVM_10165, "HPKE seal failed: %s", e.getMessage()));
            bus.reply(msg, reply);
            return;
        }
        String envelopeDekBase64 = java.util.Base64.getEncoder().encodeToString(envelope);
        String url = buildUrl(KVMConstant.KVM_ENSURE_SECRET_PATH);
        KVMAgentCommands.SecretHostDefineCmd cmd = new KVMAgentCommands.SecretHostDefineCmd();
        cmd.setEncryptedDek(envelopeDekBase64);
        cmd.setVmUuid(msg.getVmUuid());
        cmd.setPurpose(msg.getPurpose());
        cmd.setKeyVersion(msg.getKeyVersion());
        cmd.setSecretUuid(msg.getSecretUuid());
        cmd.setDescription(msg.getDescription() != null ? msg.getDescription() : "");
        cmd.setUsageInstance(msg.getUsageInstance());
        Map<String, String> headers = new HashMap<>();
        headers.put(Constants.AGENT_HTTP_HEADER_RESOURCE_UUID, getSelf().getUuid());
        Http<KVMAgentCommands.SecretHostDefineResponse> http = new Http<>(url, cmd, KVMAgentCommands.SecretHostDefineResponse.class);
        http.runBeforeAsyncJsonPostExts(headers);
        restf.asyncJsonPost(url, http.commandStr, headers, new JsonAsyncRESTCallback<KVMAgentCommands.SecretHostDefineResponse>(msg, reply) {
            @Override
            public void fail(ErrorCode err) {
                reply.setError(err != null ? err : operr(ORG_ZSTACK_KVM_10165, "ensure secret on agent failed"));
                bus.reply(msg, reply);
            }

            @Override
            public void success(KVMAgentCommands.SecretHostDefineResponse rsp) {
                if (rsp != null && rsp.isSuccess()) {
                    if (rsp.getSecretUuid() != null) {
                        reply.setSecretUuid(rsp.getSecretUuid());
                    }
                } else {
                    reply.setError(buildSecretAgentError(rsp, "ensure secret failed"));
                }
                bus.reply(msg, reply);
            }

            @Override
            public Class<KVMAgentCommands.SecretHostDefineResponse> getReturnClass() {
                return KVMAgentCommands.SecretHostDefineResponse.class;
            }
        }, TimeUnit.SECONDS, KVMConstant.ENVELOPE_KEY_HTTP_TIMEOUT_SEC);
    }

    private void handle(SecretHostDeleteMsg msg) {
        SecretHostDeleteReply reply = new SecretHostDeleteReply();
        if (StringUtils.isBlank(msg.getVmUuid()) || StringUtils.isBlank(msg.getPurpose()) ||
                StringUtils.isBlank(msg.getUsageInstance()) || msg.getKeyVersion() == null) {
            reply.setError(operr(ORG_ZSTACK_KVM_10165,
                    "vmUuid, purpose, keyVersion and usageInstance are required for delete secret"));
            bus.reply(msg, reply);
            return;
        }

        String url = buildUrl(KVMConstant.KVM_DELETE_SECRET_PATH);
        KVMAgentCommands.SecretHostDeleteCmd cmd = new KVMAgentCommands.SecretHostDeleteCmd();
        cmd.setVmUuid(msg.getVmUuid());
        cmd.setPurpose(msg.getPurpose());
        cmd.setKeyVersion(msg.getKeyVersion());
        cmd.setUsageInstance(msg.getUsageInstance());
        Map<String, String> headers = new HashMap<>();
        headers.put(Constants.AGENT_HTTP_HEADER_RESOURCE_UUID, getSelf().getUuid());
        Http<KVMAgentCommands.SecretHostDeleteResponse> http = new Http<>(url, cmd, KVMAgentCommands.SecretHostDeleteResponse.class);
        http.runBeforeAsyncJsonPostExts(headers);
        restf.asyncJsonPost(url, http.commandStr, headers, new JsonAsyncRESTCallback<KVMAgentCommands.SecretHostDeleteResponse>(msg, reply) {
            @Override
            public void fail(ErrorCode err) {
                reply.setError(err != null ? err : operr(ORG_ZSTACK_KVM_10165, "delete secret on agent failed"));
                bus.reply(msg, reply);
            }

            @Override
            public void success(KVMAgentCommands.SecretHostDeleteResponse rsp) {
                if (rsp == null || !rsp.isSuccess()) {
                    ErrorCode agentErr = buildSecretAgentError(rsp, "delete secret failed");
                    if (!SecretHostGetReply.ERROR_CODE_SECRET_NOT_FOUND.equals(agentErr.getCode())) {
                        reply.setError(agentErr);
                    }
                }
                bus.reply(msg, reply);
            }

            @Override
            public Class<KVMAgentCommands.SecretHostDeleteResponse> getReturnClass() {
                return KVMAgentCommands.SecretHostDeleteResponse.class;
            }
        }, TimeUnit.SECONDS, KVMConstant.ENVELOPE_KEY_HTTP_TIMEOUT_SEC);
    }

    private ErrorCode buildSecretAgentError(KVMAgentCommands.AgentResponse rsp, String defaultMessage) {
        String raw = rsp != null ? StringUtils.trimToNull(rsp.getError()) : null;
        if (raw == null) {
            return operr(ORG_ZSTACK_KVM_10165, defaultMessage);
        }
        String stable = stableKeyAgentErrorCodeFromRawMessage(raw);
        if (stable != null) {
            ErrorCode err = new ErrorCode();
            err.setCode(stable);
            err.setDetails(raw);
            return err;
        }
        return operr(ORG_ZSTACK_KVM_10165, "%s: %s", defaultMessage, raw);
    }

    private static String stableKeyAgentErrorCodeFromRawMessage(String raw) {
        String t = raw.trim();
        int colon = t.indexOf(':');
        String head = (colon >= 0 ? t.substring(0, colon) : t).trim();
        if (head.isEmpty()) {
            return null;
        }
        if (SecretHostGetReply.ERROR_CODE_SECRET_NOT_FOUND.equals(head)) {
            return head;
        }
        if (head.startsWith("KEY_AGENT_")) {
            return head;
        }
        return null;
    }

    @Override
    protected void deleteTakeOverFlag(Completion completion) {
        if (CoreGlobalProperty.UNIT_TEST_ON) {
            completion.success();
            return;
        }

        SshShell sshShell = Platform.New(() -> new SshShell());
        sshShell.setHostname(getSelf().getManagementIp());
        sshShell.setUsername(getSelf().getUsername());
        sshShell.setPassword(getSelf().getPassword());
        sshShell.setPort(getSelf().getPort());
        SshResult ret = sshShell.runCommandWithPseudoTty(String.format("sudo /bin/sh -c \"rm -rf %s\"", hostTakeOverFlagPath));
        if (ret.isSshFailure() || ret.getReturnCode() != 0) {
            completion.fail(operr(ORG_ZSTACK_KVM_10092, ret.getExitErrorMessage()));
            return;
        }
        completion.success();
    }

    @Override
    protected int getVmMigrateQuantity() {
        return KVMGlobalConfig.VM_MIGRATION_QUANTITY.value(Integer.class);
    }

    private ErrorCode connectToAgent() {
        ErrorCode errCode = null;
        String requestUrl = connectPath;
        try {
            ErrorableValue<TargetAwareAgentEndpoint> endpoint = resolveTargetAwareAgentEndpoint(
                    self.getManagementIp(), connectPath, restf);
            if (!endpoint.isSuccess()) {
                return endpoint.error;
            }
            requestUrl = endpoint.result.getRequestUrl();
            ConnectCmd cmd = new ConnectCmd();
            cmd.setHostUuid(self.getUuid());
            cmd.setSendCommandUrl(endpoint.result.getSendCommandUrl());
            cmd.setIptablesRules(KVMGlobalProperty.IPTABLES_RULES);
            cmd.setIgnoreMsrs(KVMGlobalConfig.KVM_IGNORE_MSRS.value(Boolean.class));
            cmd.setTcpServerPort(KVMGlobalProperty.TCP_SERVER_PORT);
            cmd.setVersion(dbf.getDbVersion());
            cmd.setInstallHostShutdownHook(KVMGlobalConfig.INSTALL_HOST_SHUTDOWN_HOOK.value(Boolean.class));
            if (HostSystemTags.PAGE_TABLE_EXTENSION_DISABLED.hasTag(self.getUuid(), HostVO.class) || !KVMSystemTags.EPT_CPU_FLAG.hasTag(self.getUuid())) {
                cmd.setPageTableExtensionDisabled(true);
            }
            ConnectResponse rsp = restf.syncJsonPost(requestUrl, cmd, ConnectResponse.class);
            if (!rsp.isSuccess()) {
                errCode = operr(ORG_ZSTACK_KVM_10093, "unable to connect to kvm host[uuid:%s, ip:%s, url:%s], because %s",
                        self.getUuid(), self.getManagementIp(), requestUrl, rsp.getError());
            } else {
                if (rsp.isFirstConnect()) {
                    long cutoffMillis = rsp.getAgentStartTimeMillis() - TimeUnit.SECONDS.toMillis(60);
                    int drained = restf.failPendingCallsForResourceBefore(self.getUuid(), cutoffMillis,
                            operr(ORG_ZSTACK_CORE_REST_10013,
                                    "kvmagent on host[uuid:%s] restarted at %s, pending HTTP call sent before %s aborted",
                                    self.getUuid(), rsp.getAgentStartTimeMillis(), cutoffMillis));
                    if (drained > 0) {
                        logger.info(String.format("kvmagent on host[uuid:%s] restarted at %d, drained %d pending HTTP call(s)",
                                self.getUuid(), rsp.getAgentStartTimeMillis(), drained));
                    }
                }
                VersionComparator libvirtVersion = new VersionComparator(rsp.getLibvirtVersion());
                VersionComparator qemuVersion = new VersionComparator(rsp.getQemuVersion());
                boolean liveSnapshot = libvirtVersion.compare(KVMConstant.MIN_LIBVIRT_LIVESNAPSHOT_VERSION) >= 0
                        && qemuVersion.compare(KVMConstant.MIN_QEMU_LIVESNAPSHOT_VERSION) >= 0;

                final HostOperationSystem hostOS = factory.getHostOS(self.getUuid());

                if (liveSnapshot) {
                    logger.debug(String.format("kvm host[OS:%s, uuid:%s, name:%s, ip:%s] supports live snapshot with libvirt[version:%s], qemu[version:%s]",
                            hostOS, self.getUuid(), self.getName(), self.getManagementIp(), rsp.getLibvirtVersion(), rsp.getQemuVersion()));

                    recreateNonInherentTag(HostSystemTags.LIVE_SNAPSHOT);
                } else {
                    HostSystemTags.LIVE_SNAPSHOT.deleteInherentTag(self.getUuid());
                }
            }
        } catch (RestClientException e) {
            errCode = operr(ORG_ZSTACK_KVM_10094, "unable to connect to kvm host[uuid:%s, ip:%s, url:%s], because %s", self.getUuid(), self.getManagementIp(),
                    requestUrl, e.getMessage());
        } catch (Throwable t) {
            logger.warn(t.getMessage(), t);
            errCode = inerr(ORG_ZSTACK_KVM_10095, t.getMessage());
        }

        return errCode;
    }

    private KVMHostVO getSelf() {
        return (KVMHostVO) self;
    }

    private void continueConnect(final ConnectHostInfo info, final Completion completion) {
        ErrorCode errCode = connectToAgent();
        if (errCode != null) {
            throw new OperationFailureException(errCode);
        }

        FlowChain chain = FlowChainBuilder.newSimpleFlowChain();
        chain.setName(String.format("continue-connecting-kvm-host-%s-%s", self.getManagementIp(), self.getUuid()));
        chain.getData().put(KVMConstant.CONNECT_HOST_PRIMARYSTORAGE_ERROR, new ErrorCodeList());
        chain.allowWatch();
        for (KVMHostConnectExtensionPoint extp : factory.getConnectExtensions()) {
            KVMHostConnectedContext ctx = new KVMHostConnectedContext();
            ctx.setInventory((KVMHostInventory) getSelfInventory());
            ctx.setNewAddedHost(info.isNewAdded());
            ctx.setBaseUrl(baseUrl);
            ctx.setSkipPackages(info.getSkipPackages());

            chain.then(extp.createKvmHostConnectingFlow(ctx));
        }

        chain.done(new FlowDoneHandler(completion) {
            @Override
            public void handle(Map data) {
                if (noStorageAccessible()) {
                    ErrorCodeList errorCodeList = (ErrorCodeList) data.get(KVMConstant.CONNECT_HOST_PRIMARYSTORAGE_ERROR);
                    completion.fail(operr(ORG_ZSTACK_KVM_10096, "host can not access any primary storage, %s", errorCodeList != null && StringUtils.isNotEmpty(errorCodeList.getReadableDetails()) ? errorCodeList.getReadableDetails() : "please check network"));
                } else {
                    if (CoreGlobalProperty.UNIT_TEST_ON) {
                        completion.success();
                        return;
                    }

                    SshShell sshShell = Platform.New(() -> new SshShell());
                    sshShell.setHostname(getSelf().getManagementIp());
                    sshShell.setUsername(getSelf().getUsername());
                    sshShell.setPassword(getSelf().getPassword());
                    sshShell.setPort(getSelf().getPort());
                    SshResult ret = sshShell.runCommandWithPseudoTty(String.format("sudo /bin/sh -c \"echo uuid:%s > %s\"", self.getUuid(), hostTakeOverFlagPath));

                    if (ret.isSshFailure() || ret.getReturnCode() != 0) {
                        completion.fail(operr(ORG_ZSTACK_KVM_10097, ret.getExitErrorMessage()));
                        return;
                    }
                    completion.success();
                }
            }
        }).error(new FlowErrorHandler(completion) {
            @Override
            public void handle(ErrorCode errCode, Map data) {
                completion.fail(err(ORG_ZSTACK_KVM_10098, HostErrors.CONNECTION_ERROR, errCode, "connection error for KVM host[uuid:%s, ip:%s]", self.getUuid(),
                        self.getManagementIp()));
            }
        }).start();
    }

    @Transactional(readOnly = true)
    private boolean noStorageAccessible(){
        // detach ps will delete PrimaryStorageClusterRefVO first.
        List<String> attachedPsUuids = Q.New(PrimaryStorageClusterRefVO.class)
                .select(PrimaryStorageClusterRefVO_.primaryStorageUuid)
                .eq(PrimaryStorageClusterRefVO_.clusterUuid, self.getClusterUuid())
                .listValues();

        long attachedPsCount = attachedPsUuids.size();
        long inaccessiblePsCount = attachedPsCount == 0 ? 0 : Q.New(PrimaryStorageHostRefVO.class)
                .eq(PrimaryStorageHostRefVO_.hostUuid, self.getUuid())
                .eq(PrimaryStorageHostRefVO_.status, PrimaryStorageHostStatus.Disconnected)
                .in(PrimaryStorageHostRefVO_.primaryStorageUuid, attachedPsUuids)
                .count();

        return inaccessiblePsCount == attachedPsCount && attachedPsCount > 0;
    }

    @Transactional(readOnly = true)
    private long getLibvirtRestartedEchoTimeout() {
        long vmCount = KVMHostUtils.countVmsForLibvirtRestartEchoTimeout(self.getUuid());
        long timeout = KVMHostUtils.calculateLibvirtRestartEchoTimeoutMillis(vmCount);
        logger.info(String.format("extend kvmagent echo timeout after libvirtd restart on host[uuid:%s, vmCount:%s] to %sms",
                self.getUuid(), vmCount, timeout));
        return timeout;
    }

    private void updateHostOsInformation(String distro, String release, String version) {
        final KVMHostVO kvmHostVO = getSelf();
        kvmHostVO.setOsDistribution(distro);
        kvmHostVO.setOsRelease(release);
        kvmHostVO.setOsVersion(version);
        self = dbf.updateAndRefresh(kvmHostVO);

        // for compatibility
        createTagWithoutNonValue(HostSystemTags.OS_DISTRIBUTION, HostSystemTags.OS_DISTRIBUTION_TOKEN, distro, true);
        createTagWithoutNonValue(HostSystemTags.OS_RELEASE, HostSystemTags.OS_RELEASE_TOKEN, release, true);
        createTagWithoutNonValue(HostSystemTags.OS_VERSION, HostSystemTags.OS_VERSION_TOKEN, version, true);
    }

    private void createTagWithoutNonValue(SystemTag tag, String token, String value, boolean inherent) {
        if (value == null || value.isEmpty()) {
            return;
        }
        recreateTag(tag, token, value, inherent);
    }

    private void recreateNonInherentTag(SystemTag tag, String token, String value) {
        recreateTag(tag, token, value, false);
    }

    private void recreateNonInherentTag(SystemTag tag) {
        recreateTag(tag, null, null, false);
    }

    private void recreateInherentTag(SystemTag tag, String token, String value) {
        recreateTag(tag, token, value, true);
    }

    private void recreateTag(SystemTag tag, String token, String value, boolean inherent) {
        SystemTagCreator creator = tag.newSystemTagCreator(self.getUuid());
        Optional.ofNullable(token).ifPresent(it -> creator.setTagByTokens(Collections.singletonMap(token, value)));
        creator.inherent = inherent;
        creator.recreate = true;
        creator.create();
    }

    protected void checkHostSshCredentials(FlowTrigger trigger) {
        int timeout = KVMGlobalConfig.SSH_CREDENTIAL_CHECK_TIMEOUT.value(Integer.class);
        try {
            ErrorCode passwordError = connectWithSSHPassword(timeout);
            if (passwordError == null) {
                trigger.next();
                return;
            }

            ErrorCode privateKeyError = connectWithPrivateKey(timeout);
            if (privateKeyError == null) {
                trigger.fail(err(ORG_ZSTACK_KVM_10100, HostErrors.HOST_PASSWORD_HAS_BEEN_CHANGED,
                        "host password has been changed. " +
                                "Please update host password in management node by UpdateKVMHostAction with host UUID[%s]",
                        self.getUuid()));
                return;
            }
            trigger.fail(passwordError);
        } catch (ShellUtils.ShellTimeoutException e) {
            // A timeout does not establish that the password changed. Reporting that error
            // would stop automatic reconnects until the user updates the password.
            trigger.fail(touterr(ORG_ZSTACK_KVM_10163,
                    "SSH credential check on host[UUID=%s, ip=%s] timed out after %s seconds",
                    self.getUuid(), self.getManagementIp(), timeout));
        }
    }

    private ErrorCode connectWithSSHPassword(int timeout) {
        SshShell sshShell = Platform.New(SshShell::new);
        sshShell.setHostname(getSelf().getManagementIp());
        sshShell.setUsername(getSelf().getUsername());
        sshShell.setPassword(getSelf().getPassword());
        sshShell.setPort(getSelf().getPort());
        sshShell.setWithSudo(false);
        SshResult ret = sshShell.runCommand("echo hello", timeout);
        if (ret.isSshFailure() || ret.getReturnCode() != 0) {
            return err(ORG_ZSTACK_KVM_10101, HostErrors.UNABLE_TO_RECONNECT_HOST,
                    "failed to connect host[UUID=%s] with SSH password", self.getUuid());
        }
        return null;
    }

    private ErrorCode connectWithPrivateKey(int timeout) {
        SshShell sshShell = Platform.New(SshShell::new);
        sshShell.setHostname(getSelf().getManagementIp());
        sshShell.setUsername(getSelf().getUsername());
        sshShell.setPrivateKey(asf.getPrivateKey());
        sshShell.setPort(getSelf().getPort());
        sshShell.setWithSudo(false);
        SshResult ret = sshShell.runCommand("echo hello", timeout);
        if (ret.isSshFailure() || ret.getReturnCode() != 0) {
            return err(ORG_ZSTACK_KVM_10102, HostErrors.UNABLE_TO_RECONNECT_HOST,
                    "failed to connect host[UUID=%s] with private key", self.getUuid());
        }
        return null;
    }

    @Override
    protected void checkConnectConditions(ConnectHostInfo info, Completion completion) {
        FlowChain chain = FlowChainBuilder.newSimpleFlowChain();
        chain.setName(String.format("check-connect-conditions-for-kvm-%s", self.getUuid()));
        chain.then(new NoRollbackFlow() {
            String __name__ = "test-if-ssh-port-open";
            @Override
            public boolean skip(Map data) {
                return CoreGlobalProperty.UNIT_TEST_ON;
            }

            @Override
            public void run(FlowTrigger trigger, Map data) {
                long sshTimeout = TimeUnit.SECONDS.toMillis(KVMGlobalConfig.TEST_SSH_PORT_ON_OPEN_TIMEOUT.value(Long.class));
                long timeout = System.currentTimeMillis() + sshTimeout;
                long ctimeout = TimeUnit.SECONDS.toMillis(KVMGlobalConfig.TEST_SSH_PORT_ON_CONNECT_TIMEOUT.value(Integer.class).longValue());

                thdf.submitCancelablePeriodicTask(new CancelablePeriodicTask(trigger) {
                    @Override
                    public boolean run() {
                        if (testPort()) {
                            trigger.next();
                            return true;
                        }

                        return ifTimeout();
                    }

                    private boolean testPort() {
                        if (!NetworkUtils.isRemotePortOpen(getSelf().getManagementIp(), getSelf().getPort(), (int) ctimeout)) {
                            logger.debug(String.format("host[uuid:%s, name:%s, ip:%s]'s ssh port[%s] is not ready yet", getSelf().getUuid(), getSelf().getName(), getSelf().getManagementIp(), getSelf().getPort()));
                            return false;
                        } else {
                            return true;
                        }
                    }

                    private boolean ifTimeout() {
                        if (System.currentTimeMillis() > timeout) {
                            trigger.fail(operr(ORG_ZSTACK_KVM_10099, "the host[%s] ssh port[%s] not open after %s seconds, connect timeout", getSelf().getManagementIp(), getSelf().getPort(), TimeUnit.MILLISECONDS.toSeconds(sshTimeout)));
                            return true;
                        } else {
                            return false;
                        }
                    }

                    @Override
                    public TimeUnit getTimeUnit() {
                        return TimeUnit.SECONDS;
                    }

                    @Override
                    public long getInterval() {
                        return 2;
                    }

                    @Override
                    public String getName() {
                        return "test-ssh-port-open-for-kvm-host";
                    }
                });
            }
        }).then(new NoRollbackFlow() {
            String __name__ = "check-if-host-password-has-been-modified";
            @Override
            public boolean skip(Map data) {
                return CoreGlobalProperty.UNIT_TEST_ON || info.isNewAdded();
            }

            @Override
            public void run(FlowTrigger trigger, Map data) {
                checkHostSshCredentials(trigger);
            }
        }).then(new NoRollbackFlow() {
            String __name__ = "ping-DNS-check-list";
            @Override
            public boolean skip(Map data) {
                if (CoreGlobalProperty.UNIT_TEST_ON) {
                    return true;
                }
                if (!info.isNewAdded()) {
                    return true;
                }
                if (AnsibleGlobalProperty.ZSTACK_REPO.contains("zstack-mn") || AnsibleGlobalProperty.ZSTACK_REPO.equals("false")) {
                    return true;
                }
                return false;
            }

            @Override
            public void run(FlowTrigger trigger, Map data) {
                String checkList;
                if (AnsibleGlobalProperty.ZSTACK_REPO.contains(KVMConstant.ALI_REPO)) {
                    checkList = KVMGlobalConfig.HOST_DNS_CHECK_ALIYUN.value();
                } else if (AnsibleGlobalProperty.ZSTACK_REPO.contains(KVMConstant.NETEASE_REPO)) {
                    checkList = KVMGlobalConfig.HOST_DNS_CHECK_163.value();
                } else {
                    checkList = KVMGlobalConfig.HOST_DNS_CHECK_LIST.value();
                }

                checkList = checkList.replaceAll(",", " ");

                SshShell sshShell = new SshShell();
                sshShell.setHostname(getSelf().getManagementIp());
                sshShell.setUsername(getSelf().getUsername());
                sshShell.setPassword(getSelf().getPassword());
                sshShell.setPort(getSelf().getPort());
                SshResult ret = sshShell.runScriptWithToken("scripts/check-public-dns-name.sh",
                        map(e("dnsCheckList", checkList)));

                if (ret.isSshFailure()) {
                    trigger.fail(operr(ORG_ZSTACK_KVM_10103, "unable to connect to KVM[ip:%s, username:%s, sshPort: %d, ] to do DNS check, please check if username/password is wrong; %s", self.getManagementIp(), getSelf().getUsername(), getSelf().getPort(), ret.getExitErrorMessage()));
                } else if (ret.getReturnCode() != 0) {
                    trigger.fail(operr(ORG_ZSTACK_KVM_10104, "failed to ping all DNS/IP in %s; please check /etc/resolv.conf to make sure your host is able to reach public internet", checkList));
                } else {
                    trigger.next();
                }
            }
        }).then(new NoRollbackFlow() {
            String __name__ = "check-if-host-can-reach-management-node";
            @Override
            public boolean skip(Map data) {
                return CoreGlobalProperty.UNIT_TEST_ON;
            }

            @Override
            public void run(FlowTrigger trigger, Map data) {
                ErrorableValue<List<ManagedComponentEndpoint>> endpoints =
                        Platform.resolveManagedComponentEndpointCandidates(getSelf().getManagementIp());
                if (!endpoints.isSuccess()) {
                    throw new OperationFailureException(endpoints.error);
                }
                ManagedComponentEndpoint endpoint = endpoints.result.get(0);
                ShellUtils.run(String.format("arp -d %s || true", endpoint.getRemoteAddress()));
                SshShell sshShell = new SshShell();
                sshShell.setHostname(endpoint.getRemoteAddress());
                sshShell.setUsername(getSelf().getUsername());
                sshShell.setPassword(getSelf().getPassword());
                sshShell.setPort(getSelf().getPort());
                sshShell.setWithSudo(false);
                final String cmd = buildManagementNodeCallbackCheckCommand(
                        restf.buildCallbackUrl(endpoint.getCurrentManagementNodeAddress()));
                SshResult ret = sshShell.runCommand(cmd);
                if (ret.getStderr() != null && ret.getStderr().contains("No route to host")) {
                    // c.f. https://access.redhat.com/solutions/1120533
                    try {
                        TimeUnit.SECONDS.sleep(3);
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                        throw new RuntimeException(e.getMessage());
                    }
                    ret = sshShell.runCommand(cmd);
                }

                if (ret.isSshFailure()) {
                    throw new OperationFailureException(operr(ORG_ZSTACK_KVM_10105, "unable to connect to KVM[ip:%s, username:%s, sshPort:%d] to check the management node connectivity," +
                                    "please check if username/password is wrong; %s", self.getManagementIp(), getSelf().getUsername(), getSelf().getPort(), ret.getExitErrorMessage()));
                } else if (ret.getReturnCode() != 0) {
                    throw new OperationFailureException(operr(ORG_ZSTACK_KVM_10106, "the KVM host[ip:%s] cannot access the management node's callback url. It seems" +
                                    " that the KVM host cannot reach the management IP[%s]. %s %s", self.getManagementIp(), endpoint.getCurrentManagementNodeAddress(),
                            ret.getStderr(), ret.getExitErrorMessage()));
                }

                trigger.next();
            }
        }).error(new FlowErrorHandler(completion) {
            @Override
            public void handle(ErrorCode errCode, Map data) {
                completion.fail(errCode);
            }
        }).done(new FlowDoneHandler(completion) {
            @Override
            public void handle(Map data) {
                completion.success();
            }
        }).start();
    }

    @Override
    public void connectHook(final ConnectHostInfo info, final Completion complete) {
        if (!info.isNewAdded()) {
            String skipPackages = KVMGlobalProperty.SKIP_PACKAGES + " " + StringUtils.trimToEmpty(info.getSkipPackages());
            logger.info("connecting to KVM host and skipping these packages: " + skipPackages);
            info.setSkipPackages(skipPackages);
        }

        FlowChain chain = FlowChainBuilder.newShareFlowChain();
        chain.setName(String.format("run-ansible-for-kvm-%s", self.getUuid()));
        chain.allowWatch();
        chain.then(new ShareFlow() {
            boolean deployed = false;
            boolean libvirtRestarted = false;
            @Override
            public void setup() {
                flow(new NoRollbackFlow() {
                    String __name__ = "check-host-is-taken-over";

                    @Override
                    public boolean skip(Map data) {
                        return CoreGlobalProperty.UNIT_TEST_ON || !info.isNewAdded();
                    }

                    @Override
                    public void run(FlowTrigger trigger, Map data) {
                        Ssh ssh = new Ssh().setUsername(getSelf().getUsername())
                                .setPassword(getSelf().getPassword()).setPort(getSelf().getPort())
                                .setHostname(getSelf().getManagementIp());
                        try {
                            ssh.command(String.format("grep -i ^uuid %s | sed 's/uuid://g'", hostTakeOverFlagPath));
                            SshResult hostRet = ssh.run();
                            if (hostRet.isSshFailure() || hostRet.getReturnCode() != 0) {
                                trigger.fail(operr(ORG_ZSTACK_KVM_10107, "unable to Check whether the host is taken over,  because %s", hostRet.getExitErrorMessage()));
                                return;
                            }
                            String hostOutput = hostRet.getStdout().replaceAll("\r|\n","");
                            logger.debug(String.format("Uuid in the host take over flag file is %s ", hostOutput));
                            if (hostOutput.contains("No such file or directory")) {
                                trigger.next();
                                return;
                            }

                            ssh.command(String.format("date +%%s -r %s", hostTakeOverFlagPath));
                            SshResult timeRet = ssh.run();
                            logger.debug(String.format("Timestamp of the flag is %s ", timeRet.getStdout()));
                            if (timeRet.isSshFailure() || timeRet.getReturnCode() != 0) {
                                trigger.fail(operr(ORG_ZSTACK_KVM_10108, "Unable to get the timestamp of the flag,  because %s", timeRet.getExitErrorMessage()));
                                return;
                            }
                            String timestampOutput = timeRet.getStdout().replaceAll("\r|\n","");
                            long currentTimeSeconds = new Date().getTime() / 1000;
                            long timestampSeconds = Long.parseLong(timestampOutput);

                            if (currentTimeSeconds < timestampSeconds) {
                                logger.warn(String.format("Current time is earlier than the timestamp. Possible clock synchronization issue. Current: %d, Timestamp: %d", currentTimeSeconds, timestampSeconds));
                            }

                            long diff = Math.abs(currentTimeSeconds - timestampSeconds);
                            logger.debug(String.format("hostOutput is %s ,The time difference is %d(s) ", hostOutput, diff));

                            if (diff < HostGlobalConfig.PING_HOST_INTERVAL.value(int.class)) {
                                trigger.fail(operr(ORG_ZSTACK_KVM_10109, "the host[ip:%s] has been taken over, because the takeover flag[HostUuid:%s] already exists and utime[%d] has not exceeded host ping interval[%d]",
                                        self.getManagementIp(), hostOutput, diff, HostGlobalConfig.PING_HOST_INTERVAL.value(int.class)));
                                return;
                            }

                            HostVO lastHostInv = Q.New(HostVO.class).eq(HostVO_.uuid, hostOutput).find();
                            if (lastHostInv == null) {
                                trigger.next();
                            } else {
                                trigger.fail(operr(ORG_ZSTACK_KVM_10110, "the host[ip:%s] has been taken over, because flag[HostUuid:%s] exists in the database",
                                        self.getManagementIp(), lastHostInv.getUuid()));
                            }
                        } catch (Exception e) {
                            logger.warn(e.getMessage(), e);
                            trigger.next();
                            return;
                        } finally {
                            ssh.close();
                        }
                    }
                });

                flow(new NoRollbackFlow() {
                    String __name__ = "check-host-cpu-arch";

                    private Object getHostCpuArchitectureBySsh() {
                        SshShell sshShell = new SshShell();
                        sshShell.setHostname(getSelf().getManagementIp());
                        sshShell.setUsername(getSelf().getUsername());
                        sshShell.setPassword(getSelf().getPassword());
                        sshShell.setPort(getSelf().getPort());
                        SshResult ret = sshShell.runCommand("uname -m");

                        if (ret.isSshFailure() || ret.getReturnCode() != 0) {
                            return operr(ORG_ZSTACK_KVM_10111, "unable to get host cpu architecture, please check if username/password is wrong; %s", ret.getExitErrorMessage());
                        }
                        return ret.getStdout().trim();
                    }

                    @Override
                    public void run(FlowTrigger trigger, Map data) {
                        ClusterVO cluster = dbf.findByUuid(self.getClusterUuid(), ClusterVO.class);
                        String hostArchitecture;

                        if (CoreGlobalProperty.UNIT_TEST_ON) {
                            hostArchitecture = cluster.getArchitecture() == null ?
                                    CpuArchitecture.x86_64.name() : cluster.getArchitecture();
                        } else {
                            final Object ret = getHostCpuArchitectureBySsh();
                            if (ret instanceof ErrorCode) {
                                trigger.fail((ErrorCode) ret);
                                return;
                            }
                            hostArchitecture = ret.toString();
                        }

                        HostVO host = dbf.findByUuid(getSelf().getUuid(), HostVO.class);
                        host.setArchitecture(hostArchitecture);
                        dbf.update(host);
                        self.setArchitecture(hostArchitecture);
                        if (cluster.getArchitecture() != null && !hostArchitecture.equals(cluster.getArchitecture()) && !cluster.getHypervisorType().equals("baremetal2")) {
                            trigger.fail(operr(ORG_ZSTACK_KVM_10112, "host cpu architecture[%s] is not matched the cluster[%s]", hostArchitecture, cluster.getArchitecture()));
                            return;
                        }

                        // for upgrade case, prevent from add host failure.
                        if (cluster.getArchitecture() == null && !info.isNewAdded()) {
                            cluster.setArchitecture(hostArchitecture);
                            dbf.update(cluster);
                            ClusterInventory clusterInventory = ClusterInventory.valueOf(cluster);
                            crci.initClusterResourceConfigValue(clusterInventory);
                        }

                        trigger.next();
                    }
                });

                flow(new NoRollbackFlow() {
                    String __name__ = "check-tls-certs-if-needed";

                    @Override
                    public boolean skip(Map data) {
                        // ZSTAC-84446: run detection whenever TLS is enabled so check
                        // and first-deploy share the same IP source.
                        return CoreGlobalProperty.UNIT_TEST_ON
                                || !KVMGlobalConfig.LIBVIRT_TLS_ENABLED.value(Boolean.class);
                    }

                    @Override
                    public void run(FlowTrigger trigger, Map data) {
                        // ZSTAC-84446: detection is best-effort. SSH failures must NOT
                        // break reconnect; on error we skip and let the deploy step
                        // fall back to mgmtIp + EXTRA_IPS.
                        try {
                            String managementIp = getSelf().getManagementIp();

                            SshShell sshShell = new SshShell();
                            sshShell.setHostname(managementIp);
                            sshShell.setUsername(getSelf().getUsername());
                            sshShell.setPassword(getSelf().getPassword());
                            sshShell.setPort(getSelf().getPort());

                            // Same logic as zstack-utility host_plugin.fact() so MN's
                            // expectation matches what the host itself reports.
                            String certIpList = KVMHostUtils.collectHostIps(
                                    sshShell, self.getUuid(), managementIp);
                            String expectedCertIpList = KVMHostUtils.unionTlsCertIps(
                                    self.getUuid(), managementIp, certIpList);
                            List<String> allIps = new ArrayList<>(Arrays.asList(expectedCertIpList.split(",")));
                            // Save detected IPs so apply-ansible-playbook can union with
                            // EXTRA_IPS without running a second SSH.
                            data.put("TLS_DETECTED_IPS", certIpList);

                            SshResult sanResult = sshShell.runCommand(
                                    "openssl x509 -in /etc/pki/libvirt/servercert.pem -noout -ext subjectAltName 2>/dev/null");

                            boolean needDeploy = false;
                            if (sanResult.isSshFailure() || sanResult.getReturnCode() != 0
                                    || sanResult.getStdout() == null || sanResult.getStdout().trim().isEmpty()) {
                                logger.info(String.format("TLS cert not found or unreadable on host[uuid:%s], need deploy", self.getUuid()));
                                needDeploy = true;
                            } else {
                                Set<String> sanIps = parseSanIps(sanResult.getStdout());
                                for (String ip : allIps) {
                                    if (!sanIps.contains(ip)) {
                                        logger.info(String.format("TLS cert SAN missing IP %s on host[uuid:%s], need deploy", ip, self.getUuid()));
                                        needDeploy = true;
                                        break;
                                    }
                                }
                            }

                            if (needDeploy) {
                                data.put("NEED_DEPLOY_TLS_CERT", true);
                            }
                        } catch (Exception e) {
                            logger.warn(String.format(
                                    "TLS cert detection failed on host[uuid:%s], continue connect flow: %s",
                                    self.getUuid(), e.getMessage()), e);
                        }

                        trigger.next();
                    }
                });

                flow(new NoRollbackFlow() {
                    String __name__ = "apply-ansible-playbook";

                    @Override
                    public boolean skip(Map data) {
                        return CoreGlobalProperty.UNIT_TEST_ON;
                    }

                    @Override
                    public void run(final FlowTrigger trigger, Map data) {
                        ErrorableValue<List<ManagedComponentEndpoint>> endpoints =
                                Platform.resolveManagedComponentEndpointCandidates(getSelf().getManagementIp());
                        if (!endpoints.isSuccess()) {
                            trigger.fail(endpoints.error);
                            return;
                        }
                        ManagedComponentEndpoint endpoint = endpoints.result.get(0);
                        String hostManagementIp = endpoint.getRemoteAddress();
                        String callbackIp = endpoint.getCurrentManagementNodeAddress();

                        String srcPath = PathUtil.findFileOnClassPath(String.format("ansible/kvm/%s", agentPackageName), true).getAbsolutePath();
                        String destPath = String.format("/var/lib/zstack/kvm/package/%s", agentPackageName);
                        SshFileMd5Checker checker = new SshFileMd5Checker();
                        checker.setUsername(getSelf().getUsername());
                        checker.setPassword(getSelf().getPassword());
                        checker.setSshPort(getSelf().getPort());
                        checker.setTargetIp(hostManagementIp);
                        checker.addSrcDestPair(SshFileMd5Checker.ZSTACKLIB_SRC_PATH, String.format("/var/lib/zstack/kvm/package/%s", AnsibleGlobalProperty.ZSTACKLIB_PACKAGE_NAME));
                        checker.addSrcDestPair(srcPath, destPath);

                        SshFileExistChecker dhcpChecker = new SshFileExistChecker();
                        dhcpChecker.setUsername(getSelf().getUsername());
                        dhcpChecker.setPassword(getSelf().getPassword());
                        dhcpChecker.setSshPort(getSelf().getPort());
                        dhcpChecker.setTargetIp(hostManagementIp);
                        dhcpChecker.setFilePath(KVMConstant.DHCP_BIN_FILE_PATH);

                        SshChronyConfigChecker chronyChecker = new SshChronyConfigChecker();
                        chronyChecker.setTargetIp(hostManagementIp);
                        chronyChecker.setUsername(getSelf().getUsername());
                        chronyChecker.setPassword(getSelf().getPassword());
                        chronyChecker.setSshPort(getSelf().getPort());

                        SshYumRepoChecker repoChecker = new SshYumRepoChecker();
                        repoChecker.setTargetIp(hostManagementIp);
                        repoChecker.setUsername(getSelf().getUsername());
                        repoChecker.setPassword(getSelf().getPassword());
                        repoChecker.setSshPort(getSelf().getPort());

                        CallBackNetworkChecker callbackChecker = new CallBackNetworkChecker();
                        callbackChecker.setTargetIp(hostManagementIp);
                        callbackChecker.setUsername(getSelf().getUsername());
                        callbackChecker.setPassword(getSelf().getPassword());
                        callbackChecker.setPort(getSelf().getPort());
                        callbackChecker.setCallbackIp(callbackIp);
                        callbackChecker.setCallBackPort(CloudBusGlobalProperty.HTTP_PORT);

                        KvmHostConfigChecker kvmHostConfigChecker = new KvmHostConfigChecker();
                        kvmHostConfigChecker.setTargetIp(hostManagementIp);
                        kvmHostConfigChecker.setUsername(getSelf().getUsername());
                        kvmHostConfigChecker.setPassword(getSelf().getPassword());
                        kvmHostConfigChecker.setSshPort(getSelf().getPort());
                        kvmHostConfigChecker.setPrivateKey(asf.getPrivateKey());

                        AnsibleRunner runner = new AnsibleRunner();
                        runner.installChecker(checker);
                        runner.installChecker(dhcpChecker);
                        runner.installChecker(chronyChecker);
                        runner.installChecker(repoChecker);
                        runner.installChecker(callbackChecker);
                        runner.installChecker(kvmHostConfigChecker);

                        if (KVMGlobalConfig.ENABLE_HOST_TCP_CONNECTION_CHECK.value(Boolean.class)) {
                            CallBackNetworkChecker hostTcpConnectionCallbackChecker = new CallBackNetworkChecker();
                            hostTcpConnectionCallbackChecker.setTargetIp(hostManagementIp);
                            hostTcpConnectionCallbackChecker.setUsername(getSelf().getUsername());
                            hostTcpConnectionCallbackChecker.setPassword(getSelf().getPassword());
                            hostTcpConnectionCallbackChecker.setPort(getSelf().getPort());
                            hostTcpConnectionCallbackChecker.setCallbackIp(callbackIp);
                            hostTcpConnectionCallbackChecker.setCallBackPort(KVMGlobalProperty.TCP_SERVER_PORT);
                            runner.installChecker(hostTcpConnectionCallbackChecker);
                        }

                        for (KVMHostAddSshFileMd5CheckerExtensionPoint exp : pluginRgty.getExtensionList(KVMHostAddSshFileMd5CheckerExtensionPoint.class)) {
                            SshFileMd5Checker sshFileMd5Checker = exp.getSshFileMd5Checker(getSelf());
                            if (sshFileMd5Checker != null) {
                                runner.installChecker(sshFileMd5Checker);
                            }
                        }
                        runner.setAgentPort(KVMGlobalProperty.AGENT_PORT);
                        runner.setTargetIp(hostManagementIp);
                        runner.setManagementNodeIp(callbackIp);
                        runner.setTargetUuid(getSelf().getUuid());
                        runner.setPlayBookName(KVMConstant.ANSIBLE_PLAYBOOK_NAME);
                        runner.setUsername(getSelf().getUsername());
                        runner.setPassword(getSelf().getPassword());
                        runner.setSshPort(getSelf().getPort());

                        KVMHostDeployArguments deployArguments = new KVMHostDeployArguments();
                        if (info.isNewAdded()) {
                            deployArguments.setInit("true");
                            runner.setFullDeploy(true);
                        }
                        if (NetworkGlobalProperty.SKIP_IPV6 || NetworkGlobalProperty.BRIDGE_DISABLE_IP6TABLES) {
                            deployArguments.setDisableIp6Tables("true");
                        }
                        deployArguments.setEnableIpv6(rcf.getResourceConfigValue(KVMGlobalConfig.HOST_IPV6, self.getUuid(), String.class));

                        for (KvmHostAgentDeploymentExtensionPoint ext : pluginRegistry.getExtensionList(KvmHostAgentDeploymentExtensionPoint.class)) {
                            if (logger.isTraceEnabled()) {
                                logger.trace(String.format("Arguments before KvmHostAgentDeploymentExtensionPoint: %s", JSONObjectUtil.toJsonString(deployArguments)));
                            }

                            List<String> extraPackagesFromExt = ext.appendExtraPackages(getSelfInventory());
                            if (extraPackagesFromExt != null && !extraPackagesFromExt.isEmpty()) {
                                if (deployArguments.getExtraPackages() != null)
                                    deployArguments.setExtraPackages(deployArguments.getExtraPackages() + " " + String.join(" ", extraPackagesFromExt));
                                else
                                    deployArguments.setExtraPackages(String.join(" ", extraPackagesFromExt));
                            }

                            ext.modifyDeploymentArguments(getSelfInventory(), deployArguments);

                            if (logger.isTraceEnabled()) {
                                logger.trace(String.format("Arguments after KvmHostAgentDeploymentExtensionPoint: %s", JSONObjectUtil.toJsonString(deployArguments)));
                            }
                        }

                        if ("baremetal2".equals(self.getHypervisorType())) {
                            deployArguments.setIsBareMetal2Gateway("true");
                        }

                        String enableKsm = rcf.getResourceConfigValue(KVMGlobalConfig.HOST_KSM, self.getUuid(), String.class);
                        if (memoryLifecycleHooks.ksmHeldStopped(self.getUuid())) {
                            // memory optimization stopped the KSM of this paused or drained host and starts it on resume
                            enableKsm = "none";
                        }
                        kvmHostConfigChecker.setRequireKsmCheck(enableKsm);
                        kvmHostConfigChecker.setRequireReservePorts("49152-49215");
                        deployArguments.setIsEnableKsm(enableKsm);

                        boolean resourceAssignmentEnabled = gcf.getConfigValue(
                                PhysicalServerResourceAssignmentConfig.CATEGORY,
                                PhysicalServerResourceAssignmentConfig.ENABLED,
                                Boolean.class);
                        kvmHostConfigChecker.setRequireResourceAssignment(resourceAssignmentEnabled);
                        deployArguments.setResourceAssignmentEnabled(Boolean.toString(resourceAssignmentEnabled));
                        if (resourceAssignmentEnabled) {
                            RoleServiceManifest computeServices = RoleServiceManifest.load(
                                    KvmResourceAssignmentFactory.ROLE_SERVICE_MANIFEST_PATH,
                                    KvmResourceAssignmentFactory.type.toString());
                            kvmHostConfigChecker.setResourceAssignmentSliceName(computeServices.getSliceName());
                            deployArguments.setResourceAssignmentSliceName(computeServices.getSliceName());
                            deployArguments.setResourceAssignmentSystemdUnits(computeServices.handles().stream()
                                    .filter(handle -> ResourceConsumerHandle.SYSTEMD_UNIT.equals(
                                            handle.getHandleType()))
                                    .map(ResourceConsumerHandle::getValue).collect(Collectors.toList()));
                        }

                        if (NetworkGlobalProperty.BRIDGE_DISABLE_IPTABLES) {
                            deployArguments.setBridgeDisableIptables("true");
                        }

                        deployArguments.setRestartLibvirtd(rcf.getResourceConfigValue(KVMGlobalConfig.RECONNECT_HOST_RESTART_LIBVIRTD_SERVICE, self.getUuid(), String.class));
                        deployArguments.setHostname(String.format("%s.zstack.org", self.getManagementIp().replaceAll("\\.", "-")));
                        deployArguments.setSkipPackages(info.getSkipPackages());
                        deployArguments.setUpdatePackages(String.valueOf(CoreGlobalProperty.UPDATE_PKG_WHEN_CONNECT));

                        String managementIp = getSelf().getManagementIp();
                        String detectedIps = (String) data.get("TLS_DETECTED_IPS");
                        String tlsCertIps = KVMHostUtils.unionTlsCertIps(
                                self.getUuid(), managementIp, detectedIps);
                        deployArguments.setTlsCertIps(tlsCertIps);

                        // ZSTAC-84446: force ansible re-run only when policy allows;
                        // see KVMHostUtils#shouldForceTlsRedeploy.
                        Boolean needDeployTlsCert = (Boolean) data.get("NEED_DEPLOY_TLS_CERT");
                        boolean allowRestart = rcf.getResourceConfigValue(
                                KVMGlobalConfig.RECONNECT_HOST_RESTART_LIBVIRTD_SERVICE,
                                self.getUuid(), Boolean.class);
                        if (KVMHostUtils.shouldForceTlsRedeploy(
                                Boolean.TRUE.equals(needDeployTlsCert), allowRestart, info.isNewAdded())) {
                            runner.setForceRun(true);
                            deployArguments.setRestartLibvirtd("true");
                        } else if (Boolean.TRUE.equals(needDeployTlsCert)) {
                            logger.info(String.format("TLS cert needs deploy on host[uuid:%s], skip " +
                                    "force-run to keep kvmagent PID stable", self.getUuid()));
                        }

                        if (deployArguments.isForceRun()) {
                            runner.setForceRun(true);
                        }

                        deployArguments.setPostUrl(buildAnsibleLogCallbackUrl(self.getUuid(), callbackIp, restf));
                        runner.setDeployArguments(deployArguments);
                        runner.run(new ReturnValueCompletion<Boolean>(trigger) {
                            @Override
                            public void success(Boolean run) {
                                if (run != null) {
                                    deployed = run;
                                }
                                if (deployed) {
                                    libvirtRestarted = KVMHostUtils.shouldRestartLibvirtdDuringDeploy(
                                            deployArguments.getInit(), deployArguments.getRestartLibvirtd());
                                    // update host agent version when open grayScaleUpgrade
                                    upgradeChecker.updateAgentVersion(self.getUuid(), AnsibleConstant.KVM_AGENT_NAME, dbf.getDbVersion(), dbf.getDbVersion());
                                }
                                trigger.next();
                            }

                            @Override
                            public void fail(ErrorCode errorCode) {
                                if (KVMHostUtils.shouldContinueReconnectOnAnsibleFailure(info.isNewAdded(), errorCode)) {
                                    logger.warn(String.format(
                                            "kvm ansible failed to mask libvirt sockets because systemd dbus timed out on existing host[uuid:%s, ip:%s], continue reconnect and verify kvmagent, error: %s",
                                            self.getUuid(), self.getManagementIp(), errorCode));
                                    trigger.next();
                                    return;
                                }
                                trigger.fail(errorCode);
                            }
                        });
                    }
                });

                flow(new NoRollbackFlow() {
                    String __name__ = "configure-iptables";

                    @Override
                    public boolean skip(Map data) {
                        return CoreGlobalProperty.UNIT_TEST_ON;
                    }

                    @Override
                    public void run(FlowTrigger trigger, Map data) {
                        String allowPorts = KVMGlobalConfig.KVMAGENT_ALLOW_PORTS_LIST.value(String.class) + ',' + HostGlobalConfig.NBD_PORT_RANGE.value(String.class);
                        StringBuilder builder = new StringBuilder();
                        if (!KVMGlobalProperty.MN_NETWORKS.isEmpty()) {
                            builder.append(String.format("bash %s -m %s -p %s -s %s -c %s",
                                    "/var/lib/zstack/kvm/kvmagent-iptables",
                                    KVMConstant.IPTABLES_COMMENTS,
                                    allowPorts,
                                    KVMGlobalProperty.AGENT_PORT,
                                    String.join(",", KVMGlobalProperty.MN_NETWORKS)));
                        } else {
                            builder.append(String.format("bash %s -m %s -p %s -s %s",
                                    "/var/lib/zstack/kvm/kvmagent-iptables",
                                    KVMConstant.IPTABLES_COMMENTS,
                                    allowPorts,
                                    KVMGlobalProperty.AGENT_PORT));
                        }

                        try {
                            new Ssh()
                                    .setUsername(getSelf().getUsername())
                                    .setPassword(getSelf().getPassword())
                                    .setHostname(getSelf().getManagementIp())
                                    .setPort(getSelf().getPort())
                                    .sudoCommand(builder.toString())
                                    .runErrorByExceptionAndClose();
                        } catch (SshException ex) {
                            throw new OperationFailureException(operr(ORG_ZSTACK_KVM_10113, ex.toString()));
                        }

                        trigger.next();
                    }
                });

                flow(Platform.New(() -> new NoRollbackFlow() {
                    String __name__ = "echo-host";

                    @Override
                    public boolean skip(Map data) {
                        return CoreGlobalProperty.UNIT_TEST_ON;
                    }

                    @Override
                    public void run(final FlowTrigger trigger, Map data) {
                        final long echoTimeout = libvirtRestarted
                                ? getLibvirtRestartedEchoTimeout()
                                : TimeUnit.SECONDS.toMillis(CoreGlobalProperty.REST_FACADE_ECHO_TIMEOUT);
                        restf.echo(echoPath, new Completion(trigger) {
                            @Override
                            public void success() {
                                trigger.next();
                            }

                            @Override
                            public void fail(ErrorCode errorCode) {
                                boolean needRestart = KVMGlobalConfig.RESTART_AGENT_IF_FAKE_DEAD.value(Boolean.class);
                                if (!deployed && needRestart) {
                                    // if not deployed and echo failed, we thought it is fake dead, see: ZSTACK-18628
                                    AnsibleRunner runner = Platform.New(AnsibleRunner::new);
                                    runner.setAgentPort(KVMGlobalProperty.AGENT_PORT);
                                    runner.setTargetIp(getSelf().getManagementIp());
                                    runner.setTargetUuid(getSelf().getUuid());
                                    runner.setUsername(getSelf().getUsername());
                                    runner.setPassword(getSelf().getPassword());
                                    runner.setSshPort(getSelf().getPort());
                                    runner.restartAgent(AnsibleConstant.KVM_AGENT_NAME,
                                            KVMGlobalConfig.AGENT_RESTART_TIMEOUT.value(Integer.class), new Completion(trigger) {
                                        @Override
                                        public void success() {
                                            restf.echo(echoPath, new Completion(trigger) {
                                                @Override
                                                public void success() {
                                                    trigger.next();
                                                }

                                                @Override
                                                public void fail(ErrorCode errorCode) {
                                                    trigger.fail(errorCode);
                                                }
                                            }, TimeUnit.SECONDS.toMillis(1), echoTimeout);
                                        }

                                        @Override
                                        public void fail(ErrorCode errorCode) {
                                            trigger.fail(errorCode);
                                        }
                                    });
                                } else {
                                    trigger.fail(errorCode);
                                }
                            }
                        }, TimeUnit.SECONDS.toMillis(1), echoTimeout);
                    }
                }));

                // Existing hosts recover HA in the pre-connect stage before updating packages.
                if (info.isNewAdded()) {
                    flow(createUpdateKvmAgentDependenciesFlow(info));
                }

                flow(createCollectHostFactsFlow(info, false));


                if (info.isNewAdded()) {
                    flow(new NoRollbackFlow() {
                        String __name__ = "check-qemu-libvirt-version";

                        @Override
                        public void run(FlowTrigger trigger, Map data) {
                            if (!checkQemuLibvirtVersionOfHost()) {
                                trigger.fail(operr(ORG_ZSTACK_KVM_10115, "host [uuid:%s] cannot be added to cluster [uuid:%s] because qemu/libvirt version does not match",
                                        self.getUuid(), self.getClusterUuid()));
                                return;
                            }

                            if (KVMSystemTags.CHECK_CLUSTER_CPU_MODEL.hasTag(self.getClusterUuid())) {
                                if (KVMSystemTags.CHECK_CLUSTER_CPU_MODEL
                                        .getTokenByResourceUuid(self.getClusterUuid(), KVMSystemTags.CHECK_CLUSTER_CPU_MODEL_TOKEN)
                                        .equals("true")
                                        && !checkCpuModelOfHost()) {
                                    trigger.fail(operr(ORG_ZSTACK_KVM_10116, "host [uuid:%s] cannot be added to cluster [uuid:%s] because cpu model name does not match",
                                            self.getUuid(), self.getClusterUuid()));
                                    return;
                                }

                                trigger.next();
                                return;
                            }

                            if (KVMGlobalConfig.CHECK_HOST_CPU_MODEL_NAME.value(Boolean.class) && !checkCpuModelOfHost()) {
                                trigger.fail(operr(ORG_ZSTACK_KVM_10117, "host [uuid:%s] cannot be added to cluster [uuid:%s] because cpu model name does not match",
                                        self.getUuid(), self.getClusterUuid()));
                                return;
                            }

                            trigger.next();
                        }
                    });
                }

                flow(new NoRollbackFlow() {
                    String __name__ = "prepare-host-env";

                    @Override
                    public boolean skip(Map data) {
                        return CoreGlobalProperty.UNIT_TEST_ON;
                    }

                    @Override
                    public void run(FlowTrigger trigger, Map data) {
                        String script = "which iptables > /dev/null && iptables -C FORWARD -j REJECT --reject-with icmp-host-prohibited > /dev/null 2>&1 && iptables -D FORWARD -j REJECT --reject-with icmp-host-prohibited > /dev/null 2>&1 || true";
                        runShell(script);
                        trigger.next();
                    }
                });

                error(new FlowErrorHandler(complete) {
                    @Override
                    public void handle(ErrorCode errCode, Map data) {
                        complete.fail(errCode);
                    }
                });

                done(new FlowDoneHandler(complete) {
                    @Override
                    public void handle(Map data) {
                        continueConnect(info, complete);
                    }
                });
            }
        }).start();
    }

    private Flow createUpdateKvmAgentDependenciesFlow(final ConnectHostInfo info) {
        return new NoRollbackFlow() {
            String __name__ = "update-kvmagent-dependencies";

            @Override
            public void run(FlowTrigger trigger, Map data) {
                if (!CoreGlobalProperty.UPDATE_PKG_WHEN_CONNECT) {
                    trigger.next();
                    return;
                }

                // new added need to update dependency if experimental repo enabled
                if (info.isNewAdded() && !rcf.getResourceConfigValue(
                        ClusterGlobalConfig.ZSTACK_EXPERIMENTAL_REPO, self.getClusterUuid(), Boolean.class)) {
                    trigger.next();
                    return;
                }

                UpdateDependencyCmd cmd = new UpdateDependencyCmd();
                cmd.hostUuid = self.getUuid();
                cmd.zstackRepo = AnsibleGlobalProperty.ZSTACK_REPO;

                if (info.isNewAdded()) {
                    cmd.enableExpRepo = true;
                    cmd.updatePackages = rcf.getResourceConfigValue(
                            ClusterGlobalConfig.ZSTACK_EXPERIMENTAL_UPDATE_DEPENDENCY, self.getClusterUuid(), String.class);
                    cmd.excludePackages = rcf.getResourceConfigValue(
                            ClusterGlobalConfig.ZSTACK_EXPERIMENTAL_EXCLUDE_DEPENDENCY, self.getClusterUuid(), String.class);
                }
                new Http<>(updateDependencyPath, cmd, UpdateDependencyRsp.class)
                        .call(new ReturnValueCompletion<UpdateDependencyRsp>(trigger) {
                            @Override
                            public void success(UpdateDependencyRsp ret) {
                                if (ret.isSuccess()) {
                                    trigger.next();
                                } else {
                                    trigger.fail(Platform.operr(ORG_ZSTACK_KVM_10114, "%s", ret.getError()));
                                }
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
    protected Flow createPostConnectFlow(final ConnectHostInfo info) {
        if (info.isNewAdded() || !CoreGlobalProperty.UPDATE_PKG_WHEN_CONNECT) {
            // /host/connect can reload kvm_intel after the initial host facts were collected.
            return createCollectHostFactsFlow(info, true);
        }

        return new NoRollbackFlow() {
            String __name__ = "update-kvmagent-dependencies-after-ha-setup";

            @Override
            public void run(FlowTrigger trigger, Map data) {
                FlowChainBuilder.newSimpleFlowChain()
                        .setName(String.format("update-dependencies-after-connect-%s", self.getUuid()))
                        .then(createUpdateKvmAgentDependenciesFlow(info))
                        .then(createCollectHostFactsFlow(info, true))
                        .done(new FlowDoneHandler(trigger) {
                            @Override
                            public void handle(Map data) {
                                trigger.next();
                            }
                        }).error(new FlowErrorHandler(trigger) {
                            @Override
                            public void handle(ErrorCode errCode, Map data) {
                                trigger.fail(errCode);
                            }
                        }).start();
            }
        };
    }

    private NoRollbackFlow createCollectHostFactsFlow(final ConnectHostInfo info, boolean afterConnect) {
        return new NoRollbackFlow() {
            String __name__ = "collect-kvm-host-facts";

            @Override
            public void run(final FlowTrigger trigger, Map data) {
                HostFactCmd cmd = new HostFactCmd();
                new Http<>(hostFactPath, cmd, HostFactResponse.class)
                        .call(new ReturnValueCompletion<HostFactResponse>(trigger) {
                            @Override
                            public void success(HostFactResponse ret) {
                                if (!ret.isSuccess()) {
                                    trigger.fail(operr(ORG_ZSTACK_KVM_10118, "operation error, because:%s", ret.getError()));
                                    return;
                                }

                                if (!checkVirtualizationEnabled(ret)) {
                                    trigger.fail(operr(ORG_ZSTACK_KVM_10119, "cannot find either 'vmx' or 'svm' in /proc/cpuinfo, please make sure you have enabled virtualization in your BIOS setting"));
                                    return;
                                }

                                if (afterConnect) {
                                    saveKvmModuleParameters(ret.getKvmModuleParameters());
                                }
                                saveKvmHostRelatedFacts(ret);
                                saveGeneralHostHardwareFacts(ret);

                                ret.getVirtualizerInfo().setUuid(self.getUuid());
                                hypervisorManager.saveHostInfo(ret.getVirtualizerInfo());

                                trigger.next();
                            }

                            @Override
                            public void fail(ErrorCode errorCode) {
                                trigger.fail(errorCode);
                            }
                        });
            }

            private void recordHardwareChangesAndCreateTag(PatternedSystemTag systemTag, String token, String newValue, ErrorCodeList errorCodeList) {
                if (StringUtils.isEmpty(newValue)) {
                    return;
                }

                String oldValue = systemTag.getTokenByResourceUuid(self.getUuid(), token);
                if (StringUtils.isEmpty(oldValue) || newValue.equals(oldValue)) {
                    logger.trace(String.format("host[uuid:%s]'s %s not changed or not recorded, old:%s, new:%s",
                            self.getUuid(),
                            systemTag.getTagFormat(),
                            oldValue, newValue));
                    createTagWithoutNonValue(systemTag, token, newValue, true);
                    return;
                }

                if (!HostSystemTags.CPU_GHZ.getTagFormat().equals(systemTag.getTagFormat())) {
                    errorCodeList.getCauses().add(operr(ORG_ZSTACK_KVM_10120, "host[uuid:%s]'s %s changed, old:%s, new:%s",
                            self.getUuid(),
                            systemTag.getTagFormat(),
                            oldValue, newValue));
                }

                createTagWithoutNonValue(systemTag, token, newValue, true);
            }

            private void saveGeneralHostHardwareFacts(HostFactResponse ret) {
                ErrorCodeList errorCodeList = new ErrorCodeList();

                recordHardwareChangesAndCreateTag(HostSystemTags.HOST_CPU_MODEL_NAME, HostSystemTags.HOST_CPU_MODEL_NAME_TOKEN, ret.getHostCpuModelName(), errorCodeList);
                recordHardwareChangesAndCreateTag(HostSystemTags.CPU_GHZ, HostSystemTags.CPU_GHZ_TOKEN, ret.getCpuGHz(), errorCodeList);
                recordHardwareChangesAndCreateTag(HostSystemTags.CPU_PROCESSOR_NUM, HostSystemTags.CPU_PROCESSOR_NUM_TOKEN, ret.getCpuProcessorNum(), errorCodeList);
                recordHardwareChangesAndCreateTag(HostSystemTags.CPU_CACHE, HostSystemTags.CPU_CACHE_TOKEN, ret.getCpuCache(), errorCodeList);
                recordHardwareChangesAndCreateTag(HostSystemTags.SYSTEM_PRODUCT_NAME, HostSystemTags.SYSTEM_PRODUCT_NAME_TOKEN, ret.getSystemProductName(), errorCodeList);
                recordHardwareChangesAndCreateTag(HostSystemTags.SYSTEM_SERIAL_NUMBER, HostSystemTags.SYSTEM_SERIAL_NUMBER_TOKEN, ret.getSystemSerialNumber(), errorCodeList);
                recordHardwareChangesAndCreateTag(HostSystemTags.SYSTEM_MANUFACTURER, HostSystemTags.SYSTEM_MANUFACTURER_TOKEN, ret.getSystemManufacturer(), errorCodeList);
                recordHardwareChangesAndCreateTag(HostSystemTags.SYSTEM_UUID, HostSystemTags.SYSTEM_UUID_TOKEN, ret.getSystemUUID(), errorCodeList);
                recordHardwareChangesAndCreateTag(HostSystemTags.MEMORY_SLOTS_MAXIMUM, HostSystemTags.MEMORY_SLOTS_MAXIMUM_TOKEN, ret.getMemorySlotsMaximum(), errorCodeList);
                createTagWithoutNonValue(HostSystemTags.POWER_SUPPLY_MODEL_NAME, HostSystemTags.POWER_SUPPLY_MODEL_NAME_TOKEN, ret.getPowerSupplyModelName(), true);
                createTagWithoutNonValue(HostSystemTags.POWER_SUPPLY_MANUFACTURER, HostSystemTags.POWER_SUPPLY_MANUFACTURER_TOKEN, ret.getPowerSupplyManufacturer(), true);
                createTagWithoutNonValue(HostSystemTags.IPMI_ADDRESS, HostSystemTags.IPMI_ADDRESS_TOKEN, ret.getIpmiAddress(), true);
                createTagWithoutNonValue(HostSystemTags.POWER_SUPPLY_MAX_POWER_CAPACITY, HostSystemTags.POWER_SUPPLY_MAX_POWER_CAPACITY_TOKEN, ret.getPowerSupplyMaxPowerCapacity(), true);
                createTagWithoutNonValue(HostSystemTags.BIOS_VENDOR, HostSystemTags.BIOS_VENDOR_TOKEN, ret.getBiosVendor(), true);
                createTagWithoutNonValue(HostSystemTags.BIOS_VERSION, HostSystemTags.BIOS_VERSION_TOKEN, ret.getBiosVersion(), true);
                createTagWithoutNonValue(HostSystemTags.BIOS_RELEASE_DATE, HostSystemTags.BIOS_RELEASE_DATE_TOKEN, ret.getBiosReleaseDate(), true);
                createTagWithoutNonValue(HostSystemTags.BMC_VERSION, HostSystemTags.BMC_VERSION_TOKEN, ret.getBmcVersion(), true);
                createTagWithoutNonValue(HostSystemTags.UPTIME, HostSystemTags.UPTIME_TOKEN, ret.getUptime(), true);
                createTagWithoutNonValue(HostSystemTags.ISCSI_INITIATOR_NAME, HostSystemTags.ISCSI_INITIATOR_NAME_TOKEN, ret.getIscsiInitiatorName(), true);
                createTagWithoutNonValue(HostSystemTags.DEPLOY_MODE, HostSystemTags.DEPLOY_MODE_TOKEN, ret.getDeployMode(), true);
                HostSystemTags.saveSwapDevices(self.getUuid(), ret.getSwapDevices());


                saveHostExtraIps(ret);

                if (errorCodeList.getCauses().isEmpty()) {
                    return;
                }

                // only log the hardware info change for existing host
                if (info.isNewAdded()) {
                    logger.debug(String.format("host[uuid:%s]'s hardware info changed, %s", self.getUuid(), errorCodeList.getCauses()));
                    return;
                }

                new HostHardwareChangedCanonicalEvent(self.getUuid(), errorCodeList).fire();
            }

            /**
             * save host extra ips to host tag
             * host management network ip address and management node vip should be excluded
             * @param response
             */
            private void saveHostExtraIps(HostFactResponse response) {
                List<String> ips = response.getIpAddresses();
                if (ips == null) {
                    return;
                }

                ips.remove(self.getManagementIp());
                if (CoreGlobalProperty.MN_VIP != null) {
                    ips.remove(CoreGlobalProperty.MN_VIP);
                }

                if (ips.isEmpty()) {
                    HostSystemTags.EXTRA_IPS.delete(self.getUuid());
                    return;
                }

                recreateNonInherentTag(HostSystemTags.EXTRA_IPS, HostSystemTags.EXTRA_IPS_TOKEN, StringUtils.join(ips, ","));
            }

            private boolean checkVirtualizationEnabled(HostFactResponse response) {
                return response.getHvmCpuFlag() != null;
            }

            private void saveKvmHostRelatedFacts(HostFactResponse ret) {
                updateHostOsInformation(ret.getOsDistribution(), ret.getOsRelease(), ret.getOsVersion());

                if (StringUtils.isNotBlank(ret.getLibvirtPackageVersion())) {
                    createTagWithoutNonValue(KVMSystemTags.LIBVIRT_PACKAGE_VERSION, KVMSystemTags.LIBVIRT_PACKAGE_VERSION_TOKEN, ret.getLibvirtPackageVersion().trim(), false);
                } else {
                    KVMSystemTags.LIBVIRT_PACKAGE_VERSION.delete(self.getUuid());
                }

                if (StringUtils.isNotBlank(ret.getQemuKvmPackageVersion())) {
                    createTagWithoutNonValue(KVMSystemTags.QEMU_KVM_PACKAGE_VERSION, KVMSystemTags.QEMU_KVM_PACKAGE_VERSION_TOKEN, ret.getQemuKvmPackageVersion().trim(), false);
                } else {
                    KVMSystemTags.QEMU_KVM_PACKAGE_VERSION.delete(self.getUuid());
                }

                String architecture = StringUtils.isNotBlank(ret.getCpuArchitecture()) ? ret.getCpuArchitecture() : self.getArchitecture();
                if (isIothreadVqMappingSupported(architecture, ret.getQemuKvmPackageVersion(), ret.getLibvirtPackageVersion())) {
                    recreateNonInherentTag(KVMSystemTags.IOTHREAD_VQ_MAPPING);
                } else {
                    KVMSystemTags.IOTHREAD_VQ_MAPPING.delete(self.getUuid());
                }

                createTagWithoutNonValue(KVMSystemTags.QEMU_IMG_VERSION, KVMSystemTags.QEMU_IMG_VERSION_TOKEN, ret.getQemuImgVersion(), false);
                createTagWithoutNonValue(KVMSystemTags.LIBVIRT_VERSION, KVMSystemTags.LIBVIRT_VERSION_TOKEN, ret.getLibvirtVersion(), false);
                createTagWithoutNonValue(KVMSystemTags.HVM_CPU_FLAG, KVMSystemTags.HVM_CPU_FLAG_TOKEN, ret.getHvmCpuFlag(), false);
                createTagWithoutNonValue(KVMSystemTags.EPT_CPU_FLAG, KVMSystemTags.EPT_CPU_FLAG_TOKEN, ret.getEptFlag(), false);
                createTagWithoutNonValue(KVMSystemTags.CPU_MODEL_NAME, KVMSystemTags.CPU_MODEL_NAME_TOKEN, ret.getCpuModelName(), false);

                if (ret.getLibvirtVersion().compareTo(KVMConstant.MIN_LIBVIRT_VIRTIO_SCSI_VERSION) >= 0) {
                    recreateNonInherentTag(KVMSystemTags.VIRTIO_SCSI);
                }

                List<String> libvirtCapabilities = ret.getLibvirtCapabilities();
                if (libvirtCapabilities != null) {
                    createTagWithoutNonValue(KVMSystemTags.LIBVIRT_CAPABILITIES, KVMSystemTags.LIBVIRT_CAPABILITIES_TOKEN, StringUtils.join(libvirtCapabilities, ","), true);
                }

                deleteCpuHistoryVOIfCpuModeNameChange(ret.getCpuModelName());
                deleteCpuHistoryVOIfCpuFeatureMd5Change(ret.getCpuFeatureMd5());
            }
        };
    }

    @Transactional
    private void saveKvmModuleParameters(Map<String, Boolean> parameters) {
        if (parameters == null) {
            KVMSystemTags.KVM_MODULE_EPT.deleteInherentTag(self.getUuid());
            KVMSystemTags.KVM_MODULE_NESTED.deleteInherentTag(self.getUuid());
            return;
        }
        recreateInherentTag(KVMSystemTags.KVM_MODULE_EPT, KVM_EPT_TOKEN, Objects.toString(parameters.get(KVM_EPT_TOKEN), "na"));
        recreateInherentTag(KVMSystemTags.KVM_MODULE_NESTED, KVM_NESTED_TOKEN, Objects.toString(parameters.get(KVM_NESTED_TOKEN), "na"));
    }

    private void deleteCpuHistoryVOIfCpuFeatureMd5Change(String newMd5) {
        if (newMd5 == null) {
            return;
        }

        String oldMd5 = KVMSystemTags.CPU_FEATURE_MD5.getTokenByResourceUuid(self.getUuid(), KVMSystemTags.CPU_FEATURE_MD5_TOKEN);

        if (oldMd5 == null || !oldMd5.equals(newMd5)) {
            SQL.New(CpuFeaturesHistoryVO.class).eq(CpuFeaturesHistoryVO_.srcHostUuid, self.getUuid()).delete();
            SQL.New(CpuFeaturesHistoryVO.class).eq(CpuFeaturesHistoryVO_.dstHostUuid, self.getUuid()).delete();

            logger.debug(String.format("host[uuid:%s] CPU feature %s, old MD5: %s, new MD5: %s, deleted related CpuFeaturesHistoryVO records",
                    self.getUuid(), oldMd5 == null ? "first recorded" : "changed", oldMd5, newMd5));
        }

        createTagWithoutNonValue(KVMSystemTags.CPU_FEATURE_MD5, KVMSystemTags.CPU_FEATURE_MD5_TOKEN, newMd5, true);
    }

    private void deleteCpuHistoryVOIfCpuModeNameChange(String cpuModelName){
        // delete all records that do not match the cpuModelName of the source physical machine
        SQL.New(CpuFeaturesHistoryVO.class)
                .eq(CpuFeaturesHistoryVO_.srcHostUuid, self.getUuid())
                .notEq(CpuFeaturesHistoryVO_.srcCpuModelName, cpuModelName)
                .delete();
    }

    private void handle(final ShutdownHostMsg msg) {
        inQueue().name(String.format("shut-down-kvm-host-%s", self.getUuid()))
                .asyncBackup(msg)
                .run(chain -> handleShutdownHost(msg, new NoErrorCompletion(chain) {
                    @Override
                    public void done() {
                        new HostBase.HostDisconnectedCanonicalEvent(msg.getHostUuid(), operr(ORG_ZSTACK_KVM_10121, "host[uuid:%s] becomes power off, send notify",
                                msg.getHostUuid())).fire();
                        chain.next();
                    }
                }));
    }

    private void handleShutdownHost(final ShutdownHostMsg msg, final NoErrorCompletion completion) {
        switch (msg.getMethod()) {
            case AGENT:
                handleShutdownHostByAgent(msg, completion);
                break;
            case IPMI:
                handleShutdownHostByIpmi(msg, completion);
                break;
            default:
                HostIpmiVO ipmi = dbf.findByUuid(msg.getHostUuid(), HostIpmiVO.class);
                if (null != ipmi && null != ipmi.getIpmiAddress() && null != ipmi.getIpmiUsername() && null != ipmi.getIpmiPassword()) {
                    handleShutdownHostByIpmi(msg, completion);
                } else {
                    handleShutdownHostByAgent(msg, completion);
                }
        }
    }

    private void handleShutdownHostByAgent(ShutdownHostMsg msg, NoErrorCompletion completion) {
        ShutdownHostReply reply = new ShutdownHostReply();
        KVMAgentCommands.ShutdownHostCmd cmd = new KVMAgentCommands.ShutdownHostCmd();
        new Http<>(shutdownHost, cmd, ShutdownHostResponse.class).call(new ReturnValueCompletion<ShutdownHostResponse>(msg, completion) {
            @Override
            public void fail(ErrorCode err) {
                reply.setError(err);
                bus.reply(msg, reply);
                completion.done();
            }

            @Override
            public void success(KVMAgentCommands.ShutdownHostResponse ret) {
                if (!ret.isSuccess()) {
                    reply.setError(operr(ORG_ZSTACK_KVM_10122, "operation error, because:%s", ret.getError()));
                    bus.reply(msg, reply);
                    completion.done();
                    return;
                }

                if (msg.isReturnEarly()) {
                    bus.reply(msg, reply);
                    completion.done();
                }

                waitForHostShutdown(reply, completion);
            }

            private boolean testPort() {
                if (CoreGlobalProperty.UNIT_TEST_ON) {
                    return false;
                }

                long ctimeout = TimeUnit.SECONDS.toMillis(KVMGlobalConfig.TEST_SSH_PORT_ON_CONNECT_TIMEOUT.value(Integer.class).longValue());
                if (!NetworkUtils.isRemotePortOpen(getSelf().getManagementIp(), getSelf().getPort(), (int) ctimeout)) {
                    logger.debug(String.format("host[uuid:%s, name:%s, ip:%s]'s ssh port[%s] is no longer open, " +
                            "seem to be shutdowned", getSelf().getUuid(), getSelf().getName(), getSelf().getManagementIp(), getSelf().getPort()));
                    return false;
                } else {
                    return true;
                }
            }

            private void waitForHostShutdown(ShutdownHostReply reply, NoErrorCompletion noErrorCompletion) {
                long timeoutInSec = KVMConstant.KVM_HOST_POWER_OPERATION_TIMEOUT_SECONDS;
                long ctimeout = TimeUnit.SECONDS.toMillis(timeoutInSec);
                Long deadline = timeHelper.getCurrentTimeMillis() + ctimeout;
                thdf.submitCancelablePeriodicTask(new CancelablePeriodicTask(msg, completion) {
                    @Override
                    public boolean run() {
                        if (isTimeout()) {
                            if (!msg.isReturnEarly()) {
                                reply.setSuccess(false);
                                reply.setError(operr(ORG_ZSTACK_KVM_10123, "host[%s] not shutdown in %d seconds", msg.getHostUuid(), ctimeout));
                                bus.reply(msg, reply);
                                noErrorCompletion.done();
                            }
                            return true;
                        }

                        if (testPort()) {
                            return false;
                        }

                        Consumer<HostVO> c = msg.getOriginState() == null ? null : h -> {
                            logger.debug(String.format("host[uuid:%s, name:%s, ip:%s] is power off, set it to origin state %s",
                                    h.getUuid(), h.getName(), h.getManagementIp(), msg.getOriginState()));
                            h.setState(HostState.valueOf(msg.getOriginState()));
                        };
                        changeConnectionState(HostStatusEvent.disconnected, c);
                        if (!msg.isReturnEarly()) {
                            bus.reply(msg, reply);
                            noErrorCompletion.done();
                        }
                        return true;
                    }

                    private boolean isTimeout() {
                        return timeHelper.getCurrentTimeMillis() > deadline;
                    }

                    @Override
                    public TimeUnit getTimeUnit() {
                        return TimeUnit.SECONDS;
                    }

                    @Override
                    public long getInterval() {
                        return 2;
                    }

                    @Override
                    public String getName() {
                        return "test-ssh-port-open-for-kvm-host";
                    }
                });
            }
        });
    }

    private void handle(final CancelHostTaskMsg msg) {
        CancelHostTaskReply reply = new CancelHostTaskReply();
        cancelJob(msg, new Completion(msg) {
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

    private void cancelJob(CancelHostTaskMsg msg, Completion completion) {
        CancelCmd cmd = new CancelCmd();
        cmd.setCancellationApiId(msg.getCancellationApiId());
        if (msg.getInterval() != null && msg.getTimes() != null) {
            cmd.setInterval(msg.getInterval());
            cmd.setTimes(msg.getTimes());
        }
        new Http<>(cancelJob, cmd, CancelRsp.class).call(new ReturnValueCompletion<CancelRsp>(completion) {
            @Override
            public void success(CancelRsp ret) {
                if (ret.isSuccess()) {
                    completion.success();
                } else if (LongJobConstants.NO_JOB_TO_CANCEL.equals(ret.getError())
                        && restf.failPendingCallsForResourceAndApi(self.getUuid(), msg.getCancellationApiId(),
                        KVMConstant.KVM_MIGRATE_VM_PATH,
                        operr(ORG_ZSTACK_KVM_10124, "%s", ret.getError())) > 0) {
                    // Only the matching migration is reconciled; other host jobs keep their cancellation semantics.
                    completion.success();
                } else {
                    completion.fail(Platform.operr(ORG_ZSTACK_KVM_10124, "%s", ret.getError()));
                }
            }

            @Override
            public void fail(ErrorCode errorCode) {
                completion.fail(errorCode);
            }
        });
    }

    private void handle(CheckFileOnHostMsg msg) {
        CheckFileOnHostReply reply = new CheckFileOnHostReply();
        inQueue().name(String.format("check-file-on-host-%s", msg.getHostUuid())).asyncBackup(msg).run(chain -> {
            CheckFileOnHostCmd cmd = new CheckFileOnHostCmd();
            cmd.paths = new HashSet<>(msg.getPaths());
            cmd.md5Return = msg.isMd5Return();
            new Http<>(hostCheckFilePath, cmd, CheckFileOnHostResponse.class).call(new ReturnValueCompletion<CheckFileOnHostResponse>(chain, msg) {
                @Override
                public void success(CheckFileOnHostResponse response) {
                    if (response.isSuccess()) {
                        reply.setExistPaths(response.existPaths == null ? Collections.emptyMap() : new HashMap<>(response.existPaths));
                    } else {
                        logger.warn(String.format("failed to check file %s on host[uuid:%s]", msg.getPaths(), msg.getHostUuid()));
                        reply.setError(Platform.operr(ORG_ZSTACK_KVM_10125, response.getError(),
                                "fail to check file %s on host[uuid:%s]", msg.getPaths(), msg.getHostUuid()));
                    }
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
        });
    }

    private boolean checkCpuModelOfHost() {
        List<String> hostUuidsInCluster = Q.New(HostVO.class)
                .select(HostVO_.uuid)
                .eq(HostVO_.clusterUuid, self.getClusterUuid())
                .notEq(HostVO_.uuid, self.getUuid())
                .listValues();
        if (hostUuidsInCluster.isEmpty()) {
            return true;
        }

        Map<String, List<String>> cpuModelNames = KVMSystemTags.CPU_MODEL_NAME.getTags(hostUuidsInCluster);
        if (cpuModelNames != null && cpuModelNames.size() != 0) {
            String clusterCpuModelName = KVMSystemTags.CPU_MODEL_NAME.getTokenByTag(
                    cpuModelNames.values().iterator().next().get(0),
                    KVMSystemTags.CPU_MODEL_NAME_TOKEN
            );

            String hostCpuModelName = KVMSystemTags.CPU_MODEL_NAME.getTokenByResourceUuid(
                    self.getUuid(), KVMSystemTags.CPU_MODEL_NAME_TOKEN
            );

            if (clusterCpuModelName != null && !clusterCpuModelName.equals(hostCpuModelName)) {
                return false;
            }
        }

        return true;
    }

    @Override
    protected void updateOsHook(UpdateHostOSMsg msg, Completion completion) {
        FlowChain chain = FlowChainBuilder.newShareFlowChain();
        self = dbf.reload(self);
        chain.setName(String.format("update-operating-system-for-host-%s", self.getUuid()));
        chain.then(new ShareFlow() {
            // is the host in maintenance already?
            final HostState oldState = self.getState();
            final boolean maintenance = oldState == HostState.Maintenance;

            @Override
            public void setup() {
                flow(new NoRollbackFlow() {
                    String __name__ = "double-check-host-state-status";

                    @Override
                    public void run(FlowTrigger trigger, Map data) {
                        if (self.getState() == HostState.PreMaintenance) {
                            trigger.fail(Platform.operr(ORG_ZSTACK_KVM_10126, "host is in the premaintenance state, cannot update os"));
                        } else if (self.getStatus() != HostStatus.Connected) {
                            trigger.fail(Platform.operr(ORG_ZSTACK_KVM_10127, "host is not in the connected status, cannot update os"));
                        } else {
                            trigger.next();
                        }
                    }
                });

                flow(new Flow() {
                    String __name__ = "make-host-in-maintenance";

                    @Override
                    public void run(FlowTrigger trigger, Map data) {
                        if (maintenance) {
                            trigger.next();
                            return;
                        }

                        // enter maintenance, but donot stop/migrate vm on the host
                        ChangeHostStateMsg cmsg = new ChangeHostStateMsg();
                        cmsg.setUuid(self.getUuid());
                        cmsg.setStateEvent(HostStateEvent.preMaintain.toString());
                        bus.makeTargetServiceIdByResourceUuid(cmsg, HostConstant.SERVICE_ID, self.getUuid());
                        bus.send(cmsg, new CloudBusCallBack(trigger) {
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

                    @Override
                    public void rollback(FlowRollback trigger, Map data) {
                        if (maintenance) {
                            trigger.rollback();
                            return;
                        }

                        // back to old host state
                        if (oldState == HostState.Disabled) {
                            changeState(HostStateEvent.disable);
                        } else {
                            changeState(HostStateEvent.enable);
                        }
                        trigger.rollback();
                    }
                });

                flow(new NoRollbackFlow() {
                    String __name__ = "update-host-os";

                    @Override
                    public void run(FlowTrigger trigger, Map data) {
                        UpdateHostOSCmd cmd = new UpdateHostOSCmd();
                        cmd.hostUuid = self.getUuid();
                        cmd.excludePackages = msg.getExcludePackages();
                        cmd.updatePackages = msg.getUpdatePackages();
                        cmd.releaseVersion = msg.getReleaseVersion();
                        cmd.enableExpRepo = msg.isEnableExperimentalRepo();

                        new Http<>(updateHostOSPath, cmd, UpdateHostOSRsp.class)
                                .call(new ReturnValueCompletion<UpdateHostOSRsp>(trigger) {
                            @Override
                            public void success(UpdateHostOSRsp ret) {
                                if (ret.isSuccess()) {
                                    data.put(UPDATE_OS_RSP, ret);
                                    trigger.next();
                                } else {
                                    trigger.fail(Platform.operr(ORG_ZSTACK_KVM_10128, "%s", ret.getError()));
                                }
                            }

                            @Override
                            public void fail(ErrorCode errorCode) {
                                trigger.fail(errorCode);
                            }
                        });
                    }
                });

                flow(new NoRollbackFlow() {
                    String __name__ = "after-update-kvm-host-os";

                    @Override
                    public void run(FlowTrigger trigger, Map data) {
                        for (KvmHostUpdateOsExtensionPoint ext : pluginRegistry.getExtensionList(KvmHostUpdateOsExtensionPoint.class)) {
                            ext.afterUpdateOs(data, getSelfInventory());
                        }

                        trigger.next();
                    }
                });

                flow(new NoRollbackFlow() {
                    String __name__ = "recover-host-state";

                    @Override
                    public void run(FlowTrigger trigger, Map data) {
                        if (maintenance) {
                            trigger.next();
                            return;
                        }

                        // back to old host state
                        if (oldState == HostState.Disabled) {
                            changeState(HostStateEvent.disable);
                        } else {
                            changeState(HostStateEvent.enable);
                        }
                        trigger.next();
                    }
                });

                flow(new NoRollbackFlow() {
                    String __name__ = "auto-reconnect-host";

                    @Override
                    public void run(FlowTrigger trigger, Map data) {
                        ReconnectHostMsg rmsg = new ReconnectHostMsg();
                        rmsg.setHostUuid(self.getUuid());
                        bus.makeTargetServiceIdByResourceUuid(rmsg, HostConstant.SERVICE_ID, self.getUuid());
                        bus.send(rmsg, new CloudBusCallBack(trigger) {
                            @Override
                            public void run(MessageReply reply) {
                                if (reply.isSuccess()) {
                                    logger.info("successfully reconnected host " + self.getUuid());
                                } else {
                                    logger.error("failed to reconnect host " + self.getUuid());
                                }
                                trigger.next();
                            }
                        });
                    }
                });

                done(new FlowDoneHandler(completion) {
                    @Override
                    public void handle(Map data) {
                        logger.debug(String.format("successfully updated operating system for host[uuid:%s]", self.getUuid()));
                        completion.success();
                    }
                });

                error(new FlowErrorHandler(completion) {
                    @Override
                    public void handle(ErrorCode errCode, Map data) {
                        logger.warn(String.format("failed to updated operating system for host[uuid:%s] because %s",
                                self.getUuid(), errCode.getDetails()));
                        completion.fail(errCode);
                    }
                });
            }
        }).start();
    }

    private boolean checkMigrateNetworkCidrOfHost(String cidr) {
        if (NetworkUtils.isIpInCidr(self.getManagementIp(), cidr)) {
            return true;
        }

        final String extraIps = HostSystemTags.EXTRA_IPS.getTokenByResourceUuid(
                self.getUuid(), HostSystemTags.EXTRA_IPS_TOKEN);
        if (extraIps == null) {
            logger.error(String.format("Host[uuid:%s] has no IPs in migrate network", self.getUuid()));
            return false;
        }

        return selectIpInCidr(extraIps, cidr) != null;
    }

    private boolean checkQemuLibvirtVersionOfHost() {
        List<String> hostUuidsInCluster = Q.New(HostVO.class)
                .select(HostVO_.uuid)
                .eq(HostVO_.clusterUuid, self.getClusterUuid())
                .notEq(HostVO_.uuid, self.getUuid())
                .listValues();
        if (hostUuidsInCluster.isEmpty()) {
            return true;
        }

        Map<String, List<String>> qemuVersions = KVMSystemTags.QEMU_IMG_VERSION.getTags(hostUuidsInCluster);
        if (qemuVersions != null && qemuVersions.size() != 0) {
            String clusterQemuVer = KVMSystemTags.QEMU_IMG_VERSION.getTokenByTag(
                    qemuVersions.values().iterator().next().get(0),
                    KVMSystemTags.QEMU_IMG_VERSION_TOKEN
            );

            String hostQemuVer = KVMSystemTags.QEMU_IMG_VERSION.getTokenByResourceUuid(
                    self.getUuid(), KVMSystemTags.QEMU_IMG_VERSION_TOKEN
            );

            if (clusterQemuVer != null && !clusterQemuVer.equals(hostQemuVer)) {
                return false;
            }
        }

        Map<String, List<String>> libvirtVersions = KVMSystemTags.LIBVIRT_VERSION.getTags(hostUuidsInCluster);
        if (libvirtVersions != null && libvirtVersions.size() != 0) {
            String clusterLibvirtVer = KVMSystemTags.LIBVIRT_VERSION.getTokenByTag(
                    libvirtVersions.values().iterator().next().get(0),
                    KVMSystemTags.LIBVIRT_VERSION_TOKEN
            );

            String hostLibvirtVer = KVMSystemTags.LIBVIRT_VERSION.getTokenByResourceUuid(
                    self.getUuid(), KVMSystemTags.LIBVIRT_VERSION_TOKEN
            );

            if (clusterLibvirtVer != null && !clusterLibvirtVer.equals(hostLibvirtVer)) {
                return false;
            }
        }

        return true;
    }

    @Override
    protected int getHostSyncLevel() {
        return KVMGlobalConfig.HOST_SYNC_LEVEL.value(Integer.class);
    }

    @Override
    protected HostVO updateHost(APIUpdateHostMsg msg) {
        if (!(msg instanceof APIUpdateKVMHostMsg)) {
            return super.updateHost(msg);
        }

        KVMHostVO vo = (KVMHostVO) super.updateHost(msg);
        vo = vo == null ? getSelf() : vo;

        APIUpdateKVMHostMsg umsg = (APIUpdateKVMHostMsg) msg;
        if (umsg.getUsername() != null) {
            vo.setUsername(umsg.getUsername());
        }
        if (umsg.getPassword() != null) {
            vo.setPassword(umsg.getPassword());
        }
        if (umsg.getSshPort() != null && umsg.getSshPort() > 0 && umsg.getSshPort() <= 65535) {
            vo.setPort(umsg.getSshPort());
        }

        return vo;
    }

    @Override
    protected void scanVmPorts(ScanVmPortMsg msg) {
        ScanVmPortReply reply = new ScanVmPortReply();
        reply.setSupportScan(true);

        checkStatus();

        ScanVmPortCmd cmd = new ScanVmPortCmd();
        cmd.setIp(msg.getIp());
        cmd.setBrname(msg.getBrName());
        cmd.setPort(msg.getPort());
        new Http<>(scanVmPortPath, cmd, ScanVmPortResponse.class).call(new ReturnValueCompletion<ScanVmPortResponse>(msg) {
            @Override
            public void success(ScanVmPortResponse ret) {
                if (!ret.isSuccess()) {
                    reply.setError(operr(ORG_ZSTACK_KVM_10129, "operation error, because:%s", ret.getError()));
                } else {
                    reply.setStatus(ret.getPortStatus());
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

    private void handle(AttachDataVolumeToHostMsg msg) {
        inQueue().name(String.format("attach-volume-to-kvm-host-%s", self.getUuid())).asyncBackup(msg)
                .run(chain -> doAttachVolume(msg, new NoErrorCompletion(chain) {
                    @Override
                    public void done() {
                        chain.next();
                    }
                }));
    }

    private void doAttachVolume(AttachDataVolumeToHostMsg msg, NoErrorCompletion completion) {
        AttachDataVolumeToHostReply reply = new AttachDataVolumeToHostReply();
        VolumeVO volumeVO = Q.New(VolumeVO.class).eq(VolumeVO_.uuid, msg.getVolumeUuid()).find();

        AttachVolumeCmd cmd = new AttachVolumeCmd();
        cmd.volumeInstallPath = volumeVO.getInstallPath();
        cmd.volumePrimaryStorageUuid = volumeVO.getPrimaryStorageUuid();
        cmd.mountPath = msg.getMountPath();
        cmd.device = msg.getDevice() == null ? null : msg.getDevice();
        new Http<>(attachVolumePath, cmd, AttachVolumeRsp.class).call(new ReturnValueCompletion<AttachVolumeRsp>(msg) {
            @Override
            public void success(AttachVolumeRsp rsp) {
                if (!rsp.isSuccess()) {
                    reply.setError(operr(ORG_ZSTACK_KVM_10130, "failed to attach volume to host, because:%s", rsp.getError()));
                    bus.reply(msg, reply);
                    completion.done();
                    return;
                }

                VolumeVO vo = dbf.findByUuid(volumeVO.getUuid(), VolumeVO.class);
                vo.setState(VolumeState.Disabled);
                vo = dbf.updateAndRefresh(vo);

                VolumeHostRefVO ref = dbf.findByUuid(vo.getUuid(), VolumeHostRefVO.class);
                if (ref == null) {
                    ref = new VolumeHostRefVO();
                    ref.setHostUuid(self.getUuid());
                    ref.setVolumeUuid(vo.getUuid());
                    ref.setMountPath(msg.getMountPath());
                    ref.setDevice(rsp.device);
                    dbf.persistAndRefresh(ref);
                } else {
                    if (!Objects.equals(ref.getDevice(), rsp.device)) {
                        ref.setDevice(rsp.device);
                        dbf.update(ref);
                    }
                }

                CollectionUtils.safeForEach(pluginRgty.getExtensionList(KVMHostAttachVolumeExtensionPoint.class),
                        p -> p.afterAttachVolume(self.getUuid()));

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

    private void handle(DetachDataVolumeFromHostMsg msg) {
        inQueue().name(String.format("detach-volume-from-kvm-host-%s", self.getUuid())).asyncBackup(msg)
                .run(chain -> doDetachVolume(msg, new NoErrorCompletion(chain) {
                    @Override
                    public void done() {
                        chain.next();
                    }
                }));
    }

    private void doDetachVolume(DetachDataVolumeFromHostMsg msg, NoErrorCompletion completion) {
        DetachDataVolumeFromHostReply reply = new DetachDataVolumeFromHostReply();
        DetachVolumeCmd cmd = new DetachVolumeCmd();
        cmd.volumeInstallPath = msg.getVolumeInstallPath();
        cmd.mountPath = msg.getMountPath();
        cmd.device = msg.getDevice();
        new Http<>(detachVolumePath, cmd, DetachVolumeRsp.class).call(new ReturnValueCompletion<DetachVolumeRsp>(msg) {
            @Override
            public void success(DetachVolumeRsp rsp) {
                if (!rsp.isSuccess()) {
                    reply.setError(operr(ORG_ZSTACK_KVM_10131, "failed to detach volume from host, because:%s", rsp.getError()));
                } else {
                    new SQLBatch() {
                        @Override
                        protected void scripts() {
                            sql(VolumeHostRefVO.class).eq(VolumeHostRefVO_.volumeUuid, msg.getVolumeUuid()).delete();
                            sql(VolumeVO.class).eq(VolumeVO_.uuid, msg.getVolumeUuid())
                                    .set(VolumeVO_.state, VolumeState.Enabled).update();
                        }
                    }.execute();

                    CollectionUtils.safeForEach(pluginRgty.getExtensionList(KVMHostDetachVolumeExtensionPoint.class),
                            p -> p.afterDetachVolume(self.getUuid()));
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

    private void checkCleanTraffic(String vmUuid) {
        // if cleanTraffic tag is null, check global config value and create tag if it`s true
        if (!VmSystemTags.CLEAN_TRAFFIC.hasTag(vmUuid) &&
                VmGlobalConfig.VM_CLEAN_TRAFFIC.value(Boolean.class)) {
            if (!Q.New(VmInstanceVO.class)
                    .eq(VmInstanceVO_.uuid, vmUuid).select(VmInstanceVO_.type)
                    .findValue().equals(VmInstanceConstant.USER_VM_TYPE)) {
                return;
            }
            SystemTagCreator creator = VmSystemTags.CLEAN_TRAFFIC.newSystemTagCreator(vmUuid);
            creator.setTagByTokens(map(e(VmSystemTags.CLEAN_TRAFFIC_TOKEN,
                    String.valueOf(VmGlobalConfig.VM_CLEAN_TRAFFIC.value(Boolean.class))
            )));
            creator.recreate = true;
            creator.create();
        }
    }

    private void handle(FstrimVmMsg msg) {
        inQueue().name(String.format("fstrim-vm-%s", self.getUuid())).asyncBackup(msg)
                .run(chain -> doFstrimVm(msg, new NoErrorCompletion(chain) {
                    @Override
                    public void done() {
                        chain.next();
                    }
                }));
    }

    private void doFstrimVm(FstrimVmMsg msg, NoErrorCompletion completion) {
        FstrimVmReply reply = new FstrimVmReply();

        VmFstrimCmd cmd = new VmFstrimCmd();
        cmd.vmUuid = msg.getVmUuid();

        new Http<>(vmFstrimPath, cmd, VmFstrimRsp.class).call(new ReturnValueCompletion<VmFstrimRsp>(msg) {
            @Override
            public void success(VmFstrimRsp rsp) {
                if (!rsp.isSuccess()) {
                    reply.setError(operr(ORG_ZSTACK_KVM_10132, "vm[%s] failed to fstrim, because:%s", msg.getVmUuid(), rsp.getError()));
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

    private void handle(UpdateVmConsolePasswordOnHypervisorMsg msg) {
        final UpdateVmConsolePasswordOnHypervisorReply reply = new UpdateVmConsolePasswordOnHypervisorReply();

        thdf.singleFlightSubmit(new SingleFlightTask(msg)
                .setSyncSignature(String.format("update-vm-%s-console-password-on-host-%s", msg.getVmInstanceUuid(), msg.getHostUuid()))
                .run(completion -> {
                    doUpdateVmConsolePasswordOnHypervisor(
                            msg.getVmInstanceUuid(),
                            msg.getHostUuid(),
                            msg.getPassword(),
                            new ReturnValueCompletion<UpdateVmConsolePasswordOnHypervisorReply>(completion) {
                                @Override
                                public void success(UpdateVmConsolePasswordOnHypervisorReply returnValue) {
                                    completion.success(returnValue);
                                }

                                @Override
                                public void fail(ErrorCode errorCode) {
                                    completion.fail(errorCode);
                                }
                            });
                })
                .done(result -> {
                    if (result.isSuccess()) {
                        bus.reply(msg, reply);
                    } else {
                        reply.setError(result.getErrorCode());
                        bus.reply(msg, reply);
                    }
                })
        );
    }

    private void doUpdateVmConsolePasswordOnHypervisor(String vmUuid, String hostUuid, String password,
                                                       ReturnValueCompletion<UpdateVmConsolePasswordOnHypervisorReply> completion) {
        SetVmConsolePasswordLiveCmd cmd = new SetVmConsolePasswordLiveCmd();
        cmd.setVmUuid(vmUuid);
        cmd.setPassword(password);

        KVMHostAsyncHttpCallMsg kmsg = new KVMHostAsyncHttpCallMsg();
        kmsg.setCommand(cmd);
        kmsg.setHostUuid(hostUuid);
        kmsg.setPath(KVMConstant.UPDATE_VM_CONSOLE_PASSWORD_PATH);
        kmsg.setNoStatusCheck(true);

        bus.makeTargetServiceIdByResourceUuid(kmsg, HostConstant.SERVICE_ID, hostUuid);
        bus.send(kmsg, new CloudBusCallBack(completion) {
            @Override
            public void run(MessageReply reply) {
                if (!reply.isSuccess()) {
                    completion.fail(reply.getError());
                    return;
                }

                KVMHostAsyncHttpCallReply r = reply.castReply();
                AgentResponse rsp = r.toResponse(AgentResponse.class);
                if (!rsp.isSuccess()) {
                    completion.fail(operr(ORG_ZSTACK_KVM_10133, rsp.getError()));
                } else {
                    completion.success(new UpdateVmConsolePasswordOnHypervisorReply());
                }
            }
        });
    }
}
