package org.zstack.kvm;

import org.apache.logging.log4j.Level;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.core.Appender;
import org.apache.logging.log4j.core.LogEvent;
import org.apache.logging.log4j.core.Logger;
import org.apache.logging.log4j.core.appender.AbstractAppender;
import org.apache.logging.log4j.core.config.Configurator;
import org.apache.logging.log4j.core.config.Property;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;
import org.zstack.compute.host.HostGlobalConfig;
import org.zstack.core.cloudbus.CloudBus;
import org.zstack.core.cloudbus.CloudBusCallBack;
import org.zstack.core.cloudbus.ResourceDestinationMaker;
import org.zstack.core.config.GlobalConfig;
import org.zstack.core.config.GlobalConfigFacade;
import org.zstack.core.db.DatabaseFacade;
import org.zstack.core.plugin.DeclaredDefaults;
import org.zstack.core.thread.ThreadFacade;
import org.zstack.header.errorcode.ErrorCode;
import org.zstack.header.host.HostAfterConnectedExtensionPoint;
import org.zstack.header.host.HostInventory;
import org.zstack.header.host.HostState;
import org.zstack.header.host.HostStatus;
import org.zstack.header.rest.JsonAsyncRESTCallback;
import org.zstack.header.rest.RESTFacade;
import org.zstack.kvm.KVMAgentCommands.HostProcessPhysicalMemoryUsageAlarmCmd;
import org.zstack.kvm.KVMAgentCommands.PingCmd;
import org.zstack.kvm.KVMAgentCommands.PingResponse;

import java.lang.reflect.Field;
import java.lang.reflect.InvocationHandler;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.List;
import java.util.concurrent.TimeUnit;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;
import static org.zstack.utils.clouderrorcode.CloudOperationsErrorCode.ORG_ZSTACK_KVM_10015;
import static org.zstack.utils.clouderrorcode.CloudOperationsErrorCode.ORG_ZSTACK_KVM_10016;
import static org.zstack.utils.clouderrorcode.CloudOperationsErrorCode.ORG_ZSTACK_KVM_10017;

/**
 * What the management node does with a kvmagent's report of being over the hard memory limit when the restart is
 * refused. The bus, the agent and the timer are fakes: a restart gets the answer set here, and a waiting task runs when
 * the test says so.
 */
public class TestKvmAgentRestartRetry {
    private static final String HOST = "host1";
    private static final long GB = 1L << 30;

    private final KVMHostFactory factory = new KVMHostFactory();
    private final Deque<Runnable> waiting = new ArrayDeque<>();
    private final List<String> logged = new ArrayList<>();
    private final Logger logger = (Logger) LogManager.getLogger(KVMHostFactory.class);
    private int restarts;
    private int pings;
    private long waitedSeconds;
    private String refusal = ORG_ZSTACK_KVM_10016;
    private String hostKnownToAgent = HOST;
    private boolean agentAnswers = true;
    private boolean managedHere = true;
    private String oldPingTimeout;
    private String oldUrlScheme;
    private Appender appender;
    private Level oldLevel;

    @Before
    public void setUp() throws Exception {
        set("bus", fake(CloudBus.class, (proxy, method, args) -> {
            if (method.getName().equals("send") && args[0] instanceof RestartKvmAgentMsg) {
                assertEquals(HOST, ((RestartKvmAgentMsg) args[0]).getHostUuid());
                restarts++;
                if (args.length > 1) {
                    ((CloudBusCallBack) args[1]).run(restartReply());
                }
            }
            return null;
        }));
        set("thdf", fake(ThreadFacade.class, (proxy, method, args) -> {
            if (method.getName().equals("submitTimeoutTask")) {
                waitedSeconds += ((TimeUnit) args[1]).toSeconds((Long) args[2]);
                waiting.add((Runnable) args[0]);
            }
            return null;
        }));
        set("restf", fake(RESTFacade.class, (proxy, method, args) -> {
            if (method.getName().equals("asyncJsonPost")) {
                ping((String) args[0], (PingCmd) args[1], (JsonAsyncRESTCallback<PingResponse>) args[2]);
            }
            return null;
        }));
        set("destMaker", fake(ResourceDestinationMaker.class, (proxy, method, args) ->
                method.getName().equals("isManagedByUs") ? managedHere : null));
        set("dbf", fake(DatabaseFacade.class, (proxy, method, args) ->
                method.getName().equals("findByUuid") ? host() : null));
        set("gcf", fake(GlobalConfigFacade.class, (proxy, method, args) ->
                method.getName().equals("getConfigValue") ? 5 * GB : null));
        set("declaredDefaults", new DeclaredDefaults());
        oldPingTimeout = HostGlobalConfig.PING_HOST_TIMEOUT.value();
        setPingTimeout("5");
        oldUrlScheme = KVMGlobalProperty.AGENT_URL_SCHEME;
        KVMGlobalProperty.AGENT_URL_SCHEME = "http";
        appender = new AbstractAppender("restart-retry", null, null, true, Property.EMPTY_ARRAY) {
            @Override
            public void append(LogEvent event) {
                logged.add(event.getMessage().getFormattedMessage());
            }
        };
        appender.start();
        logger.addAppender(appender);
        oldLevel = logger.getLevel();
        Configurator.setLevel(logger.getName(), Level.WARN);
    }

