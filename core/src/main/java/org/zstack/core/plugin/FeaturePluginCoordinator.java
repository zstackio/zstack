package org.zstack.core.plugin;

import org.apache.commons.codec.digest.DigestUtils;
import org.apache.commons.io.FileUtils;
import org.apache.commons.lang.StringUtils;
import org.springframework.beans.factory.annotation.Autowired;
import org.zstack.core.Platform;
import org.zstack.header.exception.CloudRuntimeException;
import org.zstack.core.cloudbus.CloudBus;
import org.zstack.core.componentloader.PluginRegistry;
import org.zstack.core.db.DatabaseGlobalProperty;
import org.zstack.core.db.GLock;
import org.zstack.core.db.Q;
import org.zstack.core.thread.ChainTask;
import org.zstack.core.thread.PeriodicTask;
import org.zstack.core.thread.SyncTaskChain;
import org.zstack.core.thread.Task;
import org.zstack.core.thread.ThreadFacade;
import org.zstack.header.core.external.plugin.*;
import org.zstack.header.errorcode.ErrorCode;
import org.zstack.header.errorcode.SysErrors;
import org.zstack.header.errorcode.OperationFailureException;
import org.zstack.header.identity.rbac.RBAC;
import org.zstack.header.managementnode.ManagementNodeCanonicalEvent;
import org.zstack.header.managementnode.ManagementNodeChangeListener;
import org.zstack.header.managementnode.ManagementNodeInventory;
import org.zstack.header.managementnode.ManagementNodeReadyExtensionPoint;
import org.zstack.header.managementnode.ManagementNodeState;
import org.zstack.header.managementnode.ManagementNodeVO;
import org.zstack.header.managementnode.ManagementNodeVO_;
import org.zstack.header.message.MessageReply;
import org.zstack.header.plugin.contract.PluginDeploymentQuery;
import org.zstack.header.plugin.sdk.LicenseCheckPoint;
import org.zstack.header.plugin.sdk.PluginDescriptor;
import org.zstack.header.plugin.sdk.PluginLicenseChecker;
import org.zstack.utils.ShellResult;
import org.zstack.utils.ShellUtils;
import org.zstack.utils.Utils;
import org.zstack.utils.gson.JSONObjectUtil;
import org.zstack.utils.logging.CLogger;

import javax.persistence.Tuple;
import java.io.File;
import java.io.IOException;
import java.nio.file.Files;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.function.Function;
import java.util.regex.Pattern;
import java.util.stream.Collectors;
import java.util.stream.Stream;

import static org.zstack.core.Platform.operr;
import static org.zstack.utils.clouderrorcode.CloudOperationsErrorCode.ORG_ZSTACK_CORE_PLUGIN_10002;

/**
 * Keeps the feature plugins of all management nodes the same without restarting them: after an install or uninstall
 * each node lays the files out with zstack-ctl and loads, switches or unloads the plugins in its running management
 * node. A node that starts loads the installed plugins and fetches packages it misses from the others.
 */
public class FeaturePluginCoordinator implements ManagementNodeReadyExtensionPoint, ManagementNodeChangeListener {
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
    private DeclaredDefaults declaredDefaults;

    // how long the plugin list waits for each of the other management nodes
    private static final long PEER_QUERY_SECONDS = 10;
    // how long a change, or a package that is missing here, waits for each of them: a node applies a change within a
    // minute, or within four when a plugin does not come back there (the limits of FeaturePluginLoader)
    private static final long PEER_APPLY_SECONDS = 300;
    // how long what this node missed waits for a plugin operation that runs on this or another node
    private static final long OPERATION_WAIT_SECONDS = 600;
    // how often this node looks whether zstack-ctl plugin changed the database
    private static final long STATE_LOOK_SECONDS = 30;
    // before the package of a disabled plugin
    private static final String DISABLED_MARK = "disabled ";

    // plugin id -> sha256 of the package this node has loaded
    private final Map<String, String> loadedSha = new ConcurrentHashMap<>();
    private final Map<String, String> loadedVersion = new ConcurrentHashMap<>();
    // Bound to the record checked by apply, even if ctl replaces a record before publication.
    private final Map<String, String> licensedSha = new HashMap<>();
    // Includes denied packages. A periodic check must never install a new record on behalf of ctl.
    private final Map<String, String> checkedAddonSha = new HashMap<>();
    private boolean licensedPluginPublicationPending;
    private volatile boolean ready;
    // the package of each plugin in the records applied last, see desiredPackage()
    private volatile Map<String, String> desiredHere = Collections.emptyMap();

    // what zstack-ctl install reports a first install created, as remove-data --created takes it
    // the name zstack-ctl gives an installed package
    private static final Pattern PACKAGE_NAME = Pattern.compile("^[A-Za-z0-9._-]+\\.zpkg$");
    // the checksum by which zstack-ctl finds the package of an uninstall or an install in its repositories
    private static final Pattern SHA256 = Pattern.compile("^[0-9a-f]{64}$");
    private static final Pattern CREATED_NAME = Pattern.compile("^(table|config|timeout):[A-Za-z0-9._-]+$");
    // the License page lists installed plugins only: there a second uninstall starts with an install
    private static final String DELETE_LEFT_DATA = "install the same package again, then uninstall it to delete the data"
            + " (where it can no longer be installed, zstack-ctl plugin uninstall with its id names the other ways)";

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

    /**
     * Where the plugin's part on hosts or routers is not known to run, from the module that deploys it. The other
     * management nodes are asked for routers only: the states of hosts are in the database.
     */
    List<Map<String, String>> notRunning(String pluginId, String kind, Collection<String> uuids) {
        Map<String, Map<String, Map<String, Map<String, String>>>> problemsByNode = new HashMap<>();
        if (PluginDeploymentQuery.ROUTER.equals(kind)) {
            pluginsOnNodes(new HashMap<>()).values().stream().filter(reply -> reply.getRouterProblems() != null)
                    .forEach(reply -> problemsByNode.put(reply.getNodeUuid(), reply.getRouterProblems()));
        }
        if (PluginDeploymentQuery.HOST.equals(kind)) {
            // one that refused an update runs the version before
            return hostStates(pluginId, uuids).stream()
                    .filter(row -> !FeaturePluginInventory.STATUS_LOADED.equals(row.get("state")) && row.get("version") == null)
                    .collect(Collectors.toList());
        }
        return deployedPart(pluginId, kind, ext -> PluginDeploymentQuery.ROUTER.equals(kind)
                ? ext.routersNotRunning(pluginId, uuids, problemsByNode) : null);
    }

