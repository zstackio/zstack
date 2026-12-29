package org.zstack.compute.allocator;

import featureplugin.KeptStatics;
import org.apache.commons.io.FileUtils;
import org.junit.After;
import org.junit.ClassRule;
import org.junit.Test;
import org.springframework.context.ApplicationContext;
import org.springframework.context.support.GenericApplicationContext;
import org.zstack.compute.vm.TestVmMigrationCheckAdapter;
import org.zstack.core.errorcode.GlobalErrorCodeI18nServiceImpl;
import org.zstack.core.plugin.FeaturePlugins;
import org.zstack.core.plugin.LoadedFeaturePlugin;
import org.zstack.header.allocator.AllocateHostMsg;
import org.zstack.header.allocator.HostAllocationPurpose;
import org.zstack.header.host.HostInventory;
import org.zstack.header.plugin.contract.HostCandidatePreference;
import org.zstack.core.plugin.FeaturePluginHookCalls;
import org.zstack.core.thread.ThreadFacade;
import org.zstack.header.allocator.HostAllocatorFilterExtensionPoint;
import org.zstack.header.allocator.HostAllocatorSpec;
import org.zstack.header.errorcode.ErrorCode;
import org.zstack.header.errorcode.ErrorCodeList;
import org.zstack.header.errorcode.OperationFailureException;
import org.zstack.header.host.HostVO;
import org.zstack.header.plugin.contract.HostCandidateFilter;
import org.zstack.header.message.NeedReplyMessage;
import org.zstack.header.vm.HaStartVmInstanceMsg;
import org.zstack.header.vm.StartVmInstanceMsg;
import org.zstack.header.vm.VmInstanceInventory;
import org.zstack.header.vm.VmInstanceSpec;
import org.w3c.dom.Element;
import org.w3c.dom.NodeList;

import javax.xml.parsers.DocumentBuilderFactory;
import java.io.File;
import java.lang.reflect.Constructor;
import java.lang.reflect.Field;
import java.lang.reflect.Proxy;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.Collectors;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertSame;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

/**
 * HostCandidateFilterAdapter with the plugins' filters added and removed as the loader does, a ThreadFacade that runs
 * a submitted task on a thread of its own, and errors made without the platform's error facade.
 */
public class TestHostCandidateFilterAdapter {
    @ClassRule
    public static final KeptStatics STATICS = new KeptStatics(FeaturePluginHookCalls.class, FeaturePlugins.class);

    private final ExecutorService pool = Executors.newCachedThreadPool();

    private HostCandidateFilterAdapter adapter(long boundMillis) throws Exception {
        HostCandidateFilterAdapter adapter = new HostCandidateFilterAdapter(boundMillis);
        adapter.calls = new FeaturePluginHookCalls("HostCandidateFilter", FeaturePluginHookCalls.CONCURRENT_CALLS) {
            @Override
            protected ErrorCode error(String fmt, Object... args) {
                return codedError("ORG_ZSTACK_PLUGIN_SDK_10002", fmt, args);
            }

            @Override
            protected ErrorCode codedError(String globalErrorCode, String fmt, Object... args) {
                // as Platform.operr makes it
                ErrorCode error = new ErrorCodeList();
                error.setCode("SYS.1006");
                error.setDescription("operation error");
                error.setDetails(String.format(fmt, args));
                error.setGlobalErrorCode(globalErrorCode);
                error.setFormatArgs(Arrays.stream(args).map(String::valueOf).toArray(String[]::new));
                return error;
            }
        };
        adapter.preferenceCalls = adapter.calls;
        Field f = HostCandidateFilterAdapter.class.getDeclaredField("thdf");
        f.setAccessible(true);
        f.set(adapter, Proxy.newProxyInstance(getClass().getClassLoader(), new Class[]{ThreadFacade.class},
                (proxy, method, args) -> method.getName().equals("syncSubmit") ? pool.submit((Callable<?>) args[0]) : null));
        return adapter;
    }

    @After
    public void tearDown() {
        pool.shutdownNow();
    }

    private static List<HostVO> hosts(String... uuids) {
        List<HostVO> hosts = new ArrayList<>();
        for (String uuid : uuids) {
            HostVO h = new HostVO();
            h.setUuid(uuid);
            hosts.add(h);
        }
        return hosts;
    }

    private static List<String> uuids(List<HostVO> hosts) {
        return hosts.stream().map(HostVO::getUuid).collect(Collectors.toList());
    }

    private static HostAllocatorSpec spec() {
        VmInstanceInventory vm = new VmInstanceInventory();
        vm.setUuid("vm1");
        HostAllocatorSpec spec = new HostAllocatorSpec();
        spec.setVmInstance(vm);
        spec.setVmOperation("Start");
        return spec;
    }

    private static String text(OperationFailureException e) {
        StringBuilder b = new StringBuilder();
        for (ErrorCode err = e.getErrorCode(); err != null; err = err.getCause()) {
            b.append(err.getDetails()).append("; ");
        }
        return b.toString();
    }

    // a reason as a plugin makes it: a code with texts of its own, the arguments, the English text
    private static ErrorCode reason(String details, String... args) {
        ErrorCode error = new ErrorCode("SYS.1006", "operation error", details);
        error.setGlobalErrorCode("ORG_ZSTACK_PLUGIN_TEST_10001");
        error.setFormatArgs(args);
        return error;
    }

