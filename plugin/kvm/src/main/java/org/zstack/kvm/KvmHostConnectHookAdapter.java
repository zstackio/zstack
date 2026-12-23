package org.zstack.kvm;

import org.springframework.beans.factory.annotation.Autowired;
import org.zstack.core.asyncbatch.While;
import org.zstack.core.componentloader.PluginRegistry;
import org.zstack.core.plugin.FeaturePluginHookCalls;
import org.zstack.core.plugin.FeaturePlugins;
import org.zstack.core.thread.ThreadFacade;
import org.zstack.header.core.Completion;
import org.zstack.header.core.WhileDoneCompletion;
import org.zstack.header.core.workflow.Flow;
import org.zstack.header.core.workflow.FlowTrigger;
import org.zstack.header.core.workflow.NoRollbackFlow;
import org.zstack.header.errorcode.ErrorCode;
import org.zstack.header.errorcode.ErrorCodeList;
import org.zstack.header.errorcode.OperationFailureException;
import org.zstack.header.plugin.sdk.HostConnectContext;
import org.zstack.header.plugin.sdk.HostConnectHook;
import org.zstack.utils.Utils;
import org.zstack.utils.logging.CLogger;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;

/**
 * Calls the {@link HostConnectHook}s of feature plugins while a KVM host connects, one after another. A hook that fails
 * or throws fails the connect. Without the answer of a hook within HOOK_BOUND_SECONDS the connect goes on; a later answer
 * is ignored, and until it comes the hook is not called again (FeaturePluginHookCalls).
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
    FeaturePluginHookCalls calls = new FeaturePluginHookCalls("HostConnectHook", FeaturePluginHookCalls.CONCURRENT_CALLS);

    private static String pluginIdOf(Object hook) {
        String id = FeaturePlugins.pluginIdOf(hook.getClass());
        return id == null ? hook.getClass().getSimpleName() : id;
    }

    // one per hook and per load of its plugin (each load makes new beans), without keeping the bean reachable
    private static String keyOf(Object hook) {
        return String.format("%s-%s-%s", pluginIdOf(hook), hook.getClass().getName(),
                Integer.toHexString(System.identityHashCode(hook)));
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
                String forWhat = String.format("for host[uuid:%s]", ctx.hostUuid());
                new While<>(hooks).each((hook, com) -> calls.callOrPass(thdf, pluginIdOf(hook), keyOf(hook), forWhat,
                        // unloaded while the call waited for its turn
                        () -> pluginRgty.getExtensionList(HostConnectHook.class).stream().anyMatch(h -> h == hook),
                        TimeUnit.SECONDS.toMillis(boundSeconds), c -> {
                            // a throw as the exception, not as this woven lambda (FeaturePluginHookCalls.cause)
                            try {
                                hook.onConnecting(ctx, c);
                            } catch (OperationFailureException e) {
                                throw e;
                            } catch (Throwable t) {
                                throw new OperationFailureException(calls.cause(t, pluginIdOf(hook), keyOf(hook),
                                        forWhat));
                            }
                        }, new Completion(com) {
                            @Override
                            public void success() {
                                com.done();
                            }

                            @Override
                            public void fail(ErrorCode errorCode) {
                                com.addError(errorCode);
                                com.allDone();
                            }
                        })).run(new WhileDoneCompletion(trigger) {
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
