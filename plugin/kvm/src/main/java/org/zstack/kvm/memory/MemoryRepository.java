package org.zstack.kvm.memory;

import com.google.gson.Gson;
import org.springframework.beans.factory.annotation.Autowired;
import org.zstack.core.Platform;
import org.zstack.core.cloudbus.EventFacade;
import org.zstack.core.config.GlobalConfig;
import org.zstack.core.config.GlobalConfigFacade;
import org.zstack.core.config.GlobalConfigVO;
import org.zstack.core.config.GlobalConfigVO_;
import org.zstack.resourceconfig.ResourceConfigFacade;
import org.zstack.resourceconfig.ResourceConfig;
import org.zstack.resourceconfig.ResourceConfigVO;
import org.zstack.resourceconfig.ResourceConfigVO_;
import org.zstack.core.db.DatabaseFacade;
import org.zstack.core.db.Q;
import org.zstack.core.db.SQL;
import org.zstack.core.db.SimpleQuery;
import org.zstack.core.db.UpdateQuery;
import org.zstack.core.db.SQLBatchWithReturn;
import org.zstack.header.allocator.HostCapacityVO;
import org.zstack.header.allocator.HostCapacityVO_;
import org.zstack.header.host.HostStatus;
import org.zstack.header.host.HostVO;
import org.zstack.header.host.HostVO_;
import org.zstack.header.cluster.ClusterVO;
import org.zstack.header.cluster.ClusterVO_;
import org.zstack.header.vo.ResourceVO;
import org.zstack.header.vo.ResourceVO_;
import org.zstack.header.vm.VmInstanceState;
import org.zstack.header.vm.VmInstanceVO;
import org.zstack.header.vm.VmInstanceVO_;
import org.zstack.kvm.KVMConstant;
import org.zstack.kvm.memory.MemoryStandardConfigurationCoordinator.ZramChange;
import org.zstack.utils.Utils;
import org.zstack.utils.gson.JSONObjectUtil;
import org.zstack.utils.logging.CLogger;

import javax.persistence.EntityManager;
import javax.persistence.LockModeType;
import javax.persistence.Tuple;
import java.util.*;
import java.util.concurrent.TimeUnit;
import java.util.function.Function;
import java.util.function.Supplier;
import java.util.stream.Collectors;

/**
 * Each Host has one desired configuration: the effective standard configs and
 * the operator's lifecycle control. A change increments its generation; the
 * owning management node resends that generation until the Agent applies it.
 */
public class MemoryRepository {
    private static final CLogger logger = Utils.getLogger(MemoryRepository.class);
    /** The wait after a failed configuration; each further failure doubles it, up to MAX_RETRY_MILLIS. */
    private static final long FIRST_RETRY_MILLIS = TimeUnit.SECONDS.toMillis(30);
    /** How long a finished memory optimization operation is kept. */
    static final long HISTORY_RETENTION_MILLIS = TimeUnit.DAYS.toMillis(7);
    static final String SUCCEEDED = "Succeeded";
    static final String RELEASED = "Released";
    static final String CONVERGING = "Converging";
    static final String FAILED = "Failed";
    static final String RUNNING = "Running";
    static final String SUPERSEDED = "Superseded";
    static final int FAILURES_BEFORE_FAILED = 5;
    /**
     * The Host drained its pool, but the writeback disk could not give back every page. Sending the generation again
     * does not bring that memory back: this answer ends the task at once, and an operator asking again is a new request.
     */
    static final String DRAIN_LOST_DATA = "DRAIN_BACKEND_READ_FAILED";

    /** Whether a valid Cloud License allows the optimization that a plan configures. */
    public enum License { VALID, MISSING }

    /** Who asked for a plan: an operator's request is recorded as a task even when nothing changed. */
    public enum Origin { OPERATOR, SYSTEM }

    /** Whether the Host is expected to run the ZRAM service: wanted by its configuration and supported. */
    enum ZramExpectation { RUNNING, NONE }

    /** A capacity change either sets a value or removes an override, leaving the inherited value. */
    private enum CapacityChange { SET_VALUE, REMOVE_OVERRIDE }
    /** Public state reasons for stored data that cannot be read. */
    static final String CONFIGURATION_UNREADABLE = "CONFIGURATION_UNREADABLE";
    static final String OBSERVATION_UNREADABLE = "OBSERVATION_UNREADABLE";
    /** Hosts refreshed in one transaction. */
    private static final int REFRESH_BATCH = 200;
    static final long MAX_RETRY_MILLIS = TimeUnit.MINUTES.toMillis(10);

    @Autowired private DatabaseFacade dbf;
    @Autowired private EventFacade evtf;
    @Autowired private GlobalConfigFacade gcf;
    @Autowired private ResourceConfigFacade rcf;
    private final MemoryStandardConfigAdapter standardConfigs = new MemoryStandardConfigAdapter();
    private static final Gson GSON = new Gson();

    protected <T> T transaction(Function<EntityManager, T> function) {
        return new SQLBatchWithReturn<T>() {
            @Override protected T scripts() { return function.apply(dbf.getEntityManager()); }
        }.execute();
    }

    static MemoryOperationException error(String code, String message) { return new MemoryOperationException(MemoryErrors.error(code, message)); }

    // ---------------------------------------------------------------- scope

    private void validateResource(EntityManager em, String scope, String resource) {
        String refusal = resourceRefusal(scope, resource);
        if (refusal != null) {
            throw error("MEMORY_INVALID_SCOPE", refusal);
        }
    }

    /** Why the resource of the scope cannot be targeted, or null when it can. */
    private static String resourceRefusal(String scope, String resource) {
        if ("Global".equals(scope)) {
            return "global".equals(resource) ? null : "Global resource must be global";
        }
        if ("Cluster".equals(scope)) {
            return KVMConstant.KVM_HYPERVISOR_TYPE.equals(clusterHypervisor(resource)) ? null : "Expected an existing KVM Cluster";
        }
        if ("Host".equals(scope)) {
            return KVMConstant.KVM_HYPERVISOR_TYPE.equals(hostHypervisor(resource)) ? null : "Expected an existing KVM Host";
        }
        if ("VM".equals(scope)) {
            return Q.New(VmInstanceVO.class).eq(VmInstanceVO_.uuid, resource).isExists() ? null : "VM does not exist";
        }
        return "Unknown memory scope";
    }

    private static boolean nonKvm(EntityManager em, String scope, String resource) {
        String type = "Host".equals(scope) ? hostHypervisor(resource) : "Cluster".equals(scope) ? clusterHypervisor(resource) : null;
        return type != null && !KVMConstant.KVM_HYPERVISOR_TYPE.equals(type);
    }

    private static String hostHypervisor(String host) {
        return Q.New(HostVO.class).select(HostVO_.hypervisorType).eq(HostVO_.uuid, host).findValue();
    }

    private static String clusterHypervisor(String cluster) {
        return Q.New(ClusterVO.class).select(ClusterVO_.hypervisorType).eq(ClusterVO_.uuid, cluster).findValue();
    }

    private static String hostCluster(String host) {
        return Q.New(HostVO.class).select(HostVO_.clusterUuid).eq(HostVO_.uuid, host).findValue();
    }

    private List<String> targets(EntityManager em, String scope, String resource) {
        validateResource(em, scope, resource);
        if ("Global".equals(scope)) {
            return Q.New(HostVO.class).select(HostVO_.uuid).eq(HostVO_.hypervisorType, KVMConstant.KVM_HYPERVISOR_TYPE)
                    .orderBy(HostVO_.uuid, SimpleQuery.Od.ASC).listValues();
        }
        if ("Host".equals(scope)) {
            return Collections.singletonList(resource);
        }
        if ("Cluster".equals(scope)) {
            return Q.New(HostVO.class).select(HostVO_.uuid).eq(HostVO_.clusterUuid, resource)
                    .eq(HostVO_.hypervisorType, KVMConstant.KVM_HYPERVISOR_TYPE).orderBy(HostVO_.uuid, SimpleQuery.Od.ASC).listValues();
        }
        String host = Q.New(VmInstanceVO.class).select(VmInstanceVO_.hostUuid).eq(VmInstanceVO_.uuid, resource).findValue();
        return host == null ? Collections.emptyList() : Collections.singletonList(host);
    }

    public List<String> targets(String scope, String resource) {
        return transaction(em -> targets(em, scope, resource));
    }

    public List<String> connectedHosts() {
        return transaction(em -> Q.New(HostVO.class).select(HostVO_.uuid).eq(HostVO_.hypervisorType, KVMConstant.KVM_HYPERVISOR_TYPE)
                .eq(HostVO_.status, HostStatus.Connected).orderBy(HostVO_.uuid, SimpleQuery.Od.ASC).listValues());
    }

    /** Connected KVM Hosts and those reconnecting, which are sent their generation once connected. */
    public List<String> connectedOrReconnectingHosts() {
        return transaction(em -> Q.New(HostVO.class).select(HostVO_.uuid).eq(HostVO_.hypervisorType, KVMConstant.KVM_HYPERVISOR_TYPE)
                .in(HostVO_.status, Arrays.asList(HostStatus.Connected, HostStatus.Connecting)).listValues());
    }

    public boolean isConnected(String host) {
        return transaction(em -> Q.New(HostVO.class).eq(HostVO_.uuid, host).eq(HostVO_.status, HostStatus.Connected).isExists());
    }

    public List<String> summaryTargets(List<String> requested, String zoneUuid) {
        if (requested != null && requested.isEmpty()) {
            return Collections.emptyList();
        }
        return transaction(em -> {
            List<String> hosts;
            if (requested == null) {
                hosts = targets(em, "Global", "global");
            } else {
                Set<String> selected = new LinkedHashSet<>(requested);
                hosts = Q.New(HostVO.class).select(HostVO_.uuid).eq(HostVO_.hypervisorType, KVMConstant.KVM_HYPERVISOR_TYPE)
                        .in(HostVO_.uuid, selected).orderBy(HostVO_.uuid, SimpleQuery.Od.ASC).listValues();
                // Recheck KVM eligibility and a resource deleted since API admission.
                if (hosts.size() != selected.size()) {
                    throw error("MEMORY_INVALID_SCOPE", "Expected an existing KVM Host");
                }
            }
            if (zoneUuid == null || hosts.isEmpty()) {
                return hosts;
            }
            return Q.New(HostVO.class).select(HostVO_.uuid).eq(HostVO_.zoneUuid, zoneUuid).in(HostVO_.uuid, hosts)
                    .orderBy(HostVO_.uuid, SimpleQuery.Od.ASC).listValues();
        });
    }

    public List<MemoryStateVO> allStates(List<String> hosts) {
        if (hosts == null || hosts.isEmpty()) {
            return Collections.emptyList();
        }
        return transaction(em -> Q.New(MemoryStateVO.class).in(MemoryStateVO_.hostUuid, hosts).list());
    }

    public MemoryStateVO state(String host) {
        return transaction(em -> em.find(MemoryStateVO.class, host));
    }

