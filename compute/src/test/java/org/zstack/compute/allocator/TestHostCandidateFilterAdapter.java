package org.zstack.compute.allocator;

import org.junit.After;
import org.junit.Test;
import org.zstack.core.plugin.FeaturePluginHookCalls;
import org.zstack.core.thread.ThreadFacade;
import org.zstack.header.allocator.HostAllocatorFilterExtensionPoint;
import org.zstack.header.allocator.HostAllocatorSpec;
import org.zstack.header.errorcode.ErrorCode;
import org.zstack.header.errorcode.OperationFailureException;
import org.zstack.header.host.HostVO;
import org.zstack.header.plugin.contract.HostCandidateFilter;
import org.zstack.header.vm.VmInstanceInventory;
import org.w3c.dom.Element;
import org.w3c.dom.NodeList;

import javax.xml.parsers.DocumentBuilderFactory;
import java.io.File;
import java.lang.reflect.Field;
import java.lang.reflect.Proxy;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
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
    private final ExecutorService pool = Executors.newCachedThreadPool();

    private HostCandidateFilterAdapter adapter(long boundMillis) throws Exception {
        HostCandidateFilterAdapter adapter = new HostCandidateFilterAdapter(boundMillis);
        adapter.calls = new FeaturePluginHookCalls("HostCandidateFilter") {
            @Override
            protected ErrorCode error(String fmt, Object... args) {
                return new ErrorCode("ORG_ZSTACK_PLUGIN_SDK_10002", "operation error", String.format(fmt, args));
            }
        };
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

    private static HostCandidateFilter refusing(Map<String, String> refused, List<Object[]> calls) {
        return (vm, op, candidates) -> {
            calls.add(new Object[]{vm, op, new ArrayList<>(candidates)});
            return refused;
        };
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
    public void aFilterPastItsBoundFailsTheAllocation() throws Exception {
        HostCandidateFilterAdapter adapter = adapter(200);
        CountDownLatch never = new CountDownLatch(1);
        adapter.add("p1", Collections.singletonList((vm, op, candidates) -> {
            try {
                never.await();
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
            return null;
        }));
        long start = System.currentTimeMillis();
        try {
            adapter.filterHostCandidates(hosts("h1"), spec());
            fail("the allocation goes on");
        } catch (OperationFailureException e) {
            long took = System.currentTimeMillis() - start;
            assertTrue(String.valueOf(took), took >= 180 && took < 1000);
            assertEquals("feature plugin[p1] failed in HostCandidateFilter: did not finish in 0.2 s; ", text(e));
        } finally {
            never.countDown();
        }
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
