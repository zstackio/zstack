package org.zstack.compute.vm;

import org.apache.logging.log4j.Level;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.core.Appender;
import org.apache.logging.log4j.core.LogEvent;
import org.apache.logging.log4j.core.appender.AbstractAppender;
import org.apache.logging.log4j.core.config.Configurator;
import org.apache.logging.log4j.core.config.Property;
import org.junit.After;
import org.junit.Test;
import org.zstack.core.errorcode.ErrorFacade;
import org.zstack.core.plugin.FeaturePluginHookCalls;
import org.zstack.core.thread.ThreadFacade;
import org.zstack.core.thread.ThreadFacadeImpl;
import org.zstack.header.core.Completion;
import org.zstack.header.core.NoErrorCompletion;
import org.zstack.header.core.workflow.Flow;
import org.zstack.header.core.workflow.FlowRollback;
import org.zstack.header.core.workflow.FlowTrigger;
import org.zstack.header.errorcode.ErrorCode;
import org.zstack.header.errorcode.OperationFailureException;
import org.zstack.header.host.HostInventory;
import org.zstack.header.plugin.contract.VmOperationStep;
import org.zstack.header.vm.VmInstanceConstant.VmOperation;
import org.zstack.header.vm.VmInstanceInventory;
import org.zstack.header.vm.VmInstanceSpec;

import java.lang.reflect.Field;
import java.lang.reflect.Proxy;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.Deque;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertSame;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

/**
 * VmOperationStepAdapter's flows run in a chain of the test keeping SimpleFlowChain's order, with a spec built by the
 * test, the plugins' steps added and removed as the loader does, a ThreadFacade whose tasks run on a pool and whose
 * timeout tasks run on a real timer, and errors made without the platform's error facade.
 */
public class TestVmOperationStepAdapter {
    private final ScheduledExecutorService timer = Executors.newSingleThreadScheduledExecutor();
    private final ExecutorService pool = Executors.newCachedThreadPool();
    private final VmOperationStepAdapter adapter = new VmOperationStepAdapter();
    private final List<String> events = Collections.synchronizedList(new ArrayList<>());
    // runs when a call is queued, before its turn
    private volatile Runnable beforeTurn = () -> {
    };

    public TestVmOperationStepAdapter() throws Exception {
        adapter.calls = new FeaturePluginHookCalls("VmOperationStep") {
            @Override
            protected ErrorCode error(String fmt, Object... args) {
                return new ErrorCode("ORG_ZSTACK_PLUGIN_SDK_10002", "operation error", String.format(fmt, args));
            }

            @Override
            protected ErrorCode codedError(String globalErrorCode, String fmt, Object... args) {
                // as Platform.operr makes it
                ErrorCode error = new ErrorCode("SYS.1006", "operation error", String.format(fmt, args));
                error.setGlobalErrorCode(globalErrorCode);
                error.setFormatArgs(Arrays.stream(args).map(String::valueOf).toArray(String[]::new));
                return error;
            }
        };
        Field f = VmOperationStepAdapter.class.getDeclaredField("thdf");
        f.setAccessible(true);
        f.set(adapter, Proxy.newProxyInstance(getClass().getClassLoader(), new Class[]{ThreadFacade.class},
                (proxy, method, args) -> {
                    if (method.getName().equals("syncSubmit")) {
                        beforeTurn.run();
                        return pool.submit((Callable<?>) args[0]);
                    }
                    if (!method.getName().equals("submitTimeoutTask")) {
                        return null;
                    }
                    ScheduledFuture<?> sf = timer.schedule((Runnable) args[0], (Long) args[2], (TimeUnit) args[1]);
                    return (ThreadFacadeImpl.TimeoutTaskReceipt) () -> sf.cancel(false);
                }));
    }

    @After
    public void tearDown() {
        timer.shutdownNow();
        pool.shutdownNow();
    }

