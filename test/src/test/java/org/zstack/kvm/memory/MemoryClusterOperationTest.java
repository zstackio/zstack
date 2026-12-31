package org.zstack.kvm.memory;

import org.zstack.kvm.memory.MemoryStandardConfigurationCoordinator.ZramChange;
import org.junit.AfterClass;
import org.junit.BeforeClass;
import org.junit.Test;
import org.zstack.core.cloudbus.CloudBus;
import org.zstack.core.cloudbus.CloudBusCallBack;
import org.zstack.core.cloudbus.ResourceDestinationMaker;
import org.zstack.core.componentloader.PluginRegistry;
import org.zstack.core.thread.ThreadFacade;
import org.zstack.core.thread.CancelablePeriodicTask;
import org.zstack.header.errorcode.ErrorCode;
import org.zstack.header.message.Message;
import org.zstack.header.message.MessageReply;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.util.*;
import java.util.function.Consumer;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import static org.junit.Assert.*;

public class MemoryClusterOperationTest {
    // Rejections and Host errors build platform memory errors; reuse the real metadata/i18n fixture.
    @BeforeClass public static void initializePlatformErrors() throws Exception {
        MemoryOperationExceptionI18nTest.initializePlatformErrorServices();
    }
    @AfterClass public static void restorePlatformErrors() throws Exception {
        MemoryOperationExceptionI18nTest.restorePlatformStatics();
    }

    static final String BACKEND = "bbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbb";

    /** One generation per control change; a task finishes with the Agent result for it. */
    static class Repository extends MemoryRepository {
        final Map<String, Long> generations = new HashMap<>();
        final Map<String, String> controls = new HashMap<>();
        final Map<String, MemoryTaskVO> tasks = new LinkedHashMap<>();
        final List<String> plans = new ArrayList<>();
        final List<License> planLicenses = new ArrayList<>();
        final Set<String> rejected = new HashSet<>();
        final Set<String> drained = new HashSet<>();
        final Set<String> disconnected = new HashSet<>();
        final List<String> refreshed = new ArrayList<>();
        @Override public List<String> refreshHostStates(java.util.Collection<String> hosts) {
            refreshed.addAll(hosts); return Collections.emptyList();
        }
        @Override public List<String> dueHosts(long now) { return Collections.emptyList(); }
        @Override public void purgeHistory(long now) { }
        @Override public List<String> connectedHosts() {
            List<String> hosts = new ArrayList<>(Arrays.asList("host1", "host2"));
            hosts.removeAll(disconnected);
            return hosts;
        }
        @Override public boolean isConnected(String host) { return !disconnected.contains(host); }
        final Set<String> reconnecting = new HashSet<>();
        @Override public List<String> connectedOrReconnectingHosts() {
            List<String> hosts = connectedHosts();
            hosts.addAll(reconnecting);
            return hosts;
        }
        String preparedBackend;
        long preparedCapacity;

        @Override public List<String> targets(String scope, String resource) {
            if ("Host".equals(scope)) {
                if (rejected.contains(resource)) {
                    throw new MemoryOperationException(MemoryErrors.error("MEMORY_HOST_NOT_CONNECTED", "Host is not connected"));
                }
                return Collections.singletonList(resource);
            }
            assertEquals("Cluster", scope); assertEquals("cluster", resource);
            return Arrays.asList("host1", "host2");
        }
        @Override public List<String> summaryTargets(List<String> requested, String zoneUuid) {
            if (requested.contains("vmware")) {
                throw new MemoryOperationException(MemoryErrors.error("MEMORY_INVALID_SCOPE", "Expected an existing KVM Host"));
            }
            return new ArrayList<>(new TreeSet<>(requested));
        }
        int failingTargets;
        final Set<String> zramOff = new HashSet<>();
        @Override Map<String, ZramChange> standardConfigurationTargets(String resource, ZramChange change) {
            if (failingTargets > 0) {
                failingTargets--;
                throw new RuntimeException("database unavailable");
            }
            Map<String, ZramChange> hosts = new LinkedHashMap<>();
            hosts.put("host1", change);
            hosts.put("host2", change);
            return hosts;
        }
        private boolean wantsZram(String host) { return !zramOff.contains(host); }
        private String control(String host) { return controls.getOrDefault(host, drained.contains(host) ? "drained" : "active"); }
        int failingHostLists;
        @Override public List<String> hostsWithState() {
            if (failingHostLists > 0) {
                failingHostLists--;
                throw new RuntimeException("database unavailable");
            }
            return Arrays.asList("host1", "host2");
        }
        final Set<String> provenWithoutPool = new HashSet<>();
        @Override public boolean hasProvenNoPool(String host) { return provenWithoutPool.contains(host); }
        final Set<String> failingPlans = new HashSet<>();
        Runnable afterNextPlan = () -> { };
        @Override Planned planConfiguration(String host, ZramChange change, String actor, License license) {
            boolean resume = change == ZramChange.REENABLED && drained.contains(host) && wantsZram(host);
            return plan(host, resume ? "active" : null, resume ? "resume" : "configure", actor, license, Origin.SYSTEM);
        }
        @Override public Planned plan(String host, String control, String action, String actor, License license, Origin origin) {
            if (failingPlans.contains(host)) {
                throw new RuntimeException("database unavailable");
            }
            plans.add(host + ":" + action + ":" + control);
            planLicenses.add(license);
            long generation = generations.getOrDefault(host, 0L);
            if (generation == 0 || control != null && !control.equals(controls.get(host))) {
                generations.put(host, ++generation);
                if (control != null) {
                    controls.put(host, control);
                }
            }
            MemoryTaskVO task = new MemoryTaskVO();
            task.setUuid("task-" + host + "-" + tasks.size()); task.setHostUuid(host); task.setAction(action);
            task.setStatus(CONVERGING); task.setDesiredRevision(generation);
            tasks.put(task.getUuid(), task);
            Runnable concurrentPlan = afterNextPlan;
            afterNextPlan = () -> { };
            concurrentPlan.run();
            return new Planned(generation, task.getUuid());
        }
        @Override Planned planAfterBackendPreparation(String host, String action, String actor, License license) {
            String control = MemoryRepository.shouldResumeAfterBackendPreparation(control(host),
                    wantsZram(host) ? MemoryRepository.ZramExpectation.RUNNING : MemoryRepository.ZramExpectation.NONE)
                    ? "active" : null;
            return plan(host, control, action, actor, license, Origin.SYSTEM);
        }
        /** Hosts set to reclaim to a swap disk. */
        final Set<String> swapHosts = new HashSet<>();
        @Override boolean wantsSwap(String host) { return swapHosts.contains(host); }
        final Set<String> heldSwapHosts = new HashSet<>();
        @Override public boolean swapMigrationHeld(String host) { return heldSwapHosts.contains(host); }
        @Override Planned planAfterSwapDiskPreparation(String host, String actor, License license) { return null; }
        /** Hosts whose generation is due again only later, as after a Converging reply that asks to wait. */
        final Set<String> awaitingRetry = new HashSet<>();
        @Override public void resend(String host) { awaitingRetry.remove(host); }
        @Override public Delivery pending(String host) {
            boolean waiting = tasks.values().stream().anyMatch(t -> host.equals(t.getHostUuid()) && CONVERGING.equals(t.getStatus()));
            if (!waiting || awaitingRetry.contains(host)) {
                return null;
            }
            Map<String, Object> desired = new LinkedHashMap<>();
            desired.put("control", controls.getOrDefault(host, "active"));
            return new Delivery(host, generations.get(host), desired);
        }
        final Map<String, String> reasons = new HashMap<>();
        /** Hosts whose failed apply is tried again, as MemoryRepository.record does before the fifth failure. */
        final Set<String> retried = new HashSet<>();
        @Override public List<MemoryStateVO> allStates(List<String> hosts) {
            List<MemoryStateVO> states = new ArrayList<>();
            for (String host : hosts) {
                MemoryStateVO state = new MemoryStateVO(); state.setHostUuid(host);
                state.setDesiredRevision(generations.getOrDefault(host, 0L)); state.setReason(reasons.get(host));
                states.add(state);
            }
            return states;
        }
        @Override public Outcome record(String host, long generation, MemoryAgentResponse response) {
            String status = response == null || response.status == null
                    || FAILED.equals(response.status) && retried.contains(host) ? CONVERGING : response.status;
            reasons.put(host, response == null ? null : response.reasonCode);
            if (!CONVERGING.equals(status)) {
                for (MemoryTaskVO task : tasks.values()) {
                    // As MemoryRepository.waitingTasks: only the tasks this generation covers.
                    if (host.equals(task.getHostUuid()) && CONVERGING.equals(task.getStatus())
                            && task.getDesiredRevision() <= generation) {
                        task.setStatus(status); task.setReason(response.reasonCode);
                    }
                }
            }
            return new Outcome(status, response == null ? null : response.reasonCode, generation);
        }
        boolean failingTaskReads;
        /** What happens after a scan read the operations' tasks. */
        Runnable afterTaskRead = () -> { };
        @Override public Map<String, MemoryTaskVO> tasks(Collection<String> uuids) {
            if (failingTaskReads) {
                throw new RuntimeException("database unavailable");
            }
            Map<String, MemoryTaskVO> result = new HashMap<>();
            for (String uuid : uuids) {
                if (tasks.containsKey(uuid)) {
                    result.put(uuid, tasks.get(uuid));
                }
            }
            afterTaskRead.run();
            return result;
        }
        @Override public String startTask(String host, String action, String actor, long generation) {
            runningPreparations.put("prepare", host);
            MemoryTaskVO task = new MemoryTaskVO(); task.setUuid("prepare"); task.setHostUuid(host);
            task.setAction(action); task.setActorUuid(actor); task.setDesiredRevision(generation); task.setStatus(RUNNING);
            tasks.put(task.getUuid(), task);
            return "prepare";
        }
        boolean failingTaskWrites;
        final List<String> finished = new ArrayList<>();
        final List<String> failedRunning = new ArrayList<>();
        int failClearActiveJobs;
        int clearActiveJobsCalls;
        final List<List<String>> clearedActiveJobs = new ArrayList<>();
        @Override public void finishTask(String uuid, String status, String reason) {
            if (failingTaskWrites) {
                throw new RuntimeException("database unavailable");
            }
            finished.add(uuid + ":" + status);
            runningPreparations.remove(uuid);
            MemoryTaskVO task = tasks.get(uuid);
            if (task != null) {
                task.setStatus(status);
                task.setReason(reason);
            }
        }
        boolean failingTaskEnds;
        /** What happens after the scan read the running tasks and before it ends the interrupted ones. */
        Runnable beforeTaskEnds = () -> { };
        /** Running preparation tasks by UUID, with their Host; the preparation the tests run is task "prepare" of host1. */
        final Map<String, String> runningPreparations = new HashMap<>(Collections.singletonMap("earlier", "host2"));
        @Override public Map<String, String> runningTasks(Collection<String> hosts, String action) {
            Map<String, String> result = new HashMap<>(runningPreparations);
            result.values().retainAll(hosts);
            return result;
        }
        @Override public void failRunningTasks(Collection<String> tasks, String reason) {
            if (failingTaskEnds) {
                throw new RuntimeException("database unavailable");
            }
            if (tasks.isEmpty()) {
                return;
            }
            beforeTaskEnds.run();
            failedRunning.add(new TreeSet<>(tasks) + ":" + reason);
            runningPreparations.keySet().removeAll(tasks);
            for (String uuid : tasks) {
                MemoryTaskVO task = this.tasks.get(uuid);
                if (task != null) {
                    task.setStatus(FAILED);
                    task.setReason(reason);
                }
            }
        }
        @Override public void recordPreparedBackend(String host, String resource, long capacity) {
            preparedBackend = resource; preparedCapacity = capacity;
        }
        final Map<String, String> activeJobs = new HashMap<>();
        @Override public void setActiveJob(String host, String job, String previous) {
            if (job != null || Objects.equals(previous, activeJobs.get(host))) {
                activeJobs.put(host, job);
            }
        }
        @Override public void clearActiveJobs(Collection<String> hosts, Collection<String> runningJobs) {
            clearActiveJobsCalls++;
            if (failClearActiveJobs > 0) {
                failClearActiveJobs--;
                throw new RuntimeException("database unavailable");
            }
            clearedActiveJobs.add(new ArrayList<>(hosts));
        }
    }

