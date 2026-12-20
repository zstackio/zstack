package org.zstack.kvm;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import org.apache.logging.log4j.Level;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.core.Appender;
import org.apache.logging.log4j.core.LogEvent;
import org.apache.logging.log4j.core.appender.AbstractAppender;
import org.apache.logging.log4j.core.config.Configurator;
import org.apache.logging.log4j.core.config.Property;
import org.junit.Test;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.zstack.core.log.LogSafeGson;
import org.zstack.core.rest.RESTFacadeImpl;
import org.zstack.header.log.NoLogging;
import org.zstack.header.rest.AsyncRESTCallback;
import org.zstack.kvm.KVMAgentCommands.SetVmConsolePasswordLiveCmd;
import org.zstack.kvm.KVMAgentCommands.StartVmCmd;
import org.zstack.network.securitygroup.RuleTO;
import org.zstack.utils.Utils;
import org.zstack.utils.gson.JSONObjectUtil;

import java.io.Serializable;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Callable;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Supplier;

import static org.junit.Assert.*;

/**
 * The TRACE line and the timeout's text of an agent call as KVMHost.Http.call sends it: the text as sent with the
 * values of the command class's @NoLogging fields masked in place as the bus log masks their types, built only when
 * the line is logged or the call times out, never failing the call.
 */
public class TestKvmHostCommandLog {
    private static final String URL = "http://127.0.0.1:7070" + KVMConstant.KVM_START_VM_PATH;
    private static final String SECRET = "made-up-secret-3c9e";
    private static final String PLAIN_SECRET = "made-up-plain-secret-7a21";

    // a facade that records what each call would send instead of sending it
    static class RecordingFacade extends RESTFacadeImpl {
        final List<List<Object>> sent = new ArrayList<>();

        @Override
        protected void asyncJson(String url, String body, Map<String, String> headers, HttpMethod method,
                                 AsyncRESTCallback callback, TimeUnit unit, long timeout, String logBody,
                                 Supplier<String> traceLogBody, boolean safeLogging) {
            sent.add(Arrays.asList(url, body, headers, method, callback, unit, timeout, logBody, safeLogging));
        }
    }

    // the command's text as Http.call posts it: the command with the plugins' data under kvmHostAddons
    private static String sentText(Object cmd) {
        LinkedHashMap map = JSONObjectUtil.toObject(JSONObjectUtil.toJsonString(cmd), LinkedHashMap.class);
        LinkedHashMap addons = new LinkedHashMap();
        addons.put("plugins", Collections.singletonMap("probe", Collections.singletonMap("mark", "probe-data-1")));
        map.put(KVMConstant.KVM_HOST_ADDONS, addons);
        return JSONObjectUtil.toJsonString(map);
    }

    @Test
    public void featurePluginCommandFieldsSurviveTheHostSerialization() {
        StartVmCmd start = new StartVmCmd();
        start.setVmInstanceUuid("vm");
        start.setCpuNum(4);
        start.setMemory(4294967296L);
        start.setMemorySnapshotPath("/dev/vg/snap");
        JsonObject boot = JsonParser.parseString(sentText(start)).getAsJsonObject();
        assertEquals("vm", boot.get("vmInstanceUuid").getAsString());
        assertEquals(4, boot.get("cpuNum").getAsInt());
        assertEquals(4294967296L, boot.get("memory").getAsLong());
        assertEquals("/dev/vg/snap", boot.get("memorySnapshotPath").getAsString());

        KVMAgentCommands.MigrateVmCmd migrate = new KVMAgentCommands.MigrateVmCmd();
        migrate.setVmUuid("vm");
        migrate.setDestHostIp("192.0.2.1");
        KVMAgentCommands.IncreaseCpuCmd cpu = new KVMAgentCommands.IncreaseCpuCmd();
        cpu.setVmUuid("vm");
        cpu.setCpuNum(8);
        KVMAgentCommands.IncreaseMemoryCmd memory = new KVMAgentCommands.IncreaseMemoryCmd();
        memory.setVmUuid("vm");
        memory.setMemorySize(8589934592L);
        for (Object cmd : Arrays.asList(migrate, cpu, memory)) {
            assertEquals("vm", JsonParser.parseString(sentText(cmd)).getAsJsonObject().get("vmUuid").getAsString());
        }
        assertEquals("192.0.2.1", JsonParser.parseString(sentText(migrate)).getAsJsonObject().get("destHostIp").getAsString());
        assertEquals(8, JsonParser.parseString(sentText(cpu)).getAsJsonObject().get("cpuNum").getAsInt());
        assertEquals(8589934592L, JsonParser.parseString(sentText(memory)).getAsJsonObject().get("memorySize").getAsLong());
    }

