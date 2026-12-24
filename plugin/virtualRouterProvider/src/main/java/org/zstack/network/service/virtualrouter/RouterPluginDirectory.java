package org.zstack.network.service.virtualrouter;

import org.springframework.beans.factory.annotation.Autowired;
import org.apache.commons.codec.digest.DigestUtils;
import org.zstack.core.Platform;
import org.zstack.core.ansible.AnsibleFacade;
import org.zstack.header.core.ReturnValueCompletion;
import org.zstack.utils.Utils;
import org.zstack.utils.logging.CLogger;
import org.zstack.utils.path.PathUtil;
import org.zstack.utils.ssh.Ssh;
import org.zstack.utils.ssh.SshException;
import org.zstack.utils.ssh.SshResult;
import java.io.File;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.PublicKey;
import java.sql.SQLException;
import java.util.List;
import org.zstack.appliancevm.ApplianceVmConstant;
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
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.function.Function;

import static org.zstack.core.Platform.operr;
import static org.zstack.utils.clouderrorcode.CloudOperationsErrorCode.ORG_ZSTACK_PLUGIN_SDK_10003;

/**
 * The trusted directory of channel A: a router is reached at its management IP over the native router command
 * channel, from the management node that owns it. A binding lasts until the router's owner, management IP or HA peer
 * changes; the set itself is sent again at each create, start, reboot and reconnect.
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
    @Autowired
    private AnsibleFacade asf;

    private static final CLogger logger = Utils.getLogger(RouterPluginDirectory.class);

    private static final class Cached {
        final String key;
        final RouterPluginDeployment.Binding binding;

        Cached(String key, RouterPluginDeployment.Binding binding) {
            this.key = key;
            this.binding = binding;
        }
    }

    private final Map<String, Cached> bindings = new ConcurrentHashMap<>();
    // Routers at the plugin step of a create, start, reboot or reconnect. Their agent has just answered, but the
    // database says Running and Connected only when the whole operation is done.
    private final Set<String> connecting = ConcurrentHashMap.newKeySet();
    private RouterPluginDeployment deployment;

    /** The production deployment of router plugin sets; the cuts are where zstack-ctl writes them. */
    public synchronized RouterPluginDeployment deployment() {
        if (deployment == null) {
            deployment = new RouterPluginDeployment(new RouterPluginSnapshot(dbf, coordinator, destMaker,
                    Paths.get(CoreGlobalProperty.DATA_DIR, "feature-plugins", "vrouter"), this::trustedKeys), this,
                    this::deliverTrust);
        }
        return deployment;
    }

    private static Path platformKeys() {
        File war = PathUtil.findFolderOnClassPath("featurePluginKeys");
        return war == null ? null : war.toPath();
    }

    private static Path localKeys() {
        return Paths.get(CoreGlobalProperty.DATA_DIR, "feature-plugins", "keys");
    }

    // a failed read verifies nothing: the delivery fails and the router keeps what it has
    private List<PublicKey> trustedKeys() {
        try {
            return RouterPluginTrustBundle.trustedKeys(platformKeys(), localKeys());
        } catch (IOException e) {
            throw new IllegalStateException("feature plugin publisher keys unavailable: " + e.getMessage(), e);
        }
    }

    /** The next fill-in generation of a router, from the database: larger than any either management node sent. */
    long nextFillInGeneration(String routerUuid) {
        try {
            return deployment().nextFillInGeneration(routerUuid);
        } catch (SQLException e) {
            throw new IllegalStateException("router plugin state unavailable", e);
        }
    }

    Map<String, String> reportedFillIns(String routerUuid, String pluginId, String digest) {
        try {
            return deployment().reportedFillIns(routerUuid, pluginId, digest);
        } catch (SQLException e) {
            throw new IllegalStateException("router plugin state unavailable", e);
        }
    }

    /**
     * Puts the feature plugin publisher keys and revocations where zvr reads them (zvr-plugin-trust.tar next to
     * zvr.bin) over the bootstrap SSH path, when they differ from the router's copy. It runs before each delivery of a
     * router's plugin set: at create, start, reboot and reconnect, whatever agent.deployOnStart says. zvr unpacks them
     * before installing a plugin. A failure leaves the router's previous keys.
     */
    void deliverTrust(String routerUuid) {
        String ip = managementIp(routerUuid);
        if (ip == null) {
            return;
        }
        String user = VirtualRouterSystemTags.VIRTUAL_ROUTER_LOGIN_USER.getTokenByResourceUuid(routerUuid,
                VirtualRouterVmVO.class, VirtualRouterSystemTags.VIRTUAL_ROUTER_LOGIN_USER_TOKEN);
        // an old VPC router has no tag: its user is vyos
        user = user == null ? "vyos" : user;
        int port = VirtualRouterGlobalConfig.SSH_PORT.value(Integer.class);
        try {
            uploadTrust(RouterPluginTrustBundle.build(platformKeys(), localKeys()), ip, port, user, asf.getPrivateKey());
        } catch (IOException | RuntimeException e) {
            // e itself: the message of a file error is only the path
            logger.warn(String.format("feature plugin keys not sent to virtual router[uuid:%s]: %s", routerUuid, e));
        }
    }

    Ssh ssh() {
        return Platform.New(Ssh::new);
    }

    void uploadTrust(byte[] bundle, String ip, int port, String user, String privateKey) throws IOException {
        String remote = String.format("/home/%s/zvr-plugin-trust.tar", user);
        Ssh ssh = ssh();
        ssh.setUsername(user).setPrivateKey(privateKey).setPort(port).setHostname(ip).setTimeout(30);
        try {
            SshResult ret = ssh.command(String.format("md5sum %s 2>/dev/null", remote)).run();
            if (ret.getReturnCode() == 0 && DigestUtils.md5Hex(bundle).equals(ret.getStdout().split(" ")[0])) {
                return;
            }
        } finally {
            ssh.close();
        }
        // not in <dataDir>/feature-plugins: zstack-ctl makes that folder as root, the management node may only read there
        Path local = Files.createTempFile("vrouter-trust", ".tar");
        try {
            Files.write(local, bundle);
            try {
                ssh().setTimeout(60).scpUpload(local.toString(), remote).setPrivateKey(privateKey)
                        .setUsername(user).setHostname(ip).setPort(port).runErrorByExceptionAndClose();
            } catch (SshException e) {
                // ZSTAC-18352: the same password fallback as zvr.bin itself
                ssh().setTimeout(60).scpUpload(local.toString(), remote)
                        .setPassword(VirtualRouterGlobalConfig.VYOS_PASSWORD.value()).setUsername(user).setHostname(ip)
                        .setPort(port).runErrorByExceptionAndClose();
            }
        } finally {
            Files.deleteIfExists(local);
        }
    }

    static String bindingKey(String managementIp, String owner, String peer) {
        return String.join("|", managementIp, String.valueOf(owner), String.valueOf(peer));
    }

    /** The router's agent answers from now on, although its operation is not done. */
    void pluginStepBegins(String routerUuid) {
        connecting.add(routerUuid);
    }

    void pluginStepEnds(String routerUuid) {
        connecting.remove(routerUuid);
    }

    /** The management IP of a router that is running and connected or at its plugin step, or null. */
    String managementIp(String routerUuid) {
        return managementIp(dbf.findByUuid(routerUuid, VirtualRouterVmVO.class));
    }

    /** The same for a call of a plugin; null too for an instance of a dedicated load balancer its package does not go to. */
    String managementIp(String routerUuid, String pluginId) {
        VirtualRouterVmVO vr = dbf.findByUuid(routerUuid, VirtualRouterVmVO.class);
        return vr != null && ApplianceVmConstant.APPLIANCE_VM_TYPE_SLB.equals(vr.getApplianceVmType())
                && !deployment().takes(routerUuid, pluginId) ? null : managementIp(vr);
    }

    private String managementIp(VirtualRouterVmVO vr) {
        if (vr == null || !connecting.contains(vr.getUuid())
                && (vr.getState() != VmInstanceState.Running || vr.getStatus() != ApplianceVmStatus.Connected)) {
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
        String key = bindingKey(ip, destMaker.makeDestination(routerUuid), peerOf(routerUuid));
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
    RouterPluginChannel.AsyncPoster asyncPoster(String managementIp) {
        return (path, body, logBody, timeoutMillis, completion) -> restf.asyncJsonPost(vrMgr.buildUrl(managementIp, path),
                body, () -> logBody, vrMgr.buildAgentCallbackUrlHeaders(managementIp),
                new JsonAsyncRESTCallback<LinkedHashMap>(completion) {
                    @Override
                    public void fail(ErrorCode err) {
                        completion.fail(err == null ? operr(ORG_ZSTACK_PLUGIN_SDK_10003, "%s", "router call failed") : err);
                    }

                    @Override
                    public void success(LinkedHashMap ret) {
                        completion.success(JSONObjectUtil.toJsonString(ret));
                    }

                    @Override
                    public Class<LinkedHashMap> getReturnClass() {
                        return LinkedHashMap.class;
                    }
                }, TimeUnit.MILLISECONDS, timeoutMillis);
    }

    /** The same call, waiting for the answer: for the delivery task, which runs on a thread of its own. */
    RouterPluginChannel.Poster poster(String managementIp) {
        RouterPluginChannel.AsyncPoster async = asyncPoster(managementIp);
        return (path, body, logBody, timeoutMillis) -> {
            CompletableFuture<String> answer = new CompletableFuture<>();
            async.post(path, body, logBody, timeoutMillis, new ReturnValueCompletion<String>(null) {
                @Override
                public void success(String reply) {
                    answer.complete(reply);
                }

                @Override
                public void fail(ErrorCode err) {
                    answer.completeExceptionally(RouterPluginChannel.failure(err));
                }
            });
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
