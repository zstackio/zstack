package org.zstack.kvm;

import org.junit.After;
import org.junit.Before;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;
import org.zstack.compute.host.HostGlobalConfig;
import org.zstack.core.cloudbus.CloudBus;
import org.zstack.core.cloudbus.CloudBusCallBack;
import org.zstack.core.cloudbus.ResourceDestinationMaker;
import org.zstack.core.config.GlobalConfig;
import org.zstack.core.thread.ChainTask;
import org.zstack.core.thread.SyncTaskChain;
import org.zstack.core.thread.ThreadFacade;
import org.zstack.header.core.NoErrorCompletion;
import org.zstack.header.core.ReturnValueCompletion;
import org.zstack.header.errorcode.ErrorCode;
import org.zstack.header.host.Host;
import org.zstack.header.host.HostState;
import org.zstack.header.host.HostStatus;
import org.zstack.header.host.HostVO;
import org.zstack.header.host.ReconnectHostMsg;
import org.zstack.header.message.MessageReply;
import org.zstack.header.rest.JsonAsyncRESTCallback;
import org.zstack.header.rest.RESTFacade;
import org.zstack.kvm.KVMAgentCommands.ApplyFeaturePluginCmd;
import org.zstack.kvm.KVMAgentCommands.ApplyFeaturePluginRsp;
import org.zstack.kvm.KVMAgentCommands.HostFactResponse;

import java.io.File;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.lang.reflect.Field;
import java.lang.reflect.InvocationHandler;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.*;
import java.util.concurrent.TimeUnit;
import java.util.stream.Collectors;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

/**
 * How a push reaches a host and when a host that did not take one is reconnected. The queues of the management node, the
 * agent, the bus and the tasks of a host are fakes: an agent answers when the test says so.
 */
public class TestKvmFeaturePluginPush {
    private static final String HOST = "h1";
    @Rule
    public TemporaryFolder tmp = new TemporaryFolder();

    private static class Call {
        ApplyFeaturePluginCmd cmd;
        JsonAsyncRESTCallback<ApplyFeaturePluginRsp> callback;
        long timeoutSeconds;
    }

    private final TestKvmFeaturePluginMarks.TaggingDeployer deployer = new TestKvmFeaturePluginMarks.TaggingDeployer() {
        @Override
        List<HostVO> connectedHosts(Collection<String> hostUuids) {
            return hostUuids.stream().filter(connected::contains).map(TestKvmFeaturePluginPush::host).collect(Collectors.toList());
        }

        @Override
        List<String> connectedHosts() {
            return new ArrayList<>(new TreeSet<>(connected));
        }

        // takes over what zstack-ctl laid out
        @Override
        public void agentPartsChanged() {
            try {
                TestKvmFeaturePluginPush.this.index("p aa\n");
            } catch (IOException e) {
                throw new UncheckedIOException(e);
            }
        }
    };
    private final Map<String, Deque<ChainTask>> queues = new HashMap<>();
    private final Deque<Call> calls = new ArrayDeque<>();
    private final Deque<JsonAsyncRESTCallback<HostFactResponse>> facts = new ArrayDeque<>();
    private final Set<String> connected = new HashSet<>(Arrays.asList(HOST, "h2"));
    private final Set<String> busy = new HashSet<>();
    private final Set<String> deleted = new HashSet<>();
    private final Set<String> othersHosts = new HashSet<>();
    private final Map<String, CloudBusCallBack> reconnects = new TreeMap<>();
    private final List<String[]> answers = new ArrayList<>();
    private final TestKvmFeaturePluginMarks.Trigger trigger = new TestKvmFeaturePluginMarks.Trigger();
    private String oldUrlScheme;
    private String oldParallelism;

    private static KVMHostVO host(String uuid) {
        KVMHostVO vo = new KVMHostVO();
        vo.setUuid(uuid);
        vo.setManagementIp("127.0.0.1");
        vo.setState(HostState.Enabled);
        vo.setStatus(HostStatus.Connected);
        return vo;
    }

