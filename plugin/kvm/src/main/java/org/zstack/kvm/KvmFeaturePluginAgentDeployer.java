package org.zstack.kvm;

import org.apache.commons.io.FileUtils;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.web.util.UriComponentsBuilder;
import org.zstack.compute.host.HostGlobalConfig;
import org.zstack.core.CoreGlobalProperty;
import org.zstack.core.ansible.SshFileMd5Checker;
import org.zstack.core.asyncbatch.While;
import org.zstack.core.cloudbus.CloudBus;
import org.zstack.core.cloudbus.CloudBusCallBack;
import org.zstack.core.cloudbus.ResourceDestinationMaker;
import org.zstack.core.db.Q;
import org.zstack.core.plugin.FeaturePluginAgentExtensionPoint;
import org.zstack.core.thread.ChainTask;
import org.zstack.core.thread.PeriodicTask;
import org.zstack.core.thread.SyncTaskChain;
import org.zstack.core.thread.Task;
import org.zstack.core.thread.ThreadFacade;
import org.zstack.header.core.AsyncBackup;
import org.zstack.header.core.NoErrorCompletion;
import org.zstack.header.core.NopeWhileDoneCompletion;
import org.zstack.header.core.ReturnValueCompletion;
import org.zstack.header.core.WhileDoneCompletion;
import org.zstack.header.core.workflow.Flow;
import org.zstack.header.core.workflow.FlowTrigger;
import org.zstack.header.core.workflow.NoRollbackFlow;
import org.zstack.header.tag.SystemTagVO;
import org.zstack.header.tag.SystemTagVO_;
import org.zstack.tag.PatternedSystemTag;
import org.zstack.tag.SystemTagCreator;
import org.zstack.header.core.external.plugin.FeaturePluginInventory;
import org.zstack.header.core.external.plugin.FeaturePluginState;
import org.zstack.header.core.external.plugin.FeaturePluginVO;
import org.zstack.header.core.external.plugin.FeaturePluginVO_;
import org.zstack.header.errorcode.ErrorCode;
import org.zstack.header.errorcode.ErrorCodeList;
import org.zstack.header.exception.CloudRuntimeException;
import org.zstack.header.host.HostConstant;
import org.zstack.header.host.HostState;
import org.zstack.header.host.HostStatus;
import org.zstack.header.host.HostVO;
import org.zstack.header.host.HostVO_;
import org.zstack.header.host.ReconnectHostMsg;
import org.zstack.header.managementnode.ManagementNodeReadyExtensionPoint;
import org.zstack.header.message.MessageReply;
import org.zstack.header.rest.JsonAsyncRESTCallback;
import org.zstack.header.rest.RESTFacade;
import org.zstack.kvm.KVMAgentCommands.ApplyFeaturePluginCmd;
import org.zstack.kvm.KVMAgentCommands.ApplyFeaturePluginRsp;
import org.zstack.kvm.KVMAgentCommands.FeaturePluginPackagesCmd;
import org.zstack.kvm.KVMAgentCommands.FeaturePluginPackagesRsp;
import org.zstack.kvm.KVMAgentCommands.HostFactCmd;
import org.zstack.kvm.KVMAgentCommands.HostFactResponse;
import org.zstack.utils.ShellResult;
import org.zstack.utils.ShellUtils;
import org.zstack.utils.Utils;
import org.zstack.utils.logging.CLogger;
import org.zstack.utils.path.PathUtil;

import javax.persistence.Tuple;

import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.function.BiConsumer;
import java.util.function.Consumer;
import java.util.function.Predicate;
import java.util.stream.Collectors;

import static org.zstack.utils.CollectionDSL.e;
import static org.zstack.utils.CollectionDSL.map;

/**
 * Deploys the kvmagent parts of feature plugins. zstack-ctl keeps them with an index in &lt;dataDir&gt;/feature-plugins/agent;
 * they are copied into the kvm ansible module, whose playbook deploys them to a host with another copy of the index when
 * it connects, and pushed to the connected hosts when they change. A host that did not take a push is reconnected once
 * no task runs on it; a host that refused or failed to load the pushed version keeps the version it ran and is marked
 * with the reason, which a reconnect would not cure. The system packages an agent part depends on are installed when its
 * plugin package is uploaded, a host that could not install them gets them from the playbook.
 */
