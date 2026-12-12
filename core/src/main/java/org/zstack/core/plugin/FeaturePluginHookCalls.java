package org.zstack.core.plugin;

import org.zstack.core.thread.Task;
import org.zstack.core.thread.ThreadFacade;
import org.zstack.core.thread.ThreadFacadeImpl;
import org.zstack.header.core.Completion;
import org.zstack.header.errorcode.ErrorCode;
import org.zstack.header.errorcode.OperationFailureException;
import org.zstack.utils.Utils;
import org.zstack.utils.logging.CLogger;

import java.math.BigDecimal;
import java.util.IdentityHashMap;
import java.util.Map;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;

import static org.zstack.core.Platform.operr;
import static org.zstack.utils.clouderrorcode.CloudOperationsErrorCode.ORG_ZSTACK_PLUGIN_SDK_10002;

/**
 * Runs the calls of one kind of feature plugin hook, the contract interface hookInterface names, with a time bound,
 * for the platform adapter that calls it. A call that throws, fails or runs past its bound gives the failure naming
 * the plugin. A call past its bound is not interrupted; while it has not ended, a new call of the same hook fails at
 * once, so a hook that hangs holds at most one thread of the platform. Its late end is logged once and frees the hook.
 * Platform internal, not part of the plugin contract.
 */
public class FeaturePluginHookCalls {
    private static final CLogger logger = Utils.getLogger(FeaturePluginHookCalls.class);
    public static final String EARLIER_CALL = "an earlier call has not finished";

    private static final int RUNNING = 0;
    private static final int ENDED = 1;
    private static final int PAST_BOUND = 2;
    private static final int ENDED_LATE = 3;

    private final String hookInterface;
    // hook -> its calls still running past their bound; by identity, a plugin's bean may define equals
    private final Map<Object, Integer> outstanding = new IdentityHashMap<>();

    public FeaturePluginHookCalls(String hookInterface) {
        this.hookInterface = hookInterface;
    }

    private synchronized boolean isOutstanding(Object hook) {
        return outstanding.containsKey(hook);
    }

    private synchronized void pastBound(Object hook) {
        outstanding.merge(hook, 1, Integer::sum);
    }

    private synchronized void ended(Object hook) {
        outstanding.computeIfPresent(hook, (k, n) -> n == 1 ? null : n - 1);
    }

    // overridden by tests, which make errors without the platform's error facade
    protected ErrorCode error(String fmt, Object... args) {
        return operr(ORG_ZSTACK_PLUGIN_SDK_10002, fmt, args);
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

    public ErrorCode failure(String pluginId, String cause) {
        return error("feature plugin[%s] failed in %s: %s", pluginId, hookInterface, cause);
    }

    private static String bound(long boundMillis) {
        return String.format("did not finish in %s s", BigDecimal.valueOf(boundMillis, 3).stripTrailingZeros().toPlainString());
    }

    private String what(String pluginId, Object hook) {
        return String.format("%s %s of feature plugin %s", hookInterface, hook.getClass().getName(), pluginId);
    }

    /**
     * Runs fn on a thread of the platform's pool and waits for it at most boundMillis.
     *
     * @return what fn returns
     * @throws OperationFailureException with the failure naming the plugin when fn throws, runs past the bound, or an
     * earlier call of the hook has not ended
     */
    public <T> T call(ThreadFacade thdf, String pluginId, Object hook, long boundMillis, Callable<T> fn) {
        if (isOutstanding(hook)) {
            throw new OperationFailureException(failure(pluginId, EARLIER_CALL));
        }
        String what = what(pluginId, hook);
        AtomicInteger state = new AtomicInteger(RUNNING);
        Future<T> f = thdf.submit(new Task<T>() {
            @Override
            public T call() throws Exception {
                Throwable thrown = null;
                try {
                    return fn.call();
                } catch (Throwable t) {
                    thrown = t;
                    throw t;
                } finally {
                    if (!state.compareAndSet(RUNNING, ENDED)) {
                        ended(hook);
                        logger.warn(String.format("%s ended after its bound%s; the result is ignored", what,
                                thrown == null ? "" : String.format(" (%s)", thrown)));
                    }
                }
            }

            @Override
            public String getName() {
                return what;
            }
        });
        try {
            try {
                return f.get(boundMillis, TimeUnit.MILLISECONDS);
            } catch (TimeoutException e) {
                pastBound(hook);
                if (state.compareAndSet(RUNNING, PAST_BOUND)) {
                    throw new OperationFailureException(failure(pluginId, bound(boundMillis)));
                }
                // it ended just now
                ended(hook);
                return f.get();
            }
        } catch (ExecutionException e) {
            Throwable cause = e.getCause() == null ? e : e.getCause();
            logger.warn(String.format("%s failed", what), cause);
            throw new OperationFailureException(failure(pluginId, cause.toString()));
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new OperationFailureException(failure(pluginId, e.toString()));
        }
    }

    /**
     * Calls fn with a completion the hook answers, and answers done with the first of: the hook's success, its failure,
     * its throw, or the bound passing (a timer of thdf). done fails with the failure naming the plugin; it fails at once
     * when an earlier call of the hook has not ended.
     */
    public void call(ThreadFacade thdf, String pluginId, Object hook, long boundMillis, Consumer<Completion> fn,
                     Completion done) {
        if (isOutstanding(hook)) {
            done.fail(failure(pluginId, EARLIER_CALL));
            return;
        }
        String what = what(pluginId, hook);
        AtomicInteger state = new AtomicInteger(RUNNING);
        ThreadFacadeImpl.TimeoutTaskReceipt[] timer = new ThreadFacadeImpl.TimeoutTaskReceipt[1];
        // the first answer, throw or timeout decides; a later one is logged and ignored
        BooleanSupplier decide = () -> {
            if (state.compareAndSet(RUNNING, ENDED)) {
                if (timer[0] != null) {
                    timer[0].cancel();
                }
                return true;
            }
            if (state.compareAndSet(PAST_BOUND, ENDED_LATE)) {
                ended(hook);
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
            pastBound(hook);
            if (state.compareAndSet(RUNNING, PAST_BOUND)) {
                done.fail(failure(pluginId, bound(boundMillis)));
            } else {
                ended(hook);
            }
        }, TimeUnit.MILLISECONDS, boundMillis);
        try {
            fn.accept(completion);
        } catch (Throwable t) {
            logger.warn(String.format("%s failed", what), t);
            if (decide.getAsBoolean()) {
                done.fail(failure(pluginId, t.toString()));
            }
        }
    }
}