    /**
     * The version of the plugin's part each host runs and the one it should run, see PluginDeploymentQuery.
     *
     * @param hostUuids null for every host the part is deployed to
     */
    List<Map<String, String>> hostVersions(String pluginId, Collection<String> hostUuids) {
        List<Map<String, String>> rows = hostStates(pluginId, hostUuids);
        String wanted = installedVersion(pluginId);
        for (Map<String, String> row : rows) {
            row.put("wantedVersion", wanted);
            if (FeaturePluginInventory.STATUS_LOADED.equals(row.get("state"))) {
                row.put("version", wanted);
            }
        }
        return rows;
    }

    private List<Map<String, String>> hostStates(String pluginId, Collection<String> hostUuids) {
        return deployedPart(pluginId, PluginDeploymentQuery.HOST, ext -> ext.hostStates(pluginId, hostUuids));
    }

    // the answer of the module that deploys the plugin's part of this kind
    private List<Map<String, String>> deployedPart(String pluginId, String kind,
            Function<FeaturePluginAgentExtensionPoint, List<Map<String, String>>> question) {
        for (FeaturePluginAgentExtensionPoint ext : pluginRgty.getExtensionList(FeaturePluginAgentExtensionPoint.class)) {
            List<Map<String, String>> rows = question.apply(ext);
            if (rows != null) {
                return rows;
            }
        }
        throw new OperationFailureException(error("feature plugin %s has no part for %s", pluginId, kind));
    }

    String installedVersion(String pluginId) {
        return Q.New(FeaturePluginVO.class).select(FeaturePluginVO_.version).eq(FeaturePluginVO_.id, pluginId).findValue();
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
        try {
            List<PluginLicenseChecker> checkers = pluginRgty.getExtensionList(PluginLicenseChecker.class);
            if (plugin.getLicenseAddon() == null || (!checkers.isEmpty() && !plugin.getLicenseAddon().trim().isEmpty())) {
                for (PluginLicenseChecker checker : checkers) {
                    ErrorCode err = checker.check(plugin, point);
                    if (err != null) {
                        return err;
                    }
                }
                return null;
            }
        } catch (RuntimeException e) {
            if (plugin.getLicenseAddon() == null) {
                throw e;
            }
            logger.warn(String.format("cannot check the add-on of feature plugin %s", plugin.getId()), e);
        }
        return new ErrorCode(SysErrors.OPERATION_ERROR.toString(), "feature plugin license check failed",
                String.format("cannot verify license add-on [%s] for feature plugin [%s]", plugin.getLicenseAddon(), plugin.getId()));
    }

    /**
     * Brings the plugins loaded in this management node to the records zstack-ctl keeps: loads new ones, switches
     * changed ones to their new package and unloads removed ones.
     *
     * @return plugin id -> why it could not be loaded
     */
    synchronized Map<String, String> apply() {
        FeaturePlugins.refresh();
        checkedAddonSha.clear();
        licensedSha.clear();
        List<FeaturePluginInventory> records = FeaturePlugins.records();
        Map<String, String> desired = new HashMap<>();
        records.forEach(r -> desired.put(r.getId(),
                desiredPackage(FeaturePluginInventory.STATUS_DISABLED.equals(r.getStatus()), r.getSha256())));
        desiredHere = desired;
        Map<String, String> failures = apply(records, null);
        FeaturePlugins.keepStates(records);
        return failures;
    }

    // the package of a disabled plugin counts too: each node is to have it by the time the plugin is enabled
    static String desiredPackage(boolean disabled, String sha256) {
        return disabled ? DISABLED_MARK + sha256 : sha256;
    }

