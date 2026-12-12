package org.zstack.kvm;

import org.springframework.beans.factory.annotation.Autowired;
import org.zstack.core.asyncbatch.While;
import org.zstack.core.componentloader.PluginRegistry;
import org.zstack.core.plugin.FeaturePlugins;
import org.zstack.core.thread.ThreadFacade;
import org.zstack.core.thread.ThreadFacadeImpl;
import org.zstack.header.core.Completion;
import org.zstack.header.core.WhileCompletion;
import org.zstack.header.core.WhileDoneCompletion;
import org.zstack.header.core.workflow.Flow;
import org.zstack.header.core.workflow.FlowTrigger;
import org.zstack.header.core.workflow.NoRollbackFlow;
import org.zstack.header.errorcode.ErrorCode;
import org.zstack.header.errorcode.ErrorCodeList;
import org.zstack.header.plugin.sdk.HostConnectContext;
import org.zstack.header.plugin.sdk.HostConnectHook;
import org.zstack.utils.Utils;
import org.zstack.utils.logging.CLogger;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.zstack.core.Platform.operr;
import static org.zstack.utils.clouderrorcode.CloudOperationsErrorCode.ORG_ZSTACK_PLUGIN_SDK_10001;

/**
 * Calls the {@link HostConnectHook}s of feature plugins while a KVM host connects, one after another. A hook that has
 * not answered within HOOK_BOUND_SECONDS fails the connect; its later answer is ignored.
 */
public class KvmHostConnectHookAdapter implements KVMHostConnectExtensionPoint {
    private static final CLogger logger = Utils.getLogger(KvmHostConnectHookAdapter.class);

    @Autowired
    private PluginRegistry pluginRgty;
    @Autowired
    private ThreadFacade thdf;

    public static final long HOOK_BOUND_SECONDS = 30;
    private long boundSeconds = HOOK_BOUND_SECONDS;

    // package-private: the tests shorten the bound
    void setBoundSeconds(long boundSeconds) {
        this.boundSeconds = boundSeconds;
    }

    // package-private: the tests make errors without the platform's error facade
    ErrorCode error(String fmt, Object... args) {
        return operr(ORG_ZSTACK_PLUGIN_SDK_10001, fmt, args);
    }

    private static String pluginIdOf(Object hook) {
        String id = FeaturePlugins.pluginIdOf(hook.getClass());
        return id == null ? hook.getClass().getSimpleName() : id;
    }

    private static boolean decide(AtomicBoolean decided, ThreadFacadeImpl.TimeoutTaskReceipt timer) {
        if (!decided.compareAndSet(false, true)) {
            return false;
        }
        if (timer != null) {
            timer.cancel();
        }
        return true;
    }

    private void failed(HostConnectHook hook, WhileCompletion com, ErrorCode cause) {
        ErrorCode err = error("feature plugin[%s] failed in %s", pluginIdOf(hook), "HostConnectHook");
        err.setCause(cause);
        com.addError(err);
        com.allDone();
    }

    @Override
    public Flow createKvmHostConnectingFlow(KVMHostConnectedContext context) {
        return new NoRollbackFlow() {
            String __name__ = "call-host-connect-hooks-of-feature-plugins";

            @Override
            public void run(FlowTrigger trigger, Map data) {
                if (context.getFeaturePlugins() != null) {
                    context.getFeaturePlugins().forEach((id, status) -> {
                        if (!"Loaded".equals(status.get("status"))) {
                            logger.warn(String.format("the kvmagent part of feature plugin[%s] on host[uuid:%s] is %s: %s",
                                    id, context.getInventory().getUuid(), status.get("status"), status.get("error")));
                        }
                    });
                }

                HostConnectContext ctx = new HostConnectContext(context.getInventory(), context.isNewAddedHost(),
                        context.getPluginFacts(), context.getFeaturePlugins());
                List<HostConnectHook> hooks = new ArrayList<>(pluginRgty.getExtensionList(HostConnectHook.class));
                hooks.sort(Comparator.comparing(h -> h.getClass().getName()));
                new While<>(hooks).each((hook, com) -> {
                    // the hook's answer or the bound, whichever comes first, decides; what comes later is ignored
                    AtomicBoolean decided = new AtomicBoolean();
                    ThreadFacadeImpl.TimeoutTaskReceipt[] timer = new ThreadFacadeImpl.TimeoutTaskReceipt[1];
                    Runnable late = () -> logger.warn(String.format("HostConnectHook of feature plugin[%s] answered"
                            + " after the connect of host[uuid:%s] went on without it; the answer is ignored",
                            pluginIdOf(hook), context.getInventory().getUuid()));
                    Completion completion = new Completion(com) {
                        @Override
                        public void success() {
                            if (!decide(decided, timer[0])) {
                                late.run();
                                return;
                            }
                            com.done();
                        }

                        @Override
                        public void fail(ErrorCode errorCode) {
                            if (!decide(decided, timer[0])) {
                                late.run();
                                return;
                            }
                            failed(hook, com, errorCode);
                        }
                    };
                    timer[0] = thdf.submitTimeoutTask(() -> {
                        if (decided.compareAndSet(false, true)) {
                            failed(hook, com, error("did not finish in %s s", boundSeconds));
                        }
                    }, TimeUnit.SECONDS, boundSeconds);
                    try {
                        hook.onConnecting(ctx, completion);
                    } catch (Throwable t) {
                        logger.warn(String.format("HostConnectHook of feature plugin[%s] failed", pluginIdOf(hook)), t);
                        completion.fail(error("%s", t.toString()));
                    }
                }).run(new WhileDoneCompletion(trigger) {
                    @Override
                    public void done(ErrorCodeList errorCodeList) {
                        if (!errorCodeList.getCauses().isEmpty()) {
                            trigger.fail(errorCodeList.getCauses().get(0));
                            return;
                        }
                        trigger.next();
                    }
                });
            }
        };
    }
}