    @Test
    public void featurePluginRuleKeysSurviveApplyAndRefresh() {
        KVMAgentCommands.ApplySecurityGroupRuleCmd apply = new KVMAgentCommands.ApplySecurityGroupRuleCmd();
        KVMAgentCommands.RefreshAllRulesOnHostCmd refresh = new KVMAgentCommands.RefreshAllRulesOnHostCmd();
        RuleTO rule = new RuleTO();
        rule.setRuleType("Ingress");
        rule.setIpVersion(4);
        rule.setPriority(7);
        rule.setProtocol("TCP");
        rule.setSrcIpRange("192.0.2.1");
        rule.setDstIpRange("192.0.2.2");
        rule.setDstPortRange("443");
        rule.setAction("ACCEPT");
        rule.setRemoteGroupUuid("remote");
        rule.setState("Enabled");
        apply.getRuleTOs().put("group", Collections.singletonList(rule));
        apply.getIp6RuleTOs().put("group", Collections.emptyList());
        refresh.setRuleTOs(apply.getRuleTOs());
        refresh.setIp6RuleTOs(apply.getIp6RuleTOs());
        for (Object cmd : Arrays.asList(apply, refresh)) {
            JsonObject sent = JsonParser.parseString(sentText(cmd)).getAsJsonObject();
            assertEquals(0, sent.getAsJsonObject("ip6RuleTOs").getAsJsonArray("group").size());
            JsonObject r = sent.getAsJsonObject("ruleTOs").getAsJsonArray("group").get(0).getAsJsonObject();
            assertEquals("Ingress", r.get("ruleType").getAsString());
            assertEquals(4, r.get("ipVersion").getAsInt());
            assertEquals(7, r.get("priority").getAsInt());
            assertEquals("TCP", r.get("protocol").getAsString());
            assertEquals("192.0.2.1", r.get("srcIpRange").getAsString());
            assertEquals("192.0.2.2", r.get("dstIpRange").getAsString());
            assertEquals("443", r.get("dstPortRange").getAsString());
            assertEquals("ACCEPT", r.get("action").getAsString());
            assertEquals("remote", r.get("remoteGroupUuid").getAsString());
            assertEquals("Enabled", r.get("state").getAsString());
        }
    }

    private static HttpHeaders headers() {
        HttpHeaders headers = new HttpHeaders();
        headers.set("resourceUuid", "host-uuid-1");
        return headers;
    }

    // the TRACE line with RESTFacadeImpl's logger at the level given, and the WARN lines logged meanwhile
    private static String traceLine(Level level, String logBody, Supplier<String> traceLogBody, List<String> warns)
            throws Exception {
        return withLogger(RESTFacadeImpl.class.getName(), level, warns,
                () -> withLogger(KVMHost.class.getName(), Level.INFO, warns,
                        () -> withLogger(LogSafeGson.class.getName(), Level.INFO, warns,
                                () -> RESTFacadeImpl.asyncCallTraceLine(HttpMethod.POST, URL, logBody, traceLogBody,
                                        headers()))));
    }

    private static <T> T withLogger(String loggerName, Level atLevel, List<String> warns, Callable<T> run)
            throws Exception {
        org.apache.logging.log4j.core.Logger logger =
                (org.apache.logging.log4j.core.Logger) LogManager.getLogger(loggerName);
        Level level = logger.getLevel();
        Appender appender = new AbstractAppender("test-" + loggerName, null, null, true, Property.EMPTY_ARRAY) {
            @Override
            public void append(LogEvent event) {
                if (event.getLevel() == Level.WARN) {
                    warns.add(event.getMessage().getFormattedMessage());
                }
            }
        };
        appender.start();
        logger.addAppender(appender);
        Configurator.setLevel(loggerName, atLevel);
        try {
            return run.call();
        } finally {
            logger.removeAppender(appender);
            Configurator.setLevel(loggerName, level);
        }
    }