    /** Agent replies are scripted per action; an unscripted call is held until the test answers it. */
    static class Manager extends MemoryOptimizationManager {
        final List<Integer> progress = new ArrayList<>();
        final List<Map<String, Object>> commands = new ArrayList<>();
        final Map<String, Deque<MemoryAgentResponse>> replies = new HashMap<>();
        final Deque<Consumer<MemoryAgentResponse>> held = new ArrayDeque<>();
        final List<String> outcomes = new ArrayList<>();
        CloudBus hostBus;
        final List<Long> hostTimeouts = new ArrayList<>();

        int failingReplies;
        @Override void replyHostOperation(MemoryHostOperationMsg msg, String outcome) {
            if (failingReplies > 0) {
                failingReplies--;
                throw new IllegalStateException("reply not sent");
            }
            outcomes.add(outcome);
            MemoryClusterOperationReply reply = new MemoryClusterOperationReply();
            reply.setResults(Collections.singletonMap(msg.getHostUuid(), outcome));
            hostBus.reply(msg, reply);
        }
        @Override void reportClusterProgress(int done, int total) {
            progress.add(100 * done / total);
            if (cancelAfter == done) {
                canceled = true;
            }
        }
        final Deque<Runnable> deferred = new ArrayDeque<>();
        final List<Long> laterSeconds = new ArrayList<>();
        @Override void later(Runnable task, long seconds) { deferred.add(task); laterSeconds.add(seconds); }
        int cancelAfter = -1;
        boolean canceled;
        final List<Object> swapDevices = new ArrayList<>();
        @Override void saveSwapDevices(String host, Map<String, Object> state) {
            swapDevices.add(state == null ? null : state.get("swapDevices"));
        }
        @Override boolean jobCanceled(String job) { return canceled; }
        @Override void call(String host, String action, Map<String, Object> command, Consumer<MemoryAgentResponse> completion) {
            Map<String, Object> recorded = new LinkedHashMap<>(command); recorded.put("path", action);
            commands.add(recorded);
            Deque<MemoryAgentResponse> scripted = replies.get(host + ":" + action);
            if (scripted == null || scripted.isEmpty()) {
                held.add(completion);
                return;
            }
            completion.accept(scripted.poll());
        }
        void script(String host, String action, MemoryAgentResponse... responses) {
            replies.computeIfAbsent(host + ":" + action, k -> new ArrayDeque<>()).addAll(Arrays.asList(responses));
        }
    }

    private static MemoryAgentResponse reply(String status, String reason, Long retryAfter) {
        MemoryAgentResponse response = new MemoryAgentResponse();
        response.setSuccess(!"Failed".equals(status));
        response.status = status; response.reasonCode = reason; response.retryAfterSeconds = retryAfter;
        response.state = new LinkedHashMap<>();
        return response;
    }

    private Manager manager;
    private Repository repository;
    private final List<MessageReply> replies = new ArrayList<>();
    private long licenseDeadline;

    private void setup() throws Exception {
        manager = new Manager(); repository = new Repository();
        inject(manager, "repository", repository);
        inject(manager, "bus", bus(replies, manager));
        inject(manager, "thdf", synchronousThreads());
        licenseDeadline = Long.MAX_VALUE;
        inject(manager, "pluginRgty", licensedRegistry(() -> licenseDeadline));
        inject(manager, "destMaker", Proxy.newProxyInstance(ResourceDestinationMaker.class.getClassLoader(),
                new Class<?>[]{ResourceDestinationMaker.class}, (proxy, method, args) -> true));
    }

    private static MemoryClusterOperationMsg cluster(String action) {
        MemoryClusterOperationMsg msg = new MemoryClusterOperationMsg();
        msg.setClusterUuid("cluster"); msg.setAction(action);
        msg.setAccountUuid("account"); msg.setUserUuid("user"); msg.setTimeout(7200000L);
        return msg;
    }

    @Test public void clusterPauseSendsEachHostItsGenerationAndReportsEachOutcome() throws Exception {
        setup();
        manager.script("host1", "apply", reply("Succeeded", null, null));
        manager.script("host2", "apply", reply("Failed", "KSM_NATIVE_PROFILE_UNSUPPORTED", null));
        invoke(manager, cluster("pause"));

        assertEquals(Arrays.asList("host1:pause:paused", "host2:pause:paused"), repository.plans);
        Map<String, Object> apply = manager.commands.get(0);
        assertEquals("apply", apply.get("path"));
        assertEquals("host1", apply.get("hostUuid"));
        assertEquals(1L, apply.get("generation"));
        assertEquals("paused", ((Map<?, ?>) apply.get("desired")).get("control"));
        Map<String, String> expected = new LinkedHashMap<>();
        expected.put("host1", "success"); expected.put("host2", "Failed: KSM_NATIVE_PROFILE_UNSUPPORTED");
        assertEquals(expected, ((MemoryClusterOperationReply) replies.get(0)).getResults());
        assertEquals(Arrays.asList(50, 100), manager.progress);
    }

    @Test public void aLaterHostStepLastsOnlyAsLongAsTheJobHasLeft() throws Exception {
        setup();
        manager.script("host2", "apply", reply("Succeeded", null, null));
        long submitted = System.currentTimeMillis();
        invoke(manager, cluster("resume"));
        Consumer<MemoryAgentResponse> finishHost1 = manager.held.remove();
        long heldAt = System.currentTimeMillis();
        ScheduledExecutorService host = Executors.newSingleThreadScheduledExecutor();
        long heldFor;
        try {
            heldFor = host.schedule(() -> {
                long elapsed = System.currentTimeMillis() - heldAt;
                finishHost1.accept(reply("Succeeded", null, null));
                return elapsed;
            }, 50, TimeUnit.MILLISECONDS).get(5, TimeUnit.SECONDS);
        } finally {
            host.shutdownNow();
        }

        assertEquals(2, manager.hostTimeouts.size());
        long spent = manager.hostTimeouts.get(0) - manager.hostTimeouts.get(1);
        assertTrue("host2 must lose the full time spent waiting for host1", heldFor > 0 && spent >= heldFor);
        assertTrue("the deduction cannot exceed the whole operation's elapsed time",
                spent <= System.currentTimeMillis() - submitted);
        Map<String, String> expected = new LinkedHashMap<>();
        expected.put("host1", "success"); expected.put("host2", "success");
        assertEquals(expected, ((MemoryClusterOperationReply) replies.get(0)).getResults());
    }

    @Test public void startupCleanupFailureDoesNotPreventPeriodicScanAndIsRetried() throws Exception {
        setup();
        repository.failClearActiveJobs = 1;
        AtomicReference<CancelablePeriodicTask> periodic = new AtomicReference<>();
        inject(manager, "thdf", periodicThreads(periodic));

        manager.managementNodeReady();

        assertNotNull("the periodic scan is registered even when startup cleanup fails", periodic.get());
        assertEquals(0, repository.clearActiveJobsCalls);
        periodic.get().run();
        assertEquals("the first scan attempts takeover cleanup", 1, repository.clearActiveJobsCalls);
        assertTrue(repository.clearedActiveJobs.isEmpty());
        periodic.get().run();
        assertEquals("the next scan retries takeover cleanup", 2, repository.clearActiveJobsCalls);
        assertEquals(1, repository.clearedActiveJobs.size());
        periodic.get().run();
        assertEquals("successful takeover cleanup is not repeated", 2, repository.clearActiveJobsCalls);
    }

    @Test public void anExpiredWaiterDoesNotReceiveAReasonFromANewerConfiguration() throws Exception {
        setup();
        manager.script("host1", "apply", reply("Converging", "WAITING_FOR_POOL", 5L));
        MemoryHostOperationMsg msg = new MemoryHostOperationMsg();
        msg.setHostUuid("host1"); msg.setAction("resume"); msg.setAccountUuid("account"); msg.setUserUuid("user");
        msg.setTimeout(7200000L);
        manager.hostBus = bus(replies, manager);
        invokeHostOperation(manager, msg);
        MemoryTaskVO task = repository.tasks.values().iterator().next();
        assertEquals(1L, task.getDesiredRevision());

        repository.generations.put("host1", 2L);
        repository.reasons.put("host1", "DRAINING");
        Field waiters = MemoryOptimizationManager.class.getDeclaredField("waiters"); waiters.setAccessible(true);
        for (Object waiter : ((Map<?, ?>) waiters.get(manager)).values()) {
            Field deadline = waiter.getClass().getDeclaredField("deadline"); deadline.setAccessible(true);
            deadline.setLong(waiter, 0);
        }
        completeWaiters();

        assertEquals(Collections.singletonList("MEMORY_RESULT_CONVERGING: APPLYING"), manager.outcomes);
    }

