package org.zstack.core.plugin;

import org.apache.commons.codec.digest.DigestUtils;
import org.apache.commons.io.FileUtils;
import org.springframework.beans.factory.annotation.Autowired;
import org.zstack.core.config.GlobalConfigFacade;
import org.zstack.core.config.GlobalConfigFacadeImpl;
import org.zstack.core.Platform;
import org.zstack.header.exception.CloudRuntimeException;
import org.zstack.core.cloudbus.CloudBus;
import org.zstack.core.componentloader.PluginRegistry;
import org.zstack.core.db.DatabaseGlobalProperty;
import org.zstack.core.db.Q;
import org.zstack.core.thread.ChainTask;
import org.zstack.core.thread.SyncTaskChain;
import org.zstack.core.thread.Task;
import org.zstack.core.thread.ThreadFacade;
import org.zstack.header.core.external.plugin.*;
import org.zstack.header.errorcode.ErrorCode;
import org.zstack.header.errorcode.OperationFailureException;
import org.zstack.header.managementnode.ManagementNodeReadyExtensionPoint;
import org.zstack.header.managementnode.ManagementNodeState;
import org.zstack.header.managementnode.ManagementNodeVO;
import org.zstack.header.managementnode.ManagementNodeVO_;
import org.zstack.header.message.MessageReply;
import org.zstack.header.plugin.sdk.LicenseCheckPoint;
import org.zstack.header.plugin.sdk.PluginDescriptor;
import org.zstack.header.plugin.sdk.PluginLicenseChecker;
import org.zstack.utils.ShellResult;
import org.zstack.utils.ShellUtils;
import org.zstack.utils.Utils;
import org.zstack.utils.gson.JSONObjectUtil;
import org.zstack.utils.logging.CLogger;

import java.io.File;
import java.io.IOException;
import java.nio.file.Files;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.regex.Pattern;

import static org.zstack.core.Platform.operr;
import static org.zstack.utils.clouderrorcode.CloudOperationsErrorCode.ORG_ZSTACK_CORE_PLUGIN_10002;

/**
 * Keeps the feature plugins of all management nodes the same without restarting them: after an install or uninstall
 * each node lays the files out with zstack-ctl and loads, switches or unloads the plugins in its running management
 * node. A node that starts loads the installed plugins and fetches packages it misses from the others.
 */
public class FeaturePluginCoordinator implements ManagementNodeReadyExtensionPoint {
    private static final CLogger logger = Utils.getLogger(FeaturePluginCoordinator.class);

    @Autowired
    private CloudBus bus;
    @Autowired
    private ThreadFacade thdf;
    @Autowired
    private PluginRegistry pluginRgty;
    @Autowired
    private FeaturePluginLoader loader;
    @Autowired
    private GlobalConfigFacade gcf;

    // how long the plugin list waits for each of the other management nodes
    private static final long PEER_QUERY_SECONDS = 10;

    // plugin id -> sha256 of the package this node has loaded
    private final Map<String, String> loadedSha = new ConcurrentHashMap<>();

    // what zstack-ctl install reports a first install created, as remove-data --created takes it
    // the name zstack-ctl gives an installed package
    private static final Pattern PACKAGE_NAME = Pattern.compile("^[A-Za-z0-9._-]+\\.zpkg$");
    // the checksum by which zstack-ctl finds the package of an uninstall or an install in its repositories
    private static final Pattern SHA256 = Pattern.compile("^[0-9a-f]{64}$");
    private static final Pattern CREATED_NAME = Pattern.compile("^(table|config|timeout):[A-Za-z0-9._-]+$");

    String runCtl(String args) {
        ShellResult ret = ShellUtils.runAndReturn(String.format("zstack-ctl plugin %s", args));
        if (ret.getRetCode() != 0) {
            String output = ret.getStderr() == null || ret.getStderr().trim().isEmpty() ? ret.getStdout() : ret.getStderr();
            // a failed mysql or flyway command line printed by zstack-ctl carries the database password
            if (DatabaseGlobalProperty.DbPassword != null && !DatabaseGlobalProperty.DbPassword.isEmpty()) {
                output = output.replace(DatabaseGlobalProperty.DbPassword, "******");
            }
            // zstack-ctl colors its error output
            throw new OperationFailureException(operr(ORG_ZSTACK_CORE_PLUGIN_10002, "%s",
                    output.replaceAll("\u001B\\[[;\\d]*m", "").trim()));
        }
        return ret.getStdout();
    }