    private static JsonObject printedBody(String line) {
        return JsonParser.parseString(line.substring(line.indexOf('{'), line.lastIndexOf('}') + 1)).getAsJsonObject();
    }

    @Test
    public void aMaskedFieldIsNotInTheAgentCallLog() throws Exception {
        SetVmConsolePasswordLiveCmd cmd = new SetVmConsolePasswordLiveCmd();
        cmd.setVmUuid("vm-uuid-1");
        cmd.setPassword(SECRET);
        String text = sentText(cmd);
        List<String> warns = new ArrayList<>();

        String line = traceLine(Level.TRACE, text, KVMHost.agentCallLogBody(cmd.getClass().getName(), text), warns);

        assertFalse(line, line.contains(SECRET));
        JsonObject printed = printedBody(line);
        assertEquals("*****", printed.get("password").getAsString());
        assertEquals("vm-uuid-1", printed.get("vmUuid").getAsString());
        assertTrue(line, line.startsWith("json POST [" + URL + "], <"));
        assertTrue(line, line.contains("host-uuid-1"));
        assertEquals(Collections.emptyList(), warns);
    }

    @Test
    public void aCommandWithoutMaskedFieldsIsLoggedAsBefore() throws Exception {
        KVMAgentCommands.CheckVmStateCmd cmd = new KVMAgentCommands.CheckVmStateCmd();
        cmd.vmUuids = Collections.singletonList("vm-uuid-1");
        cmd.hostUuid = "host-uuid-1";
        String text = sentText(cmd);

        // the very text sent, and the line as RESTFacadeImpl printed it before
        assertSame(text, KVMHost.agentCallLogBody(cmd.getClass().getName(), text).get());
        String before = String.format("json %s [%s], %s", HttpMethod.POST, URL, new HttpEntity<>(text, headers()));
        List<String> warns = new ArrayList<>();
        assertEquals(before, traceLine(Level.TRACE, text,
                KVMHost.agentCallLogBody(cmd.getClass().getName(), text), warns));
        // a call without a log body, as every other call of the platform
        assertEquals(before, traceLine(Level.TRACE, text, null, warns));
        assertEquals(Collections.emptyList(), warns);
    }

    @Test
    public void theHeadersAndPayloadStillReachTheAgent() {
        SetVmConsolePasswordLiveCmd cmd = new SetVmConsolePasswordLiveCmd();
        cmd.setPassword(SECRET);
        String text = sentText(cmd);
        Map<String, String> header = new HashMap<>();
        header.put("resourceUuid", "host-uuid-1");
        RecordingFacade before = new RecordingFacade();
        before.asyncJsonPost(URL, text, header, null, TimeUnit.MILLISECONDS, 5000);
        RecordingFacade now = new RecordingFacade();
        now.asyncJsonPost(URL, text, KVMHost.agentCallLogBody(cmd.getClass().getName(), text), header, null,
                TimeUnit.MILLISECONDS, 5000);

        // the same url, body (the secret and the plugins' data included), headers, method and timeout
        assertEquals(before.sent, now.sent);
        assertSame(text, now.sent.get(0).get(1));
        assertTrue(text.contains(SECRET) && text.contains("probe-data-1"));
    }

