package org.zstack.kvm.memory;

import org.springframework.beans.factory.annotation.Autowired;
import org.zstack.kvm.memory.MemoryRepository.License;
import org.zstack.kvm.memory.MemoryRepository.Origin;
import org.zstack.kvm.memory.MemoryStandardConfigurationCoordinator.ZramChange;
import org.zstack.core.Platform;
import org.zstack.core.cloudbus.CloudBus;
import org.zstack.core.cloudbus.CloudBusCallBack;
import org.zstack.core.cloudbus.MessageSafe;
import org.zstack.core.cloudbus.ResourceDestinationMaker;
import org.zstack.core.componentloader.PluginRegistry;
import org.zstack.core.config.GlobalConfig;
import org.zstack.resourceconfig.ResourceConfigFacade;
import org.zstack.core.config.GlobalConfigInitExtensionPoint;
import org.zstack.core.config.GlobalConfigVO;
import org.zstack.core.config.GlobalConfigVO_;
import org.zstack.core.db.Q;
import org.zstack.core.defer.Defer;
import org.zstack.core.defer.Deferred;
import org.zstack.core.progress.ProgressReportService;
import org.zstack.core.thread.CancelablePeriodicTask;
import org.zstack.core.thread.Task;
import org.zstack.core.thread.ThreadFacade;
import org.zstack.core.asyncbatch.While;
import org.zstack.header.AbstractService;
import org.zstack.header.core.Completion;
import org.zstack.header.core.ExceptionSafe;
import org.zstack.header.core.WhileDoneCompletion;
import org.zstack.header.errorcode.ErrorCode;
import org.zstack.header.errorcode.ErrorCodeList;
import org.zstack.header.errorcode.ErrorableValue;
import org.zstack.header.host.HostAfterConnectedExtensionPoint;
import org.zstack.header.host.HostConstant;
import org.zstack.header.host.HostInventory;
import org.zstack.header.host.HostVO;
import org.zstack.compute.host.HostSystemTags;
import org.zstack.header.longjob.LongJobConstants;
import org.zstack.header.longjob.LongJobInventory;
import org.zstack.header.longjob.SubmitLongJobMsg;
import org.zstack.header.longjob.SubmitLongJobReply;
import org.zstack.header.managementnode.ManagementNodeReadyExtensionPoint;
import org.zstack.header.managementnode.ManagementNodeChangeListener;
import org.zstack.header.managementnode.ManagementNodeInventory;
import org.zstack.header.message.*;
import org.zstack.header.zql.ASTNode;
import org.zstack.header.zql.MarshalZQLASTTreeExtensionPoint;
import org.zstack.identity.AccountManager;
import org.zstack.kvm.KVMConstant;
import org.zstack.kvm.KVMGlobalConfig;
import org.zstack.kvm.KVMHostAsyncHttpCallMsg;
import org.zstack.longjob.LongJobUtils;
import org.zstack.kvm.KVMHostAsyncHttpCallReply;
import org.zstack.utils.FieldUtils;
import org.zstack.tag.SystemTag;
import org.zstack.tag.SystemTagCreator;
import org.zstack.utils.Utils;
import org.zstack.utils.gson.JSONObjectUtil;
import org.zstack.utils.logging.CLogger;
import org.zstack.zql.ZQLContext;

import java.lang.reflect.Field;
import java.lang.reflect.Modifier;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Consumer;
import java.util.stream.Collectors;

/**
 * Sends each owned Host its desired memory configuration and resends it until
 * the Agent reports the generation applied. Operator operations change the
 * desired configuration and finish when the Host reaches that generation.
 */