    @SuppressWarnings("unchecked")
    Map<String, Object> runCtlJson(String args) {
        // the json result is the last line, warnings may come before it
        String out = runCtl(args).trim();
        return JSONObjectUtil.toObject(out.substring(out.lastIndexOf('\n') + 1), LinkedHashMap.class);
    }

    static boolean agentChanged(Map<String, Object> ctlResult) {
        return Boolean.TRUE.equals(ctlResult.get("agentChanged"));
    }

    /**
     * Lets the hypervisor modules deploy the changed agent parts of feature plugins to their hosts; a failure is only
     * logged, the hosts get the change when they reconnect.
     */
    // plugin id -> the hosts of every hypervisor module that do not run the plugin's agent part
    Map<String, List<Map<String, String>>> deployingHosts() {
        Map<String, List<Map<String, String>>> ret = new HashMap<>();
        for (FeaturePluginAgentExtensionPoint ext : pluginRgty.getExtensionList(FeaturePluginAgentExtensionPoint.class)) {
            try {
                ext.deployingHosts().forEach((id, hosts) -> ret.computeIfAbsent(id, k -> new ArrayList<>()).addAll(hosts));
            } catch (Throwable t) {
                // the list goes on without them
                logger.warn(String.format("%s could not read the hosts of feature plugins", ext.getClass().getSimpleName()), t);
            }
        }
        return ret;
    }

    void packageAdded(FeaturePluginPackageInventory pkg) {
        for (FeaturePluginAgentExtensionPoint ext : pluginRgty.getExtensionList(FeaturePluginAgentExtensionPoint.class)) {
            try {
                ext.packageAdded(pkg.getId(), pkg.getSha256(), new File(pkg.getPath()));
            } catch (Throwable t) {
                logger.warn(String.format("%s failed to preinstall the agent packages of %s", ext.getClass().getSimpleName(), pkg.getPath()), t);
            }
        }
    }

    void agentPartsChanged() {
        for (FeaturePluginAgentExtensionPoint ext : pluginRgty.getExtensionList(FeaturePluginAgentExtensionPoint.class)) {
            try {
                ext.agentPartsChanged();
            } catch (Throwable t) {
                logger.warn(String.format("%s failed to deploy the agent parts of feature plugins", ext.getClass().getSimpleName()), t);
            }
        }
    }

    /**
     * Loads the plugin drivers zstack-ctl put into the driver folder, which needs no restart.
     * A driver that fails to load is logged; it is loaded again when the management node restarts.
     */
    void refreshDrivers() {
        RefreshPluginDriversMsg msg = new RefreshPluginDriversMsg();
        bus.makeLocalServiceId(msg, PluginManager.SERVICE_ID);
        MessageReply reply = bus.call(msg);
        if (!reply.isSuccess()) {
            logger.warn(String.format("failed to load plugin drivers of feature plugins: %s", reply.getError()));
        }
    }

    ErrorCode licenseError(PluginDescriptor plugin, LicenseCheckPoint point) {
        for (PluginLicenseChecker checker : pluginRgty.getExtensionList(PluginLicenseChecker.class)) {
            ErrorCode err = checker.check(plugin, point);
            if (err != null) {
                return err;
            }
        }
        return null;
    }

