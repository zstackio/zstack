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
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.function.BiConsumer;
import java.util.function.Consumer;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import static org.junit.Assert.*;

/** Exercises the actual Manager handler and its captured CloudBus callback. */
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
                    if (!"throwableToInternalError".equals(method.getName())) {
                        return null;
                    }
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
        assertTrue("inventory can be read during reconnect", capture.request.get().isNoStatusCheck());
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
            prepared.set(null);
            capture.nextSend = new CountDownLatch(1);
            method.invoke(manager, HOST, 7L, candidateId, taskUuid, (Consumer<String>) outcome -> fail(outcome),
                    (BiConsumer<Map<String, Object>, Long>) (command, capacity) -> prepared.set(command));
            assertTrue("each preparation attempt queries the Agent", capture.awaitNextSend());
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
        // The service names a pool generation only in the receipt of a preparation that released a pool.
        ((Map<String, Object>) response.state.get("maintenance")).remove("pool_generation");
        response.state.put("poolGeneration", "none");
        assertEquals("a preparation made without a pool is claimed like any other", "success",
                MemoryOptimizationManager.interruptedPreparationOutcome(task, HOST, response));
    }

    @Test
    public void anAppliedPreparationOfAnEarlierBootEndsFailedAsTheLivePrepareDoes() {
        MemoryTaskVO task = preparationTask("11111111111111111111111111111111", 7L);
        String candidate = "candidate:" + String.join("", Collections.nCopies(64, "a"));
        MemoryAgentResponse response = preparationReceipt(task, "APPLIED", HOST, candidate);
        // The reply was lost and the Host rebooted before the platform recorded the disk; the reboot ended the claim.
        response.state.put("bootId", "boot-2");
        assertEquals("Failed: BACKEND_MAINTENANCE_BOOT_ID_MISMATCH",
                MemoryOptimizationManager.interruptedPreparationOutcome(task, HOST, response));
        // The disk came back under another name: the task still ends instead of waiting for a candidate.
        ((Map<String, Object>) ((List<?>) response.state.get("candidates")).get(0)).put("device", "/dev/vdc");
        assertEquals("Failed: BACKEND_MAINTENANCE_BOOT_ID_MISMATCH",
                MemoryOptimizationManager.interruptedPreparationOutcome(task, HOST, response));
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
    public void aDisconnectedHostRefusesThePreparationWithoutLeavingAnUnconfirmedTask() throws Exception {
        Capture capture = new Capture();
        MemoryOptimizationManager manager = manager(capture);
        AtomicInteger tasksStarted = new AtomicInteger();
        set(manager, "repository", new MemoryRepository() {
            @Override public boolean isConnected(String host) { return false; }
            @Override public Map<String, String> runningTasks(java.util.Collection<String> hosts, String action) {
                return Collections.emptyMap();
            }
            @Override public Planned plan(String host, String control, String action, String actor, License license, Origin origin) {
                return new Planned(7L, null);
            }
            @Override public String startTask(String host, String action, String actor, long generation) {
                tasksStarted.incrementAndGet(); return "11111111111111111111111111111111";
            }
        });
        Method prepare = MemoryOptimizationManager.class.getDeclaredMethod("prepareBackend", String.class, String.class,
                String.class, long.class, Runnable.class, Consumer.class);
        prepare.setAccessible(true);
        try {
            // A reconnecting Host answers the read-only preflight, but the KVM Host refuses the prepare itself.
            prepare.invoke(manager, HOST, "candidate:" + String.join("", Collections.nCopies(64, "a")), "account:user",
                    System.currentTimeMillis() + 60_000L, (Runnable) () -> fail("a refused request shows no job"),
                    (Consumer<String>) ignored -> fail("the request must be refused"));
            fail("a disconnected Host must refuse the preparation");
        } catch (java.lang.reflect.InvocationTargetException e) {
            MemoryOperationException refused = (MemoryOperationException) e.getCause();
            assertEquals("MEMORY_BACKEND_PREPARATION_INVALID", refused.getCode());
            assertTrue(String.valueOf(refused.getErrorCode()), String.valueOf(refused.getErrorCode()).contains("HOST_DISCONNECTED"));
        }
        assertEquals("no task is left to hold the Host after it reconnects", 0, tasksStarted.get());
        assertEquals("nothing is sent to the Agent", 0, capture.sends.get());
        // The Host is free for the next preparation once it is connected.
        try {
            prepare.invoke(manager, HOST, "candidate:" + String.join("", Collections.nCopies(64, "a")), "account:user",
                    System.currentTimeMillis() + 60_000L, (Runnable) () -> fail("a refused request shows no job"),
                    (Consumer<String>) ignored -> fail("the request must be refused"));
            fail("a disconnected Host must refuse the preparation again");
        } catch (java.lang.reflect.InvocationTargetException e) {
            assertEquals("not held by the refused request", "MEMORY_BACKEND_PREPARATION_INVALID",
                    ((MemoryOperationException) e.getCause()).getCode());
        }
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
        AtomicInteger plansAfterPreparation = new AtomicInteger();
        AtomicBoolean connected = new AtomicBoolean(true);
        MemoryRepository repository = new MemoryRepository() {
            @Override public boolean isConnected(String host) { return connected.get(); }
            @Override public Planned plan(String host, String control, String action, String actor, License license, Origin origin) {
                return new Planned(7L, null);
            }
            @Override public String startTask(String host, String action, String actor, long generation) {
                taskStatus.set(MemoryRepository.RUNNING); return taskUuid;
            }
            @Override public void finishTask(String uuid, String status, String reason) {
                assertEquals("only the durable task being reconciled may be completed", taskUuid, uuid);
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
            @Override public Planned planAfterBackendPreparation(String host, String action, String actor, License license) {
                assertEquals(MemoryBackendPreparationRules.ACTION, action);
                assertEquals("account:user", actor);
                plansAfterPreparation.incrementAndGet();
                return new Planned(8L, null);
            }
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
                String.class, long.class, Runnable.class, Consumer.class);
        prepare.setAccessible(true);
        prepare.invoke(manager, HOST, candidateId, "account:user", System.currentTimeMillis() - 1L, (Runnable) () -> { },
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
        assertFalse("disk preparation requires a connected Host", capture.request.get().isNoStatusCheck());

        // The request was dispatched, but its reply did not arrive before the operation deadline.
        capture.nextSend = new CountDownLatch(1);
        capture.callback.get().run(agentReply(HOST, Collections.emptyMap()));
        assertTrue("the caller gets the unknown outcome", outcomeReady.await(5, TimeUnit.SECONDS));
        assertEquals("MEMORY_RESULT_UNKNOWN: PREPARATION_OUTCOME_UNCONFIRMED", outcome.get());
        assertEquals("a lost reply is not a completed failure", MemoryRepository.RUNNING, taskStatus.get());

        try {
            prepare.invoke(manager, HOST, candidateId, "account:user", System.currentTimeMillis() + 60_000L,
                    (Runnable) () -> fail("a refused request shows no job"),
                    (Consumer<String>) ignored -> fail("a second prepare must not replace the unconfirmed task"));
            fail("an unconfirmed preparation must reserve the Host against duplicate writes");
        } catch (java.lang.reflect.InvocationTargetException e) {
            assertEquals("MEMORY_HOST_BUSY", ((MemoryOperationException) e.getCause()).getCode());
        }
        assertEquals("the duplicate request was rejected before another Agent call", 2, capture.sends.get());

        // Missing, wrong-task, and identity-unproven replies keep the same durable hold; only an exact receipt ends it.
        Map<String, Object> missingReceipt = new LinkedHashMap<>();
        missingReceipt.put("hostUuid", HOST);
        Map<String, Object> wrongTask = preparationReceipt(task, "APPLIED", HOST, candidateId).state;
        ((Map<String, Object>) wrongTask.get("maintenance")).put("request_id",
                "backend-6-" + taskUuid.substring(0, 16));
        Map<String, Object> bootlessReceipt = preparationReceipt(task, "APPLIED", HOST, candidateId).state;
        ((Map<String, Object>) bootlessReceipt.get("maintenance")).remove("host_boot_id");
        Map<String, Object> oldBootRefusal = preparationReceipt(task, "FAILED_BEFORE_CHANGE", HOST, candidateId).state;
        ((Map<String, Object>) oldBootRefusal.get("maintenance")).put("reason", "BACKEND_MAINTENANCE_FAILED");
        ((Map<String, Object>) oldBootRefusal.get("maintenance")).put("host_boot_id", "old-boot");
        Map<String, Object> bootlessRefusal = preparationReceipt(task, "FAILED_BEFORE_CHANGE", HOST, candidateId).state;
        ((Map<String, Object>) bootlessRefusal.get("maintenance")).put("reason", "BACKEND_MAINTENANCE_FAILED");
        ((Map<String, Object>) bootlessRefusal.get("maintenance")).remove("host_boot_id");
        for (Map<String, Object> unprovenReceipt : Arrays.asList(missingReceipt, wrongTask, bootlessReceipt, oldBootRefusal,
                bootlessRefusal)) {
            capture.nextSend = new CountDownLatch(1);
            manager.finishInterruptedPreparations();
            assertTrue("recovery reads the receipt without dispatching another write", capture.awaitNextSend());
            Map<?, ?> recoveryCommand = org.zstack.utils.gson.JSONObjectUtil.toObject(
                    capture.request.get().getCommand(), Map.class);
            assertFalse("named recovery can finalize maintenance and requires a connected Host",
                    capture.request.get().isNoStatusCheck());
            assertFalse("receipt recovery resends no prepare", recoveryCommand.containsKey("action"));
            assertEquals("recovery uses the same durable task UUID", taskUuid, recoveryCommand.get("operationUuid"));
            assertEquals("recovery names the same request generation", 7L,
                    ((Number) recoveryCommand.get("generation")).longValue());
            capture.callback.get().run(agentReply(HOST, unprovenReceipt));
            assertEquals("an unproven receipt does not release the durable hold", MemoryRepository.RUNNING, taskStatus.get());
        }
        try {
            prepare.invoke(manager, HOST, candidateId, "account:user", System.currentTimeMillis() + 60_000L,
                    (Runnable) () -> fail("a refused request shows no job"),
                    (Consumer<String>) ignored -> fail("an unproven receipt must keep the same disk reserved"));
            fail("a second prepare must stay blocked until a terminal receipt is proven");
        } catch (java.lang.reflect.InvocationTargetException e) {
            assertEquals("MEMORY_HOST_BUSY", ((MemoryOperationException) e.getCause()).getCode());
        }

        connected.set(false);
        capture.nextSend = new CountDownLatch(1);
        manager.finishInterruptedPreparations();
        assertTrue("the same task is checked again after an unproven reply", capture.awaitNextSend());
        Map<?, ?> recoveryCommand = org.zstack.utils.gson.JSONObjectUtil.toObject(
                capture.request.get().getCommand(), Map.class);
        assertFalse("receipt recovery resends no prepare", recoveryCommand.containsKey("action"));
        assertEquals("recovery uses the same durable task UUID", taskUuid, recoveryCommand.get("operationUuid"));
        assertTrue("the persisted receipt is readable during reconnect", capture.request.get().isNoStatusCheck());
        assertFalse("a reconnect query cannot finalize maintenance", recoveryCommand.containsKey("generation"));
        capture.callback.get().run(agentReply(HOST, preparationReceipt(task, "APPLIED", HOST, candidateId).state));
        assertTrue("the same task is recorded after APPLIED is confirmed", taskFinished.await(5, TimeUnit.SECONDS));
        assertEquals(MemoryRepository.SUCCEEDED, taskStatus.get());
        assertEquals("the receipt path uses one lock-scoped plan after preparation", 1, plansAfterPreparation.get());
    }

    @Test
    public void writebackDeliveryWaitsWhileTheHostHasAnUnconfirmedPreparationTask() throws Exception {
        Capture capture = new Capture();
        MemoryOptimizationManager manager = manager(capture);
        AtomicInteger configuredBackendChecks = new AtomicInteger();
        Map<String, Object> writeback = new LinkedHashMap<>();
        writeback.put("enabled", true);
        Map<String, Object> desired = new LinkedHashMap<>();
        desired.put("control", "active"); desired.put("writeback", writeback);
        MemoryRepository repository = new MemoryRepository() {
            @Override public Map<String, String> runningTasks(java.util.Collection<String> hosts, String action) {
                assertEquals(Collections.singletonList(HOST), new ArrayList<>(hosts));
                assertEquals(MemoryBackendPreparationRules.ACTION, action);
                return Collections.singletonMap("task-1", HOST);
            }
            @Override public Delivery pending(String host) {
                return new Delivery(host, 8L, desired);
            }
            @Override public boolean isConnected(String host) { return true; }
            @Override boolean writebackAlreadyUsesConfiguredBackend(String host) {
                assertEquals(HOST, host);
                configuredBackendChecks.incrementAndGet();
                return false;
            }
        };
        set(manager, "repository", repository);

        manager.deliver(HOST);

        assertEquals("writeback apply must wait until the durable preparation outcome is resolved", 0, capture.sends.get());
        assertEquals("the host-scoped existing-backend check is used", 1, configuredBackendChecks.get());
    }

    @Test
    public void anAgentPreparedBackendThePlatformCannotRecordStaysUnknownForTheReceiptReconcile() throws Exception {
        MemoryOptimizationManager manager = manager(new Capture());
        set(manager, "repository", new MemoryRepository() {
            @Override public void recordPreparedBackend(String host, String resource, long capacity) {
                throw new MemoryOperationException(MemoryErrors.error("MEMORY_TEST_DATABASE_UNAVAILABLE", "database unavailable"));
            }
        });
        MemoryAgentResponse succeeded = new MemoryAgentResponse();
        succeeded.setSuccess(true); succeeded.status = MemoryRepository.SUCCEEDED;
        succeeded.state = new LinkedHashMap<>(Collections.singletonMap("maintenance",
                Collections.singletonMap("backend_resource_uuid", String.join("", Collections.nCopies(32, "f")))));
        List<String> outcomes = new ArrayList<>();

        manager.preparationReplied(HOST, new LinkedHashMap<>(), 8192L, "account:user",
                System.currentTimeMillis() + 60_000L, 0, outcomes::add, succeeded);

        assertEquals("the task stays RUNNING, like a takeover, so its receipt is recorded again",
                Collections.singletonList("MEMORY_RESULT_UNKNOWN: PREPARATION_OUTCOME_UNCONFIRMED"), outcomes);
    }

    @Test
    public void aSucceededPreparationWithoutItsBackendStaysUnknownForTheReceiptReconcile() throws Exception {
        MemoryOptimizationManager manager = manager(new Capture());
        set(manager, "repository", new MemoryRepository() {
            @Override public void recordPreparedBackend(String host, String resource, long capacity) {
                fail("a reply without the backend binds nothing");
            }
        });
        for (Map<String, Object> maintenance : Arrays.asList(Collections.<String, Object>emptyMap(),
                Collections.<String, Object>singletonMap("backend_resource_uuid", ""))) {
            MemoryAgentResponse succeeded = new MemoryAgentResponse();
            succeeded.setSuccess(true); succeeded.status = MemoryRepository.SUCCEEDED;
            succeeded.state = new LinkedHashMap<>(Collections.singletonMap("maintenance", maintenance));
            List<String> outcomes = new ArrayList<>();

            manager.preparationReplied(HOST, new LinkedHashMap<>(), 8192L, "account:user",
                    System.currentTimeMillis() + 60_000L, 0, outcomes::add, succeeded);

            assertEquals("the reply cannot prove the disk unchanged, so the task stays RUNNING",
                    Collections.singletonList("MEMORY_RESULT_UNKNOWN: PREPARATION_OUTCOME_UNCONFIRMED"), outcomes);
        }
    }

    @Test
    public void aPreparationAnswerThatCannotBeHandledStaysUnknownForTheReceiptReconcile() throws Exception {
        // No thread facade, as on a stopping management node: the resend the Agent asks for cannot be scheduled.
        MemoryOptimizationManager manager = manager(new Capture());
        MemoryAgentResponse converging = new MemoryAgentResponse();
        converging.setSuccess(true); converging.status = MemoryRepository.CONVERGING; converging.retryAfterSeconds = 1L;
        List<String> outcomes = new ArrayList<>();

        manager.preparationReplied(HOST, new LinkedHashMap<>(), 8192L, "account:user",
                System.currentTimeMillis() + 60_000L, 0, outcomes::add, converging);

        assertEquals("the Agent is still preparing the disk, so the task is not ended as failed",
                Collections.singletonList("MEMORY_RESULT_UNKNOWN: PREPARATION_OUTCOME_UNCONFIRMED"), outcomes);
    }

    @Test
    public void aPreparationThatFailedAfterItsChecksIsNotReportedAsAnInvalidRequest() throws Exception {
        MemoryOptimizationManager manager = manager(new Capture());
        Map<String, String> outcomes = new LinkedHashMap<>();
        for (boolean pastItsChecks : Arrays.asList(false, true)) {
            MemoryAgentResponse failed = new MemoryAgentResponse();
            failed.setSuccess(false); failed.status = MemoryRepository.FAILED;
            failed.reasonCode = "ZRAM_RESET_READBACK_UNCERTAIN_REQUIRES_REVIEW";
            if (pastItsChecks) {
                // The Agent answers such a failure with the receipt that shows the request got that far.
                failed.state = new LinkedHashMap<>(Collections.singletonMap("maintenance",
                        Collections.singletonMap("stage", "FAILED_REQUIRES_REVIEW")));
            }
            manager.preparationReplied(HOST, new LinkedHashMap<>(), 8192L, "account:user",
                    System.currentTimeMillis() + 60_000L, 0, outcome -> outcomes.put(String.valueOf(pastItsChecks), outcome), failed);
        }

        assertEquals("a refusal of the request changed nothing",
                "MEMORY_BACKEND_PREPARATION_INVALID: ZRAM_RESET_READBACK_UNCERTAIN_REQUIRES_REVIEW", outcomes.get("false"));
        assertEquals("a request that got past its checks failed on the Host",
                "Failed: ZRAM_RESET_READBACK_UNCERTAIN_REQUIRES_REVIEW", outcomes.get("true"));
    }

    @Test
    public void aReleaseIsRefusedWhileZramOrWritebackIsEnabledOnTheHost() throws Exception {
        for (String enabled : Arrays.asList("ZRAM_ENABLED", "WRITEBACK_ENABLED")) {
            Capture capture = new Capture();
            MemoryOptimizationManager manager = manager(capture);
            set(manager, "repository", new MemoryRepository() {
                @Override public boolean isConnected(String host) { return true; }
                @Override public Map<String, String> runningTasks(java.util.Collection<String> hosts, String action) {
                    return Collections.emptyMap();
                }
                @Override String backendReleaseRefusal(String host) { return enabled; }
            });
            try {
                releaseBackend(manager, ignored -> fail("the request must be refused"));
                fail("a Host that still wants " + enabled + " must refuse the release");
            } catch (java.lang.reflect.InvocationTargetException e) {
                MemoryOperationException refused = (MemoryOperationException) e.getCause();
                assertEquals("MEMORY_BACKEND_PREPARATION_INVALID", refused.getCode());
                assertTrue(String.valueOf(refused.getErrorCode()), String.valueOf(refused.getErrorCode()).contains(enabled));
            }
            assertEquals("nothing is sent to the Agent", 0, capture.sends.get());
            assertFalse("the Host is not held by the refused release", ((java.util.Set<?>) get(manager, "preparing")).contains(HOST));
        }
    }

    @Test
    public void aReleaseAsksTheAgentToReleaseTheDiskOfTheHost() throws Exception {
        Capture capture = new Capture();
        MemoryOptimizationManager manager = manager(capture);
        set(manager, "repository", new MemoryRepository() {
            @Override public boolean isConnected(String host) { return true; }
            @Override public Map<String, String> runningTasks(java.util.Collection<String> hosts, String action) {
                return Collections.emptyMap();
            }
            @Override String backendReleaseRefusal(String host) { return null; }
        });
        releaseBackend(manager, ignored -> { });
        assertEquals(1, capture.sends.get());
        assertEquals("/memory/optimization/writeback-backends", capture.request.get().getPath());
        Map<?, ?> command = org.zstack.utils.gson.JSONObjectUtil.toObject(capture.request.get().getCommand(), Map.class);
        assertEquals("release", command.get("action"));
        assertEquals(HOST, command.get("hostUuid"));
        assertNull("a release names no disk", command.get("candidateId"));
    }

    @Test
    public void onlyAReleasedDiskClearsTheBackendRecordedForTheHost() throws Exception {
        Capture capture = new Capture();
        MemoryOptimizationManager manager = manager(capture);
        AtomicInteger cleared = new AtomicInteger();
        AtomicInteger sampled = new AtomicInteger();
        set(manager, "repository", new MemoryRepository() {
            @Override public void releasePreparedBackend(String host) {
                assertEquals(HOST, host); cleared.incrementAndGet();
            }
            @Override public boolean observe(String host, MemoryAgentResponse response) {
                sampled.incrementAndGet(); return false;
            }
        });
        Map<String, String> outcomes = new LinkedHashMap<>();
        Map<String, Integer> clears = new LinkedHashMap<>();
        for (String reason : Arrays.asList(null, "BACKEND_RELEASE_NOT_CONFIGURED", "MEMORY_SERVICE_NOT_DRAINED",
                "BACKEND_MAINTENANCE_FAILED")) {
            MemoryAgentResponse response = new MemoryAgentResponse();
            response.setSuccess(reason == null);
            response.status = reason == null ? MemoryRepository.SUCCEEDED : MemoryRepository.FAILED;
            response.reasonCode = reason;
            cleared.set(0);
            int sends = capture.sends.get();
            manager.releaseReplied(HOST, new LinkedHashMap<>(), System.currentTimeMillis() + 60_000L,
                    outcome -> outcomes.put(String.valueOf(reason), outcome), response);
            clears.put(String.valueOf(reason), cleared.get());
            if (cleared.get() == 1) {
                // The sample stored while the Agent released the disk is replaced before the release is reported.
                assertNull(outcomes.get(String.valueOf(reason)));
                assertEquals(sends + 1, capture.sends.get());
                assertEquals("/memory/optimization/state", capture.request.get().getPath());
                int before = sampled.get();
                capture.callback.get().run(agentReply(HOST, Collections.singletonMap("sampleTime", 100L)));
                assertEquals(before + 1, sampled.get());
            } else {
                assertEquals(sends, capture.sends.get());
            }
        }
        assertEquals("success", outcomes.get("null"));
        // A Host with no writeback disk left has nothing to release; its record is cleared all the same.
        assertEquals("success", outcomes.get("BACKEND_RELEASE_NOT_CONFIGURED"));
        assertEquals("MEMORY_BACKEND_PREPARATION_INVALID: MEMORY_SERVICE_NOT_DRAINED", outcomes.get("MEMORY_SERVICE_NOT_DRAINED"));
        assertEquals("Failed: BACKEND_MAINTENANCE_FAILED", outcomes.get("BACKEND_MAINTENANCE_FAILED"));
        assertEquals(Integer.valueOf(1), clears.get("null"));
        assertEquals(Integer.valueOf(1), clears.get("BACKEND_RELEASE_NOT_CONFIGURED"));
        assertEquals(Integer.valueOf(0), clears.get("MEMORY_SERVICE_NOT_DRAINED"));
        assertEquals(Integer.valueOf(0), clears.get("BACKEND_MAINTENANCE_FAILED"));
    }

    private static void releaseBackend(MemoryOptimizationManager manager, Consumer<String> finish) throws Exception {
        Method release = MemoryOptimizationManager.class.getDeclaredMethod("releaseBackend", String.class, long.class,
                Runnable.class, Consumer.class);
        release.setAccessible(true);
        release.invoke(manager, HOST, System.currentTimeMillis() + 60_000L, (Runnable) () -> { }, finish);
    }

    @Test
    public void preparationAllowsRamOnlyZramEnableWithWritebackOff() throws Exception {
        Capture capture = new Capture();
        MemoryOptimizationManager manager = manager(capture);
        Map<String, Object> zram = new LinkedHashMap<>(); zram.put("enabled", true);
        Map<String, Object> writeback = new LinkedHashMap<>(); writeback.put("enabled", false);
        Map<String, Object> desired = new LinkedHashMap<>();
        desired.put("control", "active"); desired.put("zram", zram); desired.put("writeback", writeback);
        MemoryRepository repository = new MemoryRepository() {
            @Override public Map<String, String> runningTasks(java.util.Collection<String> hosts, String action) {
                return Collections.singletonMap("task-1", HOST);
            }
            @Override public Delivery pending(String host) { return new Delivery(host, 11L, desired); }
            @Override public boolean isConnected(String host) { return true; }
        };
        set(manager, "repository", repository);

        manager.deliver(HOST);

        assertEquals("RAM-only ZRAM does not depend on the pending writeback preparation", 1, capture.sends.get());
    }

    @Test
    public void rejectedStaleObservationDoesNotReconcileVmBindingsOrMigrationHolds() throws Exception {
        Capture capture = new Capture();
        MemoryOptimizationManager manager = manager(capture);
        AtomicInteger bindingReconciles = new AtomicInteger();
        AtomicInteger holdReconciles = new AtomicInteger();
        MemoryLifecycleHooks hooks = new MemoryLifecycleHooks() {
            @Override void reconcileObservedBindings(String host, MemoryAgentResponse response) {
                bindingReconciles.incrementAndGet();
            }
            @Override void reconcileUnknownMigrationHolds(String host) { holdReconciles.incrementAndGet(); }
        };
        MemoryRepository repository = new MemoryRepository() {
            @Override public boolean observe(String host, MemoryAgentResponse response) { return false; }
        };
        set(manager, "repository", repository);
        set(manager, "lifecycleHooks", hooks);
        MemoryAgentResponse stale = new MemoryAgentResponse();
        stale.setSuccess(true); stale.status = MemoryRepository.SUCCEEDED;
        stale.state = new LinkedHashMap<>(); stale.state.put("sampleTime", 100L);

        manager.recordObservation(HOST, stale, new MemoryLifecycleHooks.Round("stale sample", 1));

        assertEquals(0, bindingReconciles.get());
        assertEquals(0, holdReconciles.get());
    }

    @Test
    public void unrelatedKsmUpdateCanReuseTheAlreadyActiveWritebackBackend() throws Exception {
        Capture capture = new Capture();
        MemoryOptimizationManager manager = manager(capture);
        Map<String, Object> ksm = new LinkedHashMap<>();
        ksm.put("enabled", true); ksm.put("zeroPagesEnabled", true);
        Map<String, Object> zram = new LinkedHashMap<>(); zram.put("enabled", true);
        Map<String, Object> writeback = new LinkedHashMap<>(); writeback.put("enabled", true);
        Map<String, Object> desired = new LinkedHashMap<>();
        desired.put("control", "active"); desired.put("ksm", ksm); desired.put("zram", zram);
        desired.put("writeback", writeback);
        MemoryRepository repository = new MemoryRepository() {
            @Override public Map<String, String> runningTasks(java.util.Collection<String> hosts, String action) {
                return Collections.singletonMap("task-1", HOST);
            }
            @Override public Delivery pending(String host) { return new Delivery(host, 10L, desired); }
            @Override public boolean isConnected(String host) { return true; }
            @Override boolean writebackAlreadyUsesConfiguredBackend(String host) {
                assertEquals(HOST, host);
                return true;
            }
        };
        set(manager, "repository", repository);

        manager.deliver(HOST);

        assertEquals("a full snapshot can carry an unchanged active writeback setting with the KSM change",
                1, capture.sends.get());
        assertEquals("/memory/optimization/apply", capture.request.get().getPath());
    }

    @Test
    public void disablingMemoryFeaturesCanBeDeliveredWhilePreparationReceiptIsPending() throws Exception {
        Capture capture = new Capture();
        MemoryOptimizationManager manager = manager(capture);
        Map<String, Object> ksm = new LinkedHashMap<>();
        ksm.put("enabled", true); ksm.put("zeroPagesEnabled", true);
        Map<String, Object> zram = new LinkedHashMap<>(); zram.put("enabled", false);
        Map<String, Object> writeback = new LinkedHashMap<>(); writeback.put("enabled", false);
        Map<String, Object> desired = new LinkedHashMap<>();
        desired.put("control", "paused"); desired.put("ksm", ksm);
        desired.put("zram", zram); desired.put("writeback", writeback);
        MemoryRepository repository = new MemoryRepository() {
            @Override public Map<String, String> runningTasks(java.util.Collection<String> hosts, String action) {
                assertEquals(Collections.singletonList(HOST), new ArrayList<>(hosts));
                assertEquals(MemoryBackendPreparationRules.ACTION, action);
                return Collections.singletonMap("task-1", HOST);
            }
            @Override public Delivery pending(String host) { return new Delivery(host, 9L, desired); }
            @Override public boolean isConnected(String host) { return true; }
        };
        set(manager, "repository", repository);

        manager.deliver(HOST);

        assertEquals("safe disable and KSM/zero-page settings still reach the Host", 1, capture.sends.get());
        assertEquals("/memory/optimization/apply", capture.request.get().getPath());
    }

    @Test
    public void interruptedPreparationRechecksTaskStateAfterClaimingHost() throws Exception {
        Capture capture = new Capture();
        MemoryOptimizationManager manager = manager(capture);
        String taskUuid = "11111111111111111111111111111111";
        MemoryTaskVO running = preparationTask(taskUuid, 7L);
        MemoryTaskVO completed = preparationTask(taskUuid, 7L);
        completed.setStatus(MemoryRepository.SUCCEEDED);
        AtomicInteger taskReads = new AtomicInteger();
        MemoryRepository repository = new MemoryRepository() {
            @Override public java.util.List<String> hostsWithState() { return Collections.singletonList(HOST); }
            @Override public Map<String, String> runningTasks(java.util.Collection<String> hosts, String action) {
                return Collections.singletonMap(taskUuid, HOST);
            }
            @Override public Map<String, MemoryTaskVO> tasks(java.util.Collection<String> uuids) {
                if (taskReads.getAndIncrement() == 0) {
                    return Collections.singletonMap(taskUuid, running);
                }
                assertTrue("the second task read happens while this manager owns the Host",
                        ((java.util.Set<String>) get(manager, "preparing")).contains(HOST));
                return Collections.singletonMap(taskUuid, completed);
            }
        };
        set(manager, "repository", repository);
        set(manager, "destMaker", Proxy.newProxyInstance(ResourceDestinationMaker.class.getClassLoader(),
                new Class<?>[]{ResourceDestinationMaker.class}, (proxy, method, args) ->
                        "isManagedByUs".equals(method.getName()) ? true : null));

        manager.finishInterruptedPreparations();

        assertEquals("the task is checked again after this manager owns the Host", 2, taskReads.get());
        assertEquals("a completed task does not trigger a duplicate receipt read", 0, capture.sends.get());
        assertFalse("completed task releases the Host claim", ((java.util.Set<String>) get(manager, "preparing")).contains(HOST));
    }

    @Test
    public void interruptedTaskThatDisappearedReleasesPreparationClaim() throws Exception {
        Capture capture = new Capture();
        MemoryOptimizationManager manager = manager(capture);
        String taskUuid = "11111111111111111111111111111111";
        MemoryTaskVO running = preparationTask(taskUuid, 7L);
        AtomicInteger taskReads = new AtomicInteger();
        MemoryRepository repository = new MemoryRepository() {
            @Override public java.util.List<String> hostsWithState() { return Collections.singletonList(HOST); }
            @Override public Map<String, String> runningTasks(java.util.Collection<String> hosts, String action) {
                return Collections.singletonMap(taskUuid, HOST);
            }
            @Override public Map<String, MemoryTaskVO> tasks(java.util.Collection<String> uuids) {
                if (taskReads.getAndIncrement() == 0) {
                    return Collections.singletonMap(taskUuid, running);
                }
                assertTrue("the second task read happens while this manager owns the Host",
                        ((java.util.Set<String>) get(manager, "preparing")).contains(HOST));
                return Collections.emptyMap();
            }
        };
        set(manager, "repository", repository);
        set(manager, "destMaker", Proxy.newProxyInstance(ResourceDestinationMaker.class.getClassLoader(),
                new Class<?>[]{ResourceDestinationMaker.class}, (proxy, method, args) ->
                        "isManagedByUs".equals(method.getName()) ? true : null));

        manager.finishInterruptedPreparations();

        assertEquals(2, taskReads.get());
        assertEquals(0, capture.sends.get());
        assertFalse("missing task row releases the Host claim", ((java.util.Set<String>) get(manager, "preparing")).contains(HOST));
    }

    @Test
    public void reconnectReceiptScanChecksOnlyThatHost() throws Exception {
        Capture capture = new Capture();
        MemoryOptimizationManager manager = manager(capture);
        List<String> queriedHosts = new ArrayList<>();
        MemoryRepository repository = new MemoryRepository() {
            @Override public Map<String, String> runningTasks(java.util.Collection<String> hosts, String action) {
                queriedHosts.addAll(hosts);
                assertEquals(MemoryBackendPreparationRules.ACTION, action);
                return Collections.emptyMap();
            }
            @Override public Map<String, MemoryTaskVO> tasks(java.util.Collection<String> uuids) {
                assertTrue(uuids.isEmpty());
                return Collections.emptyMap();
            }
        };
        set(manager, "repository", repository);
        set(manager, "destMaker", Proxy.newProxyInstance(ResourceDestinationMaker.class.getClassLoader(),
                new Class<?>[]{ResourceDestinationMaker.class}, (proxy, method, args) ->
                        "isManagedByUs".equals(method.getName()) ? true : null));

        manager.finishInterruptedPreparations(HOST);

        assertEquals(Collections.singletonList(HOST), queriedHosts);
    }

    @Test
    public void interruptedPreparationWaitsOnlyOnAProvenInProgressReceipt() {
        MemoryTaskVO task = preparationTask("11111111111111111111111111111111", 7L);
        String candidate = "candidate:" + String.join("", Collections.nCopies(64, "a"));
        MemoryAgentResponse response = preparationReceipt(task, "AWAITING_SERVICE_READBACK", HOST, candidate);

        assertNull(MemoryOptimizationManager.interruptedPreparationOutcome(task, HOST, response));
        ((Map<String, Object>) response.state.get("maintenance")).put("stage", "FINALIZING");
        assertNull("finalizing is the same in-progress receipt", MemoryOptimizationManager.interruptedPreparationOutcome(task, HOST, response));
        ((Map<String, Object>) response.state.get("maintenance")).remove("pool_generation");
        assertNull("a preparation made without a pool names no pool generation and waits the same",
                MemoryOptimizationManager.interruptedPreparationOutcome(task, HOST, response));
        ((Map<String, Object>) response.state.get("maintenance")).put("stage", "RESET_VERIFIED");
        assertEquals("the executor may still be at work", "MEMORY_RESULT_UNKNOWN: PREPARATION_RECEIPT_UNPROVEN",
                MemoryOptimizationManager.interruptedPreparationOutcome(task, HOST, response));
        // A request runs only in the boot it was made for, so after a reboot none of its stages goes on.
        for (String stage : Arrays.asList("RESET_VERIFIED", "AWAITING_SERVICE_READBACK", "NEWER_STAGE", "APPLIED")) {
            ((Map<String, Object>) response.state.get("maintenance")).put("stage", stage);
            ((Map<String, Object>) response.state.get("maintenance")).put("host_boot_id", "other-boot");
            assertEquals(stage, "Failed: BACKEND_MAINTENANCE_BOOT_ID_MISMATCH",
                    MemoryOptimizationManager.interruptedPreparationOutcome(task, HOST, response));
        }
        // A receipt without a stage does not tell whether the request finished, also after a reboot.
        ((Map<String, Object>) response.state.get("maintenance")).remove("stage");
        assertEquals("MEMORY_RESULT_UNKNOWN: PREPARATION_RECEIPT_UNPROVEN",
                MemoryOptimizationManager.interruptedPreparationOutcome(task, HOST, response));
        ((Map<String, Object>) response.state.get("maintenance")).put("stage", "APPLIED");
        ((Map<String, Object>) response.state.get("maintenance")).remove("host_boot_id");
        assertEquals("a receipt without its boot proves neither", "MEMORY_RESULT_UNKNOWN: PREPARATION_RECEIPT_IDENTITY_UNPROVEN",
                MemoryOptimizationManager.interruptedPreparationOutcome(task, HOST, response));
    }

    @Test
    public void interruptedPreparationThatFailedAfterItsChecksEndsFailedWithItsReason() {
        MemoryTaskVO task = preparationTask("11111111111111111111111111111111", 7L);
        MemoryAgentResponse response = preparationReceipt(task, "FAILED_REQUIRES_REVIEW", HOST,
                "candidate:" + String.join("", Collections.nCopies(64, "a")));
        Map<String, Object> receipt = (Map<String, Object>) response.state.get("maintenance");
        receipt.put("reason", "ZRAM_RESET_READBACK_UNCERTAIN_REQUIRES_REVIEW");

        assertEquals("Failed: ZRAM_RESET_READBACK_UNCERTAIN_REQUIRES_REVIEW",
                MemoryOptimizationManager.interruptedPreparationOutcome(task, HOST, response));
        receipt.put("host_boot_id", "old-boot");
        assertEquals("the recorded failure is the reason also after a reboot",
                "Failed: ZRAM_RESET_READBACK_UNCERTAIN_REQUIRES_REVIEW",
                MemoryOptimizationManager.interruptedPreparationOutcome(task, HOST, response));
        receipt.remove("reason");
        assertEquals("Failed: BACKEND_MAINTENANCE_REQUIRES_REVIEW",
                MemoryOptimizationManager.interruptedPreparationOutcome(task, HOST, response));
    }

    @Test
    public void interruptedPreparationFailsOnlyWhenItsOwnRequestWasRefusedBeforeChangeInThisBoot() {
        MemoryTaskVO task = preparationTask("11111111111111111111111111111111", 7L);
        MemoryAgentResponse response = preparationReceipt(task, "FAILED_BEFORE_CHANGE", HOST,
                "candidate:" + String.join("", Collections.nCopies(64, "a")));
        Map<String, Object> receipt = (Map<String, Object>) response.state.get("maintenance");
        receipt.put("reason", "BACKEND_MAINTENANCE_POOL_ABSENCE_UNQUALIFIED");

        assertEquals("MEMORY_BACKEND_PREPARATION_INVALID: BACKEND_MAINTENANCE_POOL_ABSENCE_UNQUALIFIED",
                MemoryOptimizationManager.interruptedPreparationOutcome(task, HOST, response));
        receipt.put("reason", "BACKEND_MAINTENANCE_FAILED");
        assertEquals("Failed: BACKEND_MAINTENANCE_FAILED",
                MemoryOptimizationManager.interruptedPreparationOutcome(task, HOST, response));
        receipt.put("host_boot_id", "old-boot");
        assertEquals("a refusal from another boot proves nothing", "MEMORY_RESULT_UNKNOWN: PREPARATION_RECEIPT_IDENTITY_UNPROVEN",
                MemoryOptimizationManager.interruptedPreparationOutcome(task, HOST, response));
        receipt.remove("host_boot_id");
        assertEquals("a refusal without its boot proves nothing", "MEMORY_RESULT_UNKNOWN: PREPARATION_RECEIPT_IDENTITY_UNPROVEN",
                MemoryOptimizationManager.interruptedPreparationOutcome(task, HOST, response));
        receipt.put("host_boot_id", "boot-1");
        receipt.put("request_id", "backend-6-" + task.getUuid().substring(0, 16));
        assertEquals("MEMORY_RESULT_UNKNOWN: PREPARATION_RECEIPT_MISMATCH",
                MemoryOptimizationManager.interruptedPreparationOutcome(task, HOST, response));
    }

    @Test
    public void interruptedPreparationTheHostReportsAsFailedIsRecordedFailedWithItsReason() throws Exception {
        String candidate = "candidate:" + String.join("", Collections.nCopies(64, "a"));
        MemoryTaskVO task = preparationTask("11111111111111111111111111111111", 7L);
        Map<String, Object> refused = preparationReceipt(task, "FAILED_BEFORE_CHANGE", HOST, candidate).state;
        ((Map<String, Object>) refused.get("maintenance")).put("reason", "BACKEND_MAINTENANCE_POOL_ABSENCE_UNQUALIFIED");
        Map<String, Object> failed = preparationReceipt(task, "FAILED_REQUIRES_REVIEW", HOST, candidate).state;
        ((Map<String, Object>) failed.get("maintenance")).put("reason", "BACKEND_TARGET_CHANGED");
        Map<String, Object> rebooted = preparationReceipt(task, "APPLIED", HOST, candidate).state;
        ((Map<String, Object>) rebooted.get("maintenance")).put("host_boot_id", "old-boot");
        Map<Map<String, Object>, String> reasons = new LinkedHashMap<>();
        reasons.put(refused, "MEMORY_BACKEND_PREPARATION_INVALID: BACKEND_MAINTENANCE_POOL_ABSENCE_UNQUALIFIED");
        reasons.put(failed, "Failed: BACKEND_TARGET_CHANGED");
        reasons.put(rebooted, "Failed: BACKEND_MAINTENANCE_BOOT_ID_MISMATCH");
        for (Map.Entry<Map<String, Object>, String> reported : reasons.entrySet()) {
            assertEquals(MemoryRepository.FAILED + " " + reported.getValue(),
                    interruptedPreparationRecordedAs(task, reported.getKey()));
        }
    }

    /** The status and reason the interrupted task is finished with once the Host answers the receipt query. */
    private static String interruptedPreparationRecordedAs(MemoryTaskVO task, Map<String, Object> state) throws Exception {
        Capture capture = new Capture();
        MemoryOptimizationManager manager = manager(capture);
        String taskUuid = task.getUuid();
        AtomicReference<String> finished = new AtomicReference<>();
        CountDownLatch taskFinished = new CountDownLatch(1);
        MemoryRepository repository = new MemoryRepository() {
            @Override public boolean isConnected(String host) { return true; }
            @Override public java.util.List<String> hostsWithState() { return Collections.singletonList(HOST); }
            @Override public Map<String, String> runningTasks(java.util.Collection<String> hosts, String action) {
                return Collections.singletonMap(taskUuid, HOST);
            }
            @Override public Map<String, MemoryTaskVO> tasks(java.util.Collection<String> uuids) {
                return Collections.singletonMap(taskUuid, task);
            }
            @Override public void finishTask(String uuid, String status, String reason) {
                assertEquals(taskUuid, uuid);
                finished.set(status + " " + reason); taskFinished.countDown();
            }
        };
        set(manager, "repository", repository);
        set(manager, "destMaker", Proxy.newProxyInstance(ResourceDestinationMaker.class.getClassLoader(),
                new Class<?>[]{ResourceDestinationMaker.class}, (proxy, method, args) ->
                        "isManagedByUs".equals(method.getName()) ? true : null));

        manager.finishInterruptedPreparations();
        assertTrue(capture.awaitNextSend());
        Map<?, ?> query = org.zstack.utils.gson.JSONObjectUtil.toObject(capture.request.get().getCommand(), Map.class);
        assertFalse("receipt recovery resends no prepare", query.containsKey("action"));
        assertEquals(7L, ((Number) query.get("generation")).longValue());
        capture.callback.get().run(agentReply(HOST, state));

        assertTrue(taskFinished.await(5, TimeUnit.SECONDS));
        return finished.get();
    }

    @Test
    public void interruptedPreparationTheHostNeverStartedEndsFailedOnlyForThisBoot() throws Exception {
        Capture capture = new Capture();
        MemoryOptimizationManager manager = manager(capture);
        String taskUuid = "11111111111111111111111111111111";
        MemoryTaskVO task = preparationTask(taskUuid, 7L);
        AtomicReference<String> finished = new AtomicReference<>();
        CountDownLatch taskFinished = new CountDownLatch(1);
        MemoryRepository repository = new MemoryRepository() {
            @Override public boolean isConnected(String host) { return true; }
            @Override public java.util.List<String> hostsWithState() { return Collections.singletonList(HOST); }
            @Override public Map<String, String> runningTasks(java.util.Collection<String> hosts, String action) {
                return Collections.singletonMap(taskUuid, HOST);
            }
            @Override public Map<String, MemoryTaskVO> tasks(java.util.Collection<String> uuids) {
                return Collections.singletonMap(taskUuid, task);
            }
            @Override public void finishTask(String uuid, String status, String reason) {
                assertEquals(taskUuid, uuid);
                finished.set(status + " " + reason); taskFinished.countDown();
            }
        };
        set(manager, "repository", repository);
        set(manager, "destMaker", Proxy.newProxyInstance(ResourceDestinationMaker.class.getClassLoader(),
                new Class<?>[]{ResourceDestinationMaker.class}, (proxy, method, args) ->
                        "isManagedByUs".equals(method.getName()) ? true : null));
        Map<String, Object> state = preparationReceipt(task, "FAILED_BEFORE_CHANGE", HOST,
                "candidate:" + String.join("", Collections.nCopies(64, "a"))).state;
        Map<String, Object> receipt = (Map<String, Object>) state.get("maintenance");
        receipt.put("reason", "BACKEND_PREPARATION_NOT_STARTED");
        receipt.put("host_boot_id", "old-boot");

        manager.finishInterruptedPreparations();
        assertTrue(capture.awaitNextSend());
        capture.callback.get().run(agentReply(HOST, state));
        assertNull("a report from another boot leaves the task running", finished.get());

        receipt.put("host_boot_id", "boot-1");
        capture.nextSend = new CountDownLatch(1);
        manager.finishInterruptedPreparations();
        assertTrue(capture.awaitNextSend());
        capture.callback.get().run(agentReply(HOST, state));

        assertTrue(taskFinished.await(5, TimeUnit.SECONDS));
        assertEquals(MemoryRepository.FAILED + " Failed: BACKEND_PREPARATION_NOT_STARTED", finished.get());
    }

    private static MemoryTaskVO preparationTask(String uuid, long generation) {
        MemoryTaskVO task = new MemoryTaskVO();
        task.setUuid(uuid); task.setHostUuid(HOST); task.setDesiredRevision(generation); task.setActorUuid("account:user");
        task.setStatus(MemoryRepository.RUNNING);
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
            throw new MemoryOperationException(MemoryErrors.error("MEMORY_MONITORING_QUERY_UNAVAILABLE", "No management node answered the memory monitoring query"));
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

    @Test
    public void onlyRuntimeKsmDisableCallsReceiveTheLongerScanBudget() throws Exception {
        int configured = MemoryOptimizationGlobalConfig.positive(MemoryOptimizationGlobalConfig.COMMUNICATION_SECONDS, 30);
        for (String action : new String[]{"check-ksm", "set-ksm", "bind"}) {
            for (boolean enabled : new boolean[]{false, true}) {
                Capture capture = new Capture();
                Map<String, Object> command = new LinkedHashMap<>();
                command.put("action", action); command.put("ksmEnabled", enabled);
                manager(capture).call(HOST, "vm-efficiency", command, ignored -> { });
                int expected = !enabled && !"bind".equals(action) ? Math.max(180, configured) : configured;
                assertEquals(expected * 1000L, capture.request.get().getTimeout());
                Map<?, ?> dispatched = new com.google.gson.Gson().fromJson(capture.request.get().getCommand(), Map.class);
                assertEquals(expected, ((Number) ((Map<?, ?>) dispatched.get("communication")).get("communicationSeconds")).intValue());
                assertFalse("the caller's request must remain unchanged", command.containsKey("communication"));
            }
        }
    }

    @Test
    public void swapDiskMutationsGetTheWholeDiskCommandBudgetWithoutExtendingQueries() throws Exception {
        int configured = MemoryOptimizationGlobalConfig.positive(MemoryOptimizationGlobalConfig.COMMUNICATION_SECONDS, 30);
        int expected = Math.max(MemorySwapDiskRules.AGENT_SECONDS, configured);
        assertTrue("swap disk operations must outlast the Agent's 3600 second discard", MemorySwapDiskRules.AGENT_SECONDS > 3600);
        for (String action : new String[]{"prepare", "disable"}) {
            Capture capture = new Capture();
            Map<String, Object> command = new LinkedHashMap<>();
            command.put("action", action);
            manager(capture).call(HOST, "swap-disks", command, ignored -> { });
            assertEquals(expected * 1000L, capture.request.get().getTimeout());
            Map<?, ?> dispatched = new com.google.gson.Gson().fromJson(capture.request.get().getCommand(), Map.class);
            assertEquals(expected,
                    ((Number) ((Map<?, ?>) dispatched.get("communication")).get("communicationSeconds")).intValue());
        }

        Capture capture = new Capture();
        manager(capture).call(HOST, "swap-disks", new LinkedHashMap<>(), ignored -> { });
        assertEquals("read-only swap inventory keeps the configured communication timeout",
                configured * 1000L, capture.request.get().getTimeout());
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
                    if (method.getReturnType() == boolean.class) {
                        return false;
                    }
                    if (method.getReturnType() == int.class) {
                        return 0;
                    }
                    if (method.getReturnType() == long.class) {
                        return 0L;
                    }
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

    private static Object get(Object target, String name) {
        try {
            Field field = MemoryOptimizationManager.class.getDeclaredField(name);
            field.setAccessible(true);
            return field.get(target);
        } catch (Exception e) {
            throw new AssertionError(e);
        }
    }
}