    @Test
    public void theLogBodyIsNotBuiltBelowTrace() throws Exception {
        AtomicInteger built = new AtomicInteger();
        Supplier<String> logBody = () -> {
            built.incrementAndGet();
            return "{\"masked\":true}";
        };
        List<String> warns = new ArrayList<>();

        assertNull(traceLine(Level.DEBUG, "{}", logBody, warns));
        assertEquals(0, built.get());
        // sending a call does not build it either
        new RecordingFacade().asyncJsonPost(URL, "{}", logBody, null, null, TimeUnit.MILLISECONDS, 5000);
        assertEquals(0, built.get());
        // nor does making it: a text that cannot be read back is not read
        KVMHost.agentCallLogBody(SetVmConsolePasswordLiveCmd.class.getName(), "{not json");

        // at TRACE it is built once and printed
        String line = traceLine(Level.TRACE, "{}", logBody, warns);
        assertEquals(1, built.get());
        assertTrue(line, line.contains("{\"masked\":true}"));
        assertEquals(Collections.emptyList(), warns);
    }

    @Test
    public void aFailingLogBodyStillSendsTheCallAndWarns() throws Exception {
        String text = "{not json " + SECRET;
        Supplier<String> logBody = KVMHost.agentCallLogBody(SetVmConsolePasswordLiveCmd.class.getName(), text);

        // the call is sent as given
        RecordingFacade facade = new RecordingFacade();
        facade.asyncJsonPost(URL, text, logBody, null, null, TimeUnit.MILLISECONDS, 5000);
        assertSame(text, facade.sent.get(0).get(1));

        // a command whose text cannot be read: printed as sent, one WARN naming the call and not the text; its
        // timeout names no text
        List<String> warns = new ArrayList<>();
        String line = traceLine(Level.TRACE, text, logBody, warns);
        assertTrue(line, line.contains(text));
        assertEquals(warns.toString(), 1, warns.size());
        assertTrue(warns.get(0), warns.get(0).contains(URL));
        assertFalse(warns.get(0), warns.get(0).contains(SECRET));
        assertEquals("[protected request body omitted]", RESTFacadeImpl.asyncCallTimeoutBody(text, logBody));

        // a log body that throws: printed as sent, one WARN from the facade
        warns.clear();
        Supplier<String> throwing = () -> {
            throw new IllegalStateException(SECRET);
        };
        line = traceLine(Level.TRACE, text, throwing, warns);
        assertTrue(line, line.contains(text));
        assertEquals(warns.toString(), 1, warns.size());
        assertFalse(warns.get(0), warns.get(0).contains(SECRET));
    }

    // a command with a masked field in a nested object and in a list of objects
    public static class Inner implements Serializable {
        @NoLogging
        public String password;
        public String name;
    }

    public static class NestedSecretCmd extends KVMAgentCommands.AgentCommand implements Serializable {
        public Inner inner;
        public List<Inner> inners;
        public String plain;
    }

    // a volume of a subclass the command declares as VolumeTO, as the Ceph volumes of a start are
    public static class CephLikeVolumeTO extends VolumeTO {
        public List<Map<String, String>> monInfo;
        public String secretUuid;
    }

    private static Inner inner(String name) {
        Inner i = new Inner();
        i.name = name;
        i.password = SECRET + "-" + name;
        return i;
    }

    @Test
    public void aMaskedFieldInANestedObjectAndAListIsMasked() throws Exception {
        NestedSecretCmd cmd = new NestedSecretCmd();
        cmd.inner = inner("a");
        cmd.inners = Arrays.asList(inner("b"), inner("c"));
        cmd.plain = "plain-1";
        String text = sentText(cmd);

        String printed = KVMHost.agentCallLogBody(cmd.getClass().getName(), text).get();

        assertFalse(printed, printed.contains(SECRET));
        // the text as sent, only the masked values replaced
        assertEquals(text.replace(SECRET + "-a", "*****").replace(SECRET + "-b", "*****")
                .replace(SECRET + "-c", "*****"), printed);
    }

    // the field types of the platform's agent commands: the Ceph commands' monitor addresses (Uri, as
    // CheckHostStorageConnectionCmd.monUrls and KvmSetupSelfFencerCmd.monUrls), a long text (as
    // VmHostFileTO.contentBase64), the plain kind
    public static class CephLikeStorageCmd extends KVMAgentCommands.AgentCommand implements Serializable {
        @NoLogging(type = NoLogging.Type.Uri)
        public List<String> monUrls;
        @NoLogging(type = NoLogging.Type.Uri)
        public String url;
        @NoLogging(type = NoLogging.Type.LongText)
        public String contentBase64;
        @NoLogging
        public String password;
    }