    private static VmInstanceSpec spec(VmOperation op) {
        VmInstanceInventory vm = new VmInstanceInventory();
        vm.setUuid("vm1");
        vm.setHostUuid("host0");
        HostInventory host = new HostInventory();
        host.setUuid("host1");
        host.setClusterUuid("cluster1");
        VmInstanceSpec spec = new VmInstanceSpec();
        spec.setVmInventory(vm);
        spec.setCurrentVmOperation(op);
        spec.setDestHost(host);
        return spec;
    }

    // a step that records its calls and answers as told
    class Step implements VmOperationStep {
        final String name;
        final List<String> operations;
        int timeoutSeconds = 300;
        ErrorCode failure;
        boolean silent;
        VmInstanceInventory vm;

        Step(String name, String... operations) {
            this.name = name;
            this.operations = Arrays.asList(operations);
        }

        @Override
        public List<String> operations() {
            return operations;
        }

        @Override
        public int timeoutSeconds() {
            return timeoutSeconds;
        }

        @Override
        public void run(VmInstanceInventory vm, String operation, String destHostUuid, Completion completion) {
            this.vm = vm;
            events.add(String.format("%s.run %s %s", name, operation, destHostUuid));
            if (silent) {
                return;
            }
            if (failure != null) {
                completion.fail(failure);
            } else {
                completion.success();
            }
        }

        @Override
        public void rollback(VmInstanceInventory vm, String operation, String destHostUuid, NoErrorCompletion completion) {
            events.add(String.format("%s.rollback %s %s", name, operation, destHostUuid));
            completion.done();
        }
    }

    private static Flow platformStep(List<String> events, ErrorCode failure) {
        return new Flow() {
            @Override
            public void run(FlowTrigger trigger, Map data) {
                events.add(failure == null ? "platform.run" : "platform.fail");
                if (failure == null) {
                    trigger.next();
                } else {
                    trigger.fail(failure);
                }
            }

            @Override
            public void rollback(FlowRollback trigger, Map data) {
                events.add("platform.rollback");
                trigger.rollback();
            }
        };
    }

    /**
     * The order of SimpleFlowChain (which needs the platform's start to be built): flows run one after another; when
     * one fails, it and the flows before it are rolled back, the last first, and the error handler is called.
     */
    static class Chain implements FlowTrigger, FlowRollback {
        private final List<Flow> flows;
        private final Deque<Flow> ran = new ArrayDeque<>();
        private final CountDownLatch finished = new CountDownLatch(1);
        private int next;
        private Flow current;
        private ErrorCode error;
        private volatile String outcome;

        Chain(List<Flow> flows) {
            this.flows = flows;
        }

        String start() throws InterruptedException {
            next();
            assertTrue(finished.await(5, TimeUnit.SECONDS));
            return outcome;
        }

        @Override
        public void next() {
            if (current != null) {
                ran.push(current);
            }
            if (next == flows.size()) {
                outcome = "done";
                finished.countDown();
                return;
            }
            current = flows.get(next++);
            current.run(this, new HashMap());
        }

        @Override
        public void fail(ErrorCode errorCode) {
            error = errorCode;
            ran.push(current);
            rollback();
        }

        @Override
        public void rollback() {
            if (ran.isEmpty()) {
                StringBuilder b = new StringBuilder();
                for (ErrorCode e = error; e != null; e = e.getCause()) {
                    b.append(e.getDetails()).append("; ");
                }
                outcome = b.toString();
                finished.countDown();
                return;
            }
            ran.pop().rollback(this, new HashMap());
        }

        @Override
        public void setError(ErrorCode error) {
        }

        @Override
        public void skipRestRollbacks() {
        }

        @Override
        public ErrorCode getErrorCode() {
            return error;
        }
    }

    // runs the platform's step, the adapter's flows for the spec, then optionally a platform step that fails; returns
    // "done" or the error's text with its causes
    private String operate(VmInstanceSpec spec, List<Flow> flows, ErrorCode laterFailure) throws InterruptedException {
        List<Flow> all = new ArrayList<>();
        all.add(platformStep(events, null));
        all.addAll(flows);
        if (laterFailure != null) {
            all.add(platformStep(events, laterFailure));
        }
        return new Chain(all).start();
    }