    @Before
    public void setUp() throws Exception {
        oldUrlScheme = KVMGlobalProperty.AGENT_URL_SCHEME;
        KVMGlobalProperty.AGENT_URL_SCHEME = "http";
        oldParallelism = HostGlobalConfig.HOST_LOAD_PARALLELISM_DEGREE.value();
        parallelism("10");
        index("p aa\n");
        set("thdf", fake(ThreadFacade.class, (proxy, method, args) -> {
            if (method.getName().equals("chainSubmit")) {
                ChainTask task = (ChainTask) args[0];
                Deque<ChainTask> queue = queues.computeIfAbsent(task.getSyncSignature(), k -> new ArrayDeque<>());
                queue.add(task);
                if (queue.size() == 1) {
                    runFirst(queue);
                }
            }
            return null;
        }));
        set("restf", fake(RESTFacade.class, (proxy, method, args) -> {
            if (((String) args[0]).endsWith(KVMConstant.KVM_HOST_FACT_PATH)) {
                facts.add((JsonAsyncRESTCallback<HostFactResponse>) args[2]);
                return null;
            }
            assertEquals("asyncJsonPostWithSafeLogging", method.getName());
            assertTrue((String) args[0], ((String) args[0]).endsWith(KVMConstant.FEATURE_PLUGIN_APPLY_PATH));
            Call call = new Call();
            call.cmd = (ApplyFeaturePluginCmd) args[1];
            call.callback = (JsonAsyncRESTCallback<ApplyFeaturePluginRsp>) args[2];
            call.timeoutSeconds = ((TimeUnit) args[3]).toSeconds((Long) args[4]);
            calls.add(call);
            return null;
        }));
        set("bus", fake(CloudBus.class, (proxy, method, args) -> {
            if (method.getName().equals("send") && args[0] instanceof ReconnectHostMsg) {
                assertNull(reconnects.put(((ReconnectHostMsg) args[0]).getHostUuid(), (CloudBusCallBack) args[1]));
            }
            return null;
        }));
        set("destMaker", fake(ResourceDestinationMaker.class, (proxy, method, args) -> !othersHosts.contains((String) args[0])));
        set("factory", new KVMHostFactory() {
            @Override
            public KVMHostContext getHostContext(String hostUuid) {
                return createHostContext(deleted.contains(hostUuid) ? null : host(hostUuid));
            }

            @Override
            public Host getHost(HostVO vo) {
                return new KVMHost((KVMHostVO) vo, getHostContext(vo.getUuid())) {
                    @Override
                    void noRunningTaskOnHost(ReturnValueCompletion<Boolean> completion) {
                        completion.success(!busy.contains(vo.getUuid()));
                    }
                };
            }
        });
    }

    @After
    public void tearDown() throws Exception {
        KVMGlobalProperty.AGENT_URL_SCHEME = oldUrlScheme;
        parallelism(oldParallelism);
    }

    private static void parallelism(String value) throws Exception {
        Method m = GlobalConfig.class.getDeclaredMethod("setValue", String.class);
        m.setAccessible(true);
        m.invoke(HostGlobalConfig.HOST_LOAD_PARALLELISM_DEGREE, value);
    }

    private static Object fake(Class<?> type, InvocationHandler handler) {
        return Proxy.newProxyInstance(TestKvmFeaturePluginPush.class.getClassLoader(), new Class[]{type}, handler);
    }

    private void set(String field, Object value) throws Exception {
        Field f = KvmFeaturePluginAgentDeployer.class.getDeclaredField(field);
        f.setAccessible(true);
        f.set(deployer, value);
    }

    private static void runFirst(Deque<ChainTask> queue) {
        queue.peek().run(new SyncTaskChain() {
            @Override
            public void next() {
                queue.poll();
                if (!queue.isEmpty()) {
                    runFirst(queue);
                }
            }
        });
    }