    /**
     * Brings the plugins loaded in this management node to the records zstack-ctl keeps: loads new ones, switches
     * changed ones to their new package and unloads removed ones.
     *
     * @return plugin id -> why it could not be loaded
     */
    synchronized Map<String, String> apply() {
        FeaturePlugins.refresh();
        Map<String, FeaturePluginInventory> wanted = new LinkedHashMap<>();
        Map<String, String> failures = new LinkedHashMap<>();
        for (FeaturePluginInventory r : FeaturePlugins.records()) {
            // a record with a status of zstack-ctl's has no files to load; one this node could not lay out fails
            if (r.notLaidOut()) {
                failures.put(r.getId(), r.getStatus() + ": " + r.getError());
            }
            if (r.getStatus() == null && r.getSha256() != null) {
                if (FeaturePlugins.isRestart(r)) {
                    // laid into the war, it started with this node; another package of it waits for a restart
                    if (FeaturePlugins.booted(r.getId(), r.getSha256())) {
                        markLoaded(r);
                    } else {
                        FeaturePlugins.clearState(r.getId());
                    }
                } else if (FeaturePlugins.hasMnPart(r.getId())) {
                    wanted.put(r.getId(), r);
                } else {
                    // drivers and agent parts only, nothing to load on the management node
                    markLoaded(r);
                }
            }
        }

        for (String id : loader.loadedIds()) {
            if (!wanted.containsKey(id)) {
                loader.unload(id);
                loadedSha.remove(id);
                FeaturePlugins.clearState(id);
            }
        }

        for (FeaturePluginInventory r : wanted.values()) {
            String id = r.getId();
            if (r.getSha256().equals(loadedSha.get(id)) && loader.isLoaded(id)) {
                // the switch to another package failed and the loader loaded this one again, which the record
                // names again now that the change is undone
                if (FeaturePlugins.failed(id)) {
                    markLoaded(r);
                }
                continue;
            }
            File dir = FeaturePlugins.pluginDir(id, r.getSha256());
            try {
                if (loader.isLoaded(id)) {
                    loader.switchTo(id, dir);
                } else {
                    loader.load(id, dir);
                }
                loadedSha.put(id, r.getSha256());
                FeaturePlugins.setState(id, FeaturePluginInventory.STATUS_LOADED, null);
                // what an unlicensed plugin is kept from doing waits for the licensing decision, it is only marked
                ErrorCode err = licenseError(new PluginDescriptor(id, r.getVersion(), r.getLicenseAddon()), LicenseCheckPoint.LOAD);
                if (err != null) {
                    logger.warn(String.format("feature plugin[%s] is not licensed: %s", id, err));
                    FeaturePlugins.setState(id, FeaturePluginInventory.STATUS_UNLICENSED, err.getReadableDetails());
                }
            } catch (Throwable t) {
                logger.warn(String.format("failed to load feature plugin %s from %s", id, dir), t);
                failures.put(id, t.getMessage());
                FeaturePlugins.setState(id, FeaturePluginInventory.STATUS_FAILED, t.getMessage());
                if (!loader.isLoaded(id)) {
                    loadedSha.remove(id);
                }
            }
        }
        FeaturePlugins.setClassLoaders(loader.classLoaders());
        return failures;
    }

    private void markLoaded(FeaturePluginInventory r) {
        FeaturePlugins.setState(r.getId(), FeaturePluginInventory.STATUS_LOADED, null);
        ErrorCode err = licenseError(new PluginDescriptor(r.getId(), r.getVersion(), r.getLicenseAddon()), LicenseCheckPoint.LOAD);
        if (err != null) {
            FeaturePlugins.setState(r.getId(), FeaturePluginInventory.STATUS_UNLICENSED, err.getReadableDetails());
        }
    }

    /**
     * Applies the records here, lists the loaded plugins in this node's ui index and deploys changed agent parts.
     */
    Map<String, String> applyAndPublish(boolean agentChanged) {
        Map<String, String> failures = apply();
        try {
            runCtl("reconcile --json --publish-ui");
        } catch (Exception e) {
            logger.warn("failed to publish the ui parts of feature plugins", e);
        }
        if (agentChanged) {
            agentPartsChanged();
        }
        return failures;
    }

    /**
     * Loads the installed plugins while the management node starts; start_node has laid their files out and written
     * the ui index. A plugin that fails to load is marked Failed and the node starts anyway.
     */
    public void loadInstalledPlugins() {
        try {
            apply().forEach((id, error) -> logger.warn(String.format("feature plugin %s is not loaded: %s", id, error)));
            // an install or upgrade that stopped between every node's load and its last step left values unmoved
            for (String id : loader.loadedIds()) {
                settleSecretSettings(id).values().forEach(logger::warn);
            }
        } catch (Throwable t) {
            logger.warn("failed to load feature plugins", t);
        }
    }

    /**
     * The last step of an install or upgrade, once every running management node has loaded the plugin, so that it
     * can no longer fail for a load: the values the plugin's settings declared secret still hold in their rows go into
     * the secret store, in one transaction (GlobalConfigFacadeImpl.moveSecretValues). Until then the plugin read them
     * from the rows, and an undo found the rows and the store as they were.
     *
     * @return this node -&gt; why the values could not be moved (nothing was moved), empty when done
     */
    Map<String, String> settleSecretSettings(String pluginId) {
        try {
            moveSecretValues(pluginId);
            return Collections.emptyMap();
        } catch (Throwable t) {
            logger.warn(String.format("failed to move the values of the secret settings of feature plugin %s",
                    pluginId), t);
            return Collections.singletonMap(managementNodeIp(), String.format("the values of its settings declared" +
                    " secret could not be moved into the secret store, nothing was moved: %s", t.getMessage()));
        }
    }

    void moveSecretValues(String pluginId) {
        ((GlobalConfigFacadeImpl) gcf).moveSecretValues(pluginId);
    }

    String managementNodeIp() {
        return Platform.getManagementServerIp();
    }