    /** Whether a full desired snapshot can retain writeback without changing its prepared backend. */
    boolean writebackAlreadyUsesConfiguredBackend(String host) {
        return transaction(em -> {
            MemoryStateVO state = em.find(MemoryStateVO.class, host);
            if (state == null || state.getState() == null) {
                return false;
            }
            Object backend = effectiveValues(em, host, hostCluster(host))
                    .get(MemoryStandardField.WRITEBACK_BACKEND_RESOURCE);
            return writebackAlreadyUsesConfiguredBackend(state, backend);
        });
    }

    static boolean writebackAlreadyUsesConfiguredBackend(MemoryStateVO state, Object configuredBackend) {
        if (state == null || state.getState() == null || !(configuredBackend instanceof String)) {
            return false;
        }
        Map<String, Object> observed = MemoryObservationRules.readJson(state.getState(), LinkedHashMap.class,
                String.format("Host[%s] stored memory observation is unreadable", state.getHostUuid()));
        Object writeback = observed == null ? null : observed.get("writeback");
        Object backend = writeback instanceof Map ? ((Map<?, ?>) writeback).get("backend") : null;
        Object resource = backend instanceof Map ? ((Map<?, ?>) backend).get("resource_uuid") : null;
        return writeback instanceof Map && Boolean.TRUE.equals(((Map<?, ?>) writeback).get("enabled"))
                && configuredBackend.equals(resource);
    }

    // ------------------------------------------------------- standard config

    /** Standard memory configuration is stored by GlobalConfig (no resource) or a Host/Cluster ResourceConfig. */
    private String standardScope(EntityManager em, String resourceUuid) {
        String scope = standardScopeOrNull(resourceUuid);
        if (scope == null) {
            throw error("MEMORY_INVALID_SCOPE", NOT_HOST_OR_CLUSTER);
        }
        return scope;
    }

    public static final String NOT_HOST_OR_CLUSTER = "Memory configuration requires a KVM Host or Cluster";

    /** Global, Host or Cluster; null for any other resource. */
    private static String standardScopeOrNull(String resourceUuid) {
        if (resourceUuid == null) {
            return "Global";
        }
        // Only the registry discriminator is needed; materializing JOINED
        // ResourceVO exceeds MariaDB's join limit in the full product.
        String resourceType = Q.New(ResourceVO.class).select(ResourceVO_.resourceType).eq(ResourceVO_.uuid, resourceUuid).findValue();
        if (HostVO.class.getSimpleName().equals(resourceType)) {
            return "Host";
        }
        if (org.zstack.header.cluster.ClusterVO.class.getSimpleName().equals(resourceType)) {
            return "Cluster";
        }
        return null;
    }

    private static MemoryStandardField.Scope scopeOf(String scope) {
        return "Global".equals(scope) ? MemoryStandardField.Scope.GLOBAL
                : "Cluster".equals(scope) ? MemoryStandardField.Scope.CLUSTER : MemoryStandardField.Scope.HOST;
    }

    /** Why a standard value cannot be stored on the resource, or null when it can. */
    public String standardChangeRefusal(MemoryStandardField field, String resourceUuid, String newValue) {
        return transaction(em -> {
            String scope = standardScopeOrNull(resourceUuid);
            if (scope == null) {
                return NOT_HOST_OR_CLUSTER;
            }
            if (!field.allows(scopeOf(scope))) {
                return field.path() + " does not support " + scope;
            }
            // The legacy host.ksm switch was settable on any Host or Cluster before memory optimization.
            if (field == MemoryStandardField.KSM_ENABLED && nonKvm(em, scope, resourceUuid)) {
                return null;
            }
            String resource = resourceUuid == null ? "global" : resourceUuid;
            String refusal = resourceRefusal(scope, resource);
            if (refusal == null && field == MemoryStandardField.RECLAIM_BACKEND) {
                return backendChangeRefusal(em, scope, resource,
                        MemoryStandardConfigCodec.decode(field.path(), newValue), CapacityChange.SET_VALUE);
            }
            if (refusal != null || (field != MemoryStandardField.ZRAM_LOGICAL_CAPACITY && field != MemoryStandardField.ZRAM_RAM_LIMIT)) {
                return refusal;
            }
            return capacityChangeRefusal(em, field, scope, resource, MemoryStandardConfigCodec.decode(field.path(), newValue));
        });
    }

    /** The first Host the changed capacity would leave with a RAM limit above its logical capacity. */
    private String capacityChangeRefusal(EntityManager em, MemoryStandardField field, String scope, String resource, Object value) {
        Object candidate = MemoryStandardConfigAdapter.isUnmanaged(value) ? null : value;
        Map<MemoryStandardField, Object> changes = new EnumMap<>(MemoryStandardField.class);
        changes.put(field, candidate);
        return capacityChangesRefusal(em, scope, resource, changes,
                candidate == null ? CapacityChange.REMOVE_OVERRIDE : CapacityChange.SET_VALUE);
    }

    /**
     * Why a reclaim backend change cannot be stored, or null. Memory compression and a swap disk never serve a
     * Host together: a Host moves to swap only once its fresh state proves no ZRAM pool is left, and back to
     * ZRAM only once it proves no swap disk is configured. Every Host whose effective backend changes is checked
     * and all refused Hosts are named.
     */
    private String backendChangeRefusal(EntityManager em, String scope, String resource, Object candidate,
            CapacityChange kind) {
        MemoryStandardField field = MemoryStandardField.RECLAIM_BACKEND;
        List<String> hosts = targets(em, scope, resource);
        if (hosts.isEmpty()) {
            return null;
        }
        Map<String, String> clusters = new HashMap<>();
        Set<String> resources = new LinkedHashSet<>(hosts);
        for (Tuple row : Q.New(HostVO.class).select(HostVO_.uuid, HostVO_.clusterUuid)
                .in(HostVO_.uuid, hosts).listTuple()) {
            clusters.put(row.get(0, String.class), row.get(1, String.class));
            if (row.get(1, String.class) != null) {
                resources.add(row.get(1, String.class));
            }
        }
        Map<String, Map<MemoryStandardField, Object>> overrides = standardConfigs.readOverridesOwn(em, resources);
        long now = System.currentTimeMillis();
        List<String> refused = new ArrayList<>();
        for (String host : hosts) {
            String cluster = clusters.get(host);
            boolean hostOwn = overrides.getOrDefault(host, Collections.emptyMap()).get(field) != null;
            boolean clusterOwn = cluster != null && overrides.getOrDefault(cluster, Collections.emptyMap()).get(field) != null;
            if ("Cluster".equals(scope) && hostOwn || "Global".equals(scope) && (hostOwn || clusterOwn)) {
                continue;
            }
            Object before = effectiveValues(host, cluster, overrides).get(field);
            Object after = kind == CapacityChange.REMOVE_OVERRIDE ? inheritedCapacityValue(field, scope, cluster, overrides) : candidate;
            if (backendName(before).equals(backendName(after))) {
                continue;
            }
            String why = backendSwitchRefusal(backendName(before), backendName(after), em.find(MemoryStateVO.class, host), now);
            if (why != null) {
                refused.add("Host " + host + ": " + why);
            }
        }
        return refused.isEmpty() ? null : "Memory compression and disk swap cannot serve a Host together; "
                + String.join("; ", refused);
    }

    private static String backendName(Object value) {
        return "swap".equals(value) ? "swap" : "zram";
    }

    /** Why a Host cannot move from one reclaim backend to the other now, or null. */
    static String backendSwitchRefusal(String before, String after, MemoryStateVO state, long now) {
        if (before.equals(after)) {
            return null;
        }
        if (state == null || !freshSample(state.getLastSampleTime(), now)) {
            return "its memory state is not current; reconnect the Host and retry";
        }
        Map<?, ?> observed = MemoryObservationRules.readJson(state.getState(), LinkedHashMap.class,
                String.format("Host[%s] stored memory observation is unreadable", state.getHostUuid()));
        if ("swap".equals(after)) {
            // The Agent reports a drained control only for a stopped service whose pool its native check
            // proves withdrawn and whose device is no longer swap. The drain keeps that empty pool for a
            // later rebuild, so it never reports the pool as none.
            boolean drained = observed != null && "drained".equals(observed.get("control"));
            return drained || MemoryLifecycleHooks.hasProvenNoPoolGeneration(state.getState()) ? null
                    : "MEMORY_SERVICE_NOT_STOPPED: drain memory optimization on the Host first, then switch";
        }
        return observed != null && observedWithoutSwapDisk(observed.get("reclaim")) ? null
                : "SWAP_DISK_ALREADY_CONFIGURED: disable the swap disk first";
    }

    /** The Agent reports a ZRAM backend, or nothing at all, only when no swap disk record exists. */
    static boolean observedWithoutSwapDisk(Object reclaim) {
        if (reclaim == null) {
            return true;
        }
        return reclaim instanceof Map && "zram".equals(((Map<?, ?>) reclaim).get("backend"))
                && ((Map<?, ?>) reclaim).get("reason") == null && ((Map<?, ?>) reclaim).get("reasons") == null;
    }

    /**
     * Whether the Host reclaims to a swap disk. A configuration made without a license names no backend:
     * the Host stays on the one it uses, and only its observation tells which.
     */
    static boolean usesSwapDisk(Map<?, ?> desired, Map<?, ?> observed) {
        Object backend = field(desired.get("reclaim"), "backend");
        return backend == null ? !observedWithoutSwapDisk(observed.get("reclaim")) : "swap".equals(backend);
    }

    /** Whether a VM migrating its cold pages to or from this Host's swap disk holds the disk. */
    public boolean swapMigrationHeld(String host) {
        return transaction(em -> {
            Long held = SQL.New("select count(m) from MemoryMigrationVO m where m.swapDirect = true"
                    + " and (m.sourceHostUuid = :host or m.targetHostUuid = :host) and m.status in (:held)", Long.class)
                    .param("host", host).param("held", Arrays.asList("Preparing", "Held")).find();
            return held != null && held > 0;
        });
    }

    /** The first Host whose effective capacity pair would violate the RAM-limit envelope. */
    private String capacityChangesRefusal(EntityManager em, String scope, String resource,
            Map<MemoryStandardField, Object> changes, CapacityChange kind) {
        List<String> hosts = targets(em, scope, resource);
        if (hosts.isEmpty()) {
            return null;
        }
        Map<String, String> clusters = new HashMap<>();
        Set<String> resources = new LinkedHashSet<>(hosts);
        for (Tuple row : Q.New(HostVO.class).select(HostVO_.uuid, HostVO_.clusterUuid)
                .in(HostVO_.uuid, hosts).listTuple()) {
            String host = row.get(0, String.class);
            String cluster = row.get(1, String.class);
            clusters.put(host, cluster);
            if (cluster != null) {
                resources.add(cluster);
            }
        }
        // Load all Host/Cluster overrides together, not once per Host while validating a global or Cluster change.
        Map<String, Map<MemoryStandardField, Object>> overrides = standardConfigs.readOverridesOwn(em, resources);
        Map<String, Long> capacities = new HashMap<>();
        for (Tuple row : Q.New(HostCapacityVO.class).select(HostCapacityVO_.uuid, HostCapacityVO_.totalPhysicalMemory)
                .in(HostCapacityVO_.uuid, hosts).listTuple()) {
            capacities.put(row.get(0, String.class), row.get(1, Long.class));
        }
        for (String host : hosts) {
            String cluster = clusters.get(host);
            Map<MemoryStandardField, Object> values = effectiveValues(host, cluster, overrides);
            boolean hostAffected = false;
            for (Map.Entry<MemoryStandardField, Object> change : changes.entrySet()) {
                MemoryStandardField changedField = change.getKey();
                boolean changedHostOwn = overrides.getOrDefault(host, Collections.emptyMap()).get(changedField) != null;
                boolean changedClusterOwn = cluster != null
                        && overrides.getOrDefault(cluster, Collections.emptyMap()).get(changedField) != null;
                boolean affected = "Host".equals(scope)
                        || "Cluster".equals(scope) && !changedHostOwn
                        || "Global".equals(scope) && !changedHostOwn && !changedClusterOwn;
                if (!affected) {
                    continue;
                }
                hostAffected = true;
                Object candidate = change.getValue();
                values.put(changedField, kind == CapacityChange.REMOVE_OVERRIDE
                        ? inheritedCapacityValue(changedField, scope, cluster, overrides) : candidate);
            }
            if (!hostAffected) {
                continue;
            }
            String refusal = MemoryStandardConfigurationCoordinator.capacityRefusal(
                    (Long) values.get(MemoryStandardField.ZRAM_LOGICAL_CAPACITY),
                    (Long) values.get(MemoryStandardField.ZRAM_RAM_LIMIT), capacities.get(host));
            if (refusal != null) {
                return refusal + " on Host " + host;
            }
        }
        return null;
    }