    private void index(String lines) throws IOException {
        if (deployer.index == null) {
            deployer.index = new File(tmp.getRoot(), "index").getAbsolutePath();
        }
        Files.write(new File(deployer.index).toPath(), lines.getBytes(StandardCharsets.UTF_8));
    }

    // the sha256 null removes the plugin
    private void push(String hostUuid, String sha256) {
        ApplyFeaturePluginCmd cmd = new ApplyFeaturePluginCmd();
        cmd.pluginId = "p";
        cmd.sha256 = sha256;
        deployer.push(hostUuid, cmd, new NoErrorCompletion() {
            @Override
            public void done() {
            }
        }, answers::add);
    }

    private void agentAnswers(boolean success, String status, String error) {
        ApplyFeaturePluginRsp rsp = new ApplyFeaturePluginRsp();
        rsp.setError(error);
        rsp.setSuccess(success);
        rsp.status = status;
        calls.poll().callback.success(rsp);
    }

    private void agentGivesNoAnswer() {
        ErrorCode err = new ErrorCode();
        err.setCode("SYS.1004");
        err.setDetails("timeout");
        calls.poll().callback.fail(err);
    }

    // each of reported is {plugin id, status, sha256}, null: the agent reports nothing
    private void connect(String[]... reported) {
        KVMHostInventory inv = new KVMHostInventory();
        inv.setUuid(HOST);
        KVMHostConnectedContext context = new KVMHostConnectedContext();
        context.setInventory(inv);
        context.setBaseUrl("http://127.0.0.1:7070");
        if (reported != null) {
            context.setFeaturePlugins(Arrays.stream(reported).collect(Collectors.toMap(r -> r[0], r -> {
                Map<String, String> status = new HashMap<>();
                status.put("status", r[1]);
                status.put("sha256", r[2]);
                return status;
            })));
        }
        deployer.createKvmHostConnectingFlow(context).run(trigger, new HashMap());
    }

    private void waiting(String... hosts) {
        for (String host : hosts) {
            deployer.writeTag(host, true, "featurePlugin::deploying::p");
        }
    }

    @Test
    public void aHostWhosePlaybookListedOtherPartsGetsThoseOfTheConnectingNode() throws Exception {
        index("a a1\nb b1\nc c1\n");
        Files.write(new File(tmp.getRoot(), "a.tar.gz").toPath(), new byte[]{1});
        Files.write(new File(tmp.getRoot(), "b.tar.gz").toPath(), new byte[]{2});

        // d is not removed: this node may lack its package files; e is, it is disabled or uninstalled
        Arrays.asList("a", "b", "c", "d").forEach(id -> deployer.enabled.put(id, id + "1"));
        connect(new String[]{"b", "Loaded", "b0"}, new String[]{"c", "Loaded", "c1"}, new String[]{"d", "Loaded", "d1"},
                new String[]{"e", "Loaded", "e1"});
        assertEquals("a a1 AQ==", String.join(" ", calls.peek().cmd.pluginId, calls.peek().cmd.sha256, calls.peek().cmd.archive));
        agentAnswers(true, "Loaded", null);
        assertEquals("b b1 Ag==", String.join(" ", calls.peek().cmd.pluginId, calls.peek().cmd.sha256, calls.peek().cmd.archive));
        agentGivesNoAnswer();
        assertEquals("e", calls.peek().cmd.pluginId);
        assertNull(calls.peek().cmd.sha256);
        assertEquals(0, trigger.next);
        agentAnswers(true, null, null);
        assertTrue(calls.isEmpty());
        assertEquals(1, trigger.next);
        assertEquals(Collections.singleton("featurePlugin::deploying::b"), deployer.of(HOST));
    }