    @Test public void hostsTheJobHasTooLittleTimeLeftForAreSkipped() throws Exception {
        setup();
        MemoryClusterOperationMsg msg = cluster("drain"); msg.setTimeout(TimeUnit.SECONDS.toMillis(80));
        invoke(manager, msg);

        assertTrue("a Host step could not reply before the job times out", repository.plans.isEmpty());
        Map<String, String> expected = new LinkedHashMap<>();
        expected.put("host1", "Skipped: the job timed out"); expected.put("host2", "Skipped: the job timed out");
        assertEquals(expected, ((MemoryClusterOperationReply) replies.get(0)).getResults());
    }

    private MemoryHostOperationMsg pauseWhoseRepliesFail(int failures) throws Exception {
        manager.script("host1", "apply", reply("Succeeded", null, null));
        manager.failingReplies = failures;
        MemoryHostOperationMsg msg = new MemoryHostOperationMsg();
        msg.setHostUuid("host1"); msg.setAction("pause"); msg.setAccountUuid("account"); msg.setUserUuid("user");
        msg.setTimeout(7200000L);
        manager.hostBus = bus(replies, manager);
        invokeHostOperation(manager, msg);
        return msg;
    }

    private void completeWaiters() throws Exception {
        Method complete = MemoryOptimizationManager.class.getDeclaredMethod("completeWaiters");
        complete.setAccessible(true); complete.invoke(manager);
    }

    @Test public void anOperationWhoseReplyFailsIsAnsweredAsUnknownByTheNextScan() throws Exception {
        setup();
        // The Agent's reply runs one scan and the operation another, so the next scan comes before it returns.
        pauseWhoseRepliesFail(1);
        assertEquals("the caller still gets an answer, not its timeout",
                Collections.singletonList("MEMORY_RESULT_UNKNOWN: OPERATION_REPLY_FAILED"), manager.outcomes);
        completeWaiters();
        assertEquals("the operation is answered once", 1, manager.outcomes.size());
    }

    @Test public void aReplyThatFailsAgainIsSentAgainByTheFollowingScans() throws Exception {
        setup();
        pauseWhoseRepliesFail(3);
        assertTrue("the reply and the first unknown answer failed; the operation is kept", manager.outcomes.isEmpty());
        completeWaiters();
        assertTrue("the second unknown answer failed as well; the operation is still kept", manager.outcomes.isEmpty());
        completeWaiters();
        assertEquals(Collections.singletonList("MEMORY_RESULT_UNKNOWN: OPERATION_REPLY_FAILED"), manager.outcomes);
        completeWaiters();
        assertEquals("the operation is answered once", 1, manager.outcomes.size());
    }

    @Test public void aReplyThatKeepsFailingIsDroppedOnceItsCallerTimedOut() throws Exception {
        setup();
        pauseWhoseRepliesFail(Integer.MAX_VALUE);
        Field field = MemoryOptimizationManager.class.getDeclaredField("waiters"); field.setAccessible(true);
        @SuppressWarnings("unchecked") Map<String, Object> waiters = (Map<String, Object>) field.get(manager);
        assertEquals("the failed reply is kept", 1, waiters.size());
        String uuid = waiters.keySet().iterator().next();
        Object kept = waiters.get(uuid);
        Class<?> type = kept.getClass();
        Field host = type.getDeclaredField("host"), done = type.getDeclaredField("done"), unsent = type.getDeclaredField("unsent");
        host.setAccessible(true); done.setAccessible(true); unsent.setAccessible(true);
        java.lang.reflect.Constructor<?> make = type.getDeclaredConstructor(String.class, long.class, Consumer.class, String.class);
        make.setAccessible(true);
        // Its caller timed out half a minute after the operation's deadline.
        waiters.put(uuid, make.newInstance(host.get(kept), System.currentTimeMillis() - TimeUnit.SECONDS.toMillis(31),
                done.get(kept), unsent.get(kept)));
        completeWaiters();
        assertTrue("an operation whose caller timed out is no longer held", waiters.isEmpty());
        assertTrue(manager.outcomes.isEmpty());
    }

    @Test public void convergingHostIsSentTheSameGenerationAgainUntilApplied() throws Exception {
        setup();
        manager.script("host1", "apply", reply("Converging", "DRAINING", 5L), reply("Succeeded", null, null));
        MemoryHostOperationMsg msg = new MemoryHostOperationMsg();
        msg.setHostUuid("host1"); msg.setAction("drain"); msg.setAccountUuid("account"); msg.setUserUuid("user");
        msg.setTimeout(7200000L);
        manager.hostBus = bus(replies, manager);
        invokeHostOperation(manager, msg);
        assertTrue("a converging Host has not finished the operation", manager.outcomes.isEmpty());

        Method deliver = MemoryOptimizationManager.class.getDeclaredMethod("deliver", String.class);
        deliver.setAccessible(true); deliver.invoke(manager, "host1");
        assertEquals(Collections.singletonList("success"), manager.outcomes);
        assertEquals(2, manager.commands.size());
        assertEquals(manager.commands.get(0).get("generation"), manager.commands.get(1).get("generation"));
        assertEquals("drained", ((Map<?, ?>) manager.commands.get(1).get("desired")).get("control"));
    }

    @Test public void aCanceledClusterOperationLeavesTheRemainingHostsAlone() throws Exception {
        setup();
        manager.cancelAfter = 1;
        manager.script("host1", "apply", reply("Succeeded", null, null));
        MemoryClusterOperationMsg msg = cluster("drain"); msg.setJobUuid("job");
        invoke(manager, msg);
        assertEquals(Collections.singletonList("host1:drain:drained"), repository.plans);
        Map<String, String> expected = new LinkedHashMap<>();
        expected.put("host1", "success"); expected.put("host2", "Canceled");
        assertEquals(expected, ((MemoryClusterOperationReply) replies.get(0)).getResults());
    }

    @Test public void aHostWithoutAPoolIsHeldPausedInsteadOfDrained() throws Exception {
        setup();
        repository.provenWithoutPool.add("host2");
        manager.script("host1", "apply", reply("Succeeded", null, null));
        manager.script("host2", "apply", reply("Succeeded", null, null));
        invoke(manager, cluster("drain"));
        assertEquals("drained", repository.controls.get("host1"));
        // Nothing to withdraw, and no pool forms while it is paused.
        assertEquals("paused", repository.controls.get("host2"));
    }

    @Test public void aHostWithUnknownPoolStateIsActuallyDrained() throws Exception {
        setup();
        manager.script("host1", "apply", reply("Succeeded", null, null));
        manager.script("host2", "apply", reply("Succeeded", null, null));
        invoke(manager, cluster("drain"));
        assertEquals("drained", repository.controls.get("host1"));
        assertEquals("drained", repository.controls.get("host2"));
    }

    @Test public void aHostWithAnApplyInFlightIsNotSentASecondOne() throws Exception {
        setup();
        MemoryHostOperationMsg msg = new MemoryHostOperationMsg();
        msg.setHostUuid("host1"); msg.setAction("pause"); msg.setAccountUuid("account"); msg.setUserUuid("user");
        manager.hostBus = bus(replies, manager);
        invokeHostOperation(manager, msg);
        Method deliver = MemoryOptimizationManager.class.getDeclaredMethod("deliver", String.class);
        deliver.setAccessible(true); deliver.invoke(manager, "host1");
        assertEquals(1, manager.commands.size());
        manager.held.poll().accept(reply("Succeeded", null, null));
        assertEquals(Collections.singletonList("success"), manager.outcomes);
    }

    @Test public void anOlderGenerationResultDoesNotFinishTheNewerOperationOfTheHost() throws Exception {
        setup();
        manager.hostBus = bus(replies, manager);
        for (String action : Arrays.asList("pause", "resume")) {
            MemoryHostOperationMsg msg = new MemoryHostOperationMsg();
            msg.setHostUuid("host1"); msg.setAction(action); msg.setAccountUuid("account"); msg.setUserUuid("user");
            msg.setTimeout(7200000L);
            invokeHostOperation(manager, msg);
        }
        assertEquals("the resume waits for the pause in flight", 1, manager.commands.size());
        assertEquals(1L, manager.commands.get(0).get("generation"));

        manager.held.poll().accept(reply("Succeeded", null, null));
        assertEquals("only the pause has its result", Collections.singletonList("success"), manager.outcomes);
        if (manager.held.isEmpty()) {
            Method deliver = MemoryOptimizationManager.class.getDeclaredMethod("deliver", String.class);
            deliver.setAccessible(true); deliver.invoke(manager, "host1");
        }
        assertEquals(2L, manager.commands.get(manager.commands.size() - 1).get("generation"));
        manager.held.poll().accept(reply("Succeeded", null, null));
        assertEquals(Arrays.asList("success", "success"), manager.outcomes);
    }

    @Test public void aDisconnectedHostDoesNotHoldTheClusterOperation() throws Exception {
        setup();
        repository.disconnected.add("host2");
        manager.script("host1", "apply", reply("Succeeded", null, null));
        invoke(manager, cluster("pause"));
        assertTrue("a Host just found disconnected may be about to reconnect", replies.isEmpty());
        reconnectGraceElapsed();
        completeWaiters();
        Map<String, String> results = ((MemoryClusterOperationReply) replies.get(0)).getResults();
        assertEquals("success", results.get("host1"));
        assertEquals("MEMORY_RESULT_CONVERGING: HOST_DISCONNECTED", results.get("host2"));
        assertEquals("the Host still has its generation to receive", "paused", repository.controls.get("host2"));
        assertEquals("a disconnected Host is not sent an apply it cannot receive", Collections.singletonList("host1"), appliedHosts());
    }

