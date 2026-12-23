package org.zstack.kvm;

import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import org.apache.commons.io.FileUtils;
import org.apache.commons.lang.StringUtils;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.web.util.UriComponentsBuilder;
import org.zstack.compute.host.HostGlobalConfig;
import org.zstack.compute.vm.CrashStrategy;
import org.zstack.compute.vm.VmGlobalConfig;
import org.zstack.compute.vm.VmNicManager;
import org.zstack.core.CoreGlobalProperty;
import org.zstack.core.ansible.AnsibleFacade;
import org.zstack.core.ansible.AnsibleConstant;
import org.zstack.core.jsonlabel.JsonLabel;
import org.zstack.core.jsonlabel.JsonLabelInventory;
import org.zstack.core.log.LogSafeGson;
import org.zstack.core.cloudbus.CloudBus;
import org.zstack.core.cloudbus.CloudBusCallBack;
import org.zstack.core.cloudbus.CloudBusListCallBack;
import org.zstack.core.cloudbus.CloudBusSteppingCallback;
import org.zstack.core.cloudbus.EventFacade;
import org.zstack.core.cloudbus.MessageSafe;
import org.zstack.core.cloudbus.ResourceDestinationMaker;
import org.zstack.core.componentloader.PluginRegistry;
import org.zstack.core.config.GlobalConfig;
import org.zstack.core.config.GlobalConfigException;
import org.zstack.core.config.GlobalConfigFacade;
import org.zstack.core.plugin.DeclaredDefaults;
import org.zstack.header.plugin.contract.DeclaredDefault.KvmAgentMemory;
import org.zstack.core.config.GlobalConfigUpdateExtensionPoint;
import org.zstack.core.config.GlobalConfigValidatorExtensionPoint;
import org.zstack.core.config.GuestOsExtensionPoint;
import org.zstack.core.config.schema.GuestOsCharacter;
import org.zstack.core.db.DatabaseFacade;
import org.zstack.core.db.Q;
import org.zstack.core.db.SQL;
import org.zstack.core.db.SimpleQuery;
import org.zstack.core.thread.AsyncThread;
import org.zstack.core.thread.PeriodicTask;
import org.zstack.core.thread.ThreadFacade;
import org.zstack.core.upgrade.UpgradeChecker;
import org.zstack.core.upgrade.UpgradeGlobalConfig;
import org.zstack.core.timeout.TimeHelper;
import org.zstack.header.AbstractService;
import org.zstack.header.Component;
import org.zstack.header.apimediator.ApiMessageInterceptionException;
import org.zstack.header.errorcode.ErrorCode;
import org.zstack.header.errorcode.OperationFailureException;
import org.zstack.header.exception.CloudRuntimeException;
import org.zstack.header.host.*;
import org.zstack.header.managementnode.ManagementNodeReadyExtensionPoint;
import org.zstack.header.message.Message;
import org.zstack.header.message.MessageReply;
import org.zstack.header.message.NeedReplyMessage;
import org.zstack.header.network.l2.L2NetworkClusterRefVO;
import org.zstack.header.network.l2.L2NetworkClusterRefVO_;
import org.zstack.header.network.l2.L2NetworkType;
import org.zstack.header.network.l2.L2NetworkVO;
import org.zstack.header.network.l2.L2NetworkVO_;

import org.zstack.header.rest.JsonAsyncRESTCallback;
import org.zstack.header.rest.RESTFacade;
import org.zstack.header.rest.SyncHttpCallHandler;
import org.zstack.header.tag.FormTagExtensionPoint;
import org.zstack.header.tag.SystemTagInventory;
import org.zstack.header.tag.SystemTagLifeCycleListener;
import org.zstack.header.tag.SystemTagValidator;
import org.zstack.header.vm.KvmReportVmShutdownEventMsg;
import org.zstack.header.vm.KvmReportVmShutdownFromGuestEventMsg;
import org.zstack.header.vm.RebootVmInstanceMsg;
import org.zstack.header.vm.StartVmInstanceMsg;
import org.zstack.header.vm.StopVmInstanceMsg;
import org.zstack.header.vm.VmCanonicalEvents;
import org.zstack.header.vm.VmInstanceConstant;
import org.zstack.header.vm.VmInstanceState;
import org.zstack.header.vm.VmInstanceVO;
import org.zstack.header.vm.VmInstanceVO_;
import org.zstack.header.vm.devices.VmInstanceDeviceManager;
import org.zstack.header.volume.MaxDataVolumeNumberExtensionPoint;
import org.zstack.header.volume.VolumeConstant;
import org.zstack.header.volume.VolumeFormat;
import org.zstack.header.volume.VolumeInventory;
import org.zstack.header.volume.VolumeVO;
import org.zstack.kvm.KVMAgentCommands.*;
import org.zstack.network.l3.ServiceTypeExtensionPoint;
import org.zstack.resourceconfig.ResourceConfig;
import org.zstack.resourceconfig.ResourceConfigFacade;
import org.zstack.utils.CollectionUtils;
import org.zstack.utils.IpRangeSet;
import org.zstack.utils.ShellUtils;
import org.zstack.utils.SizeUtils;
import org.zstack.utils.Utils;
import org.zstack.utils.data.SizeUnit;
import org.zstack.utils.form.Form;
import org.zstack.utils.function.Function;
import org.zstack.utils.function.ValidateFunction;
import org.zstack.utils.gson.JSONObjectUtil;
import org.zstack.utils.logging.CLogger;
import org.zstack.utils.network.IPv6NetworkUtils;

import javax.persistence.Tuple;
import java.io.File;
import java.io.IOException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.SocketAddress;
import java.net.StandardSocketOptions;
import java.nio.ByteBuffer;
import java.nio.channels.SelectionKey;
import java.nio.channels.Selector;
import java.nio.channels.ServerSocketChannel;
import java.nio.channels.SocketChannel;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;
import java.util.function.Predicate;
import java.util.stream.Collectors;

import static org.zstack.core.Platform.argerr;
import static org.zstack.core.Platform.operr;
import static org.zstack.kvm.KVMAgentCommands.*;
import static org.zstack.kvm.KVMConstant.CPU_MODE_NONE;
import static org.zstack.utils.clouderrorcode.CloudOperationsErrorCode.*;