    private static HostCandidateFilter refusing(Map<String, String> refused, List<Object[]> calls) {
        Map<String, ErrorCode> errors = new LinkedHashMap<>();
        refused.forEach((host, text) -> errors.put(host, reason(text)));
        return (vm, op, candidates) -> {
            calls.add(new Object[]{vm, op, new ArrayList<>(candidates)});
            return errors;
        };
    }

    private static List<String> sorted(HostCandidateFilterAdapter adapter, HostAllocatorSpec spec) throws Exception {
        return sorted(adapter, spec, 4 - spec.getSoftAvoidHostUuids().size());
    }

    private static List<String> sorted(HostCandidateFilterAdapter adapter, HostAllocatorSpec spec, int tierSize)
            throws Exception {
        SoftAvoidHostSortFlow flow = new SoftAvoidHostSortFlow();
        Field field = SoftAvoidHostSortFlow.class.getDeclaredField("pluginHosts");
        field.setAccessible(true);
        field.set(flow, adapter);
        flow.setSpec(spec);
        List<HostInventory> hosts = new ArrayList<>();
        for (String uuid : Arrays.asList("a", "b", "c", "d")) {
            HostInventory host = new HostInventory();
            host.setUuid(uuid);
            host.setClusterUuid("cluster-" + uuid);
            hosts.add(host);
        }
        flow.setCandidates(hosts);
        flow.sort();
        assertEquals(tierSize, flow.getSubCandidates().size());
        assertEquals(hosts.subList(0, tierSize), flow.getSubCandidates());
        return hosts.stream().map(HostInventory::getUuid).collect(Collectors.toList());
    }

    @Test
    public void preferencePreservesPlatformTiersAndFallsBackAfterUnload() throws Exception {
        HostCandidateFilterAdapter adapter = adapter(5000);
        HostAllocatorSpec spec = spec();
        spec.setSoftAvoidHostUuids(Collections.singletonList("a"));
        spec.setMemoryCapacity(8192L);
        List<String> normal = Arrays.asList("b", "c", "d", "a");
        assertEquals(normal, sorted(adapter, spec));
        List<String> observations = new ArrayList<>();
        try (GenericApplicationContext ctx = new GenericApplicationContext()) {
            ctx.getBeanFactory().registerSingleton("prefer", (HostCandidatePreference) (vm, cluster, op, purpose, memory, cpuNum, hosts) -> {
                observations.add(vm + " " + op + " " + purpose + " " + memory + " " + hosts);
                return "HA_START".equals(purpose) ? Collections.singleton("d") : null;
            });
            ctx.refresh();
            LoadedFeaturePlugin plugin = new LoadedFeaturePlugin("p", getClass().getClassLoader(),
                    Collections.emptyList(), Collections.emptyMap(), Collections.emptyList(), ctx);
            adapter.featurePluginLoaded(plugin);
            assertEquals(normal, sorted(adapter, spec));
            spec.setPurpose(HostAllocationPurpose.HA_PRECHECK);
            assertEquals(normal, sorted(adapter, spec));
            spec.setPurpose(HostAllocationPurpose.LIST_CANDIDATES);
            assertEquals(normal, sorted(adapter, spec));
            spec.setPurpose(HostAllocationPurpose.HA_START);
            assertEquals(Arrays.asList("d", "b", "c", "a"), sorted(adapter, spec));
            assertEquals(2, observations.size());
            assertEquals("vm1 Start HA_START 8192 {b=cluster-b, c=cluster-c, d=cluster-d}", observations.get(1));
            adapter.featurePluginUnloading(plugin);
            assertEquals(normal, sorted(adapter, spec));
        }
    }

    @Test
    public void firstTierPreservesFallbackAndRestoresFullGroupOnUnload() throws Exception {
        HostCandidateFilterAdapter adapter = adapter(5000);
        HostAllocatorSpec spec = spec();
        spec.setSoftAvoidHostUuids(Collections.singletonList("a"));
        try (GenericApplicationContext ctx = new GenericApplicationContext()) {
            ctx.getBeanFactory().registerSingleton("preference", new HostCandidatePreference() {
                @Override
                public Set<String> prefer(String vm, String cluster, String op, String purpose,
                                          long memory, int cpuNum, Map<String, String> hosts) {
                    return "HA_START".equals(purpose) ? Collections.singleton("d") : Collections.emptySet();
                }

                @Override
                public boolean preferAsTier() {
                    return true;
                }
            });
            ctx.refresh();
            LoadedFeaturePlugin plugin = new LoadedFeaturePlugin("p", getClass().getClassLoader(),
                    Collections.emptyList(), Collections.emptyMap(), Collections.emptyList(), ctx);
            adapter.featurePluginLoaded(plugin);
            assertEquals(Arrays.asList("b", "c", "d", "a"), sorted(adapter, spec));
            spec.setPurpose(HostAllocationPurpose.HA_START);
            assertEquals(Arrays.asList("d", "b", "c", "a"), sorted(adapter, spec, 1));
            adapter.featurePluginUnloading(plugin);
            assertEquals(Arrays.asList("b", "c", "d", "a"), sorted(adapter, spec));
        }
    }

