package org.zstack.kvm;

import org.junit.Before;
import org.junit.Test;
import org.zstack.header.core.AsyncBackup;
import org.zstack.header.core.workflow.FlowTrigger;
import org.zstack.header.errorcode.ErrorCode;
import org.zstack.header.host.HostStatus;
import org.zstack.kvm.KVMAgentCommands.ApplyFeaturePluginCmd;

import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.*;
import java.util.function.Consumer;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

/**
 * What the marks of hosts become, with the system tag table replaced by a map that answers LIKE as the database does
 * and refuses what a utf8 column under STRICT_TRANS_TABLES refuses.
 */
public class TestKvmFeaturePluginMarks {
    static class Deployer extends KvmFeaturePluginAgentDeployer {
        // host uuid -> its tags
        final Map<String, Set<String>> tags = new TreeMap<>();
        // hosts whose every tag write fails, as a database that is gone
        final Set<String> unwritable = new HashSet<>();
        final List<String> reconnected = new ArrayList<>();
        String index;
        // host uuid -> its answer to a push {state, version, reason}; a host not here answers when the test says so
        final Map<String, String[]> pushAnswers = new HashMap<>();
        final Map<String, Consumer<String[]>> silent = new HashMap<>();

        @Override
        void writeTag(String hostUuid, boolean waiting, String tag) {
            if (unwritable.contains(hostUuid) || tag.codePoints().anyMatch(Character::isSupplementaryCodePoint)) {
                throw new RuntimeException("Incorrect string value for column 'tag'");
            }
            tags.computeIfAbsent(hostUuid, k -> new TreeSet<>()).add(tag);
        }

        @Override
        void deleteTags(String hostUuid, String like) {
            Pattern p = Pattern.compile(Arrays.stream(like.split("%", -1)).map(part -> Arrays.stream(part.split("_", -1))
                    .map(Pattern::quote).collect(Collectors.joining("."))).collect(Collectors.joining(".*")), Pattern.DOTALL);
            tags.forEach((host, set) -> {
                if (hostUuid == null || hostUuid.equals(host)) {
                    set.removeIf(t -> p.matcher(t).matches());
                }
            });
        }

        @Override
        void reconnect(Collection<String> hostUuids) {
            reconnected.addAll(hostUuids);
        }

        @Override
        String index() {
            return index;
        }

        @Override
        void push(String hostUuid, ApplyFeaturePluginCmd cmd, AsyncBackup backup, Consumer<String[]> answered) {
            if (pushAnswers.containsKey(hostUuid)) {
                answered.accept(pushAnswers.get(hostUuid));
            } else {
                silent.put(hostUuid, answered);
            }
        }

        Set<String> of(String host) {
            return tags.getOrDefault(host, Collections.emptySet());
        }
    }

    private static final Map<String, String> INDEX = Collections.singletonMap("p", "aa");
    private Deployer deployer;

    @Before
    public void setUp() throws IOException {
        deployer = new Deployer();
        File index = Files.createTempFile("feature-plugin-index", "").toFile();
        index.deleteOnExit();
        Files.write(index.toPath(), "p aa\n".getBytes(StandardCharsets.UTF_8));
        deployer.index = index.getAbsolutePath();
    }

    private static String[] answer(String host, String state, String version, String reason) {
        return new String[]{host, "p", state, version, reason};
    }

    @Test
    public void onlyTheHostsThePushDidNotReachAreReconnected() {
        deployer.markAnswered(Arrays.asList(answer("h1", "Waiting", null, "timeout"), answer("h2", "Refused", "1.0.0", "contract"),
                answer("h3", "Failed", null, "boom"), answer("h4", "Waiting", null, "no archive")), INDEX);
        assertEquals(Arrays.asList("h1", "h4"), deployer.reconnected);
        assertEquals(Collections.singleton("featurePlugin::deploying::p::Refused::1.0.0::contract"), deployer.of("h2"));
        assertEquals(Collections.singleton("featurePlugin::deploying::p"), deployer.of("h1"));
    }

    @Test
    public void aMarkThatCannotBeWrittenDoesNotStopThePush() {
        deployer.unwritable.add("h1");
        deployer.markAnswered(Arrays.asList(answer("h1", "Waiting", null, "timeout"), answer("h2", "Refused", null, "contract"),
                answer("h3", "Waiting", null, "timeout")), INDEX);
        // every host is still handled: marked, and reconnected if the push did not reach it
        assertEquals(Arrays.asList("h1", "h3"), deployer.reconnected);
        assertEquals(1, deployer.of("h2").size());
        assertEquals(1, deployer.of("h3").size());
    }

