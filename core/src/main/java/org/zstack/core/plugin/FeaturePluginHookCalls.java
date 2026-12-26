package org.zstack.core.plugin;

import org.zstack.core.thread.SyncTask;
import org.zstack.core.thread.Task;
import org.zstack.core.thread.ThreadFacade;
import org.zstack.core.thread.ThreadFacadeImpl;
import org.zstack.header.core.Completion;
import org.zstack.header.errorcode.ErrorCode;
import org.zstack.header.errorcode.ErrorCodeList;
import org.zstack.header.errorcode.OperationFailureException;
import org.zstack.header.managementnode.ManagementNodeCanonicalEvent;
import org.zstack.utils.Utils;
import org.zstack.utils.logging.CLogger;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Callable;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;
import java.util.function.Supplier;

import static org.zstack.core.Platform.operr;
import static org.zstack.utils.clouderrorcode.CloudOperationsErrorCode.ORG_ZSTACK_PLUGIN_SDK_10002;
import static org.zstack.utils.clouderrorcode.CloudOperationsErrorCode.ORG_ZSTACK_PLUGIN_SDK_10003;

/**
 * Runs the calls of one kind of feature plugin hook, the contract interface hookInterface names, with a time bound,
 * for the platform adapter that calls it. Each call of a hook runs as a task of ThreadFacade.syncSubmit whose sync
 * signature is the hook's (one per hook and per load of its plugin) and whose sync level is CONCURRENT_CALLS: at most
 * that many calls of one hook run at a time, the others wait in that queue without a thread, and a hook that hangs holds
 * at most that many threads of the platform. A caller's bound counts from its call, its wait in the queue included; a
 * call whose caller has stopped waiting, or whose hook was unloaded meanwhile, does not run the hook when its turn
 * comes. A call that throws, fails or runs past its bound gives the failure naming the plugin; a call past its bound is
 * not interrupted, its late end is logged once, and with hangingLimit of them new calls of the same hook fail at once
 * until one ends. In the form callOrPass a call without an answer in time does not fail: what the hook was asked about
 * goes on without it. In the form callOrRefuse it fails with an error of the caller's, for the user to read. Both mark
 * the plugin as not responding.
 * Platform internal, not part of the plugin contract.
 */
public class FeaturePluginHookCalls {
    private static final CLogger logger = Utils.getLogger(FeaturePluginHookCalls.class);
    public static final String EARLIER_CALL = "an earlier call has not finished";
    public static final int CONCURRENT_CALLS = 4;
    // at most one alarm of a plugin in this time
    private static final long ALARM_INTERVAL = TimeUnit.MINUTES.toNanos(10);
    // plugin id -> when its last alarm went out, for the hooks of every kind
    private static final Map<String, Long> alarms = new ConcurrentHashMap<>();

    private static final int QUEUED = 0;
    private static final int STARTED = 1;
    private static final int ENDED = 2;
    private static final int PAST_BOUND = 3;
    private static final int ENDED_LATE = 4;
    private static final int ABANDONED = 5;

    private final String hookInterface;
    private final int hangingLimit;
    // the key of a hook (one per hook and per load) -> its calls still running past their bound
    private final Map<String, Integer> outstanding = new HashMap<>();

    // for code that is never begun again while a call of it hangs
    public FeaturePluginHookCalls(String hookInterface) {
        this(hookInterface, 1);
    }

    /**
     * @param hangingLimit CONCURRENT_CALLS for a hook asked about one VM, host, volume or the like at a time: a call that
     * hangs for one of them takes a place, the hook is still called for the others
     */
    public FeaturePluginHookCalls(String hookInterface, int hangingLimit) {
        this.hookInterface = hookInterface;
        this.hangingLimit = hangingLimit;
    }

    private synchronized boolean isOutstanding(String key) {
        return outstanding.getOrDefault(key, 0) >= hangingLimit;
    }

    private synchronized void pastBound(String key) {
        outstanding.merge(key, 1, Integer::sum);
    }