    @Test
    public void eachFieldIsMaskedAsTheBusLogMasksItsType() throws Exception {
        CephLikeStorageCmd cmd = new CephLikeStorageCmd();
        cmd.monUrls = Arrays.asList("10.0.0.1:6789", "10.0.0.2:6789");
        cmd.url = "ssh://root:" + SECRET + "@10.0.0.3:22/var/x";
        cmd.contentBase64 = "QUJDREVGR0hJSktMTU5PUFFSU1RVVldYWVo" + SECRET + "MDEyMzQ1Njc4OQ==";
        cmd.password = SECRET;
        String text = sentText(cmd);

        JsonObject printed = JsonParser.parseString(
                KVMHost.agentCallLogBody(cmd.getClass().getName(), text).get()).getAsJsonObject();

        assertFalse(printed.toString(), printed.toString().contains(SECRET));
        // the monitor addresses carry no credential: shown as sent
        assertEquals("[\"10.0.0.1:6789\",\"10.0.0.2:6789\"]", printed.get("monUrls").toString());
        // a URL with a credential: only the credential hidden
        assertEquals("ssh://root:*****@10.0.0.3:22/var/x", printed.get("url").getAsString());
        // a long text: its first and last ten characters
        assertEquals("QUJDREVGR0...Q1Njc4OQ==", printed.get("contentBase64").getAsString());
        assertEquals("*****", printed.get("password").getAsString());

        // each as the bus log prints it
        LogSafeGson.addClasses(Collections.singletonList(CephLikeStorageCmd.class));
        JsonObject bus = LogSafeGson.toJsonElement(cmd).getAsJsonObject();
        for (String field : Arrays.asList("monUrls", "url", "contentBase64", "password")) {
            assertEquals(field, bus.get(field), printed.get(field));
        }
    }

    @Test
    public void theCephStartKeepsItsVolumesAndMasksTheConsolePassword() throws Exception {
        StartVmCmd cmd = new StartVmCmd();
        cmd.setVmInstanceUuid("vm-uuid-1");
        cmd.setConsolePassword(SECRET);
        CephLikeVolumeTO root = new CephLikeVolumeTO();
        root.setVolumeUuid("root-uuid-1");
        root.monInfo = Collections.singletonList(Collections.singletonMap("hostname", "mon-1"));
        root.secretUuid = "secret-uuid-1";
        cmd.setRootVolume(root);
        String text = sentText(cmd);
        List<String> warns = new ArrayList<>();

        String line = traceLine(Level.TRACE, text, KVMHost.agentCallLogBody(cmd.getClass().getName(), text), warns);

        assertFalse(line, line.contains(SECRET));
        JsonObject rootVolume = printedBody(line).getAsJsonObject("rootVolume");
        assertEquals("secret-uuid-1", rootVolume.get("secretUuid").getAsString());
        assertEquals("mon-1", rootVolume.getAsJsonArray("monInfo").get(0).getAsJsonObject().get("hostname")
                .getAsString());
        assertEquals(text.replace(SECRET, "*****"), KVMHost.agentCallLogBody(cmd.getClass().getName(), text).get());
        assertEquals(Collections.emptyList(), warns);
    }

    @Test
    public void aCommandWithoutMaskedFieldsIsNotParsed() throws Exception {
        // a text that cannot be parsed comes back as the same string: it is not read
        String text = "{not json " + SECRET;
        assertSame(text, KVMHost.agentCallLogBody(KVMAgentCommands.CheckVmStateCmd.class.getName(), text).get());

        // a class that cannot be resolved: printed as sent, one WARN for it and not one per call
        List<String> warns = new ArrayList<>();
        String unknown = "org.zstack.kvm.NoSuchCommandClass" + System.nanoTime();
        for (int i = 0; i < 3; i++) {
            String line = traceLine(Level.TRACE, text, KVMHost.agentCallLogBody(unknown, text), warns);
            assertTrue(line, line.contains(text));
        }
        assertEquals(warns.toString(), 1, warns.size());
        assertTrue(warns.get(0), warns.get(0).contains(unknown));
    }