    List<ManagementNodeVO> runningPeers() {
        return Q.New(ManagementNodeVO.class)
                .notEq(ManagementNodeVO_.uuid, Platform.getManagementServerId())
                .eq(ManagementNodeVO_.state, ManagementNodeState.RUNNING)
                .list();
    }

    /**
     * What each running management node, this one included, answers of its feature plugins, by host name; a node
     * that does not answer within PEER_QUERY_SECONDS is left out and put into silent with why.
     */
    Map<String, GetFeaturePluginsOnNodeReply> pluginsOnNodes(Map<String, String> silent) {
        Map<String, GetFeaturePluginsOnNodeReply> nodes = new LinkedHashMap<>();
        nodes.put(managementNodeIp(), onThisNode());
        for (ManagementNodeVO peer : runningPeers()) {
            GetFeaturePluginsOnNodeMsg msg = new GetFeaturePluginsOnNodeMsg();
            msg.setTimeout(TimeUnit.SECONDS.toMillis(PEER_QUERY_SECONDS));
            bus.makeServiceIdByManagementNodeId(msg, PluginManager.SERVICE_ID, peer.getUuid());
            MessageReply reply = bus.call(msg);
            if (reply.isSuccess()) {
                nodes.put(peer.getHostName(), (GetFeaturePluginsOnNodeReply) reply);
            } else {
                logger.warn(String.format("management node[%s] did not list its feature plugins: %s",
                        peer.getHostName(), reply.getError()));
                silent.put(peer.getHostName(), String.format("it did not answer: %s", reply.getError().getReadableDetails()));
            }
        }
        return nodes;
    }

    /**
     * The feature plugins as all running management nodes report them (FeaturePlugins.acrossNodes); a node that does
     * not answer within PEER_QUERY_SECONDS is left out.
     */
    List<FeaturePluginInventory> installedOnAllNodes() {
        Map<String, List<FeaturePluginInventory>> nodes = new LinkedHashMap<>();
        pluginsOnNodes(new LinkedHashMap<>()).forEach((node, reply) -> nodes.put(node, reply.getInventories()));
        return FeaturePlugins.acrossNodes(nodes);
    }

    /**
     * @return host name of each running management node that may still run the plugin -&gt; why: it still lists the
     * plugin, its loader still holds it, or it did not answer
     */
    Map<String, String> nodesRunning(String pluginId) {
        Map<String, String> ret = new LinkedHashMap<>();
        pluginsOnNodes(ret).forEach((node, reply) -> {
            FeaturePluginInventory listed = reply.getInventories() == null ? null : reply.getInventories().stream()
                    .filter(p -> pluginId.equals(p.getId())).findFirst().orElse(null);
            if (listed != null) {
                ret.put(node, String.format("it still lists the plugin as %s", listed.getStatus()));
            } else if (reply.getLoadedIds() != null && reply.getLoadedIds().contains(pluginId)) {
                ret.put(node, "it still has the plugin loaded");
            }
        });
        return ret;
    }

    // its records as the plugin list shows them, and what its loader holds
    GetFeaturePluginsOnNodeReply onThisNode() {
        GetFeaturePluginsOnNodeReply reply = new GetFeaturePluginsOnNodeReply();
        reply.setInventories(FeaturePlugins.installed());
        reply.setLoadedIds(new ArrayList<>(new TreeSet<>(loader.loadedIds())));
        return reply;
    }

    void handle(GetFeaturePluginsOnNodeMsg msg) {
        bus.reply(msg, onThisNode());
    }

    /**
     * Applies the change on this node and on the running peers at the same time.
     *
     * @param pluginId the plugin whose load failure here counts as a failure, null if none does
     * @return host name of a node -&gt; why it could not apply the change
     */
    Map<String, String> applyOnAllNodes(String packagePath, boolean agentChanged, String pluginId) {
        Future<Map<String, String>> peers = thdf.submit(new Task<Map<String, String>>() {
            @Override
            public Map<String, String> call() {
                return syncToPeers(packagePath, pluginId);
            }

            @Override
            public String getName() {
                return "sync-feature-plugins-to-peers";
            }
        });
        Map<String, String> failures = new LinkedHashMap<>();
        Map<String, String> here = applyAndPublish(agentChanged);
        String local = pluginId == null ? null : here.get(pluginId);
        if (local != null) {
            failures.put(managementNodeIp(), local);
        }
        try {
            failures.putAll(peers.get());
        } catch (ExecutionException e) {
            throw e.getCause() instanceof RuntimeException ? (RuntimeException) e.getCause() : new CloudRuntimeException(e.getCause());
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new CloudRuntimeException(e);
        }
        return failures;
    }