    @Test
    public void aReasonTheColumnWouldRefuseIsStored() {
        deployer.markAnswered(Collections.singletonList(answer("h1", "Failed", "1.0.0", "boom 🙂")), INDEX);
        assertEquals(Collections.singleton("featurePlugin::deploying::p::Failed::1.0.0::boom �"), deployer.of("h1"));
    }

    private static final String[] RUNS = new String[]{null, null, null};

    private long pushAndWait(long waitMillis, String... hosts) {
        List<String[]> pushes = new ArrayList<>();
        for (String h : hosts) {
            pushes.add(new String[]{h, "p"});
        }
        long start = System.currentTimeMillis();
        deployer.pushAndWait(pushes, Collections.singletonMap("p", "aa"), Collections.emptyMap(), 10, waitMillis);
        return System.currentTimeMillis() - start;
    }

    @Test
    public void aPushReturnsOnceEveryHostHasAnswered() {
        deployer.pushAnswers.put("h1", RUNS);
        deployer.pushAnswers.put("h2", new String[]{"Failed", "1.0.0", "boom"});
        assertTrue(pushAndWait(10000, "h1", "h2") < 5000);
        assertTrue(deployer.of("h1").isEmpty());
        assertEquals(Collections.singleton("featurePlugin::deploying::p::Failed::1.0.0::boom"), deployer.of("h2"));
    }

    @Test
    public void aHostThatHasNotAnsweredAtTheBoundIsWaitingUntilItAnswers() {
        deployer.pushAnswers.put("h1", RUNS);
        assertTrue(pushAndWait(200, "h1", "h2") >= 200);
        assertTrue(deployer.of("h1").isEmpty());
        assertEquals(Collections.singleton("featurePlugin::deploying::p"), deployer.of("h2"));
        assertTrue(deployer.reconnected.isEmpty());

        // its late answer replaces the mark
        deployer.silent.get("h2").accept(new String[]{"Failed", "1.0.0", "boom"});
        assertEquals(Collections.singleton("featurePlugin::deploying::p::Failed::1.0.0::boom"), deployer.of("h2"));
        assertTrue(deployer.of("h1").isEmpty());
    }

    @Test
    public void anUninstallLeavesNoMarkOfThePluginAlsoOnAHostThatNeverAnswers() {
        // the push removes p: the index has it no more
        deployer.pushAnswers.put("h1", new String[]{"Waiting", null, "no route to host"});
        List<String[]> pushes = Arrays.asList(new String[]{"h1", "p"}, new String[]{"h2", "p"});
        deployer.pushAndWait(pushes, Collections.emptyMap(), Collections.emptyMap(), 10, 200);
        assertTrue(deployer.of("h1").isEmpty());
        assertTrue(deployer.of("h2").isEmpty());

        // a late answer that the push did not reach the host: reconnected, still no mark
        deployer.silent.get("h2").accept(new String[]{"Waiting", null, "timeout"});
        assertTrue(deployer.of("h1").isEmpty());
        assertTrue(deployer.of("h2").isEmpty());
        assertEquals(Arrays.asList("h1", "h2"), deployer.reconnected);
    }

    @Test
    public void nothingToPushWaitsForNothing() {
        assertTrue(pushAndWait(10000) < 5000);
    }

    private static class Trigger implements FlowTrigger {
        int next;
        ErrorCode failed;

        @Override
        public void fail(ErrorCode errorCode) {
            failed = errorCode;
        }

        @Override
        public void next() {
            next++;
        }

        @Override
        public void setError(ErrorCode error) {
        }
    }

    private Trigger connect(String host, String status, String error) {
        KVMHostInventory inv = new KVMHostInventory();
        inv.setUuid(host);
        KVMHostConnectedContext context = new KVMHostConnectedContext();
        context.setInventory(inv);
        Map<String, String> s = new HashMap<>();
        s.put("status", status);
        s.put("error", error);
        context.setFeaturePlugins(Collections.singletonMap("p", s));
        Trigger trigger = new Trigger();
        deployer.createKvmHostConnectingFlow(context).run(trigger, new HashMap());
        return trigger;
    }

