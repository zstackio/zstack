package org.zstack.kvm.memory;

import org.junit.AfterClass;
import org.junit.BeforeClass;
import org.junit.Test;
import org.zstack.core.Platform;
import org.zstack.core.cloudbus.CloudBus;
import org.zstack.core.cloudbus.CloudBusCallBack;
import org.zstack.core.cloudbus.ResourceDestinationMaker;
import org.zstack.core.componentloader.ComponentLoader;
import org.zstack.core.componentloader.PluginRegistry;
import org.zstack.core.errorcode.ErrorFacade;
import org.zstack.core.errorcode.ErrorFacadeImpl;
import org.zstack.header.errorcode.ErrorCode;
import org.zstack.kvm.KVMHostAsyncHttpCallMsg;
import org.zstack.kvm.KVMHostAsyncHttpCallReply;

import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.function.BiConsumer;
import java.util.function.Consumer;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import static org.junit.Assert.*;

/** Exercises the actual read-only Manager handler and its captured CloudBus callback. */
public class MemoryWritebackManagerCallbackTest {
    private static final String HOST = "093d46206e694835b4a218449eb1bc7c";
    private static Object previousLoader;
    private static boolean loaderReplaced;
    private static Object exceptionSafe;
    private static Object previousExceptionSafeErrors;

    @BeforeClass
    public static void initializeErrorCodeFixture() throws Exception {
        Path root = Paths.get(System.getProperty("user.dir")).toAbsolutePath();
        while (root != null && !Files.isRegularFile(root.resolve("conf/errorCodes/memory.xml"))) {
            root = root.getParent();
        }
        assertNotNull("product root with memory error metadata not found", root);
        ErrorFacadeImpl errorFacade = new ErrorFacadeImpl();
        javax.xml.bind.JAXBContext context = javax.xml.bind.JAXBContext.newInstance(
                "org.zstack.core.errorcode.schema");
        Object metadata = context.createUnmarshaller().unmarshal(root.resolve("conf/errorCodes/memory.xml").toFile());
        Method register = ErrorFacadeImpl.class.getDeclaredMethod("createErrorCode",
                org.zstack.core.errorcode.schema.Error.class, String.class);
        register.setAccessible(true);
        register.invoke(errorFacade, metadata, root.resolve("conf/errorCodes/memory.xml").toString());
        assertNotNull(errorFacade.instantiateErrorCode("MEMORY_ERROR.11009", "probe"));
        Field loaderField = Platform.class.getDeclaredField("loader");
        loaderField.setAccessible(true);
        previousLoader = loaderField.get(null);
        ComponentLoader loader = (ComponentLoader) Proxy.newProxyInstance(
                ComponentLoader.class.getClassLoader(), new Class<?>[]{ComponentLoader.class},
                (proxy, method, args) -> "getComponent".equals(method.getName()) && args != null
                        && args.length == 1 && args[0] == ErrorFacade.class ? errorFacade : null);
        loaderField.set(null, loader);
        loaderReplaced = true;
        // @ExceptionSafe turns an exception into an internal error value through the platform ErrorFacade.
        exceptionSafe = Class.forName("org.zstack.core.aspect.ExceptionSafeAspect").getMethod("aspectOf").invoke(null);
        Field errors = exceptionSafe.getClass().getDeclaredField("errf");
        errors.setAccessible(true);
        previousExceptionSafeErrors = errors.get(exceptionSafe);
        errors.set(exceptionSafe, Proxy.newProxyInstance(ErrorFacade.class.getClassLoader(), new Class<?>[]{ErrorFacade.class},
                (proxy, method, args) -> {
                    if (!"throwableToInternalError".equals(method.getName())) { return null; }
                    ErrorCode internal = new ErrorCode(); internal.setCode("SYS.1006"); internal.setDetails(String.valueOf(args[0]));
                    return internal;
                }));
    }

    @AfterClass
    public static void restoreErrorCodeFixture() throws Exception {
        if (exceptionSafe != null) {
            Field errors = exceptionSafe.getClass().getDeclaredField("errf");
            errors.setAccessible(true);
            errors.set(exceptionSafe, previousExceptionSafeErrors);
        }
        if (loaderReplaced) {
            Field loaderField = Platform.class.getDeclaredField("loader");
            loaderField.setAccessible(true);
            loaderField.set(null, previousLoader);
        }
    }