    @Test
    public void preferenceUsesRequestedVcpuCountAndFallsBackWhenUnknown() throws Exception {
        HostCandidateFilterAdapter adapter = adapter(5000);
        HostAllocatorSpec spec = spec();
        spec.setSoftAvoidHostUuids(Collections.emptyList());
        spec.getVmInstance().setCpuNum(2);
        try (GenericApplicationContext ctx = new GenericApplicationContext()) {
            ctx.getBeanFactory().registerSingleton("prefer", new HostCandidatePreference() {
                @Override
                public Set<String> prefer(String vm, String cluster, String op, String purpose,
                                          long memory, int cpuNum, Map<String, String> hosts) {
                    return cpuNum == 8 ? Collections.singleton("c") : Collections.emptySet();
                }
            });
            ctx.refresh();
            LoadedFeaturePlugin plugin = new LoadedFeaturePlugin("p", getClass().getClassLoader(),
                    Collections.emptyList(), Collections.emptyMap(), Collections.emptyList(), ctx);
            adapter.featurePluginLoaded(plugin);
            List<String> normal = Arrays.asList("a", "b", "c", "d");
            assertEquals(normal, sorted(adapter, spec));
            spec.setCpuCapacity(8);
            assertEquals(Arrays.asList("c", "a", "b", "d"), sorted(adapter, spec));
            spec.setCpuCapacity((1L << 32) + 8);
            assertEquals(normal, sorted(adapter, spec));
            spec.setCpuCapacity(8);
            adapter.featurePluginUnloading(plugin);
            assertEquals(normal, sorted(adapter, spec));
        }
    }

    @Test
    public void preferencesAreAskedInThePlatformsOrderOfTheirKinds() throws Exception {
        HostCandidateFilterAdapter adapter = adapter(5000);
        HostAllocatorSpec spec = spec();
        spec.setSoftAvoidHostUuids(Collections.emptyList());
        List<String> asked = new ArrayList<>();
        Map<String, String> kinds = new LinkedHashMap<>();
        kinds.put("a", HostCandidatePreference.LOAD);
        kinds.put("b", "a kind of a later contract");
        kinds.put("c", null);
        kinds.put("d", HostCandidatePreference.LOCATION);
        kinds.put("e", HostCandidatePreference.LOCATION);
        List<GenericApplicationContext> contexts = new ArrayList<>();
        try {
            for (Map.Entry<String, String> e : kinds.entrySet()) {
                GenericApplicationContext ctx = new GenericApplicationContext();
                contexts.add(ctx);
                ctx.getBeanFactory().registerSingleton("preference", new HostCandidatePreference() {
                    @Override
                    public Set<String> prefer(String vm, String cluster, String op, String purpose,
                                              long memory, int cpuNum, Map<String, String> hosts) {
                        asked.add(e.getKey());
                        return hosts.keySet();
                    }

                    @Override
                    public String kind() {
                        return e.getValue();
                    }
                });
                ctx.refresh();
                adapter.featurePluginLoaded(new LoadedFeaturePlugin(e.getKey(), getClass().getClassLoader(),
                        Collections.emptyList(), Collections.emptyMap(), Collections.emptyList(), ctx));
            }
            sorted(adapter, spec);
            assertEquals(Arrays.asList("d", "e", "b", "c", "a"), asked);
        } finally {
            contexts.forEach(GenericApplicationContext::close);
        }
    }