    /** The Hosts the scans found disconnected have been so for longer than a reconnect takes to start. */
    private void reconnectGraceElapsed() throws Exception {
        Field waiters = MemoryOptimizationManager.class.getDeclaredField("waiters"); waiters.setAccessible(true);
        for (Object waiter : ((Map<?, ?>) waiters.get(manager)).values()) {
            Field since = waiter.getClass().getDeclaredField("disconnectedSince"); since.setAccessible(true);
            if (since.getLong(waiter) != 0) {
                since.setLong(waiter, 1);
            }
        }
    }

    @Test public void aHostDisconnectedUntilItsReconnectStartsIsStillWaitedFor() throws Exception {
        setup();
        manager.script("host1", "apply", reply("Converging", "DRAINING", 5L));
        MemoryHostOperationMsg msg = new MemoryHostOperationMsg();
        msg.setHostUuid("host1"); msg.setAction("drain"); msg.setAccountUuid("account"); msg.setUserUuid("user");
        msg.setTimeout(7200000L);
        manager.hostBus = bus(replies, manager);
        invokeHostOperation(manager, msg);

        // The ping found the restarted Agent: the Host is Disconnected until its reconnect starts.
        repository.disconnected.add("host1");
        manager.completeWaiters();
        assertTrue("the Host is not answered as disconnected at once", manager.outcomes.isEmpty());
        repository.reconnecting.add("host1");
        reconnectGraceElapsed();
        manager.completeWaiters();
        assertTrue("the Host reconnects: its drain is still waited for", manager.outcomes.isEmpty());

        // The reconnect failed: the Host is given the same time again before it is answered as disconnected.
        repository.reconnecting.remove("host1");
        manager.completeWaiters();
        assertTrue(manager.outcomes.isEmpty());
        reconnectGraceElapsed();
        manager.completeWaiters();
        assertEquals(Collections.singletonList("MEMORY_RESULT_CONVERGING: HOST_DISCONNECTED"), manager.outcomes);
    }

    @Test public void aDrainOfAReconnectingHostEndsOnlyOnceTheHostHasDrained() throws Exception {
        setup();
        repository.disconnected.add("host1");
        repository.reconnecting.add("host1");
        MemoryHostOperationMsg msg = new MemoryHostOperationMsg();
        msg.setHostUuid("host1"); msg.setAction("drain"); msg.setAccountUuid("account"); msg.setUserUuid("user");
        msg.setTimeout(7200000L);
        manager.hostBus = bus(replies, manager);
        invokeHostOperation(manager, msg);
        manager.completeWaiters();
        assertTrue("the Agent restarted and the Host reconnects: its drain is still waited for", manager.outcomes.isEmpty());

        repository.disconnected.remove("host1");
        repository.reconnecting.remove("host1");
        manager.script("host1", "apply", reply("Converging", "DRAINING", 5L), reply("Succeeded", null, null));
        Method deliver = MemoryOptimizationManager.class.getDeclaredMethod("deliver", String.class);
        deliver.setAccessible(true);
        deliver.invoke(manager, "host1");
        assertTrue(manager.outcomes.isEmpty());
        deliver.invoke(manager, "host1");
        assertEquals(Collections.singletonList("success"), manager.outcomes);
    }

    @Test public void aConfigurationChangeIsSentOnlyToConnectedHosts() throws Exception {
        setup();
        repository.disconnected.add("host2");
        manager.standardConfigurationChanged(null, ZramChange.NONE);
        assertEquals(Arrays.asList("host1:configure:null", "host2:configure:null"), repository.plans);
        // The disconnected Host keeps its generation for the reconnect; no delivery is attempted or failed.
        assertEquals(Collections.singletonList("host1"), appliedHosts());
        assertTrue(repository.reasons.isEmpty());
    }

    private List<Object> appliedHosts() {
        List<Object> hosts = new ArrayList<>();
        for (Map<String, Object> command : manager.commands) {
            if ("apply".equals(command.get("path"))) {
                hosts.add(command.get("hostUuid"));
            }
        }
        return hosts;
    }

    @Test public void aHostStillConvergingAtItsDeadlineReportsWhyItIsConverging() throws Exception {
        setup();
        manager.script("host1", "apply", reply("Converging", "WAITING_FOR_POOL", 5L));
        MemoryHostOperationMsg msg = new MemoryHostOperationMsg();
        msg.setHostUuid("host1"); msg.setAction("resume"); msg.setAccountUuid("account"); msg.setUserUuid("user");
        msg.setTimeout(7200000L);
        manager.hostBus = bus(replies, manager);
        invokeHostOperation(manager, msg);
        assertTrue("a converging Host has not finished the operation", manager.outcomes.isEmpty());

        Field waiters = MemoryOptimizationManager.class.getDeclaredField("waiters"); waiters.setAccessible(true);
        for (Object waiter : ((Map<?, ?>) waiters.get(manager)).values()) {
            Field deadline = waiter.getClass().getDeclaredField("deadline"); deadline.setAccessible(true);
            deadline.setLong(waiter, 0);
        }
        Method complete = MemoryOptimizationManager.class.getDeclaredMethod("completeWaiters");
        complete.setAccessible(true); complete.invoke(manager);
        assertEquals(Collections.singletonList("MEMORY_RESULT_CONVERGING: WAITING_FOR_POOL"), manager.outcomes);
    }

    @Test public void aHostWaitingForAnAdministratorAnswersTheOperationAtOnce() throws Exception {
        setup();
        manager.script("host1", "apply", reply("Converging", "SWAP_DISK_NOT_CONFIGURED", 60L));
        MemoryHostOperationMsg msg = new MemoryHostOperationMsg();
        msg.setHostUuid("host1"); msg.setAction("resume"); msg.setAccountUuid("account"); msg.setUserUuid("user");
        msg.setTimeout(7200000L);
        manager.hostBus = bus(replies, manager);
        invokeHostOperation(manager, msg);
        assertEquals(Collections.singletonList("MEMORY_RESULT_NEEDS_ADMINISTRATOR: SWAP_DISK_NOT_CONFIGURED"), manager.outcomes);
        assertEquals("the Host is still sent its generation", MemoryRepository.CONVERGING, repository.tasks.values().iterator().next().getStatus());
    }

    @Test public void aHostWhoseCapacityTheServiceRefusesDoesNotHoldTheClusterOperation() throws Exception {
        setup();
        // The memory service refuses the capacity at every attempt; the failed apply is tried again for minutes.
        repository.retried.add("host1");
        manager.script("host1", "apply", reply("Failed", "PHYSICAL_CAPACITY_EXCEEDS_HOST_SAFETY_MARGIN", null));
        manager.script("host2", "apply", reply("Succeeded", null, null));
        invoke(manager, cluster("drain"));
        Map<String, String> expected = new LinkedHashMap<>();
        expected.put("host1", "MEMORY_RESULT_NEEDS_ADMINISTRATOR: PHYSICAL_CAPACITY_EXCEEDS_HOST_SAFETY_MARGIN");
        expected.put("host2", "success");
        assertEquals(expected, ((MemoryClusterOperationReply) replies.get(0)).getResults());
    }

    @Test public void aPreparedSwapDiskSendsTheWaitingHostItsGenerationAtOnce() throws Exception {
        setup();
        repository.swapHosts.add("host1");
        manager.hostBus = bus(replies, manager);
        manager.script("host1", "apply", reply("Converging", "SWAP_DISK_NOT_CONFIGURED", 60L), reply("Succeeded", null, null));
        MemoryHostOperationMsg resume = new MemoryHostOperationMsg();
        resume.setHostUuid("host1"); resume.setAction("resume"); resume.setAccountUuid("account"); resume.setUserUuid("user");
        resume.setTimeout(7200000L);
        invokeHostOperation(manager, resume);
        // The Agent asked for the generation again in a minute.
        repository.awaitingRetry.add("host1");

        manager.script("host1", "swap-disks", reply("Succeeded", null, null));
        MemoryHostOperationMsg prepare = new MemoryHostOperationMsg();
        prepare.setHostUuid("host1"); prepare.setAction(MemorySwapDiskRules.PREPARE); prepare.setCandidateId(CANDIDATE);
        prepare.setAccountUuid("account"); prepare.setUserUuid("user"); prepare.setTimeout(7200000L);
        invokeHostOperation(manager, prepare);
        // The sample taken after the disk operation.
        manager.held.poll().accept(null);

        assertEquals(Arrays.asList("MEMORY_RESULT_NEEDS_ADMINISTRATOR: SWAP_DISK_NOT_CONFIGURED", "success"), manager.outcomes);
        assertEquals("the generation is sent again without waiting for the retry", Arrays.asList("host1", "host1"), appliedHosts());
        assertEquals(MemoryRepository.SUCCEEDED, repository.tasks.values().iterator().next().getStatus());
    }

    @Test public void aSwapDiskOperationThatFailedPartWayStillRefreshesTheSwapsOfTheHost() throws Exception {
        setup();
        manager.hostBus = bus(replies, manager);
        MemoryAgentResponse failed = reply("Failed", "SWAP_DISK_COMMAND_FAILED", null);
        failed.state.put("swapDevices", "");
        manager.script("host1", "swap-disks", failed);
        MemoryHostOperationMsg disable = new MemoryHostOperationMsg();
        disable.setHostUuid("host1"); disable.setAction(MemorySwapDiskRules.DISABLE);
        disable.setAccountUuid("account"); disable.setUserUuid("user"); disable.setTimeout(7200000L);
        invokeHostOperation(manager, disable);

        assertEquals(Collections.singletonList("Failed: SWAP_DISK_COMMAND_FAILED"), manager.outcomes);
        assertEquals(Collections.<Object>singletonList(""), manager.swapDevices);
    }

    @Test public void aReasonRecordedBeforeTheOperationDoesNotAnswerIt() throws Exception {
        setup();
        repository.reasons.put("host1", "SWAP_DISK_NOT_CONFIGURED");
        MemoryHostOperationMsg msg = new MemoryHostOperationMsg();
        msg.setHostUuid("host1"); msg.setAction("resume"); msg.setAccountUuid("account"); msg.setUserUuid("user");
        msg.setTimeout(7200000L);
        manager.hostBus = bus(replies, manager);
        invokeHostOperation(manager, msg);
        completeWaiters();
        assertTrue("the operation waits for the result of its own delivery", manager.outcomes.isEmpty());
        manager.held.poll().accept(reply("Succeeded", null, null));
        assertEquals(Collections.singletonList("success"), manager.outcomes);
    }