    private String operate(VmInstanceSpec spec) throws InterruptedException {
        return operate(spec, adapter.getAdditionalVmOperationFlows(spec), null);
    }

    @Test
    public void aStepRunsOnStartAndOnCreate() throws Exception {
        Step step = new Step("s", "Start", "NewCreate");
        adapter.add("p1", Collections.singletonList(step));
        assertEquals("done", operate(spec(VmOperation.Start)));
        assertEquals("vm1", step.vm.getUuid());
        // the VM as the operation sees it, on its destination
        assertEquals("host1", step.vm.getHostUuid());
        assertEquals("done", operate(spec(VmOperation.NewCreate)));
        assertEquals(Arrays.asList("platform.run", "s.run Start host1", "platform.run", "s.run NewCreate host1"), events);
    }

    @Test
    public void aStepNotListingTheOperationIsNotAdded() throws Exception {
        adapter.add("p1", Collections.singletonList(new Step("s", "NewCreate")));
        assertTrue(adapter.getAdditionalVmOperationFlows(spec(VmOperation.Start)).isEmpty());
        assertTrue(adapter.getAdditionalVmOperationFlows(spec(VmOperation.Stop)).isEmpty());
        assertEquals(1, adapter.getAdditionalVmOperationFlows(spec(VmOperation.NewCreate)).size());
    }

    @Test
    public void aFailedStepFailsTheOperationNamingThePlugin() throws Exception {
        Step step = new Step("s", "Start");
        step.failure = new ErrorCode("X", "failed", "the guest is not ready");
        adapter.add("p1", Collections.singletonList(step));
        assertEquals("feature plugin[p1] failed in VmOperationStep: the guest is not ready; the guest is not ready; ",
                operate(spec(VmOperation.Start)));
        // the chain rolled back, the failed step's rollback among them
        assertEquals(Arrays.asList("platform.run", "s.run Start host1", "s.rollback Start host1", "platform.rollback"), events);
    }

    // the platform's async safe aspect, woven into the call of the step, turns a throw into a failure of the step's
    // completion with an internal error made by its error facade
    private static void setAsyncSafeErrorFacade(Object errf) throws Exception {
        Object aspect = Class.forName("org.zstack.core.aspect.AsyncSafeAspect").getMethod("aspectOf").invoke(null);
        Field f = aspect.getClass().getDeclaredField("errf");
        f.setAccessible(true);
        f.set(aspect, errf);
    }

    @Test
    public void aThrowingStepFailsTheOperation() throws Exception {
        setAsyncSafeErrorFacade(Proxy.newProxyInstance(getClass().getClassLoader(), new Class[]{ErrorFacade.class},
                (proxy, method, args) -> new ErrorCode("SYS.1006", "internal error", (String) args[0])));
        try {
            // a proxy, as a plugin's class need not be woven
            adapter.add("p1", Collections.singletonList((VmOperationStep) Proxy.newProxyInstance(
                    getClass().getClassLoader(), new Class[]{VmOperationStep.class}, (proxy, method, args) -> {
                        switch (method.getName()) {
                            case "operations":
                                return Collections.singletonList("Start");
                            case "timeoutSeconds":
                                return 300;
                            case "rollback":
                                ((NoErrorCompletion) args[3]).done();
                                return null;
                            default:
                                throw new IllegalStateException("no guest agent");
                        }
                    })));
            String text = operate(spec(VmOperation.Start));
            assertTrue(text, text.startsWith("feature plugin[p1] failed in VmOperationStep: ") && text.contains("no guest agent"));
            assertEquals(Arrays.asList("platform.run", "platform.rollback"), events);
        } finally {
            setAsyncSafeErrorFacade(null);
        }
    }