    /** Validate an API deletion before ResourceConfig removes a capacity or prepared-backend override. */
    public String capacityOverrideDeleteRefusal(String category, String name, String resourceUuid) {
        // Deleting the prepared backend is refused like updating it.
        for (MemoryStandardField recorded : MemoryStandardField.values()) {
            if (recorded.category().equals(category) && recorded.configName().equals(name)) {
                String refusal = MemoryStandardConfigurationCoordinator.configurationRefusal(recorded);
                if (refusal != null) {
                    return refusal;
                }
                break;
            }
        }
        MemoryStandardField backend = MemoryStandardField.RECLAIM_BACKEND;
        if (backend.category().equals(category) && backend.configName().equals(name)) {
            return transaction(em -> {
                String scope = standardScopeOrNull(resourceUuid);
                if (scope == null || resourceRefusal(scope, resourceUuid) != null || !backend.allows(scopeOf(scope))) {
                    return NOT_HOST_OR_CLUSTER;
                }
                return backendChangeRefusal(em, scope, resourceUuid, null, CapacityChange.REMOVE_OVERRIDE);
            });
        }
        MemoryStandardField field = capacityField(category, name);
        if (field == null) {
            return null;
        }
        return transaction(em -> {
            String scope = standardScopeOrNull(resourceUuid);
            if (scope == null || resourceRefusal(scope, resourceUuid) != null || !field.allows(scopeOf(scope))) {
                return NOT_HOST_OR_CLUSTER;
            }
            return capacityChangeRefusal(em, field, scope, resourceUuid, null);
        });
    }

    /** Validate the two global defaults as one operation before APIResetGlobalConfigMsg resets all globals. */
    public String capacityGlobalResetRefusal() {
        return transaction(em -> {
            Map<MemoryStandardField, Object> defaults = new EnumMap<>(MemoryStandardField.class);
            for (MemoryStandardField field : Arrays.asList(MemoryStandardField.ZRAM_LOGICAL_CAPACITY,
                    MemoryStandardField.ZRAM_RAM_LIMIT)) {
                String value = field.config().getDefaultValue();
                defaults.put(field, value == null || value.trim().isEmpty() ? null
                        : MemoryStandardConfigCodec.decode(field.path(), value));
            }
            String refusal = capacityChangesRefusal(em, "Global", "global", defaults, CapacityChange.SET_VALUE);
            return refusal != null ? refusal : backendChangeRefusal(em, "Global", "global", null, CapacityChange.REMOVE_OVERRIDE);
        });
    }

    /** Validate one GlobalConfig API update that restores a capacity setting to its default. */
    public String capacityGlobalUpdateRefusal(String category, String name, String value) {
        MemoryStandardField backend = MemoryStandardField.RECLAIM_BACKEND;
        // Restoring the default skips the GlobalConfig validators, which check every other backend change.
        if (backend.category().equals(category) && backend.configName().equals(name)
                && MemoryStandardConfigurationCoordinator.restoresDefault(backend, value)) {
            return transaction(em -> backendChangeRefusal(em, "Global", "global", null, CapacityChange.REMOVE_OVERRIDE));
        }
        MemoryStandardField field = capacityField(category, name);
        if (field == null || !(value == null || value.trim().isEmpty()
                || MemoryStandardConfigurationCoordinator.restoresDefault(field, value))) {
            return null;
        }
        return transaction(em -> capacityChangeRefusal(em, field, "Global", "global", null));
    }

    private static MemoryStandardField capacityField(String category, String name) {
        if (MemoryStandardField.ZRAM_LOGICAL_CAPACITY.category().equals(category)
                && MemoryStandardField.ZRAM_LOGICAL_CAPACITY.configName().equals(name)) {
            return MemoryStandardField.ZRAM_LOGICAL_CAPACITY;
        }
        if (MemoryStandardField.ZRAM_RAM_LIMIT.category().equals(category)
                && MemoryStandardField.ZRAM_RAM_LIMIT.configName().equals(name)) {
            return MemoryStandardField.ZRAM_RAM_LIMIT;
        }
        return null;
    }

    /** The KVM Hosts whose effective configuration a committed standard change may alter. */
    Map<String, ZramChange> standardConfigurationTargets(String resourceUuid, ZramChange change) {
        return transaction(em -> {
            String scope = standardScope(em, resourceUuid);
            Map<String, ZramChange> hosts = new LinkedHashMap<>();
            if (nonKvm(em, scope, resourceUuid)) {
                return hosts;
            }
            targets(em, scope, resourceUuid == null ? "global" : resourceUuid).forEach(host -> hosts.put(host, change));
            if (change == ZramChange.REENABLED && !hosts.isEmpty() && !"Host".equals(scope)) {
                // An override below the changed scope keeps the Host's effective switch and drain in place.
                String lowerScope = resourceUuid == null ? "(r.resourceUuid = h.uuid or r.resourceUuid = h.clusterUuid)"
                        : "r.resourceUuid = h.uuid and h.clusterUuid = :cluster";
                SQL overrides = SQL.New("select distinct h.uuid from HostVO h, ResourceConfigVO r where " + lowerScope
                        + " and h.hypervisorType = :kvm and r.category = :category and r.name = :name"
                        + " and trim(r.value) <> ''", String.class).param("kvm", KVMConstant.KVM_HYPERVISOR_TYPE)
                        .param("category", MemoryStandardField.ZRAM_ENABLED.category())
                        .param("name", MemoryStandardField.ZRAM_ENABLED.configName());
                if (resourceUuid != null) {
                    overrides.param("cluster", resourceUuid);
                }
                overrides.<String>list().forEach(host -> hosts.replace(host, ZramChange.NONE));
            }
            return hosts;
        });
    }

    /**
     * The most specific stored value of each field wins; none leaves the setting unmanaged.
     * The Host's and Cluster's overrides are read together under the Host's lock, so a concurrent
     * change is never planned over by an older read; GlobalConfig values are the node's own.
     */
    private Map<MemoryStandardField, Object> effectiveValues(EntityManager em, String host, String cluster) {
        Map<String, Map<MemoryStandardField, Object>> overrides = standardConfigs.readOverridesOwn(em,
                cluster == null ? Collections.singletonList(host) : Arrays.asList(host, cluster));
        return effectiveValues(host, cluster, overrides);
    }

    private Map<MemoryStandardField, Object> effectiveValues(String host, String cluster,
            Map<String, Map<MemoryStandardField, Object>> overrides) {
        Map<MemoryStandardField, Object> hostValues = overrides.getOrDefault(host, Collections.emptyMap());
        Map<MemoryStandardField, Object> clusterValues = cluster == null ? Collections.emptyMap()
                : overrides.getOrDefault(cluster, Collections.emptyMap());
        Map<MemoryStandardField, Object> values = new EnumMap<>(MemoryStandardField.class);
        for (MemoryStandardField field : MemoryStandardField.values()) {
            Object value = field.allows(MemoryStandardField.Scope.HOST) ? hostValues.get(field) : null;
            if (value == null && field.allows(MemoryStandardField.Scope.CLUSTER)) {
                value = clusterValues.get(field);
            }
            if (value == null && field.allows(MemoryStandardField.Scope.GLOBAL)) {
                value = standardConfigs.readGlobalOwn(gcf, field);
            }
            values.put(field, MemoryStandardConfigAdapter.isUnmanaged(value) ? null : value);
        }
        return values;
    }

    /** The capacity value a Host will inherit after deleting the changed Host or Cluster override. */
    private Object inheritedCapacityValue(MemoryStandardField field, String scope, String cluster,
            Map<String, Map<MemoryStandardField, Object>> overrides) {
        Object inherited;
        if ("Host".equals(scope) && cluster != null) {
            inherited = overrides.getOrDefault(cluster, Collections.emptyMap()).get(field);
            if (inherited == null) {
                inherited = standardConfigs.readGlobalOwn(gcf, field);
            }
        } else if ("Cluster".equals(scope) || "Host".equals(scope)) {
            inherited = standardConfigs.readGlobalOwn(gcf, field);
        } else {
            String defaultValue = field.config().getDefaultValue();
            inherited = defaultValue == null || defaultValue.trim().isEmpty() ? null
                    : MemoryStandardConfigCodec.decode(field.path(), defaultValue);
        }
        return MemoryStandardConfigAdapter.isUnmanaged(inherited) ? null : inherited;
    }

    Map<String, Object> desired(EntityManager em, String host, String control, License license) {
        Map<MemoryStandardField, Object> values = effectiveValues(em, host, hostCluster(host));
        Map<String, Object> ksm = new LinkedHashMap<>();
        ksm.put("enabled", values.get(MemoryStandardField.KSM_ENABLED));
        Map<String, Object> zram = new LinkedHashMap<>();
        Map<String, Object> writeback = new LinkedHashMap<>();
        // The legacy host.ksm switch stays license-free; memory optimization does not.
        if (license == License.VALID) {
            ksm.put("zeroPagesEnabled", values.get(MemoryStandardField.KSM_ZERO_PAGES));
            zram.put("enabled", values.get(MemoryStandardField.ZRAM_ENABLED));
            zram.put("logicalCapacityBytes", values.get(MemoryStandardField.ZRAM_LOGICAL_CAPACITY));
            zram.put("ramLimitBytes", values.get(MemoryStandardField.ZRAM_RAM_LIMIT));
            Object enabled = values.get(MemoryStandardField.WRITEBACK_ENABLED);
            // Writeback runs inside ZRAM on the Host's prepared backend; without either it stays off.
            boolean prepared = values.get(MemoryStandardField.WRITEBACK_BACKEND_RESOURCE) != null;
            boolean zramOn = Boolean.TRUE.equals(zram.get("enabled"));
            writeback.put("enabled", Boolean.TRUE.equals(enabled) && !(prepared && zramOn) ? Boolean.FALSE : enabled);
        } else {
            // Without a license ZRAM stops reclaiming; only a licensed none leaves it unmanaged.
            zram.put("enabled", Boolean.FALSE);
        }
        Map<String, Object> desired = new LinkedHashMap<>();
        if (license == License.VALID) {
            Object backend = values.get(MemoryStandardField.RECLAIM_BACKEND);
            desired.put("reclaim", Collections.singletonMap("backend", backend == null ? "zram" : backend));
            if ("swap".equals(backend)) {
                // Older Agents ignore reclaim.backend. Leave their running pool and tuning alone.
                zram.clear();
                writeback.clear();
            }
        }
        desired.put("control", control);
        desired.put("ksm", ksm);
        desired.put("zram", zram);
        desired.put("writeback", writeback);
        // Observation has its own service lifecycle; ZRAM control and reclaim gates do not drive it.
        Map<String, Object> hotMemory = new LinkedHashMap<>();
        hotMemory.put("enabled", values.get(MemoryStandardField.HOT_MEMORY_ENABLED));
        hotMemory.put("interval", values.get(MemoryStandardField.HOT_MEMORY_INTERVAL));
        desired.put("hotMemory", hotMemory);
        return desired;
    }