    /**
     * Sends the package (null after an uninstall) to the other running management nodes, which lay it out and apply
     * the records.
     *
     * @return host name of a node -&gt; why it could not apply the change to pluginId
     */
    Map<String, String> syncToPeers(String packagePath, String pluginId) {
        String content = null;
        String sha256 = null;
        if (packagePath != null) {
            try {
                byte[] bytes = Files.readAllBytes(new File(packagePath).toPath());
                content = Base64.getEncoder().encodeToString(bytes);
                sha256 = DigestUtils.sha256Hex(bytes);
            } catch (IOException e) {
                throw new OperationFailureException(operr(ORG_ZSTACK_CORE_PLUGIN_10002, "%s", e.getMessage()));
            }
        }

        Map<String, String> failures = new LinkedHashMap<>();
        for (ManagementNodeVO peer : runningPeers()) {
            SyncFeaturePluginPackageMsg msg = new SyncFeaturePluginPackageMsg();
            msg.setPluginId(pluginId);
            msg.setPackageName(packagePath == null ? null : new File(packagePath).getName());
            msg.setSha256(sha256);
            msg.setContent(content);
            bus.makeServiceIdByManagementNodeId(msg, PluginManager.SERVICE_ID, peer.getUuid());
            MessageReply reply = bus.call(msg);
            if (!reply.isSuccess()) {
                logger.warn(String.format("management node[%s] failed to apply the feature plugin change: %s",
                        peer.getHostName(), reply.getError()));
                failures.put(peer.getHostName(), reply.getError().getReadableDetails());
            }
        }
        return failures;
    }

    private void addPackage(String packageName, byte[] content) throws IOException {
        File dir = Files.createTempDirectory("feature-plugin").toFile();
        try {
            File pkg = new File(dir, new File(packageName).getName());
            FileUtils.writeByteArrayToFile(pkg, content);
            runCtl(String.format("add %s", pkg.getAbsolutePath()));
        } finally {
            FileUtils.deleteQuietly(dir);
        }
    }

    void handle(SyncFeaturePluginPackageMsg msg) {
        // zstack-ctl runs for a while, keep it off the message thread and one sync at a time
        thdf.chainSubmit(new ChainTask(msg) {
            @Override
            public String getSyncSignature() {
                return "sync-feature-plugins";
            }

            @Override
            public void run(SyncTaskChain chain) {
                syncFromPeer(msg);
                chain.next();
            }

            @Override
            public String getName() {
                return getSyncSignature();
            }
        });
    }

    void syncFromPeer(SyncFeaturePluginPackageMsg msg) {
        SyncFeaturePluginPackageReply reply = new SyncFeaturePluginPackageReply();
        try {
            if (msg.getContent() != null) {
                byte[] content = Base64.getDecoder().decode(msg.getContent());
                if (!DigestUtils.sha256Hex(content).equals(msg.getSha256())) {
                    throw new OperationFailureException(operr(ORG_ZSTACK_CORE_PLUGIN_10002,
                            "feature plugin package[%s] is damaged in transit", msg.getPackageName()));
                }
                addPackage(msg.getPackageName(), content);
            }
            runCtlJson("reconcile --json");
            refreshDrivers();
            // a by-hand zstack-ctl command may have changed this node's index without deploying it, its reconcile
            // then reports no change; the deployers compare and do nothing when the hosts are up to date
            Map<String, String> failures = applyAndPublish(true);
            // a plugin that fails here for another reason does not fail the change of another plugin
            String failure = msg.getPluginId() == null ? null : failures.get(msg.getPluginId());
            if (failure != null) {
                reply.setError(operr(ORG_ZSTACK_CORE_PLUGIN_10002, "%s", failure));
            }
        } catch (OperationFailureException e) {
            reply.setError(e.getErrorCode());
        } catch (Exception e) {
            reply.setError(operr(ORG_ZSTACK_CORE_PLUGIN_10002, "%s", e.getMessage()));
        }
        bus.reply(msg, reply);
    }