    @Test
    public void aHostWithTheListedPartsGetsNothingAtItsConnection() throws Exception {
        index("p aa\nq bb\n");
        // q is not meant for this host
        connect(new String[]{"p", "Loaded", "aa"}, new String[]{"q", "Incompatible", "bb"});
        // an older agent names no package, the one before it no plugin
        connect(new String[]{"p", "Loaded", null}, new String[]{"q", "Loaded", null});
        connect((String[][]) null);
        assertTrue(calls.isEmpty());
        assertEquals(3, trigger.next);
    }

    @Test
    public void aHostThatStayedConnectedGetsThePartsOfItsNodeAfterTheStart() throws Exception {
        // h1 has p of an upgrade that was undone, h2 what this node lists, h3 is away, h4 belongs to another node
        connected.addAll(Arrays.asList("h3", "h4"));
        othersHosts.add("h4");
        Files.write(new File(tmp.getRoot(), "p.tar.gz").toPath(), new byte[]{1});
        // a command laid p out while the node started, the module got its parts before
        index("p cc\n");
        // an upgrade this node is still to follow
        deployer.enabled.put("p", "bb");
        compareHosts();
        assertTrue("the upgrade brings its own pushes", calls.isEmpty());

        deployer.enabled.put("p", "aa");
        compareHosts();
        assertEquals(1, calls.size());
        assertEquals("p aa AQ==", String.join(" ", calls.peek().cmd.pluginId, calls.peek().cmd.sha256, calls.peek().cmd.archive));
        assertEquals("the page shows it until the host has it", 1, deployer.of(HOST).size());
        agentAnswers(true, "Loaded", null);
        assertTrue(deployer.of(HOST).isEmpty());
    }

    private void compareHosts() {
        deployer.compareConnectedHosts();
        for (String sha256 : new String[]{"bb", "aa"}) {
            HostFactResponse rsp = new HostFactResponse();
            Map<String, String> status = new HashMap<>();
            status.put("status", "Loaded");
            status.put("sha256", sha256);
            rsp.setFeaturePlugins(Collections.singletonMap("p", status));
            facts.poll().success(rsp);
        }
        assertTrue("one push for all hosts, once each has answered", calls.isEmpty());
        facts.poll().fail(new ErrorCode());
        assertTrue(facts.isEmpty());
    }

    @Test
    public void aPushGoesToTheAgentWhateverRunsOnTheHostAndWaitsLongerThanAnAgentPartMayTake() {
        busy.add(HOST);
        push(HOST, "aa");
        assertEquals(1, calls.size());
        assertEquals(90, calls.peek().timeoutSeconds);
        agentAnswers(true, "Loaded", null);
        assertEquals(1, answers.size());
        assertNull(answers.get(0)[0]);
    }

    @Test
    public void aHostGetsOnePushAtATime() throws IOException {
        push(HOST, "aa");
        push("h2", "aa");
        assertEquals(2, calls.size());
        index("p bb\n");
        push(HOST, "bb");
        assertEquals(2, calls.size());

        agentAnswers(true, "Loaded", null);
        assertEquals(Arrays.asList("aa", "bb"), calls.stream().map(c -> c.cmd.sha256).collect(Collectors.toList()));
        assertEquals(1, answers.size());
    }

    @Test
    public void aPushThatWaitedWhileThePluginChangedAgainIsLeftToTheLaterOne() throws IOException {
        push(HOST, "aa");
        index("p bb\n");
        push(HOST, "bb");
        index("");
        push(HOST, null);
        agentAnswers(true, "Loaded", null);
        // bb is never sent
        assertEquals(2, answers.size());
        assertNull(answers.get(1));
        assertEquals(1, calls.size());
        assertNull(calls.peek().cmd.sha256);
        agentAnswers(true, null, null);
        assertEquals(3, answers.size());
        assertNull(answers.get(2)[0]);
    }

