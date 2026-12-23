package org.zstack.core.plugin;

import org.springframework.beans.factory.InjectionPoint;
import org.springframework.beans.factory.annotation.Autowired;
import org.zstack.core.thread.Task;
import org.zstack.core.thread.ThreadFacade;
import org.zstack.header.core.ReturnValueCompletion;
import org.zstack.header.errorcode.OperationFailureException;
import org.zstack.header.plugin.contract.PluginDeploymentQuery;
import org.zstack.utils.Utils;
import org.zstack.utils.logging.CLogger;

import java.util.Collection;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;

/**
 * The platform's PluginDeploymentQuery. Each feature plugin bean that autowires it gets an instance of its own, bound at
 * injection to the plugin whose class loader defined the bean's class; no argument names the plugin.
 */
public class PluginDeployments implements PluginDeploymentQuery {
    private static final CLogger logger = Utils.getLogger(PluginDeployments.class);

    @Autowired
    private FeaturePluginCoordinator coordinator;
    @Autowired
    private ThreadFacade thdf;

    private final String pluginId;

    PluginDeployments(String pluginId) {
        this.pluginId = pluginId;
    }

    /**
     * The factory of the prototype bean: the instance for the feature plugin whose class declares the injected field,
     * method or constructor, and none for anything else.
     */
    public static PluginDeployments boundTo(InjectionPoint point) {
        String id = FeaturePlugins.pluginIdOf(point.getMember().getDeclaringClass());
        return id == null ? null : new PluginDeployments(id);
    }

    @Override
    public void notRunning(String kind, Collection<String> uuids, ReturnValueCompletion<List<Map<String, String>>> completion) {
        Collection<String> asked = new LinkedHashSet<>(uuids);
        // it may wait for the other management nodes: never on the caller's thread
        thdf.submit(new Task<Void>() {
            @Override
            public Void call() {
                List<Map<String, String>> rows;
                try {
                    rows = coordinator.notRunning(pluginId, kind, asked);
                } catch (Exception e) {
                    logger.warn(String.format("cannot tell where feature plugin %s does not run", pluginId), e);
                    completion.fail(e instanceof OperationFailureException ? ((OperationFailureException) e).getErrorCode()
                            : coordinator.error("%s", e.getMessage()));
                    return null;
                }
                completion.success(rows);
                return null;
            }

            @Override
            public String getName() {
                return "feature-plugin-deployment-query";
            }
        });
    }
}