    @Test
    public void invalidOrSlowPreferencesNeverRemoveAHostOrChangeTheNativeOrder() throws Exception {
        HostCandidateFilterAdapter adapter = adapter(200);
        HostAllocatorSpec spec = spec();
        spec.setSoftAvoidHostUuids(Collections.emptyList());
        CountDownLatch release = new CountDownLatch(1);
        try (GenericApplicationContext ctx = new GenericApplicationContext()) {
            ctx.getBeanFactory().registerSingleton("unknown", (HostCandidatePreference) (vm, cluster, op, purpose, memory, cpuNum, hosts) ->
                    new java.util.HashSet<>(Arrays.asList("c", "unknown")));
            ctx.getBeanFactory().registerSingleton("broken", (HostCandidatePreference) (vm, cluster, op, purpose, memory, cpuNum, hosts) -> {
                hosts.clear();
                return Collections.singleton("d");
            });
            ctx.getBeanFactory().registerSingleton("slow", (HostCandidatePreference) (vm, cluster, op, purpose, memory, cpuNum, hosts) -> {
                try {
                    release.await();
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
                return Collections.singleton("b");
            });
            ctx.refresh();
            LoadedFeaturePlugin plugin = new LoadedFeaturePlugin("p", getClass().getClassLoader(),
                    Collections.emptyList(), Collections.emptyMap(), Collections.emptyList(), ctx);
            adapter.featurePluginLoaded(plugin);
            assertEquals(Arrays.asList("a", "b", "c", "d"), sorted(adapter, spec));
            adapter.featurePluginUnloading(plugin);
        } finally {
            release.countDown();
        }
    }

    @Test
    public void refusedHostsAreRemoved() throws Exception {
        HostCandidateFilterAdapter adapter = adapter(5000);
        List<Object[]> calls1 = new ArrayList<>();
        List<Object[]> calls2 = new ArrayList<>();
        adapter.add("p2", Collections.singletonList(refusing(Collections.singletonMap("h3", "no"), calls2)));
        adapter.add("p1", Collections.singletonList(refusing(Collections.singletonMap("h2", "no baseline"), calls1)));
        HostAllocatorSpec spec = spec();
        List<HostVO> left = adapter.filterHostCandidates(hosts("h1", "h2", "h3"), spec);
        assertEquals(Collections.singletonList("h1"), uuids(left));
        // plugin id order, each seeing what the earlier ones left
        assertSame(spec.getVmInstance(), calls1.get(0)[0]);
        assertEquals("Start", calls1.get(0)[1]);
        assertEquals(Arrays.asList("h1", "h2", "h3"), calls1.get(0)[2]);
        assertEquals(Arrays.asList("h1", "h3"), calls2.get(0)[2]);
    }

    @Test
    public void refusingEveryHostFailsWithTheReasonsNamingThePlugin() throws Exception {
        HostCandidateFilterAdapter adapter = adapter(5000);
        Map<String, String> refused = new LinkedHashMap<>();
        for (int i = 1; i <= 7; i++) {
            refused.put("h" + i, "reason " + i);
        }
        adapter.add("p1", Collections.singletonList(refusing(refused, new ArrayList<>())));
        try {
            adapter.filterHostCandidates(hosts("h1", "h2", "h3", "h4", "h5", "h6", "h7"), spec());
            fail("an empty candidate list was returned");
        } catch (OperationFailureException e) {
            assertEquals("feature plugin[p1] failed in HostCandidateFilter: left no host: h1: reason 1; h2: reason 2; "
                    + "h3: reason 3; h4: reason 4; h5: reason 5; and 2 more; ", text(e));
        }
    }

    @Test
    public void theFilterThatLeavesNoHostNamesThePluginsThatRefusedTheOthers() throws Exception {
        HostCandidateFilterAdapter adapter = adapter(5000);
        adapter.add("p1", Collections.singletonList(refusing(Collections.singletonMap("h1", "no baseline"), new ArrayList<>())));
        adapter.add("p2", Collections.singletonList(refusing(Collections.emptyMap(), new ArrayList<>())));
        Map<String, String> refused = new LinkedHashMap<>();
        for (int i = 2; i <= 8; i++) {
            refused.put("h" + i, "full");
        }
        refused.put("not a candidate", "ignored");
        adapter.add("p3", Collections.singletonList(refusing(refused, new ArrayList<>())));
        adapter.add("p4", Collections.singletonList(refusing(Collections.singletonMap("h9", "no card"), new ArrayList<>())));
        try {
            adapter.filterHostCandidates(hosts("h1", "h2", "h3", "h4", "h5", "h6", "h7", "h8", "h9"), spec());
            fail("an empty candidate list was returned");
        } catch (OperationFailureException e) {
            assertEquals("feature plugin[p4] failed in HostCandidateFilter: left no host: h9: no card; "
                    + "refused before by feature plugin[p1]: h1: no baseline; refused before by feature plugin[p3]: h2: full; "
                    + "h3: full; h4: full; h5: full; h6: full; and 2 more; ", text(e));
        }
    }

    private static ErrorCodeList refusalOf(HostCandidateFilterAdapter adapter, String... hosts) {
        try {
            adapter.filterHostCandidates(hosts(hosts), spec());
            throw new AssertionError("the allocation goes on");
        } catch (OperationFailureException e) {
            return (ErrorCodeList) e.getErrorCode();
        }
    }

    @Test
    public void aUserReadsTheFirstReasonInTheirLanguageAndTheDetailsStayEnglish() throws Exception {
        HostCandidateFilterAdapter adapter = adapter(5000);
        // refused by an earlier plugin, without texts in any language
        ErrorCode plain = new ErrorCode("SYS.1006", "operation error", "no baseline");
        adapter.add("p1", Collections.singletonList((vm, op, candidates) -> Collections.singletonMap("h1", plain)));
        Map<String, ErrorCode> full = new LinkedHashMap<>();
        for (int i = 2; i <= 7; i++) {
            full.put("h" + i, reason("host h" + i + " allows at most 4 vCPUs", "h" + i, "4"));
        }
        adapter.add("p2", Collections.singletonList((vm, op, candidates) -> full));
        ErrorCodeList error = refusalOf(adapter, "h1", "h2", "h3", "h4", "h5", "h6", "h7");
        String details = "feature plugin[p2] failed in HostCandidateFilter: left no host: h2: host h2 allows at most 4 vCPUs; "
                + "h3: host h3 allows at most 4 vCPUs; h4: host h4 allows at most 4 vCPUs; h5: host h5 allows at most 4 vCPUs; "
                + "h6: host h6 allows at most 4 vCPUs; and 1 more; refused before by feature plugin[p1]: h1: no baseline";
        assertEquals(details, error.getDetails());
        assertEquals(5, error.getCauses().size());
        assertEquals(null, error.getGlobalErrorCode());

        GlobalErrorCodeI18nServiceImpl i18n = TestVmMigrationCheckAdapter.platformTexts("../conf");
        File texts = File.createTempFile("global-error-zh_CN.p2", ".json");
        try {
            FileUtils.writeStringToFile(texts, "{\"ORG_ZSTACK_PLUGIN_TEST_10001\":\"物理机 %1$s 最多可分配 %2$s 个 vCPU\"}", "UTF-8");
            i18n.featurePluginLoaded(new LoadedFeaturePlugin("p2", getClass().getClassLoader(), Collections.emptyList(),
                    Collections.singletonMap("i18n/globalErrorCodeMapping/global-error-zh_CN.p2.json", texts),
                    Collections.emptyList(), null));
            i18n.localizeErrorCode(error, "zh_CN");
        } finally {
            texts.delete();
        }
        assertEquals("物理机 h2 最多可分配 4 个 vCPU", error.getMessage());
        assertEquals(details, error.getDetails());
        // the plugin's own objects are not touched
        assertEquals(null, full.get("h2").getMessage());
    }

    @Test
    public void theReasonsOfAnEarlierPluginCount() throws Exception {
        HostCandidateFilterAdapter adapter = adapter(5000);
        adapter.add("p1", Collections.singletonList(refusing(Collections.singletonMap("h1", "one"), new ArrayList<>())));
        adapter.add("p2", Collections.singletonList(refusing(Collections.singletonMap("h2", "two"), new ArrayList<>())));
        assertEquals(Arrays.asList("two", "one"), refusalOf(adapter, "h1", "h2").getCauses().stream()
                .map(ErrorCode::getDetails).collect(Collectors.toList()));
    }

    // as a package that keeps a VM off a host only as long as another one is left
    private static HostCandidateFilter avoiding(String host, List<Object[]> calls) {
        HostCandidateFilter always = refusing(Collections.singletonMap(host, "avoided"), calls);
        return (vm, op, candidates) -> {
            Map<String, ErrorCode> refused = always.refuse(vm, op, candidates);
            return candidates.size() > 1 ? refused : null;
        };
    }

    // the candidates of each call, one after another
    private static String asked(List<Object[]> calls) {
        return calls.stream().map(call -> String.valueOf(call[2])).collect(Collectors.joining(" "));
    }

    @Test
    public void aFilterThatLooksAtAllCandidatesLeavesAHostWhateverItsName() throws Exception {
        Map<String, String> others = new LinkedHashMap<>();
        others.put("h2", "no network");
        others.put("h3", "no network");
        HostCandidateFilterAdapter adapter = adapter(5000);
        List<Object[]> calls = new ArrayList<>();
        adapter.add("p1", Collections.singletonList(avoiding("h1", calls)));
        adapter.add("p2", Collections.singletonList(refusing(others, calls)));
        assertEquals(Collections.singletonList("h1"), uuids(adapter.filterHostCandidates(hosts("h1", "h2", "h3"), spec())));
        assertEquals("[h1, h2, h3] [h2, h3] [h1, h2, h3] [h1]", asked(calls));

        // the names exchanged: a host is left at once, and nothing is asked twice
        calls.clear();
        adapter.add("p1", Collections.singletonList(refusing(others, calls)));
        adapter.add("p2", Collections.singletonList(avoiding("h1", calls)));
        assertEquals(Collections.singletonList("h1"), uuids(adapter.filterHostCandidates(hosts("h1", "h2", "h3"), spec())));
        assertEquals("[h1, h2, h3] [h1]", asked(calls));
    }

    @Test
    public void eachPluginThatRefusedAHostIsAskedAfterAllOthersUntilAHostIsLeft() throws Exception {
        HostCandidateFilterAdapter adapter = adapter(5000);
        List<Object[]> first = new ArrayList<>();
        List<Object[]> middle = new ArrayList<>();
        List<Object[]> last = new ArrayList<>();
        adapter.add("p1", Collections.singletonList(refusing(Collections.singletonMap("h3", "full"), first)));
        adapter.add("p2", Collections.singletonList(avoiding("h1", middle)));
        adapter.add("p3", Collections.singletonList(refusing(Collections.singletonMap("h2", "no network"), last)));
        assertEquals(Collections.singletonList("h1"), uuids(adapter.filterHostCandidates(hosts("h1", "h2", "h3"), spec())));
        assertEquals("[h1, h2, h3] [h3] [h1, h2, h3]", asked(first));
        assertEquals("[h1, h2] [h1, h2, h3] [h1]", asked(middle));
        assertEquals("[h2] [h2, h3] [h1, h2]", asked(last));
    }

    @Test
    public void theFirstErrorStandsWhereNoOrderLeavesAHost() throws Exception {
        HostCandidateFilterAdapter adapter = adapter(5000);
        List<Object[]> calls = new ArrayList<>();
        adapter.add("p1", Collections.singletonList(refusing(Collections.singletonMap("h1", "one"), calls)));
        adapter.add("p2", Collections.singletonList(refusing(Collections.emptyMap(), calls)));
        adapter.add("p3", Collections.singletonList(refusing(Collections.singletonMap("h2", "two"), calls)));
        adapter.add("p4", Collections.singletonList(refusing(Collections.singletonMap("h3", "three"), calls)));
        ErrorCodeList error = refusalOf(adapter, "h1", "h2", "h3");
        assertEquals("feature plugin[p4] failed in HostCandidateFilter: left no host: h3: three; "
                + "refused before by feature plugin[p1]: h1: one; refused before by feature plugin[p3]: h2: two", error.getDetails());
        assertEquals(Arrays.asList("three", "one", "two"), error.getCauses().stream()
                .map(ErrorCode::getDetails).collect(Collectors.toList()));
        // once, once with p1 and once with p3 after all others
        assertEquals(3 * 4, calls.size());

        // one plugin alone refuses hosts, with two filters: nothing is asked twice
        calls.clear();
        adapter.remove("p1");
        adapter.remove("p3");
        adapter.add("p4", Arrays.asList(refusing(Collections.singletonMap("h2", "two"), calls),
                refusing(Collections.singletonMap("h3", "three"), calls)));
        assertEquals("feature plugin[p4] failed in HostCandidateFilter: left no host: h3: three; "
                + "refused before by feature plugin[p4]: h2: two", refusalOf(adapter, "h2", "h3").getDetails());
        assertEquals(3, calls.size());
    }

    @Test
    public void aFilterThatFailsOrIsSilentWhenAskedAgainLeavesNoHost() throws Exception {
        CountDownLatch never = new CountDownLatch(1);
        AtomicInteger calls = new AtomicInteger();
        Runnable[] second = new Runnable[1];
        HostCandidateFilter strict = (vm, op, candidates) -> {
            if (calls.incrementAndGet() == 2) {
                second[0].run();
            }
            return Collections.singletonMap("h2", reason("no network"));
        };
        List<Runnable> failures = Arrays.asList(() -> {
            throw new IllegalStateException("broken");
        }, () -> {
            throw new OperationFailureException(reason("the networks are being read"));
        }, () -> {
            try {
                never.await();
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        });
        HostCandidateFilterAdapter adapter = adapter(300);
        adapter.add("p2", Collections.singletonList(avoiding("h1", new ArrayList<>())));
        try {
            for (HostCandidateFilter filter : Arrays.asList(strict, mustAnswer(strict))) {
                adapter.add("p3", Collections.singletonList(filter));
                for (HostAllocatorSpec spec : Arrays.asList(spec(),
                        startedBy(adapter, new HaStartVmInstanceMsg(), HostAllocationPurpose.HA_START))) {
                    for (Runnable failure : failures) {
                        second[0] = failure;
                        calls.set(0);
                        // without p3's answer p2 would leave h2, which p3 has refused
                        assertEquals("feature plugin[p3] failed in HostCandidateFilter: left no host: h2: no network; "
                                + "refused before by feature plugin[p2]: h1: avoided", errorOf(adapter, spec).getDetails());
                        assertEquals(2, calls.get());
                    }
                }
            }
            // the next plugin is asked last all the same
            adapter.add("p1", Collections.singletonList(refusing(Collections.singletonMap("h3", "full"), new ArrayList<>())));
            second[0] = failures.get(0);
            calls.set(0);
            assertEquals(Collections.singletonList("h1"), uuids(adapter.filterHostCandidates(hosts("h1", "h2", "h3"), spec())));
            assertEquals(3, calls.get());
        } finally {
            never.countDown();
        }
    }

    @Test
    public void aFilterThatThrowsItsOwnErrorFailsTheAllocationWithIt() throws Exception {
        HostCandidateFilterAdapter adapter = adapter(5000);
        ErrorCode[] own = {reason("the baseline is being changed")};
        adapter.add("p1", Collections.singletonList((vm, op, candidates) -> {
            throw new OperationFailureException(own[0]);
        }));
        for (String expected : Arrays.asList("the baseline is being changed",
                "feature plugin[p1] failed in HostCandidateFilter: refused without a reason")) {
            try {
                adapter.filterHostCandidates(hosts("h1", "h2"), spec());
                fail("the allocation goes on");
            } catch (OperationFailureException e) {
                assertEquals(expected, e.getErrorCode().getDetails());
            }
            own[0] = null;
        }
    }

    private static LoadedFeaturePlugin requiringContract(int minor, ApplicationContext ctx) throws Exception {
        Constructor<LoadedFeaturePlugin> c = LoadedFeaturePlugin.class.getDeclaredConstructor(String.class,
                ClassLoader.class, List.class, Map.class, List.class, ApplicationContext.class, int.class);
        c.setAccessible(true);
        return c.newInstance("p", TestHostCandidateFilterAdapter.class.getClassLoader(), Collections.emptyList(),
                Collections.emptyMap(), Collections.emptyList(), ctx, minor);
    }

    @Test
    public void beansOfBeforeContract18AreRefusedAtTheLoad() throws Exception {
        HostCandidateFilterAdapter adapter = adapter(5000);
        for (Object bean : new Object[]{(HostCandidateFilter) (vm, op, candidates) -> null,
                (HostCandidatePreference) (vm, cluster, op, purpose, memory, cpuNum, hosts) -> null}) {
            try (GenericApplicationContext ctx = new GenericApplicationContext()) {
                ctx.getBeanFactory().registerSingleton("bean", bean);
                ctx.refresh();
                adapter.featurePluginLoaded(requiringContract(8, ctx));
                try {
                    adapter.featurePluginLoaded(requiringContract(7, ctx));
                    fail("loaded");
                } catch (IllegalArgumentException e) {
                    assertTrue(e.getMessage(), e.getMessage().matches(
                            "org\\.zstack\\.header\\.plugin\\.contract\\.HostCandidate(Filter|Preference) requires contract >=1\\.8"));
                }
            }
        }
    }

    @Test
    public void aFilterThatThrowsFailsTheAllocation() throws Exception {
        HostCandidateFilterAdapter adapter = adapter(5000);
        adapter.add("p1", Collections.singletonList((vm, op, candidates) -> {
            throw new IllegalStateException("no baseline");
        }));
        try {
            adapter.filterHostCandidates(hosts("h1"), spec());
            fail("the allocation goes on");
        } catch (OperationFailureException e) {
            assertEquals("feature plugin[p1] failed in HostCandidateFilter: java.lang.IllegalStateException: no baseline; ",
                    text(e));
        }
    }

    @Test
    public void anAllocationGoesOnWithoutTheAnswerOfAFilterThatHangs() throws Exception {
        HostCandidateFilterAdapter adapter = adapter(200);
        CountDownLatch never = new CountDownLatch(1);
        AtomicInteger calls = new AtomicInteger();
        adapter.add("p1", Collections.singletonList((vm, op, candidates) -> {
            // for the first VM only
            if (calls.incrementAndGet() == 1) {
                try {
                    never.await();
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
            }
            return Collections.singletonMap("h2", reason("not here"));
        }));
        // the filter of another plugin still decides
        adapter.add("p2", Collections.singletonList((vm, op, candidates) -> Collections.singletonMap("h1", reason("not here"))));
        long start = System.currentTimeMillis();
        try {
            assertEquals(Arrays.asList("h2", "h3"), uuids(adapter.filterHostCandidates(hosts("h1", "h2", "h3"), spec())));
            long took = System.currentTimeMillis() - start;
            assertTrue(String.valueOf(took), took >= 180 && took < 1000);
            // the next VM is asked about, and its answer counts
            assertEquals(Collections.singletonList("h3"), uuids(adapter.filterHostCandidates(hosts("h1", "h2", "h3"), spec())));
        } finally {
            never.countDown();
        }
    }

    private static HostCandidateFilter mustAnswer(HostCandidateFilter filter) {
        return new HostCandidateFilter() {
            @Override
            public Map<String, ErrorCode> refuse(VmInstanceInventory vm, String op, List<String> candidates) {
                return filter.refuse(vm, op, candidates);
            }

            @Override
            public boolean mustAnswer() {
                return true;
            }
        };
    }

    private static ErrorCode errorOf(HostCandidateFilterAdapter adapter, HostAllocatorSpec spec) {
        try {
            List<HostVO> left = adapter.filterHostCandidates(hosts("h1", "h2"), spec);
            throw new AssertionError("the allocation goes on with " + uuids(left));
        } catch (OperationFailureException e) {
            return e.getErrorCode();
        }
    }

    // the VM is started by the message, the allocation asked for with the purpose
    private static HostAllocatorSpec startedBy(HostCandidateFilterAdapter adapter, NeedReplyMessage message,
                                               HostAllocationPurpose purpose) {
        VmInstanceSpec vm = new VmInstanceSpec();
        vm.setMessage(message);
        AllocateHostMsg msg = new AllocateHostMsg();
        msg.setVmInstance(spec().getVmInstance());
        msg.setVmOperation("Start");
        msg.setPurpose(purpose);
        adapter.beforeVmAllocateHost(msg, vm);
        return HostAllocatorSpec.fromAllocationMsg(msg);
    }

    @Test
    public void noHostIsUsedWithoutTheAnswerOfAFilterThatMustAnswer() throws Exception {
        HostCandidateFilterAdapter adapter = adapter(1000);
        CountDownLatch never = new CountDownLatch(1);
        adapter.add("p1", Collections.singletonList(mustAnswer((vm, op, candidates) -> {
            try {
                never.await();
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
            return null;
        })));
        try {
            ErrorCode error = errorOf(adapter, startedBy(adapter, new StartVmInstanceMsg(), HostAllocationPurpose.ALLOCATE));
            assertEquals("ORG_ZSTACK_PLUGIN_SDK_10004", error.getGlobalErrorCode());
            assertEquals(Arrays.asList("p1", "1"), Arrays.asList(error.getFormatArgs()));
            // a plugin that hangs keeps no VM down after a host has failed, a cloud router neither
            for (HostAllocatorSpec ha : Arrays.asList(
                    startedBy(adapter, new HaStartVmInstanceMsg(), HostAllocationPurpose.HA_START),
                    startedBy(adapter, new HaStartVmInstanceMsg(), HostAllocationPurpose.ALLOCATE),
                    startedBy(adapter, null, HostAllocationPurpose.HA_PRECHECK))) {
                assertEquals(Arrays.asList("h1", "h2"), uuids(adapter.filterHostCandidates(hosts("h1", "h2"), ha)));
            }
            // four calls hang: it is not asked any more, and nothing waits
            long start = System.currentTimeMillis();
            assertEquals("ORG_ZSTACK_PLUGIN_SDK_10004", errorOf(adapter, spec()).getGlobalErrorCode());
            assertTrue(System.currentTimeMillis() - start < 500);
            // disabled, it is in nobody's way
            adapter.remove("p1");
            assertEquals(Arrays.asList("h1", "h2"), uuids(adapter.filterHostCandidates(hosts("h1", "h2"), spec())));
        } finally {
            never.countDown();
        }
    }

    @Test
    public void aFilterThatMustAnswerIsNoLongerWaitedForOnceItsPluginIsDisabled() throws Exception {
        HostCandidateFilterAdapter adapter = adapter(200);
        CountDownLatch never = new CountDownLatch(1);
        adapter.add("p1", Collections.singletonList(mustAnswer((vm, op, candidates) -> {
            adapter.remove("p1");
            try {
                never.await();
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
            return null;
        })));
        try {
            assertEquals(Arrays.asList("h1", "h2"), uuids(adapter.filterHostCandidates(hosts("h1", "h2"), spec())));
        } finally {
            never.countDown();
        }
    }

    @Test
    public void aFilterThatMustAnswerTellsTheUserWhyThereIsNoHost() throws Exception {
        HostCandidateFilterAdapter adapter = adapter(5000);
        RuntimeException[] thrown = {new IllegalStateException("no baseline")};
        adapter.add("p1", Collections.singletonList(mustAnswer((vm, op, candidates) -> {
            if (thrown[0] != null) {
                throw thrown[0];
            }
            return Collections.singletonMap("h1", reason("not here"));
        })));
        ErrorCode error = errorOf(adapter, spec());
        assertEquals("ORG_ZSTACK_PLUGIN_SDK_10005", error.getGlobalErrorCode());
        assertEquals(Collections.singletonList("p1"), Arrays.asList(error.getFormatArgs()));
        thrown[0] = new OperationFailureException(reason("the baseline is being measured"));
        assertEquals("the baseline is being measured", errorOf(adapter, spec()).getDetails());
        thrown[0] = null;
        assertEquals(Collections.singletonList("h2"), uuids(adapter.filterHostCandidates(hosts("h1", "h2"), spec())));
    }

    // the order of each declaration of a host filter in the spring files of a folder, by "<file>:<bean id>"
    private static Map<String, Integer> filterOrders(File folder) throws Exception {
        Map<String, Integer> orders = new LinkedHashMap<>();
        File[] files = folder.listFiles((d, n) -> n.endsWith(".xml"));
        if (files == null) {
            return orders;
        }
        DocumentBuilderFactory f = DocumentBuilderFactory.newInstance();
        f.setNamespaceAware(true);
        for (File file : files) {
            NodeList extensions = f.newDocumentBuilder().parse(file)
                    .getElementsByTagNameNS("http://zstack.org/schema/zstack", "extension");
            for (int i = 0; i < extensions.getLength(); i++) {
                Element e = (Element) extensions.item(i);
                if (!HostAllocatorFilterExtensionPoint.class.getName().equals(e.getAttribute("interface"))) {
                    continue;
                }
                Element bean = (Element) e.getParentNode().getParentNode();
                String order = e.getAttribute("order");
                String id = bean.getAttribute("id").isEmpty() ? "#" + i : bean.getAttribute("id");
                orders.put(file.getName() + ":" + id, order.isEmpty() ? 0 : Integer.parseInt(order));
            }
        }
        return orders;
    }

    @Test
    public void theFilterIsDeclaredBelowEveryPlatformFilter() throws Exception {
        // the module's folder is compute/ of the repository
        File repo = new File(System.getProperty("user.dir")).getParentFile();
        Map<String, Integer> orders = filterOrders(new File(repo, "conf/springConfigXml"));
        orders.putAll(filterOrders(new File(repo, "premium/conf/springConfigXml")));
        Integer adapter = orders.remove("VmInstanceManager.xml:HostCandidateFilterAdapter");
        assertTrue(orders.toString(), adapter != null && orders.size() > 1);
        // the registry calls the filters by order, the greatest first (PluginRegistryImpl.java:29-33)
        orders.forEach((declaration, order) -> assertTrue(declaration + " has the order " + order
                + ", not above the plugins' filter's " + adapter, order > adapter));
    }

    @Test
    public void noPluginFilterLeavesTheCandidatesAsTheyAre() throws Exception {
        HostCandidateFilterAdapter adapter = adapter(5000);
        List<HostVO> candidates = hosts("h1", "h2");
        assertSame(candidates, adapter.filterHostCandidates(candidates, spec()));
        // a plugin loaded and unloaded leaves nothing behind
        List<Object[]> calls = new ArrayList<>();
        adapter.add("p1", Collections.singletonList(refusing(Collections.singletonMap("h1", "no"), calls)));
        adapter.remove("p1");
        assertSame(candidates, adapter.filterHostCandidates(candidates, spec()));
        assertTrue(calls.isEmpty());
        // a filter refusing nothing leaves them too
        adapter.add("p1", Collections.singletonList(refusing(Collections.emptyMap(), calls)));
        assertSame(candidates, adapter.filterHostCandidates(candidates, spec()));
        assertEquals(1, calls.size());
    }
}