public class MemoryOptimizationManager extends AbstractService implements ManagementNodeReadyExtensionPoint,
        ManagementNodeChangeListener, HostAfterConnectedExtensionPoint, GlobalConfigInitExtensionPoint,
        MarshalZQLASTTreeExtensionPoint {
    private static final CLogger logger = Utils.getLogger(MemoryOptimizationManager.class);
    private static final long HISTORY_PURGE_MILLIS = TimeUnit.HOURS.toMillis(1);
    private static final int MIN_OBSERVATION_BATCH = 100;
    /** The largest serialized request and response the Agent accepts. */
    private static final int AGENT_REQUEST_BYTES = 1 << 20;
    private static final int AGENT_RESPONSE_BYTES = 16 << 20;
    /** Hosts whose swap disks one GetMemorySwapDisks queries at a time. */
    private static final int SWAP_DISK_QUERY_PARALLELISM = 10;
    private static final String SWAP_DISK_QUERY_UNAVAILABLE = "Swap disk observation unavailable or malformed; no storage was modified";
    @Autowired private CloudBus bus;
    @Autowired private ThreadFacade thdf;
    @Autowired private PluginRegistry pluginRgty;
    @Autowired private MemoryRepository repository;
    @Autowired private AccountManager accountManager;
    @Autowired private MemoryLifecycleHooks lifecycleHooks;
    @Autowired private ResourceDestinationMaker destMaker;
    private MemoryVmConfiguration vmConfiguration;
    private final AtomicBoolean ticking = new AtomicBoolean();
    /** Hosts with an apply in flight from this management node. */
    private final Set<String> delivering = ConcurrentHashMap.newKeySet();
    /** Hosts preparing a writeback backend; their apply waits for it. */
    private final Set<String> preparing = ConcurrentHashMap.newKeySet();
    private final Set<String> observingHosts = ConcurrentHashMap.newKeySet();
    /** The supported capabilities last written as each Host's system tags by this node. */
    private final Map<String, Map<String, Boolean>> capabilityTags = new ConcurrentHashMap<>();
    /** Host system tags of the memory capabilities, as KVM's capability::iothread-vq-mapping. */
    private static final Map<String, SystemTag> CAPABILITY_TAGS = new LinkedHashMap<>();
    static {
        CAPABILITY_TAGS.put("ksm", MemorySystemTags.MEMORY_KSM);
        CAPABILITY_TAGS.put("ksmZeroPages", MemorySystemTags.MEMORY_KSM_ZERO_PAGES);
        CAPABILITY_TAGS.put("zram", MemorySystemTags.MEMORY_ZRAM);
        CAPABILITY_TAGS.put("writeback", MemorySystemTags.MEMORY_ZRAM_WRITEBACK);
    }
    // Hosts and resources whose configuration change is committed but not yet planned; true keeps a ZRAM re-enable.
    private final Map<String, ZramChange> unplannedHosts = new ConcurrentHashMap<>();
    private final Map<String, ZramChange> unplannedResources = new ConcurrentHashMap<>();
    // A global change has no resource; the maps take no null key.
    private static final String GLOBAL_RESOURCE = "";
    /** Operations waiting for their Host generation, by task. */
    private final Map<String, Waiter> waiters = new ConcurrentHashMap<>();
    /** When each Host last had an apply result recorded, by System.nanoTime. */
    private final Map<String, Long> appliesRecorded = new ConcurrentHashMap<>();
    private final MemoryBatchCursor observationCursor = new MemoryBatchCursor();
    /** Set when the service stops; the delivery task then cancels itself. */
    private volatile boolean stopped;
    private long lastObservation;
    private License lastLicense;
    private long lastHistoryPurge;
    /** Preparation outcomes the database did not take, by task; each scan writes them again. */
    private final Map<String, Unrecorded> unrecordedPreparations = new ConcurrentHashMap<>();

    static final class Unrecorded {
        final String host;
        final String outcome;
        Unrecorded(String host, String outcome) { this.host = host; this.outcome = outcome; }
    }

    static final String SERVICE_ID = "memoryOptimization";
    static final String PAUSE = "pause", RESUME = "resume", DRAIN = "drain";
    private static final String PREPARATION_AWAITING_SERVICE_READBACK = "AWAITING_SERVICE_READBACK";
    private static final String PREPARATION_FINALIZING = "FINALIZING";
    private static final Set<String> IN_PROGRESS_PREPARATION_STAGES = Collections.unmodifiableSet(
            new HashSet<>(Arrays.asList(PREPARATION_AWAITING_SERVICE_READBACK, PREPARATION_FINALIZING)));
    /** A Host step replies this long before its timeout, and waits at least HOST_STEP_MIN_WAIT. */
    private static final long HOST_STEP_REPLY_MARGIN = TimeUnit.SECONDS.toMillis(30);
    private static final long HOST_STEP_MIN_WAIT = TimeUnit.MINUTES.toMillis(1);
    /** The reconnect of a Host whose Agent restarted starts within this long after the Host is marked disconnected. */
    private static final long HOST_RECONNECT_GRACE = TimeUnit.SECONDS.toMillis(10);
    /**
     * Converging reasons that only an administrator can resolve; resending alone never ends them. The last one is the
     * memory service refusing the ZRAM capacity set for a Host of this memory size, at every attempt of the apply.
     */
    private static final Set<String> ADMINISTRATOR_REASONS = Collections.unmodifiableSet(new HashSet<>(Arrays.asList(
            "SWAP_DISK_NOT_CONFIGURED", "SWAP_DISK_ALREADY_CONFIGURED", "MEMORY_COMPONENT_UPGRADE_REQUIRED",
            "PHYSICAL_CAPACITY_EXCEEDS_HOST_SAFETY_MARGIN")));

    @Override public String getId() { return bus.makeLocalServiceId(SERVICE_ID); }
    @Override public boolean start() { return true; }
    @Override public boolean stop() { stopped = true; return true; }

    /**
     * Supplies memory defaults during GlobalConfig initialization on management
     * node startup. Any existing GlobalConfigVO row identifies an existing cloud,
     * even without KVM Hosts; an existing cloud keeps its stored values and code defaults,
     * and starts with zero-page scanning off until an operator sets it.
     */
    @Override
    public List<GlobalConfig> getGenerationGlobalConfig() {
        if (Q.New(GlobalConfigVO.class).isExists()) {
            List<GlobalConfig> existing = new ArrayList<>();
            preserveExisting(existing, KVMGlobalConfig.HOST_KSM);
            if (!preserveExisting(existing, MemoryStandardGlobalConfig.KSM_ZERO_PAGES)) {
                existing.add(config(MemoryStandardGlobalConfig.KSM_ZERO_PAGES, "KSM zero-page scanning", "false"));
            }
            preserveExisting(existing, MemoryStandardGlobalConfig.ZRAM_ENABLED);
            return existing;
        }

        // A new cloud (no GlobalConfigVO rows) enables KSM; an upgraded cloud keeps its stored host.ksm value,
        // which is unset when it has no row.
        List<GlobalConfig> configs = new ArrayList<>();
        configs.add(config(KVMGlobalConfig.HOST_KSM, "enable host ksm", "true"));
        configs.add(config(MemoryStandardGlobalConfig.KSM_ZERO_PAGES,
                "KSM zero-page scanning", "true"));
        configs.add(config(MemoryStandardGlobalConfig.ZRAM_ENABLED,
                "Enable ZRAM", "true"));
        return configs;
    }

    private boolean preserveExisting(List<GlobalConfig> configs, GlobalConfig source) {
        GlobalConfigVO row = Q.New(GlobalConfigVO.class)
                .eq(GlobalConfigVO_.category, source.getCategory())
                .eq(GlobalConfigVO_.name, source.getName()).find();
        if (row == null) {
            return false;
        }
        configs.add(config(source, row.getDescription(), row.getDefaultValue(), row.getValue()));
        return true;
    }

    private GlobalConfig config(GlobalConfig source, String description, String value) {
        return config(source, description, value, value);
    }

    private GlobalConfig config(GlobalConfig source, String description, String defaultValue, String value) {
        org.zstack.core.config.schema.GlobalConfig.Config definition =
                new org.zstack.core.config.schema.GlobalConfig.Config();
        definition.setCategory(source.getCategory()); definition.setName(source.getName());
        definition.setDescription(description); definition.setDefaultValue(defaultValue); definition.setValue(value);
        definition.setType(String.class.getName());
        return GlobalConfig.valueOf(definition);
    }

    @Override @ExceptionSafe
    public void afterHostConnected(HostInventory host) {
        if (host == null || host.getUuid() == null || host.getUuid().trim().isEmpty()
                || !"Connected".equals(host.getStatus())
                || !KVMConstant.KVM_HYPERVISOR_TYPE.equals(host.getHypervisorType())) {
            return;
        }
        final String hostUuid = host.getUuid();
        // Host connection callbacks run in the connection flow; only enqueue work here.
        thdf.submit(new Task<Void>() {
            @Override public String getName() { return "memory-host-connected-" + hostUuid; }
            @Override public Void call() {
                planConnected(hostUuid);
                observe(hostUuid);
                finishInterruptedPreparations(hostUuid);
                return null;
            }
        });
    }

    /** The Host may have rebooted or been reinstalled: send its generation again. */
    @ExceptionSafe @Deferred
    void planConnected(String host) {
        // The Host keeps its last applied configuration; the next observation sends it again.
        Defer.guard(() -> logger.error(String.format("Unable to plan memory configuration of connected Host[%s]", host)));
        repository.plan(host, null, "connect", "system:memory-host-connect", license(), Origin.SYSTEM);
        repository.resend(host);
        deliver(host);
    }

    @Override public void managementNodeReady() {
        thdf.submitCancelablePeriodicTask(new CancelablePeriodicTask() {
            @Override public TimeUnit getTimeUnit() { return TimeUnit.SECONDS; }
            @Override public long getInterval() { return 5; }
            @Override public String getName() { return "memory-optimization-delivery"; }
            @Override public boolean run() {
                if (stopped) {
                    return true;
                }
                tick();
                return false;
            }
        });
    }

    @Override @MessageSafe
    public void handleMessage(Message message) {
        if (message instanceof APIMessage) {
            checkReadAuthorization((APIMessage) message);
        }
        if (message instanceof MemoryVmConfigurationMsg) {
            vmConfiguration.handle((MemoryVmConfigurationMsg) message);
        } else if (message instanceof APIGetHostMemoryWritebackBackendsMsg) {
            writebackBackends((APIGetHostMemoryWritebackBackendsMsg) message);
        } else if (message instanceof APIGetHostMemorySwapDisksMsg) {
            swapDisks((APIGetHostMemorySwapDisksMsg) message);
        } else if (message instanceof APIGetMemorySwapDisksMsg) {
            swapDisks((APIGetMemorySwapDisksMsg) message);
        } else if (message instanceof APIGetMemorySummaryMsg) {
            summary((APIGetMemorySummaryMsg) message);
        } else if (message instanceof MemoryClusterOperationMsg) {
            clusterOperation((MemoryClusterOperationMsg) message);
        } else if (message instanceof MemoryHostOperationMsg) {
            hostOperation((MemoryHostOperationMsg) message);
        } else if (message instanceof APIPrepareHostMemoryWritebackBackendMsg) {
            APIPrepareHostMemoryWritebackBackendEvent event = new APIPrepareHostMemoryWritebackBackendEvent(message.getId());
            submitLongJob((APICreateMessage) message, ((APIPrepareHostMemoryWritebackBackendMsg) message).getUuid(), event, event::setInventory);
        } else if (message instanceof APIPrepareHostMemorySwapDiskMsg) {
            APIPrepareHostMemorySwapDiskEvent event = new APIPrepareHostMemorySwapDiskEvent(message.getId());
            submitLongJob((APICreateMessage) message, ((APIPrepareHostMemorySwapDiskMsg) message).getUuid(), event, event::setInventory);
        } else if (message instanceof APIDisableHostMemorySwapDiskMsg) {
            APIDisableHostMemorySwapDiskEvent event = new APIDisableHostMemorySwapDiskEvent(message.getId());
            submitLongJob((APICreateMessage) message, ((APIDisableHostMemorySwapDiskMsg) message).getUuid(), event, event::setInventory);
        } else if (message instanceof APIReleaseHostMemoryWritebackBackendMsg) {
            APIReleaseHostMemoryWritebackBackendEvent event = new APIReleaseHostMemoryWritebackBackendEvent(message.getId());
            submitLongJob((APICreateMessage) message, ((APIReleaseHostMemoryWritebackBackendMsg) message).getUuid(), event, event::setInventory);
        } else if (message instanceof APIRecoverVmMemoryMigrationHoldMsg) {
            APIRecoverVmMemoryMigrationHoldEvent event = new APIRecoverVmMemoryMigrationHoldEvent(message.getId());
            submitLongJob((APICreateMessage) message, ((APIRecoverVmMemoryMigrationHoldMsg) message).getUuid(), event, event::setInventory);
        } else if (message instanceof MemoryVmMigrationHoldRecoveryMsg) {
            recoverMigrationHold((MemoryVmMigrationHoldRecoveryMsg) message);
        } else if (message instanceof APIPauseMemoryOptimizationMsg) {
            APIPauseMemoryOptimizationEvent event = new APIPauseMemoryOptimizationEvent(message.getId());
            submitLongJob((APICreateMessage) message, operationTarget((APIMemoryClusterOperationMsg) message), event, event::setInventory);
        } else if (message instanceof APIResumeMemoryOptimizationMsg) {
            APIResumeMemoryOptimizationEvent event = new APIResumeMemoryOptimizationEvent(message.getId());
            submitLongJob((APICreateMessage) message, operationTarget((APIMemoryClusterOperationMsg) message), event, event::setInventory);
        } else if (message instanceof APIDrainMemoryOptimizationMsg) {
            APIDrainMemoryOptimizationEvent event = new APIDrainMemoryOptimizationEvent(message.getId());
            submitLongJob((APICreateMessage) message, operationTarget((APIMemoryClusterOperationMsg) message), event, event::setInventory);
        } else {
            bus.dealWithUnknownMessage(message);
        }
    }

    /**
     * API permission/session evaluation belongs to the platform authorization
     * backend before service dispatch (including IAM2). This service retains
     * the object-level read boundary: infrastructure data remain admin-only.
     * Internal callers must use the normal API entry, not forge a session here.
     */
    void checkReadAuthorization(APIMessage api) {
        if (api.getSession() == null || api.getSession().getAccountUuid() == null) {
            throw new MemoryOperationException(MemoryErrors.error("MEMORY_PERMISSION_DENIED", "An authenticated account session is required"));
        }

        // The memory APIs expose host-wide state, tasks, operations, policy,
        // or controls. Preserve the existing admin-only boundary.
        if (accountManager.getResourceUuidsCanAccessByAccount(api.getSession().getAccountUuid(), HostVO.class) != null) {
            throw new MemoryOperationException(MemoryErrors.error("MEMORY_PERMISSION_DENIED", "Infrastructure administrator access is required"));
        }
    }

    @Override
    public void marshalZQLASTTree(ASTNode.Query query) {
        Deque<ASTNode> pending = new ArrayDeque<>();
        Set<ASTNode> visited = Collections.newSetFromMap(new IdentityHashMap<ASTNode, Boolean>());
        pending.add(query);
        while (!pending.isEmpty()) {
            ASTNode node = pending.removeFirst();
            if (!visited.add(node)) {
                continue;
            }
            String entity = node instanceof ASTNode.QueryTarget ? ((ASTNode.QueryTarget) node).getEntity()
                    : node instanceof ASTNode.SubQueryTarget ? ((ASTNode.SubQueryTarget) node).getEntity()
                    : node instanceof ASTNode.RestrictExpr ? ((ASTNode.RestrictExpr) node).getEntity() : null;
            if ("HostMemoryState".equalsIgnoreCase(entity)) {
                APIQueryHostMemoryStateMsg request = new APIQueryHostMemoryStateMsg();
                request.setSession(ZQLContext.getAPISession());
                checkReadAuthorization(request);
                return;
            }
            // Conditions/values are interface-typed and joins are lists: getChildren()
            // alone misses nested targets. Inspect parsed AST nodes, never query text.
            for (Field field : FieldUtils.getAllFields(node.getClass())) {
                if (Modifier.isStatic(field.getModifiers())) {
                    continue;
                }
                Object value = FieldUtils.getFieldValue(field.getName(), node);
                if (value instanceof ASTNode) {
                    pending.add((ASTNode) value);
                } else if (value instanceof Collection) {
                    for (Object child : (Collection<?>) value) {
                        if (child instanceof ASTNode) {
                            pending.add((ASTNode) child);
                        }
                    }
                }
            }
        }
    }

    private License license() {
        List<MemoryLicenseExtensionPoint> providers = pluginRgty.getExtensionList(MemoryLicenseExtensionPoint.class);
        return providers.size() == 1 && providers.get(0).licenseDeadlineMillis() > System.currentTimeMillis()
                ? License.VALID : License.MISSING;
    }

    private void requireLicense() {
        if (license() != License.VALID) {
            throw new MemoryOperationException(MemoryErrors.error("MEMORY_LICENSE_UNAVAILABLE", "A valid Cloud License is required for memory configuration changes"));
        }
    }

    /** The API path submits the same LongJob that SubmitLongJob creates from this request, owned by its target resource. */
    private void submitLongJob(APICreateMessage msg, String target, APIEvent event, Consumer<LongJobInventory> inventory) {
        SubmitLongJobMsg submit = new SubmitLongJobMsg();
        submit.setJobName(msg.getClass().getSimpleName());
        submit.setJobData(JSONObjectUtil.toJsonString(msg));
        submit.setResourceUuid(msg.getResourceUuid());
        submit.setTargetResourceUuid(target);
        submit.setSystemTags(msg.getSystemTags());
        submit.setUserTags(msg.getUserTags());
        submit.setAccountUuid(msg.getSession().getAccountUuid());
        bus.makeLocalServiceId(submit, LongJobConstants.SERVICE_ID);
        bus.send(submit, new CloudBusCallBack(msg) {
            @Override public void run(MessageReply reply) {
                if (!reply.isSuccess()) {
                    bus.replyErrorByMessageType(msg, reply.getError());
                    return;
                }
                inventory.accept(((SubmitLongJobReply) reply).getInventory());
                bus.publish(event);
            }
        });
    }

    /** A Cluster operation limited to one Host belongs to that Host. */
    private static String operationTarget(APIMemoryClusterOperationMsg msg) {
        return msg.getHostUuid() != null ? msg.getHostUuid() : msg.getUuid();
    }

    /** Hosts run one at a time, each on the management node that owns it. */
    private void clusterOperation(MemoryClusterOperationMsg msg) {
        requireLicense();
        List<String> members = repository.targets("Cluster", msg.getClusterUuid());
        if (msg.getHostUuid() != null && !members.contains(msg.getHostUuid())) {
            throw new MemoryOperationException(MemoryErrors.error("MEMORY_INVALID_REQUEST",
                    "Host[" + msg.getHostUuid() + "] is not a KVM Host of Cluster[" + msg.getClusterUuid() + "]"));
        }
        MemoryClusterOperationReply reply = new MemoryClusterOperationReply();
        List<String> hosts = msg.getHostUuid() != null ? Collections.singletonList(msg.getHostUuid()) : members;
        Map<String, String> results = new LinkedHashMap<>();
        reply.setResults(results);
        long deadline = System.currentTimeMillis() + msg.getTimeout();
        new While<>(hosts).each((host, next) -> {
            // A canceled or timed-out job leaves the Hosts it has not reached as they are.
            if (msg.getJobUuid() != null && jobCanceled(msg.getJobUuid())) {
                results.put(host, "Canceled"); next.done(); return;
            }
            // A Host step, including its Draining polls, ends before the job does, even when its owner never replies.
            long step = deadline - System.currentTimeMillis() - HOST_STEP_REPLY_MARGIN;
            if (step < HOST_STEP_MIN_WAIT + HOST_STEP_REPLY_MARGIN) {
                results.put(host, "Skipped: the job timed out"); next.done(); return;
            }
            MemoryHostOperationMsg operation = new MemoryHostOperationMsg();
            operation.setHostUuid(host); operation.setAction(msg.getAction()); operation.setJobUuid(msg.getJobUuid());
            operation.setAccountUuid(msg.getAccountUuid()); operation.setUserUuid(msg.getUserUuid());
            operation.setTimeout(step);
            bus.makeTargetServiceIdByResourceUuid(operation, SERVICE_ID, host);
            bus.send(operation, new CloudBusCallBack(next) {
                @Override public void run(MessageReply hostReply) {
                    results.put(host, hostOutcome(host, hostReply));
                    reportClusterProgress(results.size(), hosts.size());
                    next.done();
                }
            });
        }).run(new WhileDoneCompletion(msg) {
            @Override public void done(ErrorCodeList errors) { bus.reply(msg, reply); }
        });
    }

    static String hostOutcome(String host, MessageReply reply) {
        if (reply instanceof MemoryClusterOperationReply && ((MemoryClusterOperationReply) reply).getResults() != null
                && ((MemoryClusterOperationReply) reply).getResults().containsKey(host)) {
            return ((MemoryClusterOperationReply) reply).getResults().get(host);
        }
        if (reply.isSuccess()) {
            return "success";
        }
        return reply.getError() == null ? "Unknown: no reply" : reply.getError().getCode() + ": " + reply.getError().getDetails();
    }

    private void recoverMigrationHold(MemoryVmMigrationHoldRecoveryMsg msg) {
        requireLicense();
        lifecycleHooks.recoverMigrationHold(msg.getVmUuid(), msg.getConfirmedHostUuid(), new Completion(msg) {
            @Override public void success() { bus.reply(msg, new MessageReply()); }
            @Override public void fail(org.zstack.header.errorcode.ErrorCode errorCode) {
                MessageReply reply = new MessageReply(); reply.setError(errorCode); bus.reply(msg, reply);
            }
        });
    }

    boolean jobCanceled(String job) {
        return LongJobUtils.jobCanceled(job);
    }

    void reportClusterProgress(int done, int total) {
        ProgressReportService.reportProgress(String.valueOf(100 * done / total));
    }

    /** One Host's operation on its owner; the reply carries the Host outcome. */
    @Deferred
    private void hostOperation(MemoryHostOperationMsg msg) {
        String host = msg.getHostUuid();
        String actor = msg.getAccountUuid() + ":" + msg.getUserUuid();
        Consumer<String> finish = outcome -> {
            if (msg.getJobUuid() != null) {
                markActiveJob(host, null, msg.getJobUuid());
            }
            replyHostOperation(msg, outcome);
        };
        // Only an accepted operation shows its job: a refused one leaves the job of the operation still running.
        Runnable accepted = () -> {
            if (msg.getJobUuid() != null) {
                markActiveJob(host, msg.getJobUuid(), null);
            }
        };
        if (msg.getJobUuid() != null) {
            // A rejected operation ends here: handleMessage replies its error.
            Defer.guard(() -> markActiveJob(host, null, msg.getJobUuid()));
        }
        // Reply before the caller times out; the Host keeps converging afterwards.
        long deadline = System.currentTimeMillis() + Math.max(msg.getTimeout() - HOST_STEP_REPLY_MARGIN, HOST_STEP_MIN_WAIT);
        requireLicense();
        repository.targets("Host", host);
        if (MemoryBackendPreparationRules.ACTION.equals(msg.getAction())) {
            MemoryBackendPreparationRules.validate(msg.getCandidateId());
            prepareBackend(host, msg.getCandidateId(), actor, deadline, accepted, finish);
            return;
        }
        if (MemoryBackendPreparationRules.RELEASE.equals(msg.getAction())) {
            releaseBackend(host, deadline, accepted, finish);
            return;
        }
        if (MemorySwapDiskRules.PREPARE.equals(msg.getAction()) || MemorySwapDiskRules.DISABLE.equals(msg.getAction())) {
            if (MemorySwapDiskRules.PREPARE.equals(msg.getAction())) { MemoryBackendPreparationRules.validate(msg.getCandidateId()); }
            swapDiskOperation(host, msg, actor, deadline, accepted, finish);
            return;
        }
        String control = PAUSE.equals(msg.getAction()) ? "paused" : RESUME.equals(msg.getAction()) ? "active"
                : DRAIN.equals(msg.getAction()) ? "drained" : null;
        if (control == null) {
            throw new MemoryOperationException(MemoryErrors.error("MEMORY_INVALID_ACTION", "Unknown Host operation " + msg.getAction()));
        }
        // Only a positive no-pool observation is enough to skip the drain. Missing or unreadable state
        // is unknown, so the Agent must perform the drain and report its result.
        if ("drained".equals(control) && repository.hasProvenNoPool(host)) {
            control = "paused";
        }
        MemoryRepository.Planned planned = repository.plan(host, control, msg.getAction(), actor, License.VALID, Origin.OPERATOR);
        accepted.run();
        waiters.put(planned.task, new Waiter(host, deadline, finish));
        deliver(host);
        completeWaiters();
    }

    void replyHostOperation(MemoryHostOperationMsg msg, String outcome) {
        MemoryClusterOperationReply reply = new MemoryClusterOperationReply();
        reply.setResults(Collections.singletonMap(msg.getHostUuid(), outcome));
        if (!"success".equals(outcome)) {
            reply.setError(MemoryErrors.error(MemoryClusterOperationReply.hostError(outcome).getCode(),
                    "Host[" + msg.getHostUuid() + "] " + msg.getAction() + ": " + outcome));
        }
        bus.reply(msg, reply);
    }

    /** LongJobs running on this node, by job; their Host markers survive a takeover. */
    private final Set<String> runningJobs = ConcurrentHashMap.newKeySet();

    @Override public void nodeJoin(ManagementNodeInventory inv) { }
    @Override public void iAmDead(ManagementNodeInventory inv) { }
    @Override public void iJoin(ManagementNodeInventory inv) { }

    /** Hosts of a node that left are managed here from now on. */
    @Override public void nodeLeft(ManagementNodeInventory inv) { clearTakenOverJobs(); }

    private void clearTakenOverJobs() {
        repository.clearActiveJobs(repository.hostsWithState().stream().filter(destMaker::isManagedByUs)
                .collect(Collectors.toList()), new ArrayList<>(runningJobs));
    }

    private void markActiveJob(String host, String job, String previous) {
        if (job != null) {
            runningJobs.add(job);
        } else if (previous != null) {
            runningJobs.remove(previous);
        }
        recordActiveJob(host, job, previous);
    }

    @ExceptionSafe @Deferred
    void recordActiveJob(String host, String job, String previous) {
        Defer.guard(() -> logger.error(String.format("Unable to record the memory LongJob of Host[%s]; the job shown for it may be stale", host)));
        repository.setActiveJob(host, job, previous);
    }

    private static final class Waiter {
        final String host;
        final long deadline;
        final Consumer<String> done;
        /** The answer of a reply that failed, sent again by the next scan; null until a reply fails. */
        final String unsent;
        /** When the operation started waiting, by System.nanoTime. */
        final long since = System.nanoTime();
        /** When a scan first found the Host disconnected, by System.currentTimeMillis; 0 while it is not. */
        volatile long disconnectedSince;
        Waiter(String host, long deadline, Consumer<String> done) { this(host, deadline, done, null); }
        private Waiter(String host, long deadline, Consumer<String> done, String unsent) {
            this.host = host; this.deadline = deadline; this.done = done; this.unsent = unsent;
        }
        Waiter unsent(String answer) { return new Waiter(host, deadline, done, answer); }
        /** Whether the Host has stayed disconnected for HOST_RECONNECT_GRACE, or up to the operation's deadline. */
        boolean disconnected(boolean seen, long now) {
            if (!seen) {
                disconnectedSince = 0;
                return false;
            }
            if (disconnectedSince == 0) {
                disconnectedSince = now;
            }
            return now - disconnectedSince >= HOST_RECONNECT_GRACE || deadline <= now;
        }
    }

    /** Operations whose reply failed in this scan, with the answer that failed. */
    private final Map<String, String> failedReplies = new ConcurrentHashMap<>();

    /** Finishes the operations whose task reached a final status, and sends again the replies that failed. */
    @ExceptionSafe @Deferred
    void completeWaiters() {
        if (waiters.isEmpty()) {
            return;
        }
        long now = System.currentTimeMillis();
        Defer.defer(this::reportFailedReplies);
        // An operation past its deadline is still answered: its caller must not wait for the database.
        Defer.guard(() -> {
            logger.error("Unable to read memory operation status; operations past their deadline are answered as unknown");
            for (String uuid : new ArrayList<>(waiters.keySet())) {
                Waiter waiting = waiters.get(uuid);
                if (waiting != null && waiting.unsent == null && waiting.deadline <= now) {
                    answer(uuid, "MEMORY_RESULT_UNKNOWN: OPERATION_STATUS_UNREADABLE");
                }
            }
        });
        sendUnsentReplies(now);
        // An operation that starts waiting after the read is answered by the next scan, not as missing.
        List<String> read = new ArrayList<>(waiters.keySet());
        Map<String, MemoryTaskVO> tasks = repository.tasks(read);
        Set<String> connected = new HashSet<>(repository.connectedOrReconnectingHosts());
        // A converging task has no reason until it finishes; the Host state records why it is still converging.
        Map<String, MemoryStateVO> states = new HashMap<>();
        List<String> hosts = waiters.values().stream().map(w -> w.host).distinct().collect(Collectors.toList());
        for (MemoryStateVO state : repository.allStates(hosts)) {
            states.put(state.getHostUuid(), state);
        }
        for (String uuid : read) {
            MemoryTaskVO task = tasks.get(uuid);
            Waiter waiting = waiters.get(uuid);
            if (waiting == null || waiting.unsent != null) {
                continue;
            }
            MemoryStateVO state = states.get(waiting.host);
            String reason = task != null && state != null && task.getDesiredRevision() == state.getDesiredRevision()
                    ? state.getReason() : null;
            // Only a result recorded since the operation started tells that it waits for an administrator.
            Long recorded = appliesRecorded.get(waiting.host);
            boolean needsAdministrator = ADMINISTRATOR_REASONS.contains(reason) && recorded != null
                    && recorded - waiting.since > 0;
            // A disconnected Host is sent its generation when it reconnects; do not hold the operation for it. A Host
            // already reconnecting, e.g. after its Agent restarted, gets it within the operation's time: a drain then
            // ends only once the Host has drained. Such a Host is disconnected for a moment before its reconnect
            // starts, so only a Host that stays disconnected is answered as disconnected.
            boolean disconnected = waiting.disconnected(!connected.contains(waiting.host), now);
            String outcome = task == null ? "Failed: operation record not found"
                    : MemoryRepository.SUCCEEDED.equals(task.getStatus()) ? "success"
                    : !MemoryRepository.CONVERGING.equals(task.getStatus())
                    ? task.getStatus() + (task.getReason() == null ? "" : ": " + task.getReason())
                    : disconnected ? "MEMORY_RESULT_CONVERGING: HOST_DISCONNECTED"
                    : needsAdministrator ? "MEMORY_RESULT_NEEDS_ADMINISTRATOR: " + reason
                    : waiting.deadline <= now ? "MEMORY_RESULT_CONVERGING: " + (reason == null ? "APPLYING" : reason) : null;
            if (outcome != null) {
                answer(uuid, outcome);
            }
        }
    }

    /** A reply that failed is sent again as unknown by each scan until it goes out or its caller has timed out. */
    private void sendUnsentReplies(long now) {
        for (String uuid : new ArrayList<>(waiters.keySet())) {
            Waiter waiting = waiters.get(uuid);
            if (waiting == null || waiting.unsent == null) {
                continue;
            }
            if (now > waiting.deadline + HOST_STEP_REPLY_MARGIN && waiters.remove(uuid, waiting)) {
                logger.error(String.format("Memory operation[%s] of Host[%s] could not be replied before its caller timed out",
                        uuid, waiting.host));
                continue;
            }
            answer(uuid, waiting.unsent);
        }
    }

    private void reportFailedReplies() {
        if (failedReplies.isEmpty()) {
            return;
        }
        Map<String, String> failed = new TreeMap<>(failedReplies);
        failedReplies.keySet().removeAll(failed.keySet());
        logger.error(String.format("Memory operation replies: %d failed and are sent again as unknown at the next scan: %s",
                failed.size(), failed));
    }

    /**
     * Each operation is answered once; one that cannot be replied does not hold the others. A reply that fails keeps
     * the operation, and the next scan answers it as unknown, so the caller gets an answer instead of its timeout.
     */
    @ExceptionSafe @Deferred
    void answer(String uuid, String outcome) {
        Waiter waiter = waiters.remove(uuid);
        if (waiter == null) {
            return;
        }
        Defer.guard(() -> {
            failedReplies.put(uuid, outcome);
            waiters.put(uuid, waiter.unsent("MEMORY_RESULT_UNKNOWN: OPERATION_REPLY_FAILED"));
        });
        waiter.done.accept(outcome);
    }

    /**
     * Sends a Host its current generation. The Agent converges as far as it
     * can and reports Succeeded, Converging (send again later) or Failed.
     */
    void deliver(String host) {
        deliver(host, round(String.format("Host[%s] memory configuration delivery", host), 1));
    }

    @ExceptionSafe @Deferred
    void deliver(String host, MemoryLifecycleHooks.Round round) {
        // Registered before looking at preparing, as a preparation registers before looking at delivering.
        if (!delivering.add(host)) {
            round.finished(host, null);
            return;
        }
        // Until the Agent is called, a failure frees the Host for the next scan.
        Defer.guard(() -> {
            delivering.remove(host);
            round.finished(host, "DELIVERY_NOT_SENT");
        });
        boolean preparationRunning = preparing.contains(host)
                || !repository.runningTasks(Collections.singletonList(host), MemoryBackendPreparationRules.ACTION).isEmpty();
        MemoryRepository.Delivery delivery = repository.pending(host);
        if (delivery == null) {
            delivering.remove(host);
            round.finished(host, null);
            return;
        }
        Object writeback = delivery.desired.get("writeback");
        if (preparationRunning && writeback instanceof Map
                && Boolean.TRUE.equals(((Map<?, ?>) writeback).get("enabled"))
                && !repository.writebackAlreadyUsesConfiguredBackend(host)) {
            delivering.remove(host); round.finished(host, null); return;
        }
        // A disconnected Host is sent its generation when it reconnects, as by the scan.
        if (!repository.isConnected(host)) {
            delivering.remove(host);
            round.finished(host, null);
            return;
        }
        Map<String, Object> command = command(host, Platform.getUuid());
        command.put("generation", delivery.generation);
        command.put("desired", delivery.desired);
        call(host, "apply", command, response -> recordApply(host, delivery.generation, response, round));
    }

    /** A Converging Host is sent its generation again later; only a failed or unrecorded apply is a failure. */
    @ExceptionSafe @Deferred
    void recordApply(String host, long generation, MemoryAgentResponse response, MemoryLifecycleHooks.Round round) {
        String[] failure = {"APPLY_NOT_RECORDED"};
        Defer.defer(() -> {
            delivering.remove(host);
            round.finished(host, failure[0]);
            completeWaiters();
        });
        if (repository.record(host, generation, response) != null) {
            appliesRecorded.put(host, System.nanoTime());
        }
        boolean applied = response != null && response.isSuccess() && (MemoryRepository.SUCCEEDED.equals(response.status)
                || MemoryRepository.CONVERGING.equals(response.status));
        failure[0] = applied ? null : String.format("generation %d: %s", generation, failure(response));
    }

    /** Prepares the selected disk, resending until the Agent finishes, then binds it to the Host. */
    @Deferred
    private void prepareBackend(String host, String candidateId, String actor, long deadline,
                                Runnable accepted, Consumer<String> finish) {
        if (!preparing.add(host)) {
            throw new MemoryOperationException(MemoryErrors.error("MEMORY_HOST_BUSY", "A writeback backend is already being prepared on this Host"));
        }
        // A preparation that does not start leaves the Host free for the next one.
        Defer.guard(() -> preparing.remove(host));
        if (!repository.runningTasks(Collections.singletonList(host), MemoryBackendPreparationRules.ACTION).isEmpty()) {
            throw new MemoryOperationException(MemoryErrors.error("MEMORY_HOST_BUSY",
                    "A writeback backend preparation on this Host still has an unconfirmed result"));
        }
        // A Host that is not connected refuses the prepare request before the Agent gets it. The Agent then keeps
        // no receipt of it, so its task could never be confirmed and would hold the Host after it reconnects.
        if (!repository.isConnected(host)) {
            throw new MemoryOperationException(MemoryErrors.error("MEMORY_BACKEND_PREPARATION_INVALID", "HOST_DISCONNECTED"));
        }
        long generation = repository.plan(host, null, "connect", actor, License.VALID, Origin.SYSTEM).generation;
        String task = repository.startTask(host, MemoryBackendPreparationRules.ACTION, actor, generation);
        accepted.run();
        AtomicBoolean answered = new AtomicBoolean();
        Consumer<String> done = outcome -> {
            if (!answered.compareAndSet(false, true)) {
                return;
            }
            if ("MEMORY_RESULT_UNKNOWN: PREPARATION_OUTCOME_UNCONFIRMED".equals(outcome)) {
                // The Agent may have applied the disk change before the reply was lost. Keep the durable task
                // RUNNING for the receipt reconcile; don't race it with a configuration delivery.
                preparing.remove(host);
                finish.accept(outcome);
                return;
            }
            // Recorded before the Host is free, so a scan never takes this task for an interrupted one.
            recordPreparation(host, task, outcome);
            preparing.remove(host);
            deliver(host);
            // A result the platform has not recorded is unknown to the caller; the next scans record it.
            finish.accept(unrecordedPreparations.containsKey(task) ? "MEMORY_RESULT_UNKNOWN: OPERATION_STATUS_UNRECORDED" : outcome);
        };
        afterApplyInFlight(host, deadline, () -> preparationCommand(host, generation, candidateId, task, done,
                (command, capacity) -> sendPrepare(host, command, capacity, actor, deadline, 0, done)), done);
    }

    /** The Host's boot, pool and disk size for the candidate, read just before the disk is reset. */
    private void preparationCommand(String host, long generation, String candidateId, String task, Consumer<String> done,
                                    java.util.function.BiConsumer<Map<String, Object>, Long> then) {
        call(host, "writeback-backends", command(host, Platform.getUuid()), response -> {
            if (response == null || !response.isSuccess() || response.state == null) {
                done.accept("Failed: " + (response == null ? "AGENT_UNREACHABLE"
                        : response.reasonCode != null ? response.reasonCode : response.reason));
                return;
            }
            String refusal = MemoryBackendPreparationRules.refusal(response.state, candidateId);
            if (refusal != null) {
                done.accept("MEMORY_BACKEND_PREPARATION_INVALID: " + refusal);
                return;
            }
            long capacity = ((Number) MemoryBackendPreparationRules.candidate(response.state, candidateId)
                    .get("capacityBytes")).longValue();
            Map<String, Object> command = command(host, task);
            command.put("action", "prepare");
            command.put("generation", generation);
            command.put("candidateId", candidateId);
            command.put("expectedHostBootId", response.state.get("bootId"));
            command.put("expectedPoolGeneration", response.state.get("poolGeneration"));
            command.put("backendCapacityBytes", capacity);
            // The administrator confirmed the reset by calling the API.
            command.put("resetConfirmed", true);
            then.accept(command, capacity);
        });
    }

    /** Records the outcome on the preparation's task; one the database refuses is kept and written again by the next scans. */
    @ExceptionSafe @Deferred
    void recordPreparation(String host, String task, String outcome) {
        Defer.guard(() -> {
            unrecordedPreparations.put(task, new Unrecorded(host, outcome));
            logger.error(String.format("Unable to record the backend preparation of Host[%s], task[%s], outcome[%s];"
                    + " the next scan records it again", host, task, outcome));
        });
        repository.finishTask(task, "success".equals(outcome) ? MemoryRepository.SUCCEEDED : MemoryRepository.FAILED,
                "success".equals(outcome) ? null : outcome);
        unrecordedPreparations.remove(task);
    }

    /** Writes again the preparation outcomes the database refused. */
    void recordUnrecordedPreparations() {
        new HashMap<>(unrecordedPreparations).forEach((task, unrecorded) -> recordPreparation(unrecorded.host, task, unrecorded.outcome));
    }

    /**
     * A running preparation of a Host this node manages that no preparation of this node owns was interrupted by a
     * restart or takeover. A proven receipt can finish it; a request the Host reports as failed, or as made for an
     * earlier boot, ends Failed so it can be submitted again; a missing task row is recorded as unknown. An unreadable
     * or still-progressing receipt stays RUNNING and is checked again on a later observation.
     */
    @ExceptionSafe @Deferred
    void finishInterruptedPreparations() {
        Defer.guard(() -> logger.error("Unable to finish the interrupted backend preparations; the next observation tries again"));
        finishInterruptedPreparations(repository.hostsWithState().stream()
                .filter(destMaker::isManagedByUs).collect(Collectors.toList()));
    }

    @ExceptionSafe @Deferred
    void finishInterruptedPreparations(String host) {
        Defer.guard(() -> logger.error(String.format(
                "Unable to finish the interrupted backend preparation of Host[%s]; the next scan tries again", host)));
        if (host != null && destMaker.isManagedByUs(host)) {
            finishInterruptedPreparations(Collections.singletonList(host));
        }
    }

    private void finishInterruptedPreparations(Collection<String> hosts) {
        Map<String, String> running = repository.runningTasks(hosts, MemoryBackendPreparationRules.ACTION);
        Map<String, MemoryTaskVO> tasks = repository.tasks(running.keySet());
        // Task UUID and revision identify the Agent receipt. Read it before ending a task: the Host may have
        // completed the disk preparation even though the manager restart lost its final reply.
        running.forEach((uuid, host) -> {
            if (preparing.contains(host) || unrecordedPreparations.containsKey(uuid)) {
                return;
            }
            MemoryTaskVO task = tasks.get(uuid);
            if (task == null) {
                repository.failRunningTasks(Collections.singletonList(uuid),
                        "MEMORY_RESULT_UNKNOWN: PREPARATION_TASK_UNAVAILABLE");
                return;
            }
            reconcileInterruptedPreparation(task, host);
        });
    }

    @ExceptionSafe @Deferred
    private void reconcileInterruptedPreparation(MemoryTaskVO task, String host) {
        if (!preparing.add(host)) {
            return;
        }
        Defer.guard(() -> preparing.remove(host));
        MemoryTaskVO current = repository.tasks(Collections.singletonList(task.getUuid())).get(task.getUuid());
        if (current == null || !MemoryRepository.RUNNING.equals(current.getStatus())) {
            preparing.remove(host);
            return;
        }
        MemoryTaskVO runningTask = current;
        Map<String, Object> query = command(host, runningTask.getUuid());
        // Naming the generation can finalize maintenance on the Agent. During reconnect, only read the recorded receipt.
        if (repository.isConnected(host)) {
            query.put("generation", runningTask.getDesiredRevision());
        }
        call(host, "writeback-backends", query, response -> recordInterruptedPreparation(runningTask, host, response));
    }

    /** The receipt is checked again on the next observation unless it proves a terminal result. */
    @ExceptionSafe @Deferred
    private void recordInterruptedPreparation(MemoryTaskVO runningTask, String host, MemoryAgentResponse response) {
        Defer.defer(() -> preparing.remove(host));
        Defer.guard(() -> logger.error(String.format("Unable to reconcile writeback preparation task[%s] on Host[%s]; "
                + "its receipt will be checked again", runningTask.getUuid(), host)));
        if (response == null || !response.isSuccess() || response.state == null) {
            return;
        }
        String outcome = interruptedPreparationOutcome(runningTask, host, response);
        if (outcome == null) {
            // The same in-progress receipt is checked again next observation.
            return;
        }
        if (outcome.startsWith("MEMORY_RESULT_UNKNOWN:")) {
            logger.warn(String.format("Writeback preparation task[%s] on Host[%s] remains running because its "
                    + "receipt cannot prove a terminal result: %s", runningTask.getUuid(), host, outcome));
            return;
        }
        if ("success".equals(outcome)) {
            Map<?, ?> receipt = (Map<?, ?>) response.state.get("maintenance");
            String resource = (String) receipt.get("backend_resource_uuid");
            Map<?, ?> identity = (Map<?, ?>) receipt.get("target_identity");
            long capacity = MemoryObservationRules.exactLong(identity.get("capacity_bytes"));
            repository.recordPreparedBackend(host, resource, capacity);
            repository.planAfterBackendPreparation(host, MemoryBackendPreparationRules.ACTION,
                    runningTask.getActorUuid(), license());
            recordPreparation(host, runningTask.getUuid(), "success");
        } else {
            recordPreparation(host, runningTask.getUuid(), outcome);
        }
    }

    /**
     * Returns success, the failure that ended the request, an unknown result that keeps the task running, or null
     * while the same durable Agent receipt is still progressing.
     */
    static String interruptedPreparationOutcome(MemoryTaskVO task, String host, MemoryAgentResponse response) {
        if (task == null || task.getUuid() == null || task.getUuid().length() < 16
                || !host.equals(response.hostUuid) || response.state == null
                || !host.equals(response.state.get("hostUuid"))) {
            return "MEMORY_RESULT_UNKNOWN: PREPARATION_RECEIPT_HOST_MISMATCH";
        }
        Object raw = response.state.get("maintenance");
        if (!(raw instanceof Map)) {
            return "MEMORY_RESULT_UNKNOWN: PREPARATION_RECEIPT_MISSING";
        }
        Map<?, ?> receipt = (Map<?, ?>) raw;
        String expectedRequest = "backend-" + task.getDesiredRevision() + "-" + task.getUuid().substring(0, 16);
        if (!expectedRequest.equals(receipt.get("request_id"))) {
            return "MEMORY_RESULT_UNKNOWN: PREPARATION_RECEIPT_MISMATCH";
        }
        String stage = receipt.get("stage") instanceof String ? (String) receipt.get("stage") : null;
        Object reason = receipt.get("reason");
        if ("FAILED_REQUIRES_REVIEW".equals(stage)) {
            // The request failed after its executor's checks; the same failure an answered prepare records.
            return "Failed: " + (reason instanceof String && !((String) reason).isEmpty() ? reason
                    : "BACKEND_MAINTENANCE_REQUIRES_REVIEW");
        }
        if ("FAILED_BEFORE_CHANGE".equals(stage)) {
            // This request's executor exited in this boot without a receipt, or never started: the disk is untouched.
            Object reasonBoot = receipt.get("host_boot_id");
            if (!(reasonBoot instanceof String) || !reasonBoot.equals(response.state.get("bootId"))) {
                return "MEMORY_RESULT_UNKNOWN: PREPARATION_RECEIPT_IDENTITY_UNPROVEN";
            }
            if (!(reason instanceof String) || ((String) reason).isEmpty()) {
                return "MEMORY_RESULT_UNKNOWN: PREPARATION_RECEIPT_UNPROVEN";
            }
            // The same failure an answered prepare records for this refusal.
            return "BACKEND_MAINTENANCE_FAILED".equals(reason) || "BACKEND_PREPARATION_NOT_STARTED".equals(reason)
                    ? "Failed: " + reason : "MEMORY_BACKEND_PREPARATION_INVALID: " + reason;
        }
        if (stage == null) {
            return "MEMORY_RESULT_UNKNOWN: PREPARATION_RECEIPT_UNPROVEN";
        }
        String boot = receipt.get("host_boot_id") instanceof String ? (String) receipt.get("host_boot_id") : null;
        String observedBoot = response.state.get("bootId") instanceof String ? (String) response.state.get("bootId") : null;
        if (boot != null && observedBoot != null && !boot.equals(observedBoot)) {
            // A request runs only in the boot it was made for; after a reboot it neither goes on nor holds its disk.
            return "Failed: BACKEND_MAINTENANCE_BOOT_ID_MISMATCH";
        }
        if (!"APPLIED".equals(stage) && !IN_PROGRESS_PREPARATION_STAGES.contains(stage)) {
            return "MEMORY_RESULT_UNKNOWN: PREPARATION_RECEIPT_UNPROVEN";
        }
        String candidateId = receipt.get("candidate_id") instanceof String ? (String) receipt.get("candidate_id") : null;
        Map<?, ?> target = receipt.get("target_identity") instanceof Map ? (Map<?, ?>) receipt.get("target_identity") : null;
        Long capacity = target == null ? null : MemoryObservationRules.exactLong(target.get("capacity_bytes"));
        String targetDevice = target != null && target.get("canonical_device") instanceof String
                ? (String) target.get("canonical_device") : null;
        String targetPath = target != null && target.get("file_path") instanceof String
                ? (String) target.get("file_path") : null;
        // The receipt names a pool generation only when the preparation released a pool.
        if (boot == null || !boot.equals(observedBoot) || candidateId == null
                || capacity == null || capacity <= 0 || targetDevice == null && targetPath == null) {
            return "MEMORY_RESULT_UNKNOWN: PREPARATION_RECEIPT_IDENTITY_UNPROVEN";
        }
        Object rawCandidates = response.state.get("candidates");
        if (!(rawCandidates instanceof List)) {
            return "MEMORY_RESULT_UNKNOWN: PREPARATION_CANDIDATE_UNREADABLE";
        }
        Map<?, ?> current = null;
        for (Object item : (List<?>) rawCandidates) {
            if (!(item instanceof Map)) {
                continue;
            }
            Map<?, ?> candidate = (Map<?, ?>) item;
            boolean sameDevice = targetDevice != null && targetDevice.equals(candidate.get("device"));
            boolean samePath = targetPath != null && targetPath.equals(candidate.get("path"));
            if ((sameDevice || samePath)
                    && Objects.equals(capacity, MemoryObservationRules.exactLong(candidate.get("capacityBytes")))) {
                current = candidate; break;
            }
        }
        if (current == null) {
            return "MEMORY_RESULT_UNKNOWN: PREPARATION_CANDIDATE_CHANGED";
        }
        if (IN_PROGRESS_PREPARATION_STAGES.contains(stage)) {
            return null;
        }
        String resource = receipt.get("backend_resource_uuid") instanceof String
                ? (String) receipt.get("backend_resource_uuid") : null;
        if (resource == null || !resource.equals(current.get("resourceUuid"))
                || !("ACTIVE".equals(current.get("state")) || "PREPARED".equals(current.get("state")))) {
            return "MEMORY_RESULT_UNKNOWN: PREPARATION_BACKEND_NOT_CURRENT";
        }
        return "success";
    }

    /**
     * The Agent finished the disk change. When the platform cannot record it, the task stays RUNNING and the
     * interrupted-preparation reconcile records the same receipt, as after a takeover.
     */
    @ExceptionSafe @Deferred
    private void recordAgentPreparedBackend(String host, String resource, long capacity, String actor, Consumer<String> done) {
        Defer.guard(() -> done.accept("MEMORY_RESULT_UNKNOWN: PREPARATION_OUTCOME_UNCONFIRMED"));
        repository.recordPreparedBackend(host, resource, capacity);
        // The preparation reset the drained pool; a Host whose configuration still wants ZRAM activates it.
        repository.planAfterBackendPreparation(host, MemoryBackendPreparationRules.ACTION, actor, license());
        done.accept("success");
    }

    /** An apply sent before the preparation registered finishes first; the Agent would interleave the two. */
    private void afterApplyInFlight(String host, long deadline, Runnable then, Consumer<String> done) {
        if (!delivering.contains(host)) {
            then.run();
            return;
        }
        if (System.currentTimeMillis() > deadline) {
            done.accept("MEMORY_RESULT_CONVERGING: APPLY_IN_FLIGHT");
            return;
        }
        later(() -> afterApplyInFlight(host, deadline, then, done), 1);
    }

    private void sendPrepare(String host, Map<String, Object> command, long capacity, String actor, long deadline,
                             int failures, Consumer<String> done) {
        call(host, "writeback-backends", command,
                response -> preparationReplied(host, command, capacity, actor, deadline, failures, done, response));
    }

    /** The Agent's answer to one preparation request: bind the backend, ask again later, or finish. */
    @ExceptionSafe @Deferred
    void preparationReplied(String host, Map<String, Object> command, long capacity, String actor, long deadline,
                            int failures, Consumer<String> done, MemoryAgentResponse response) {
        // The Agent may be changing the disk; an answer that could not be handled leaves the task for the receipt reconcile.
        Defer.guard(() -> done.accept("MEMORY_RESULT_UNKNOWN: PREPARATION_OUTCOME_UNCONFIRMED"));
        if (response != null && response.isSuccess() && MemoryRepository.SUCCEEDED.equals(response.status)) {
            Object receipt = response.state == null ? null : response.state.get("maintenance");
            Object resource = receipt instanceof Map ? ((Map<?, ?>) receipt).get("backend_resource_uuid") : null;
            if (!(resource instanceof String) || ((String) resource).isEmpty()) {
                // A success without the backend cannot prove the disk unchanged; the receipt reconcile reads it again.
                done.accept("MEMORY_RESULT_UNKNOWN: PREPARATION_OUTCOME_UNCONFIRMED");
                return;
            }
            recordAgentPreparedBackend(host, (String) resource, capacity, actor, done);
            return;
        }
        boolean converging = response != null && response.isSuccess() && MemoryRepository.CONVERGING.equals(response.status);
        boolean unreachable = response == null || response.status == null;
        if (!converging && !(unreachable && failures + 1 < MemoryRepository.FAILURES_BEFORE_FAILED)) {
            if (unreachable) {
                done.accept("MEMORY_RESULT_UNKNOWN: PREPARATION_OUTCOME_UNCONFIRMED");
                return;
            }
            // The Agent refused this request on this Host; a step it could not complete is a failure, as is a
            // request that failed after its executor's checks, which the Agent answers with the request's receipt.
            boolean refused = MemoryRepository.FAILED.equals(response.status)
                    && response.reasonCode != null && !"BACKEND_MAINTENANCE_FAILED".equals(response.reasonCode)
                    && !(response.state != null && response.state.get("maintenance") instanceof Map);
            done.accept(refused ? "MEMORY_BACKEND_PREPARATION_INVALID: " + response.reasonCode
                    : "Failed: " + (response == null ? "AGENT_UNREACHABLE"
                    : response.reasonCode != null ? response.reasonCode : response.reason));
            return;
        }
        long delay = converging ? TimeUnit.SECONDS.toMillis(response.retryAfterSeconds == null ? 5
                : Math.max(1, response.retryAfterSeconds)) : MemoryRepository.retryDelay(failures + 1);
        if (System.currentTimeMillis() + delay > deadline) {
            done.accept("MEMORY_RESULT_UNKNOWN: PREPARATION_OUTCOME_UNCONFIRMED");
            return;
        }
        thdf.submitTimeoutTask(() -> sendPrepare(host, command, capacity, actor, deadline,
                converging ? 0 : failures + 1, done), TimeUnit.MILLISECONDS, delay);
    }

    /**
     * A committed standard configuration change gives every affected Host a
     * new generation. Re-enabling ZRAM is the configuration form of resuming
     * a drained Host.
     */
    @ExceptionSafe @Deferred
    public void standardConfigurationChanged(String resourceUuid, ZramChange change) {
        String key = resourceUuid == null ? GLOBAL_RESOURCE : resourceUuid;
        // A re-enable of the same resource still waiting for its Hosts is carried by this change.
        ZramChange zram = change.or(unplannedResources.remove(key));
        Defer.guard(() -> {
            unplannedResources.merge(key, zram, ZramChange::or);
            logger.error(String.format("Unable to list the Hosts of resource[%s] for its memory configuration; the next scan retries",
                    resourceUuid));
        });
        repository.standardConfigurationTargets(resourceUuid, zram).forEach(this::planConfiguration);
    }

    @ExceptionSafe @Deferred
    void planConfiguration(String host, ZramChange change) {
        // A retry keeps an earlier re-enable, so a drained Host still resumes.
        ZramChange zram = change.or(unplannedHosts.remove(host));
        Defer.guard(() -> {
            unplannedHosts.merge(host, zram, ZramChange::or);
            logger.error(String.format("Unable to plan the memory configuration of Host[%s]; the next scan retries", host));
        });
        // The Host lock rechecks control and effective configuration so a later pause cannot be overwritten.
        repository.planConfiguration(host, zram, "system:standard-config", license());
        if (destMaker.isManagedByUs(host)) {
            deliver(host);
        }
    }

    /** A committed configuration change is planned by the next scans, not left for a Host reconnect. */
    void planLicenseChange(Set<String> connected) {
        License now = license();
        if (lastLicense == now) {
            return;
        }
        // The first read reconciles Hosts this node already owns and has connected; later license changes also
        // include known disconnected Hosts so their plans retain the existing retry behavior.
        Collection<String> hosts = lastLicense == null ? connected : repository.hostsWithState();
        // A failed list read leaves lastLicense unchanged, so the next scan retries the license change.
        // A failed Host plan is retained by planConfiguration() in unplannedHosts.
        for (String host : hosts) {
            if (destMaker.isManagedByUs(host)) {
                planConfiguration(host, ZramChange.NONE);
            }
        }
        lastLicense = now;
    }

    void planUnplanned() {
        new HashMap<>(unplannedResources).forEach((key, zram) ->
                standardConfigurationChanged(GLOBAL_RESOURCE.equals(key) ? null : key, zram));
        new HashMap<>(unplannedHosts).forEach(this::planConfiguration);
    }

    private void writebackBackends(APIGetHostMemoryWritebackBackendsMsg msg) {
        repository.targets("Host", msg.getHostUuid());
        call(msg.getHostUuid(), "writeback-backends", command(msg.getHostUuid(), Platform.getUuid()), response -> {
            if (response == null || !response.isSuccess() || response.state == null
                    || !msg.getHostUuid().equals(response.hostUuid)
                    || !msg.getHostUuid().equals(response.state.get("hostUuid"))) {
                bus.replyErrorByMessageType(msg, MemoryErrors.error("MEMORY_BACKEND_QUERY_UNAVAILABLE",
                        "Writeback device observation unavailable; no storage was modified"));
                return;
            }
            ErrorableValue<MemoryWritebackBackendInventory> inventory = backendInventory(msg.getHostUuid(), response);
            if (!inventory.isSuccess()) {
                bus.replyErrorByMessageType(msg, MemoryErrors.error("MEMORY_BACKEND_QUERY_UNAVAILABLE",
                        "Writeback device observation is malformed; no storage was modified"));
                return;
            }
            APIGetHostMemoryWritebackBackendsReply reply = new APIGetHostMemoryWritebackBackendsReply();
            reply.setInventory(inventory.result);
            bus.reply(msg, reply);
        });
    }

    private void swapDisks(APIGetHostMemorySwapDisksMsg msg) {
        repository.targets("Host", msg.getHostUuid());
        call(msg.getHostUuid(), "swap-disks", command(msg.getHostUuid(), Platform.getUuid()), response -> {
            MemorySwapDiskInventory inventory = swapDiskObservation(msg.getHostUuid(), response);
            if (inventory == null) {
                bus.replyErrorByMessageType(msg, MemoryErrors.error("MEMORY_BACKEND_QUERY_UNAVAILABLE",
                        SWAP_DISK_QUERY_UNAVAILABLE));
                return;
            }
            APIGetHostMemorySwapDisksReply reply = new APIGetHostMemorySwapDisksReply();
            reply.setInventory(inventory);
            bus.reply(msg, reply);
        });
    }

    /**
     * The Hosts are queried as GetHostMemorySwapDisks, several at a time, each Agent call ending at its own timeout.
     * The reply is sent HOST_STEP_REPLY_MARGIN before the API times out, as a Cluster operation step is: a Host
     * that has not answered or not been asked by then is reported in hostErrors instead of being waited for.
     */
    private void swapDisks(APIGetMemorySwapDisksMsg msg) {
        if ((msg.getClusterUuid() == null) == (msg.getHostUuids() == null)
                || msg.getHostUuids() != null && msg.getHostUuids().isEmpty()) {
            throw new MemoryOperationException(MemoryErrors.error("MEMORY_INVALID_REQUEST",
                    "Specify either clusterUuid or a non-empty hostUuids"));
        }
        List<String> hosts = msg.getClusterUuid() != null ? repository.targets("Cluster", msg.getClusterUuid())
                : repository.summaryTargets(msg.getHostUuids(), null);
        long deadline = System.currentTimeMillis() + Math.max(msg.getTimeout() - HOST_STEP_REPLY_MARGIN, HOST_STEP_MIN_WAIT);
        Map<String, MemorySwapDiskInventory> inventories = new ConcurrentHashMap<>();
        Map<String, ErrorCode> errors = new ConcurrentHashMap<>();
        AtomicBoolean replied = new AtomicBoolean();
        Runnable reply = () -> {
            if (!replied.compareAndSet(false, true)) {
                return;
            }
            APIGetMemorySwapDisksReply answer = new APIGetMemorySwapDisksReply();
            for (String host : hosts) {
                MemorySwapDiskInventory inventory = inventories.get(host);
                if (inventory != null) {
                    answer.getInventories().add(inventory);
                } else {
                    answer.getHostErrors().put(host, errors.getOrDefault(host, MemoryErrors.error(
                            "MEMORY_BACKEND_QUERY_UNAVAILABLE", SWAP_DISK_QUERY_UNAVAILABLE + ": the Host did not answer before the API timeout")));
                }
            }
            bus.reply(msg, answer);
        };
        later(reply, Math.max(1, TimeUnit.MILLISECONDS.toSeconds(deadline - System.currentTimeMillis())));
        new While<>(hosts).step((host, next) -> {
            // Hosts not asked before the reply are reported as not answered.
            if (replied.get()) {
                next.done();
                return;
            }
            // The step ends once, also when the Agent callback or the call itself throws.
            AtomicBoolean stepped = new AtomicBoolean();
            Runnable done = () -> { if (stepped.compareAndSet(false, true)) { next.done(); } };
            try {
                call(host, "swap-disks", command(host, Platform.getUuid()), response -> {
                    try {
                        MemorySwapDiskInventory inventory = swapDiskObservation(host, response);
                        if (inventory != null) {
                            inventories.put(host, inventory);
                        } else {
                            // Why the Agent did not answer, such as AGENT_UNREACHABLE and the transport error.
                            String detail = SWAP_DISK_QUERY_UNAVAILABLE;
                            if (response != null && response.reasonCode != null) { detail += ": " + response.reasonCode; }
                            if (response != null && response.reason != null) { detail += ": " + response.reason; }
                            errors.put(host, MemoryErrors.error("MEMORY_BACKEND_QUERY_UNAVAILABLE", detail));
                        }
                    } finally {
                        done.run();
                    }
                });
            } catch (RuntimeException e) {
                logger.warn(String.format("Unable to query the swap disks of Host[%s]", host), e);
                errors.putIfAbsent(host, MemoryErrors.error("MEMORY_BACKEND_QUERY_UNAVAILABLE", SWAP_DISK_QUERY_UNAVAILABLE + ": " + e));
                done.run();
            }
        }, SWAP_DISK_QUERY_PARALLELISM).run(new WhileDoneCompletion(msg) {
            @Override public void done(ErrorCodeList ignored) { reply.run(); }
        });
    }

    /** The Host's swap disks from its Agent reply; null when the observation is unavailable or malformed. */
    private MemorySwapDiskInventory swapDiskObservation(String host, MemoryAgentResponse response) {
        ErrorableValue<MemorySwapDiskInventory> inventory = response == null || !response.isSuccess()
                || response.state == null ? null : swapDiskInventory(host, response);
        if (inventory == null || !inventory.isSuccess()) {
            return null;
        }
        // Batch preflight reads the same inventory. A migration can already reserve the disk before
        // the Agent takes its hold.
        List<String> reasons = inventory.result.getPreparationReasons();
        if (!reasons.contains("SWAP_DISK_MIGRATION_HELD") && repository.swapMigrationHeld(host)) {
            List<String> blocked = new ArrayList<>(reasons);
            blocked.add(0, "SWAP_DISK_MIGRATION_HELD");
            inventory.result.setPreparationReasons(blocked);
        }
        return inventory.result;
    }

    @ExceptionSafe
    ErrorableValue<MemorySwapDiskInventory> swapDiskInventory(String host, MemoryAgentResponse response) {
        return ErrorableValue.of(MemorySwapDiskInventory.fromAgentState(host, response.hostUuid, response.state));
    }

    /**
     * Prepares or disables the Host's swap disk in one Agent request; the Agent checks the disk and the Host again
     * and refuses what it cannot do. It holds the Host like a writeback preparation, so the two never interleave.
     */
    @Deferred
    private void swapDiskOperation(String host, MemoryHostOperationMsg msg, String actor, long deadline,
                                   Runnable accepted, Consumer<String> finish) {
        if (MemorySwapDiskRules.PREPARE.equals(msg.getAction()) && !repository.wantsSwap(host)) {
            throw new MemoryOperationException(MemoryErrors.error("MEMORY_BACKEND_PREPARATION_INVALID", "Select the swap reclaim backend before preparing a disk"));
        }
        // A migration holds the disks from its record on: the Agent's own hold is confirmed only seconds later.
        if (repository.swapMigrationHeld(host)) {
            throw new MemoryOperationException(MemoryErrors.error("SWAP_DISK_MIGRATION_HELD", "A VM is migrating its cold pages with this Host's swap disk"));
        }
        if (!preparing.add(host)) {
            throw new MemoryOperationException(MemoryErrors.error("MEMORY_HOST_BUSY", "A disk is already being prepared on this Host"));
        }
        Defer.guard(() -> preparing.remove(host));
        accepted.run();
        AtomicBoolean answered = new AtomicBoolean();
        Consumer<String> done = outcome -> {
            if (!answered.compareAndSet(false, true)) { return; }
            preparing.remove(host);
            deliver(host);
            finish.accept(outcome);
        };
        Map<String, Object> command = command(host, Platform.getUuid());
        boolean prepare = MemorySwapDiskRules.PREPARE.equals(msg.getAction());
        command.put("action", prepare ? "prepare" : "disable");
        if (prepare) {
            command.put("candidateId", msg.getCandidateId());
            // The administrator confirmed overwriting a disk with data by asking for it.
            command.put("overwrite", msg.isOverwrite());
        }
        afterApplyInFlight(host, deadline, () -> call(host, "swap-disks", command, response -> {
            String outcome = swapDiskOutcome(response);
            // Also after a failure: it may have come once the disk was already enabled or disabled.
            saveSwapDevices(host, response == null ? null : response.state);
            if (!"success".equals(outcome)) {
                done.accept(outcome);
                return;
            }
            if (prepare) {
                resumeAfterSwapDiskPreparation(host, actor);
            }
            sampleThen(host, () -> done.accept(outcome));
        }), done);
    }

    /**
     * The enabled swap disk ends the drain the administrator ran to switch the backend. When the platform cannot
     * record it, the Host stays drained and the administrator resumes it. A Host that waited for its swap disk is
     * sent its generation again now, not at its next retry.
     */
    @ExceptionSafe
    private void resumeAfterSwapDiskPreparation(String host, String actor) {
        repository.planAfterSwapDiskPreparation(host, actor, license());
        repository.resend(host);
    }

    /**
     * Releases the Host's writeback disk without preparing another one, resending while the Agent releases it.
     * ZRAM and writeback are off, or the Host reclaims to a swap disk, and the pool is drained first; the Agent
     * checks the Host again. It holds the Host like a preparation, so the two never interleave.
     */
    @Deferred
    private void releaseBackend(String host, long deadline, Runnable accepted, Consumer<String> finish) {
        if (!preparing.add(host)) {
            throw new MemoryOperationException(MemoryErrors.error("MEMORY_HOST_BUSY", "A disk is already being prepared on this Host"));
        }
        Defer.guard(() -> preparing.remove(host));
        if (!repository.runningTasks(Collections.singletonList(host), MemoryBackendPreparationRules.ACTION).isEmpty()) {
            throw new MemoryOperationException(MemoryErrors.error("MEMORY_HOST_BUSY",
                    "A writeback backend preparation on this Host still has an unconfirmed result"));
        }
        if (!repository.isConnected(host)) {
            throw new MemoryOperationException(MemoryErrors.error("MEMORY_BACKEND_PREPARATION_INVALID", "HOST_DISCONNECTED"));
        }
        String refusal = repository.backendReleaseRefusal(host);
        if (refusal != null) {
            throw new MemoryOperationException(MemoryErrors.error("MEMORY_BACKEND_PREPARATION_INVALID", refusal));
        }
        accepted.run();
        AtomicBoolean answered = new AtomicBoolean();
        Consumer<String> done = outcome -> {
            if (!answered.compareAndSet(false, true)) { return; }
            preparing.remove(host);
            deliver(host);
            finish.accept(outcome);
        };
        // Its resends carry the same operation, so the Agent advances the same release.
        Map<String, Object> command = command(host, Platform.getUuid());
        command.put("action", "release");
        afterApplyInFlight(host, deadline, () -> call(host, "writeback-backends", command,
                response -> releaseReplied(host, command, deadline, done, response)), done);
    }

    /** The Agent's answer to one release request: clear the Host's recorded backend, ask again later, or finish. */
    @ExceptionSafe @Deferred
    void releaseReplied(String host, Map<String, Object> command, long deadline, Consumer<String> done,
                        MemoryAgentResponse response) {
        Defer.guard(() -> done.accept("MEMORY_RESULT_UNKNOWN: RELEASE_OUTCOME_UNCONFIRMED"));
        boolean succeeded = response != null && response.isSuccess() && MemoryRepository.SUCCEEDED.equals(response.status);
        // A Host with no writeback disk left has nothing to release; only the record is cleared.
        if (succeeded || response != null && MemoryRepository.FAILED.equals(response.status)
                && "BACKEND_RELEASE_NOT_CONFIGURED".equals(response.reasonCode)) {
            repository.releasePreparedBackend(host);
            sampleThen(host, () -> done.accept("success"));
            return;
        }
        if (response == null || response.status == null) {
            done.accept("Failed: AGENT_UNREACHABLE");
            return;
        }
        if (!response.isSuccess() || !MemoryRepository.CONVERGING.equals(response.status)) {
            // A step the Agent could not complete is a failure; any other reason refused the request.
            boolean refused = response.reasonCode != null && !"BACKEND_MAINTENANCE_FAILED".equals(response.reasonCode);
            done.accept((refused ? "MEMORY_BACKEND_PREPARATION_INVALID: " : "Failed: ")
                    + (response.reasonCode != null ? response.reasonCode : response.reason));
            return;
        }
        long delay = TimeUnit.SECONDS.toMillis(response.retryAfterSeconds == null ? 5 : Math.max(1, response.retryAfterSeconds));
        if (System.currentTimeMillis() + delay > deadline) {
            done.accept("MEMORY_RESULT_CONVERGING: " + response.reasonCode);
            return;
        }
        thdf.submitTimeoutTask(() -> call(host, "writeback-backends", command,
                next -> releaseReplied(host, command, deadline, done, next)), TimeUnit.MILLISECONDS, delay);
    }

    /**
     * Records a sample taken after a disk operation, then goes on. A backend switch is judged by the stored sample,
     * and one taken while the Agent held the Host for the operation tells neither its pool nor its swap disk.
     */
    private void sampleThen(String host, Runnable next) {
        call(host, "state", command(host, Platform.getUuid()), sample -> {
            recordObservation(host, sample, round(String.format("Host[%s] memory observation", host), 1));
            next.run();
        });
    }

    /** Update the Host tag only from the value the Host reports after a disk operation. */
    void saveSwapDevices(String host, Map<String, Object> state) {
        Object swapDevices = state == null ? null : state.get("swapDevices");
        if (!(swapDevices instanceof String)) {
            logger.warn(String.format("Host[%s] did not report its swapDevices after a swap disk operation; preserving the last tag", host));
            return;
        }
        try {
            HostSystemTags.saveSwapDevices(host, (String) swapDevices);
        } catch (RuntimeException e) {
            logger.warn(String.format("Host[%s] swapDevices tag refresh failed after a swap disk operation", host), e);
        }
    }

    /** "success", or the reason the Agent refused or could not finish, as a memory error outcome. */
    static String swapDiskOutcome(MemoryAgentResponse response) {
        if (response != null && response.isSuccess() && MemoryRepository.SUCCEEDED.equals(response.status)) {
            return "success";
        }
        if (response == null || response.status == null) { return "Failed: AGENT_UNREACHABLE"; }
        String reason = response.reasonCode != null ? response.reasonCode : response.reason;
        // SWAP_DISK_COMMAND_FAILED and SWAP_DISK_REQUEST_FAILED are failures of a step, not refusals of the request.
        boolean refused = response.reasonCode != null && !response.reasonCode.startsWith("SWAP_DISK_COMMAND_FAILED")
                && !"SWAP_DISK_REQUEST_FAILED".equals(response.reasonCode);
        return (refused ? "MEMORY_BACKEND_PREPARATION_INVALID: " : "Failed: ") + reason
                + (response.details == null ? "" : " " + response.details);
    }

    /** The Agent inventory as the API shows it; an inventory the Agent malformed is an error value. */
    @ExceptionSafe
    ErrorableValue<MemoryWritebackBackendInventory> backendInventory(String host, MemoryAgentResponse response) {
        return ErrorableValue.of(MemoryWritebackBackendInventory.fromAgentState(host, response.hostUuid, response.state));
    }

    private void summary(APIGetMemorySummaryMsg msg) {
        APIGetMemorySummaryReply reply = new APIGetMemorySummaryReply();
        List<String> hosts = repository.summaryTargets(msg.getHostUuids(), msg.getZoneUuid());
        long now = System.currentTimeMillis();
        // Cached Agent metrics are not a fallback: an unavailable monitoring query fails the summary.
        MemoryHostSavingsSamples measured = hostMetricSamples(hosts, now);
        Map<String, Map<String, Object>> samples = measured.getHosts();
        List<MemoryStateVO> current = repository.allStates(hosts);
        List<MemoryStateVO> states = current.stream()
                .map(state -> MemoryMetricsPresentation.withSavings(state, samples.get(state.getHostUuid())))
                .collect(Collectors.toList());
        reply.setSummary(MemorySummaryRules.summarize(hosts, states, now));
        reply.getSummary().setReason(measured.getReason());
        if (msg.getHostUuids() != null) {
            reply.getSummary().setHosts(MemorySummaryRules.hostDetails(hosts, current, samples, now));
        }
        bus.reply(msg, reply);
    }

    private MemoryMetricsExtensionPoint metricProvider() {
        List<MemoryMetricsExtensionPoint> providers = pluginRgty.getExtensionList(MemoryMetricsExtensionPoint.class);
        return providers.size() == 1 ? providers.get(0) : null;
    }

    private MemoryHostSavingsSamples hostMetricSamples(List<String> hosts, long now) {
        MemoryMetricsExtensionPoint provider = hosts.isEmpty() ? null : metricProvider();
        MemoryHostSavingsSamples samples = provider == null ? null
                : provider.hostSavings(hosts, now, MemoryMetricsPresentation.DISPLAY_TTL_MILLIS);
        return samples == null ? new MemoryHostSavingsSamples(null, null) : samples;
    }

    @ExceptionSafe @Deferred
    void tick() {
        if (!ticking.compareAndSet(false, true)) {
            return;
        }
        Defer.defer(() -> ticking.set(false));
        Defer.guard(() -> logger.error("Memory optimization scan failed; the next scan retries"));
        long now = System.currentTimeMillis();
        Set<String> connected = new HashSet<>(repository.connectedHosts());
        planUnplanned();
        List<String> due = repository.dueHosts(now).stream()
                .filter(host -> connected.contains(host) && destMaker.isManagedByUs(host)).collect(Collectors.toList());
        MemoryLifecycleHooks.Round deliveries = round("Memory configuration delivery", due.size());
        for (String host : due) { deliver(host, deliveries); }
        completeWaiters();
        boolean observation = now - lastObservation >= TimeUnit.SECONDS.toMillis(30);
        if (observation) {
            if (lastObservation == 0) {
                clearTakenOverJobs();
            }
            lastObservation = now;
            observeRuntime(connected);
            // Each management node keeps the public state of the Hosts it manages, as it observes them.
            // A Host whose stored configuration cannot be read gets it written again by a new plan.
            for (String unreadable : repository.refreshHostStates(repository.hostsWithState().stream()
                    .filter(destMaker::isManagedByUs).collect(Collectors.toList()))) {
                planConfiguration(unreadable, ZramChange.NONE);
            }
            finishInterruptedPreparations();
        }
        recordUnrecordedPreparations();
        if (now - lastHistoryPurge >= HISTORY_PURGE_MILLIS) {
            lastHistoryPurge = now;
            repository.purgeHistory(now);
        }
        // Last: a license that cannot be read skips only this scan's license change.
        if (observation) {
            planLicenseChange(connected);
        }
    }

    /** Hosts observed per 30-second pass: every Host within two passes, so inside the display sample lifetime. */
    static int observationBatch(int hosts) {
        return Math.max(MIN_OBSERVATION_BATCH, (hosts + 1) / 2);
    }

    private void observeRuntime(Set<String> connected) {
        List<String> hosts = connected.stream().filter(destMaker::isManagedByUs).collect(Collectors.toList());
        List<String> batch = new ArrayList<>(observationCursor.next("global", hosts,
                observationBatch(hosts.size())));
        MemoryLifecycleHooks.Round observations = round("Memory observation", batch.size());
        for (String host : batch) { observe(host, observations); }
    }

    /** One round of Agent calls whose failures are logged once, as an error, by Host and reason. */
    private static MemoryLifecycleHooks.Round round(String what, int calls) {
        return new MemoryLifecycleHooks.Round(what, calls, logger::error);
    }

    /** Why an Agent call did not succeed, for a round's failures; never null, as null is a success there. */
    static String failure(MemoryAgentResponse response) {
        if (response == null) {
            return "AGENT_UNREACHABLE";
        }
        for (String reason : Arrays.asList(response.reasonCode, response.reason, response.getError(), response.status)) {
            if (reason != null && !reason.trim().isEmpty()) {
                return reason;
            }
        }
        return "INVALID_AGENT_RESPONSE";
    }

    /** A read-only state sample: public state, service events and VM bindings follow it. */
    void observe(String host) {
        observe(host, round(String.format("Host[%s] memory observation", host), 1));
    }

    @ExceptionSafe @Deferred
    void observe(String host, MemoryLifecycleHooks.Round round) {
        // A Host already being observed is observed by that call.
        if (host == null || host.trim().isEmpty() || !observingHosts.add(host)) {
            round.finished(host, null);
            return;
        }
        Defer.guard(() -> {
            observingHosts.remove(host);
            round.finished(host, "OBSERVATION_NOT_SENT");
        });
        call(host, "state", command(host, Platform.getUuid()), response -> recordObservation(host, response, round));
    }

    /** A read-only sample: public state, capability tags, VM bindings and migration holds follow it. */
    @ExceptionSafe @Deferred
    void recordObservation(String host, MemoryAgentResponse response, MemoryLifecycleHooks.Round round) {
        String[] failure = {"OBSERVATION_NOT_RECORDED"};
        Defer.defer(() -> {
            observingHosts.remove(host);
            round.finished(host, failure[0]);
        });
        if (response == null || !response.isSuccess() || response.state == null) {
            failure[0] = failure(response);
            return;
        }
        boolean accepted = repository.observe(host, response);
        if (accepted) {
            syncCapabilityTags(host, response.state);
            lifecycleHooks.reconcileObservedBindings(host, response);
            lifecycleHooks.reconcileUnknownMigrationHolds(host);
        }
        failure[0] = incompleteSample(response.state);
    }

    /** A sample the Agent could not complete counts as a failed observation; the Agent log names the cause. */
    static String incompleteSample(Map<String, Object> state) {
        if (Boolean.FALSE.equals(state.get("inventoryComplete"))) {
            return "VM_INVENTORY_INCOMPLETE";
        }
        Object zram = state.get("zram");
        return zram instanceof Map && "unknown".equals(((Map<?, ?>) zram).get("serviceState")) ? "SERVICE_STATE_UNKNOWN" : null;
    }

    /** The capabilities a sample reports as supported, or null when the Agent could not discover them. */
    static Set<String> supportedCapabilities(Map<String, Object> state) {
        Object value = state == null ? null : state.get("capabilities");
        if (!(value instanceof Map) || ((Map<?, ?>) value).get("supported") == null) {
            return null;
        }
        Map<?, ?> capabilities = (Map<?, ?>) value;
        return CAPABILITY_TAGS.keySet().stream().filter(key -> Boolean.TRUE.equals(capabilities.get(key)))
                .collect(Collectors.toCollection(TreeSet::new));
    }

    /**
     * Whether a sample sets (true) or removes (false) each capability tag; a capability it leaves out keeps its tag
     * as it is. Null when the Agent could not discover its capabilities.
     */
    static Map<String, Boolean> capabilityTagChanges(Map<String, Object> state) {
        Set<String> supported = supportedCapabilities(state);
        if (supported == null) {
            return null;
        }
        Map<String, Boolean> changes = new LinkedHashMap<>();
        CAPABILITY_TAGS.keySet().forEach(key -> changes.put(key, supported.contains(key)));
        if (MemoryRepository.zramSupported(state) && !supported.contains("zram")) {
            // A stopped service cannot qualify ZRAM, as after a drain: that is no verdict on ZRAM or writeback.
            changes.remove("zram");
            changes.remove("writeback");
        }
        return changes;
    }

    /** A Host has the tag of each capability it supports; unknown capabilities keep the tags as they are. */
    private void syncCapabilityTags(String host, Map<String, Object> state) {
        Map<String, Boolean> changes = capabilityTagChanges(state);
        if (changes == null || changes.equals(capabilityTags.get(host))) {
            return;
        }
        changes.forEach((key, supported) -> {
            SystemTag tag = CAPABILITY_TAGS.get(key);
            if (supported) {
                SystemTagCreator creator = tag.newSystemTagCreator(host);
                creator.inherent = false;
                creator.ignoreIfExisting = true;
                creator.create();
            } else {
                tag.delete(host);
            }
        });
        capabilityTags.put(host, changes);
    }

    private Map<String, Object> command(String host, String operation) {
        Map<String, Object> command = new LinkedHashMap<>();
        command.put("hostUuid", host); command.put("operationUuid", operation); return command;
    }

    /** Installs the save-then-apply handling of the VM memory configurations. */
    public void installVmMemoryConfiguration(ResourceConfigFacade configs) {
        vmConfiguration = new MemoryVmConfiguration(bus, thdf, repository, this);
        vmConfiguration.install(configs);
    }

    void checkConfigurationLicense() {
        if (license() != License.VALID) { throw new org.zstack.core.config.GlobalConfigException("A valid Cloud License is required for memory configuration changes"); }
    }

    void reconcileVmConfiguration(String vm, Consumer<MemoryAgentResponse> completion) {
        vmConfiguration.reconcile(vm, completion);
    }

    /** Runs a follow-up step off the callback thread after the given delay. */
    void later(Runnable task, long seconds) {
        thdf.submitTimeoutTask(task::run, TimeUnit.SECONDS, seconds);
    }

    void call(String host, String action, Map<String, Object> command, Consumer<MemoryAgentResponse> completion) {
        Map<String, Integer> communication = new LinkedHashMap<>();
        communication.put("requestBytes", AGENT_REQUEST_BYTES);
        communication.put("responseBytes", AGENT_RESPONSE_BYTES);
        communication.put("communicationSeconds", MemoryOptimizationGlobalConfig.positive(MemoryOptimizationGlobalConfig.COMMUNICATION_SECONDS, 30));
        if ("swap-disks".equals(action) && command.get("action") != null) {
            communication.put("communicationSeconds", Math.max(MemorySwapDiskRules.AGENT_SECONDS, communication.get("communicationSeconds")));
        } else if ("vm-efficiency".equals(action) && Boolean.FALSE.equals(command.get("ksmEnabled"))
                && ("check-ksm".equals(command.get("action")) || "set-ksm".equals(command.get("action")))) {
            // Up to 120s for the unmerge estimate, 15s for the Host lock and reply margin.
            communication.put("communicationSeconds", Math.max(180, communication.get("communicationSeconds")));
        }
        command = new LinkedHashMap<>(command); command.put("communication", communication);
        final Map<String, Object> dispatchedCommand = command;
        KVMHostAsyncHttpCallMsg msg = new KVMHostAsyncHttpCallMsg();
        msg.setHostUuid(host); msg.setPath("/memory/optimization/" + action); msg.setCommand(command);
        // Read-only observations must still be obtainable while the cached
        // KVMHost status is reconnecting.  KVMHost's normal status gate can
        // reject the HTTP call before it reaches the Agent, which otherwise
        // collapses into the misleading MEMORY_*_UNAVAILABLE envelope.
        if (readOnlyAgentQuery(action, command)) {
            msg.setNoStatusCheck(true);
        }
        msg.setTimeout(communication.get("communicationSeconds") * 1000L);
        bus.makeTargetServiceIdByResourceUuid(msg, HostConstant.SERVICE_ID, host);
        bus.send(msg, new CloudBusCallBack(msg) {
            @Override public void run(MessageReply reply) {
                MemoryAgentResponse response = null;
                if (!reply.isSuccess()) {
                    logger.warn(String.format("memory Agent call failed: host=%s, action=%s, error=%s",
                            host, action, reply.getError()));
                    response = transportFailure(dispatchedCommand, reply.getError() == null ? null : reply.getError().getDetails());
                } else if (reply instanceof KVMHostAsyncHttpCallReply) {
                    ErrorableValue<MemoryAgentResponse> decoded = agentResponse((KVMHostAsyncHttpCallReply) reply);
                    response = decoded.isSuccess() ? decoded.result : transportFailure(dispatchedCommand,
                            "Invalid Agent response: " + decoded.error.getDetails());
                }
                completion.accept(response);
            }
        });
    }

    /** The Agent's answer; one that is not a memory response is an error value. */
    @ExceptionSafe
    ErrorableValue<MemoryAgentResponse> agentResponse(KVMHostAsyncHttpCallReply reply) {
        return ErrorableValue.of(reply.toResponse(MemoryAgentResponse.class));
    }

    static boolean readOnlyAgentQuery(String action, Map<String, Object> command) {
        return "state".equals(action) || "accounting".equals(action)
                || ("writeback-backends".equals(action) && !command.containsKey("action") && !command.containsKey("generation"));
    }

    private static MemoryAgentResponse transportFailure(Map<String, Object> command, String reason) {
        MemoryAgentResponse response = new MemoryAgentResponse();
        Object operation = command.get("operationUuid");
        response.operationUuid = operation == null ? null : String.valueOf(operation);
        response.reasonCode = "AGENT_UNREACHABLE";
        response.reason = reason == null ? "Host transport rejected the request before Agent execution" : reason;
        response.setSuccess(false);
        response.setError(response.reason);
        return response;
    }
}