public class KvmFeaturePluginAgentDeployer implements FeaturePluginAgentExtensionPoint, KVMHostAddSshFileMd5CheckerExtensionPoint,
        KVMHostConnectExtensionPoint, ManagementNodeReadyExtensionPoint {
    private static final CLogger logger = Utils.getLogger(KvmFeaturePluginAgentDeployer.class);
    // where the kvm playbook keeps the index of the feature plugins it deployed
    private static final String HOST_INDEX = "/var/lib/zstack/kvm/feature-plugin-packages/index";
    // for the answer of a connecting host, whose connection waits for it
    private static final long APPLY_TIMEOUT = TimeUnit.SECONDS.toMillis(8);
    // for the answer of a connected host: an agent part may take 60 s to clean up and 10 s to stop
    private static final long PUSH_TIMEOUT = TimeUnit.SECONDS.toMillis(90);
    // how long a change of the agent parts waits for the answers of the hosts it pushed to
    private static final long PUSH_WAIT_SECONDS = 15;
    // how often the connected hosts still marked waiting are looked at
    private static final long RECONNECT_INTERVAL_SECONDS = 30;
    private static final String MARK_PREFIX = "featurePlugin::deploying::";
    // what a mark says of a host: it gets the agent part when it connects, it refused it, or it failed to load it
    static final String STATE_WAITING = "Waiting";
    static final String STATE_REFUSED = "Refused";
    static final String STATE_FAILED = "Failed";
    static final int MAX_REASON = 512;

    @Autowired
    private CloudBus bus;
    @Autowired
    private ResourceDestinationMaker destMaker;
    @Autowired
    private ThreadFacade thdf;
    @Autowired
    private RESTFacade restf;
    @Autowired
    @Qualifier("KVMHostFactory")
    private KVMHostFactory factory;

    // the hosts being asked for running tasks or reconnected because of a push
    private final Set<String> reconnecting = ConcurrentHashMap.newKeySet();
    // {host uuid, plugin id} of each push without an answer, also of those still in line; the arrays themselves
    private final Set<String[]> unanswered = ConcurrentHashMap.newKeySet();
    // plugin ids whose agent parts changed while a host was connecting, after its playbook may have deployed the old ones
    private final Map<String, Set<String>> missedByConnectingHosts = new ConcurrentHashMap<>();
    // the index this management node had when it stopped, null before its start deployed the module
    private volatile Map<String, String> indexOfLastRun;

    private File moduleDir() {
        return new File(PathUtil.join(PathUtil.getZStackHomeFolder(), "ansible", "files", "kvm", "feature-plugins"));
    }

    // package-private: unit tests point it at a file of their own
    String index() {
        return PathUtil.join(moduleDir().getAbsolutePath(), "index");
    }

    private static Map<String, String> readIndex(File index) {
        Map<String, String> ret = new TreeMap<>();
        if (!index.exists()) {
            return ret;
        }
        try {
            for (String line : FileUtils.readLines(index, StandardCharsets.UTF_8)) {
                String[] parts = line.trim().split(" ");
                if (parts.length == 2) {
                    ret.put(parts[0], parts[1]);
                }
            }
        } catch (IOException e) {
            throw new CloudRuntimeException(String.format("cannot read %s", index), e);
        }
        return ret;
    }

    // not while copyAgentParts() replaces it
    private synchronized Map<String, String> currentIndex() {
        return readIndex(new File(index()));
    }

    /**
     * Copies the agent parts into the kvm ansible module, after deploying the module replaced it.
     *
     * @return the index the module had before, plugin id -&gt; sha256
     */
    synchronized Map<String, String> copyAgentParts() {
        File src = Paths.get(CoreGlobalProperty.DATA_DIR, "feature-plugins", "agent").toFile();
        Map<String, String> before = readIndex(new File(index()));
        // copied beside the module, then renamed: the playbooks of connecting hosts read the module meanwhile
        File copy = new File(moduleDir().getParentFile().getParentFile(), "kvm-feature-plugins.new");
        try {
            FileUtils.deleteDirectory(copy);
            if (src.isDirectory()) {
                FileUtils.copyDirectory(src, copy);
            }
            FileUtils.deleteDirectory(moduleDir());
            if (copy.isDirectory()) {
                FileUtils.moveDirectory(copy, moduleDir());
            }
        } catch (IOException e) {
            throw new CloudRuntimeException(String.format("cannot copy the agent parts of feature plugins from %s", src), e);
        }
        return before;
    }

    /**
     * Deploys the kvm ansible module without the agent parts in it and copies them back. With them the module never
     * equals the platform's own files: the platform takes its agent for changed at every start of the management node
     * and connects all hosts again.
     */
    synchronized void deployModule(Runnable deploy) {
        indexOfLastRun = readIndex(new File(index()));
        try {
            FileUtils.deleteDirectory(moduleDir());
        } catch (IOException e) {
            throw new CloudRuntimeException(String.format("cannot take the agent parts of feature plugins out of %s",
                    moduleDir()), e);
        }
        deploy.run();
        copyAgentParts();
    }

    /**
     * @return whether the agent parts changed while this management node was down: its hosts get them when they connect
     */
    boolean changedSinceLastRun() {
        return indexOfLastRun != null && !indexOfLastRun.equals(readIndex(new File(index())));
    }

    @Override
    public SshFileMd5Checker getSshFileMd5Checker(KVMHostVO host) {
        if (!new File(index()).exists()) {
            return null;
        }

        SshFileMd5Checker checker = new SshFileMd5Checker();
        checker.setUsername(host.getUsername());
        checker.setPassword(host.getPassword());
        checker.setSshPort(host.getPort());
        checker.setTargetIp(host.getManagementIp());
        checker.addSrcDestPair(index(), HOST_INDEX);
        return checker;
    }

    private static ApplyFeaturePluginCmd applyCmd(String pluginId, Map<String, String> index, Map<String, String> archives) {
        ApplyFeaturePluginCmd cmd = new ApplyFeaturePluginCmd();
        cmd.pluginId = pluginId;
        cmd.sha256 = index.get(pluginId);
        cmd.archive = archives.get(pluginId);
        return cmd;
    }

    // base64 of the agent archive of each plugin that changed, read once for all hosts, not while copyAgentParts() replaces them
    private synchronized Map<String, String> archives(Set<String> pluginIds, Map<String, String> index) {
        Map<String, String> ret = new HashMap<>();
        for (String id : pluginIds) {
            if (index.get(id) == null) {
                continue;
            }
            try {
                ret.put(id, Base64.getEncoder().encodeToString(Files.readAllBytes(Paths.get(index()).resolveSibling(id + ".tar.gz"))));
            } catch (IOException e) {
                throw new CloudRuntimeException(String.format("cannot read the agent part of feature plugin %s", id), e);
            }
        }
        return ret;
    }

    @Override
    public void agentPartsChanged() {
        Map<String, String> before = copyAgentParts();
        Map<String, String> after = readIndex(new File(index()));
        Set<String> changed = new TreeSet<>(before.keySet());
        changed.addAll(after.keySet());
        changed.removeIf(id -> Objects.equals(before.get(id), after.get(id)));
        if (changed.isEmpty()) {
            return;
        }

        List<String> connecting = Q.New(HostVO.class).select(HostVO_.uuid)
                .eq(HostVO_.hypervisorType, KVMConstant.KVM_HYPERVISOR_TYPE)
                .eq(HostVO_.status, HostStatus.Connecting)
                .listValues();
        List<Tuple> disconnected = Q.New(HostVO.class).select(HostVO_.uuid, HostVO_.status)
                .eq(HostVO_.hypervisorType, KVMConstant.KVM_HYPERVISOR_TYPE)
                .eq(HostVO_.status, HostStatus.Disconnected)
                .listTuple();
        clearOnChange(changed, after, disconnected.stream().map(t -> new String[]{t.get(0, String.class),
                t.get(1, HostStatus.class).toString()}).collect(Collectors.toList()), destMaker::isManagedByUs);
        // their connections push them, until then they are not ready there
        connecting.stream().filter(destMaker::isManagedByUs).forEach(h -> {
            missedByConnectingHosts.computeIfAbsent(h, k -> ConcurrentHashMap.newKeySet()).addAll(changed);
            changed.stream().filter(id -> after.containsKey(id)).forEach(id -> mark(h, id, STATE_WAITING, null, null));
        });

        List<String[]> pushes = new ArrayList<>();
        connectedHosts().stream().filter(destMaker::isManagedByUs).forEach(h -> changed.forEach(id -> pushes.add(new String[]{h, id})));
        if (pushes.isEmpty()) {
            return;
        }

        Map<String, String> archives = archives(changed, after);
        logger.info(String.format("push the kvmagent parts of feature plugins %s to %s hosts", changed, pushes.size() / changed.size()));
        pushAndWait(pushes, after, archives, HostGlobalConfig.HOST_LOAD_PARALLELISM_DEGREE.value(Integer.class),
                TimeUnit.SECONDS.toMillis(PUSH_WAIT_SECONDS));
    }

    /**
     * Pushes the agent parts, marks each host as soon as it answers, and returns once every host answered or at
     * waitMillis: a host that has not answered then is marked waiting, as a connecting host is, until its answer marks
     * it. The hosts still waiting after the last answer are reconnected.
     *
     * @param pushes {host uuid, plugin id}
     */
    void pushAndWait(List<String[]> pushes, Map<String, String> index, Map<String, String> archives, int parallelism,
                     long waitMillis) {
        unanswered.addAll(pushes);
        CountDownLatch answered = new CountDownLatch(pushes.size());
        new While<>(pushes).step((push, completion) -> push(push[0], applyCmd(push[1], index, archives), completion, answer -> {
            // after the waiting mark, if the wait wrote it
            synchronized (push) {
                if (answer != null) {
                    markAnswered(push[0], push[1], answer, index);
                }
                unanswered.remove(push);
            }
            answered.countDown();
        }), parallelism).run(new WhileDoneCompletion(null) {
            @Override
            public void done(ErrorCodeList errorCodeList) {
                reconnectWaitingHosts();
            }
        });

        try {
            if (answered.await(waitMillis, TimeUnit.MILLISECONDS)) {
                return;
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
        for (String[] p : pushes) {
            synchronized (p) {
                // an uninstalled plugin is marked only when a host answers that it could not remove it
                if (unanswered.contains(p) && index.containsKey(p[1])) {
                    logger.info(String.format("host[uuid:%s] has not answered the push of feature plugin %s in %s ms, it is"
                            + " marked waiting until it does", p[0], p[1], waitMillis));
                    mark(p[0], p[1], STATE_WAITING, null, null);
                }
            }
        }
    }

    static String pushQueue(String hostUuid) {
        return String.format("push-feature-plugins-to-host-%s", hostUuid);
    }

    /**
     * Pushes a plugin's agent part to a host. The call goes to the agent itself: in the queue of the host it would wait
     * for the tasks that run there, however long they take. A host gets one push at a time, so that a later change never
     * overtakes an earlier one, and a push without any answer once more. Package-private, unit tests replace it.
     *
     * @param answered gets {state, version, reason} as answer() gives them, null when the part changed again meanwhile:
     *                 the push of that change follows
     */
    void push(String hostUuid, ApplyFeaturePluginCmd cmd, NoErrorCompletion completion, Consumer<String[]> answered) {
        thdf.chainSubmit(new ChainTask(completion) {
            @Override
            public String getSyncSignature() {
                return pushQueue(hostUuid);
            }

            @Override
            public void run(SyncTaskChain chain) {
                call(chain, true);
            }

            private void call(SyncTaskChain chain, boolean again) {
                try {
                    if (!Objects.equals(cmd.sha256, currentIndex().get(cmd.pluginId))) {
                        end(chain, null);
                        return;
                    }
                    apply(factory.getHostContext(hostUuid).buildUrl(KVMConstant.FEATURE_PLUGIN_APPLY_PATH), cmd, PUSH_TIMEOUT, chain, (rsp, err) -> {
                        if (rsp == null && again) {
                            logger.warn(String.format("host[uuid:%s] gave no answer to the push of feature plugin %s, it is pushed once more: %s",
                                    hostUuid, cmd.pluginId, err));
                            call(chain, false);
                        } else {
                            end(chain, answer(rsp, err));
                        }
                    });
                } catch (Throwable t) {
                    // the host was deleted meanwhile, for one
                    end(chain, new String[]{STATE_WAITING, null, t.toString()});
                }
            }

            private void end(SyncTaskChain chain, String[] answer) {
                // the next push to the host marks after this one
                answered.accept(answer);
                chain.next();
                completion.done();
            }

            @Override
            public String getName() {
                return String.format("push-feature-plugin-%s-to-host-%s", cmd.pluginId, hostUuid);
            }
        });
    }

    /**
     * Once after the start: a host that stays connected while its management node restarts is not asked what it runs. It
     * may have the agent part of a change that was undone, from a node that was cut off from the others meanwhile.
     */
    void compareConnectedHosts() {
        // zstack-ctl, typed by hand while this node started, may have changed the parts after the module got them
        agentPartsChanged();
        if (!new File(index()).exists()) {
            // no agent part ever came to this node
            return;
        }
        Map<String, String> index = currentIndex();
        int parallelism = HostGlobalConfig.HOST_LOAD_PARALLELISM_DEGREE.value(Integer.class);
        List<String[]> pushes = Collections.synchronizedList(new ArrayList<>());
        List<String> hosts = connectedHosts().stream().filter(destMaker::isManagedByUs).collect(Collectors.toList());
        new While<>(hosts).step((hostUuid, completion) -> {
            try {
                String url = factory.getHostContext(hostUuid).buildUrl(KVMConstant.KVM_HOST_FACT_PATH);
                restf.asyncJsonPost(url, new HostFactCmd(), new JsonAsyncRESTCallback<HostFactResponse>(completion) {
                    @Override
                    public void fail(ErrorCode err) {
                        // its next connection compares them
                        completion.done();
                    }

                    @Override
                    public void success(HostFactResponse rsp) {
                        if (rsp.getFeaturePlugins() != null) {
                            deployedOtherwise(rsp.getFeaturePlugins(), index).forEach(id -> pushes.add(new String[]{hostUuid, id}));
                        }
                        completion.done();
                    }

                    @Override
                    public Class<HostFactResponse> getReturnClass() {
                        return HostFactResponse.class;
                    }
                }, TimeUnit.MILLISECONDS, PUSH_TIMEOUT);
            } catch (Throwable t) {
                // the host was deleted meanwhile, for one
                completion.done();
            }
        }, parallelism).run(new WhileDoneCompletion(null) {
            @Override
            public void done(ErrorCodeList errorCodeList) {
                // a change this node is still to follow, or took over since, brings its own pushes
                Map<String, String> enabled = enabledPlugins();
                pushes.removeIf(push -> !Objects.equals(enabled.get(push[1]), index.get(push[1])));
                if (pushes.isEmpty()) {
                    return;
                }
                logger.warn(String.format("connected hosts run other kvmagent parts of feature plugins than this management"
                        + " node lists, changed on them now: %s", pushes.stream().map(Arrays::toString).collect(Collectors.toList())));
                pushAndWait(pushes, index, archives(pushes.stream().map(push -> push[1]).collect(Collectors.toSet()), index), parallelism, 0);
            }
        });
    }

    // answered gets the response or, when there is none, the error; the log leaves out the body, which holds the archive
    private void apply(String url, ApplyFeaturePluginCmd cmd, long timeout, AsyncBackup backup,
                       BiConsumer<ApplyFeaturePluginRsp, ErrorCode> answered) {
        restf.asyncJsonPostWithSafeLogging(url, cmd, new JsonAsyncRESTCallback<ApplyFeaturePluginRsp>(backup) {
            @Override
            public void fail(ErrorCode err) {
                answered.accept(null, err);
            }

            @Override
            public void success(ApplyFeaturePluginRsp rsp) {
                answered.accept(rsp, null);
            }

            @Override
            public Class<ApplyFeaturePluginRsp> getReturnClass() {
                return ApplyFeaturePluginRsp.class;
            }
        }, TimeUnit.MILLISECONDS, timeout);
    }

    /**
     * Marks or clears a host by its answer; a mark that cannot be written is logged. A plugin the index no longer lists
     * (uninstalled) is marked only on a host that could not remove it, until that host is reconnected.
     *
     * @param answer {state (null: the host runs the pushed version), version, reason}
     * @param index the index pushed, plugin id -&gt; sha256
     */
    void markAnswered(String hostUuid, String pluginId, String[] answer, Map<String, String> index) {
        if (answer[0] != null) {
            logger.warn(String.format("host[uuid:%s] does not run the kvmagent part of feature plugin %s pushed to it (%s): %s",
                    hostUuid, pluginId, answer[0], answer[2]));
        }
        if (answer[0] == null || !index.containsKey(pluginId) && !reconnects(answer[0])) {
            // the host runs what the index lists now, or the plugin is gone: a mark from before no longer holds
            clearDeploying(hostUuid, pluginId);
        } else {
            mark(hostUuid, pluginId, answer[0], answer[1], answer[2]);
        }
    }

    /**
     * After the agent parts changed: an uninstalled plugin's refused or failed marks go on every host; a changed
     * plugin's go on the Disconnected hosts this node manages, whose reasons were about the version before (they are
     * not made waiting: they get the plugin when they connect, which marks them again). A Connecting host is left to its
     * connect flow, which may just have marked it, and another node's host to that node: it may be marked waiting
     * already because it could not remove the plugin.
     *
     * @param hosts {uuid, status} of KVM hosts
     * @param ours whether this node manages the host
     */
    void clearOnChange(Set<String> changed, Map<String, String> after, List<String[]> hosts, Predicate<String> ours) {
        for (String id : changed) {
            if (!after.containsKey(id)) {
                deleteQuietly(null, id, markTag(id, STATE_WAITING, null, null) + "::%");
                continue;
            }
            for (String[] host : hosts) {
                if (HostStatus.Disconnected.toString().equals(host[1]) && ours.test(host[0])) {
                    deleteQuietly(host[0], id, markTag(id, STATE_WAITING, null, null) + "::%");
                }
            }
        }
    }

    /**
     * What a host's answer to a push means for the plugin there.
     *
     * @param success whether the push reached the agent and the agent answered success
     * @param status the status the agent's loader gave the pushed version, null when it did not load it
     * @return null when the host runs the pushed version (or removed the plugin), otherwise the state to mark it with
     */
    static String stateOf(boolean success, String status) {
        if (FeaturePluginInventory.STATUS_LOADED.equals(status)) {
            return null;
        }
        // an agent of the earlier behavior answered success for a refusal
        if (FeaturePluginInventory.STATUS_INCOMPATIBLE.equals(status)) {
            return STATE_REFUSED;
        }
        if (status != null) {
            return STATE_FAILED;
        }
        return success ? null : STATE_WAITING;
    }

    /**
     * A connected host runs the agent whose package the platform checked at its connection: a reconnect cures a push
     * that did not reach it, but cannot make it accept a plugin it refused or failed, and its playbook would replace
     * the version the host still runs.
     */
    static boolean reconnects(String state) {
        return STATE_WAITING.equals(state);
    }

    // {state, null if the host runs the pushed version; the version the host still runs; the reason}
    private static String[] answer(ApplyFeaturePluginRsp rsp, ErrorCode transportError) {
        if (rsp == null) {
            return new String[]{stateOf(false, null), null, transportError.toString()};
        }
        return new String[]{stateOf(rsp.isSuccess(), rsp.status), rsp.runningVersion,
                rsp.getError() != null ? rsp.getError() : rsp.status};
    }

    static String markTag(String pluginId, String state, String version, String reason) {
        if (STATE_WAITING.equals(state)) {
            return KVMSystemTags.FEATURE_PLUGIN_DEPLOYING.instantiateTag(map(e(KVMSystemTags.FEATURE_PLUGIN_DEPLOYING_TOKEN, pluginId)));
        }
        return KVMSystemTags.FEATURE_PLUGIN_NOT_LOADED.instantiateTag(map(e(KVMSystemTags.FEATURE_PLUGIN_DEPLOYING_TOKEN, pluginId),
                e(KVMSystemTags.FEATURE_PLUGIN_STATE_TOKEN, state),
                e(KVMSystemTags.FEATURE_PLUGIN_VERSION_TOKEN, storableVersion(version)),
                e(KVMSystemTags.FEATURE_PLUGIN_REASON_TOKEN, storable(reason))));
    }

    // the version is a token before the reason: only the characters of a version, so no separator moves the reason
    private static final java.util.regex.Pattern VERSION_UNSAFE = java.util.regex.Pattern.compile("[^A-Za-z0-9._+~-]");
    static final int MAX_VERSION = 64;

    private static String storableVersion(String version) {
        String v = version == null ? "" : VERSION_UNSAFE.matcher(version).replaceAll("");
        return v.length() > MAX_VERSION ? v.substring(0, MAX_VERSION) : v;
    }

    /**
     * The reason as the tag column (utf8: at most three bytes a character, strict mode) and the tag take it: a
     * character outside the Basic Multilingual Plane, or a lone surrogate, becomes U+FFFD; a control character (line
     * breaks and tabs included) becomes a space; the separator "::" stays, the reason being the last token; then it is
     * cut to MAX_REASON characters, the last three "...".
     */
    static String storable(String reason) {
        if (reason == null) {
            return "";
        }
        StringBuilder b = new StringBuilder();
        reason.codePoints().forEach(c -> {
            if (Character.isISOControl(c) || c == 0x2028 || c == 0x2029) {
                b.append(' ');
            } else if (Character.isSupplementaryCodePoint(c) || (c >= Character.MIN_SURROGATE && c <= Character.MAX_SURROGATE)) {
                b.append('\uFFFD');
            } else {
                b.appendCodePoint(c);
            }
        });
        return b.length() > MAX_REASON ? b.substring(0, MAX_REASON - 3) + "..." : b.toString();
    }

    /**
     * @return pluginId, state, version (none when the host runs nothing of the plugin) and reason of a mark; a mark of
     * the earlier form, featurePlugin::deploying::&lt;pluginId&gt;, waits for the host's connection; null for another tag
     */
    static Map<String, String> readMark(String tag) {
        if (tag == null || !tag.startsWith(MARK_PREFIX)) {
            return null;
        }
        Map<String, String> ret = new HashMap<>();
        Map<String, String> tokens = KVMSystemTags.FEATURE_PLUGIN_NOT_LOADED.getTokensByTag(tag);
        if (tokens == null) {
            ret.put("pluginId", KVMSystemTags.FEATURE_PLUGIN_DEPLOYING.getTokenByTag(tag, KVMSystemTags.FEATURE_PLUGIN_DEPLOYING_TOKEN));
            ret.put("state", STATE_WAITING);
            return ret;
        }
        ret.put("pluginId", tokens.get(KVMSystemTags.FEATURE_PLUGIN_DEPLOYING_TOKEN));
        ret.put("state", tokens.get(KVMSystemTags.FEATURE_PLUGIN_STATE_TOKEN));
        String version = tokens.get(KVMSystemTags.FEATURE_PLUGIN_VERSION_TOKEN);
        if (version != null && !version.isEmpty()) {
            ret.put("version", version);
        }
        ret.put("reason", tokens.get(KVMSystemTags.FEATURE_PLUGIN_REASON_TOKEN));
        return ret;
    }

    // the reason a refused or failed host is marked with when its own cannot be written
    static final String REASON_NOT_RECORDED = "the reason could not be recorded, see the management node log";

    /**
     * Replaces the host's earlier mark for the plugin. Never throws: a connection or a push goes on whatever the
     * database does. When the mark cannot be written, a refused or failed host is marked again with
     * REASON_NOT_RECORDED; when that fails too, the host has no mark of the plugin and is not listed.
     */
    void mark(String hostUuid, String pluginId, String state, String version, String reason) {
        boolean waiting = STATE_WAITING.equals(state);
        try {
            clearMarks(hostUuid, pluginId);
            writeTag(hostUuid, waiting, markTag(pluginId, state, version, reason));
            return;
        } catch (Throwable t) {
            logger.warn(String.format("cannot mark host[uuid:%s] for feature plugin %s (%s, version %s): %s; the reason: %s",
                    hostUuid, pluginId, state, version, t.getMessage(), reason), t);
        }
        if (waiting) {
            return;
        }
        try {
            writeTag(hostUuid, false, markTag(pluginId, state, version, REASON_NOT_RECORDED));
        } catch (Throwable t) {
            logger.warn(String.format("cannot mark host[uuid:%s] for feature plugin %s (%s) at all: %s", hostUuid, pluginId,
                    state, t.getMessage()), t);
        }
    }

    // both forms of the plugin's mark on the host
    private void clearMarks(String hostUuid, String pluginId) {
        String waiting = markTag(pluginId, STATE_WAITING, null, null);
        deleteTags(hostUuid, waiting);
        deleteTags(hostUuid, waiting + "::%");
    }

    // never throws, as mark()
    private void clearDeploying(String hostUuid, String pluginId) {
        try {
            clearMarks(hostUuid, pluginId);
        } catch (Throwable t) {
            logger.warn(String.format("cannot clear the marks of feature plugin %s on host[uuid:%s]: %s", pluginId, hostUuid,
                    t.getMessage()), t);
        }
    }

    // on the host or on every host (null)
    private void deleteQuietly(String hostUuid, String pluginId, String like) {
        try {
            deleteTags(hostUuid, like);
        } catch (Throwable t) {
            logger.warn(String.format("cannot clear the marks of feature plugin %s on host[uuid:%s]: %s", pluginId,
                    hostUuid == null ? "all" : hostUuid, t.getMessage()), t);
        }
    }

    // the system tag table; package-private, unit tests replace it
    void writeTag(String hostUuid, boolean waiting, String tag) {
        PatternedSystemTag pattern = waiting ? KVMSystemTags.FEATURE_PLUGIN_DEPLOYING : KVMSystemTags.FEATURE_PLUGIN_NOT_LOADED;
        SystemTagCreator creator = pattern.newSystemTagCreator(hostUuid);
        creator.tag = tag;
        creator.ignoreIfExisting = true;
        creator.create();
    }

    // deletes the tags matching the LIKE pattern, of the host or of every host (null)
    void deleteTags(String hostUuid, String like) {
        KVMSystemTags.FEATURE_PLUGIN_DEPLOYING.delete(hostUuid, like);
    }

    @Override
    public Map<String, List<Map<String, String>>> deployingHosts() {
        Map<String, List<Map<String, String>>> ret = new HashMap<>();
        currentIndex().keySet().forEach(pluginId -> ret.put(pluginId, new ArrayList<>()));
        ret.putAll(markedHosts());
        return ret;
    }

    private Map<String, List<Map<String, String>>> markedHosts() {
        List<Tuple> tags = Q.New(SystemTagVO.class).select(SystemTagVO_.resourceUuid, SystemTagVO_.tag)
                .eq(SystemTagVO_.resourceType, HostVO.class.getSimpleName())
                .like(SystemTagVO_.tag, MARK_PREFIX + "%")
                .listTuple();
        if (tags.isEmpty()) {
            return Collections.emptyMap();
        }
        Map<String, String> names = new HashMap<>();
        List<Tuple> hosts = Q.New(HostVO.class).select(HostVO_.uuid, HostVO_.name)
                .in(HostVO_.uuid, tags.stream().map(t -> t.get(0, String.class)).collect(Collectors.toSet()))
                .listTuple();
        hosts.forEach(t -> names.put(t.get(0, String.class), t.get(1, String.class)));
        // a host deleted while a push to it was open may have been marked after its tags were deleted
        return hostsOf(tags.stream().filter(t -> names.containsKey(t.get(0, String.class)))
                .map(t -> new String[]{t.get(0, String.class), t.get(1, String.class)}).collect(Collectors.toList()), names);
    }

    /**
     * @param tags {host uuid, tag} of the marks
     * @param names host uuid -&gt; name
     * @return plugin id -&gt; {hostUuid, hostName, state, version, reason} of each marked host, in the order given
     */
    static Map<String, List<Map<String, String>>> hostsOf(List<String[]> tags, Map<String, String> names) {
        Map<String, List<Map<String, String>>> ret = new HashMap<>();
        for (String[] t : tags) {
            Map<String, String> mark = readMark(t[1]);
            if (mark == null) {
                continue;
            }
            String pluginId = mark.remove("pluginId");
            mark.put("hostUuid", t[0]);
            String name = names.get(t[0]);
            if (name != null) {
                mark.put("hostName", name);
            }
            ret.computeIfAbsent(pluginId, k -> new ArrayList<>()).add(mark);
        }
        return ret;
    }

    @Override
    public List<Map<String, String>> hostStates(String pluginId, Collection<String> hostUuids) {
        if (!currentIndex().containsKey(pluginId)) {
            return null;
        }
        Map<String, String[]> hosts = new LinkedHashMap<>();
        if (hostUuids == null || !hostUuids.isEmpty()) {
            Q query = Q.New(HostVO.class).select(HostVO_.uuid, HostVO_.name, HostVO_.hypervisorType, HostVO_.status)
                    .orderByAsc(HostVO_.name);
            List<Tuple> rows = (hostUuids == null ? query.eq(HostVO_.hypervisorType, KVMConstant.KVM_HYPERVISOR_TYPE)
                    : query.in(HostVO_.uuid, hostUuids)).listTuple();
            rows.forEach(t -> hosts.put(t.get(0, String.class), new String[]{t.get(1, String.class), t.get(2, String.class),
                    t.get(3, HostStatus.class).toString()}));
        }
        return states(hostUuids == null ? hosts.keySet() : hostUuids, hosts,
                deployingHosts().getOrDefault(pluginId, Collections.emptyList()));
    }

    /**
     * @param hosts host uuid -&gt; {name, hypervisor type, status}
     * @param marked the hosts deployingHosts lists for the plugin
     * @return {uuid, name, state, version, reason} of each of hostUuids, see hostStates(). A host marked with a version
     * refused an update and runs the version before; a host that was not connected when the plugin was installed has no
     * mark.
     */
    static List<Map<String, String>> states(Collection<String> hostUuids, Map<String, String[]> hosts,
                                            List<Map<String, String>> marked) {
        Map<String, Map<String, String>> marks = new HashMap<>();
        marked.forEach(mark -> marks.put(mark.get("hostUuid"), mark));
        List<Map<String, String>> ret = new ArrayList<>();
        for (String uuid : hostUuids) {
            String[] host = hosts.get(uuid);
            Map<String, String> mark = marks.get(uuid);
            Map<String, String> row = new HashMap<>();
            if (host == null || !KVMConstant.KVM_HYPERVISOR_TYPE.equals(host[1])) {
                row.put("state", "Unbound");
                row.put("reason", "Plugins are deployed to KVM hosts only");
            } else if (mark != null || !HostStatus.Connected.toString().equals(host[2])) {
                row.put("state", mark == null ? STATE_WAITING : mark.get("state"));
                row.put("reason", STATE_WAITING.equals(row.get("state")) ? "The host gets the plugin when it connects" : mark.get("reason"));
                if (mark != null && mark.get("version") != null) {
                    row.put("version", mark.get("version"));
                }
            } else {
                row.put("state", FeaturePluginInventory.STATUS_LOADED);
            }
            row.put("uuid", uuid);
            if (host != null) {
                row.put("name", host[0]);
            }
            ret.add(row);
        }
        return ret;
    }

    /**
     * The node that runs a host's playbook is chosen by the host's address, the node that connects it by its uuid. They
     * list different agent parts while a change goes from node to node, and while a node lacks its package files.
     *
     * @param reported what the host's agent loaded, plugin id -&gt; {status, sha256}; an older agent gives no sha256
     * @return the plugins of the index the host does not have, or has from another package, and those the host has that
     * are uninstalled or disabled; not another one only the host has, for this node may be the one that lacks its files
     */
    Set<String> deployedOtherwise(Map<String, Map<String, String>> reported, Map<String, String> index) {
        Set<String> ret = new TreeSet<>(reported.keySet());
        ret.removeAll(index.keySet());
        if (!ret.isEmpty()) {
            ret.removeAll(enabledPlugins().keySet());
        }
        index.forEach((id, sha256) -> {
            Map<String, String> status = reported.get(id);
            if (status == null || status.get("sha256") != null && !status.get("sha256").equals(sha256)) {
                ret.add(id);
            }
        });
        return ret;
    }

    // plugin id -> sha256 of its package; overridden by tests, which have no database
    Map<String, String> enabledPlugins() {
        List<Tuple> plugins = Q.New(FeaturePluginVO.class).select(FeaturePluginVO_.id, FeaturePluginVO_.sha256)
                .eq(FeaturePluginVO_.state, FeaturePluginState.Enabled).listTuple();
        return plugins.stream().collect(Collectors.toMap(t -> t.get(0, String.class), t -> t.get(1, String.class)));
    }

    // the kvm playbook deployed the host's agent parts by the time its connection reaches here
    @Override
    public Flow createKvmHostConnectingFlow(KVMHostConnectedContext context) {
        return new NoRollbackFlow() {
            String __name__ = "clear-feature-plugin-deploying-marks";

            @Override
            public void run(FlowTrigger trigger, Map data) {
                String hostUuid = context.getInventory().getUuid();
                // both forms of every mark of the host
                deleteQuietly(hostUuid, "*", MARK_PREFIX + "%");
                Set<String> missed = Optional.ofNullable(missedByConnectingHosts.remove(hostUuid)).orElseGet(TreeSet::new);
                Map<String, String> installed = currentIndex();
                // an agent part the host refused or could not load when its agent started: it runs nothing of it
                if (context.getFeaturePlugins() != null) {
                    context.getFeaturePlugins().forEach((id, status) -> {
                        String state = installed.containsKey(id) ? stateOf(false, status.get("status")) : null;
                        if (state != null) {
                            mark(hostUuid, id, state, null, status.get("error"));
                        }
                    });
                    Set<String> others = deployedOtherwise(context.getFeaturePlugins(), installed);
                    if (!others.isEmpty()) {
                        logger.warn(String.format("the playbook of host[uuid:%s] ran on a management node that listed"
                                + " other kvmagent parts of feature plugins, changed on the host now: %s", hostUuid, others));
                        missed.addAll(others);
                    }
                }

                if (missed.isEmpty()) {
                    trigger.next();
                    return;
                }
                Map<String, String> archives = archives(missed, installed);
                String url = UriComponentsBuilder.fromHttpUrl(context.getBaseUrl()).path(KVMConstant.FEATURE_PLUGIN_APPLY_PATH).toUriString();
                // the connection goes on in any case: a host that did not take one is marked and reconnected after it
                new While<>(missed).each((id, completion) -> apply(url, applyCmd(id, installed, archives), APPLY_TIMEOUT, completion, (rsp, err) -> {
                    markAnswered(hostUuid, id, answer(rsp, err), installed);
                    completion.done();
                })).run(new WhileDoneCompletion(trigger) {
                    @Override
                    public void done(ErrorCodeList errorCodeList) {
                        trigger.next();
                    }
                });
            }
        };
    }

    @Override
    public void managementNodeReady() {
        thdf.submitPeriodicTask(new PeriodicTask() {
            private boolean compared;

            @Override
            public TimeUnit getTimeUnit() {
                return TimeUnit.SECONDS;
            }

            @Override
            public long getInterval() {
                return RECONNECT_INTERVAL_SECONDS;
            }

            @Override
            public String getName() {
                return "reconnect-hosts-waiting-for-feature-plugins";
            }

            @Override
            public void run() {
                try {
                    if (!compared) {
                        compared = true;
                        compareConnectedHosts();
                    }
                    reconnectWaitingHosts();
                } catch (Throwable t) {
                    // thrown on, it would end the periodic task
                    logger.warn(String.format("cannot look for the hosts that wait for feature plugins: %s", t.getMessage()), t);
                }
            }
        }, RECONNECT_INTERVAL_SECONDS);
    }

    /**
     * Reconnects the connected hosts marked waiting, the kvm playbook deploys there what a push could not. It restarts
     * the agent, which ends every task that runs through it: a host with a running task is left as it is until a later
     * round. So is one whose next push is not answered yet, that may cure it.
     */
    void reconnectWaitingHosts() {
        if (!new File(index()).exists()) {
            // no agent part ever came to this node
            return;
        }
        // read before the marks, which an answer changes before its push leaves the set
        Set<String> open = unanswered.stream().map(push -> push[0]).collect(Collectors.toSet());
        Set<String> waiting = deployingHosts().values().stream().flatMap(List::stream).filter(mark -> reconnects(mark.get("state")))
                .map(mark -> mark.get("hostUuid")).filter(host -> !open.contains(host)).collect(Collectors.toSet());
        if (waiting.isEmpty()) {
            return;
        }
        List<HostVO> hosts = connectedHosts(waiting);
        hosts.removeIf(host -> !destMaker.isManagedByUs(host.getUuid()));
        new While<>(hosts).step((host, completion) -> {
            if (!reconnecting.add(host.getUuid())) {
                completion.done();
                return;
            }
            reconnectWithoutTasks(host, new NoErrorCompletion(completion) {
                @Override
                public void done() {
                    reconnecting.remove(host.getUuid());
                    completion.done();
                }
            });
        }, HostGlobalConfig.HOST_LOAD_PARALLELISM_DEGREE.value(Integer.class)).run(new NopeWhileDoneCompletion());
    }

    private void reconnectWithoutTasks(HostVO host, NoErrorCompletion completion) {
        ((KVMHost) factory.getHost(host)).noRunningTaskOnHost(new ReturnValueCompletion<Boolean>(completion) {
            @Override
            public void success(Boolean noTask) {
                if (!noTask) {
                    logger.debug(String.format("host[uuid:%s] is reconnected for feature plugins once its running tasks are through", host.getUuid()));
                    completion.done();
                    return;
                }
                logger.info(String.format("reconnect host[uuid:%s] to deploy the kvmagent parts of feature plugins", host.getUuid()));
                ReconnectHostMsg msg = new ReconnectHostMsg();
                msg.setHostUuid(host.getUuid());
                bus.makeTargetServiceIdByResourceUuid(msg, HostConstant.SERVICE_ID, host.getUuid());
                bus.send(msg, new CloudBusCallBack(completion) {
                    @Override
                    public void run(MessageReply reply) {
                        if (!reply.isSuccess()) {
                            logger.warn(String.format("failed to reconnect host[uuid:%s] for feature plugins: %s", host.getUuid(), reply.getError()));
                        }
                        completion.done();
                    }
                });
            }

            @Override
            public void fail(ErrorCode errorCode) {
                logger.warn(String.format("cannot tell whether tasks run on host[uuid:%s], it is not reconnected for feature plugins now: %s",
                        host.getUuid(), errorCode));
                completion.done();
            }
        });
    }

    // package-private, unit tests replace it
    List<String> connectedHosts() {
        return Q.New(HostVO.class).select(HostVO_.uuid)
                .eq(HostVO_.hypervisorType, KVMConstant.KVM_HYPERVISOR_TYPE)
                .eq(HostVO_.status, HostStatus.Connected)
                .listValues();
    }

    // without those in maintenance, which refuse a reconnect and are reconnected when it ends; package-private, unit
    // tests replace it
    List<HostVO> connectedHosts(Collection<String> hostUuids) {
        return Q.New(HostVO.class).in(HostVO_.uuid, hostUuids).eq(HostVO_.status, HostStatus.Connected)
                .notIn(HostVO_.state, Arrays.asList(HostState.PreMaintenance, HostState.Maintenance)).list();
    }

    @Override
    public void packageAdded(String pluginId, String sha256, File pkg) {
        thdf.submit(new Task<Void>() {
            @Override
            public Void call() {
                preinstall(pluginId, sha256, pkg);
                return null;
            }

            @Override
            public String getName() {
                return String.format("preinstall-feature-plugin-packages-%s", pluginId);
            }
        });
    }

    // the rpms under agent/rpms/<os>-<arch>/ of a plugin package, by "<os>-<arch>/<file name>"
    private static Map<String, byte[]> readRpms(File pkg) throws IOException {
        Map<String, byte[]> ret = new TreeMap<>();
        Path tmp = Files.createTempDirectory("feature-plugin-rpms");
        try {
            // as the management node's own user: files extracted with sudo are not readable to it
            ShellResult r = ShellUtils.runAndReturn(String.format("tar xzf '%s' -C '%s' --wildcards 'agent/rpms/*/*.rpm'",
                    pkg.getAbsolutePath(), tmp), false);
            // tar fails when the package has no rpm
            File[] folders = r.isReturnCode(0) ? tmp.resolve("agent").resolve("rpms").toFile().listFiles(File::isDirectory) : null;
            for (File folder : folders == null ? new File[0] : folders) {
                File[] rpms = folder.listFiles((d, n) -> n.endsWith(".rpm"));
                for (File rpm : rpms == null ? new File[0] : rpms) {
                    ret.put(folder.getName() + "/" + rpm.getName(), Files.readAllBytes(rpm.toPath()));
                }
            }
        } finally {
            FileUtils.deleteQuietly(tmp.toFile());
        }
        return ret;
    }

    private void preinstall(String pluginId, String sha256, File pkg) {
        Map<String, byte[]> rpms;
        try {
            rpms = readRpms(pkg);
        } catch (IOException e) {
            logger.warn(String.format("cannot read the agent packages of %s", pkg), e);
            return;
        }
        if (rpms.isEmpty()) {
            return;
        }

        // the cloud bus takes each message to the management node of the host
        List<Tuple> hosts = Q.New(HostVO.class).select(HostVO_.uuid, HostVO_.architecture)
                .eq(HostVO_.hypervisorType, KVMConstant.KVM_HYPERVISOR_TYPE)
                .eq(HostVO_.status, HostStatus.Connected)
                .listTuple();
        // base64 of each rpm once; a host gets those built for its architecture
        Map<String, String> encoded = new TreeMap<>();
        rpms.forEach((name, content) -> encoded.put(name, Base64.getEncoder().encodeToString(content)));
        List<Tuple> targets = hosts.stream().filter(host -> encoded.keySet().stream()
                .anyMatch(name -> name.split("/")[0].endsWith("-" + host.get(1, String.class)))).collect(Collectors.toList());
        if (targets.isEmpty()) {
            return;
        }

        logger.info(String.format("install the agent packages of feature plugin %s on %s hosts", pluginId, targets.size()));
        new While<>(targets).step((host, completion) -> {
            FeaturePluginPackagesCmd cmd = new FeaturePluginPackagesCmd();
            cmd.pluginId = pluginId;
            cmd.sha256 = sha256;
            cmd.rpms = new TreeMap<>();
            encoded.forEach((name, content) -> {
                if (name.split("/")[0].endsWith("-" + host.get(1, String.class))) {
                    cmd.rpms.put(name, content);
                }
            });
            String hostUuid = host.get(0, String.class);
            KVMHostAsyncHttpCallMsg msg = new KVMHostAsyncHttpCallMsg();
            msg.setHostUuid(hostUuid);
            msg.setPath(KVMConstant.FEATURE_PLUGIN_PACKAGES_PATH);
            msg.setCommand(cmd);
            bus.makeTargetServiceIdByResourceUuid(msg, HostConstant.SERVICE_ID, hostUuid);
            bus.send(msg, new CloudBusCallBack(completion) {
                @Override
                public void run(MessageReply reply) {
                    FeaturePluginPackagesRsp rsp = reply.isSuccess() ? ((KVMHostAsyncHttpCallReply) reply).toResponse(FeaturePluginPackagesRsp.class) : null;
                    if (rsp != null && rsp.isSuccess()) {
                        logger.info(String.format("installed the agent packages %s of feature plugin %s on host[uuid:%s]",
                                rsp.installed, pluginId, hostUuid));
                    } else {
                        // installing the plugin then leaves this host to the kvm playbook
                        logger.warn(String.format("failed to install the agent packages of feature plugin %s on host[uuid:%s]: %s",
                                pluginId, hostUuid, rsp == null ? reply.getError() : rsp.getError()));
                    }
                    completion.done();
                }
            });
        }, HostGlobalConfig.HOST_LOAD_PARALLELISM_DEGREE.value(Integer.class)).run(new WhileDoneCompletion(null) {
            @Override
            public void done(ErrorCodeList errorCodeList) {
            }
        });
    }
}