    private Map<String, String> apply(List<FeaturePluginInventory> records, Set<String> selectedIds) {
        Map<String, FeaturePluginInventory> wanted = new LinkedHashMap<>();
        Map<String, String> failures = new LinkedHashMap<>();
        for (FeaturePluginInventory r : records) {
            // a record with a status of zstack-ctl's has no files to load; one this node could not lay out fails
            if (r.notLaidOut()) {
                failures.put(r.getId(), r.getStatus() + ": " + r.getError());
            }
            if (r.getStatus() == null && r.getSha256() != null) {
                // Old and new descriptors share this check. Do not run a plugin's start hook before authorization.
                if (r.getLicenseAddon() != null) {
                    checkedAddonSha.put(r.getId(), r.getSha256());
                    licensedSha.remove(r.getId());
                    ErrorCode err = licenseError(new PluginDescriptor(r.getId(), r.getVersion(), r.getLicenseAddon()), LicenseCheckPoint.LOAD);
                    if (err != null) {
                        String reason = err.getReadableDetails() == null ? err.toString() : err.getReadableDetails();
                        FeaturePlugins.setState(r.getId(), FeaturePluginInventory.STATUS_UNLICENSED, reason);
                        failures.put(r.getId(), reason);
                        continue;
                    }
                    licensedSha.put(r.getId(), r.getSha256());
                }
                if (FeaturePlugins.isLoadable(r)) {
                    wanted.put(r.getId(), r);
                } else {
                    // drivers and agent parts only, nothing to load on the management node
                    markLoaded(r);
                }
            }
        }

        for (String id : loader.loadedIds()) {
            if (selectedIds != null && !selectedIds.contains(id)) {
                continue;
            }
            if (!wanted.containsKey(id) || loader.retiring(id)) {
                try {
                    loader.unload(id);
                } catch (FeaturePluginLoader.Busy busy) {
                    failures.putIfAbsent(id, busy.getMessage());
                    if (wanted.remove(id) != null) {
                        FeaturePlugins.setState(id, FeaturePluginInventory.STATUS_FAILED, busy.getMessage());
                    }
                    continue;
                }
                loadedSha.remove(id);
                if (!failures.containsKey(id)) {
                    FeaturePlugins.clearState(id);
                }
            }
        }

        Set<String> kept = new HashSet<>(loader.loadedIds());
        kept.addAll(wanted.keySet());
        declaredDefaults.retain(kept);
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
                LoadedFeaturePlugin active = loader.isLoaded(id) ? loader.switchTo(id, dir) : loader.load(id, dir);
                active.bindPackageSha256(r.getSha256());
                loadedSha.put(id, r.getSha256());
                loadedVersion.put(id, r.getVersion());
                markLoaded(r);
            } catch (Throwable t) {
                logger.warn(String.format("failed to load feature plugin %s from %s", id, dir), t);
                String why = !loader.isLoaded(id) ? t.getMessage() : String.format("%s; version %s still runs",
                        t.getMessage(), loadedVersion.get(id));
                failures.put(id, why);
                FeaturePlugins.setState(id, FeaturePluginInventory.STATUS_FAILED, why);
                if (!loader.isLoaded(id)) {
                    loadedSha.remove(id);
                    declaredDefaults.drop(id);
                }
            }
        }
        FeaturePlugins.setClassLoaders(loader.classLoaders());
        return failures;
    }

    private void markLoaded(FeaturePluginInventory r) {
        // Preserve the advisory behavior of checkers for packages without an add-on.
        ErrorCode err = r.getLicenseAddon() == null
                ? licenseError(new PluginDescriptor(r.getId(), r.getVersion(), null), LicenseCheckPoint.LOAD) : null;
        if (err != null) {
            logger.warn(String.format("feature plugin[%s] is not licensed: %s", r.getId(), err));
            FeaturePlugins.setState(r.getId(), FeaturePluginInventory.STATUS_UNLICENSED, err.getReadableDetails());
        } else {
            FeaturePlugins.setState(r.getId(), FeaturePluginInventory.STATUS_LOADED, null);
        }
    }

    /**
     * Applies the records here, lists the loaded plugins in this node's ui index and deploys changed agent parts.
     */
    synchronized Map<String, String> applyAndPublish(boolean agentChanged) {
        Map<String, String> failures = apply();
        publishParts(agentChanged);
        return failures;
    }

    /** The existing license refresh only reconciles packages whose authorization changed. */
    public synchronized void recheckHotLicensedPlugins() {
        if (checkedAddonSha.isEmpty() && !licensedPluginPublicationPending) {
            return;
        }
        Set<String> changed = new HashSet<>();
        for (FeaturePluginInventory record : FeaturePlugins.installed()) {
            String id = record.getId();
            String sha = record.getSha256();
            if (record.getLicenseAddon() == null || sha == null || !sha.equals(checkedAddonSha.get(id))
                    || FeaturePluginInventory.STATUS_INCOMPATIBLE.equals(record.getStatus())
                    || FeaturePluginInventory.STATUS_PACKAGE_MISSING.equals(record.getStatus())) {
                continue;
            }
            ErrorCode error = licenseError(new PluginDescriptor(id, record.getVersion(),
                    record.getLicenseAddon()), LicenseCheckPoint.LOAD);
            boolean denied = FeaturePluginInventory.STATUS_UNLICENSED.equals(record.getStatus());
            if (error != null) {
                if (!denied || licensedSha.containsKey(id) || loader.isLoaded(id)) {
                    changed.add(id);
                }
            } else if (denied || record.getStatus() == null || loader.retiring(id)
                    || (FeaturePluginInventory.STATUS_LOADED.equals(record.getStatus())
                    && !sha.equals(licensedSha.get(id)))) {
                changed.add(id);
            }
        }
        if (!changed.isEmpty()) {
            // ctl may have removed or replaced a package while its license was being checked.
            FeaturePlugins.refresh();
            List<FeaturePluginInventory> records = FeaturePlugins.records();
            records.removeIf(r -> !changed.contains(r.getId()) || r.getStatus() != null
                    || r.getLicenseAddon() == null || r.getSha256() == null
                    || !r.getSha256().equals(checkedAddonSha.get(r.getId())));
            changed.clear();
            records.forEach(r -> changed.add(r.getId()));
            if (!changed.isEmpty()) {
                Map<String, String> failures = apply(records, changed);
                reconcileRoles(failures, changed);
                failures.forEach((id, reason) ->
                        logger.warn(String.format("feature plugin %s is not loaded: %s", id, reason)));
            }
        }
        if (!changed.isEmpty() || licensedPluginPublicationPending) {
            publishParts(false);
        }
    }

    private void publishParts(boolean agentChanged) {
        boolean declared = false;
        try {
            // ctl can lay out files before this node checks a license. Publish only this node's exact loaded packages.
            List<String> approved = new ArrayList<>();
            for (FeaturePluginInventory plugin : FeaturePlugins.installed()) {
                if (plugin.getLicenseAddon() == null) {
                    continue;
                }
                declared = true;
                if (FeaturePluginInventory.STATUS_LOADED.equals(plugin.getStatus())
                        && plugin.getSha256() != null && plugin.getSha256().equals(licensedSha.get(plugin.getId()))
                        && SHA256.matcher(plugin.getSha256()).matches()) {
                    approved.add(plugin.getSha256());
                }
            }
            // ctl owns the record directory. The MN can report its checked package digests but cannot write there.
            String args = "reconcile --json --publish-ui";
            if (declared) {
                args += " --loaded-sha256=" + String.join(",", approved);
            }
            agentChanged |= agentChanged(runCtlJson(args));
            licensedPluginPublicationPending = false;
        } catch (Exception e) {
            logger.warn("failed to publish the ui and agent parts of feature plugins", e);
            licensedPluginPublicationPending |= declared;
        }
        if (agentChanged) {
            agentPartsChanged();
        }
    }

    /**
     * Loads the installed plugins while the management node starts; start_node has laid their files out and written
     * the ui index. A plugin that fails to load is marked Failed and the node starts anyway.
     */
    public synchronized void loadInstalledPlugins() {
        try {
            Map<String, String> failures = apply();
            reconcileRoles(failures, null);
            if (FeaturePlugins.records().stream().anyMatch(r -> r.getLicenseAddon() != null)) {
                refreshDrivers();
                publishParts(false);
            }
            failures.forEach((id, error) -> logger.warn(String.format("feature plugin %s is not loaded: %s", id, error)));
        } catch (Throwable t) {
            logger.warn("failed to load feature plugins", t);
        }
    }

    String managementNodeUuid() {
        return Platform.getManagementServerId();
    }

    String managementNodeIp() {
        return Platform.getManagementServerIp();
    }

    List<ManagementNodeVO> runningPeers() {
        return Q.New(ManagementNodeVO.class)
                .notEq(ManagementNodeVO_.uuid, managementNodeUuid())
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

    /** Asked before an install changes anything: it holds only when every running management node loads the plugin. */
    void checkPeersAnswer() {
        Map<String, String> silent = new LinkedHashMap<>();
        pluginsOnNodes(silent);
        if (!silent.isEmpty()) {
            throw new OperationFailureException(error("%s", String.format("nothing is installed, every management node has"
                    + " to load the plugin and these hang or run an earlier version of the platform: %s", silent)));
        }
    }

    /**
     * The feature plugins as all running management nodes report them (FeaturePlugins.acrossNodes); a node that does
     * not answer within PEER_QUERY_SECONDS is left out.
     */
    List<FeaturePluginInventory> installedOnAllNodes() {
        return installedOnAllNodes(null);
    }

    List<FeaturePluginInventory> installedOnAllNodes(APIGetFeaturePluginsReply result) {
        Map<String, String> silent = new LinkedHashMap<>();
        Map<String, List<String>> loaded = new LinkedHashMap<>();
        Map<String, List<FeaturePluginInventory>> nodes = new LinkedHashMap<>();
        Map<String, Map<String, Map<String, Map<String, String>>>> routerProblems = new HashMap<>();
        pluginsOnNodes(silent).forEach((node, reply) -> {
            nodes.put(node, reply.getInventories());
            if (reply.getRouterProblems() != null) {
                routerProblems.put(reply.getNodeUuid(), reply.getRouterProblems());
            }
            if (reply.getLoadedIds() != null) {
                loaded.put(node, reply.getLoadedIds());
            } else {
                silent.put(node, "loader state unavailable");
            }
        });
        if (result != null) {
            result.setLoadedIdsByNode(loaded);
            result.setUnknownNodes(new ArrayList<>(silent.keySet()));
        }
        List<FeaturePluginInventory> inventories = FeaturePlugins.acrossNodes(nodes);
        if (result != null) {
            Map<String, List<Map<String, String>>> routers = new HashMap<>();
            for (FeaturePluginAgentExtensionPoint ext : pluginRgty.getExtensionList(FeaturePluginAgentExtensionPoint.class)) {
                try {
                    ext.deployingRouters(routerProblems).forEach((id, rows) ->
                            routers.computeIfAbsent(id, k -> new ArrayList<>()).addAll(rows));
                } catch (RuntimeException unavailable) {
                    result.setRouterStatusUnavailable(true);
                    logger.warn("Could not read router plugin delivery states");
                }
            }
            FeaturePlugins.setRouters(inventories, routers);
            FeaturePlugins.setRouterRemovals(result, routers);
        }
        return inventories;
    }

    /**
     * @return host name of each running management node that may still run the plugin -&gt; why: it still lists the
     * plugin, its loader still holds it, or it did not answer
     */
    Map<String, String> nodesRunning(String pluginId) {
        Map<String, String> ret = new LinkedHashMap<>();
        pluginsOnNodes(ret).forEach((node, reply) -> {
            FeaturePluginInventory listed = listed(reply, pluginId);
            if (listed != null) {
                ret.put(node, String.format("it still lists the plugin as %s", listed.getStatus()));
            } else if (reply.getLoadedIds() != null && reply.getLoadedIds().contains(pluginId)) {
                ret.put(node, "it still has the plugin loaded");
            }
        });
        return ret;
    }

    /**
     * @return host name of each running management node that does not run this package -&gt; what it has instead, or that
     * it did not answer
     */
    Map<String, String> nodesNotRunning(String pluginId, String sha256) {
        Map<String, String> ret = new LinkedHashMap<>();
        pluginsOnNodes(ret).forEach((node, reply) -> whyNotRunning(reply, pluginId, sha256).ifPresent(why -> ret.put(node, why)));
        return ret;
    }

    private static Optional<String> whyNotRunning(GetFeaturePluginsOnNodeReply reply, String pluginId, String sha256) {
        FeaturePluginInventory listed = listed(reply, pluginId);
        if (listed == null) {
            return Optional.of("it does not list the plugin");
        }
        if (!sha256.equals(listed.getSha256()) || !FeaturePluginInventory.STATUS_LOADED.equals(listed.getStatus())) {
            return Optional.of(String.format("it lists version %s as %s%s", listed.getVersion(), listed.getStatus(),
                    listed.getError() == null ? "" : ": " + listed.getError()));
        }
        return Optional.empty();
    }

    /**
     * @return host name of each running management node that may still run one of the disabled plugins -&gt; why, or that
     * it did not answer
     */
    private Map<String, String> nodesNotStopped(Collection<String> ids) {
        Map<String, String> ret = new LinkedHashMap<>();
        pluginsOnNodes(ret).forEach((node, reply) -> ids.stream().map(id -> listed(reply, id))
                .filter(p -> p != null && (p.getError() != null || !FeaturePluginInventory.STATUS_DISABLED.equals(p.getStatus())))
                .forEach(p -> ret.merge(node, FeaturePluginInventory.STATUS_DISABLED.equals(p.getStatus()) ? p.getError()
                        : String.format("it still lists %s as %s", p.getId(), p.getStatus()), (a, b) -> a + "; " + b)));
        return ret;
    }

    private static FeaturePluginInventory listed(GetFeaturePluginsOnNodeReply reply, String pluginId) {
        return reply.getInventories() == null ? null : reply.getInventories().stream()
                .filter(p -> pluginId.equals(p.getId())).findFirst().orElse(null);
    }

    // its records as the plugin list shows them, and what its loader holds
    GetFeaturePluginsOnNodeReply onThisNode() {
        GetFeaturePluginsOnNodeReply reply = new GetFeaturePluginsOnNodeReply();
        List<FeaturePluginInventory> inventories = FeaturePlugins.installed();
        Set<String> loaded = new TreeSet<>(loader.loadedIds());
        inventories.forEach(inv -> {
            inv.setDeclaredDefaults(declaredDefaults.rows(inv.getId()));
            if (FeaturePluginInventory.STATUS_DISABLED.equals(inv.getStatus()) && loaded.contains(inv.getId())) {
                inv.setError(String.format("feature plugin %s still has running hooks, the management node stops it when"
                        + " they are done", inv.getId()));
            }
        });
        reply.setInventories(inventories);
        reply.setLoadedIds(new ArrayList<>(loaded));
        reply.setNodeUuid(managementNodeUuid());
        reply.setLoadedSha256(new TreeMap<>(loadedSha));
        reply.setRouterProblems(routerProblems());
        return reply;
    }

    // null, not reported, when they cannot be read
    private Map<String, Map<String, Map<String, String>>> routerProblems() {
        Map<String, Map<String, Map<String, String>>> ret = new HashMap<>();
        for (FeaturePluginAgentExtensionPoint ext : pluginRgty.getExtensionList(FeaturePluginAgentExtensionPoint.class)) {
            try {
                ret.putAll(ext.routerProblems());
            } catch (Throwable t) {
                logger.warn(String.format("%s could not read what routers report of feature plugins", ext.getClass().getSimpleName()), t);
                return null;
            }
        }
        return ret;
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
    Map<String, String> applyOnAllNodes(String packagePath, String pluginId) {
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
        // also what a by-hand zstack-ctl command changed in this node's index of agent parts, see syncFromPeer
        Map<String, String> here = applyAndPublish(true);
        fetchMissingPackagesLater();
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
        // Only the installing node writes roles, after every running peer has accepted the package.
        if (pluginId != null && failures.isEmpty()) {
            try {
                installRoles(pluginId);
            } catch (RuntimeException e) {
                logger.warn("failed to install roles for feature plugin " + pluginId, e);
                failures.put(managementNodeIp(), "cannot install roles for " + pluginId);
            }
        }
        return failures;
    }

    synchronized void installRoles(String id) {
        List<RBAC.Role> roles = loader.contractRoles(id);
        if (roles.isEmpty()) {
            // Even a replacement without a management-node part must not orphan existing grants.
            for (FeaturePluginRoleExtensionPoint provider : pluginRgty.getExtensionList(FeaturePluginRoleExtensionPoint.class)) {
                provider.installFeaturePluginRoles(id, loadedSha.get(id), roles);
            }
            return;
        }
        if (!loadedSha.containsKey(id)) {
            throw new CloudRuntimeException("missing loaded package for " + id);
        }
        roleProvider().installFeaturePluginRoles(id, loadedSha.get(id), roles);
    }

    private FeaturePluginRoleExtensionPoint roleProvider() {
        List<FeaturePluginRoleExtensionPoint> providers = pluginRgty.getExtensionList(FeaturePluginRoleExtensionPoint.class);
        if (providers.size() != 1) {
            throw new CloudRuntimeException("expected one feature plugin identity provider");
        }
        return providers.get(0);
    }

    // A package installed offline may first be loaded by more than one node. Identity serializes
    // writes against the desired package and verifies an existing grant instead of replacing it.
    private synchronized void reconcileRoles(Map<String, String> failures, Set<String> selectedIds) {
        for (String id : loader.loadedIds()) {
            if (failures.containsKey(id) || (selectedIds != null && !selectedIds.contains(id))) {
                continue;
            }
            try {
                installRoles(id);
            } catch (RuntimeException e) {
                logger.warn("failed to restore roles for feature plugin " + id, e);
                unloadFailed(id, "cannot restore plugin roles", failures);
            }
        }
    }

    // a plugin that is loaded and turned out not to work
    private void unloadFailed(String id, String reason, Map<String, String> failures) {
        try {
            loader.unload(id);
            loadedSha.remove(id);
        } catch (FeaturePluginLoader.Busy busy) {
            failures.put(id, busy.getMessage());
        }
        FeaturePlugins.setState(id, FeaturePluginInventory.STATUS_FAILED, reason);
        FeaturePlugins.setClassLoaders(loader.classLoaders());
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
            msg.setTimeout(TimeUnit.SECONDS.toMillis(PEER_APPLY_SECONDS));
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

    void addPackage(String packageName, byte[] content) throws IOException {
        File dir = Files.createTempDirectory("feature-plugin").toFile();
        try {
            File pkg = new File(dir, new File(packageName).getName());
            try {
                FileUtils.writeByteArrayToFile(pkg, content);
            } catch (IOException e) {
                // a full disk does not say where
                throw new IOException(String.format("cannot write %s: %s", pkg, e.getMessage()), e);
            }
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

    @SuppressWarnings("unchecked")
    void syncFromPeer(SyncFeaturePluginPackageMsg msg) {
        SyncFeaturePluginPackageReply reply = new SyncFeaturePluginPackageReply();
        try {
            if (msg.getContent() != null) {
                byte[] content = Base64.getDecoder().decode(msg.getContent());
                if (!DigestUtils.sha256Hex(content).equals(msg.getSha256())) {
                    throw new OperationFailureException(error("%s", String.format(
                            "feature plugin package[%s] is damaged in transit", msg.getPackageName())));
                }
                addPackage(msg.getPackageName(), content);
            }
            // Refuse an incompatible upgrade before reconcile removes the running copy.
            String id = msg.getPluginId();
            if (id != null) {
                Map<String, Object> plan = runCtlJson("reconcile --json --dry-run");
                List<Map<String, Object>> skipped = (List<Map<String, Object>>) plan.get("skipped");
                if (skipped != null) {
                    for (Map<String, Object> item : skipped) {
                        if (id.equals(item.get("id")) && FeaturePluginInventory.STATUS_INCOMPATIBLE.equals(item.get("status"))) {
                            throw new OperationFailureException(new ErrorCode(SysErrors.OPERATION_ERROR.toString(),
                                    "incompatible feature plugin " + id, String.valueOf(item.get("reason"))));
                        }
                    }
                }
            }
            runCtlJson("reconcile --json");
            refreshDrivers();
            // a by-hand zstack-ctl command may have changed this node's index without deploying it, its reconcile
            // then reports no change; the deployers compare and do nothing when the hosts are up to date
            Map<String, String> failures = applyAndPublish(true);
            // a plugin that fails here for another reason does not fail the change of another plugin
            String failure = id == null ? null : failures.get(id);
            if (failure != null) {
                reply.setError(operr(ORG_ZSTACK_CORE_PLUGIN_10002, "%s", failure));
            }
        } catch (OperationFailureException e) {
            reply.setError(e.getErrorCode());
        } catch (Throwable t) {
            // an Error too, the other node waits for the answer
            reply.setError(unexpected(t));
        }
        bus.reply(msg, reply);
        fetchMissingPackagesLater();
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
                reply.setError(error("%s", String.format("no feature plugin package with sha256[%s]", msg.getSha256())));
            } else {
                reply.setPackageName(new File(pkg.getPath()).getName());
                reply.setContent(Base64.getEncoder().encodeToString(Files.readAllBytes(new File(pkg.getPath()).toPath())));
            }
        } catch (OperationFailureException e) {
            reply.setError(e.getErrorCode());
        } catch (Throwable t) {
            // an Error too, the other node waits for the answer
            reply.setError(unexpected(t));
        }
        bus.reply(msg, reply);
    }

    ErrorCode unexpected(Throwable t) {
        logger.warn("a feature plugin operation failed", t);
        return error("%s", t instanceof Error ? t.toString() : t.getMessage());
    }

    // overridden by tests, which make errors without the platform's error facade
    ErrorCode error(String fmt, Object... args) {
        return operr(ORG_ZSTACK_CORE_PLUGIN_10002, fmt, args);
    }

    // the code's translation takes one argument, so the whole text is that argument

    ErrorCode installUndone(String pluginId, Map<String, String> failures, String undoResult) {
        return error("%s", String.format("feature plugin %s cannot be loaded, the install is undone: %s%s", pluginId,
                failures, undoResult == null ? "" : "; " + undoResult));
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
        Map<String, String> failures = applyOnAllNodes(null, null);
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
                    + " name its package: its data is kept; %s", pluginId, DELETE_LEFT_DATA));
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
                    + " could not unload it: %s; its data is kept%s; once those nodes have unloaded the plugin or are"
                    + " stopped, %s", pluginId, failures.keySet(), failures,
                    backup == null ? "" : String.format(" (backed up to %s on this management node)", backup),
                    DELETE_LEFT_DATA));
        }
        // The control tool owns the pre-uninstall backup. Recheck assignments under the role
        // locks only after all nodes have unloaded. Failure keeps the removal record for retry.
        if (ret.get("roleUuids") != null) {
            List<String> roles = (List<String>) ret.get("roleUuids");
            if (!roles.isEmpty()) {
                if (backup == null || backup.trim().isEmpty()) {
                    throw new CloudRuntimeException("missing role backup for feature plugin " + pluginId);
                }
                roleProvider().removeFeaturePluginRoles(pluginId, sha256, roles);
            }
        }
        try {
            String removed = (String) runCtlJson(String.format("remove-data %s --json --sha256 %s", pluginId, sha256))
                    .get("backup");
            return removed == null ? backup : removed;
        } catch (OperationFailureException e) {
            throw new CloudRuntimeException(String.format("feature plugin %s is uninstalled and unloaded, but its data"
                    + " could not be deleted: %s; once that is solved, %s", pluginId, e.getErrorCode().getDetails(),
                    DELETE_LEFT_DATA));
        }
    }

    private void changeState(String action, Collection<String> ids) {
        runCtlJson(String.format("%s %s --json", action, String.join(",", ids)));
        refreshDrivers();
        applyOnAllNodes(null, null);
    }

    /**
     * Unloads installed plugins on every running management node; their data and settings stay, and the database keeps
     * them disabled. A node where a hook still runs, or that does not answer, follows by itself (followStates).
     */
    void disable(Collection<String> ids) {
        changeState("disable", ids);
        Map<String, String> left = nodesNotStopped(ids);
        if (!left.isEmpty()) {
            throw new OperationFailureException(error("%s", String.format("feature plugins are disabled, but these"
                    + " management nodes may still run them, each stops them by itself once the cause is gone: %s", left)));
        }
    }

    /**
     * Loads disabled plugins on every running management node. One that not all of them run is disabled again, with
     * the plugins that require it; the others stay enabled.
     *
     * @param plugins id -&gt; sha256 of its package
     */
    void enable(Map<String, String> plugins) {
        if (plugins.isEmpty()) {
            return;
        }
        Map<String, String> silent = new LinkedHashMap<>();
        pluginsOnNodes(silent);
        if (!silent.isEmpty()) {
            throw new OperationFailureException(error("%s", String.format("a management node does not answer, no feature"
                    + " plugin is enabled: %s", String.join(", ", silent.keySet()))));
        }
        changeState("enable", new TreeSet<>(plugins.keySet()));
        Map<String, GetFeaturePluginsOnNodeReply> nodes = pluginsOnNodes(silent);
        Map<String, String> failed = new TreeMap<>();
        plugins.forEach((id, sha256) -> {
            Map<String, String> left = new LinkedHashMap<>(silent);
            nodes.forEach((node, reply) -> whyNotRunning(reply, id, sha256).ifPresent(why -> left.put(node, why)));
            if (left.isEmpty()) {
                try {
                    installRoles(id);
                } catch (RuntimeException e) {
                    logger.warn("failed to restore roles for feature plugin " + id, e);
                    left.put(managementNodeIp(), "cannot restore its roles");
                }
            }
            if (!left.isEmpty()) {
                failed.put(id, left.toString());
            }
        });
        if (failed.isEmpty()) {
            return;
        }
        boolean more = true;
        while (more) {
            more = false;
            for (FeaturePluginInventory p : FeaturePlugins.records()) {
                if (plugins.containsKey(p.getId()) && !failed.containsKey(p.getId())
                        && p.getRequires().stream().anyMatch(r -> failed.containsKey(r.get("id")))) {
                    failed.put(p.getId(), "a feature plugin it requires cannot be enabled");
                    more = true;
                }
            }
        }
        changeState("disable", failed.keySet());
        throw new OperationFailureException(error("%s", failed.entrySet().stream()
                .map(e -> String.format("feature plugin %s cannot be enabled: %s", e.getKey(), e.getValue()))
                .collect(Collectors.joining("; "))));
    }

    // the descriptor zstack-ctl recorded for the installed plugin, null without one
    String recordedDescriptor(String pluginId) {
        return Q.New(FeaturePluginVO.class).select(FeaturePluginVO_.descriptor).eq(FeaturePluginVO_.id, pluginId)
                .findValue();
    }

    /**
     * Whether the installed plugin has lifecycle.cleanup statements: the rows in platform tables they delete, which its
     * load may have made, go only with its removal (remove-data), after a backup of them.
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
            return cleanup instanceof List && !((List<?>) cleanup).isEmpty();
        } catch (RuntimeException e) {
            logger.warn(String.format("cannot read the descriptor recorded for feature plugin %s, the undo of its"
                    + " install removes only what the install created", pluginId), e);
            return false;
        }
    }

    /**
     * Goes back to the package installed before (previous), or to no plugin. The undo of a first install then
     * removes what that install of package sha256 created (created, both as zstack-ctl install reported them) and,
     * for a plugin with lifecycle.cleanup statements, what they delete (the rows its load made in platform tables),
     * with zstack-ctl remove-data after its backup, once every running node has unloaded the plugin; the undo of an
     * upgrade removes nothing.
     *
     * @return what the caller's refusal adds: that the data was removed and where its backup is, why it is kept and
     * the undo's own removal that removes it, that it may be partly removed and the command that finishes it, why
     * the undo did not finish, or which nodes did not go back; null if nothing
     */
    String undoInstall(String pluginId, FeaturePluginVO previous, String sha256, List<String> created) {
        boolean createdData = previous == null && created != null && !created.isEmpty();
        // read before the rollback takes the record out
        boolean cleanup = previous == null && cleansUpAtRemoval(pluginId);
        boolean removes = createdData || cleanup;
        String what = !cleanup ? "the data the install created" : createdData
                ? "the data the install created and the data the plugin made in platform tables"
                : "the data the plugin made in platform tables";
        // the undo's own removal by hand, every node stopped (zstack-ctl cannot ask a running node): an uninstall
        // again takes the whole package's data, also what an earlier install left and this undo keeps. A name or
        // checksum zstack-ctl did not report is never put on the command line; an empty list: only what the cleanup
        // statements delete
        String createdArg = createdData ? String.join(",", created) : "''";
        String stop = sha256 == null || !SHA256.matcher(sha256).matches() || createdData
                && !created.stream().allMatch(n -> CREATED_NAME.matcher(n).matches()) ? null : String.format(
                "stop every management node, run zstack-ctl plugin remove-data %s --sha256 %s --created %s, then start"
                + " them (zsha2 stop-node and zsha2 start-node on a zsha2 pair)", pluginId, sha256, createdArg);
        boolean rolledBack = false;
        boolean disabled = previous != null && previous.getState() == FeaturePluginState.Disabled;
        Map<String, String> failures;
        try {
            String packagePath = null;
            if (previous == null) {
                // its dataKept is for a rollback by hand: its ways take the whole package's data, the undo only what
                // the install created
                runCtlJson(String.format("uninstall %s --json --rollback", pluginId));
                rolledBack = true;
            } else {
                String path = packages().stream().filter(p -> previous.getSha256().equals(p.getSha256()))
                        .map(FeaturePluginPackageInventory::getPath).findFirst()
                        .orElseThrow(() -> new CloudRuntimeException(String.format(
                                "the package of feature plugin %s %s is gone", pluginId, previous.getVersion())));
                if (disabled) {
                    // the install enabled it, the rollback leaves the state as it is
                    runCtlJson(String.format("disable %s --json", pluginId));
                }
                // the previous version is lower than the recorded one, --rollback skips that check; the other nodes
                // get the package under the name zstack-ctl stored it
                packagePath = (String) runCtlJson(String.format("install %s --json --rollback", path)).get("package");
            }
            refreshDrivers();
            failures = applyOnAllNodes(packagePath, null);
        } catch (Throwable t) {
            logger.warn(String.format("failed to undo the install of feature plugin %s", pluginId), t);
            String why = t instanceof OperationFailureException ? ((OperationFailureException) t).getErrorCode().getDetails()
                    : t.getMessage();
            // a failed rollback may leave the plugin installed, and remove-data refuses an installed plugin
            return !removes ? String.format("the undo did not finish: %s", why) : rolledBack && stop != null
                    ? String.format("%s is kept, the undo did not finish: %s; to remove it, %s, or install the same"
                            + " package again", what, why, stop)
                    : String.format("%s is kept, the undo did not finish: %s", what, why);
        }
        if (!removes) {
            // by state, as an uninstall: a node that keeps the other version may report no failure
            Map<String, String> left = previous == null ? nodesRunning(pluginId) : disabled
                    ? nodesNotStopped(Collections.singleton(pluginId)) : nodesNotRunning(pluginId, previous.getSha256());
            for (Map.Entry<String, String> e : left.entrySet()) {
                if (failures.containsKey(e.getKey())) {
                    e.setValue(failures.get(e.getKey()) + "; " + e.getValue());
                }
            }
            return left.isEmpty() ? null : String.format("management nodes %s %s: %s; the next install or uninstall of a"
                    + " plugin changes that, or a restart of such a node", left.keySet(), previous == null || disabled
                    ? "still have the plugin" : "do not run version " + previous.getVersion(), left);
        }
        // nothing was backed up or deleted yet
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
            // nothing was backed up or deleted
            return String.format("%s is kept: management nodes %s could not unload the plugin: %s; to remove it, %s,"
                    + " or install the same package again", what, failures.keySet(), failures, stop);
        }
        try {
            String backup = (String) runCtlJson(String.format("remove-data %s --json --sha256 %s --created %s",
                    pluginId, sha256, createdArg)).get("backup");
            // no backup: nothing of it was left to remove
            return backup == null ? null : String.format("%s was removed, backed up to %s on management node %s",
                    what, backup, managementNodeIp());
        } catch (OperationFailureException e) {
            if (!cleanup) {
                // the removal ran and failed: its own error says what state the data is in; run again, the same
                // removal finishes what a stopped one left
                return String.format("%s is kept: %s; to remove it, %s", what, e.getErrorCode().getDetails(), stop);
            }
            // the cleanup statements run after the backup and before the drops, so a later failure leaves the data
            // partly removed (backed up): zstack-ctl's error, a backup it names, and the removal that finishes it
            return String.format("%s may be partly removed: zstack-ctl plugin remove-data failed: %s; to finish it, %s",
                    what, e.getErrorCode().getDetails(), stop);
        }
    }

    /** The last ready hook of the platform: a plugin whose own hook fails is marked Failed and the node goes on. */
    @Override
    public void managementNodeReady() {
        try {
            Map<String, String> failures = loader.callReadyHooks();
            synchronized (this) {
                new HashMap<>(failures).forEach((id, reason) -> {
                    unloadFailed(id, reason, failures);
                    // its ui goes with the next check of the licenses
                    licensedPluginPublicationPending |= licensedSha.containsKey(id);
                });
            }
            failures.forEach((id, reason) -> logger.warn(String.format("feature plugin %s is not loaded: %s", id, reason)));
        } catch (Throwable t) {
            logger.warn("failed to call the ready hooks of feature plugins", t);
        }
        ready = true;
        fetchMissingPackagesLater();
        thdf.submitPeriodicTask(new PeriodicTask() {
            private boolean told;

            @Override
            public TimeUnit getTimeUnit() {
                return TimeUnit.SECONDS;
            }

            @Override
            public long getInterval() {
                return STATE_LOOK_SECONDS;
            }

            @Override
            public String getName() {
                return "follow-states-of-feature-plugins";
            }

            @Override
            public void run() {
                try {
                    // not at the start itself: until the other nodes know of this one, two may be in charge of the alarm
                    List<String> failed = told ? Collections.emptyList() : FeaturePlugins.failedToLoad();
                    told = true;
                    if (!failed.isEmpty()) {
                        fireLoadFailed(String.join(",", failed));
                    }
                    followStates();
                } catch (Throwable t) {
                    // thrown on, it would end the periodic task
                    logger.warn("failed to follow the states of feature plugins", t);
                }
            }
        }, STATE_LOOK_SECONDS);
    }

    // overridden by tests, which have no event facade
    void fireLoadFailed(String pluginIds) {
        FeaturePlugins.fire(ManagementNodeCanonicalEvent.FEATURE_PLUGIN_LOAD_FAILED_PATH, pluginIds);
    }

    // the package of each plugin in the database, see desiredPackage(); overridden by tests, which have no database
    Map<String, String> desiredPlugins() {
        Map<String, String> ret = new HashMap<>();
        List<Tuple> plugins = Q.New(FeaturePluginVO.class)
                .select(FeaturePluginVO_.id, FeaturePluginVO_.state, FeaturePluginVO_.sha256).listTuple();
        plugins.forEach(t -> ret.put(t.get(0, String.class),
                desiredPackage(t.get(1, FeaturePluginState.class) == FeaturePluginState.Disabled, t.get(2, String.class))));
        return ret;
    }

    /**
     * What zstack-ctl plugin changes by hand, on any node, takes effect on this running node; a disabled or uninstalled
     * plugin whose hooks still ran when it was to be unloaded is unloaded once they are done.
     */
    void followStates() throws IOException {
        if (!desiredPlugins().equals(desiredHere)) {
            // an operation through the API that runs now changes this node itself
            withOperationLock(() -> { });
            fetchMissingPackages();
            return;
        }
        synchronized (this) {
            Set<String> stopped = new HashSet<>(loader.loadedIds());
            stopped.removeIf(id -> desiredHere.containsKey(id) && !StringUtils.startsWith(desiredHere.get(id), DISABLED_MARK));
            if (!stopped.isEmpty()) {
                List<FeaturePluginInventory> records = FeaturePlugins.records().stream()
                        .filter(r -> stopped.contains(r.getId())).collect(Collectors.toList());
                apply(records, stopped);
                records.stream().filter(r -> r.getStatus() != null)
                        .forEach(r -> FeaturePlugins.setState(r.getId(), r.getStatus(), r.getError()));
            }
        }
    }

    // a node may go away between its change of the desired plugins and its message to this one, or the two may not reach
    // each other: this node looks when one leaves, and when one is back, which then gives the packages
    @Override
    public void nodeJoin(ManagementNodeInventory inv) {
        fetchMissingPackagesLater();
    }

    @Override
    public void nodeLeft(ManagementNodeInventory inv) {
        fetchMissingPackagesLater();
    }

    @Override
    public void iAmDead(ManagementNodeInventory inv) {
    }

    @Override
    public void iJoin(ManagementNodeInventory inv) {
    }

    // overridden by tests
    void fetchMissingPackagesLater() {
        if (!ready) {
            // the ready hook does it
            return;
        }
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
        // a package this node has, but did not lay out: the node that installed the plugin went away before it told this one
        List<String> materialized = (List<String>) plan.get("materialized");
        // zstack-ctl plugin, typed by hand on this node, changed its files and told no one
        boolean told = desiredPlugins().equals(desiredHere);
        if (told && Stream.of(missing, removed, materialized).allMatch(l -> l == null || l.isEmpty())) {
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
                msg.setTimeout(TimeUnit.SECONDS.toMillis(PEER_APPLY_SECONDS));
                bus.makeServiceIdByManagementNodeId(msg, PluginManager.SERVICE_ID, peer.getUuid());
                MessageReply reply = bus.call(msg);
                if (reply.isSuccess()) {
                    FetchFeaturePluginPackageReply r = reply.castReply();
                    addPackage(name, Base64.getDecoder().decode(r.getContent()));
                    break;
                }
            }
        }

        logger.info(String.format("the feature plugins of this node are not in the desired state, applying it; packages"
                + " missing before: %s; not laid out before: %s; no longer installed: %s", missing, materialized, removed));
        withOperationLock(() -> {
            // zstack-ctl also takes out what runs here of a plugin that cannot be brought to the desired state on this
            // node, e.g. the old version while no other node gives the new one; it stays, this may be the only node left
            Map<String, Object> now = runCtlJson("reconcile --json --dry-run");
            List<String> leaving = (List<String>) now.getOrDefault("removed", new ArrayList<>());
            List<Map<String, Object>> skipped = (List<Map<String, Object>>) now.getOrDefault("skipped", new ArrayList<>());
            List<Map<String, Object>> stuck = skipped.stream().filter(s -> leaving.contains(s.get("id"))
                    && !FeaturePluginInventory.STATUS_DISABLED.equals(s.get("status"))).collect(Collectors.toList());
            if (!stuck.isEmpty()) {
                logger.warn(String.format("feature plugins run on this node and cannot be brought to the desired state here,"
                        + " they stay and nothing is changed: %s", stuck));
                return;
            }
            List<String> arrived = (List<String>) now.getOrDefault("materialized", new ArrayList<>());
            if (leaving.isEmpty() && arrived.isEmpty() && desiredPlugins().equals(desiredHere)) {
                // no node gives the missing packages: an operation of a user would wait for a pass that changes nothing
                return;
            }
            Map<String, Object> result = runCtlJson("reconcile --json");
            refreshDrivers();
            Map<String, String> failures = applyAndPublish(!told || agentChanged(result));
            reconcileRoles(failures, null);
            failures.forEach((id, error) ->
                    logger.warn(String.format("feature plugin %s is not loaded: %s", id, error)));
        });
    }

    // overridden by tests, which have no database; zstack-ctl's own lock covers the commands of this node only, and an
    // operation may run on a node that has just joined
    void withOperationLock(Runnable change) {
        GLock lock = new GLock(PluginManagerImpl.FEATURE_PLUGIN_OPERATION_SIGNATURE, OPERATION_WAIT_SECONDS);
        // with it an operation of a user on this node would wait as long as this one, instead of being refused
        lock.setAlsoUseMemoryLock(false);
        lock.lock();
        try {
            change.run();
        } finally {
            lock.unlock();
        }
    }
}