    void handle(FetchFeaturePluginPackageMsg msg) {
        FetchFeaturePluginPackageReply reply = new FetchFeaturePluginPackageReply();
        try {
            List<FeaturePluginPackageInventory> packages = JSONObjectUtil.toCollection(runCtl("list --json").trim(),
                    ArrayList.class, FeaturePluginPackageInventory.class);
            FeaturePluginPackageInventory pkg = packages.stream()
                    .filter(p -> msg.getSha256().equals(p.getSha256()))
                    .findFirst().orElse(null);
            if (pkg == null) {
                reply.setError(operr(ORG_ZSTACK_CORE_PLUGIN_10002, "no feature plugin package with sha256[%s]", msg.getSha256()));
            } else {
                reply.setPackageName(new File(pkg.getPath()).getName());
                reply.setContent(Base64.getEncoder().encodeToString(Files.readAllBytes(new File(pkg.getPath()).toPath())));
            }
        } catch (OperationFailureException e) {
            reply.setError(e.getErrorCode());
        } catch (Exception e) {
            reply.setError(operr(ORG_ZSTACK_CORE_PLUGIN_10002, "%s", e.getMessage()));
        }
        bus.reply(msg, reply);
    }

    List<FeaturePluginPackageInventory> packages() {
        return JSONObjectUtil.toCollection(runCtl("list --json").trim(), ArrayList.class, FeaturePluginPackageInventory.class);
    }

    /**
     * Uninstalls a plugin: zstack-ctl checks it, backs up its data and takes it out of the desired state, every
     * running management node unloads it, then, only when all of them could and none of them lists it any more,
     * zstack-ctl removes the data of the package the uninstall named (remove-data --sha256, the checksum held here
     * for this operation only). A node that cannot unload it, still lists it or does not answer leaves the data and
     * its backup in place; an uninstall again finishes the removal.
     *
     * @return the backup of what was removed, or of the data before the unload, null if there was none
     */
    String uninstall(String pluginId) {
        Map<String, Object> ret = runCtlJson(String.format("uninstall %s --json", pluginId));
        String backup = (String) ret.get("backup");
        String sha256 = (String) ret.get("sha256");
        boolean earlier = Boolean.TRUE.equals(ret.get("earlier"));
        String reconcileError = null;
        if (earlier) {
            logger.info(String.format("feature plugin %s is not installed, this uninstall finishes its earlier one", pluginId));
            // the earlier one may have run on another node, whose records it changed: this node's are brought to the
            // desired state as a peer's are at a sync; if they cannot be, this node still lists the plugin below
            try {
                runCtlJson("reconcile --json");
            } catch (OperationFailureException e) {
                logger.warn(String.format("failed to reconcile the feature plugins of this node: %s", e.getErrorCode()));
                reconcileError = e.getErrorCode().getDetails();
            }
        }
        if (ret.get("dataKept") != null) {
            logger.info(String.format("feature plugin %s uninstalled: %s", pluginId, ret.get("dataKept")));
        }
        refreshDrivers();
        // the earlier uninstall may have taken the agent part out of the index without deploying that to the hosts;
        // the deployers compare and do nothing when the hosts are up to date
        Map<String, String> failures = applyOnAllNodes(null, earlier || agentChanged(ret), null);
        if (!Boolean.TRUE.equals(ret.get("removal"))) {
            // a node that could not apply the change unloads the plugin when it restarts
            if (!failures.isEmpty()) {
                logger.warn(String.format("management nodes %s could not unload feature plugin %s: %s",
                        failures.keySet(), pluginId, failures));
            }
            return backup;
        }
        if (sha256 == null || !SHA256.matcher(sha256).matches()) {
            throw new CloudRuntimeException(String.format("feature plugin %s is uninstalled, but zstack-ctl did not"
                    + " name its package: its data is kept, uninstall it again to delete it", pluginId));
        }
        if (failures.isEmpty()) {
            // by state: no failure reported does not prove a node unloaded the plugin
            failures = nodesRunning(pluginId);
        }
        if (reconcileError != null && failures.containsKey(managementNodeIp())) {
            failures = new LinkedHashMap<>(failures);
            failures.put(managementNodeIp(), String.format("its reconcile failed: %s; %s", reconcileError,
                    failures.get(managementNodeIp())));
        }
        if (!failures.isEmpty()) {
            throw new CloudRuntimeException(String.format("feature plugin %s is uninstalled, but management nodes %s"
                    + " could not unload it: %s; its data is kept%s, uninstall it again to delete it once those nodes"
                    + " have unloaded the plugin or are stopped", pluginId, failures.keySet(), failures,
                    backup == null ? "" : String.format(" (backed up to %s on this management node)", backup)));
        }
        try {
            String removed = (String) runCtlJson(String.format("remove-data %s --json --sha256 %s", pluginId, sha256))
                    .get("backup");
            return removed == null ? backup : removed;
        } catch (OperationFailureException e) {
            throw new CloudRuntimeException(String.format("feature plugin %s is uninstalled and unloaded, but its data"
                    + " could not be deleted: %s; uninstall it again to delete it", pluginId, e.getErrorCode().getDetails()));
        }
    }