    @After
    public void tearDown() throws Exception {
        logger.removeAppender(appender);
        Configurator.setLevel(logger.getName(), oldLevel);
        setPingTimeout(oldPingTimeout);
        KVMGlobalProperty.AGENT_URL_SCHEME = oldUrlScheme;
    }

    private static void setPingTimeout(String value) throws Exception {
        Method m = GlobalConfig.class.getDeclaredMethod("setValue", String.class);
        m.setAccessible(true);
        m.invoke(HostGlobalConfig.PING_HOST_TIMEOUT, value);
    }

    private static Object fake(Class<?> type, InvocationHandler handler) {
        return Proxy.newProxyInstance(TestKvmAgentRestartRetry.class.getClassLoader(), new Class[]{type}, handler);
    }

    private void set(String field, Object value) throws Exception {
        Field f = KVMHostFactory.class.getDeclaredField(field);
        f.setAccessible(true);
        f.set(factory, value);
    }

    private static KVMHostVO host() {
        KVMHostVO vo = new KVMHostVO();
        vo.setUuid(HOST);
        vo.setManagementIp("127.0.0.1");
        vo.setState(HostState.Enabled);
        vo.setStatus(HostStatus.Connected);
        return vo;
    }

    private RestartKvmAgentReply restartReply() {
        RestartKvmAgentReply reply = new RestartKvmAgentReply();
        if (refusal != null) {
            ErrorCode error = new ErrorCode("SYS.1006", "An operation failed", refusal);
            error.setGlobalErrorCode(refusal);
            reply.setError(error);
        }
        return reply;
    }

    private void ping(String url, PingCmd cmd, JsonAsyncRESTCallback<PingResponse> callback) {
        assertTrue(url, url.endsWith(KVMConstant.KVM_PING_PATH));
        // the agent takes its limits from every ping
        assertEquals(5 * GB, (long) cmd.kvmagentPhysicalMemoryUsageHardLimit);
        assertEquals(5 * GB, (long) cmd.kvmagentPhysicalMemoryUsageAlarmThreshold);
        pings++;
        if (!agentAnswers) {
            callback.fail(new ErrorCode("SYS.1006", "An operation failed", "no answer"));
            return;
        }
        PingResponse rsp = new PingResponse();
        rsp.setHostUuid(hostKnownToAgent);
        callback.success(rsp);
    }

    private void report(String pid) throws Exception {
        HostProcessPhysicalMemoryUsageAlarmCmd cmd = new HostProcessPhysicalMemoryUsageAlarmCmd();
        cmd.setHostUuid(HOST);
        cmd.setPid(pid);
        cmd.setProcessName("zstack-kvmagent");
        cmd.setMemoryUsage(6 * GB);
        Method m = KVMHostFactory.class.getDeclaredMethod("processKvmagentPhysicalMemUsageAbnormal",
                HostProcessPhysicalMemoryUsageAlarmCmd.class);
        m.setAccessible(true);
        m.invoke(factory, cmd);
    }

    private void waitForAll() {
        while (!waiting.isEmpty()) {
            waiting.poll().run();
        }
    }

    @Test
    public void aRestartRefusedForRunningTasksIsTriedAgain() throws Exception {
        report("1");
        assertEquals(1, restarts);
        assertEquals(1, waiting.size());

        refusal = null;
        waitForAll();
        assertEquals(2, restarts);
        assertEquals(10, waitedSeconds);
    }

    @Test
    public void afterAMinuteOfRunningTasksItGivesUpAndSaysSo() throws Exception {
        report("1");
        waitForAll();
        assertEquals(7, restarts);
        assertEquals(60, waitedSeconds);
        assertEquals(1, logged.stream().filter(l -> l.contains("give up") && l.contains(HOST)).count());
    }

    @Test
    public void anyOtherRefusalIsFinal() throws Exception {
        for (String other : new String[]{ORG_ZSTACK_KVM_10015, ORG_ZSTACK_KVM_10017}) {
            refusal = other;
            restarts = 0;
            report("1");
            waitForAll();
            assertEquals(other, 1, restarts);
        }
    }

    @Test
    public void aReconnectedHostIsLeftAlone() throws Exception {
        report("1");
        HostInventory connected = new HostInventory();
        connected.setUuid(HOST);
        ((HostAfterConnectedExtensionPoint) factory).afterHostConnected(connected);
        waitForAll();
        assertEquals(1, restarts);
        assertEquals(0, pings);
    }

    @Test
    public void aNewAgentProcessIsLeftAlone() throws Exception {
        report("1");
        // it knows its host only after the next connect
        hostKnownToAgent = null;
        waitForAll();
        assertEquals(1, restarts);
        assertEquals(1, pings);
    }

    @Test
    public void anAgentThatDoesNotAnswerIsNotRestartedUntilItDoes() throws Exception {
        report("1");
        agentAnswers = false;
        waiting.poll().run();
        assertEquals(1, restarts);

        agentAnswers = true;
        refusal = null;
        waitForAll();
        assertEquals(2, restarts);
    }

    @Test
    public void aLaterReportEndsTheTriesOfTheOneBefore() throws Exception {
        report("1");
        report("2");
        assertEquals(2, waiting.size());
        waiting.poll().run();
        assertEquals("the first report is over", 2, restarts);

        refusal = null;
        waitForAll();
        assertEquals(3, restarts);
    }

    @Test
    public void aHostThatMovedToAnotherManagementNodeIsLeftAlone() throws Exception {
        report("1");
        managedHere = false;
        waitForAll();
        assertEquals(1, restarts);
    }
}
