package org.zstack.network.service.virtualrouter;

import org.springframework.beans.factory.annotation.Autowired;
import org.zstack.appliancevm.ApplianceVmStatus;
import org.zstack.core.CoreGlobalProperty;
import org.zstack.core.cloudbus.ResourceDestinationMaker;
import org.zstack.core.db.DatabaseFacade;
import org.zstack.core.plugin.FeaturePluginCoordinator;
import org.zstack.core.plugin.RouterPluginSnapshot;
import org.zstack.header.errorcode.ErrorCode;
import org.zstack.header.rest.JsonAsyncRESTCallback;
import org.zstack.header.rest.RESTFacade;
import org.zstack.header.vm.VmInstanceState;
import org.zstack.header.vm.VmNicInventory;
import org.zstack.network.service.virtualrouter.ha.VirtualRouterHaBackend;
import org.zstack.utils.gson.JSONObjectUtil;

import java.io.IOException;
import java.nio.file.Paths;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.function.Function;

/**
 * The trusted directory of channel A: a router is reached at its management IP over the native router command
 * channel, from the management node that owns it. A binding lasts until the router's owner, management IP,
 * incarnation (start or reboot) or HA peer changes.
 */
public class RouterPluginDirectory implements Function<String, RouterPluginDeployment.Binding> {
    @Autowired
    private DatabaseFacade dbf;
    @Autowired
    private FeaturePluginCoordinator coordinator;
    @Autowired
    private ResourceDestinationMaker destMaker;
    @Autowired
    private RESTFacade restf;
    @Autowired
    private VirtualRouterManager vrMgr;
    @Autowired(required = false)
    private VirtualRouterHaBackend haBackend;

    private static final class Cached {
        final String key;
        final RouterPluginDeployment.Binding binding;

        Cached(String key, RouterPluginDeployment.Binding binding) {
            this.key = key;
            this.binding = binding;
        }
    }

    private final Map<String, Cached> bindings = new ConcurrentHashMap<>();
    private RouterPluginDeployment deployment;

    /** The production deployment of router plugin sets; the cuts are where zstack-ctl writes them. */
    public synchronized RouterPluginDeployment deployment() {
        if (deployment == null) {
            deployment = new RouterPluginDeployment(new RouterPluginSnapshot(dbf, coordinator, destMaker,
                    Paths.get(CoreGlobalProperty.DATA_DIR, "feature-plugins", "vrouter")), this);
        }
        return deployment;
    }

    static String bindingKey(String managementIp, Object incarnation, String owner, String peer) {
        return String.join("|", managementIp, String.valueOf(incarnation), String.valueOf(owner), String.valueOf(peer));
    }

    /** The management IP of a running, connected router, or null. */
    String managementIp(String routerUuid) {
        VirtualRouterVmVO vr = dbf.findByUuid(routerUuid, VirtualRouterVmVO.class);
        // SLB instances run their own flows, not the VyOS router hooks: router plugins are for VPC routers only
        if (vr == null || vr.getState() != VmInstanceState.Running || vr.getStatus() != ApplianceVmStatus.Connected
                || "SLB".equals(vr.getApplianceVmType())) {
            return null;
        }
        VmNicInventory nic = VirtualRouterVmInventory.valueOf(vr).getManagementNic();
        return nic == null || nic.getIp() == null ? null : nic.getIp();
    }

    String peerOf(String routerUuid) {
        return haBackend == null ? null : haBackend.getVirtualRouterPeerUuid(routerUuid);
    }

    @Override
    public RouterPluginDeployment.Binding apply(String routerUuid) {
        String ip = destMaker.isManagedByUs(routerUuid) ? managementIp(routerUuid) : null;
        if (ip == null) {
            bindings.remove(routerUuid);
            return null;
        }
        VirtualRouterVmVO vr = dbf.findByUuid(routerUuid, VirtualRouterVmVO.class);
        String key = bindingKey(ip, vr == null ? null : vr.getLastOpDate(), destMaker.makeDestination(routerUuid), peerOf(routerUuid));
        Cached cached = bindings.get(routerUuid);
        if (cached != null && cached.key.equals(key)) {
            return cached.binding;
        }
        RouterPluginChannel.Poster poster = poster(ip);
        RouterPluginDeployment.Binding binding = new RouterPluginDeployment.Binding(new RouterPluginChannel.Sender(poster),
                (router, id) -> Objects.equals(router, routerUuid) ? new RouterPluginChannel(router, id, poster) : null);
        bindings.put(routerUuid, new Cached(key, binding));
        return binding;
    }

    /** Posts to a router's zvr over the native command channel; the log line carries logBody, never the body. */
    RouterPluginChannel.Poster poster(String managementIp) {
        return (path, body, logBody, timeoutMillis) -> {
            CompletableFuture<String> answer = new CompletableFuture<>();
            restf.asyncJsonPost(vrMgr.buildUrl(managementIp, path), body, () -> logBody,
                    vrMgr.buildAgentCallbackUrlHeaders(managementIp), new JsonAsyncRESTCallback<LinkedHashMap>(null) {
                        @Override
                        public void fail(ErrorCode err) {
                            answer.completeExceptionally(new IOException(err == null ? "router call failed" : err.getDetails()));
                        }

                        @Override
                        public void success(LinkedHashMap ret) {
                            answer.complete(JSONObjectUtil.toJsonString(ret));
                        }

                        @Override
                        public Class<LinkedHashMap> getReturnClass() {
                            return LinkedHashMap.class;
                        }
                    }, TimeUnit.MILLISECONDS, timeoutMillis);
            try {
                return answer.get(timeoutMillis + 5000, TimeUnit.MILLISECONDS);
            } catch (ExecutionException e) {
                throw e.getCause() instanceof IOException ? (IOException) e.getCause() : new IOException(e.getCause());
            } catch (TimeoutException e) {
                throw new IOException("router call timed out");
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new IOException("router call interrupted");
            }
        };
    }
}