    @Test
    public void aPushToAHostDeletedMeanwhileEndsAndLeavesItsQueue() {
        push(HOST, "aa");
        push(HOST, "aa");
        deleted.add(HOST);
        agentAnswers(true, "Loaded", null);
        assertEquals(0, calls.size());
        assertEquals("Waiting", answers.get(1)[0]);
        assertTrue(queues.values().stream().allMatch(Deque::isEmpty));
    }

    @Test
    public void aPushWithoutAnswerIsRepeatedOnceAndAReportedFailureNever() {
        push(HOST, "aa");
        agentGivesNoAnswer();
        assertTrue(answers.isEmpty());
        assertEquals(1, calls.size());
        agentGivesNoAnswer();
        assertEquals(0, calls.size());
        assertEquals(1, answers.size());
        assertEquals("Waiting", answers.get(0)[0]);

        push(HOST, "aa");
        agentAnswers(false, null, "cannot clean up");
        assertEquals(0, calls.size());
        assertEquals("Waiting", answers.get(1)[0]);
        assertEquals("cannot clean up", answers.get(1)[2]);
    }

    @Test
    public void aHostIsReconnectedOnlyWhenNoTaskRunsOnIt() {
        waiting(HOST, "h2");
        busy.add(HOST);
        deployer.reconnectWaitingHosts();
        assertEquals(Collections.singleton("h2"), reconnects.keySet());

        busy.clear();
        deployer.reconnectWaitingHosts();
        // h2 is still being reconnected
        assertEquals(new TreeSet<>(Arrays.asList(HOST, "h2")), reconnects.keySet());

        // one whose reconnection failed is asked for again
        reconnects.remove(HOST).run(new MessageReply());
        deployer.reconnectWaitingHosts();
        assertTrue(reconnects.containsKey(HOST));
    }

    @Test
    public void aHostOfAnotherNodeOrWithoutConnectionIsNotReconnected() {
        waiting(HOST, "h2", "h3");
        othersHosts.add("h2");
        deployer.reconnectWaitingHosts();
        assertEquals(Collections.singleton(HOST), reconnects.keySet());
    }

    @Test
    public void aHostWhosePushRunsOrIsStillInLineIsNotReconnected() {
        // one push at a time
        deployer.pushAndWait(Arrays.asList(new String[]{HOST, "p"}, new String[]{"h2", "p"}), Collections.singletonMap("p", "aa"),
                Collections.singletonMap("p", "archive"), 1, 0);
        assertEquals(1, calls.size());
        assertEquals(1, deployer.of(HOST).size());
        assertEquals(1, deployer.of("h2").size());
        deployer.reconnectWaitingHosts();
        assertTrue(reconnects.isEmpty());

        agentAnswers(true, "Loaded", null);
        deployer.reconnectWaitingHosts();
        assertTrue(deployer.of(HOST).isEmpty());
        assertTrue(reconnects.isEmpty());

        agentAnswers(false, null, "no archive");
        assertEquals(Collections.singleton("h2"), reconnects.keySet());
    }

    @Test
    public void aHostThatRefusedOrFailedToLoadIsNotReconnected() {
        deployer.writeTag(HOST, false, "featurePlugin::deploying::p::Refused::::contract");
        deployer.writeTag("h2", false, "featurePlugin::deploying::p::Failed::1.0.0::boom");
        deployer.reconnectWaitingHosts();
        assertTrue(reconnects.isEmpty());
    }

    @Test
    public void aHostThatReportsAFailedRemovalIsReconnectedAfterItsTasks() throws IOException {
        index("");
        busy.add(HOST);
        deployer.pushAndWait(Collections.singletonList(new String[]{HOST, "p"}), Collections.emptyMap(), Collections.emptyMap(), 10, 0);
        agentAnswers(false, null, "the lock is held");
        assertTrue(reconnects.isEmpty());
        busy.clear();
        deployer.reconnectWaitingHosts();
        assertEquals(Collections.singleton(HOST), reconnects.keySet());
    }
}