    @Test
    public void managerCallbackProjectsValidInventoryWithoutDispatchingAWrite() throws Exception {
        Capture capture = new Capture();
        invokeWriteback(manager(capture));
        assertEquals(1, capture.sends.get());
        assertEquals("/memory/optimization/writeback-backends", capture.request.get().getPath());
        Map<String, Object> state = new LinkedHashMap<>();
        state.put("hostUuid", HOST);
        state.put("status", "AVAILABLE");
        state.put("candidates", new java.util.ArrayList<>());
        capture.callback.get().run(agentReply(HOST, state));

        assertEquals(0, capture.errors.get());
        assertEquals(1, capture.replies.get());
        assertNotNull(capture.reply.get());
        assertEquals(HOST, capture.reply.get().getInventory().getHostUuid());
        assertNotNull(capture.reply.get().getInventory().getCandidates());
        assertTrue(capture.reply.get().getInventory().getCandidates().isEmpty());
        assertEquals("read callback must not dispatch another operation", 1, capture.sends.get());
    }

    @Test
    public void managerCallbackReturnsErrorForMissingForeignAndMalformedAgentInventory() throws Exception {
        for (int mode = 0; mode < 3; mode++) {
            Capture capture = new Capture();
            invokeWriteback(manager(capture));
            Map<String, Object> state = new LinkedHashMap<>();
            state.put("hostUuid", mode == 1 ? "foreign-host" : HOST);
            state.put("status", "AVAILABLE");
            if (mode == 2) {
                // Malformed but still valid JSON reaches the manager callback and inventory decoder.
                state.put("candidates", "not-a-list");
            }
            capture.callback.get().run(agentReply(mode == 0 ? null : HOST, state));
            assertEquals("invalid/missing inventory must return one API error", 1, capture.errors.get());
            assertNotNull(capture.error.get());
            assertEquals("MEMORY_BACKEND_QUERY_UNAVAILABLE", capture.error.get().getCode());
            assertEquals(0, capture.replies.get());
            assertNull(capture.reply.get());
            assertEquals(1, capture.sends.get());
            assertEquals("/memory/optimization/writeback-backends", capture.request.get().getPath());
        }
    }

    @Test
    public void backendPreparationReusesItsPersistentTaskUuidForAgentReceiptIdentity() throws Exception {
        Capture capture = new Capture();
        MemoryOptimizationManager manager = manager(capture);
        String candidateId = "candidate:" + String.join("", Collections.nCopies(64, "a"));
        String taskUuid = "11111111111111111111111111111111";
        AtomicReference<Map<String, Object>> prepared = new AtomicReference<>();
        Method method = MemoryOptimizationManager.class.getDeclaredMethod("preparationCommand", String.class,
                long.class, String.class, String.class, Consumer.class, BiConsumer.class);
        method.setAccessible(true);
        for (int attempt = 0; attempt < 2; attempt++) {
            method.invoke(manager, HOST, 7L, candidateId, taskUuid, (Consumer<String>) outcome -> fail(outcome),
                    (BiConsumer<Map<String, Object>, Long>) (command, capacity) -> prepared.set(command));
            assertEquals("/memory/optimization/writeback-backends", capture.request.get().getPath());
            Map<String, Object> candidate = new LinkedHashMap<>();
            candidate.put("identity", candidateId); candidate.put("state", "NEEDS_OFFLINE_PREPARATION");
            candidate.put("capacityBytes", 8192L);
            Map<String, Object> inventory = new LinkedHashMap<>();
            inventory.put("hostUuid", HOST); inventory.put("status", "AVAILABLE");
            inventory.put("bootId", "boot-1"); inventory.put("poolGeneration", "none");
            inventory.put("preparationReasons", Collections.emptyList());
            inventory.put("candidates", Collections.singletonList(candidate));
            capture.callback.get().run(agentReply(HOST, inventory));
            assertNotNull(prepared.get());
            assertEquals(taskUuid, prepared.get().get("operationUuid"));
        }
        String requestId = "backend-7-" + taskUuid.substring(0, 16);
        assertEquals("the same durable task replays the same Agent receipt", requestId,
                "backend-7-" + prepared.get().get("operationUuid").toString().substring(0, 16));
    }

    @Test
    public void interruptedPreparationClaimsOnlyTheMatchingAppliedReceiptForTheCurrentDisk() {
        MemoryTaskVO task = preparationTask("11111111111111111111111111111111", 7L);
        String candidate = "candidate:" + String.join("", Collections.nCopies(64, "a"));
        MemoryAgentResponse response = preparationReceipt(task, "APPLIED", HOST, candidate);

        assertEquals("success", MemoryOptimizationManager.interruptedPreparationOutcome(task, HOST, response));
    }