    private synchronized void ended(String pluginId, String key) {
        if (outstanding.computeIfPresent(key, (k, n) -> n == 1 ? null : n - 1) == null) {
            FeaturePlugins.notResponding(pluginId, key, null);
        }
    }

    // overridden by tests, which make errors without the platform's error facade
    protected ErrorCode error(String fmt, Object... args) {
        return operr(ORG_ZSTACK_PLUGIN_SDK_10002, fmt, args);
    }

    // overridden by tests, which make errors without the platform's error facade
    protected ErrorCode codedError(String globalErrorCode, String fmt, Object... args) {
        return operr(globalErrorCode, fmt, args);
    }

    /**
     * @return the error of a hook that threw t, its text t.toString() (e.g. "java.lang.RuntimeException: message").
     * An adapter calling a hook that takes a completion throws it as an OperationFailureException from the body of
     * its call: the platform's async safe aspect, woven into that call (any method with a completion parameter, a
     * lambda's too), passes such an error on, where it would turn another throw into a text naming the call's method
     */
    public ErrorCode cause(Throwable t) {
        return codedError(ORG_ZSTACK_PLUGIN_SDK_10003, "%s", t.toString());
    }

    /**
     * cause(t), the throw logged first with its stack trace as a call of the synchronous form logs it: for an
     * adapter's call of a hook that takes a completion, which catches the throw itself
     *
     * @param key and forWhat: as given to the call
     */
    public ErrorCode cause(Throwable t, String pluginId, String key, String forWhat) {
        logger.warn(String.format("%s failed", what(pluginId, key, forWhat)), t);
        return cause(t);
    }

    /**
     * @return the error of a hook of the plugin that failed for the cause, rendered "feature plugin[&lt;id&gt;] failed
     * in &lt;hook interface&gt;: &lt;cause&gt;"; the hook's own error is kept as its cause
     */
    public ErrorCode failure(String pluginId, ErrorCode cause) {
        ErrorCode err = failure(pluginId, cause == null ? "null" : cause.getReadableDetails());
        err.setCause(cause);
        return err;
    }

    /**
     * @return failure(pluginId, cause) made of the errors causes. It has no text of its own in any language, so a user
     * reads the first of them, while its details name the plugin
     */
    public ErrorCode failure(String pluginId, String cause, List<ErrorCode> causes) {
        return codedError(null, "feature plugin[%s] failed in %s: %s", pluginId, hookInterface, cause)
                .causedBy(new ArrayList<>(causes));
    }

    /**
     * @return the error of a hook of the plugin that refused, as the plugin wrote it, in an object of the platform: the
     * plugin may give the same object each time, and a class of the plugin's would hold its class loader. For an error
     * without a text the failure naming the plugin
     */
    public ErrorCode refusal(String pluginId, ErrorCode error) {
        if (error == null || error.getDetails() == null && error.getDescription() == null
                && error.getGlobalErrorCode() == null) {
            return failure(pluginId, "refused without a reason");
        }
        return error.getClass() == ErrorCodeList.class ? error.copy() : new ErrorCode(error);
    }

    /**
     * @return an error in words for the user, whose first argument is the name the plugin list shows for the plugin
     */
    public ErrorCode forUser(String globalErrorCode, String fmt, String pluginId, Object... args) {
        List<Object> all = new ArrayList<>();
        all.add(FeaturePlugins.nameOf(pluginId));
        Collections.addAll(all, args);
        return codedError(globalErrorCode, fmt, all.toArray());
    }

    public ErrorCode failure(String pluginId, String cause) {
        return error("feature plugin[%s] failed in %s: %s", pluginId, hookInterface, cause);
    }

    private static String bound(long boundMillis) {
        return String.format("did not finish in %s s", BigDecimal.valueOf(boundMillis, 3).stripTrailingZeros().toPlainString());
    }

    private String what(String pluginId, String key, String forWhat) {
        return String.format("%s %s of feature plugin %s %s", hookInterface, key, pluginId, forWhat);
    }