public class KVMHostFactory extends AbstractService implements HypervisorFactory,
        Component,
        ManagementNodeReadyExtensionPoint,
        MaxDataVolumeNumberExtensionPoint,
        GuestOsExtensionPoint,
        HostAfterConnectedExtensionPoint,
        HypervisorMessageFactory {
    private static final CLogger logger = Utils.getLogger(KVMHostFactory.class);

    private static final String LIBVIRT_TLS_CA_KEY = "libvirtTLSCA";
    private static final String LIBVIRT_TLS_PRIVATE_KEY = "libvirtTLSPrivateKey";
    private static final String CA_DIR = "/var/lib/zstack/pki/CA";

    public static final HypervisorType hypervisorType = new HypervisorType(KVMConstant.KVM_HYPERVISOR_TYPE);
    public static final VolumeFormat QCOW2_FORMAT = new VolumeFormat(VolumeConstant.VOLUME_FORMAT_QCOW2, hypervisorType);
    public static final VolumeFormat RAW_FORMAT = new VolumeFormat(VolumeConstant.VOLUME_FORMAT_RAW, hypervisorType);
    public static final VolumeFormat VMDK_FORMAT = new VolumeFormat(VolumeConstant.VOLUME_FORMAT_VMDK, hypervisorType);
    private List<KVMHostConnectExtensionPoint> connectExtensions = new ArrayList<>();
    private final Map<L2NetworkType, KVMCompleteNicInformationExtensionPoint> completeNicInfoExtensions = new HashMap<>();
    private final Set<String> agentHttpPathsWithShortTimeout = new HashSet<>();
    private int maxDataVolumeNum;

    private final Map<SocketChannel, Long> socketTimeoutMap = new ConcurrentHashMap<>();

    static {
        RAW_FORMAT.newFormatInputOutputMapping(hypervisorType, QCOW2_FORMAT.toString());
        VMDK_FORMAT.newFormatInputOutputMapping(hypervisorType, QCOW2_FORMAT.toString());
        QCOW2_FORMAT.setFirstChoice(hypervisorType);
    }

    @Autowired
    private DatabaseFacade dbf;
    @Autowired
    private PluginRegistry pluginRgty;
    @Autowired
    private AnsibleFacade asf;
    @Autowired
    private KvmFeaturePluginAgentDeployer featurePluginAgentDeployer;
    @Autowired
    private ResourceDestinationMaker destMaker;
    @Autowired
    private CloudBus bus;
    @Autowired
    private RESTFacade restf;
    @Autowired
    private EventFacade evf;
    @Autowired
    private TimeHelper timeHelper;
    @Autowired
    private ThreadFacade thdf;
    @Autowired
    private ResourceConfigFacade rcf;
    @Autowired
    private VmInstanceDeviceManager vidm;
    @Autowired
    private VmNicManager vmNicManager;
    @Autowired
    private GlobalConfigFacade gcf;
    @Autowired
    private DeclaredDefaults declaredDefaults;
    @Autowired
    private UpgradeChecker upgradeChecker;
    @Autowired
    KvmVmSyncPingTask pingTask;
    private Future<Void> checkSocketChannelTimeoutThread;
    public static int skipHostPingTimeWhenKvmagentBusy = 300;

    // An agent is restarted only while no task runs on its host, and it reports being over its limit only once in half
    // an hour. The platform's own syncs after each ping are such tasks as well, so a restart refused for running tasks
    // is tried again for a minute.
    private static final int RESTART_KVMAGENT_TRIES = 7;
    private static final long RESTART_KVMAGENT_INTERVAL_IN_SEC = 10;
    // host uuid -> the report whose restart is still being tried
    private final Map<String, HostProcessPhysicalMemoryUsageAlarmCmd> kvmagentRestarts = new ConcurrentHashMap<>();

    @Override
    public HostVO createHost(HostVO vo, AddHostMessage msg) {
        if (!(msg instanceof AddKVMHostMessage)) {
            throw new OperationFailureException(operr(ORG_ZSTACK_KVM_10000, "cluster[uuid:%s] hypervisorType is not %s", msg.getClusterUuid(), KVMConstant.KVM_HYPERVISOR_TYPE));
        }

        AddKVMHostMessage amsg = (AddKVMHostMessage) msg;
        KVMHostVO kvo = new KVMHostVO(vo);
        kvo.setUsername(amsg.getUsername());
        kvo.setPassword(amsg.getPassword());
        kvo.setPort(amsg.getSshPort());
        kvo = dbf.persistAndRefresh(kvo);
        return kvo;
    }

    @Override
    public List<AddHostMsg> buildMessageFromFile(String content, ValidateFunction<AddHostMsg> validator) {
        try {
            List<AddKVMHostMsg> msgs = loadMsgFromFile(content, validator);
            return prepareMsgHostName(msgs);
        } catch (Exception e) {
            logger.error(e.getMessage(), e);
            throw new OperationFailureException(operr(ORG_ZSTACK_KVM_10001, "fail to load host info from file. because\n%s", e.getMessage()));
        }
    }

    private List<AddHostMsg> prepareMsgHostName(List<AddKVMHostMsg> msgs) {
        Map<String, List<AddKVMHostMsg>> nameMsgsMap = new HashMap<>();
        msgs.forEach(it -> nameMsgsMap.computeIfAbsent(it.getName(), k -> new ArrayList<>()).add(it));

        List<AddHostMsg> renamed = nameMsgsMap.entrySet().stream()
                .filter(e -> e.getValue().size() > 1 || StringUtils.isEmpty(e.getKey()))
                .flatMap(e -> e.getValue().stream())
                .peek(msg -> msg.setName((StringUtils.isEmpty(msg.getName()) ? "HOST" : msg.getName()) + "-" + msg.getManagementIp()))
                .collect(Collectors.toList());

        List<AddHostMsg> origins = nameMsgsMap.entrySet().stream()
                .filter(e -> e.getValue().size() == 1 && !StringUtils.isEmpty(e.getKey()))
                .flatMap(e -> e.getValue().stream())
                .collect(Collectors.toList());

        renamed.addAll(origins);
        return renamed;
    }

    private List<AddKVMHostMsg> loadMsgFromFile(String content, ValidateFunction<? super AddKVMHostMsg> validator) throws IOException {
        int limit = HostGlobalConfig.BATCH_ADD_HOST_LIMIT.value(Integer.class);
        Map<String, Function<String, String>> extensionTagMappers = new HashMap<>();
        pluginRgty.getExtensionList(FormTagExtensionPoint.class).forEach(it -> extensionTagMappers.putAll(it.getTagMappers(AddKVMHostMsg.class)));

        Form<AddKVMHostMsg> form = Form.New(AddKVMHostMsg.class, content, limit)
                .addHeaderConverter(head -> (head.matches(".*\\(.*\\).*") ? head.split("[()]")[1] : head)
                        .replaceAll("\\*", ""))
                .addColumnConverter("managementIps", it -> IpRangeSet.listAllIps(it, limit), AddHostMsg::setManagementIp);

        extensionTagMappers.forEach((columnName, builder) ->
                form.addColumnConverter(columnName, (it, value) -> {
                    String tag = builder.call(value);
                    if (tag != null) {
                        it.addSystemTag(tag);
                    }
                }));


        if (validator == null) {
            return form.load();
        }
        return form.withValidator(Collections.singletonList(validator)).load();
    }

    @Override
    public Host getHost(HostVO vo) {
        KVMHostVO kvo = dbf.findByUuid(vo.getUuid(), KVMHostVO.class);
        KVMHostContext context = getHostContext(vo.getUuid());
        if (context == null) {
            context = createHostContext(kvo);
        }
        return new KVMHost(kvo, context);
    }

    private List<String> getHostManagedByUs() {
        return getHostManagedByUs(true);
    }

    private List<String> getHostManagedByUs(boolean connectedOnly) {
        int qun = 10000;
        long amount = dbf.count(KVMHostVO.class);
        int times = (int) (amount / qun) + (amount % qun != 0 ? 1 : 0);
        List<String> hostUuids = new ArrayList<String>();
        int start = 0;
        for (int i = 0; i < times; i++) {
            SimpleQuery<KVMHostVO> q = dbf.createQuery(KVMHostVO.class);
            q.select(HostVO_.uuid);
            if (connectedOnly) {
                // disconnected host will be handled by HostManager
                q.add(HostVO_.status, SimpleQuery.Op.EQ, HostStatus.Connected);
            }
            q.setLimit(qun);
            q.setStart(start);
            List<String> lst = q.listValue();
            start += qun;
            for (String huuid : lst) {
                if (!destMaker.isManagedByUs(huuid)) {
                    continue;
                }
                hostUuids.add(huuid);
            }
        }

        return hostUuids;
    }

    @Override
    public HypervisorType getHypervisorType() {
        return hypervisorType;
    }

    @Override
    public HostInventory getHostInventory(HostVO vo) {
        KVMHostVO kvo = vo instanceof KVMHostVO ? (KVMHostVO) vo : dbf.findByUuid(vo.getUuid(), KVMHostVO.class);
        return KVMHostInventory.valueOf(kvo);
    }

    @Override
    public HostInventory getHostInventory(String uuid) {
        KVMHostVO vo = dbf.findByUuid(uuid, KVMHostVO.class);
        return vo == null ? null : KVMHostInventory.valueOf(vo);
    }

    @Override
    public boolean supportGetHostOs() {
        return true;
    }

    @Override
    public HostOperationSystem getHostOS(String uuid) {
        Tuple tuple = Q.New(KVMHostVO.class)
                .select(KVMHostVO_.osDistribution, KVMHostVO_.osRelease, KVMHostVO_.osVersion)
                .eq(KVMHostVO_.uuid, uuid)
                .findTuple();
        return HostOperationSystem.of(tuple.get(0, String.class), tuple.get(1, String.class), tuple.get(2, String.class));
    }

    @Override
    public Map<String, HostOperationSystem> getHostOsMap(Collection<String> hostUuidList) {
        if (CollectionUtils.isEmpty(hostUuidList)) {
            return Collections.emptyMap();
        }

        List<Tuple> tuples = Q.New(KVMHostVO.class)
                .select(KVMHostVO_.osDistribution, KVMHostVO_.osRelease, KVMHostVO_.osVersion, KVMHostVO_.uuid)
                .in(KVMHostVO_.uuid, hostUuidList)
                .listTuple();
        return tuples.stream().collect(Collectors.toMap(
                tuple -> tuple.get(3, String.class),
                tuple -> HostOperationSystem.of(
                        tuple.get(0, String.class), tuple.get(1, String.class), tuple.get(2, String.class))));
    }

    @Override
    public ErrorCode checkNewAddedHost(HostVO vo) {
        final HostOperationSystem os = getHostOS(vo.getUuid());
        if (!os.isValid()) {
            return operr(ORG_ZSTACK_KVM_10002, "the operation system[%s] of host[name:%s, ip:%s] is invalid",
                    os, vo.getName(), vo.getManagementIp());
        }

        String otherHostUuid = Q.New(HostVO.class)
                .select(HostVO_.uuid)
                .eq(HostVO_.clusterUuid, vo.getClusterUuid())
                .notEq(HostVO_.uuid, vo.getUuid())
                .notEq(HostVO_.status, HostStatus.Connecting)
                .limit(1)
                .findValue();
        if (otherHostUuid == null) {
            // this the first host in cluster
            return null;
        }

        final HostOperationSystem otherOs = getHostOS(otherHostUuid);
        if (!otherOs.isValid()) {
            // this the first host in cluster
            return null;
        }

        if (os.equals(otherOs)) {
            return null;
        }

        return operr(ORG_ZSTACK_KVM_10003, "cluster[uuid:%s] already has host with os version[%s], but new added host[name:%s ip:%s] has different host os version[%s]",
                vo.getClusterUuid(), otherOs, vo.getName(), vo.getManagementIp(), os);
    }

    protected void populateExtensions() {
        connectExtensions = pluginRgty.getExtensionList(KVMHostConnectExtensionPoint.class);
        for (KVMCompleteNicInformationExtensionPoint ext : pluginRgty.getExtensionList(KVMCompleteNicInformationExtensionPoint.class)) {
            KVMCompleteNicInformationExtensionPoint old = completeNicInfoExtensions.get(ext.getL2NetworkTypeVmNicOn());
            if (old != null) {
                throw new CloudRuntimeException(String.format("duplicate KVMCompleteNicInformationExtensionPoint[%s, %s] for type[%s]",
                        old.getClass().getName(), ext.getClass().getName(), ext.getL2NetworkTypeVmNicOn()));
            }
            completeNicInfoExtensions.put(ext.getL2NetworkTypeVmNicOn(), ext);
        }
        for (KVMAgentHttpTimeoutExtensionPoint ext : pluginRgty.getExtensionList(KVMAgentHttpTimeoutExtensionPoint.class)) {
            Set<String> paths = ext.agentHttpPathsWithShortTimeout();
            if (paths != null) {
                agentHttpPathsWithShortTimeout.addAll(paths);
            }
        }
    }

    public long getAgentHttpShortTimeout(String path) {
        if (agentHttpPathsWithShortTimeout.contains(path)) {
            return TimeUnit.SECONDS.toMillis(KVMGlobalConfig.AGENT_CONNECTIVITY_CHECK_TIMEOUT.value(Long.class));
        }
        return -1;
    }

    public KVMCompleteNicInformationExtensionPoint getCompleteNicInfoExtension(L2NetworkType type) {
        KVMCompleteNicInformationExtensionPoint extp = completeNicInfoExtensions.get(type);
        if (extp == null) {
            throw new IllegalArgumentException(String.format("unable to find KVMCompleteNicInformationExtensionPoint supporting L2NetworkType[%s]", type));
        }
        return extp;
    }

    private void deployAnsibleModule() {
        if (CoreGlobalProperty.UNIT_TEST_ON) {
            return;
        }

        featurePluginAgentDeployer.deployModule(() ->
                asf.deployModule(KVMConstant.ANSIBLE_MODULE_PATH, KVMConstant.ANSIBLE_PLAYBOOK_NAME));
        KVMGlobalConfig.LIBVIRT_TLS_ENABLED.installUpdateExtension((oldConfig, newConfig) ->
                KVMHostUtils.syncLibvirtListenerTemplate());
        KVMHostUtils.syncLibvirtListenerTemplate();
    }

    void physicalCpuStatusAlarmEvent(HostPhysicalDeviceStatusAlarmEventCmd cmd) {
        HostCanonicalEvents.HostPhysicalCpuStatusAbnormalData cdata = new HostCanonicalEvents.HostPhysicalCpuStatusAbnormalData();
        cdata.setCpuName(cmd.getAdditionalProperties().get(KVMConstant.CPU_NAME).toString());
        cdata.setHostUuid(cmd.getHost());
        cdata.setStatus(cmd.getAdditionalProperties().get(KVMConstant.PHYSICAL_DEVICE_STATUS_NAME).toString());
        evf.fire(HostCanonicalEvents.HOST_PHYSICAL_CPU_STATUS_ABNORMAL, cdata);
    }

    void physicalMemoryStatusAlarmEvent(HostPhysicalDeviceStatusAlarmEventCmd cmd) {
        HostCanonicalEvents.HostPhysicalMemoryStatusAbnormalData cdata = new HostCanonicalEvents.HostPhysicalMemoryStatusAbnormalData();
        cdata.setHostUuid(cmd.getHost());
        cdata.setLocator(cmd.getAdditionalProperties().get(KVMConstant.MEMORY_LOCATOR_NAME).toString());
        cdata.setStatus(cmd.getAdditionalProperties().get(KVMConstant.PHYSICAL_DEVICE_STATUS_NAME).toString());
        evf.fire(HostCanonicalEvents.HOST_PHYSICAL_MEMORY_STATUS_ABNORMAL, cdata);
    }

    void physicalPowerSupplyStatusAlarmEvent(HostPhysicalDeviceStatusAlarmEventCmd cmd) {
        HostCanonicalEvents.HostPhysicalPowerSupplyStatusAbnormalData cdata = new HostCanonicalEvents.HostPhysicalPowerSupplyStatusAbnormalData();
        cdata.setHostUuid(cmd.getHost());
        cdata.setStatus(cmd.getAdditionalProperties().get(KVMConstant.PHYSICAL_DEVICE_STATUS_NAME).toString());
        cdata.setName(cmd.getAdditionalProperties().get(KVMConstant.DEVICE_NAME).toString());
        evf.fire(HostCanonicalEvents.HOST_PHYSICAL_POWER_SUPPLY_STATUS_ABNORMAL, cdata);
    }

    void physicalFanStatusAlarmEvent(HostPhysicalDeviceStatusAlarmEventCmd cmd) {
        HostCanonicalEvents.HostPhysicalFanStatusAbnormalData cdata = new HostCanonicalEvents.HostPhysicalFanStatusAbnormalData();
        cdata.setHostUuid(cmd.getHost());
        cdata.setFanName(cmd.getAdditionalProperties().get(KVMConstant.DEVICE_NAME).toString());
        cdata.setStatus(cmd.getAdditionalProperties().get(KVMConstant.PHYSICAL_DEVICE_STATUS_NAME).toString());
        evf.fire(HostCanonicalEvents.HOST_PHYSICAL_FAN_STATUS_ABNORMAL, cdata);
    }

    void physicalDiskStatusAlarmEvent(HostPhysicalDeviceStatusAlarmEventCmd cmd) {
        HostCanonicalEvents.HostPhysicalDiskStatusAbnormalData cdata = new HostCanonicalEvents.HostPhysicalDiskStatusAbnormalData();
        cdata.setHostUuid(cmd.getHost());
        cdata.setSerialNumber(cmd.getAdditionalProperties().get(KVMConstant.DEVICE_SERIAL_NUMBER).toString());
        cdata.setEnclosureId(cmd.getAdditionalProperties().get(KVMConstant.ENCLOSURE_DEVICE_ID).toString());
        cdata.setSlotNumber(cmd.getAdditionalProperties().get(KVMConstant.SLOT_NUMBER).toString());
        cdata.setStatus(cmd.getAdditionalProperties().get(KVMConstant.DRIVE_STATE).toString());
        evf.fire(HostCanonicalEvents.HOST_PHYSICAL_DISK_STATUS_ABNORMAL, cdata);
    }

    void physicalRaidStatusAlarmEvent(HostPhysicalDeviceStatusAlarmEventCmd cmd) {
        HostCanonicalEvents.HostPhysicalRaidStatusAbnormalData cdata = new HostCanonicalEvents.HostPhysicalRaidStatusAbnormalData();
        cdata.setHostUuid(cmd.getHost());
        cdata.setStatus(cmd.getAdditionalProperties().get(KVMConstant.PHYSICAL_DEVICE_STATUS_NAME).toString());
        cdata.setTargetId(cmd.getAdditionalProperties().get(KVMConstant.TARGET_ID).toString());
        evf.fire(HostCanonicalEvents.HOST_PHYSICAL_RAID_STATUS_ABNORMAL, cdata);
    }

    void physicalVolumeStateAlarmEvent(HostPhysicalDeviceStatusAlarmEventCmd cmd) {
        HostCanonicalEvents.HostPhysicalVolumeStateAbnormalData cdata = new HostCanonicalEvents.HostPhysicalVolumeStateAbnormalData();
        cdata.setHostUuid(cmd.getHost());
        cdata.setState(cmd.getAdditionalProperties().get(KVMConstant.PHYSICAL_DEVICE_STATE_NAME).toString());
        cdata.setDiskUuids(cmd.getAdditionalProperties().get(KVMConstant.PHYSICAL_DEVICE_DISK_UUIDS).toString());
        cdata.setDiskName(cmd.getAdditionalProperties().get(KVMConstant.DEVICE_NAME).toString());
        cdata.setVgName(cmd.getAdditionalProperties().get(KVMConstant.VOLUME_GROUP_NAME).toString());
        evf.fire(HostCanonicalEvents.HOST_PHYSICAL_VOLUME_STATE_ABNORMAL, cdata);
    }

    private long agentMemoryHardLimit(KvmAgentMemory policy) {
        return policy != null ? policy.hardLimitBytes : gcf.getConfigValue(KVMGlobalConfig.CATEGORY,
                KVMGlobalConfig.KVMAGENT_PHYSICAL_MEMORY_USAGE_HARD_LIMIT.getName(), Long.class);
    }

    void fillAgentMemoryLimits(PingCmd cmd) {
        KvmAgentMemory policy = declaredDefaults.kvmAgentMemory();
        cmd.kvmagentPhysicalMemoryUsageAlarmThreshold = policy != null ? policy.alarmBytes :
                gcf.getConfigValue(KVMGlobalConfig.CATEGORY,
                        KVMGlobalConfig.KVMAGENT_PHYSICAL_MEMORY_USAGE_ALARM_THRESHOLD.getName(), Long.class);
        cmd.kvmagentPhysicalMemoryUsageHardLimit = agentMemoryHardLimit(policy);
    }

    private void processKvmagentPhysicalMemUsageAbnormal(HostProcessPhysicalMemoryUsageAlarmCmd cmd) {
        if (cmd.getMemoryUsage() <= agentMemoryHardLimit(declaredDefaults.kvmAgentMemory())) {
            return;
        }

        logger.debug("The zstack-kvmagent service has exceeded the hard limit for physical memory usage, " +
                "and we will try restart it later");
        kvmagentRestarts.put(cmd.getHostUuid(), cmd);
        restartKvmagent(cmd, 1);
    }

    private void restartKvmagent(HostProcessPhysicalMemoryUsageAlarmCmd report, int attempt) {
        RestartKvmAgentMsg restartKvmAgentMsg = new RestartKvmAgentMsg();
        restartKvmAgentMsg.setHostUuid(report.getHostUuid());
        bus.makeTargetServiceIdByResourceUuid(restartKvmAgentMsg, HostConstant.SERVICE_ID, restartKvmAgentMsg.getHostUuid());
        bus.send(restartKvmAgentMsg, new CloudBusCallBack(null) {
            @Override
            public void run(MessageReply reply) {
                if (!reply.isSuccess() && ORG_ZSTACK_KVM_10016.equals(reply.getError().getGlobalErrorCode())) {
                    restartKvmagentLater(report, attempt, "tasks are running on the host");
                } else {
                    kvmagentRestarts.remove(report.getHostUuid(), report);
                }
            }
        });
    }

    private void restartKvmagentLater(HostProcessPhysicalMemoryUsageAlarmCmd report, int attempt, String reason) {
        if (attempt < RESTART_KVMAGENT_TRIES) {
            thdf.submitTimeoutTask(() -> restartKvmagentAgain(report, attempt + 1),
                    TimeUnit.SECONDS, RESTART_KVMAGENT_INTERVAL_IN_SEC);
            return;
        }

        kvmagentRestarts.remove(report.getHostUuid(), report);
        logger.warn(String.format("give up restarting the zstack-kvmagent service on host[uuid:%s] after %s tries, " +
                "it stays over the hard limit for physical memory usage: %s", report.getHostUuid(), attempt, reason));
    }

    private void restartKvmagentAgain(HostProcessPhysicalMemoryUsageAlarmCmd report, int attempt) {
        String hostUuid = report.getHostUuid();
        KVMHostVO host = dbf.findByUuid(hostUuid, KVMHostVO.class);
        // the report is no longer there when the host was connected again or the agent reported anew; a connect that
        // another management node makes would not be noticed here
        if (host == null || kvmagentRestarts.get(hostUuid) != report || !destMaker.isManagedByUs(hostUuid)) {
            kvmagentRestarts.remove(hostUuid, report);
            return;
        }

        PingCmd cmd = new PingCmd();
        cmd.hostUuid = hostUuid;
        fillAgentMemoryLimits(cmd);
        restf.asyncJsonPost(createHostContext(host).buildUrl(KVMConstant.KVM_PING_PATH), cmd, new JsonAsyncRESTCallback<PingResponse>(null) {
            @Override
            public void success(PingResponse rsp) {
                // another agent process, it does not know its host before it is connected
                if (!hostUuid.equals(rsp.getHostUuid())) {
                    kvmagentRestarts.remove(hostUuid, report);
                    return;
                }
                restartKvmagent(report, attempt);
            }

            @Override
            public void fail(ErrorCode err) {
                restartKvmagentLater(report, attempt, "the agent does not answer");
            }

            @Override
            public Class<PingResponse> getReturnClass() {
                return PingResponse.class;
            }
        }, TimeUnit.SECONDS, HostGlobalConfig.PING_HOST_TIMEOUT.value(Long.class));
    }

    @Override
    public void afterHostConnected(HostInventory host) {
        kvmagentRestarts.remove(host.getUuid());
    }

    private void initLibvirtTlsCA() {
        if (CoreGlobalProperty.UNIT_TEST_ON) {
            return;
        }

        try {
            ShellUtils.run(String.format("mkdir -p %s", CA_DIR));
            ShellUtils.run("chown -R zstack:zstack /var/lib/zstack/pki");

            File caFile = new File(CA_DIR + "/cacert.pem");
            File keyFile = new File(CA_DIR + "/cakey.pem");

            // Local CA missing — generate with openssl
            // NOTE: ShellUtils.run() prepends sudo only to the first command in &&-chains,
            // so each command must be a separate call.
            if (!caFile.exists() || !keyFile.exists()) {
                ShellUtils.run(String.format(
                        "openssl genrsa -out %s/cakey.pem 4096", CA_DIR));
                ShellUtils.run(String.format(
                        "openssl req -new -x509 -days 3650 -key %s/cakey.pem " +
                        "-out %s/cacert.pem -subj '/O=ZStack/CN=ZStack Libvirt CA'",
                        CA_DIR, CA_DIR));
                ShellUtils.run(String.format("chown zstack:zstack %s/cakey.pem %s/cacert.pem",
                        CA_DIR, CA_DIR));
                ShellUtils.run(String.format("chmod 600 %s/cakey.pem", CA_DIR));
                ShellUtils.run(String.format("chmod 644 %s/cacert.pem", CA_DIR));
            }

            String ca = FileUtils.readFileToString(caFile).trim();
            String key = FileUtils.readFileToString(keyFile).trim();

            // createIfAbsent: DB has no record → write; DB has record → return DB value
            JsonLabelInventory caInv = new JsonLabel().createIfAbsent(LIBVIRT_TLS_CA_KEY, ca);
            JsonLabelInventory keyInv = new JsonLabel().createIfAbsent(LIBVIRT_TLS_PRIVATE_KEY, key);

            // Use DB as source of truth — overwrite local files (HA: MN2 uses MN1's CA from DB)
            FileUtils.writeStringToFile(caFile, caInv.getLabelValue());
            FileUtils.writeStringToFile(keyFile, keyInv.getLabelValue());
            ShellUtils.run(String.format("chmod 600 %s/cakey.pem", CA_DIR));
            ShellUtils.run(String.format("chmod 644 %s/cacert.pem", CA_DIR));

            logger.info("Libvirt TLS CA initialized and persisted to database");
        } catch (Exception e) {
            logger.warn("Failed to initialize libvirt TLS CA", e);
        }
    }

    // the test asked before a host call's reply is copied for its masker: the agent's reply marks fields, its
    // SENSITIVE_FIELDS neither missing nor in the agent's own form (the console screenshot's and the host files'
    // replies carry one of that form, which marks nothing for the management node)
    static boolean hasReplyMark(Object response) {
        return response instanceof Map
                && LogSafeGson.isReplyMark(((Map<?, ?>) response).get(LogSafeGson.SENSITIVE_FIELDS));
    }

    // the bus logs print the agent's reply in a host call's reply with the fields it names in SENSITIVE_FIELDS
    // masked; registered once at start, on the two platform reply classes (no API answers with either), each asking
    // hasReplyMark before any copy
    static void addHostCallReplyMaskers() {
        Consumer<JsonObject> maskResponse = reply -> {
            JsonElement response = reply.get("response");
            if (response != null && response.isJsonObject()) {
                LogSafeGson.maskMarkedReply(response.getAsJsonObject());
            }
        };
        LogSafeGson.addMessageMasker(KVMHostAsyncHttpCallReply.class, r -> hasReplyMark(r.getResponse()), maskResponse);
        LogSafeGson.addMessageMasker(KVMHostSyncHttpCallReply.class, r -> hasReplyMark(r.getResponse()), maskResponse);
    }

    @Override
    public boolean start() {
        addHostCallReplyMaskers();
        initLibvirtTlsCA();
        deployAnsibleModule();
        populateExtensions();
        configKVMDeviceType();

        if (KVMGlobalConfig.ENABLE_HOST_TCP_CONNECTION_CHECK.value(Boolean.class)) {
            try {
                startTcpServer();
                startTcpChannelTimeoutChecker();
            } catch (IOException e) {
                throw new CloudRuntimeException("Failed to start tcp server on management node");
            }
        }

        maxDataVolumeNum = KVMGlobalConfig.MAX_DATA_VOLUME_NUM.value(int.class);
        KVMGlobalConfig.MAX_DATA_VOLUME_NUM.installUpdateExtension(new GlobalConfigUpdateExtensionPoint() {
            @Override
            public void updateGlobalConfig(GlobalConfig oldConfig, GlobalConfig newConfig) {
                maxDataVolumeNum = newConfig.value(int.class);
            }
        });
        KVMGlobalConfig.RESERVED_MEMORY_CAPACITY.installValidateExtension(new GlobalConfigValidatorExtensionPoint() {
            @Override
            public void validateGlobalConfig(String category, String name, String oldValue, String value) throws GlobalConfigException {
                if (!SizeUtils.isSizeString(value)) {
                    throw new GlobalConfigException(String.format("%s only allows a size string." +
                                    " A size string is a number with suffix 'T/t/G/g/M/m/K/k/B/b' or without suffix, but got %s",
                            KVMGlobalConfig.RESERVED_MEMORY_CAPACITY.getCanonicalName(), value));
                }
            }
        });
        KVMGlobalConfig.RESERVED_MEMORY_CAPACITY.installValidateExtension(new GlobalConfigValidatorExtensionPoint() {
            @Override
            public void validateGlobalConfig(String category, String name, String oldValue, String value) throws GlobalConfigException {
                long valueLong = SizeUtils.sizeStringToBytes(value);
                long _1t = SizeUtils.sizeStringToBytes("1T");
                if (valueLong > _1t || valueLong < 0) {
                    throw new GlobalConfigException(String.format("Value %s  cannot be greater than the 1TB" + " but got %s",
                            KVMGlobalConfig.RESERVED_MEMORY_CAPACITY.getCanonicalName(), value));
                }
            }
        });
        ResourceConfig resourceConfig = rcf.getResourceConfig(KVMGlobalConfig.VM_CPU_HYPERVISOR_FEATURE.getIdentity());
        resourceConfig.installValidatorExtension((resourceUuid, oldValue, newValue) -> {
            if (Boolean.TRUE.toString().equals(newValue)) {
                return;
            }

            ResourceConfig cpuMode = rcf.getResourceConfig(KVMGlobalConfig.NESTED_VIRTUALIZATION.getIdentity());
            if (CPU_MODE_NONE.equals(cpuMode.getResourceConfigValue(resourceUuid, String.class))) {
                throw new GlobalConfigException("Can not disable cpu hypervisor feature with vm.cpuMode none");
            }
        });

        resourceConfig = rcf.getResourceConfig(KVMGlobalConfig.NESTED_VIRTUALIZATION.getIdentity());
        resourceConfig.installValidatorExtension((resourceUuid, oldValue, newValue) -> {
            if (oldValue.equals(newValue)) {
                return;
            }

            VmInstanceState vmState = Q.New(VmInstanceVO.class).select(VmInstanceVO_.state)
                    .eq(VmInstanceVO_.uuid, resourceUuid)
                    .findValue();
            if (vmState != null
                    && vmState != VmInstanceState.Starting  // some configs are set while vm is starting
                    && vmState != VmInstanceState.Recovering
                    && !VmInstanceState.offlineStates.contains(vmState)) {
                throw new GlobalConfigException("Can not change vm.cpuMode while VM is living.");
            }
        });

        resourceConfig = rcf.getResourceConfig(KVMGlobalConfig.VM_CPU_HARDWARE_VIRTUALIZATION.getIdentity());
        resourceConfig.installValidatorExtension((resourceUuid, oldValue, newValue) -> {
            Boolean isWindowsVm = KVMHostUtils.isWindowsVmByUuid(resourceUuid);
            if (isWindowsVm == null || isWindowsVm) {
                return;
            }

            throw new GlobalConfigException(String.format("ResourceConfig [category:%s, name:%s] only supports Windows VM, but vm[uuid:%s] is not Windows",
                    KVMGlobalConfig.CATEGORY, KVMGlobalConfig.VM_CPU_HARDWARE_VIRTUALIZATION.getName(), resourceUuid));
        });

        restf.registerSyncHttpCallHandler(KVMConstant.KVM_RECONNECT_ME, ReconnectMeCmd.class, new SyncHttpCallHandler<ReconnectMeCmd>() {
            @Override
            public String handleSyncHttpCall(ReconnectMeCmd cmd) {
                logger.debug(String.format("the kvm host[uuid:%s] asks the management server to reconnect it for %s", cmd.hostUuid, cmd.reason));
                ReconnectHostMsg msg = new ReconnectHostMsg();
                msg.setHostUuid(cmd.hostUuid);
                bus.makeTargetServiceIdByResourceUuid(msg, HostConstant.SERVICE_ID, cmd.hostUuid);
                bus.send(msg);
                return null;
            }
        });
        restf.registerSyncHttpCallHandler(KVMConstant.KVM_TRANSMIT_VM_OPERATION_TO_MN, TransmitVmOperationToMnCmd.class, new SyncHttpCallHandler<TransmitVmOperationToMnCmd>() {
            @Override
            public String handleSyncHttpCall(TransmitVmOperationToMnCmd cmd) {
                logger.debug(String.format("handle vm operation [uuid:%s, operation:%s] transmitted by kvmagent", cmd.uuid, cmd.operation));
                switch (cmd.operation) {
                    case "start":
                        StartVmInstanceMsg smsg = new StartVmInstanceMsg();
                        smsg.setVmInstanceUuid(cmd.uuid);
                        bus.makeTargetServiceIdByResourceUuid(smsg, VmInstanceConstant.SERVICE_ID, cmd.uuid);
                        bus.send(smsg);
                        break;
                    case "stop":
                        StopVmInstanceMsg xmsg = new StopVmInstanceMsg();
                        xmsg.setVmInstanceUuid(cmd.uuid);
                        bus.makeTargetServiceIdByResourceUuid(xmsg, VmInstanceConstant.SERVICE_ID, cmd.uuid);
                        bus.send(xmsg);
                        break;
                    case "reboot":
                        RebootVmInstanceMsg rmsg = new RebootVmInstanceMsg();
                        rmsg.setVmInstanceUuid(cmd.uuid);
                        bus.makeTargetServiceIdByResourceUuid(rmsg, VmInstanceConstant.SERVICE_ID, cmd.uuid);
                        bus.send(rmsg);
                        break;
                    default:
                        logger.warn(String.format("vm operation %s transmitted by kvmagent is not supported", cmd.operation));
                }
                return null;
            }
        });

        restf.registerSyncHttpCallHandler(KVMConstant.KVM_REPORT_VM_REBOOT_EVENT, ReportVmRebootEventCmd.class, cmd -> {
            evf.fire(VmCanonicalEvents.VM_LIBVIRT_REPORT_REBOOT, cmd.vmUuid);

            return null;
        });

        restf.registerSyncHttpCallHandler(KVMConstant.KVM_REPORT_VM_SHUTDOWN_EVENT, ReportVmShutdownEventCmd.class, cmd -> {
            if (cmd.vmUuid == null || !Q.New(VmInstanceVO.class)
                    .eq(VmInstanceVO_.uuid, cmd.vmUuid)
                    .isExists()) {
                logger.debug(String.format("vm[uuid:%s] not found, skip report vm shutdown event", cmd.vmUuid));
            }

            if (pingTask.isVmDoNotNeedToTrace(cmd.vmUuid)) {
                logger.debug(String.format("vm[uuid:%s] is not in the list of vm that need to be traced, skip report vm shutdown event", cmd.vmUuid));
                return null;
            }

            KvmReportVmShutdownEventMsg msg = new KvmReportVmShutdownEventMsg();
            msg.setVmInstanceUuid(cmd.vmUuid);
            bus.makeTargetServiceIdByResourceUuid(msg, VmInstanceConstant.SERVICE_ID, cmd.vmUuid);
            bus.send(msg);
            return null;
        });

        restf.registerSyncHttpCallHandler(KVMConstant.KVM_REPORT_VM_SHUTDOWN_FROM_GUEST_EVENT, ReportVmShutdownEventCmd.class, cmd -> {
            KvmReportVmShutdownFromGuestEventMsg msg = new KvmReportVmShutdownFromGuestEventMsg();
            msg.setVmInstanceUuid(cmd.vmUuid);
            bus.makeTargetServiceIdByResourceUuid(msg, VmInstanceConstant.SERVICE_ID, cmd.vmUuid);
            bus.send(msg);
            return null;
        });

        restf.registerSyncHttpCallHandler(KVMConstant.KVM_REPORT_VM_START_EVENT, ReportVmStartEventCmd.class, cmd -> {
            evf.fire(VmCanonicalEvents.VM_LIBVIRT_REPORT_START, cmd.vmUuid);
            return null;
        });

        restf.registerSyncHttpCallHandler(KVMConstant.KVM_REPORT_VM_CRASH_EVENT, ReportVmCrashEventCmd.class, cmd -> {
            if (!CrashStrategy.valueOf(rcf.getResourceConfigValue(VmGlobalConfig.VM_CRASH_STRATEGY, cmd.vmUuid, String.class)).isCrashStrategyEnable()) {
                return null;
            }
            VmCanonicalEvents.VmCrashReportData cData = new VmCanonicalEvents.VmCrashReportData();
            cData.setVmUuid(cmd.vmUuid);
            cData.setReason(operr(ORG_ZSTACK_KVM_10004, "vm[uuid:%s] crashes due to kernel error", cmd.vmUuid));
            evf.fire(VmCanonicalEvents.VM_LIBVIRT_REPORT_CRASH, cData);
            return null;
        });

        restf.registerSyncHttpCallHandler(KVMConstant.KVM_REPORT_HOST_STOP_EVENT, ReportHostStopEventCmd.class, cmd -> {
            if (StringUtils.isEmpty(cmd.hostUuid)) {
                return null;
            }

            ChangeHostStatusMsg cmsg = new ChangeHostStatusMsg();
            cmsg.setUuid(cmd.hostUuid);
            cmsg.setStatusEvent(HostStatusEvent.disconnected.toString());
            bus.makeTargetServiceIdByResourceUuid(cmsg, HostConstant.SERVICE_ID, cmsg.getHostUuid());
            bus.send(cmsg);
            return null;
        });

        restf.registerSyncHttpCallHandler(KVMConstant.KVM_REPORT_VM_HOST_FILE_CHANGED, ReportVmHostFileChangedCmd.class, cmd -> {
            VmCanonicalEvents.VmHostFileChangedData data = new VmCanonicalEvents.VmHostFileChangedData();
            data.setHostUuid(cmd.hostUuid);
            data.setVmUuid(cmd.vmUuid);
            data.setTypes(cmd.types);
            evf.fire(VmCanonicalEvents.VM_HOST_FILE_CHANGED_PATH, data);
            return null;
        });

        restf.registerSyncHttpCallHandler(KVMConstant.KVM_HOST_PHYSICAL_NIC_ALARM_EVENT, KVMAgentCommands.PhysicalNicAlarmEventCmd.class, cmd -> {
            if (!isNeedAlarmNic(cmd.host, cmd.nic, cmd.bond)) {
                return null;
            }
            HostCanonicalEvents.HostPhysicalNicStatusData cData = new HostCanonicalEvents.HostPhysicalNicStatusData();
            cData.setHostUuid(cmd.host);
            cData.setInterfaceName(cmd.nic);
            cData.setFromBond(cmd.bond);
            cData.setIpAddress(cmd.ip);
            cData.setInterfaceStatus(cmd.status);
            if("up".equalsIgnoreCase(cmd.status.replaceAll("\\s*", ""))){
                evf.fire(HostCanonicalEvents.HOST_PHYSICAL_NIC_STATUS_UP, cData);
            } else {
                evf.fire(HostCanonicalEvents.HOST_PHYSICAL_NIC_STATUS_DOWN, cData);
            }
            return null;
        });



        restf.registerSyncHttpCallHandler(KVMConstant.HOST_PHYSICAL_HARD_STATUS_ALARM_EVENT, HostPhysicalDeviceStatusAlarmEventCmd.class, cmd -> {
            switch (HostHardware.fromString(cmd.getType())) {
                case CPU:
                    physicalCpuStatusAlarmEvent(cmd);
                    break;
                case MEMORY:
                    physicalMemoryStatusAlarmEvent(cmd);
                    break;
                case GPU:
                    for (KvmHardwareStatusHandlerExtensionPoint ext : pluginRgty.getExtensionList(KvmHardwareStatusHandlerExtensionPoint.class)) {
                        ext.handleKvmHardwareStatus(HostHardware.GPU, cmd);
                    }
                    break;
                case GPU_XID:
                    for (KvmHardwareStatusHandlerExtensionPoint ext : pluginRgty.getExtensionList(KvmHardwareStatusHandlerExtensionPoint.class)) {
                        ext.handleKvmHardwareStatus(HostHardware.GPU_XID, cmd);
                    }
                    break;
                case POWERSUPPLY:
                    physicalPowerSupplyStatusAlarmEvent(cmd);
                    break;
                case FAN:
                    physicalFanStatusAlarmEvent(cmd);
                    break;
                case DISK:
                    physicalDiskStatusAlarmEvent(cmd);
                    break;
                case RAID:
                    physicalRaidStatusAlarmEvent(cmd);
                    break;
                case PHYSICAL_VOLUME:
                    physicalVolumeStateAlarmEvent(cmd);
                    break;

                default:
                    logger.debug(String.format("unknown physical device type[%s] in host[uuid:%s]", cmd.getType(), cmd.getHost()));

            }
            return null;
        });

        restf.registerSyncHttpCallHandler(KVMConstant.HOST_VM_EVENT_ALARM, KVMAgentCommands.VmEventAlarmCmd.class, cmd -> {
            for (VmEventAlarmHandlerExtensionPoint ext : pluginRgty.getExtensionList(VmEventAlarmHandlerExtensionPoint.class)) {
                ext.handleVmEventAlarm(cmd);
            }
            return null;
        });

        restf.registerSyncHttpCallHandler(KVMConstant.HOST_PROCESS_PHYSICAL_MEMORY_USAGE_ALARM_PATH, HostProcessPhysicalMemoryUsageAlarmCmd.class, cmd -> {
            HostCanonicalEvents.HostProcessPhysicalMemoryUsageAlarmData data = new HostCanonicalEvents.HostProcessPhysicalMemoryUsageAlarmData();
            data.setHostUuid(cmd.getHostUuid());
            data.setPid(cmd.getPid());
            data.setMemoryUsage(String.format("%s MB", cmd.getMemoryUsage() / 1048576));
            data.setProcessName(cmd.getProcessName());
            evf.fire(HostCanonicalEvents.HOST_PROCESS_PHYSICAL_MEMORY_USAGE_ABNORMAL, data);

            switch (data.getProcessName()) {
                case "zstack-kvmagent":
                    processKvmagentPhysicalMemUsageAbnormal(cmd);
                    break;
                default:
                    logger.debug(String.format("unknown process name[%s] in host[uuid:%s]", cmd.getProcessName(), cmd.getHostUuid()));
            }

            return null;
        });

        restf.registerSyncHttpCallHandler(KVMConstant.HOST_KVMAGENT_STATUS_PATH, HostKvmagentStatusCmd.class, cmd -> {
            if ("busy".equals(cmd.getStatus())) {
                HostCanonicalEvents.HostPingSkipData data = new HostCanonicalEvents.HostPingSkipData();
                data.setHostUuid(cmd.getHostUuid());
                // this will skip host ping sometime if kvmagent busy
                data.setSkipTimeInSec(skipHostPingTimeWhenKvmagentBusy * (int)(cmd.getMemoryUsage() / SizeUnit.GIGABYTE.toByte(4) + 1));
                evf.fire(HostCanonicalEvents.HOST_PING_SKIP, data);
            } else if ("available".equals(cmd.getStatus())) {
                HostCanonicalEvents.HostPingSkipData data = new HostCanonicalEvents.HostPingSkipData();
                data.setHostUuid(cmd.getHostUuid());
                evf.fire(HostCanonicalEvents.HOST_PING_CANCEL_SKIP, data);
            } else {
                logger.debug("unknown kvmagent status: " + cmd.getStatus());
            }
            return null;
        });

            restf.registerSyncHttpCallHandler(KVMConstant.HOST_PHYSICAL_DISK_INSERT_ALARM_EVENT, HostPhysicalDiskInsertAlarmEventCmd.class, cmd -> {
            HostCanonicalEvents.HostPhysicalDiskData cdata = new HostCanonicalEvents.HostPhysicalDiskData();
            cdata.setHostUuid(cmd.host);
            cdata.setSerialNumber(cmd.additionalProperties.get(KVMConstant.DEVICE_SERIAL_NUMBER).toString());
            cdata.setEnclosureId(cmd.additionalProperties.get(KVMConstant.ENCLOSURE_DEVICE_ID).toString());
            cdata.setSlotNumber(cmd.additionalProperties.get(KVMConstant.SLOT_NUMBER).toString());
            evf.fire(HostCanonicalEvents.HOST_PHYSICAL_DISK_INSERT_TRIGGERED, cdata);
            return null;
        });

        restf.registerSyncHttpCallHandler(KVMConstant.HOST_PHYSICAL_DISK_REMOVE_ALARM_EVENT, HostPhysicalDiskRemoveAlarmEventCmd.class, cmd -> {
            HostCanonicalEvents.HostPhysicalDiskData cdata = new HostCanonicalEvents.HostPhysicalDiskData();
            cdata.setHostUuid(cmd.host);
            cdata.setSerialNumber(cmd.additionalProperties.get(KVMConstant.DEVICE_SERIAL_NUMBER).toString());
            cdata.setEnclosureId(cmd.additionalProperties.get(KVMConstant.ENCLOSURE_DEVICE_ID).toString());
            cdata.setSlotNumber(cmd.additionalProperties.get(KVMConstant.SLOT_NUMBER).toString());
            evf.fire(HostCanonicalEvents.HOST_PHYSICAL_DISK_REMOVE_TRIGGERED, cdata);
            return null;
        });

        restf.registerSyncHttpCallHandler(KVMConstant.HOST_PHYSICAL_MEMORY_ECC_ERROR_ALARM_EVENT, PhysicalMemoryEccErrorAlarmEventCmd.class, cmd -> {
            HostCanonicalEvents.HostPhysicalMemoryEccErrorData cdata = new HostCanonicalEvents.HostPhysicalMemoryEccErrorData();
            cdata.setDetail(operr(ORG_ZSTACK_KVM_10005, "host[uuid: %s] memory ecc triggered, detail: %s", cmd.host, cmd.detail));
            cdata.setHostUuid(cmd.host);
            evf.fire(HostCanonicalEvents.HOST_PHYSICAL_MEMORY_ECC_ERROR_TRIGGERED, cdata);
            return null;
        });

        KVMSystemTags.CHECK_CLUSTER_CPU_MODEL.installValidator(((resourceUuid, resourceType, systemTag) -> {
            String check = KVMSystemTags.CHECK_CLUSTER_CPU_MODEL.getTokenByTag(systemTag, KVMSystemTags.CHECK_CLUSTER_CPU_MODEL_TOKEN);

            if (!Boolean.parseBoolean(check)) {
                return;
            }

            Map<String, String> hostModelMap = getHostsWithDiffModel(resourceUuid);

            if (hostModelMap.isEmpty()) {
                return;
            }

            if (hostModelMap.values().stream().distinct().count() != 1) {
                StringBuilder str = new StringBuilder();
                for (Map.Entry<String, String> entry : hostModelMap.entrySet()) {
                    str.append(String.format("host[uuid:%s]'s cpu model is %s ;\n", entry.getKey(), entry.getValue()));
                }

                throw new OperationFailureException(operr(ORG_ZSTACK_KVM_10006, "there are still hosts not have the same cpu model, details: %s", str.toString()));
            }
        }));

        KVMSystemTags.VM_PREDEFINED_PCI_BRIDGE_NUM.installValidator(((resourceUuid, resourceType, systemTag) -> {
            String check = KVMSystemTags.VM_PREDEFINED_PCI_BRIDGE_NUM.getTokenByTag(systemTag, KVMSystemTags.VM_PREDEFINED_PCI_BRIDGE_NUM_TOKEN);
            int num;
            try {
                num = Integer.parseInt(check);
            } catch (Exception e) {
                throw new ApiMessageInterceptionException(argerr(ORG_ZSTACK_KVM_10007, "%s must be a number", KVMSystemTags.VM_PREDEFINED_PCI_BRIDGE_NUM_TOKEN));
            }

            if (num <= 0 || num > 31) {
                throw new ApiMessageInterceptionException(argerr(ORG_ZSTACK_KVM_10008, "pci bridge need a value greater than 0 and lower than 32", KVMSystemTags.VM_PREDEFINED_PCI_BRIDGE_NUM_TOKEN));
            }
        }));

        KVMGlobalConfig.ENABLE_HOST_TCP_CONNECTION_CHECK.installUpdateExtension((oldConfig, newConfig) -> {
            if (newConfig.value(Boolean.class)) {
                try {
                    startTcpServer();
                    startTcpChannelTimeoutChecker();
                } catch (IOException e) {
                    logger.debug(String.format("Failed to start tcp server, because %s", e));
                }
            } else {
                checkSocketChannelTimeoutThread.cancel(true);
            }
        });

        KVMSystemTags.VOLUME_VIRTIO_SCSI.installLifeCycleListener(new SystemTagLifeCycleListener() {
            @Override
            public void tagCreated(SystemTagInventory tag) {
                cleanDeviceAddress(tag);
            }

            @Override
            public void tagDeleted(SystemTagInventory tag) {
                cleanDeviceAddress(tag);
            }

            @Override
            public void tagUpdated(SystemTagInventory old, SystemTagInventory newTag) {

            }
        });

        KVMSystemTags.VOLUME_VIRTIO_SCSI.installValidator(new SystemTagValidator() {
            @Override
            public void validateSystemTag(String resourceUuid, Class resourceType, String systemTag) {
                VmInstanceVO vm = SQL.New("select vm from VmInstanceVO vm, VolumeVO volume " +
                        "where vm.uuid = volume.vmInstanceUuid and volume.uuid = :uuid", VmInstanceVO.class)
                        .param("uuid", resourceUuid)
                        .find();

                if (vm != null && (vm.getState() == VmInstanceState.Running || vm.getState() == VmInstanceState.Unknown)) {
                    throw new OperationFailureException(argerr(ORG_ZSTACK_KVM_10009, "vm current state[%s], " +
                            "modify virtioSCSI requires the vm state[%s]", vm.getState(), VmInstanceState.Stopped));
                }

            }
        });

        return true;
    }

    private void cleanDeviceAddress(SystemTagInventory tag) {
        VolumeVO volume = dbf.findByUuid(tag.getResourceUuid(), VolumeVO.class);
        vidm.deleteVmDeviceAddress(volume.getUuid(), volume.getVmInstanceUuid());
    }

    private void configKVMDeviceType() {
        KVMVmDeviceType.New(VolumeVO.class.getSimpleName(), Collections.singletonList("disk"), (inventories, host) -> {
            List tos = new ArrayList();
            for (Object inventory : inventories) {
                tos.add(VolumeTO.valueOf((VolumeInventory) inventory, host));
            }
            return tos;
        });
    }

    private synchronized void startTcpChannelTimeoutChecker() {
        if (checkSocketChannelTimeoutThread != null) {
            checkSocketChannelTimeoutThread.cancel(true);
        }

        checkSocketChannelTimeoutThread = thdf.submitPeriodicTask(new PeriodicTask() {
            @Override
            public TimeUnit getTimeUnit() {
                return TimeUnit.SECONDS;
            }

            @Override
            public long getInterval() {
                return KVMGlobalConfig.HOST_CONNECTION_CHECK_INTERVAL.value(Long.class);
            }

            @Override
            public String getName() {
                return "host-tcp-channel-timeout-checker";
            }

            @Override
            public void run() {
                long currentTime = timeHelper.getCurrentTimeMillis();
                Predicate<Map.Entry<SocketChannel, Long>> isQualified = entry -> isTimeout(entry.getValue(), currentTime);
                socketTimeoutMap.entrySet().stream().filter(isQualified)
                .forEach(entry -> {
                    try {
                        checkHostConnection(entry.getKey());
                    } catch (Exception ignore) {
                        logger.debug("ignore exception for socket timeout check");
                    }
                });

                socketTimeoutMap.entrySet().removeIf(isQualified);
            }

            private boolean isTimeout(Long timeInMap, long currentTime) {
                return timeInMap + 5000 < currentTime;
            }
        });
    }

    @AsyncThread
    private void startTcpServer() throws IOException {
        try (Selector selector = Selector.open(); ServerSocketChannel serverSocket = ServerSocketChannel.open()) {
            serverSocket.bind(makeTcpServerBindAddress(KVMGlobalProperty.TCP_SERVER_PORT));
            serverSocket.configureBlocking(false);
            serverSocket.register(selector, SelectionKey.OP_ACCEPT);
            ByteBuffer buffer = ByteBuffer.allocate(256);

            Integer interval = KVMGlobalConfig.CONNECTION_SERVER_UPDATE_INTERVAL.value(Integer.class);
            while (KVMGlobalConfig.ENABLE_HOST_TCP_CONNECTION_CHECK.value(Boolean.class)) {
                selector.select(interval);
                Set<SelectionKey> selectedKeys = selector.selectedKeys();
                Iterator<SelectionKey> iter = selectedKeys.iterator();
                while (iter.hasNext()) {
                    SelectionKey key = iter.next();

                    if (key.isAcceptable()) {
                        register(selector, serverSocket);
                    }

                    if (key.isReadable()) {
                        tryToRead(buffer, key);
                    }

                    iter.remove();
                }
            }
        }
    }

    private void tryToRead(ByteBuffer buffer, SelectionKey key)
            throws IOException {

        SocketChannel client = (SocketChannel) key.channel();
        int return_code = client.read(buffer);
        if (return_code != -1) {
            socketTimeoutMap.put(client, timeHelper.getCurrentTimeMillis());
            buffer.clear();
            return;
        }

        checkHostConnection(client);
    }

    private void checkHostConnection(SocketChannel client) throws IOException {
        SocketAddress remoteAddress = client.getRemoteAddress();
        logger.debug("Closed socket remote ip is " + remoteAddress);
        client.close();
        socketTimeoutMap.remove(client, timeHelper.getCurrentTimeMillis());

        String managementIp = extractRemoteManagementIp(remoteAddress);
        if (managementIp == null) {
            return;
        }

        String hostUuid = Q.New(HostVO.class)
                .select(HostVO_.uuid)
                .eq(HostVO_.managementIp, managementIp)
                .findValue();

        if (hostUuid == null) {
            return;
        }

        PingHostMsg pingHostMsg = new PingHostMsg();
        pingHostMsg.setHostUuid(hostUuid);
        bus.makeLocalServiceId(pingHostMsg, HostConstant.SERVICE_ID);
        bus.send(pingHostMsg);
    }

    private void register(Selector selector, ServerSocketChannel serverSocket)
            throws IOException {
        SocketChannel client = serverSocket.accept();

        logger.debug("Accepting new client connection from " + client.getRemoteAddress());
        client.setOption(StandardSocketOptions.SO_KEEPALIVE, true);
        client.configureBlocking(false);
        client.register(selector, SelectionKey.OP_READ);

        socketTimeoutMap.put(client, timeHelper.getCurrentTimeMillis());
    }

    static InetSocketAddress makeTcpServerBindAddress(int port) {
        return new InetSocketAddress(port);
    }

    static String extractRemoteManagementIp(SocketAddress remoteAddress) {
        if (!(remoteAddress instanceof InetSocketAddress)) {
            return null;
        }

        InetAddress address = ((InetSocketAddress) remoteAddress).getAddress();
        if (address == null) {
            return null;
        }

        String hostAddress = address.getHostAddress();
        int scopeIndex = hostAddress.indexOf('%');
        if (scopeIndex >= 0) {
            hostAddress = hostAddress.substring(0, scopeIndex);
        }

        return IPv6NetworkUtils.isIpv6Address(hostAddress) ? IPv6NetworkUtils.normalizeIpv6(hostAddress) : hostAddress;
    }

    private Map<String, String> getHostsWithDiffModel(String clusterUuid) {
        List<String> hostUuidsInCluster = Q.New(HostVO.class)
                .select(HostVO_.uuid)
                .eq(HostVO_.clusterUuid, clusterUuid)
                .listValues();
        if (hostUuidsInCluster.isEmpty()) {
            return new HashMap<>();
        }

        Map<String, String> diffMap = new HashMap<>();
        for (String hostUuid : hostUuidsInCluster) {
            String hostCpuModel = KVMSystemTags.CPU_MODEL_NAME.getTokenByResourceUuid(hostUuid, KVMSystemTags.CPU_MODEL_NAME_TOKEN);

            if (hostCpuModel == null) {
                throw new OperationFailureException(operr(ORG_ZSTACK_KVM_10010, "host[uuid:%s] does not have cpu model information, you can reconnect the host to fix it", hostUuid));
            }

            if (diffMap.values().stream().distinct().noneMatch(model -> model.equals(hostCpuModel))) {
                diffMap.put(hostUuid, hostCpuModel);
            }
        }

        return diffMap;
    }

    @Override
    public boolean stop() {
        return true;
    }

    public List<KVMHostConnectExtensionPoint> getConnectExtensions() {
        return connectExtensions;
    }

    public KVMHostContext createHostContext(KVMHostVO vo) {
        UriComponentsBuilder ub = UriComponentsBuilder.newInstance();
        ub.scheme(KVMGlobalProperty.AGENT_URL_SCHEME);
        ub.host(KVMHostUtils.formatHostForUrl(vo.getManagementIp()));
        ub.port(KVMGlobalProperty.AGENT_PORT);
        if (!"".equals(KVMGlobalProperty.AGENT_URL_ROOT_PATH)) {
            ub.path(KVMGlobalProperty.AGENT_URL_ROOT_PATH);
        }
        String baseUrl = ub.build().toUriString();

        KVMHostContext context = new KVMHostContext();
        context.setInventory(KVMHostInventory.valueOf(vo));
        context.setBaseUrl(baseUrl);
        return context;
    }

    public KVMHostContext getHostContext(String hostUuid) {
        KVMHostVO kvo = dbf.findByUuid(hostUuid, KVMHostVO.class);
        return createHostContext(kvo);
    }

    @Override
    public String getHypervisorTypeForMaxDataVolumeNumberExtension() {
        return KVMConstant.KVM_HYPERVISOR_TYPE;
    }

    @Override
    public int getMaxDataVolumeNumber() {
        return maxDataVolumeNum;
    }

    @Override
    @AsyncThread
    public void managementNodeReady() {
        if (CoreGlobalProperty.UNIT_TEST_ON) {
            return;
        }

        List<String> allHostUuids = getHostManagedByUs(false);
        for (String huuid : allHostUuids) {
            upgradeChecker.refreshAgentExpectedVersion(huuid, AnsibleConstant.KVM_AGENT_NAME, dbf.getDbVersion());
        }

        if (UpgradeGlobalConfig.GRAYSCALE_UPGRADE.value(Boolean.class)) {
            logger.debug(String.format("skip connecting kvm hosts on management node ready because grayscale upgrade is enabled, refreshed expected versions for hosts:%s", allHostUuids));
            return;
        }

        // asked first: it answers true only once
        if (!asf.isModuleChanged(KVMConstant.ANSIBLE_PLAYBOOK_NAME) && !featurePluginAgentDeployer.changedSinceLastRun()) {
            return;
        }

        List<String> hostUuids = getHostManagedByUs();
        if (hostUuids.isEmpty()) {
            return;
        }

        // KVM hosts need to deploy new agent
        // connect hosts even if they are ConnectionState is Connected

        logger.debug(String.format("need to connect kvm hosts because kvm agent changed, uuids:%s", hostUuids));

        List<ConnectHostMsg> msgs = new ArrayList<ConnectHostMsg>();
        for (String huuid : hostUuids) {
            ConnectHostMsg msg = new ConnectHostMsg();
            msg.setNewAdd(false);
            msg.setReconnect(true);
            msg.setUuid(huuid);
            bus.makeTargetServiceIdByResourceUuid(msg, HostConstant.SERVICE_ID, huuid);
            msgs.add(msg);
        }

        bus.send(msgs, HostGlobalConfig.HOST_LOAD_PARALLELISM_DEGREE.value(Integer.class), new CloudBusSteppingCallback(null) {
            @Override
            public void run(NeedReplyMessage msg, MessageReply reply) {
                ConnectHostMsg cmsg = (ConnectHostMsg) msg;
                if (reply.isSuccess()) {
                    logger.debug(String.format("successfully to connect kvm host[uuid:%s]", cmsg.getHostUuid()));
                } else if (reply.isCanceled()) {
                    logger.warn(String.format("canceled connect kvm host[uuid:%s], because it connecting now", cmsg.getHostUuid()));
                } else {
                    logger.warn(String.format("failed to connect kvm host[uuid:%s], %s", cmsg.getHostUuid(), reply.getError()));
                }
            }
        });
    }

    @Override
    @MessageSafe
    public void handleMessage(Message msg) {
        if (msg instanceof GetVmSkipTraceSnapshotMsg) {
            pingTask.handle((GetVmSkipTraceSnapshotMsg) msg);
        } else if (msg instanceof APIKvmRunShellMsg) {
            handle((APIKvmRunShellMsg) msg);
        } else {
            bus.dealWithUnknownMessage(msg);
        }
    }

    private void handle(final APIKvmRunShellMsg msg) {
        final APIKvmRunShellEvent evt = new APIKvmRunShellEvent(msg.getId());

        final List<KvmRunShellMsg> kmsgs = CollectionUtils.transformToList(msg.getHostUuids(), new Function<KvmRunShellMsg, String>() {
            @Override
            public KvmRunShellMsg call(String arg) {
                KvmRunShellMsg kmsg = new KvmRunShellMsg();
                kmsg.setHostUuid(arg);
                kmsg.setScript(msg.getScript());
                bus.makeTargetServiceIdByResourceUuid(kmsg, HostConstant.SERVICE_ID, arg);
                return kmsg;
            }
        });

        bus.send(kmsgs, new CloudBusListCallBack(msg) {
            @Override
            public void run(List<MessageReply> replies) {
                for (MessageReply r : replies) {
                    String hostUuid = kmsgs.get(replies.indexOf(r)).getHostUuid();

                    APIKvmRunShellEvent.ShellResult result = new APIKvmRunShellEvent.ShellResult();
                    if (!r.isSuccess()) {
                        result.setErrorCode(r.getError());
                    } else {
                        KvmRunShellReply kr = r.castReply();
                        result.setReturnCode(kr.getReturnCode());
                        result.setStderr(kr.getStderr());
                        result.setStdout(kr.getStdout());
                    }

                    evt.getInventory().put(hostUuid, result);
                }

                bus.publish(evt);
            }
        });
    }

    @Override
    public String getId() {
        return bus.makeLocalServiceId(KVMConstant.SERVICE_ID);
    }

    @Override
    public void validateGuestOsCharacter(GuestOsCharacter.Config config) {
        if (config.getCpuModel() != null) {
            try {
                KVMGlobalConfig.NESTED_VIRTUALIZATION.validate(config.getCpuModel());
            } catch (GlobalConfigException e) {
                throw new CloudRuntimeException(String.format("Invalid cpu model of config %s", JSONObjectUtil.toJsonString(config)));
            }
        }

        if (config.getNicDriver() == null) {
            return;
        }

        if (!vmNicManager.getSupportNicDriverTypes().contains(config.getNicDriver())) {
            throw new CloudRuntimeException(String.format("Invalid nic driver of config %s, valid values are %s", JSONObjectUtil.toJsonString(config), vmNicManager.getSupportNicDriverTypes()));
        }
    }

    private Boolean isNeedAlarmNic(String hostUuid, String nicName, String bondName) {
        boolean inUse = false;
        String interfaceName;
        List<HostNetworkInterfaceServiceType> needAlarmServiceTypeList =
                HostNetworkInterfaceServiceType.fromStrings(KVMGlobalProperty.HOST_NETWORK_NEED_ALARM_INTERFACE_SERVICE);

        if (StringUtils.isEmpty(bondName) || bondName.equals(KVMConstant.KVM_HOST_NETWORK_INTERFACE_DEFAULT)) {
            if (StringUtils.isEmpty(nicName) || nicName.equals(KVMConstant.KVM_HOST_NETWORK_INTERFACE_DEFAULT)) {
                return inUse;
            }
            interfaceName = nicName;
        } else {
            interfaceName = bondName;
        }
        logger.debug(String.format("Checking if alarm is needed for interface: %s on host: %s", interfaceName, hostUuid));
        for (ServiceTypeExtensionPoint ext : pluginRgty.getExtensionList(ServiceTypeExtensionPoint.class)) {
            inUse = ext.checkHostServiceTypeExtensionPoint(hostUuid, interfaceName, needAlarmServiceTypeList);
        }
        if (inUse) {
            return inUse;
        }

        String hostClusterUuid = Q.New(HostVO.class).select(HostVO_.clusterUuid).eq(HostVO_.uuid, hostUuid).findValue();
        List<String> l2Uuids = Q.New(L2NetworkClusterRefVO.class)
                .select(L2NetworkClusterRefVO_.l2NetworkUuid)
                .eq(L2NetworkClusterRefVO_.clusterUuid, hostClusterUuid)
                .listValues();
        if (l2Uuids.isEmpty()) {
            return inUse;
        }
        inUse = Q.New(L2NetworkVO.class).eq(L2NetworkVO_.physicalInterface, interfaceName).in(L2NetworkVO_.uuid, l2Uuids).isExists();

        return inUse;
    }
}