    @Test
    public void interruptedPreparationDoesNotClaimAnOlderAppliedReceiptForTheSameDisk() {
        MemoryTaskVO task = preparationTask("11111111111111111111111111111111", 7L);
        MemoryAgentResponse response = preparationReceipt(task, "APPLIED", HOST, "candidate:" + String.join("", Collections.nCopies(64, "a")));
        ((Map<String, Object>) response.state.get("maintenance")).put("request_id", "backend-6-" + task.getUuid().substring(0, 16));

        assertEquals("MEMORY_RESULT_UNKNOWN: PREPARATION_RECEIPT_MISMATCH",
                MemoryOptimizationManager.interruptedPreparationOutcome(task, HOST, response));
    }

    @Test
    public void aLostPrepareReplyStaysRunningUntilTheSameTasksAppliedReceiptIsRead() throws Exception {
        Capture capture = new Capture();
        MemoryOptimizationManager manager = manager(capture);
        String taskUuid = "11111111111111111111111111111111";
        String candidateId = "candidate:" + String.join("", Collections.nCopies(64, "a"));
        MemoryTaskVO task = preparationTask(taskUuid, 7L);
        AtomicReference<String> outcome = new AtomicReference<>();
        CountDownLatch outcomeReady = new CountDownLatch(1);
        CountDownLatch taskFinished = new CountDownLatch(1);
        AtomicReference<String> taskStatus = new AtomicReference<>();
        MemoryRepository repository = new MemoryRepository() {
            @Override public Planned plan(String host, String control, String action, String actor, License license, Origin origin) {
                return new Planned(7L, null);
            }
            @Override public String startTask(String host, String action, String actor, long generation) {
                taskStatus.set(MemoryRepository.RUNNING); return taskUuid;
            }
            @Override public void finishTask(String uuid, String status, String reason) {
                taskStatus.set(status); taskFinished.countDown();
            }
            @Override public java.util.List<String> hostsWithState() { return Collections.singletonList(HOST); }
            @Override public Map<String, String> runningTasks(java.util.Collection<String> hosts, String action) {
                return MemoryRepository.RUNNING.equals(taskStatus.get())
                        ? Collections.singletonMap(taskUuid, HOST) : Collections.emptyMap();
            }
            @Override public Map<String, MemoryTaskVO> tasks(java.util.Collection<String> uuids) {
                return Collections.singletonMap(taskUuid, task);
            }
            @Override public void recordPreparedBackend(String host, String resource, long capacity) {
                assertEquals(String.join("", Collections.nCopies(32, "f")), resource);
                assertEquals(8192L, capacity);
            }
            @Override public boolean isDrained(String host) { return false; }
            @Override public boolean wantsZram(String host) { return false; }
        };
        set(manager, "repository", repository);
        set(manager, "pluginRgty", Proxy.newProxyInstance(PluginRegistry.class.getClassLoader(),
                new Class<?>[]{PluginRegistry.class}, (proxy, method, args) -> "getExtensionList".equals(method.getName())
                        ? Collections.singletonList((MemoryLicenseExtensionPoint) () -> System.currentTimeMillis() + 60_000L)
                        : null));
        set(manager, "destMaker", Proxy.newProxyInstance(ResourceDestinationMaker.class.getClassLoader(),
                new Class<?>[]{ResourceDestinationMaker.class}, (proxy, method, args) ->
                        "isManagedByUs".equals(method.getName()) ? true : null));

        Method prepare = MemoryOptimizationManager.class.getDeclaredMethod("prepareBackend", String.class, String.class,
                String.class, long.class, Consumer.class);
        prepare.setAccessible(true);
        prepare.invoke(manager, HOST, candidateId, "account:user", System.currentTimeMillis() - 1L,
                (Consumer<String>) value -> { outcome.set(value); outcomeReady.countDown(); });

        Map<String, Object> preflight = new LinkedHashMap<>();
        preflight.put("hostUuid", HOST); preflight.put("status", "AVAILABLE");
        String poolGeneration = String.join("", Collections.nCopies(64, "b"));
        preflight.put("bootId", "boot-1"); preflight.put("poolGeneration", poolGeneration);
        preflight.put("preparationReasons", Collections.emptyList());
        Map<String, Object> unprepared = new LinkedHashMap<>();
        unprepared.put("identity", candidateId); unprepared.put("state", "NEEDS_OFFLINE_PREPARATION");
        unprepared.put("capacityBytes", 8192L); preflight.put("candidates", Collections.singletonList(unprepared));
        capture.nextSend = new CountDownLatch(1);
        capture.callback.get().run(agentReply(HOST, preflight));
        assertTrue("the prepare request was dispatched", capture.awaitNextSend());
        Map<?, ?> prepareCommand = org.zstack.utils.gson.JSONObjectUtil.toObject(
                capture.request.get().getCommand(), Map.class);
        assertEquals("prepare", prepareCommand.get("action"));

        // The request was dispatched, but its reply did not arrive before the operation deadline.
        capture.nextSend = new CountDownLatch(1);
        capture.callback.get().run(agentReply(HOST, Collections.emptyMap()));
        assertTrue("the caller gets the unknown outcome", outcomeReady.await(5, TimeUnit.SECONDS));
        assertEquals("MEMORY_RESULT_UNKNOWN: PREPARATION_OUTCOME_UNCONFIRMED", outcome.get());
        assertEquals("a lost reply is not a completed failure", MemoryRepository.RUNNING, taskStatus.get());

        try {
            prepare.invoke(manager, HOST, candidateId, "account:user", System.currentTimeMillis() + 60_000L,
                    (Consumer<String>) ignored -> fail("a second prepare must not replace the unconfirmed task"));
            fail("an unconfirmed preparation must reserve the Host against duplicate writes");
        } catch (java.lang.reflect.InvocationTargetException e) {
            assertEquals("MEMORY_HOST_BUSY", ((MemoryOperationException) e.getCause()).getCode());
        }
        assertEquals("the duplicate request was rejected before another Agent call", 2, capture.sends.get());

        // The next ownership scan performs only a read; the exact durable Agent receipt completes the task.
        capture.nextSend = new CountDownLatch(1);
        manager.finishInterruptedPreparations();
        assertTrue("recovery reads the receipt without dispatching another write", capture.awaitNextSend());
        capture.callback.get().run(agentReply(HOST, preparationReceipt(task, "APPLIED", HOST, candidateId).state));
        assertTrue("the same task is recorded after APPLIED is confirmed", taskFinished.await(5, TimeUnit.SECONDS));
        assertEquals(MemoryRepository.SUCCEEDED, taskStatus.get());
    }