    @Test
    public void theTimeoutTextNamesNoMaskedValue() {
        SetVmConsolePasswordLiveCmd cmd = new SetVmConsolePasswordLiveCmd();
        cmd.setVmUuid("vm-uuid-1");
        cmd.setPassword(SECRET);
        String text = sentText(cmd);
        String timeout = RESTFacadeImpl.asyncCallTimeoutBody(text,
                KVMHost.agentCallLogBody(cmd.getClass().getName(), text));
        assertFalse(timeout, timeout.contains(SECRET));
        assertTrue(timeout, timeout.contains("vm-uuid-1"));

        // a command without masked fields, and a call without a log body: as before
        KVMAgentCommands.CheckVmStateCmd plain = new KVMAgentCommands.CheckVmStateCmd();
        plain.hostUuid = "host-uuid-1";
        String plainText = sentText(plain);
        assertSame(plainText, RESTFacadeImpl.asyncCallTimeoutBody(plainText,
                KVMHost.agentCallLogBody(plain.getClass().getName(), plainText)));
        assertSame(plainText, RESTFacadeImpl.asyncCallTimeoutBody(plainText, null));
    }

    @Test
    public void aSecretTheMaskWordsMissIsMasked() throws Exception {
        // the safe logger's mask words replace "<raw value>" in a line; a value with a newline or a quote is escaped
        // in the JSON text, so the words do not find it
        String secret = SECRET + "\nline \"two\"";
        SetVmConsolePasswordLiveCmd cmd = new SetVmConsolePasswordLiveCmd();
        cmd.setVmUuid("vm-uuid-1");
        cmd.setPassword(secret);
        String text = sentText(cmd);
        SetVmConsolePasswordLiveCmd oneLine = new SetVmConsolePasswordLiveCmd();
        oneLine.setPassword(PLAIN_SECRET);
        String oneLineText = sentText(oneLine);
        List<String> warns = new ArrayList<>();

        Map<String, String> words = new HashMap<>();
        words.put(secret, "*****");
        words.put(PLAIN_SECRET, "*****");
        try (Utils.MaskWords ignored = new Utils.MaskWords(words)) {
            // a one-line value: the words already kept it out of the plain line
            assertFalse(Utils.maskSensitiveInfo(traceLine(Level.TRACE, oneLineText, null, warns))
                    .contains(PLAIN_SECRET));
            // the escaped value: the plain line leaks it through the rewrite, the masked line does not
            assertTrue(Utils.maskSensitiveInfo(traceLine(Level.TRACE, text, null, warns)).contains(SECRET));
            assertFalse(Utils.maskSensitiveInfo(traceLine(Level.TRACE, text,
                    KVMHost.agentCallLogBody(cmd.getClass().getName(), text), warns)).contains(SECRET));
        }
        assertEquals(Collections.emptyList(), warns);
    }

    @Test
    public void theConsolePasswordOfAStartIsMasked() throws Exception {
        StartVmCmd cmd = new StartVmCmd();
        cmd.setVmInstanceUuid("vm-uuid-1");
        cmd.setConsolePassword(SECRET);
        cmd.setMemory(1024L);
        String text = sentText(cmd);
        List<String> warns = new ArrayList<>();

        String line = traceLine(Level.TRACE, text, KVMHost.agentCallLogBody(cmd.getClass().getName(), text), warns);

        assertFalse(line, line.contains(SECRET));
        JsonObject printed = printedBody(line);
        assertEquals("*****", printed.get("consolePassword").getAsString());
        // the rest of the start is printed as sent, the plugins' data included
        assertEquals("vm-uuid-1", printed.get("vmInstanceUuid").getAsString());
        assertEquals(1024L, printed.get("memory").getAsLong());
        assertEquals("probe-data-1", printed.getAsJsonObject(KVMConstant.KVM_HOST_ADDONS).getAsJsonObject("plugins")
                .getAsJsonObject("probe").get("mark").getAsString());
        assertEquals(Collections.emptyList(), warns);
    }
}