    @Test public void oneHostRejectedAtSubmissionDoesNotStopTheRest() throws Exception {
        setup();
        repository.rejected.add("host1");
        manager.script("host2", "apply", reply("Succeeded", null, null));
        invoke(manager, cluster("drain"));
        Map<String, String> results = ((MemoryClusterOperationReply) replies.get(0)).getResults();
        assertEquals("MEMORY_HOST_NOT_CONNECTED: Host is not connected", results.get("host1"));
        assertEquals("success", results.get("host2"));
    }

    @Test public void aRefusedOperationLeavesTheJobOfTheRunningOneShown() throws Exception {
        setup();
        repository.swapHosts.add("host1");
        manager.hostBus = bus(replies, manager);
        MemoryHostOperationMsg running = preparation();
        running.setAction(MemorySwapDiskRules.PREPARE); running.setJobUuid("job-running");
        invokeHostOperation(manager, running);
        assertEquals("job-running", repository.activeJobs.get("host1"));

        for (String action : Arrays.asList(MemorySwapDiskRules.PREPARE, MemorySwapDiskRules.DISABLE,
                MemoryBackendPreparationRules.ACTION, MemoryBackendPreparationRules.RELEASE)) {
            MemoryHostOperationMsg refused = preparation();
            refused.setAction(action); refused.setJobUuid("job-refused");
            try {
                invokeHostOperation(manager, refused);
                fail(action + " must be refused while a disk is being prepared");
            } catch (java.lang.reflect.InvocationTargetException e) {
                assertEquals("MEMORY_HOST_BUSY", ((MemoryOperationException) e.getCause()).getCode());
            }
            assertEquals(action, "job-running", repository.activeJobs.get("host1"));
        }

        manager.held.poll().accept(reply("Succeeded", null, null));
        // The sample taken after the disk operation.
        manager.held.poll().accept(null);
        assertEquals(Collections.singletonList("success"), manager.outcomes);
        assertNull("the finished job is no longer shown", repository.activeJobs.get("host1"));
    }

    @Test public void unreachableAgentKeepsTheOperationWaiting() throws Exception {
        setup();
        MemoryHostOperationMsg msg = new MemoryHostOperationMsg();
        msg.setHostUuid("host1"); msg.setAction("resume"); msg.setAccountUuid("account"); msg.setUserUuid("user");
        manager.hostBus = bus(replies, manager);
        invokeHostOperation(manager, msg);
        manager.held.poll().accept(null);
        assertTrue(manager.outcomes.isEmpty());
        assertEquals("host1:resume:active", repository.plans.get(0));
    }

    private static final String CANDIDATE = "candidate:" + String.join("", Collections.nCopies(64, "a"));

    private MemoryHostOperationMsg preparation() {
        MemoryHostOperationMsg msg = new MemoryHostOperationMsg();
        msg.setHostUuid("host1"); msg.setAction("prepareWritebackBackend"); msg.setCandidateId(CANDIDATE);
        msg.setAccountUuid("account"); msg.setUserUuid("user"); msg.setTimeout(7200000L);
        return msg;
    }

    /** The Host's disk inventory the preparation reads first, then the Agent's answers to the preparation. */
    private void scriptPreparation(MemoryAgentResponse... prepareReplies) {
        MemoryAgentResponse inventory = reply("Succeeded", null, null);
        inventory.state.put("bootId", "d339587c-b015-4745-8091-d00521319861");
        inventory.state.put("poolGeneration", "none");
        inventory.state.put("preparationReasons", Collections.emptyList());
        Map<String, Object> candidate = new LinkedHashMap<>();
        candidate.put("identity", CANDIDATE); candidate.put("state", "NEEDS_OFFLINE_PREPARATION");
        candidate.put("capacityBytes", 10737418240L);
        inventory.state.put("candidates", Collections.singletonList(candidate));
        manager.script("host1", "writeback-backends", inventory);
        manager.script("host1", "writeback-backends", prepareReplies);
    }

    private List<Map<String, Object>> prepareCommands() {
        List<Map<String, Object>> result = new ArrayList<>();
        for (Map<String, Object> command : manager.commands) {
            if ("prepare".equals(command.get("action"))) {
                result.add(command);
            }
        }
        return result;
    }

    @Test public void preparationIsResentUntilTheBackendIsBoundToTheHost() throws Exception {
        setup();
        MemoryAgentResponse done = reply("Succeeded", null, null);
        done.state.put("maintenance", Collections.singletonMap("backend_resource_uuid", BACKEND));
        scriptPreparation(reply("Converging", "BACKEND_PREPARING", 1L), done);
        manager.hostBus = bus(replies, manager);
        invokeHostOperation(manager, preparation());

        assertEquals(Collections.singletonList("success"), manager.outcomes);
        assertEquals(BACKEND, repository.preparedBackend);
        assertEquals(10737418240L, repository.preparedCapacity);
        assertNull("the inventory is read before anything is reset", manager.commands.get(0).get("action"));
        Map<String, Object> first = prepareCommands().get(0), second = prepareCommands().get(1);
        assertEquals(first.get("generation"), second.get("generation"));
        assertEquals(CANDIDATE, first.get("candidateId"));
        assertEquals("the Host's own boot is the expected one", "d339587c-b015-4745-8091-d00521319861",
                first.get("expectedHostBootId"));
        assertEquals("none", first.get("expectedPoolGeneration"));
        assertEquals("the whole disk backs writeback", 10737418240L, first.get("backendCapacityBytes"));
        assertEquals(true, first.get("resetConfirmed"));
        assertTrue(repository.plans.contains("host1:prepareWritebackBackend:null"));
        assertEquals("the prepared backend reaches the Host in its next generation", "apply",
                manager.commands.get(manager.commands.size() - 1).get("path"));
    }

    @Test public void aPreparationWhoseResultCannotBeRecordedIsNotASuccess() throws Exception {
        setup();
        MemoryAgentResponse done = reply("Succeeded", null, null);
        done.state.put("maintenance", Collections.singletonMap("backend_resource_uuid", BACKEND));
        scriptPreparation(done);
        repository.failingTaskWrites = true;
        manager.hostBus = bus(replies, manager);
        invokeHostOperation(manager, preparation());

        assertEquals("a result the platform did not record is unknown to the caller",
                Collections.singletonList("MEMORY_RESULT_UNKNOWN: OPERATION_STATUS_UNRECORDED"), manager.outcomes);
        assertEquals("the prepared backend still reaches the Host", "apply",
                manager.commands.get(manager.commands.size() - 1).get("path"));

        manager.finishInterruptedPreparations();
        assertEquals("a result waiting to be written again is not taken for an interrupted preparation",
                Collections.singletonList("[earlier]:MEMORY_RESULT_UNKNOWN: PREPARATION_TASK_UNAVAILABLE"), repository.failedRunning);
        manager.recordUnrecordedPreparations();
        assertTrue("a scan while the database still refuses keeps the result", repository.finished.isEmpty());
        repository.failingTaskWrites = false;
        manager.recordUnrecordedPreparations();
        assertEquals("once the database takes it, the scan records the preparation's own result",
                Collections.singletonList("prepare:Succeeded"), repository.finished);
        assertFalse("the recorded preparation no longer runs", repository.runningPreparations.containsKey("prepare"));
        manager.recordUnrecordedPreparations();
        assertEquals("a recorded result is written once", 1, repository.finished.size());
    }

    @Test public void anInterruptedPreparationIsEndedByALaterObservationWhenTheDatabaseRefusedIt() throws Exception {
        setup();
        repository.failingTaskEnds = true;
        manager.finishInterruptedPreparations();
        assertTrue("a write the database refuses ends nothing", repository.failedRunning.isEmpty());
        repository.failingTaskEnds = false;
        manager.finishInterruptedPreparations();
        assertEquals("the next observation ends the missing task row as unknown",
                Collections.singletonList("[earlier]:MEMORY_RESULT_UNKNOWN: PREPARATION_TASK_UNAVAILABLE"), repository.failedRunning);
    }

    @Test public void aPreparationInProgressIsNotTakenForAnInterruptedOne() throws Exception {
        setup();
        scriptPreparation();
        manager.hostBus = bus(replies, manager);
        invokeHostOperation(manager, preparation());
        assertEquals("the preparation waits for the Agent", 1, manager.held.size());
        manager.finishInterruptedPreparations();
        assertEquals("a running preparation of this node is not ended, an earlier missing task row is",
                Collections.singletonList("[earlier]:MEMORY_RESULT_UNKNOWN: PREPARATION_TASK_UNAVAILABLE"), repository.failedRunning);
    }

    @Test public void onlyTheRunningTasksOfTheNodesHostsAreEnded() throws Exception {
        setup();
        managedHosts("host1");
        repository.runningPreparations.clear();
        manager.finishInterruptedPreparations();
        assertTrue("no running preparation, nothing to end", repository.failedRunning.isEmpty());
        repository.runningPreparations.put("local", "host1");
        repository.runningPreparations.put("remote", "host2");
        manager.finishInterruptedPreparations();
        assertEquals("the scan ends the missing task row by UUID for Hosts this node manages",
                Collections.singletonList("[local]:MEMORY_RESULT_UNKNOWN: PREPARATION_TASK_UNAVAILABLE"), repository.failedRunning);
        assertEquals("a task of a Host another node manages keeps running",
                Collections.singletonMap("remote", "host2"), repository.runningPreparations);
    }

    @Test public void aPreparationStartedBetweenTheReadAndTheEndKeepsRunning() throws Exception {
        setup();
        scriptPreparation();
        manager.hostBus = bus(replies, manager);
        repository.runningPreparations.clear();
        repository.runningPreparations.put("earlier", "host1");
        List<String> rejected = new ArrayList<>();
        repository.beforeTaskEnds = () -> {
            try {
                invokeHostOperation(manager, preparation());
            } catch (java.lang.reflect.InvocationTargetException e) {
                rejected.add(((MemoryOperationException) e.getCause()).getCode());
            } catch (Exception e) {
                throw new AssertionError(e);
            }
        };
        manager.finishInterruptedPreparations();
        assertEquals("the still-running task blocks another preparation", Collections.singletonList("MEMORY_HOST_BUSY"), rejected);
        assertEquals("the old missing task row is marked unknown", Collections.singletonList(
                "[earlier]:MEMORY_RESULT_UNKNOWN: PREPARATION_TASK_UNAVAILABLE"), repository.failedRunning);
        assertFalse("the rejected request does not start a new task", repository.runningPreparations.containsKey("prepare"));
        assertTrue("the rejected request does not reach the Agent", manager.held.isEmpty());

        repository.beforeTaskEnds = () -> { };
        invokeHostOperation(manager, preparation());
        assertEquals("after the prior task is ended, a new preparation reaches the Agent", 1, manager.held.size());
        assertEquals("the new task belongs to host1", "host1", repository.runningPreparations.get("prepare"));
    }