    @Test
    public void interruptedPreparationWaitsOnlyOnAProvenInProgressReceipt() {
        MemoryTaskVO task = preparationTask("11111111111111111111111111111111", 7L);
        String candidate = "candidate:" + String.join("", Collections.nCopies(64, "a"));
        MemoryAgentResponse response = preparationReceipt(task, "AWAITING_SERVICE_READBACK", HOST, candidate);

        assertNull(MemoryOptimizationManager.interruptedPreparationOutcome(task, HOST, response));
        ((Map<String, Object>) response.state.get("maintenance")).put("host_boot_id", "other-boot");
        assertEquals("MEMORY_RESULT_UNKNOWN: PREPARATION_RECEIPT_IDENTITY_UNPROVEN",
                MemoryOptimizationManager.interruptedPreparationOutcome(task, HOST, response));
        ((Map<String, Object>) response.state.get("maintenance")).put("host_boot_id", "boot-1");
        ((Map<String, Object>) response.state.get("maintenance")).remove("pool_generation");
        assertEquals("MEMORY_RESULT_UNKNOWN: PREPARATION_RECEIPT_IDENTITY_UNPROVEN",
                MemoryOptimizationManager.interruptedPreparationOutcome(task, HOST, response));
    }

    private static MemoryTaskVO preparationTask(String uuid, long generation) {
        MemoryTaskVO task = new MemoryTaskVO();
        task.setUuid(uuid); task.setHostUuid(HOST); task.setDesiredRevision(generation); task.setActorUuid("account:user");
        return task;
    }