    // a step of a plugin listing Start whose run, or rollback, throws; a proxy, as a plugin's class need not be woven
    private static VmOperationStep throwing(RuntimeException e, boolean inRollback) {
        return (VmOperationStep) Proxy.newProxyInstance(TestVmOperationStepAdapter.class.getClassLoader(),
                new Class[]{VmOperationStep.class}, (proxy, method, args) -> {
                    switch (method.getName()) {
                        case "operations":
                            return Collections.singletonList("Start");
                        case "timeoutSeconds":
                            return 300;
                        case "run":
                            if (!inRollback) {
                                throw e;
                            }
                            ((Completion) args[3]).success();
                            return null;
                        case "rollback":
                            if (!inRollback) {
                                ((NoErrorCompletion) args[3]).done();
                                return null;
                            }
                            throw e;
                        default:
                            throw e;
                    }
                });
    }

    // the chain of operate(spec), with the platform's async safe aspect able to make its errors
    private Chain operateWithAspect(VmInstanceSpec spec, ErrorCode laterFailure) throws Exception {
        setAsyncSafeErrorFacade(Proxy.newProxyInstance(getClass().getClassLoader(), new Class[]{ErrorFacade.class},
                (proxy, method, args) -> new ErrorCode("SYS.1006", "internal error", (String) args[0])));
        try {
            List<Flow> all = new ArrayList<>();
            all.add(platformStep(events, null));
            all.addAll(adapter.getAdditionalVmOperationFlows(spec));
            if (laterFailure != null) {
                all.add(platformStep(events, laterFailure));
            }
            Chain chain = new Chain(all);
            chain.start();
            return chain;
        } finally {
            setAsyncSafeErrorFacade(null);
        }
    }

    @Test
    public void aThrowNamesTheExceptionNotTheMethod() throws Exception {
        RuntimeException thrown = new RuntimeException("no guest agent");
        adapter.add("p1", Collections.singletonList(throwing(thrown, false)));
        String[] outcome = new String[1];
        List<Object[]> logged = TestVmMigrationCheckAdapter.warnsOf(FeaturePluginHookCalls.class.getName(),
                () -> outcome[0] = operateWithAspect(spec(VmOperation.Start), null).outcome);
        // the throw is logged once, with its stack trace, as the synchronous hooks log theirs
        assertEquals(1, logged.size());
        String line = (String) logged.get(0)[0];
        assertTrue(line, line.startsWith("VmOperationStep p1-") && line.endsWith(" of feature plugin p1 for Start of"
                + " vm[uuid:vm1] on host[uuid:host1] failed"));
        assertSame(thrown, logged.get(0)[1]);
        String text = outcome[0];
        assertEquals("feature plugin[p1] failed in VmOperationStep: java.lang.RuntimeException: no guest agent; "
                + "java.lang.RuntimeException: no guest agent; ", text);
        assertFalse(text, text.contains("lambda$"));

        // a rollback that throws is logged with the same text
        adapter.remove("p1");
        RuntimeException thrownInRollback = new RuntimeException("no guest agent");
        adapter.add("p2", Collections.singletonList(throwing(thrownInRollback, true)));
        List<String> warns = Collections.synchronizedList(new ArrayList<>());
        String loggerName = VmOperationStepAdapter.class.getName();
        org.apache.logging.log4j.core.Logger logger = (org.apache.logging.log4j.core.Logger) LogManager.getLogger(loggerName);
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
        Configurator.setLevel(loggerName, Level.INFO);
        try {
            logged = TestVmMigrationCheckAdapter.warnsOf(FeaturePluginHookCalls.class.getName(), () -> {
                assertEquals("later; ", operateWithAspect(spec(VmOperation.Start), new ErrorCode("X", "failed", "later")).outcome);
                return null;
            });
        } finally {
            logger.removeAppender(appender);
            Configurator.setLevel(loggerName, level);
        }
        assertEquals(warns.toString(), 1, warns.size());
        assertTrue(warns.get(0), warns.get(0).endsWith(
                "failed, the operation's rollback goes on: java.lang.RuntimeException: no guest agent"));
        assertEquals(1, logged.size());
        line = (String) logged.get(0)[0];
        assertTrue(line, line.startsWith("VmOperationStep p2-") && line.contains("-rollback of feature plugin p2 for Start")
                && line.endsWith(" failed"));
        assertSame(thrownInRollback, logged.get(0)[1]);
    }

