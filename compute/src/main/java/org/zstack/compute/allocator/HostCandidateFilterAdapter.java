package org.zstack.compute.allocator;

import org.springframework.beans.factory.annotation.Autowired;
import org.zstack.core.plugin.FeaturePluginHookCalls;
import org.zstack.core.plugin.FeaturePluginRuntimeExtensionPoint;
import org.zstack.core.plugin.LoadedFeaturePlugin;
import org.zstack.core.thread.ThreadFacade;
import org.zstack.header.allocator.AllocateHostMsg;
import org.zstack.header.allocator.HostAllocationPurpose;
import org.zstack.header.allocator.HostAllocatorFilterExtensionPoint;
import org.zstack.header.allocator.HostAllocatorSpec;
import org.zstack.header.errorcode.ErrorCode;
import org.zstack.header.errorcode.OperationFailureException;
import org.zstack.header.host.HostInventory;
import org.zstack.header.host.HostVO;
import org.zstack.header.plugin.contract.HostCandidateFilter;
import org.zstack.header.plugin.contract.HostCandidatePreference;
import org.zstack.header.vm.BeforeVmAllocateHostExtensionPoint;
import org.zstack.header.vm.HaStartVmInstanceMsg;
import org.zstack.header.vm.VmInstanceSpec;
import org.zstack.utils.Utils;
import org.zstack.utils.logging.CLogger;

import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.Map;
import java.util.TreeMap;
import java.util.concurrent.Callable;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.BooleanSupplier;
import java.util.stream.Collectors;

import static org.zstack.utils.clouderrorcode.CloudOperationsErrorCode.ORG_ZSTACK_PLUGIN_SDK_10004;
import static org.zstack.utils.clouderrorcode.CloudOperationsErrorCode.ORG_ZSTACK_PLUGIN_SDK_10005;

/**
 * Asks the HostCandidateFilters of feature plugins, in plugin id order, which of the candidates of a host allocation
 * the VM must not use, and removes them. Declared with an order lower than every platform filter's, it runs after
 * them. The filters are read when a plugin loads and dropped when it unloads. A filter runs on a thread of the platform
 * for at most the bound; one that runs past it refuses no host (but see HostCandidateFilter.mustAnswer), one that throws
 * fails the allocation with an error naming the plugin (FeaturePluginHookCalls). Where the filters leave no host, they
 * are asked again in other orders (askAgain). If that finds none either, the adapter throws with the reasons of the
 * plugin that refused the last hosts the first time, and those of the plugins that refused others before it, rather than
 * return an empty list, which FilterFlow would answer with a generic error naming no plugin. The reasons are also the
 * causes of that error, whose details name the plugins and the hosts; it has no text of its own, so a user reads the
 * first cause's.
 */