    // ------------------------------------------------------- generations

    /** A Host's generation to send, or null when its desired configuration is already delivered. */
    public static final class Delivery {
        public final String host;
        public final long generation;
        public final Map<String, Object> desired;
        Delivery(String host, long generation, Map<String, Object> desired) {
            this.host = host; this.generation = generation; this.desired = desired;
        }
    }

    /** The Host's state, locked; the first plan creates it, and a concurrent first plan waits for that row. */
    private MemoryStateVO lockState(EntityManager em, String host) {
        java.sql.Timestamp now = new java.sql.Timestamp(System.currentTimeMillis());
        em.createNativeQuery("INSERT IGNORE INTO MemoryStateVO (hostUuid, desiredRevision, status, control, failures, createDate, lastOpDate)"
                        + " VALUES (:hostUuid, 0, :status, 'active', 0, :now, :now)")
                .setParameter("hostUuid", host).setParameter("status", CONVERGING).setParameter("now", now)
                .executeUpdate();
        return em.find(MemoryStateVO.class, host, LockModeType.PESSIMISTIC_WRITE);
    }

    /** The generation a plan produced and, for an operation, the task that waits for it. */
    public static final class Planned {
        public final long generation;
        public final String task;
        Planned(long generation, String task) { this.generation = generation; this.task = task; }
    }

    /**
     * Recompute the desired configuration; a change starts a new generation.
     * An operator operation is always recorded as a task carrying its
     * generation, also when the configuration is already the desired one.
     */
    public Planned plan(String host, String control, String action, String actor, License license, Origin origin) {
        return transaction(em -> {
            validateResource(em, "Host", host);
            MemoryStateVO state = lockState(em, host);
            if (control != null) {
                state.setControl(control);
            }
            return planLocked(em, host, state, action, actor, license, origin);
        });
    }

    /** A configuration re-enable resumes only a still-drained Host whose locked effective config wants ZRAM. */
    Planned planConfiguration(String host, ZramChange change, String actor, License license) {
        return planWithDrainResume(host, "configure",
                change == ZramChange.REENABLED ? DrainResumePolicy.ALLOW_RESUME : DrainResumePolicy.KEEP_DRAINED, actor, license);
    }

    /** A completed backend preparation resumes only a still-drained Host whose current config wants ZRAM. */
    Planned planAfterBackendPreparation(String host, String action, String actor, License license) {
        return planWithDrainResume(host, action, DrainResumePolicy.ALLOW_RESUME, actor, license);
    }

    /** An enabled swap disk resumes only a still-drained Host whose current config reclaims to a swap disk. */
    Planned planAfterSwapDiskPreparation(String host, String actor, License license) {
        return transaction(em -> {
            validateResource(em, "Host", host);
            MemoryStateVO state = lockState(em, host);
            if (!shouldResumeAfterSwapDiskPreparation(state.getControl(),
                    effectiveValues(em, host, hostCluster(host)).get(MemoryStandardField.RECLAIM_BACKEND))) {
                return null;
            }
            state.setControl("active");
            return planLocked(em, host, state, "resume", actor, license, Origin.SYSTEM);
        });
    }

    static boolean shouldResumeAfterSwapDiskPreparation(String control, Object backend) {
        return "drained".equals(control) && "swap".equals(backend);
    }

    /** Whether this plan may bring a drained Host back when its effective config wants ZRAM. */
    private enum DrainResumePolicy { ALLOW_RESUME, KEEP_DRAINED }

    private Planned planWithDrainResume(String host, String action, DrainResumePolicy policy, String actor, License license) {
        return transaction(em -> {
            validateResource(em, "Host", host);
            MemoryStateVO state = lockState(em, host);
            boolean wantsZram = policy == DrainResumePolicy.ALLOW_RESUME && Boolean.TRUE.equals(
                    effectiveValues(em, host, hostCluster(host)).get(MemoryStandardField.ZRAM_ENABLED));
            boolean resume = shouldResumeAfterBackendPreparation(state.getControl(),
                    wantsZram ? ZramExpectation.RUNNING : ZramExpectation.NONE);
            if (resume) {
                state.setControl("active");
            }
            String plannedAction = resume && "configure".equals(action) ? "resume" : action;
            return planLocked(em, host, state, plannedAction, actor, license, Origin.SYSTEM);
        });
    }

    static boolean shouldResumeAfterBackendPreparation(String control, ZramExpectation zram) {
        return "drained".equals(control) && zram == ZramExpectation.RUNNING;
    }

    private Planned planLocked(EntityManager em, String host, MemoryStateVO state, String action,
                               String actor, License license, Origin origin) {
        String desired = GSON.toJson(desired(em, host, state.getControl(), license));
        boolean changed = !desired.equals(state.getDesired())
                || origin == Origin.OPERATOR && DRAIN_LOST_DATA.equals(state.getReason());
        if (changed) {
            long generation = state.getDesiredRevision() + 1;
            state.setDesiredRevision(generation); state.setDesired(desired);
            state.setStatus(CONVERGING); state.setReason(null); state.setFailures(0);
            state.setNextAttemptAt(System.currentTimeMillis());
            finishTasks(host, generation - 1, SUPERSEDED, "Superseded by generation " + generation);
        } else if (origin == Origin.OPERATOR && !CONVERGING.equals(state.getStatus())) {
            // An operator asking again resends the current generation, also to a Host that gave up.
            state.setStatus(CONVERGING); state.setFailures(0); state.setNextAttemptAt(System.currentTimeMillis());
        }
        String task = null;
        if (changed || origin == Origin.OPERATOR) {
            task = newTask(em, host, action, actor, state.getDesiredRevision(), CONVERGING);
        }
        em.flush();
        refreshHostState(em, state);
        return new Planned(state.getDesiredRevision(), task);
    }

    private static String newTask(EntityManager em, String host, String action, String actor, long generation, String status) {
        MemoryTaskVO task = new MemoryTaskVO();
        task.setUuid(Platform.getUuid()); task.setHostUuid(host); task.setAction(action);
        task.setActorUuid(actor); task.setStatus(status); task.setDesiredRevision(generation);
        em.persist(task);
        return task.getUuid();
    }

    /** A task that is finished by its caller rather than by a Host generation. */
    public String startTask(String host, String action, String actor, long generation) {
        return transaction(em -> newTask(em, host, action, actor, generation, RUNNING));
    }

    /** The Hosts' running tasks of the action: task UUID to Host UUID. */
    public Map<String, String> runningTasks(Collection<String> hosts, String action) {
        if (hosts.isEmpty()) {
            return Collections.emptyMap();
        }
        return transaction(em -> Q.New(MemoryTaskVO.class).in(MemoryTaskVO_.hostUuid, hosts).eq(MemoryTaskVO_.action, action)
                .eq(MemoryTaskVO_.status, RUNNING).<MemoryTaskVO>list().stream()
                .collect(Collectors.toMap(MemoryTaskVO::getUuid, MemoryTaskVO::getHostUuid)));
    }

    /** These tasks end Failed with the reason if they are still running; a task finished meanwhile keeps its result. */
    public void failRunningTasks(Collection<String> tasks, String reason) {
        if (tasks.isEmpty()) {
            return;
        }
        transaction(em -> {
            SQL.New(MemoryTaskVO.class).in(MemoryTaskVO_.uuid, tasks).eq(MemoryTaskVO_.status, RUNNING)
                    .set(MemoryTaskVO_.status, FAILED).set(MemoryTaskVO_.reason, trim(reason))
                    .set(MemoryTaskVO_.lastOpDate, new java.sql.Timestamp(System.currentTimeMillis())).update();
            return null;
        });
    }

    public void finishTask(String uuid, String status, String reason) {
        transaction(em -> {
            MemoryTaskVO task = em.find(MemoryTaskVO.class, uuid);
            if (task != null) {
                task.setStatus(status);
                task.setReason(trim(reason));
            }
            return null;
        });
    }

    public Map<String, MemoryTaskVO> tasks(Collection<String> uuids) {
        if (uuids.isEmpty()) {
            return Collections.emptyMap();
        }
        return transaction(em -> Q.New(MemoryTaskVO.class).in(MemoryTaskVO_.uuid, uuids).<MemoryTaskVO>list().stream()
                .collect(Collectors.toMap(MemoryTaskVO::getUuid, t -> t)));
    }

    boolean wantsSwap(String host) {
        return transaction(em -> "swap".equals(effectiveValues(em, host, hostCluster(host)).get(MemoryStandardField.RECLAIM_BACKEND)));
    }

    /** Whether the Host's last observation proves that no service-owned ZRAM pool remains. */
    public boolean hasProvenNoPool(String host) {
        MemoryStateVO state = state(host);
        return state != null && freshSample(state.getLastSampleTime(), System.currentTimeMillis())
                && MemoryLifecycleHooks.hasProvenNoPoolGeneration(state.getState());
    }

    static long retryDelay(int failures) {
        return Math.min(MAX_RETRY_MILLIS, FIRST_RETRY_MILLIS << Math.min(failures - 1, 10));
    }

    /** The Host must receive its generation again, for example after it reconnected. */
    public void resend(String host) {
        transaction(em -> {
            MemoryStateVO state = em.find(MemoryStateVO.class, host, LockModeType.PESSIMISTIC_WRITE);
            if (state == null || state.getDesired() == null) {
                return null;
            }
            state.setFailures(0); state.setNextAttemptAt(System.currentTimeMillis());
            if (!CONVERGING.equals(state.getStatus())) {
                state.setStatus(CONVERGING);
                state.setReason(null);
            }
            refreshHostState(em, state);
            return null;
        });
    }