    @Test public void aPreparationResumesADrainedHostThatWantsZram() throws Exception {
        setup();
        repository.drained.add("host1");
        repository.controls.put("host1", "drained");
        MemoryAgentResponse done = reply("Succeeded", null, null);
        done.state.put("maintenance", Collections.singletonMap("backend_resource_uuid", BACKEND));
        scriptPreparation(done);
        manager.hostBus = bus(replies, manager);
        invokeHostOperation(manager, preparation());

        assertEquals(Collections.singletonList("success"), manager.outcomes);
        assertTrue(repository.plans.contains("host1:prepareWritebackBackend:active"));
        Map<String, Object> apply = manager.commands.get(manager.commands.size() - 1);
        assertEquals("apply", apply.get("path"));
        assertEquals("the prepared Host activates instead of draining its reset pool again",
                "active", ((Map<?, ?>) apply.get("desired")).get("control"));
    }

    @Test public void aPreparationKeepsADrainedHostWithoutZramDrained() throws Exception {
        setup();
        repository.drained.add("host1");
        repository.controls.put("host1", "drained");
        repository.zramOff.add("host1");
        MemoryAgentResponse done = reply("Succeeded", null, null);
        done.state.put("maintenance", Collections.singletonMap("backend_resource_uuid", BACKEND));
        scriptPreparation(done);
        manager.hostBus = bus(replies, manager);
        invokeHostOperation(manager, preparation());

        assertEquals(Collections.singletonList("success"), manager.outcomes);
        assertTrue(repository.plans.contains("host1:prepareWritebackBackend:null"));
        Map<String, Object> apply = manager.commands.get(manager.commands.size() - 1);
        assertEquals("apply", apply.get("path"));
        assertEquals("drained", ((Map<?, ?>) apply.get("desired")).get("control"));
    }

    @Test public void aPreparationWaitsForTheApplyInFlight() throws Exception {
        setup();
        MemoryHostOperationMsg pause = new MemoryHostOperationMsg();
        pause.setHostUuid("host1"); pause.setAction("pause"); pause.setAccountUuid("account"); pause.setUserUuid("user");
        manager.hostBus = bus(replies, manager);
        invokeHostOperation(manager, pause);
        assertEquals(1, manager.commands.size());
        MemoryAgentResponse prepared = reply("Succeeded", null, null);
        prepared.state.put("maintenance", Collections.singletonMap("backend_resource_uuid", BACKEND));
        scriptPreparation(prepared);
        invokeHostOperation(manager, preparation());
        assertEquals("nothing is prepared while an apply is in flight", 1, manager.commands.size());
        manager.held.poll().accept(reply("Succeeded", null, null));
        manager.deferred.poll().run();
        assertEquals(1, prepareCommands().size());
    }

    @Test public void aSucceededPreparationWithoutAReportedBackendStaysUnconfirmed() throws Exception {
        setup();
        scriptPreparation(reply("Succeeded", null, null));
        manager.hostBus = bus(replies, manager);
        invokeHostOperation(manager, preparation());
        assertEquals(Collections.singletonList("MEMORY_RESULT_UNKNOWN: PREPARATION_OUTCOME_UNCONFIRMED"), manager.outcomes);
        assertNull(repository.preparedBackend);
        assertEquals("the receipt reconcile reads the same running task again",
                MemoryRepository.RUNNING, repository.tasks.get("prepare").getStatus());
    }

    @Test public void aDiskTheHostNoLongerOffersIsNotReset() throws Exception {
        setup();
        manager.script("host1", "writeback-backends", reply("Succeeded", null, null));
        manager.hostBus = bus(replies, manager);
        invokeHostOperation(manager, preparation());
        assertEquals(Collections.singletonList("MEMORY_BACKEND_PREPARATION_INVALID: CANDIDATE_NOT_FOUND"), manager.outcomes);
        assertTrue("nothing is reset", prepareCommands().isEmpty());
    }

    @Test public void aPreparationTheAgentRejectsIsAnInvalidPreparation() throws Exception {
        setup();
        scriptPreparation(reply("Failed", "WRITEBACK_CANDIDATE_NOT_UNIQUE", null));
        manager.hostBus = bus(replies, manager);
        invokeHostOperation(manager, preparation());
        assertEquals(Collections.singletonList("MEMORY_BACKEND_PREPARATION_INVALID: WRITEBACK_CANDIDATE_NOT_UNIQUE"),
                manager.outcomes);
    }

    @Test public void anUnreachableAgentIsNotAnInvalidPreparation() throws Exception {
        setup();
        MemoryAgentResponse[] unreachable = new MemoryAgentResponse[MemoryRepository.FAILURES_BEFORE_FAILED];
        for (int i = 0; i < unreachable.length; i++) {
            unreachable[i] = reply(null, "AGENT_UNREACHABLE", null);
            unreachable[i].setSuccess(false);
        }
        scriptPreparation(unreachable);
        manager.hostBus = bus(replies, manager);
        MemoryHostOperationMsg msg = preparation(); msg.setTimeout(TimeUnit.HOURS.toMillis(1));
        invokeHostOperation(manager, msg);
        assertEquals(Collections.singletonList("MEMORY_RESULT_UNKNOWN: PREPARATION_OUTCOME_UNCONFIRMED"), manager.outcomes);
        assertEquals("the unconfirmed operation remains the same running task",
                "host1", repository.runningPreparations.get("prepare"));
        assertEquals(MemoryRepository.RUNNING, repository.tasks.get("prepare").getStatus());
    }

    @Test public void aPreparationTheAgentCouldNotCompleteIsAFailedOperation() throws Exception {
        setup();
        scriptPreparation(reply("Failed", "BACKEND_MAINTENANCE_FAILED", null));
        manager.hostBus = bus(replies, manager);
        invokeHostOperation(manager, preparation());
        assertEquals(Collections.singletonList("Failed: BACKEND_MAINTENANCE_FAILED"), manager.outcomes);
    }

    @Test public void reenablingZramResumesOnlyDrainedHosts() throws Exception {
        setup();
        repository.drained.add("host1");
        manager.standardConfigurationChanged("cluster", ZramChange.REENABLED);
        assertEquals(Arrays.asList("host1:resume:active", "host2:configure:null"), repository.plans);
        repository.plans.clear();
        manager.standardConfigurationChanged("cluster", ZramChange.NONE);
        assertEquals(Arrays.asList("host1:configure:null", "host2:configure:null"), repository.plans);
    }

    @Test public void aConfigurationChangeAHostCouldNotPlanIsPlannedByTheNextScan() throws Exception {
        setup();
        repository.drained.add("host1");
        repository.failingPlans.add("host1");
        manager.standardConfigurationChanged("cluster", ZramChange.REENABLED);
        assertEquals(Collections.singletonList("host2:configure:null"), repository.plans);
        repository.failingPlans.clear(); repository.plans.clear();
        // A connected Host does not wait for a reconnect; the retry still resumes the drained Host.
        manager.planUnplanned();
        assertEquals(Collections.singletonList("host1:resume:active"), repository.plans);
        repository.plans.clear();
        manager.planUnplanned();
        assertTrue(repository.plans.isEmpty());
    }

    @Test public void aGlobalChangeIsPlannedAndRetriedLikeAnyOther() throws Exception {
        setup();
        repository.failingTargets = 1;
        manager.standardConfigurationChanged(null, ZramChange.NONE);
        assertTrue(repository.plans.isEmpty());
        manager.planUnplanned();
        assertEquals(Arrays.asList("host1:configure:null", "host2:configure:null"), repository.plans);
    }

    @Test public void aWaitingReenableOfTheResourceIsCarriedByItsNextChange() throws Exception {
        setup();
        repository.drained.add("host1");
        repository.failingTargets = 1;
        manager.standardConfigurationChanged("cluster", ZramChange.REENABLED);
        manager.standardConfigurationChanged("cluster", ZramChange.NONE);
        assertEquals(Arrays.asList("host1:resume:active", "host2:configure:null"), repository.plans);
    }

    @Test public void aReenableArrivingDuringAnotherPlanIsRetriedIfItsPlanFails() throws Exception {
        setup();
        repository.drained.add("host1");
        repository.afterNextPlan = () -> {
            repository.failingPlans.add("host1");
            manager.planConfiguration("host1", ZramChange.REENABLED);
            repository.failingPlans.clear();
        };

        manager.planConfiguration("host1", ZramChange.NONE);

        assertEquals(Collections.singletonList("host1:configure:null"), repository.plans);
        repository.plans.clear();
        manager.planUnplanned();
        assertEquals("the concurrent re-enable survives the earlier plan and resumes the drained Host",
                Collections.singletonList("host1:resume:active"), repository.plans);
    }

    @Test public void aLaterZramDisableKeepsTheDrainedHostDrained() throws Exception {
        setup();
        repository.drained.add("host1");
        repository.failingPlans.add("host1");
        manager.standardConfigurationChanged("cluster", ZramChange.REENABLED);
        repository.failingPlans.clear(); repository.plans.clear();
        repository.zramOff.add("host1");
        manager.planUnplanned();
        assertEquals(Collections.singletonList("host1:configure:null"), repository.plans);
    }