    private SyncTask<Void> task(String key, String what, Runnable run) {
        return new SyncTask<Void>() {
            @Override
            public Void call() {
                run.run();
                return null;
            }

            @Override
            public String getName() {
                return what;
            }

            @Override
            public String getSyncSignature() {
                return String.format("feature-plugin-hook-%s-%s", hookInterface, key);
            }

            @Override
            public int getSyncLevel() {
                return CONCURRENT_CALLS;
            }
        };
    }

    /**
     * For synchronous operations which use the loaded plugin's resources. Count the
     * worker, not its waiting caller: even a timed-out call must release its owner.
     */
    public <T> T callOwned(ThreadFacade thdf, LoadedFeaturePlugin owner, String key, String forWhat,
                           BooleanSupplier loaded, long boundMillis, Callable<T> fn) {
        return call(thdf, owner.getId(), key, forWhat, loaded, boundMillis, () -> {
            if (!owner.enterCall()) {
                throw new IllegalStateException("feature plugin is not accepting calls");
            }
            try {
                return fn.call();
            } finally {
                owner.leaveCall();
            }
        });
    }

    /**
     * Runs fn as a call of the hook and waits for it at most boundMillis from now.
     *
     * @param key one per hook and per load of its plugin: names its queue and its calls past their bound
     * @param forWhat what the call is for, in the log lines (e.g. "for /vm/start on host[uuid:...]")
     * @param loaded whether the hook is still loaded, asked when the call's turn comes
     * @return what fn returns; null when the hook was unloaded before its turn
     * @throws OperationFailureException with the failure naming the plugin when fn throws, the bound passes, or
     * hangingLimit earlier calls of the hook have run past their bound and not ended
     */
    public <T> T call(ThreadFacade thdf, String pluginId, String key, String forWhat, BooleanSupplier loaded,
                      long boundMillis, Callable<T> fn) {
        return call(thdf, pluginId, key, forWhat, loaded, boundMillis, fn, null);
    }

    /**
     * call(), for a hook whose silence is no refusal: where call() fails for want of an answer it returns null, with a
     * line in the log. A throw of fn still fails.
     */
    public <T> T callOrPass(ThreadFacade thdf, String pluginId, String key, String forWhat, BooleanSupplier loaded,
                            long boundMillis, Callable<T> fn) {
        return call(thdf, pluginId, key, forWhat, loaded, boundMillis, fn,
                cause -> passed(thdf, pluginId, key, forWhat, loaded, boundMillis, cause));
    }

    /**
     * callOrPass(), for a hook without whose answer the operation must not go on: it fails with the error refusal gives.
     * A hook unloaded meanwhile is asked nothing any more, and the operation goes on.
     */
    public <T> T callOrRefuse(ThreadFacade thdf, String pluginId, String key, String forWhat, BooleanSupplier loaded,
                              long boundMillis, Callable<T> fn, Supplier<ErrorCode> refusal) {
        return call(thdf, pluginId, key, forWhat, loaded, boundMillis, fn, cause -> {
            if (!loaded.getAsBoolean()) {
                return;
            }
            logger.warn(String.format("%s gave no answer, the operation is refused: %s", what(pluginId, key, forWhat), cause));
            notResponding(thdf, pluginId, key, loaded, boundMillis, cause);
            throw new OperationFailureException(refusal.get());
        });
    }

    // the log names every operation that goes on
    private void passed(ThreadFacade thdf, String pluginId, String key, String forWhat, BooleanSupplier loaded,
                        long boundMillis, String cause) {
        logger.warn(String.format("%s gave no answer, the operation goes on without it: %s", what(pluginId, key, forWhat), cause));
        notResponding(thdf, pluginId, key, loaded, boundMillis, cause);
    }

    // the plugin's state says until the call ends that it hangs
    private void notResponding(ThreadFacade thdf, String pluginId, String key, BooleanSupplier loaded, long boundMillis,
                               String cause) {
        // a call of a package unloaded meanwhile says nothing about the one loaded since
        if (!loaded.getAsBoolean()) {
            return;
        }
        synchronized (this) {
            if (outstanding.containsKey(key)) {
                FeaturePlugins.notResponding(pluginId, key, hookInterface + " " + bound(boundMillis));
            }
        }
        // once for the call that hangs, not for the operations that ask meanwhile
        boolean[] due = new boolean[1];
        if (pluginId != null && !EARLIER_CALL.equals(cause)) {
            long now = System.nanoTime();
            alarms.compute(pluginId, (id, last) -> (due[0] = last == null || now - last >= ALARM_INTERVAL) ? now : last);
        }
        if (due[0]) {
            alarm(thdf, pluginId);
        }
    }