    /**
     * The current delivery of a Host, if it needs one now. A Host waiting for its retry is sent again when
     * it is due, also when a plan that changed nothing asks for a delivery; a new generation, a resend and
     * an operator's request are due at once.
     */
    @SuppressWarnings("unchecked")
    public Delivery pending(String host) {
        List<MemoryTaskFailureEvent> events = new ArrayList<>();
        Delivery delivery = transaction(em -> {
            MemoryStateVO state = em.find(MemoryStateVO.class, host, LockModeType.PESSIMISTIC_WRITE);
            if (state == null || state.getDesired() == null || !CONVERGING.equals(state.getStatus())) {
                return null;
            }
            if (state.getNextAttemptAt() != null && state.getNextAttemptAt() > System.currentTimeMillis()) {
                return null;
            }
            Map<String, Object> desired = JSONObjectUtil.toObject(state.getDesired(), LinkedHashMap.class);
            // Each capacity value passed the API check alone; two concurrent changes can still store an invalid pair.
            HostCapacityVO capacity = em.find(HostCapacityVO.class, host);
            String refusal = capacityRefusal(desired, capacity == null ? null : capacity.getTotalPhysicalMemory());
            if (refusal != null) {
                state.setStatus(FAILED); state.setReason(trim(refusal)); state.setNextAttemptAt(null);
                events.addAll(finishTasks(host, state.getDesiredRevision(), FAILED, trim(refusal)));
                refreshHostState(em, state);
                return null;
            }
            return new Delivery(host, state.getDesiredRevision(), desired);
        });
        for (MemoryTaskFailureEvent event : events) {
            evtf.fire(MemoryTaskFailureEvent.PATH, event);
        }
        return delivery;
    }

    /** Why the ZRAM capacity pair of a desired configuration cannot be applied, by the rule the API checks. */
    static String capacityRefusal(Map<?, ?> desired, Long hostMemory) {
        Object zram = desired.get("zram");
        if (!(zram instanceof Map)) {
            return null;
        }
        return MemoryStandardConfigurationCoordinator.capacityRefusal(
                MemoryObservationRules.exactLong(((Map<?, ?>) zram).get("logicalCapacityBytes")),
                MemoryObservationRules.exactLong(((Map<?, ?>) zram).get("ramLimitBytes")), hostMemory);
    }

    public List<String> dueHosts(long now) {
        return transaction(em -> Q.New(MemoryStateVO.class).select(MemoryStateVO_.hostUuid).eq(MemoryStateVO_.status, CONVERGING)
                .lte(MemoryStateVO_.nextAttemptAt, now).orderBy(MemoryStateVO_.nextAttemptAt, SimpleQuery.Od.ASC).listValues());
    }

    /** The outcome of one delivery: Succeeded, Converging (resend later) or Failed. */
    public static final class Outcome {
        public final String status;
        public final String reason;
        public final long generation;
        Outcome(String status, String reason, long generation) {
            this.status = status; this.reason = reason; this.generation = generation;
        }
    }

    /**
     * Records an Agent apply result for a generation. A result for an older
     * generation, or one from a boot the Host has left, is ignored; failures
     * back off and become Failed after five.
     */
    public Outcome record(String host, long generation, MemoryAgentResponse response) {
        List<MemoryTaskFailureEvent> events = new ArrayList<>();
        List<Supplier<List<MemoryCanonicalEvents.HostMemoryOptimizationServiceStateChangedData>>> serviceEvents = new ArrayList<>();
        Outcome outcome = transaction(em -> {
            MemoryStateVO state = em.find(MemoryStateVO.class, host, LockModeType.PESSIMISTIC_WRITE);
            if (state == null || state.getDesiredRevision() != generation) {
                return null;
            }
            // A reply delivered after the Host rebooted says nothing of the new boot; the generation is sent again.
            if (fromEarlierBoot(state, response)) {
                return null;
            }
            long now = System.currentTimeMillis();
            // An apply reply is a sample too: a service the apply started again is reported like an observed one.
            Observation observation = observe(state, response, now);
            serviceEvents.add(observation.serviceEvents);
            if (observation.sample == SampleResult.STALE) {
                // A newer observation was stored: this reply cannot confirm the generation, which is sent again.
                return null;
            }
            String status = response == null ? null : response.status;
            String reason = response == null ? "AGENT_UNREACHABLE"
                    : response.reasonCode != null ? response.reasonCode : response.reason;
            if (SUCCEEDED.equals(status) && response.isSuccess() && swapMissing(desired(state), response.state)) {
                // An older Agent can acknowledge a generation without recognizing the requested backend:
                // counted as a failed attempt, so an Agent that never enables it ends as Failed.
                status = FAILED;
                reason = "SWAP_DISK_NOT_ENABLED";
            }
            if (SUCCEEDED.equals(status) && response.isSuccess()) {
                state.setAppliedRevision(generation); state.setStatus(SUCCEEDED); state.setReason(null);
                state.setFailures(0); state.setNextAttemptAt(null);
                finishTasks(host, generation, SUCCEEDED, null);
            } else if (response != null && "STALE_GENERATION".equals(response.reasonCode)
                    && hostGeneration(response) != null && hostGeneration(response) >= generation) {
                // The Host took a later generation before this record existed, e.g. it was re-added;
                // continue numbering above it so the Host accepts the current configuration.
                state.setDesiredRevision(hostGeneration(response) + 1);
                for (MemoryTaskVO task : waitingTasks(host, generation)) {
                    if (task.getDesiredRevision() == generation) {
                        task.setDesiredRevision(state.getDesiredRevision());
                    }
                }
                state.setStatus(CONVERGING); state.setReason(null); state.setFailures(0);
                state.setNextAttemptAt(now);
            } else if (CONVERGING.equals(status) && response.isSuccess()) {
                long retry = response.retryAfterSeconds == null ? 5 : Math.max(1, response.retryAfterSeconds);
                state.setStatus(CONVERGING); state.setReason(trim(reason));
                state.setNextAttemptAt(now + TimeUnit.SECONDS.toMillis(retry));
            } else {
                int failures = DRAIN_LOST_DATA.equals(reason) ? FAILURES_BEFORE_FAILED : state.getFailures() + 1;
                state.setFailures(failures); state.setReason(trim(reason));
                if (failures >= FAILURES_BEFORE_FAILED) {
                    state.setStatus(FAILED); state.setNextAttemptAt(null);
                    events.addAll(finishTasks(host, generation, FAILED, trim(reason)));
                    serviceEvents.add(() -> MemoryObservationRules.zramNotRunning(response, state));
                } else {
                    state.setStatus(CONVERGING);
                    state.setNextAttemptAt(now + retryDelay(failures));
                }
            }
            refreshHostState(em, state);
            return new Outcome(state.getStatus(), state.getReason(), generation);
        });
        fire(serviceEvents);
        for (MemoryTaskFailureEvent event : events) { evtf.fire(MemoryTaskFailureEvent.PATH, event); }
        return outcome;
    }

    List<MemoryTaskVO> waitingTasks(String host, long throughRevision) {
        return Q.New(MemoryTaskVO.class).eq(MemoryTaskVO_.hostUuid, host)
                .lte(MemoryTaskVO_.desiredRevision, throughRevision).eq(MemoryTaskVO_.status, CONVERGING).list();
    }

    private List<MemoryTaskFailureEvent> finishTasks(String host, long generation, String status, String reason) {
        List<MemoryTaskFailureEvent> events = new ArrayList<>();
        for (MemoryTaskVO task : waitingTasks(host, generation)) {
            task.setStatus(status); task.setReason(reason);
            if (FAILED.equals(status) && task.getDesiredRevision() == generation) {
                events.add(MemoryTaskFailureEvent.fromTask(task));
            }
        }
        return events;
    }

    /** The latest generation the Host took, applied or only accepted, or null when it names none. */
    static Long hostGeneration(MemoryAgentResponse response) {
        Long applied = response.appliedGeneration, accepted = response.acceptedGeneration;
        if (applied == null) {
            return accepted;
        }
        return accepted == null ? applied : Math.max(applied, accepted);
    }

    /** Stores a read-only Agent observation; a newer generation on the Host triggers a resend. */
    public boolean observe(String host, MemoryAgentResponse response) {
        List<Supplier<List<MemoryCanonicalEvents.HostMemoryOptimizationServiceStateChangedData>>> serviceEvents = new ArrayList<>();
        boolean[] capabilitiesAccepted = {false};
        transaction(em -> {
            MemoryStateVO state = em.find(MemoryStateVO.class, host, LockModeType.PESSIMISTIC_WRITE);
            // Without a stored sample there is no stale-order comparison to reject the response against.
            if (state == null) {
                capabilitiesAccepted[0] = true;
                return null;
            }
            Observation observation = observe(state, response, System.currentTimeMillis());
            capabilitiesAccepted[0] = observation.sample != SampleResult.STALE;
            serviceEvents.add(observation.serviceEvents);
            if (observation.sample == SampleResult.ACCEPTED) {
                followPreparedBackend(em, host, response);
            }
            Object applied = response == null || response.state == null ? null : response.state.get("appliedGeneration");
            if (observation.sample == SampleResult.ACCEPTED && SUCCEEDED.equals(state.getStatus())
                    && response != null && response.isSuccess() && response.state != null
                    && (!(applied instanceof Number && ((Number) applied).longValue() == state.getDesiredRevision())
                    || drifted(desired(state), response.state))) {
                // The Host no longer reports the delivered generation (e.g. it was reinstalled)
                // or no longer matches it (e.g. its service stopped): send it again.
                state.setStatus(CONVERGING); state.setReason("HOST_DRIFTED"); state.setFailures(0);
                state.setNextAttemptAt(System.currentTimeMillis());
            }
            refreshHostState(em, state);
            return null;
        });
        fire(serviceEvents);
        return capabilitiesAccepted[0];
    }

    /**
     * Stores the sample under the Host's row lock. The service changes from the sample it replaces are worked
     * out after the commit, so a failure there or in sending them reaches the caller and keeps the sample.
     */
    private static final class Observation {
        final SampleResult sample;
        final Supplier<List<MemoryCanonicalEvents.HostMemoryOptimizationServiceStateChangedData>> serviceEvents;
        Observation(SampleResult sample,
                    Supplier<List<MemoryCanonicalEvents.HostMemoryOptimizationServiceStateChangedData>> serviceEvents) {
            this.sample = sample; this.serviceEvents = serviceEvents;
        }
    }

    /** A stored sample, a reply carrying none (its capabilities still count), or an older sample that is dropped. */
    private enum SampleResult { ACCEPTED, NO_SAMPLE, STALE }

    private static Observation observe(
            MemoryStateVO state, MemoryAgentResponse response, long now) {
        // Only a sample carries its time; a reply whose observation failed (only a reason) keeps the last sample.
        Object sampled = response == null || response.state == null ? null : response.state.get("sampleTime");
        if (!(sampled instanceof Number)) {
            return new Observation(SampleResult.NO_SAMPLE, Collections::emptyList);
        }
        Map<String, Object> previousObservation = state.getState() == null ? null : MemoryObservationRules.readJson(
                state.getState(), LinkedHashMap.class, String.format(
                        "Host[%s] stored memory observation is unreadable; its sample order is not checked",
                        state.getHostUuid()));
        Long previousSampleTime = previousObservation == null ? null
                : MemoryObservationRules.exactLong(previousObservation.get("sampleTime"));
        // The Host clock orders the samples of one boot; lastSampleTime is the management node's receive time.
        // A clock reset by a reboot does not order two boots: a sample of another boot replaces the stored one.
        // An apply reply of another boot only gets here when fromEarlierBoot() did not drop it.
        if (previousSampleTime != null && ((Number) sampled).longValue() < previousSampleTime
                && sameBoot(previousObservation, response.state)) {
            return new Observation(SampleResult.STALE, Collections::emptyList);
        }
        String previous = state.getState();
        Object knownKills = previousObservation == null ? null : previousObservation.get("oomKilledVms");
        if (knownKills != null && response.state.get("oomKilledVms") == null && sameBoot(previousObservation, response.state)) {
            // Out of memory the Host may not read its kernel log; the kills known before stay known.
            response.state.put("oomKilledVms", knownKills);
        }
        state.setState(GSON.toJson(response.state));
        state.setLastSampleTime(now);
        Object capabilities = response.state.get("capabilities");
        if (capabilities instanceof Map) {
            state.setCapabilities(GSON.toJson(capabilities));
        }
        return new Observation(SampleResult.ACCEPTED,
                () -> MemoryObservationRules.serviceEvents(state.getHostUuid(), response, state, previous, now));
    }