    @Test
    public void aPlatformErrorKeepsItsText() throws Exception {
        ErrorCode failure = new ErrorCode("X", "failed", "the guest is not ready");
        adapter.add("p1", Collections.singletonList(throwing(new OperationFailureException(failure), false)));
        Chain chain = operateWithAspect(spec(VmOperation.Start), null);
        assertEquals("feature plugin[p1] failed in VmOperationStep: the guest is not ready",
                chain.getErrorCode().getDetails());
        assertSame(failure, chain.getErrorCode().getCause());
    }

    @Test
    public void theCauseIsLocalizedAsItsText() throws Exception {
        adapter.add("p1", Collections.singletonList(throwing(new RuntimeException("no guest agent"), false)));
        ErrorCode error = operateWithAspect(spec(VmOperation.Start), null).getErrorCode();
        TestVmMigrationCheckAdapter.platformTexts("../conf").localizeErrorCode(error, "zh_CN");
        assertEquals("java.lang.RuntimeException: no guest agent", error.getCause().getMessage());
    }

    @Test
    public void aStepPastItsBoundFailsTheStartAndRollsBack() throws Exception {
        Step step = new Step("s", "Start");
        step.timeoutSeconds = 1;
        step.silent = true;
        adapter.add("p1", Collections.singletonList(step));
        long start = System.currentTimeMillis();
        String text = operate(spec(VmOperation.Start));
        long took = System.currentTimeMillis() - start;
        assertTrue(String.valueOf(took), took >= 900 && took < 2000);
        assertEquals("feature plugin[p1] failed in VmOperationStep: did not finish in 1 s; ", text);
        assertEquals(Arrays.asList("platform.run", "s.run Start host1", "s.rollback Start host1", "platform.rollback"), events);
    }

    @Test
    public void aLaterFailureCallsTheStepsRollback() throws Exception {
        Step step = new Step("s", "Start");
        adapter.add("p1", Collections.singletonList(step));
        VmInstanceSpec spec = spec(VmOperation.Start);
        String text = operate(spec, adapter.getAdditionalVmOperationFlows(spec), new ErrorCode("X", "failed", "later"));
        assertEquals("later; ", text);
        assertEquals(Arrays.asList("platform.run", "s.run Start host1", "platform.fail", "platform.rollback",
                "s.rollback Start host1", "platform.rollback"), events);
    }

    @Test
    public void aStepWhosePluginLeftBeforeItBeganIsSkipped() throws Exception {
        Step step = new Step("s", "Start");
        adapter.add("p1", Collections.singletonList(step));
        VmInstanceSpec spec = spec(VmOperation.Start);
        // the operation took the step when it was built; the plugin is unloaded (or upgraded) before the step begins
        List<Flow> flows = adapter.getAdditionalVmOperationFlows(spec);
        adapter.remove("p1");
        adapter.add("p1", Collections.singletonList(new Step("new", "NewCreate")));
        String text = operate(spec, flows, new ErrorCode("X", "failed", "later"));
        assertEquals("later; ", text);
        // neither run nor rolled back
        assertEquals(Arrays.asList("platform.run", "platform.fail", "platform.rollback", "platform.rollback"), events);
    }