    @Test
    public void aHostThatRefusedAtItsStartIsMarkedRefusedWithTheReason() {
        deployer.writeTag("h1", true, "featurePlugin::deploying::p");
        Trigger trigger = connect("h1", "Incompatible", "the plugin contract 1.0 of the platform does not satisfy >=1.1");
        assertEquals(1, trigger.next);
        assertEquals(Collections.singleton("featurePlugin::deploying::p::Refused::::the plugin contract 1.0 of the platform"
                + " does not satisfy >=1.1"), deployer.of("h1"));
    }

    @Test
    public void aMarkThatCannotBeWrittenDoesNotFailTheConnection() {
        deployer.unwritable.add("h1");
        Trigger trigger = connect("h1", "Failed", "RuntimeError('cannot start')");
        assertEquals(1, trigger.next);
        assertEquals(null, trigger.failed);
        assertTrue(deployer.of("h1").isEmpty());

        // a reason with a four-byte character is stored, the connection goes on
        Trigger again = connect("h2", "Failed", "RuntimeError('🙂')");
        assertEquals(1, again.next);
        assertEquals(Collections.singleton("featurePlugin::deploying::p::Failed::::RuntimeError('�')"), deployer.of("h2"));
    }

    @Test
    public void aLoadedPushClearsBothFormsOfTheMark() {
        deployer.markAnswered(Collections.singletonList(answer("h1", "Refused", "1.0.0", "contract")), INDEX);
        deployer.markAnswered(Collections.singletonList(answer("h1", null, null, null)), INDEX);
        assertTrue(deployer.of("h1").isEmpty());
    }

    @Test
    public void anUninstallClearsThePluginsMarksOnEveryHostAndAChangeTheStaleReasons() {
        deployer.writeTag("h1", false, "featurePlugin::deploying::p::Refused::1.0.0::contract");
        deployer.writeTag("h1", false, "featurePlugin::deploying::q::Failed::::boom");
        deployer.writeTag("h2", true, "featurePlugin::deploying::p");
        deployer.writeTag("h3", false, "featurePlugin::deploying::q::Refused::::contract");
        deployer.writeTag("h4", false, "featurePlugin::deploying::q::Failed::::boom");

        // p uninstalled, q changed; h1 to h3 are disconnected, h4 is connected (its push replaces the mark)
        deployer.clearOnChange(new TreeSet<>(Arrays.asList("p", "q")), Collections.singletonMap("q", "bb"),
                Arrays.asList(new String[]{"h1", "Disconnected"}, new String[]{"h2", "Disconnected"},
                        new String[]{"h3", "Disconnected"}, new String[]{"h4", "Connected"}), h -> true);
        assertEquals(Collections.emptySet(), deployer.of("h1"));
        assertEquals(Collections.emptySet(), deployer.of("h2"));
        // a host that is not connected is not turned into a waiting one
        assertEquals(Collections.emptySet(), deployer.of("h3"));
        assertEquals(Collections.singleton("featurePlugin::deploying::q::Failed::::boom"), deployer.of("h4"));
    }

    @Test
    public void aChangeLeavesTheMarksOfConnectingHostsAndOfOtherNodesHosts() {
        // h1: this node's host whose connect flow has just marked it refused; h2: another node's disconnected host;
        // h3: this node's disconnected host, whose reason was about the version before
        deployer.writeTag("h1", false, "featurePlugin::deploying::q::Refused::::contract");
        deployer.writeTag("h2", false, "featurePlugin::deploying::q::Failed::::boom");
        deployer.writeTag("h3", false, "featurePlugin::deploying::q::Failed::::boom");
        deployer.clearOnChange(Collections.singleton("q"), Collections.singletonMap("q", "bb"),
                Arrays.asList(new String[]{"h1", "Connecting"}, new String[]{"h2", "Disconnected"},
                        new String[]{"h3", "Disconnected"}), h -> !"h2".equals(h));
        assertEquals(Collections.singleton("featurePlugin::deploying::q::Refused::::contract"), deployer.of("h1"));
        assertEquals(Collections.singleton("featurePlugin::deploying::q::Failed::::boom"), deployer.of("h2"));
        assertEquals(Collections.emptySet(), deployer.of("h3"));
    }