    private static boolean sameBoot(Map<String, Object> stored, Map<String, Object> sample) {
        return stored == null || Objects.equals(stored.get("bootId"), sample.get("bootId"));
    }

    /**
     * An apply reply of another boot than the stored sample's. Host clocks do not order two boots, so the
     * reply's time cannot tell an earlier boot from a later one; only the boot the read-only observation
     * recorded is current. A new boot's reply waits for that observation; the generation is sent again meanwhile.
     */
    @SuppressWarnings("unchecked")
    private static boolean fromEarlierBoot(MemoryStateVO state, MemoryAgentResponse response) {
        Object sampled = response == null || response.state == null ? null : response.state.get("sampleTime");
        if (!(sampled instanceof Number)) {
            return false;
        }
        Map<String, Object> stored = state.getState() == null ? null : MemoryObservationRules.readJson(state.getState(),
                LinkedHashMap.class, String.format("Host[%s] stored memory observation is unreadable", state.getHostUuid()));
        return stored != null && stored.get("bootId") != null && !sameBoot(stored, response.state);
    }

    private void fire(List<Supplier<List<MemoryCanonicalEvents.HostMemoryOptimizationServiceStateChangedData>>> serviceEvents) {
        for (Supplier<List<MemoryCanonicalEvents.HostMemoryOptimizationServiceStateChangedData>> changes : serviceEvents) {
            for (MemoryCanonicalEvents.HostMemoryOptimizationServiceStateChangedData event : changes.get()) {
                evtf.fire(MemoryCanonicalEvents.HOST_MEMORY_OPTIMIZATION_SERVICE_STATE_CHANGED_PATH, event);
            }
        }
    }

    // ------------------------------------------------------ public state

    /** Hosts removed after a failed add, or while a migration still holds them, keep their internal record. */
    public List<String> hostsWithState() {
        return transaction(em -> SQL.New("select s.hostUuid from MemoryStateVO s, HostVO h where h.uuid = s.hostUuid",
                String.class).list());
    }

    /**
     * Recompute the public state from freshness; observation writes refresh it as they happen.
     * Returns the Hosts whose stored configuration cannot be read; the caller plans them again.
     */
    public List<String> refreshHostStates(Collection<String> hosts) {
        List<String> all = new ArrayList<>(new LinkedHashSet<>(hosts));
        List<String> unreadable = new ArrayList<>();
        for (int from = 0; from < all.size(); from += REFRESH_BATCH) {
            List<String> batch = all.subList(from, Math.min(all.size(), from + REFRESH_BATCH));
            unreadable.addAll(transaction(em -> refreshHostStates(em, batch)));
        }
        return unreadable;
    }

    /**
     * The batch takes the Host state locks that record() and observe() take, in Host order, before it reads the public
     * rows; a result committed in between is then read, not overwritten.
     */
    List<String> refreshHostStates(EntityManager em, List<String> hosts) {
        List<MemoryStateVO> states = em.createQuery("select s from MemoryStateVO s where s.hostUuid in (:hosts)"
                + " order by s.hostUuid", MemoryStateVO.class).setParameter("hosts", hosts)
                .setLockMode(LockModeType.PESSIMISTIC_WRITE).getResultList();
        Map<String, HostMemoryStateVO> rows = new HashMap<>();
        for (HostMemoryStateVO row : em.createQuery("select s from HostMemoryStateVO s where s.hostUuid in (:hosts)",
                HostMemoryStateVO.class).setParameter("hosts", hosts).getResultList()) {
            rows.put(row.getHostUuid(), row);
        }
        List<String> unreadable = new ArrayList<>();
        for (MemoryStateVO state : states) {
            if (!refreshHostState(em, state, rows.get(state.getHostUuid()))) {
                unreadable.add(state.getHostUuid());
            }
        }
        return unreadable;
    }

    private void refreshHostState(EntityManager em, MemoryStateVO state) {
        refreshHostState(em, state, em.find(HostMemoryStateVO.class, state.getHostUuid()));
    }

    /** Returns false when the stored configuration cannot be read. */
    @SuppressWarnings("unchecked")
    boolean refreshHostState(EntityManager em, MemoryStateVO state, HostMemoryStateVO existing) {
        HostMemoryStateVO row = existing;
        boolean created = row == null;
        if (created) {
            row = new HostMemoryStateVO();
            row.setHostUuid(state.getHostUuid());
        }
        Map<String, Object> observed = Collections.emptyMap();
        boolean observationUnreadable = false;
        long now = System.currentTimeMillis();
        boolean fresh = freshSample(state.getLastSampleTime(), now);
        if (fresh && state.getState() != null) {
            Map<String, Object> read = MemoryObservationRules.readJson(state.getState(), LinkedHashMap.class, String.format(
                    "Host[%s] stored memory observation is unreadable; it is shown as Unknown", state.getHostUuid()));
            observationUnreadable = read == null;
            observed = observationUnreadable ? Collections.emptyMap() : read;
        }
        Map<String, Object> desired = storedDesired(state);
        boolean zramWanted = desired != null && Boolean.TRUE.equals(field(desired.get("zram"), "enabled"));
        // An unreadable configuration is planned again; until then the Host is not shown as Applied.
        row.setStatus(desired == null ? CONVERGING : publicStatus(state));
        String reason = desired == null ? CONFIGURATION_UNREADABLE : state.getReason();
        if (reason == null && observationUnreadable) {
            reason = OBSERVATION_UNREADABLE;
        }
        if (reason == null && !zramSupported(observed)) {
            // Said whether or not ZRAM is wanted: a Host that cannot run it never gets the switch turned on,
            // so the missing precondition is shown with the switch off too.
            Object code = field(observed.get("capabilities"), "zramReasonCode");
            if (code == null || "".equals(code)) {
                // An unsupported Host gives only its overall reason.
                code = field(observed.get("capabilities"), "reasonCode");
            }
            reason = code == null || "".equals(code) ? "ZRAM_UNSUPPORTED" : "ZRAM_UNSUPPORTED: " + code;
        }
        if (reason == null) {
            // A lost writeback disk is a fault of the running Host, not of the delivered configuration.
            reason = MemoryObservationRules.writebackBackendFault(desired, observed);
        }
        row.setReason(trim(reason));
        boolean swapDisk = desired != null && usesSwapDisk(desired, observed);
        boolean swapBackend = swapDisk && "active".equals(desired.get("control"));
        String featureState = featureState(observed,
                zramWanted && zramSupported(observed) ? ZramExpectation.RUNNING : ZramExpectation.NONE, swapBackend);
        // The Agent of a Host with a swap disk always reports the drained ZRAM pool; the swap disk of a paused
        // Host can still hold data.
        boolean swapPaused = desired != null && "paused".equals(desired.get("control")) && "Drained".equals(featureState)
                && !observedWithoutSwapDisk(observed.get("reclaim"));
        row.setFeatureState(swapPaused ? "Paused" : featureState);
        row.setZramState(zramState(observed, desired, row.getStatus()));
        row.setAllowedActions(allowedActions(state.getControl(), state.getStatus(), observed, swapBackend));
        row.setLastObservedAt(state.getLastSampleTime());
        row.setSwapDirectCapability(swapDirectCapability(observed, MemoryLifecycleHooks.reclaiming(observed, row.getZramState()),
                swapDisk));
        if (created) {
            em.persist(row);
        }
        return desired != null;
    }

    /** Applied, Applying (sent, no answer yet), Converging (waiting or retrying) or Failed. */
    static String publicStatus(MemoryStateVO state) {
        if (SUCCEEDED.equals(state.getStatus())) {
            return "Applied";
        }
        if (FAILED.equals(state.getStatus())) {
            return FAILED;
        }
        return state.getReason() == null ? "Applying" : CONVERGING;
    }

    private static boolean freshSample(Long sampleTime, long now) {
        return sampleTime != null && sampleTime <= now
                && sampleTime > now - MemoryMetricsPresentation.DISPLAY_TTL_MILLIS;
    }

    private static Map<String, Object> desired(MemoryStateVO state) {
        Map<String, Object> desired = storedDesired(state);
        return desired == null ? Collections.emptyMap() : desired;
    }

    /** The stored desired configuration, empty before the first plan, or null when it cannot be read. */
    @SuppressWarnings("unchecked")
    static Map<String, Object> storedDesired(MemoryStateVO state) {
        if (state.getDesired() == null) {
            return Collections.emptyMap();
        }
        return MemoryObservationRules.readJson(state.getDesired(), LinkedHashMap.class, String.format(
                "Host[%s] stored memory configuration is unreadable; it is planned again", state.getHostUuid()));
    }

    /** Whether VM lifecycle updates can affect an enabled memory feature on this Host. */
    static boolean lifecycleOptimizationEnabled(MemoryStateVO state, Map<String, Object> observed) {
        Map<String, Object> desired = storedDesired(state);
        if (desired == null || !"active".equals(desired.get("control"))) {
            return false;
        }
        boolean ksmEnabled = Boolean.TRUE.equals(field(desired.get("ksm"), "enabled"));
        boolean zramEnabled = Boolean.TRUE.equals(field(desired.get("zram"), "enabled"));
        if (!ksmEnabled && !zramEnabled) {
            return false;
        }
        if (Boolean.FALSE.equals(field(observed.get("capabilities"), "supported"))
                || MemoryLifecycleHooks.swapGeneration(observed) != null) {
            // Nor is there a service to bind VMs to on a disk-swap Host.
            return false;
        }
        return ksmEnabled && !Boolean.FALSE.equals(field(observed.get("capabilities"), "ksm"))
                || zramEnabled && zramSupported(observed);
    }

    /**
     * Whether memory optimization holds the Host's KSM stopped: the Agent stops the KSM it manages on a paused or
     * drained Host and starts it again on Resume. A Host whose KSM the Agent cannot manage keeps the platform's.
     */
    static boolean ksmHeldStopped(MemoryStateVO state) {
        if (state == null || "active".equals(state.getControl()) || state.getCapabilities() == null) {
            return false;
        }
        return Boolean.TRUE.equals(field(MemoryObservationRules.readJson(state.getCapabilities(), LinkedHashMap.class,
                String.format("Host[%s] stored memory capabilities are unreadable", state.getHostUuid())), "ksm"));
    }