    private static MemoryAgentResponse preparationReceipt(MemoryTaskVO task, String stage, String host, String candidateId) {
        String resource = String.join("", Collections.nCopies(32, "f"));
        Map<String, Object> target = new LinkedHashMap<>();
        target.put("canonical_device", "/dev/vdb"); target.put("capacity_bytes", 8192L);
        Map<String, Object> receipt = new LinkedHashMap<>();
        receipt.put("stage", stage);
        receipt.put("request_id", "backend-" + task.getDesiredRevision() + "-" + task.getUuid().substring(0, 16));
        String poolGeneration = String.join("", Collections.nCopies(64, "b"));
        receipt.put("host_boot_id", "boot-1"); receipt.put("pool_generation", poolGeneration);
        receipt.put("candidate_id", candidateId); receipt.put("target_identity", target);
        receipt.put("backend_resource_uuid", resource);
        Map<String, Object> candidate = new LinkedHashMap<>();
        // The prepared inventory may replace the original candidate: ID with the service's fingerprint.
        candidate.put("identity", "prepared-fingerprint"); candidate.put("resourceUuid", resource);
        candidate.put("device", "/dev/vdb"); candidate.put("path", "/dev/vdb");
        candidate.put("capacityBytes", 8192L); candidate.put("state", "ACTIVE");
        Map<String, Object> state = new LinkedHashMap<>();
        state.put("hostUuid", host); state.put("bootId", "boot-1"); state.put("status", "AVAILABLE");
        state.put("poolGeneration", poolGeneration);
        state.put("candidates", Collections.singletonList(candidate)); state.put("maintenance", receipt);
        MemoryAgentResponse response = new MemoryAgentResponse();
        response.hostUuid = host; response.state = state; response.setSuccess(true);
        return response;
    }

    @Test
    public void summaryNamesAPartialMonitoringAnswerAndKeepsItsSamples() throws Exception {
        // A recovered query answers without the reason again.
        for (String reason : new String[]{"MONITORING_QUERY_PARTIAL", null}) {
            Capture capture = new Capture();
            MemoryOptimizationManager manager = manager(capture);
            monitoring(manager, now -> new MemoryHostSavingsSamples(
                    java.util.Collections.singletonMap(HOST, savings(now)), reason));
            invokeSummary(manager);
            assertEquals(0, capture.errors.get());
            MemorySummaryInventory summary = capture.summary.get().getSummary();
            assertEquals(reason, summary.getReason());
            assertEquals(Long.valueOf(4096L), summary.getTotalSavedEstimateBytes());
            assertEquals(1, summary.getCoveredHosts());
        }
    }

    @Test
    public void summaryFailsWhenNoMonitoringNodeAnswers() throws Exception {
        Capture capture = new Capture();
        MemoryOptimizationManager manager = manager(capture);
        monitoring(manager, now -> {
            throw new MemoryOperationException("MEMORY_MONITORING_QUERY_UNAVAILABLE", "No management node answered the memory monitoring query");
        });
        try {
            invokeSummary(manager);
            fail("a summary without monitoring answers must fail");
        } catch (java.lang.reflect.InvocationTargetException e) {
            // handleMessage is @MessageSafe: the business error reaches the caller with its code.
            assertEquals("MEMORY_MONITORING_QUERY_UNAVAILABLE", ((MemoryOperationException) e.getCause()).getCode());
        }
        assertNull("cached Agent metrics are not a fallback", capture.summary.get());
    }

    private static Map<String, Object> savings(long now) {
        Map<String, Object> savings = new LinkedHashMap<>();
        savings.put("ksmOrdinaryBytes", 1024L); savings.put("ksmZeroBytes", 0L); savings.put("ksmTotalBytes", 1024L);
        savings.put("zramBytes", 3072L); savings.put("zramNormalBytes", 3072L); savings.put("zramWritebackBytes", 0L);
        savings.put("totalSavedEstimateBytes", 4096L); savings.put("formulaVersion", "mechanism-estimate-v1");
        savings.put("sampleTime", now); savings.put("quality", "Fresh");
        return savings;
    }

    private static void monitoring(MemoryOptimizationManager manager,
                                   java.util.function.LongFunction<MemoryHostSavingsSamples> answer) throws Exception {
        MemoryMetricsExtensionPoint metrics = new MemoryMetricsExtensionPoint() {
            @Override public MemoryHostSavingsSamples hostSavings(java.util.List<String> hosts, long now, long ttl) {
                return answer.apply(now);
            }
        };
        set(manager, "pluginRgty", Proxy.newProxyInstance(PluginRegistry.class.getClassLoader(),
                new Class<?>[]{PluginRegistry.class}, (proxy, method, args) -> "getExtensionList".equals(method.getName())
                        ? java.util.Collections.singletonList(metrics) : null));
    }