    @Test
    public void theListedHostsCarryTheirNamesAndMarks() {
        Map<String, List<Map<String, String>>> hosts = KvmFeaturePluginAgentDeployer.hostsOf(Arrays.asList(
                new String[]{"h1", "featurePlugin::deploying::p::Refused::1.0.0::contract"},
                new String[]{"h2", "featurePlugin::deploying::p"},
                new String[]{"h3", "featurePlugin::other::p"}),
                Collections.singletonMap("h1", "kvm-1"));
        assertEquals(Collections.singleton("p"), hosts.keySet());
        List<Map<String, String>> p = hosts.get("p");
        assertEquals(2, p.size());
        Map<String, String> h1 = new HashMap<>();
        h1.put("hostUuid", "h1");
        h1.put("hostName", "kvm-1");
        h1.put("state", "Refused");
        h1.put("version", "1.0.0");
        h1.put("reason", "contract");
        assertEquals(h1, p.get(0));
        Map<String, String> h2 = new HashMap<>();
        h2.put("hostUuid", "h2");
        h2.put("state", "Waiting");
        assertEquals(h2, p.get(1));
        assertFalse(p.get(1).containsKey("hostName"));
    }

    @Test
    public void aPluginIsToldOfEveryHostAskedForOnWhichItDoesNotRun() {
        Map<String, String[]> hosts = new HashMap<>();
        for (String uuid : Arrays.asList("runs", "waits", "refuses", "refuses-an-update", "refuses-and-is-off")) {
            hosts.put(uuid, new String[]{"name of " + uuid, "KVM", "Connected"});
        }
        hosts.get("refuses-and-is-off")[2] = "Disconnected";
        hosts.put("was-off-at-the-install", new String[]{"name of was-off-at-the-install", "KVM", "Disconnected"});
        hosts.put("connects", new String[]{"name of connects", "KVM", "Connecting"});
        hosts.put("esx", new String[]{"name of esx", "ESX", "Connected"});
        List<Map<String, String>> marks = KvmFeaturePluginAgentDeployer.hostsOf(Arrays.asList(
                new String[]{"waits", "featurePlugin::deploying::p"},
                new String[]{"refuses", "featurePlugin::deploying::p::Refused::::contract"},
                new String[]{"refuses-an-update", "featurePlugin::deploying::p::Refused::1.0.0::contract"},
                new String[]{"refuses-and-is-off", "featurePlugin::deploying::p::Failed::::import"},
                new String[]{"not-asked-for", "featurePlugin::deploying::p::Refused::::contract"}), Collections.emptyMap()).get("p");
        List<String> rows = new ArrayList<>();
        for (Map<String, String> row : KvmFeaturePluginAgentDeployer.notRunning(Arrays.asList("runs", "waits", "refuses", "refuses-an-update",
                "refuses-and-is-off", "was-off-at-the-install", "connects", "esx", "no-such-host"), hosts, marks)) {
            assertFalse(row.get("reason").isEmpty());
            String uuid = row.get("uuid");
            assertEquals("no-such-host".equals(uuid) ? null : "name of " + uuid, row.get("name"));
            assertEquals("no-such-host".equals(uuid) ? 3 : 4, row.size());
            rows.add(uuid + " " + row.get("state") + ("Refused".equals(row.get("state")) || "Failed".equals(row.get("state")) ? " " + row.get("reason") : ""));
        }
        assertEquals(Arrays.asList("waits Waiting", "refuses Refused contract", "refuses-and-is-off Failed import",
                "was-off-at-the-install Waiting", "connects Waiting", "esx Unbound", "no-such-host Unbound"), rows);
    }

    @Test
    public void hostHealthMustDescribeThePackageActuallyLoadedByTheAgent() {
        Map<String, String> report = new HashMap<>();
        report.put("version", "1.0.0");
        report.put("status", "Loaded");
        report.put("health", "Unhealthy");
        assertFalse(KvmFeaturePluginAgentDeployer.reportedHealth(report, "package-a"));
        report.put("sha256", "package-a");
        assertTrue(KvmFeaturePluginAgentDeployer.reportedHealth(report, "package-a"));
        assertFalse(KvmFeaturePluginAgentDeployer.reportedHealth(report, "package-b"));
        report.put("status", "Failed");
        assertFalse(KvmFeaturePluginAgentDeployer.reportedHealth(report, "package-a"));
    }

    @Test
    public void hostHealthKeepsConnectingSnapshotsOnlyForTheirCurrentOwner() {
        assertTrue(KvmFeaturePluginAgentDeployer.mayKeepHealthSnapshot(HostStatus.Connecting, true));
        assertTrue(KvmFeaturePluginAgentDeployer.mayKeepHealthSnapshot(HostStatus.Connected, true));
        assertFalse(KvmFeaturePluginAgentDeployer.mayKeepHealthSnapshot(HostStatus.Connecting, false));
        assertFalse(KvmFeaturePluginAgentDeployer.mayKeepHealthSnapshot(HostStatus.Disconnected, true));
    }

}