    /** A Host that reports it cannot run ZRAM runs without it; the Agent leaves it unmanaged. */
    static boolean zramSupported(Map<String, Object> observed) {
        Object capabilities = observed.get("capabilities");
        // A Host that is unsupported as a whole sends no ZRAM verdict and cannot run ZRAM either.
        if (Boolean.FALSE.equals(field(capabilities, "supported"))) {
            return false;
        }
        // A stopped service cannot report its qualification; only a known verdict makes ZRAM unsupported.
        return !Boolean.FALSE.equals(field(capabilities, "zram"))
                || "SERVICE_RECLAIM_CAPABILITY_UNKNOWN".equals(field(capabilities, "zramReasonCode"));
    }

    /** The Host is configured active and to reclaim to a swap disk. */
    private static boolean swapWanted(Map<String, Object> desired) {
        return "active".equals(desired.get("control")) && "swap".equals(field(desired.get("reclaim"), "backend"));
    }

    /** The observed Host contradicts its applied desired configuration. */
    private static boolean swapMissing(Map<String, Object> desired, Map<String, Object> observed) {
        return swapWanted(desired) && (observed == null || !"swap".equals(field(observed.get("reclaim"), "backend")));
    }

    static boolean drifted(Map<String, Object> desired, Map<String, Object> observed) {
        Object control = desired.get("control"), observedControl = observed.get("control");
        if ("drained".equals(control)) {
            // A Host without a pool has nothing to drain and is held paused instead.
            return "active".equals(observedControl) || "paused".equals(observedControl)
                    && MemoryLifecycleHooks.hasPoolGeneration(GSON.toJson(observed));
        }
        if ("paused".equals(control)) {
            return "active".equals(observedControl);
        }
        if (!"active".equals(control)) {
            return false;
        }
        if (swapMissing(desired, observed)) {
            return true;
        }
        // A service back on its packaged observe-only config (e.g. after a reinstall) or with reclaim
        // turned off on the Host no longer reclaims.
        if (Boolean.TRUE.equals(field(desired.get("zram"), "enabled")) && zramSupported(observed)
                && (Arrays.asList("paused", "drained", "stopped").contains(observedControl)
                || !"active".equals(field(observed.get("zram"), "serviceState"))
                || "observe".equals(field(observed.get("zram"), "mode"))
                || Boolean.FALSE.equals(field(observed.get("zram"), "efficiencyEnabled")))) {
            return true;
        }
        // ZRAM turned off must also stop reclaiming.
        if (Boolean.FALSE.equals(field(desired.get("zram"), "enabled"))
                && Boolean.TRUE.equals(field(observed.get("zram"), "efficiencyEnabled"))) {
            return true;
        }
        Object ksm = field(desired.get("ksm"), "enabled"), observedKsm = field(observed.get("ksm"), "enabled");
        // A wanted KSM whose ksm or ksmtuned stopped is started again, like a stopped ZRAM service.
        if (Boolean.TRUE.equals(ksm) && !Boolean.FALSE.equals(field(observed.get("capabilities"), "ksm"))
                && observed.get("ksm") instanceof Map && !Boolean.TRUE.equals(observedKsm)) {
            return true;
        }
        return ksm instanceof Boolean && observedKsm instanceof Boolean && !ksm.equals(observedKsm);
    }

    /**
     * Whether ZRAM itself works on the Host, apart from KSM (featureState) and from the delivery of the
     * configuration (status). The first that holds: Disabled (reclaiming to a swap disk), Unsupported, Disabled,
     * Failed, Unknown, Drained, Paused, Preparing (no pool yet), Inactive (a pool that does not reclaim), Active.
     */
    static String zramState(Map<String, Object> observed, Map<String, Object> desired, String status) {
        // A Host that reclaims to a swap disk does not use ZRAM, whatever its ZRAM switch or support says.
        if (desired != null && usesSwapDisk(desired, observed)) {
            return "Disabled";
        }
        if (!observed.isEmpty() && !zramSupported(observed)) {
            return "Unsupported";
        }
        if (desired == null) {
            return "Unknown";
        }
        if (!Boolean.TRUE.equals(field(desired.get("zram"), "enabled"))) {
            return "Disabled";
        }
        if ("Failed".equals(status)) {
            return "Failed";
        }
        if (observed.isEmpty()) {
            return "Unknown";
        }
        Object control = observed.get("control");
        if ("drained".equals(control)) {
            return "Drained";
        }
        if ("paused".equals(control)) {
            return "Paused";
        }
        Object zram = observed.get("zram");
        if (!"active".equals(field(zram, "serviceState"))) {
            return "Unknown";
        }
        if (!hasPool(zram)) {
            return "Preparing";
        }
        if ("observe".equals(field(zram, "mode")) || !Boolean.TRUE.equals(field(zram, "efficiencyEnabled"))) {
            return "Inactive";
        }
        return "Active";
    }

    static String featureState(Map<String, Object> observed, ZramExpectation zram, boolean swapBackend) {
        if (observed.isEmpty()) {
            return "Unknown";
        }
        Map<?, ?> capabilities = map(observed.get("capabilities"));
        if (capabilities != null && Boolean.FALSE.equals(capabilities.get("supported"))) {
            return "Unsupported";
        }
        Object control = observed.get("control");
        // A Host that reclaims to a swap disk keeps its ZRAM pool drained for as long as it does; that pool
        // is not the state of its memory optimization.
        if ("drained".equals(control) && !swapBackend) {
            return "Drained";
        }
        if ("paused".equals(control)) {
            return "Paused";
        }
        // A wanted ZRAM whose service is not running cannot be observed.
        if (zram == ZramExpectation.RUNNING && !"active".equals(field(observed.get("zram"), "serviceState"))) {
            return "Unknown";
        }
        // The Agent reports the swap backend only for a swap disk in use without a fault.
        if (swapBackend && "swap".equals(field(observed.get("reclaim"), "backend"))) {
            return "Active";
        }
        Object ksm = field(observed.get("ksm"), "enabled");
        Object zramEnabled = field(observed.get("zram"), "efficiencyEnabled");
        if (Boolean.TRUE.equals(ksm) || Boolean.TRUE.equals(zramEnabled)) {
            return "Active";
        }
        if (Boolean.FALSE.equals(ksm) && !Boolean.TRUE.equals(zramEnabled)) {
            return "Disabled";
        }
        return "Unknown";
    }

    /**
     * What the Host can do in a cold-page direct migration; null while unknown. A Host whose reclaim backend is off
     * or faulty migrates the ordinary way, as the migration selection decides, whatever its Agent reports. The Agent
     * of a Host set to a swap disk it does not use reports the ZRAM pool instead; the swap backend is the one shown.
     */
    static LinkedHashMap swapDirectCapability(Map<String, Object> observed, boolean reclaiming, boolean swapConfigured) {
        Object proof = field(observed.get("capabilities"), "swapDirect");
        if (!(proof instanceof Map)) {
            return null;
        }
        Map<String, Object> summary = new LinkedHashMap<>();
        for (String key : Arrays.asList("sourceRead", "targetInstall", "sourceReasonCode", "targetReasonCode",
                "reasonCode", "backend", "protocol")) {
            Object value = ((Map<?, ?>) proof).get(key);
            if (value != null) {
                // The protocol version is an integer; JSON numbers come back as doubles.
                summary.put(key, value instanceof Number ? (Object) ((Number) value).intValue() : value);
            }
        }
        if (!reclaiming) {
            if (swapConfigured) {
                summary.put("backend", "swap");
                summary.put("reasonCode", MemoryLifecycleHooks.RECLAIM_BACKEND_UNAVAILABLE);
            }
            for (String[] side : new String[][]{{"sourceRead", "sourceReasonCode"}, {"targetInstall", "targetReasonCode"}}) {
                if (swapConfigured || Boolean.TRUE.equals(summary.get(side[0]))) {
                    summary.put(side[0], false);
                    summary.put(side[1], MemoryLifecycleHooks.RECLAIM_BACKEND_UNAVAILABLE);
                }
            }
        }
        // As read back from the row: an unchanged capability must not differ by its number type and update the row.
        return JSONObjectUtil.toObject(JSONObjectUtil.toJsonString(summary), LinkedHashMap.class);
    }

    static List<String> allowedActions(String control, String status, Map<String, Object> observed, boolean swapBackend) {
        List<String> actions = new ArrayList<>();
        actions.add("query");
        Object observedControl = observed.get("control");
        // Resume also retries a Host that gave up or is still observed paused or drained. The drained pool of
        // a Host that reclaims to a swap disk is its normal state: a resume changes nothing there.
        if (!"active".equals(control) || FAILED.equals(status) || "paused".equals(observedControl)
                || "drained".equals(observedControl) && !swapBackend) {
            actions.add("resume");
        }
        if (!"active".equals(control)) {
            return actions;
        }
        if ("active".equals(observedControl) && !"Disabled".equals(featureState(observed, ZramExpectation.NONE, swapBackend))) {
            actions.add("pause");
        }
        if (hasPool(observed.get("zram"))) {
            actions.add("drain");
        }
        return actions;
    }

    /** The Agent reports "none" for a running service that owns no pool yet. */
    private static boolean hasPool(Object zram) {
        Object generation = field(zram, "poolGeneration");
        return generation != null && !"none".equals(generation);
    }

    private static Map<?, ?> map(Object value) { return value instanceof Map ? (Map<?, ?>) value : null; }
    private static Object field(Object value, String key) { Map<?, ?> map = map(value); return map == null ? null : map.get(key); }

    /**
     * Clears the LongJob markers of Hosts this node has just taken over, except those of jobs running
     * here: a job of the node that managed them before cannot finish here, and a resumed job sets its marker again.
     */
    public void clearActiveJobs(Collection<String> hosts, Collection<String> runningJobs) {
        if (hosts.isEmpty()) {
            return;
        }
        UpdateQuery update = SQL.New(HostMemoryStateVO.class).in(HostMemoryStateVO_.hostUuid, hosts).notNull(HostMemoryStateVO_.activeJobUuid);
        if (!runningJobs.isEmpty()) {
            update.notIn(HostMemoryStateVO_.activeJobUuid, runningJobs);
        }
        update.set(HostMemoryStateVO_.activeJobUuid, null).update();
    }

    /** Records the LongJob operating on a Host; clearing applies only to the job that set it. */
    public void setActiveJob(String host, String job, String previous) {
        transaction(em -> {
            HostMemoryStateVO row = em.find(HostMemoryStateVO.class, host);
            if (row == null) {
                if (job == null) {
                    return null;
                }
                row = new HostMemoryStateVO(); row.setHostUuid(host);
                row.setStatus("Applying"); row.setFeatureState("Unknown"); row.setZramState("Unknown"); row.setActiveJobUuid(job);
                row.setAllowedActions(Collections.singletonList("query"));
                em.persist(row);
                return null;
            }
            if (job != null || Objects.equals(previous, row.getActiveJobUuid())) {
                row.setActiveJobUuid(job);
            }
            return null;
        });
    }

    /** Binds the backend prepared by the Agent to the Host's standard writeback settings. */
    public void recordPreparedBackend(String host, String resourceUuid, long capacityBytes) {
        transaction(em -> {
            recordPreparedBackend(em, host, resourceUuid, capacityBytes);
            return null;
        });
    }