    private static void invokeSummary(MemoryOptimizationManager manager) throws Exception {
        Method method = MemoryOptimizationManager.class.getDeclaredMethod("summary", APIGetMemorySummaryMsg.class);
        method.setAccessible(true);
        method.invoke(manager, new APIGetMemorySummaryMsg());
    }

    private static class Capture {
        final AtomicReference<CloudBusCallBack> callback = new AtomicReference<>();
        final AtomicReference<KVMHostAsyncHttpCallMsg> request = new AtomicReference<>();
        final AtomicReference<APIGetHostMemoryWritebackBackendsReply> reply = new AtomicReference<>();
        final AtomicReference<APIGetMemorySummaryReply> summary = new AtomicReference<>();
        final AtomicReference<ErrorCode> error = new AtomicReference<>();
        final AtomicInteger sends = new AtomicInteger();
        final AtomicInteger replies = new AtomicInteger();
        final AtomicInteger errors = new AtomicInteger();
        volatile CountDownLatch nextSend = new CountDownLatch(1);

        boolean awaitNextSend() throws InterruptedException { return nextSend.await(5, TimeUnit.SECONDS); }
    }

    private static MemoryOptimizationManager manager(Capture capture) throws Exception {
        MemoryOptimizationManager manager = new MemoryOptimizationManager();
        MemoryRepository repository = new MemoryRepository() {
            @Override public java.util.List<String> targets(String scope, String resource) {
                return java.util.Collections.singletonList(resource);
            }
            @Override public java.util.List<String> summaryTargets(java.util.List<String> requested, String zone) {
                return java.util.Collections.singletonList(HOST);
            }
            @Override public java.util.List<MemoryStateVO> allStates(java.util.List<String> hosts) {
                MemoryStateVO state = new MemoryStateVO();
                state.setHostUuid(HOST);
                return java.util.Collections.singletonList(state);
            }
        };
        set(manager, "repository", repository);
        CloudBus bus = (CloudBus) Proxy.newProxyInstance(CloudBus.class.getClassLoader(),
                new Class<?>[]{CloudBus.class}, (proxy, method, args) -> {
                    if ("send".equals(method.getName()) && args != null && args.length == 2
                            && args[0] instanceof KVMHostAsyncHttpCallMsg
                            && args[1] instanceof CloudBusCallBack) {
                        capture.sends.incrementAndGet();
                        capture.request.set((KVMHostAsyncHttpCallMsg) args[0]);
                        capture.callback.set((CloudBusCallBack) args[1]);
                        capture.nextSend.countDown();
                    } else if ("reply".equals(method.getName()) && args != null && args.length == 2
                            && args[1] instanceof APIGetHostMemoryWritebackBackendsReply) {
                        capture.replies.incrementAndGet();
                        capture.reply.set((APIGetHostMemoryWritebackBackendsReply) args[1]);
                    } else if ("reply".equals(method.getName()) && args != null && args.length == 2
                            && args[1] instanceof APIGetMemorySummaryReply) {
                        capture.summary.set((APIGetMemorySummaryReply) args[1]);
                    } else if ("replyErrorByMessageType".equals(method.getName())) {
                        capture.errors.incrementAndGet();
                        capture.error.set((ErrorCode) args[1]);
                    }
                    if (method.getReturnType() == boolean.class) { return false; }
                    if (method.getReturnType() == int.class) { return 0; }
                    if (method.getReturnType() == long.class) { return 0L; }
                    return null;
                });
        set(manager, "bus", bus);
        return manager;
    }

    private static KVMHostAsyncHttpCallReply agentReply(String outerHost, Map<String, Object> state) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("success", true);
        body.put("hostUuid", outerHost);
        body.put("state", state);
        KVMHostAsyncHttpCallReply reply = new KVMHostAsyncHttpCallReply();
        reply.setSuccess(true);
        reply.setResponse(new LinkedHashMap(body));
        return reply;
    }

    private static void invokeWriteback(MemoryOptimizationManager manager) throws Exception {
        APIGetHostMemoryWritebackBackendsMsg msg = new APIGetHostMemoryWritebackBackendsMsg();
        msg.setHostUuid(HOST);
        Method method = MemoryOptimizationManager.class.getDeclaredMethod("writebackBackends",
                APIGetHostMemoryWritebackBackendsMsg.class);
        method.setAccessible(true);
        method.invoke(manager, msg);
    }

    private static void set(Object target, String name, Object value) throws Exception {
        Field field = MemoryOptimizationManager.class.getDeclaredField(name);
        field.setAccessible(true);
        field.set(target, value);
    }
}