    // the descriptor zstack-ctl recorded for the installed plugin, null without one
    String recordedDescriptor(String pluginId) {
        return Q.New(FeaturePluginVO.class).select(FeaturePluginVO_.descriptor).eq(FeaturePluginVO_.id, pluginId)
                .findValue();
    }

    /**
     * Whether the installed plugin is hot loaded, not a module package, and has lifecycle.cleanup statements: the rows
     * in platform tables they delete, which its load may have made, go only with its removal (remove-data), after a
     * backup of them.
     */
    @SuppressWarnings("unchecked")
    boolean cleansUpAtRemoval(String pluginId) {
        try {
            String descriptor = recordedDescriptor(pluginId);
            if (descriptor == null) {
                return false;
            }
            Map<String, Object> desc = JSONObjectUtil.toObject(descriptor, LinkedHashMap.class);
            Object lifecycle = desc.get("lifecycle");
            Object cleanup = lifecycle instanceof Map ? ((Map<String, Object>) lifecycle).get("cleanup") : null;
            return !FeaturePluginInventory.TYPE_MODULE.equals(desc.get("type"))
                    && !FeaturePluginInventory.ACTIVATION_RESTART.equals(desc.get("activation"))
                    && cleanup instanceof List && !((List<?>) cleanup).isEmpty();
        } catch (RuntimeException e) {
            logger.warn(String.format("cannot read the descriptor recorded for feature plugin %s, the undo of its"
                    + " install removes only what the install created", pluginId), e);
            return false;
        }
    }

    /**
     * Goes back to the package installed before (previous), or to no plugin. The undo of a first install then
     * removes what that install of package sha256 created (created, both as zstack-ctl install reported them) and,
     * for a hot loaded plugin with lifecycle.cleanup statements, what they delete (the rows its load made in platform
     * tables), with zstack-ctl remove-data after its backup, once every running node has unloaded the plugin; the undo
     * of an upgrade removes nothing.
     *
     * @return what the caller's refusal adds: that the data was removed and where its backup is, why it is kept and
     * how zstack-ctl's rollback says to remove it, that it may be partly removed and the command that finishes it,
     * or why the undo did not finish; null if nothing
     */
    String undoInstall(String pluginId, FeaturePluginVO previous, String sha256, List<String> created) {
        boolean createdData = previous == null && created != null && !created.isEmpty();
        // read before the rollback takes the record out
        boolean cleanup = previous == null && cleansUpAtRemoval(pluginId);
        boolean removes = createdData || cleanup;
        String what = !cleanup ? "the data the install created" : createdData
                ? "the data the install created and the data the plugin made in platform tables"
                : "the data the plugin made in platform tables";
        Map<String, String> failures;
        String kept = null;
        try {
            String packagePath = null;
            if (previous == null) {
                kept = (String) runCtlJson(String.format("uninstall %s --json --rollback", pluginId)).get("dataKept");
            } else {
                String path = packages().stream().filter(p -> previous.getSha256().equals(p.getSha256()))
                        .map(FeaturePluginPackageInventory::getPath).findFirst()
                        .orElseThrow(() -> new CloudRuntimeException(String.format(
                                "the package of feature plugin %s %s is gone", pluginId, previous.getVersion())));
                // the previous version is lower than the recorded one, --rollback skips that check; the other nodes
                // get the package under the name zstack-ctl stored it
                packagePath = (String) runCtlJson(String.format("install %s --json --rollback", path)).get("package");
            }
            refreshDrivers();
            failures = applyOnAllNodes(packagePath, true, null);
        } catch (Throwable t) {
            logger.warn(String.format("failed to undo the install of feature plugin %s", pluginId), t);
            String why = t instanceof OperationFailureException ? ((OperationFailureException) t).getErrorCode().getDetails()
                    : t.getMessage();
            return removes ? String.format("%s is kept, the undo did not finish: %s", what, why)
                    : String.format("the undo did not finish: %s", why);
        }
        if (!removes) {
            return null;
        }
        // a plugin without cleanup statements gets exactly today's created-path answers; a name or checksum zstack-ctl
        // did not report is never put on the command line, and nothing was backed up or deleted yet
        if (createdData && !created.stream().allMatch(n -> CREATED_NAME.matcher(n).matches())) {
            return String.format("%s is kept: zstack-ctl reported names that are not tables, configs or timeouts: %s",
                    what, created);
        }
        if (sha256 == null || !SHA256.matcher(sha256).matches()) {
            return createdData
                    ? String.format("%s is kept: zstack-ctl reported names that are not tables, configs or timeouts: %s",
                            what, created)
                    : String.format("%s is kept: zstack-ctl did not name the package of the install", what);
        }
        if (failures.isEmpty()) {
            // by state, as an uninstall
            failures = nodesRunning(pluginId);
        }
        if (!failures.isEmpty()) {
            // nothing was backed up or deleted; for a cleanup plugin zstack-ctl's rollback names how to remove it
            return String.format("%s is kept: management nodes %s could not unload the plugin: %s; %s", what,
                    failures.keySet(), failures, cleanup && kept != null ? String.format("zstack-ctl's rollback: %s", kept)
                            : "uninstall the plugin again to delete it once those nodes have unloaded it or are stopped");
        }
        // an empty list: only what the cleanup statements delete
        String createdArg = createdData ? String.join(",", created) : "''";
        try {
            String backup = (String) runCtlJson(String.format("remove-data %s --json --sha256 %s --created %s",
                    pluginId, sha256, createdArg)).get("backup");
            // no backup: nothing of it was left to remove
            return backup == null ? null : String.format("%s was removed, backed up to %s on management node %s",
                    what, backup, managementNodeIp());
        } catch (OperationFailureException e) {
            if (!cleanup) {
                // the removal ran and failed: its own error says what state the data is in
                return String.format("%s is kept: %s", what, e.getErrorCode().getDetails());
            }
            // the cleanup statements run after the backup and before the drops, so a later failure leaves the data
            // partly removed (backed up): zstack-ctl's error, a backup it names, and the command that finishes it
            return String.format("%s may be partly removed: zstack-ctl plugin remove-data failed: %s; to finish it run"
                    + " zstack-ctl plugin remove-data %s --sha256 %s --created %s once no management node runs the"
                    + " plugin", what, e.getErrorCode().getDetails(), pluginId, sha256, createdArg);
        }
    }