    @Test public void anExpiredOrRenewedLicenseIsPlannedAtTheNextScan() throws Exception {
        setup();
        manager.planLicenseChange(new LinkedHashSet<>(repository.connectedHosts()));
        assertEquals(Arrays.asList("host1:configure:null", "host2:configure:null"), repository.plans);
        repository.plans.clear(); repository.planLicenses.clear();
        licenseDeadline = 0;
        repository.disconnected.add("host2");
        manager.planLicenseChange(new LinkedHashSet<>(repository.connectedHosts()));
        assertEquals(Arrays.asList("host1:configure:null", "host2:configure:null"), repository.plans);
        repository.plans.clear();
        manager.planLicenseChange(new LinkedHashSet<>(repository.connectedHosts()));
        assertTrue(repository.plans.isEmpty());
        licenseDeadline = Long.MAX_VALUE;
        manager.planLicenseChange(new LinkedHashSet<>(repository.connectedHosts()));
        assertEquals(Arrays.asList("host1:configure:null", "host2:configure:null"), repository.plans);
    }

    @Test public void theFirstLicenseReadReplansAlreadyConnectedHostsWithItsCurrentValue() throws Exception {
        setup();
        licenseDeadline = 0;
        managedHosts("host1", "host2");
        repository.controls.put("host1", "paused");
        repository.controls.put("host2", "drained");
        manager.script("host1", "apply", reply("Succeeded", null, null));
        manager.script("host2", "apply", reply("Succeeded", null, null));

        manager.planLicenseChange(new LinkedHashSet<>(repository.connectedHosts()));

        assertEquals(Arrays.asList("host1:configure:null", "host2:configure:null"), repository.plans);
        assertEquals(Arrays.asList(MemoryRepository.License.MISSING, MemoryRepository.License.MISSING), repository.planLicenses);
        assertEquals(Arrays.asList("host1", "host2"), appliedHosts());
        assertEquals("startup planning preserves the operator's pause", "paused", repository.controls.get("host1"));
        assertEquals("startup planning preserves the operator's drain", "drained", repository.controls.get("host2"));
        manager.planLicenseChange(new LinkedHashSet<>(repository.connectedHosts()));
        assertEquals("an unchanged license does not replan again", 2, repository.plans.size());
    }

    @Test public void theFirstLicenseReadPlansOnlyConnectedHostsOwnedByThisNode() throws Exception {
        setup();
        managedHosts("host1");
        manager.planLicenseChange(new LinkedHashSet<>(repository.connectedHosts()));
        assertEquals(Collections.singletonList("host1:configure:null"), repository.plans);

        setup();
        managedHosts("host1", "host2");
        repository.disconnected.add("host2");
        manager.planLicenseChange(new LinkedHashSet<>(repository.connectedHosts()));
        assertEquals("a disconnected Host is not included in the initial reconciliation",
                Collections.singletonList("host1:configure:null"), repository.plans);
    }

    @Test public void aLicenseChangeIsPlannedAgainAfterTheHostListFails() throws Exception {
        setup();
        manager.planLicenseChange(new LinkedHashSet<>(repository.connectedHosts()));
        repository.plans.clear(); repository.planLicenses.clear();
        licenseDeadline = 0;
        repository.failingHostLists = 1;
        try {
            manager.planLicenseChange(new LinkedHashSet<>(repository.connectedHosts()));
            fail("the host list failure reaches the scan");
        } catch (RuntimeException expected) {
            assertTrue(repository.plans.isEmpty());
        }
        manager.planLicenseChange(new LinkedHashSet<>(repository.connectedHosts()));
        assertEquals(Arrays.asList("host1:configure:null", "host2:configure:null"), repository.plans);
    }

    @Test public void aLicenseThatCannotBeReadSkipsOnlyTheLicenseChangeOfTheScan() throws Exception {
        setup();
        inject(manager, "pluginRgty", licensedRegistry(() -> { throw new IllegalStateException("license unreadable"); }));
        Method tick = MemoryOptimizationManager.class.getDeclaredMethod("tick"); tick.setAccessible(true);
        tick.invoke(manager);
        assertEquals("the public state is still refreshed", Arrays.asList("host1", "host2"), repository.refreshed);
        assertTrue(repository.plans.isEmpty());
    }

    @Test public void anOperationSubmittedDuringAScanIsAnsweredByALaterScan() throws Exception {
        setup();
        MemoryHostOperationMsg msg = new MemoryHostOperationMsg();
        msg.setHostUuid("host1"); msg.setAction("resume"); msg.setAccountUuid("account"); msg.setUserUuid("user");
        msg.setTimeout(7200000L);
        manager.hostBus = bus(replies, manager);
        invokeHostOperation(manager, msg);
        Field field = MemoryOptimizationManager.class.getDeclaredField("waiters"); field.setAccessible(true);
        @SuppressWarnings("unchecked") Map<String, Object> waiters = (Map<String, Object>) field.get(manager);
        Class<?> type = waiters.values().iterator().next().getClass();
        java.lang.reflect.Constructor<?> make = type.getDeclaredConstructor(String.class, long.class, Consumer.class, String.class);
        make.setAccessible(true);
        List<String> later = new ArrayList<>();
        // Another operation of the node is planned and starts waiting after this scan read the tasks.
        repository.afterTaskRead = () -> {
            repository.afterTaskRead = () -> { };
            String task = repository.plan("host2", "paused", "pause", "user",
                    MemoryRepository.License.VALID, MemoryRepository.Origin.OPERATOR).task;
            try {
                waiters.put(task, make.newInstance("host2", System.currentTimeMillis() + TimeUnit.HOURS.toMillis(1),
                        (Consumer<String>) later::add, null));
            } catch (ReflectiveOperationException e) { throw new RuntimeException(e); }
        };
        completeWaiters();
        assertTrue("its task was not read by this scan; it is not missing", later.isEmpty());
        assertEquals("both operations still wait for their Hosts", 2, waiters.size());
    }

    @Test public void anExpiredWaiterIsAnsweredWhileItsStatusCannotBeRead() throws Exception {
        setup();
        MemoryHostOperationMsg msg = new MemoryHostOperationMsg();
        msg.setHostUuid("host1"); msg.setAction("resume"); msg.setAccountUuid("account"); msg.setUserUuid("user");
        msg.setTimeout(7200000L);
        manager.hostBus = bus(replies, manager);
        invokeHostOperation(manager, msg);
        assertTrue(manager.outcomes.isEmpty());
        repository.failingTaskReads = true;
        Method complete = MemoryOptimizationManager.class.getDeclaredMethod("completeWaiters");
        complete.setAccessible(true);
        complete.invoke(manager);
        assertTrue("a waiter before its deadline keeps waiting", manager.outcomes.isEmpty());
        Field waiters = MemoryOptimizationManager.class.getDeclaredField("waiters"); waiters.setAccessible(true);
        for (Object waiter : ((Map<?, ?>) waiters.get(manager)).values()) {
            Field deadline = waiter.getClass().getDeclaredField("deadline"); deadline.setAccessible(true);
            deadline.setLong(waiter, 0);
        }
        complete.invoke(manager);
        complete.invoke(manager);
        assertEquals(Collections.singletonList("MEMORY_RESULT_UNKNOWN: OPERATION_STATUS_UNREADABLE"), manager.outcomes);
        assertTrue(((Map<?, ?>) waiters.get(manager)).isEmpty());
    }

    @Test public void aHostOutsideTheClusterIsRejectedBeforeAnyPlan() throws Exception {
        setup();
        MemoryClusterOperationMsg msg = cluster("pause"); msg.setHostUuid("elsewhere");
        try {
            invoke(manager, msg);
            fail("a Host outside the Cluster must be rejected");
        } catch (java.lang.reflect.InvocationTargetException e) {
            assertEquals("MEMORY_INVALID_REQUEST", ((MemoryOperationException) e.getCause()).getCode());
        }
        assertTrue(repository.plans.isEmpty());
    }

    private static MemoryAgentResponse swapDisks(String host) {
        MemoryAgentResponse response = reply("Succeeded", null, null);
        response.hostUuid = host;
        response.state.put("hostUuid", host); response.state.put("status", "NOT_CONFIGURED");
        response.state.put("preparationReasons", Collections.emptyList());
        response.state.put("candidates", Collections.emptyList());
        return response;
    }

    private APIGetMemorySwapDisksReply querySwapDisks(String cluster, List<String> hosts) throws Exception {
        APIGetMemorySwapDisksMsg msg = new APIGetMemorySwapDisksMsg();
        msg.setClusterUuid(cluster); msg.setHostUuids(hosts); msg.setTimeout(TimeUnit.MINUTES.toMillis(5));
        Method method = MemoryOptimizationManager.class.getDeclaredMethod("swapDisks", APIGetMemorySwapDisksMsg.class);
        method.setAccessible(true); method.invoke(manager, msg);
        return replies.isEmpty() ? null : (APIGetMemorySwapDisksReply) replies.get(0);
    }

    @Test public void aClusterSwapDiskQueryReportsAMigrationBeforeTheAgentTakesItsHold() throws Exception {
        setup();
        repository.heldSwapHosts.add("host1");
        MemoryAgentResponse first = swapDisks("host1");
        first.state.put("preparationReasons", Collections.singletonList("SWAP_DISK_ALREADY_CONFIGURED"));
        manager.script("host1", "swap-disks", first);
        manager.script("host2", "swap-disks", swapDisks("host2"));

        List<MemorySwapDiskInventory> disks = querySwapDisks("cluster", null).getInventories();
        assertEquals(Arrays.asList("SWAP_DISK_MIGRATION_HELD", "SWAP_DISK_ALREADY_CONFIGURED"),
                disks.get(0).getPreparationReasons());
        assertTrue(disks.get(1).getPreparationReasons().isEmpty());
    }

    @Test public void aClusterSwapDiskQueryAnswersForEachHostEvenWhenOneFails() throws Exception {
        setup();
        manager.script("host1", "swap-disks", swapDisks("host1"));
        MemoryAgentResponse unreachable = reply(null, "AGENT_UNREACHABLE", null); unreachable.setSuccess(false);
        manager.script("host2", "swap-disks", unreachable);
        APIGetMemorySwapDisksReply reply = querySwapDisks("cluster", null);

        assertTrue(reply.isSuccess());
        assertEquals(1, reply.getInventories().size());
        assertEquals("host1", reply.getInventories().get(0).getHostUuid());
        assertEquals("NotConfigured", reply.getInventories().get(0).getStatus());
        assertEquals(Collections.singleton("host2"), reply.getHostErrors().keySet());
        ErrorCode error = reply.getHostErrors().get("host2");
        assertEquals("MEMORY_BACKEND_QUERY_UNAVAILABLE", error.getCode());
        assertTrue(error.getDetails(), error.getDetails().contains("AGENT_UNREACHABLE"));
        assertEquals("each Host is asked as GetHostMemorySwapDisks asks it", Arrays.asList("host1", "host2"),
                manager.commands.stream().map(c -> c.get("hostUuid")).collect(java.util.stream.Collectors.toList()));
        assertFalse("a query, not a preparation", manager.commands.stream().anyMatch(c -> c.containsKey("action")));
    }