    // on a thread of its own: an operation waits for no alarm
    private void alarm(ThreadFacade thdf, String pluginId) {
        thdf.submit(new Task<Void>() {
            @Override
            public Void call() {
                fire(pluginId);
                return null;
            }

            @Override
            public String getName() {
                return "feature-plugin-not-responding-" + pluginId;
            }
        });
    }

    // overridden by tests, which have neither a node nor an event facade
    protected void fire(String pluginId) {
        FeaturePlugins.fire(ManagementNodeCanonicalEvent.FEATURE_PLUGIN_NOT_RESPONDING_PATH, pluginId);
    }

    private <T> T noAnswer(String pluginId, String cause, Consumer<String> pass) {
        if (pass == null) {
            throw new OperationFailureException(failure(pluginId, cause));
        }
        pass.accept(cause);
        return null;
    }

    // pass takes the cause when there is no answer and the operation goes on; null when that is a failure
    @SuppressWarnings("unchecked")
    private <T> T call(ThreadFacade thdf, String pluginId, String key, String forWhat, BooleanSupplier loaded,
                       long boundMillis, Callable<T> fn, Consumer<String> pass) {
        if (isOutstanding(key)) {
            return noAnswer(pluginId, EARLIER_CALL, pass);
        }
        String what = what(pluginId, key, forWhat);
        AtomicInteger state = new AtomicInteger(QUEUED);
        CountDownLatch finished = new CountDownLatch(1);
        Object[] result = new Object[1];
        Throwable[] thrown = new Throwable[1];
        thdf.syncSubmit(task(key, what, () -> {
            // the caller still waits: a caller that stopped waiting set ABANDONED first
            if (!state.compareAndSet(QUEUED, STARTED)) {
                return;
            }
            try {
                if (loaded.getAsBoolean()) {
                    result[0] = fn.call();
                } else {
                    logger.info(String.format("%s is not called: its hook was unloaded while the call waited for its turn", what));
                }
            } catch (Throwable t) {
                thrown[0] = t;
            } finally {
                if (state.compareAndSet(STARTED, ENDED)) {
                    finished.countDown();
                } else {
                    ended(pluginId, key);
                    logger.warn(String.format("%s ended after its bound%s; the result is ignored", what,
                            thrown[0] == null ? "" : String.format(" (%s)", thrown[0])));
                }
            }
        }));
        String gaveUp = null;
        boolean interrupted = false;
        try {
            if (!finished.await(boundMillis, TimeUnit.MILLISECONDS)) {
                gaveUp = bound(boundMillis);
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            gaveUp = e.toString();
            interrupted = true;
        }
        if (gaveUp != null) {
            boolean waited = state.compareAndSet(QUEUED, ABANDONED);
            if (!waited) {
                pastBound(key);
            }
            if (waited || state.compareAndSet(STARTED, PAST_BOUND)) {
                // an interrupt stops the caller itself, not the hook
                Consumer<String> goesOn = interrupted ? null : pass;
                if (goesOn == null) {
                    logger.warn(String.format(waited ? "%s did not begin within its bound: %s" : "%s failed: %s", what, gaveUp));
                }
                return noAnswer(pluginId, gaveUp, goesOn);
            }
            // it ended just now
            ended(pluginId, key);
        }
        if (thrown[0] != null) {
            logger.warn(String.format("%s failed", what), thrown[0]);
            throw new OperationFailureException(failure(pluginId, thrown[0].toString()));
        }
        return (T) result[0];
    }

    /**
     * Calls fn with a completion the hook answers, as a call of the hook, and answers done with the first of: the
     * hook's success, its failure, its throw, or the bound passing from now (a timer of thdf). The caller does not wait
     * for fn to return. done fails with the failure naming the plugin; it fails at once when hangingLimit earlier calls
     * of the hook have run past their bound and not ended. A hook unloaded before its turn is not called: done succeeds.
     */
    public void call(ThreadFacade thdf, String pluginId, String key, String forWhat, BooleanSupplier loaded,
                     long boundMillis, Consumer<Completion> fn, Completion done) {
        call(thdf, pluginId, key, forWhat, loaded, boundMillis, fn, done, null);
    }

    /**
     * call(), for a hook whose silence is no refusal: where call() fails for want of an answer done succeeds, with a line
     * in the log. A failure or a throw of the hook still fails.
     */
    public void callOrPass(ThreadFacade thdf, String pluginId, String key, String forWhat, BooleanSupplier loaded,
                           long boundMillis, Consumer<Completion> fn, Completion done) {
        call(thdf, pluginId, key, forWhat, loaded, boundMillis, fn, done,
                cause -> passed(thdf, pluginId, key, forWhat, loaded, boundMillis, cause));
    }

    private void call(ThreadFacade thdf, String pluginId, String key, String forWhat, BooleanSupplier loaded,
                      long boundMillis, Consumer<Completion> fn, Completion done, Consumer<String> pass) {
        Consumer<String> noAnswer = cause -> {
            if (pass == null) {
                done.fail(failure(pluginId, cause));
            } else {
                pass.accept(cause);
                done.success();
            }
        };
        if (isOutstanding(key)) {
            noAnswer.accept(EARLIER_CALL);
            return;
        }
        String what = what(pluginId, key, forWhat);
        AtomicInteger state = new AtomicInteger(QUEUED);
        ThreadFacadeImpl.TimeoutTaskReceipt[] timer = new ThreadFacadeImpl.TimeoutTaskReceipt[1];
        // the first answer, throw or timeout decides; a later one is logged and ignored
        BooleanSupplier decide = () -> {
            if (state.compareAndSet(STARTED, ENDED)) {
                if (timer[0] != null) {
                    timer[0].cancel();
                }
                return true;
            }
            if (state.compareAndSet(PAST_BOUND, ENDED_LATE)) {
                ended(pluginId, key);
                logger.warn(String.format("%s answered after its bound; the answer is ignored", what));
            } else {
                logger.warn(String.format("%s answered more than once; the answer is ignored", what));
            }
            return false;
        };
        Completion completion = new Completion(done) {
            @Override
            public void success() {
                if (decide.getAsBoolean()) {
                    done.success();
                }
            }

            @Override
            public void fail(ErrorCode errorCode) {
                if (decide.getAsBoolean()) {
                    done.fail(failure(pluginId, errorCode));
                }
            }
        };
        timer[0] = thdf.submitTimeoutTask(() -> {
            String cause = bound(boundMillis);
            if (state.compareAndSet(QUEUED, ABANDONED)) {
                if (pass == null) {
                    logger.warn(String.format("%s did not begin within its bound: %s", what, cause));
                }
                noAnswer.accept(cause);
                return;
            }
            pastBound(key);
            if (state.compareAndSet(STARTED, PAST_BOUND)) {
                if (pass == null) {
                    logger.warn(String.format("%s failed: %s", what, cause));
                }
                noAnswer.accept(cause);
            } else {
                ended(pluginId, key);
            }
        }, TimeUnit.MILLISECONDS, boundMillis);
        thdf.syncSubmit(task(key, what, () -> {
            if (!state.compareAndSet(QUEUED, STARTED)) {
                return;
            }
            try {
                if (!loaded.getAsBoolean()) {
                    logger.info(String.format("%s is not called: its hook was unloaded while the call waited for its turn", what));
                    if (decide.getAsBoolean()) {
                        done.success();
                    }
                    return;
                }
                fn.accept(completion);
            } catch (Throwable t) {
                logger.warn(String.format("%s failed", what), t);
                if (decide.getAsBoolean()) {
                    done.fail(failure(pluginId, t.toString()));
                }
            }
        }));
    }
}