    @Test
    public void aStepWhosePluginLeftWhileItWaitedForItsTurnIsSkippedWithALogLine() throws Exception {
        List<String> logged = Collections.synchronizedList(new ArrayList<>());
        String loggerName = FeaturePluginHookCalls.class.getName();
        org.apache.logging.log4j.core.Logger logger = (org.apache.logging.log4j.core.Logger) LogManager.getLogger(loggerName);
        Level level = logger.getLevel();
        Appender appender = new AbstractAppender("test-" + loggerName, null, null, true, Property.EMPTY_ARRAY) {
            @Override
            public void append(LogEvent event) {
                logged.add(event.getMessage().getFormattedMessage());
            }
        };
        appender.start();
        logger.addAppender(appender);
        Configurator.setLevel(loggerName, Level.INFO);
        try {
            adapter.add("p1", Collections.singletonList(new Step("s", "Start")));
            VmInstanceSpec spec = spec(VmOperation.Start);
            List<Flow> flows = adapter.getAdditionalVmOperationFlows(spec);
            // the plugin is unloaded after the step began and was queued, before its turn
            beforeTurn = () -> adapter.remove("p1");
            String text = operate(spec, flows, new ErrorCode("X", "failed", "later"));
            assertEquals("later; ", text);
            // neither run nor rolled back
            assertEquals(Arrays.asList("platform.run", "platform.fail", "platform.rollback", "platform.rollback"), events);
            assertTrue(logged.toString(), logged.stream().anyMatch(l -> l.contains("feature plugin p1")
                    && l.contains("for Start of vm[uuid:vm1]") && l.contains("is not called")));
        } finally {
            logger.removeAppender(appender);
            Configurator.setLevel(loggerName, level);
        }
    }

    @Test
    public void aRunningStepWhosePluginLeavesFinishes() throws Exception {
        CountDownLatch running = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        Step step = new Step("s", "Start") {
            @Override
            public void run(VmInstanceInventory vm, String operation, String destHostUuid, Completion completion) {
                events.add("s.run");
                running.countDown();
                try {
                    release.await();
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
                completion.success();
            }
        };
        adapter.add("p1", Collections.singletonList(step));
        VmInstanceSpec spec = spec(VmOperation.Start);
        List<Flow> flows = adapter.getAdditionalVmOperationFlows(spec);
        pool.submit(() -> {
            running.await();
            // the uninstall does not wait for the step
            adapter.remove("p1");
            release.countDown();
            return null;
        });
        assertEquals("done", operate(spec, flows, null));
        assertEquals(Arrays.asList("platform.run", "s.run"), events);
    }

    @Test
    public void aStepListingNoOperationFailsTheLoad() throws Exception {
        try {
            adapter.add("p1", Collections.singletonList(new Step("s")));
            fail("loaded a step listing no operation");
        } catch (RuntimeException e) {
            assertTrue(e.getMessage(), e.getMessage().contains("feature plugin p1") && e.getMessage().contains("no operation"));
        }
        assertTrue(adapter.getAdditionalVmOperationFlows(spec(VmOperation.Start)).isEmpty());
    }

    @Test
    public void aBoundOutOfRangeFailsTheLoad() throws Exception {
        for (int bound : new int[]{0, 1801}) {
            Step step = new Step("s", "Start");
            step.timeoutSeconds = bound;
            try {
                adapter.add("p1", Collections.singletonList(step));
                fail("loaded with a bound of " + bound);
            } catch (RuntimeException e) {
                assertTrue(e.getMessage(), e.getMessage().contains("feature plugin p1")
                        && e.getMessage().contains(String.valueOf(bound)));
            }
        }
        assertTrue(adapter.getAdditionalVmOperationFlows(spec(VmOperation.Start)).isEmpty());
    }

    @Test
    public void noStepLeavesTheOperationAsItIs() throws Exception {
        for (VmOperation op : new VmOperation[]{VmOperation.Start, VmOperation.NewCreate}) {
            assertTrue(adapter.getAdditionalVmOperationFlows(spec(op)).isEmpty());
            assertTrue(adapter.getBeforeFormalWorkFlows(spec(op)).isEmpty());
            assertTrue(adapter.getAfterFormalWorkFlows(spec(op)).isEmpty());
        }
        adapter.add("p1", Collections.singletonList(new Step("s", "Start", "NewCreate")));
        adapter.remove("p1");
        assertTrue(adapter.getAdditionalVmOperationFlows(spec(VmOperation.Start)).isEmpty());
        assertTrue(adapter.getAdditionalVmOperationFlows(spec(VmOperation.NewCreate)).isEmpty());
    }
}