public class HostCandidateFilterAdapter implements HostAllocatorFilterExtensionPoint, BeforeVmAllocateHostExtensionPoint,
        FeaturePluginRuntimeExtensionPoint {
    static final long HOOK_BOUND_SECONDS = 5;
    // in the opaque data of an allocation: high availability starts the VM
    private static final String STARTED_BY_HA = "startedByHighAvailability";
    // the refused hosts named for each plugin in the error of a filter that left none
    static final int LISTED_HOSTS = 5;

    private static final String NO_ANSWER = "the plugin \"%s\" did not answer within %s seconds, so it is not known whether"
            + " the hosts meet its requirements, and the operation was not carried out";
    private static final String FAILED = "the plugin \"%s\" failed while it checked the hosts, so it is not known whether"
            + " they meet its requirements, and the operation was not carried out";

    @Autowired
    private ThreadFacade thdf;

    private final long boundMillis;
    // package-private: the tests make errors without the platform's error facade
    FeaturePluginHookCalls calls = new FeaturePluginHookCalls("HostCandidateFilter", FeaturePluginHookCalls.CONCURRENT_CALLS);

    private static final CLogger logger = Utils.getLogger(HostCandidateFilterAdapter.class);
    FeaturePluginHookCalls preferenceCalls = new FeaturePluginHookCalls("HostCandidatePreference", FeaturePluginHookCalls.CONCURRENT_CALLS);

    static class Hook<T> {
        final String pluginId;
        final T bean;
        // names the hook's queue and marks: one per hook and per load of its plugin
        final String key;
        // the platform's order of the kinds of preferences, before the plugin id; the same for every filter
        final int rank;
        final boolean mustAnswer;

        Hook(String pluginId, T bean, long load) {
            this.pluginId = pluginId;
            this.bean = bean;
            this.key = String.format("%s-%s-%s", pluginId, bean.getClass().getName(), load);
            String kind = bean instanceof HostCandidatePreference ? ((HostCandidatePreference) bean).kind() : null;
            this.rank = HostCandidatePreference.LOCATION.equals(kind) ? -1 : HostCandidatePreference.LOAD.equals(kind) ? 1 : 0;
            this.mustAnswer = bean instanceof HostCandidateFilter && ((HostCandidateFilter) bean).mustAnswer();
        }
    }

    private final AtomicLong loads = new AtomicLong();
    private final Registry<HostCandidateFilter> filters = new Registry<>();
    private final Registry<HostCandidatePreference> preferences = new Registry<>();

    private class Registry<T> {
        private final Map<String, List<Hook<T>>> byPlugin = new TreeMap<>();
        private volatile List<Hook<T>> hooks = Collections.emptyList();

        synchronized void add(String pluginId, Collection<T> beans) {
            if (!beans.isEmpty()) {
                byPlugin.put(pluginId, beans.stream().map(bean -> new Hook<>(pluginId, bean, loads.incrementAndGet()))
                        .collect(Collectors.toList()));
                rebuild();
            }
        }

        synchronized void remove(String pluginId) {
            if (byPlugin.remove(pluginId) != null) {
                rebuild();
            }
        }

        private void rebuild() {
            List<Hook<T>> all = new ArrayList<>();
            byPlugin.values().forEach(all::addAll);
            all.sort(Comparator.comparingInt(hook -> hook.rank));
            hooks = Collections.unmodifiableList(all);
        }
    }

    public HostCandidateFilterAdapter() {
        this(TimeUnit.SECONDS.toMillis(HOOK_BOUND_SECONDS));
    }

    HostCandidateFilterAdapter(long boundMillis) {
        this.boundMillis = boundMillis;
    }

    void add(String pluginId, Collection<HostCandidateFilter> beans) {
        filters.add(pluginId, beans);
    }

    void remove(String pluginId) {
        filters.remove(pluginId);
        preferences.remove(pluginId);
    }

    // both interfaces changed with contract 1.8; the JVM would only notice it at a call, or not at all
    private static <T> Collection<T> beans(LoadedFeaturePlugin plugin, Class<T> type) {
        Collection<T> beans = plugin.getApplicationContext().getBeansOfType(type).values();
        if (!beans.isEmpty()) {
            plugin.requireContractMinor(8, type);
        }
        return beans;
    }

    @Override
    public void featurePluginLoaded(LoadedFeaturePlugin plugin) {
        add(plugin.getId(), beans(plugin, HostCandidateFilter.class));
        preferences.add(plugin.getId(), beans(plugin, HostCandidatePreference.class));
    }

    @Override
    public void featurePluginUnloading(LoadedFeaturePlugin plugin) {
        remove(plugin.getId());
    }

    // the purpose does not tell it for every start: a cloud router's keeps ALLOCATE
    @Override
    @SuppressWarnings("unchecked")
    public void beforeVmAllocateHost(AllocateHostMsg msg, VmInstanceSpec spec) {
        if (!(spec.getMessage() instanceof HaStartVmInstanceMsg)) {
            return;
        }
        if (msg.getOpaque() == null) {
            msg.setOpaque(new LinkedHashMap<>());
        }
        msg.getOpaque().put(STARTED_BY_HA, true);
    }

    private static boolean byHighAvailability(HostAllocatorSpec spec) {
        return spec.getPurpose() == HostAllocationPurpose.HA_START || spec.getPurpose() == HostAllocationPurpose.HA_PRECHECK
                || spec.getOpaque() != null && spec.getOpaque().containsKey(STARTED_BY_HA);
    }

    /** Whether there is no host because a filter that must answer did not, or broke. */
    static boolean isWithoutAnswer(ErrorCode error) {
        for (ErrorCode e = error; e != null; e = e.getCause()) {
            if (ORG_ZSTACK_PLUGIN_SDK_10004.equals(e.getGlobalErrorCode())
                    || ORG_ZSTACK_PLUGIN_SDK_10005.equals(e.getGlobalErrorCode())) {
                return true;
            }
        }
        return false;
    }

    // silence of a filter refuses no host, unless it has to answer
    private Map<String, ErrorCode> ask(Hook<HostCandidateFilter> hook, String forWhat, boolean mustAnswer,
                                       Callable<Map<String, ErrorCode>> refuse) {
        // unloaded while the call waited for its turn
        BooleanSupplier loaded = () -> filters.hooks.contains(hook);
        return mustAnswer
                ? calls.callOrRefuse(thdf, hook.pluginId, hook.key, forWhat, loaded, boundMillis, refuse,
                        () -> calls.forUser(ORG_ZSTACK_PLUGIN_SDK_10004, NO_ANSWER, hook.pluginId, boundMillis / 1000))
                : calls.callOrPass(thdf, hook.pluginId, hook.key, forWhat, loaded, boundMillis, refuse);
    }

    // host uuid -> reason, as the filter answers for the hosts; null or empty for none
    private Map<String, ErrorCode> refusedBy(Hook<HostCandidateFilter> hook, List<HostVO> hosts, HostAllocatorSpec spec,
                                             boolean mustAnswer) {
        List<String> uuids = Collections.unmodifiableList(hosts.stream().map(HostVO::getUuid).collect(Collectors.toList()));
        String vmUuid = spec.getVmInstance() == null ? null : spec.getVmInstance().getUuid();
        // the error of a filter that threw its own
        ErrorCode[] own = new ErrorCode[1];
        String forWhat = String.format("for vm[uuid:%s] (%s)", vmUuid, spec.getVmOperation());
        Map<String, ErrorCode> refused = ask(hook, forWhat, mustAnswer, () -> {
            try {
                return hook.bean.refuse(spec.getVmInstance(), spec.getVmOperation(), uuids);
            } catch (OperationFailureException e) {
                own[0] = calls.refusal(hook.pluginId, e.getErrorCode());
                return null;
            } catch (RuntimeException | LinkageError e) {
                if (!mustAnswer) {
                    throw e;
                }
                logger.warn(String.format("the host filter of feature plugin[%s] failed %s", hook.pluginId, forWhat), e);
                own[0] = calls.forUser(ORG_ZSTACK_PLUGIN_SDK_10005, FAILED, hook.pluginId);
                return null;
            }
        });
        if (own[0] != null) {
            logger.info(String.format("feature plugin[%s] refuses the allocation of a host for vm[uuid:%s] (%s): %s",
                    hook.pluginId, vmUuid, spec.getVmOperation(), own[0].getDetails()));
            throw new OperationFailureException(own[0]);
        }
        return refused;
    }

    private static List<HostVO> without(Map<String, ErrorCode> refused, List<HostVO> hosts) {
        return hosts.stream().filter(h -> !refused.containsKey(h.getUuid())).collect(Collectors.toList());
    }

    /**
     * For candidates of which the filters, asked in plugin id order, left none. A filter may look at all of them, such as
     * one that refuses a host only while another is left, and for such a filter it matters when it is asked: each of the
     * plugins is asked once more, after all others, until a host is left. A filter that throws or gives no answer leaves
     * none here, whether it must answer or not: the hosts it refuses are not known.
     */
    private List<HostVO> askAgain(Set<String> plugins, List<Hook<HostCandidateFilter>> hooks, List<HostVO> candidates,
                                  HostAllocatorSpec spec) {
        for (String last : plugins) {
            List<Hook<HostCandidateFilter>> order = new ArrayList<>(hooks);
            // a stable sort, the others stay in their order
            order.sort(Comparator.comparing(hook -> hook.pluginId.equals(last)));
            List<HostVO> left = candidates;
            try {
                for (int i = 0; i < order.size() && !left.isEmpty(); i++) {
                    Map<String, ErrorCode> refused = refusedBy(order.get(i), left, spec, true);
                    left = refused == null ? left : without(refused, left);
                }
            } catch (RuntimeException e) {
                logger.debug(String.format("feature plugin[%s] asked after all others: no host, %s", last, e.getMessage()));
                continue;
            }
            if (!left.isEmpty()) {
                logger.debug(String.format("feature plugin[%s] asked after all others: the hosts%s are left", last,
                        left.stream().map(HostVO::getUuid).collect(Collectors.toList())));
                return left;
            }
        }
        return Collections.emptyList();
    }

    @Override
    public List<HostVO> filterHostCandidates(List<HostVO> candidates, HostAllocatorSpec spec) {
        List<Hook<HostCandidateFilter>> current = filters.hooks;
        List<HostVO> left = candidates;
        StringBuilder before = new StringBuilder();
        List<ErrorCode> causesBefore = new ArrayList<>();
        Set<String> refusedBefore = new LinkedHashSet<>();
        for (Hook<HostCandidateFilter> hook : current) {
            Map<String, ErrorCode> refused = refusedBy(hook, left, spec, hook.mustAnswer && !byHighAvailability(spec));
            if (refused == null || refused.isEmpty()) {
                continue;
            }
            List<HostVO> kept = without(refused, left);
            if (kept.size() == left.size()) {
                continue;
            }
            Map<String, ErrorCode> listed = new LinkedHashMap<>();
            left.stream().map(HostVO::getUuid).filter(refused::containsKey).limit(LISTED_HOSTS)
                    .forEach(uuid -> listed.put(uuid, calls.refusal(hook.pluginId, refused.get(uuid))));
            String reasons = reasons(listed, left.size() - kept.size());
            if (kept.isEmpty()) {
                refusedBefore.remove(hook.pluginId);
                List<HostVO> found = askAgain(refusedBefore, current, candidates, spec);
                if (!found.isEmpty()) {
                    return found;
                }
                List<ErrorCode> causes = new ArrayList<>(listed.values());
                causes.addAll(causesBefore);
                throw new OperationFailureException(calls.failure(hook.pluginId, "left no host: " + reasons + before,
                        causes.subList(0, Math.min(causes.size(), LISTED_HOSTS))));
            }
            before.append(String.format("; refused before by feature plugin[%s]: %s", hook.pluginId, reasons));
            causesBefore.addAll(listed.values());
            refusedBefore.add(hook.pluginId);
            left = kept;
        }
        return left;
    }

    private static class Preference {
        final Set<String> hosts;
        final boolean asTier;

        Preference(Set<String> hosts, boolean asTier) {
            this.hosts = hosts;
            this.asTier = asTier;
        }
    }

    // Stable partition within the platform's best remaining tier. A later preference can break
    // a tie within an earlier one. No plugin can introduce a candidate or prevent fallback.
    // Return the group size for downstream sorting, or zero if no preference changed the order or tier.
    int prefer(List<HostInventory> tier, HostAllocatorSpec spec) {
        List<Hook<HostCandidatePreference>> current = preferences.hooks;
        if (current.isEmpty() || tier.size() < 2 || spec.getVmInstance() == null
                || (spec.getPurpose() != HostAllocationPurpose.ALLOCATE && spec.getPurpose() != HostAllocationPurpose.HA_START)) {
            return 0;
        }
        String vm = spec.getVmInstance().getUuid();
        String cluster = spec.getVmInstance().getClusterUuid();
        String operation = spec.getVmOperation();
        String purpose = spec.getPurpose().name();
        long memory = spec.getMemoryCapacity();
        long capacity = spec.getCpuCapacity();
        int cpuNum = capacity > 0 && capacity <= Integer.MAX_VALUE ? (int) capacity : 0;
        int end = tier.size();
        int nextTier = tier.size();
        for (Hook<HostCandidatePreference> hook : current) {
            if (end < 2) {
                break;
            }
            List<HostInventory> group = tier.subList(0, end);
            Map<String, String> hosts = new LinkedHashMap<>();
            group.forEach(host -> hosts.put(host.getUuid(), host.getClusterUuid()));
            Preference result;
            try {
                result = preferenceCalls.call(thdf, hook.pluginId, hook.key, "for vm " + vm,
                        () -> preferences.hooks.contains(hook), boundMillis, () -> {
                            Set<String> answer = hook.bean.prefer(vm, cluster, operation, purpose, memory, cpuNum,
                                    Collections.unmodifiableMap(hosts));
                            return answer == null || answer.isEmpty() ? null :
                                    new Preference(new HashSet<>(answer), hook.bean.preferAsTier());
                        });
            } catch (RuntimeException failure) {
                logger.warn("Ignoring failed host preference of feature plugin " + hook.pluginId, failure);
                continue;
            }
            if (result == null || !preferences.hooks.contains(hook)) {
                continue;
            }
            Set<String> preferred = result.hosts;
            if (preferred.isEmpty() || !hosts.keySet().containsAll(preferred)) {
                logger.warn("Ignoring host preference outside the candidate list from feature plugin " + hook.pluginId);
                continue;
            }
            group.sort(Comparator.comparing(host -> !preferred.contains(host.getUuid())));
            if (result.asTier && preferred.size() < end) {
                nextTier = preferred.size();
            }
            end = preferred.size();
        }
        return end < tier.size() ? nextTier : 0;
    }

    // the hosts a plugin refused, by name of the first of them, with the English text of each reason
    private static String reasons(Map<String, ErrorCode> listed, int refused) {
        List<String> reasons = listed.entrySet().stream().map(e -> String.format("%s: %s", e.getKey(),
                e.getValue().getDetails() == null ? e.getValue().getDescription() : e.getValue().getDetails()))
                .collect(Collectors.toList());
        if (refused > listed.size()) {
            reasons.add(String.format("and %d more", refused - listed.size()));
        }
        return String.join("; ", reasons);
    }

    @Override
    public String filterErrorReason() {
        // not reached: a filter that leaves no host fails the allocation with its own error
        return "a feature plugin's HostCandidateFilter left no host";
    }
}