    @Test public void listedHostsAreQueriedTenAtATimeAndAnsweredInHostOrder() throws Exception {
        setup();
        List<String> hosts = new ArrayList<>();
        for (int i = 11; i >= 0; i--) {
            hosts.add(String.format("host%02d", i));
        }
        hosts.add("host05");
        assertNull("no reply before every Host answered", querySwapDisks(null, hosts));
        assertEquals("a Host that does not answer holds up only its own slot", 10, manager.held.size());
        // A Host whose Agent could not observe its disks is an error of that Host only.
        manager.held.poll().accept(reply("Failed", "SWAP_DISK_OBSERVATION_FAILED", null));
        while (!manager.held.isEmpty()) {
            Map<String, Object> command = manager.commands.get(manager.commands.size() - manager.held.size());
            manager.held.poll().accept(swapDisks((String) command.get("hostUuid")));
        }
        assertEquals("each listed Host once", 12, manager.commands.size());
        APIGetMemorySwapDisksReply reply = (APIGetMemorySwapDisksReply) replies.get(0);
        assertEquals(Collections.singleton("host00"), reply.getHostErrors().keySet());
        assertTrue(reply.getHostErrors().get("host00").getDetails().contains("SWAP_DISK_OBSERVATION_FAILED"));
        List<String> answered = reply.getInventories().stream().map(MemorySwapDiskInventory::getHostUuid)
                .collect(java.util.stream.Collectors.toList());
        assertEquals(new ArrayList<>(new TreeSet<>(hosts)).subList(1, 12), answered);
    }

    @Test public void aSwapDiskQueryNeedsEitherAClusterOrKvmHosts() throws Exception {
        setup();
        for (List<Object> scope : Arrays.asList(Arrays.<Object>asList(null, null),
                Arrays.<Object>asList("cluster", Collections.singletonList("host1")),
                Arrays.<Object>asList(null, Collections.emptyList()))) {
            try {
                querySwapDisks((String) scope.get(0), (List<String>) scope.get(1));
                fail("either clusterUuid or a non-empty hostUuids must be given");
            } catch (java.lang.reflect.InvocationTargetException e) {
                assertEquals("MEMORY_INVALID_REQUEST", ((MemoryOperationException) e.getCause()).getCode());
            }
        }
        try {
            querySwapDisks(null, Arrays.asList("host1", "vmware"));
            fail("a Host that is not KVM must be rejected");
        } catch (java.lang.reflect.InvocationTargetException e) {
            assertEquals("MEMORY_INVALID_SCOPE", ((MemoryOperationException) e.getCause()).getCode());
        }
        assertTrue("nothing is asked of a Host", manager.commands.isEmpty());
        assertTrue(replies.isEmpty());
    }

    @Test public void hostsThatHaveNotAnsweredBeforeTheApiTimeoutAreReportedNotWaitedFor() throws Exception {
        setup();
        List<String> hosts = new ArrayList<>();
        for (int i = 0; i < 12; i++) {
            hosts.add(String.format("host%02d", i));
        }
        assertNull(querySwapDisks(null, hosts));
        assertEquals(1, manager.laterSeconds.size());
        assertTrue("the reply is due a margin before the 5 minute API timeout: " + manager.laterSeconds,
                manager.laterSeconds.get(0) >= 268 && manager.laterSeconds.get(0) <= 270);
        manager.held.poll().accept(swapDisks("host00"));
        manager.held.poll().accept(swapDisks("host01"));
        assertEquals(12, manager.commands.size());
        manager.deferred.poll().run();

        APIGetMemorySwapDisksReply reply = (APIGetMemorySwapDisksReply) replies.get(0);
        assertEquals(Arrays.asList("host00", "host01"), reply.getInventories().stream()
                .map(MemorySwapDiskInventory::getHostUuid).collect(java.util.stream.Collectors.toList()));
        assertEquals(new ArrayList<>(hosts.subList(2, 12)), new ArrayList<>(reply.getHostErrors().keySet()));
        ErrorCode late = reply.getHostErrors().get("host05");
        assertEquals("MEMORY_BACKEND_QUERY_UNAVAILABLE", late.getCode());
        assertTrue(late.getDetails(), late.getDetails().contains("did not answer before the API timeout"));
        // Late answers neither reply again nor start Hosts that were not asked.
        while (!manager.held.isEmpty()) {
            manager.held.poll().accept(reply("Failed", "LATE", null));
        }
        assertEquals(1, replies.size());
        assertEquals(12, manager.commands.size());
    }

    @Test public void aHostWhoseAnswerCannotBeReadDoesNotHoldTheReply() throws Exception {
        setup();
        manager.script("host1", "swap-disks", swapDisks("host1"));
        // An answer for another Host fails the identity check; the callback still lets the query go on.
        manager.script("host2", "swap-disks", swapDisks("elsewhere"));
        APIGetMemorySwapDisksReply reply = querySwapDisks("cluster", null);
        assertEquals(1, reply.getInventories().size());
        assertEquals(Collections.singleton("host2"), reply.getHostErrors().keySet());
    }

    private static void invokeHostOperation(MemoryOptimizationManager manager, MemoryHostOperationMsg msg) throws Exception {
        Method method = MemoryOptimizationManager.class.getDeclaredMethod("hostOperation", MemoryHostOperationMsg.class);
        method.setAccessible(true); method.invoke(manager, msg);
    }

    private static PluginRegistry licensedRegistry(java.util.function.LongSupplier deadline) {
        MemoryLicenseExtensionPoint license = deadline::getAsLong;
        return (PluginRegistry) Proxy.newProxyInstance(PluginRegistry.class.getClassLoader(), new Class<?>[]{PluginRegistry.class},
                (proxy, method, args) -> "getExtensionList".equals(method.getName()) && args != null && args.length == 1
                        && args[0] == MemoryLicenseExtensionPoint.class
                        ? Collections.singletonList(license) : Collections.emptyList());
    }

    private void managedHosts(String... hosts) throws Exception {
        Set<String> managed = new HashSet<>(Arrays.asList(hosts));
        inject(manager, "destMaker", Proxy.newProxyInstance(ResourceDestinationMaker.class.getClassLoader(),
                new Class<?>[]{ResourceDestinationMaker.class}, (proxy, method, args) ->
                        "isManagedByUs".equals(method.getName()) && args != null && args.length == 1
                                && managed.contains(args[0])));
    }

    /** Delivers each Host step to the manager, as the Host owner's service, and its reply to the sender. */
    private static CloudBus bus(List<MessageReply> replies, MemoryOptimizationManager manager) {
        Map<Message, CloudBusCallBack> pending = new IdentityHashMap<>();
        CloudBus bus = (CloudBus) Proxy.newProxyInstance(CloudBus.class.getClassLoader(), new Class<?>[]{CloudBus.class},
                (proxy, method, args) -> {
                    if ("send".equals(method.getName()) && args.length == 2 && args[0] instanceof MemoryHostOperationMsg) {
                        pending.put((Message) args[0], (CloudBusCallBack) args[1]);
                        ((Manager) manager).hostTimeouts.add(((MemoryHostOperationMsg) args[0]).getTimeout());
                        try {
                            invokeHostOperation(manager, (MemoryHostOperationMsg) args[0]);
                        } catch (java.lang.reflect.InvocationTargetException e) {
                            // As @MessageSafe on handleMessage does: a rejection is replied with its business error.
                            if (!(e.getCause() instanceof MemoryOperationException)) {
                                throw e.getCause();
                            }
                            MemoryOperationException rejected = (MemoryOperationException) e.getCause();
                            ErrorCode error = new ErrorCode(); error.setCode(rejected.getCode()); error.setDetails(rejected.getErrorCode().getDetails());
                            MessageReply reply = new MessageReply(); reply.setError(error);
                            CloudBusCallBack callback = pending.remove(args[0]);
                            if (callback != null) {
                                callback.run(reply);
                            }
                        }
                    } else if ("reply".equals(method.getName()) || "replyErrorByMessageType".equals(method.getName())) {
                        MessageReply reply = args[1] instanceof MessageReply ? (MessageReply) args[1] : new MessageReply();
                        if (args[1] instanceof ErrorCode) {
                            reply.setError((ErrorCode) args[1]);
                        }
                        CloudBusCallBack callback = pending.remove(args[0]);
                        if (callback != null) {
                            callback.run(reply);
                        } else {
                            replies.add(reply);
                        }
                    }
                    return method.getReturnType() == boolean.class ? false : null;
                });
        ((Manager) manager).hostBus = bus;
        return bus;
    }

    private static ThreadFacade synchronousThreads() {
        return (ThreadFacade) Proxy.newProxyInstance(ThreadFacade.class.getClassLoader(), new Class<?>[]{ThreadFacade.class},
                (proxy, method, args) -> {
                    if ("submitTimeoutTask".equals(method.getName())) {
                        ((Runnable) args[0]).run();
                    }
                    return null;
                });
    }

    private static ThreadFacade periodicThreads(AtomicReference<CancelablePeriodicTask> periodic) {
        return (ThreadFacade) Proxy.newProxyInstance(ThreadFacade.class.getClassLoader(), new Class<?>[]{ThreadFacade.class},
                (proxy, method, args) -> {
                    if ("submitCancelablePeriodicTask".equals(method.getName())) {
                        periodic.set((CancelablePeriodicTask) args[0]);
                    }
                    return null;
                });
    }

    private static void invoke(MemoryOptimizationManager manager, MemoryClusterOperationMsg msg) throws Exception {
        Method method = MemoryOptimizationManager.class.getDeclaredMethod("clusterOperation", MemoryClusterOperationMsg.class);
        method.setAccessible(true); method.invoke(manager, msg);
    }

    private static void inject(Object target, String name, Object value) throws Exception {
        Field field = MemoryOptimizationManager.class.getDeclaredField(name); field.setAccessible(true); field.set(target, value);
    }
}