    private void recordPreparedBackend(EntityManager em, String host, String resourceUuid, long capacityBytes) {
        Map<String, Object> values = new LinkedHashMap<>();
        values.put(MemoryStandardField.WRITEBACK_BACKEND_RESOURCE.path(), resourceUuid);
        values.put(MemoryStandardField.WRITEBACK_BACKEND_CAPACITY.path(), capacityBytes);
        standardConfigs.writeOverrides(em, host, HostVO.class.getSimpleName(), values);
    }

    /**
     * Why the Host's writeback disk cannot be released now, or null: ZRAM and writeback must be off for it. A Host
     * that reclaims to a swap disk runs neither, whatever their settings say.
     */
    String backendReleaseRefusal(String host) {
        return transaction(em -> {
            Map<MemoryStandardField, Object> values = effectiveValues(em, host, hostCluster(host));
            if ("swap".equals(values.get(MemoryStandardField.RECLAIM_BACKEND))) {
                return null;
            }
            String refusal = null;
            if (Boolean.TRUE.equals(values.get(MemoryStandardField.ZRAM_ENABLED))) {
                refusal = "ZRAM_ENABLED";
            } else if (Boolean.TRUE.equals(values.get(MemoryStandardField.WRITEBACK_ENABLED))) {
                refusal = "WRITEBACK_ENABLED";
            }
            return refusal;
        });
    }

    /** Unbinds the backend the Host released from its standard writeback settings. */
    public void releasePreparedBackend(String host) {
        transaction(em -> {
            Map<String, Object> values = new LinkedHashMap<>();
            values.put(MemoryStandardField.WRITEBACK_BACKEND_RESOURCE.path(), null);
            values.put(MemoryStandardField.WRITEBACK_BACKEND_CAPACITY.path(), null);
            standardConfigs.writeOverrides(em, host, HostVO.class.getSimpleName(), values);
            return null;
        });
    }

    /**
     * A reboot prepares the recorded disk again, and the service names the new
     * preparation with a new resource UUID. Follow it once that disk is the
     * active backend with the recorded capacity.
     */
    private void followPreparedBackend(EntityManager em, String host, MemoryAgentResponse response) {
        Object writeback = response == null || response.state == null ? null : response.state.get("writeback");
        Object backend = writeback instanceof Map ? ((Map<?, ?>) writeback).get("backend") : null;
        if (!(backend instanceof Map)) {
            return;
        }
        Map<?, ?> observed = (Map<?, ?>) backend;
        Object resource = observed.get("resource_uuid");
        Object recorded = standardConfigs.readOverrideOwn(em, MemoryStandardField.WRITEBACK_BACKEND_RESOURCE.path(), host);
        Object recordedCapacity = standardConfigs.readOverrideOwn(em, MemoryStandardField.WRITEBACK_BACKEND_CAPACITY.path(), host);
        if (!"ACTIVE".equals(observed.get("state")) || !Boolean.TRUE.equals(observed.get("active"))
                || !(resource instanceof String) || !(recorded instanceof String) || resource.equals(recorded)
                || !(recordedCapacity instanceof Long)) {
            return;
        }
        Long capacity = MemoryObservationRules.exactLong(observed.get("capacity_bytes"));
        if (capacity == null || !MemoryStandardField.isBackendResource((String) resource)) {
            logger.warn(String.format("Host[%s] reported an invalid writeback backend %s", host, observed));
            return;
        }
        if (!recordedCapacity.equals(capacity)) {
            return;
        }
        recordPreparedBackend(em, host, (String) resource, (Long) recordedCapacity);
        logger.info(String.format("Host[%s] writeback backend %s is now %s", host, recorded, resource));
    }

    // ----------------------------------------------------- migration holds

    /** A VM's state and Host; absent when the VM no longer exists. */
    static final class VmPlacement {
        final VmInstanceState state;
        final String hostUuid;
        VmPlacement(VmInstanceState state, String hostUuid) { this.state = state; this.hostUuid = hostUuid; }
    }

    public String vmReclaimMode(String vmUuid) {
        Boolean enabled = rcf.getResourceConfigValue(MemoryStandardGlobalConfig.VM_ZRAM_RECLAIM_ENABLED, vmUuid, Boolean.class);
        if (enabled == null) { throw error("VM_CONFIGURATION_UNKNOWN", "VM reclaim configuration is unavailable"); }
        return enabled ? "auto" : "deny";
    }

    public Map<String, String> vmReclaimModes(List<String> vmUuids) {
        Map<String, Boolean> values = rcf.getResourceConfigValues(
                MemoryStandardGlobalConfig.VM_ZRAM_RECLAIM_ENABLED, new ArrayList<>(vmUuids), Boolean.class);
        Map<String, String> modes = new HashMap<>();
        for (String vmUuid : vmUuids) {
            Boolean enabled = values.get(vmUuid);
            if (enabled != null) { modes.put(vmUuid, enabled ? "auto" : "deny"); }
        }
        return modes;
    }

    /** The VM memory page sharing (KSM) switch of the optional memory balloon module. */
    static final String VM_PAGE_SHARING_IDENTITY = "vmMemory.memory.backing.share.pages";

    ResourceConfig vmPageSharingConfig() {
        return rcf.getResourceConfig(VM_PAGE_SHARING_IDENTITY);
    }

    public Boolean vmSharePages(String vmUuid) {
        if (vmPageSharingConfig() == null) {
            return null;
        }
        // The saved values: another management node may not have taken a global change into its memory yet.
        GlobalConfig global = vmPageSharingGlobalConfig();
        return transaction(em -> {
            String value = Q.New(ResourceConfigVO.class).select(ResourceConfigVO_.value)
                    .eq(ResourceConfigVO_.resourceUuid, vmUuid).eq(ResourceConfigVO_.category, global.getCategory())
                    .eq(ResourceConfigVO_.name, global.getName()).findValue();
            if (value == null) {
                value = Q.New(GlobalConfigVO.class).select(GlobalConfigVO_.value).eq(GlobalConfigVO_.category, global.getCategory())
                        .eq(GlobalConfigVO_.name, global.getName()).findValue();
            }
            return Boolean.valueOf(value);
        });
    }

    GlobalConfig vmPageSharingGlobalConfig() {
        return gcf.getAllConfig().get(VM_PAGE_SHARING_IDENTITY);
    }

    /** The running KVM VMs without a page sharing value of their own, which take the global one, by Host. */
    public Map<String, List<String>> runningVmsInheritingPageSharing() {
        GlobalConfig global = vmPageSharingGlobalConfig();
        return transaction(em -> {
            Set<String> own = new HashSet<>(Q.New(ResourceConfigVO.class).select(ResourceConfigVO_.resourceUuid)
                    .eq(ResourceConfigVO_.category, global.getCategory()).eq(ResourceConfigVO_.name, global.getName())
                    .<String>listValues());
            Map<String, List<String>> vms = new LinkedHashMap<>();
            Q.New(VmInstanceVO.class).select(VmInstanceVO_.hostUuid, VmInstanceVO_.uuid)
                    .eq(VmInstanceVO_.state, VmInstanceState.Running)
                    .eq(VmInstanceVO_.hypervisorType, KVMConstant.KVM_HYPERVISOR_TYPE).notNull(VmInstanceVO_.hostUuid)
                    .orderByAsc(VmInstanceVO_.uuid).listTuple().stream().filter(row -> !own.contains(row.get(1, String.class)))
                    .forEach(row -> vms.computeIfAbsent(row.get(0, String.class), host -> new ArrayList<>())
                            .add(row.get(1, String.class)));
            return vms;
        });
    }

    public VmPlacement vmPlacement(String vmUuid) {
        return transaction(em -> Q.New(VmInstanceVO.class).select(VmInstanceVO_.state, VmInstanceVO_.hostUuid)
                .eq(VmInstanceVO_.uuid, vmUuid).listTuple().stream()
                .map(t -> new VmPlacement(t.get(0, VmInstanceState.class), t.get(1, String.class)))
                .findFirst().orElse(null));
    }

    public boolean hostExists(String host) {
        return transaction(em -> Q.New(HostVO.class).eq(HostVO_.uuid, host).isExists());
    }

    /**
     * The Unknown holds of a source, and the unreleased holds of VMs that no longer exist.
     * A hold whose VM is migrating belongs to that migration: its preparation may pass
     * through Unknown and settle it again.
     */
    public List<MemoryMigrationVO> unknownOrOrphanedHolds(String sourceHost) {
        return transaction(em -> SQL.New("from MemoryMigrationVO m where (m.sourceHostUuid = :host or m.swapDirect = true and m.targetHostUuid = :host) and (m.status = :unknown"
                + " and not exists (select v.uuid from VmInstanceVO v where v.uuid = m.vmUuid and v.state = :migrating)"
                + " or m.status <> :released and not exists (select v.uuid from VmInstanceVO v where v.uuid = m.vmUuid))",
                MemoryMigrationVO.class).param("host", sourceHost).param("unknown", "Unknown").param("released", RELEASED)
                .param("migrating", VmInstanceState.Migrating).list());
    }

    /** The Preparing or Held holds of a source whose VM is not migrating. */
    public List<MemoryMigrationVO> settledHolds(String sourceHost) {
        return transaction(em -> SQL.New("from MemoryMigrationVO m where (m.sourceHostUuid = :host or m.swapDirect = true and m.targetHostUuid = :host) and m.status in (:held)"
                + " and exists (select v.uuid from VmInstanceVO v where v.uuid = m.vmUuid and v.state <> :migrating)",
                MemoryMigrationVO.class).param("host", sourceHost).param("held", Arrays.asList("Preparing", "Held"))
                .param("migrating", VmInstanceState.Migrating).list());
    }

    // ------------------------------------------------------------ cleanup

    /** Removes memory records of deleted Hosts and VMs that hold no unreleased migration. */
    public void cleanupDeletedResources() {
        transaction(em -> {
            SQL.New("delete from MemoryMigrationVO m where m.status = :released"
                    + " and not exists (select v.uuid from VmInstanceVO v where v.uuid = m.vmUuid)").param("released", RELEASED).execute();
            String deletedHost = "not exists (select h.uuid from HostVO h where h.uuid = %s)";
            String unreleased = " and not exists (select m.vmUuid from MemoryMigrationVO m where m.status <> :released"
                    + " and (m.sourceHostUuid = s.hostUuid or m.targetHostUuid = s.hostUuid))";
            SQL.New("delete from MemoryTaskVO t where " + String.format(deletedHost, "t.hostUuid")).execute();
            SQL.New("delete from HostMemoryStateVO s where " + String.format(deletedHost, "s.hostUuid")).execute();
            SQL.New("delete from MemoryStateVO s where " + String.format(deletedHost, "s.hostUuid") + unreleased)
                    .param("released", RELEASED).execute();
            return null;
        });
    }

    /** Finished operation records are kept for a week. */
    public void purgeHistory(long now) {
        // Only finished operations: a running or converging one still waits for its result.
        transaction(em -> SQL.New("delete from MemoryTaskVO t where t.status in (:finished) and t.lastOpDate < :before")
                .param("finished", Arrays.asList(SUCCEEDED, FAILED, SUPERSEDED))
                .param("before", new java.sql.Timestamp(now - HISTORY_RETENTION_MILLIS)).execute());
    }

    static String trim(String value) {
        return value == null || value.length() <= 2048 ? value : value.substring(0, 2048);
    }
}