    @Override
    public void managementNodeReady() {
        thdf.submit(new Task<Void>() {
            @Override
            public Void call() {
                try {
                    fetchMissingPackages();
                } catch (Exception e) {
                    logger.warn("failed to fetch missing feature plugin packages from other management nodes", e);
                }
                return null;
            }

            @Override
            public String getName() {
                return "fetch-missing-feature-plugin-packages";
            }
        });
    }

    @SuppressWarnings("unchecked")
    void fetchMissingPackages() throws IOException {
        Map<String, Object> plan = runCtlJson("reconcile --json --dry-run");
        List<Map<String, Object>> missing = (List<Map<String, Object>>) plan.get("missing");
        // a plugin this node loaded while it started and that an operation took out of the desired state since, e.g.
        // an uninstall that read the running nodes before this one ran: it is unloaded now
        List<String> removed = (List<String>) plan.get("removed");
        if ((missing == null || missing.isEmpty()) && (removed == null || removed.isEmpty())) {
            return;
        }
        missing = missing == null ? new ArrayList<>() : missing;

        for (Map<String, Object> m : missing) {
            // stored under the name the desired state gives it, <id>-<version>.zpkg; the source node may hold the
            // bytes under another name, and a stale file under the desired one goes (zstack-ctl add)
            String name = (String) m.get("packageName");
            if (name == null || !PACKAGE_NAME.matcher(name).matches()) {
                logger.warn(String.format("feature plugin package %s of %s has no valid name, it is not fetched", name, m.get("id")));
                continue;
            }
            for (ManagementNodeVO peer : runningPeers()) {
                FetchFeaturePluginPackageMsg msg = new FetchFeaturePluginPackageMsg();
                msg.setSha256((String) m.get("sha256"));
                bus.makeServiceIdByManagementNodeId(msg, PluginManager.SERVICE_ID, peer.getUuid());
                MessageReply reply = bus.call(msg);
                if (reply.isSuccess()) {
                    FetchFeaturePluginPackageReply r = reply.castReply();
                    addPackage(name, Base64.getDecoder().decode(r.getContent()));
                    break;
                }
            }
        }

        Map<String, Object> result = runCtlJson("reconcile --json");
        refreshDrivers();
        logger.info(String.format("fetched missing feature plugin packages %s from other management nodes, applying the"
                + " feature plugins; no longer installed: %s", missing, removed));
        applyAndPublish(agentChanged(result)).forEach((id, error) ->
                logger.warn(String.format("feature plugin %s is not loaded: %s", id, error)));
    }
}
