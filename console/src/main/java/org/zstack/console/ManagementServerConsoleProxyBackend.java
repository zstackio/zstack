package org.zstack.console;

import org.apache.commons.io.FileUtils;
import org.springframework.beans.factory.annotation.Autowired;
import org.zstack.core.CoreGlobalProperty;
import org.zstack.core.Platform;
import org.zstack.core.ansible.AnsibleConstant;
import org.zstack.core.ansible.AnsibleGlobalProperty;
import org.zstack.core.ansible.AnsibleRunner;
import org.zstack.core.ansible.SshFileMd5Checker;
import org.zstack.core.cloudbus.CloudBusCallBack;
import org.zstack.core.cloudbus.CloudBusListCallBack;
import org.zstack.core.cloudbus.MessageSafe;
import org.zstack.core.db.SimpleQuery;
import org.zstack.core.defer.Defer;
import org.zstack.core.defer.Deferred;
import org.zstack.core.thread.AsyncThread;
import org.zstack.core.thread.ChainTask;
import org.zstack.core.thread.SyncTaskChain;
import org.zstack.core.thread.ThreadFacade;
import org.zstack.core.workflow.FlowChainBuilder;
import org.zstack.core.workflow.ShareFlow;
import org.zstack.header.console.*;
import org.zstack.header.core.Completion;
import org.zstack.header.core.NopeCompletion;
import org.zstack.header.core.ReturnValueCompletion;
import org.zstack.header.core.workflow.*;
import org.zstack.header.errorcode.ErrorCode;
import org.zstack.header.errorcode.ErrorCodeList;
import org.zstack.header.exception.CloudRuntimeException;
import org.zstack.header.identity.SessionInventory;
import org.zstack.header.managementnode.ManagementNodeVO;
import org.zstack.header.managementnode.ManagementNodeVO_;
import org.zstack.header.message.APIMessage;
import org.zstack.header.message.Message;
import org.zstack.header.message.MessageReply;
import org.zstack.header.plugin.contract.ConsoleStream;
import org.zstack.header.host.HostVO;
import org.zstack.header.host.HypervisorType;
import org.zstack.header.vm.VmInstanceInventory;
import org.zstack.utils.*;
import org.zstack.utils.function.Function;
import org.zstack.utils.ctl.ConfigureCommand;
import org.zstack.utils.ctl.ZStackCtlResult;
import org.zstack.utils.logging.CLogger;
import org.zstack.utils.network.IPv6NetworkUtils;
import org.zstack.utils.network.NetworkUtils;
import org.zstack.utils.path.PathUtil;

import java.io.File;
import java.io.IOException;
import java.net.URI;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static org.zstack.core.Platform.argerr;
import static org.zstack.core.Platform.operr;
import static org.zstack.utils.clouderrorcode.CloudOperationsErrorCode.*;

/**
 * Created with IntelliJ IDEA.
 * User: frank
 * Time: 9:02 PM
 * To change this template use File | Settings | File Templates.
 */
public class ManagementServerConsoleProxyBackend extends AbstractConsoleProxyBackend implements ConsoleStream {
    private static final CLogger logger = Utils.getLogger(ManagementServerConsoleProxyBackend.class);
    private int agentPort = 7758;
    private String agentPackageName = ConsoleGlobalProperty.AGENT_PACKAGE_NAME;
    private boolean connected = false;

    public static ConsoleProxyAgentType type = new ConsoleProxyAgentType(ConsoleConstants.MANAGEMENT_SERVER_CONSOLE_PROXY_TYPE);

    @Autowired
    private ThreadFacade thdf;
    @Autowired
    private ConsoleProxyAgentTracker tracker;

    protected int setConsoleProxyOverridenIp(String newIp) {
        return configureZStackProperty("consoleProxyOverriddenIp", formatConsoleProxyConfigureValue(newIp));
    }

    protected int setConsoleProxyOverridenIpv4(String newIp) {
        return configureZStackProperty("consoleProxyOverriddenIpv4", formatConsoleProxyConfigureValue(newIp));
    }

    protected int setConsoleProxyOverridenIpv6(String newIp) {
        return configureZStackProperty("consoleProxyOverriddenIpv6", formatConsoleProxyConfigureValue(newIp));
    }

    private String formatConsoleProxyConfigureValue(String value) {
        return value == null ? "" : value;
    }

    protected int setConsoleProxyPort(int Port) {
        return configureZStackProperty("consoleProxyPort", Integer.toString(Port));
    }

    private int configureZStackProperty(String key, String value) {
        if (CoreGlobalProperty.UNIT_TEST_ON) {
            return 0;
        }

        ZStackCtlResult rst = new ConfigureCommand().Configure(String.format("%s=%s", key, value)).exec();
        return rst.isSuccess() ? 0 : 1;
    }

    public static class ConsoleProxyAddressConfig {
        String legacy;
        String ipv4;
        String ipv6;

        ConsoleProxyAddressConfig(String legacy, String ipv4, String ipv6) {
            this.legacy = normalizeConsoleProxyAddressValue(legacy);
            this.ipv4 = normalizeConsoleProxyAddressValue(ipv4);
            this.ipv6 = normalizeConsoleProxyAddressValue(ipv6);
        }

        public String getLegacy() {
            return legacy;
        }

        public String getIpv4() {
            return ipv4;
        }

        public String getIpv6() {
            return ipv6;
        }
    }

    /*
     * Normalize console proxy addresses for API updates.
     *
     * The API is partial-update: null means the caller did not touch the field,
     * while an empty string means the caller wants to clear it. This method first
     * merges old values with provided values, then applies compatibility rules:
     *
     * - If only the legacy field is explicitly set to an IPv4/IPv6 literal, copy
     *   it to the same-family field. For example, setting legacy to 172.24.1.10
     *   also updates consoleProxyOverriddenIpv4 when IPv4-specific is omitted.
     * - If the legacy field is a hostname, clear IPv4/IPv6-specific fields so
     *   both IPv4 and IPv6 clients use that hostname.
     */
    static ConsoleProxyAddressConfig normalizeForUpdate(ConsoleProxyAgentVO vo, UpdateConsoleProxyAgentMsg msg) {
        boolean legacyProvided = msg.getConsoleProxyOverriddenIp() != null;
        boolean ipv4Provided = msg.getConsoleProxyOverriddenIpv4() != null;
        boolean ipv6Provided = msg.getConsoleProxyOverriddenIpv6() != null;
        ConsoleProxyAddressConfig config = new ConsoleProxyAddressConfig(
                legacyProvided ? msg.getConsoleProxyOverriddenIp() : vo.getConsoleProxyOverriddenIp(),
                ipv4Provided ? msg.getConsoleProxyOverriddenIpv4() : vo.getConsoleProxyOverriddenIpv4(),
                ipv6Provided ? msg.getConsoleProxyOverriddenIpv6() : vo.getConsoleProxyOverriddenIpv6());

        if (!legacyProvided) {
            return config;
        }

        String legacy = normalizeConsoleProxyAddressValue(config.legacy);
        if (legacy == null || legacy.isEmpty() || "0.0.0.0".equals(legacy) || "::".equals(legacy)) {
            return config;
        }

        if (NetworkUtils.isIpv4Address(legacy)) {
            if (!ipv4Provided) {
                config.ipv4 = legacy;
            }
        } else if (IPv6NetworkUtils.isIpv6Address(legacy)) {
            if (!ipv6Provided) {
                config.ipv6 = legacy;
            }
        } else {
            config.ipv4 = "";
            config.ipv6 = "";
        }

        return config;
    }

    /*
     * Basic value normalization shared by all console proxy address helpers.
     *
     * This method does not decide whether the value is a valid endpoint. It only
     * trims whitespace and removes IPv6 URL brackets so later comparisons see a
     * stable form; null remains null and an intentionally empty value remains "".
     */
    private static String normalizeConsoleProxyAddressValue(String address) {
        if (address == null) {
            return null;
        }
        return IPv6NetworkUtils.stripHostUrlBrackets(address.trim());
    }

    protected ConsoleProxy getConsoleProxy(VmInstanceInventory vm, ConsoleProxyVO vo) {
        return new ConsoleProxyBase(vo, getAgentPort());
    }

    @Override
    protected ConsoleProxy getConsoleProxy(SessionInventory session, VmInstanceInventory vm) {
        String mgmtIp = CoreGlobalProperty.UNIT_TEST_ON ? "127.0.0.1" : Platform.getManagementServerIp();
        ConsoleProxyInventory inv = new ConsoleProxyInventory();
        inv.setScheme("http");
        inv.setProxyHostname(mgmtIp);
        inv.setAgentIp("127.0.0.1");
        inv.setAgentType(getConsoleBackendType());
        String token = getTokenPrefix(session) + "_" + vm.getUuid();
        if (consoleMgr.getHypervisorConsoleBackend(HypervisorType.valueOf(vm.getHypervisorType())).requireExclusiveConsoleSessionRenewal()) {
            token = token + "_" + Platform.getUuid();
        }
        inv.setToken(token);
        inv.setVmInstanceUuid(vm.getUuid());
        return new ConsoleProxyBase(inv, getAgentPort());
    }

    @Override
    protected ConsoleProxyBase getConsoleProxy(ConsoleProxyInventory proxy) {
        return new ConsoleProxyBase(proxy, getAgentPort());
    }

    @Override
    public void open(String token, String hostUuid, int port, int seconds, ReturnValueCompletion<ConsoleInventory> completion) {
        HostVO host = hostUuid == null ? null : dbf.findByUuid(hostUuid, HostVO.class);
        // the token of a VM's console always has a '_', so a stream never takes the place of one
        if (host == null || token == null || !token.matches("[A-Za-z0-9-]{16,80}")
                || port < 20000 || port > 30000 || seconds < 1 || seconds > 600) {
            completion.fail(argerr(ORG_ZSTACK_CONSOLE_10018, "cannot open a stream with the token[%s] to the port[%s] of " +
                    "the host[uuid:%s] for %s seconds", token, port, hostUuid, seconds));
            return;
        }

        ConsoleProxyInventory stream = new ConsoleProxyInventory();
        stream.setAgentIp("127.0.0.1");
        stream.setScheme("http");
        stream.setProxyHostname(Platform.getManagementServerIp());
        stream.setToken(token);
        ConsoleUrl target = new ConsoleUrl();
        target.setUri(URI.create(String.format("vnc://%s:%s/", IPv6NetworkUtils.formatHostForUrl(host.getManagementIp()), port)));
        getConsoleProxy(stream).doEstablishConsoleProxyConnection(target, seconds, new ReturnValueCompletion<ConsoleProxyInventory>(completion) {
            @Override
            public void success(ConsoleProxyInventory opened) {
                ConsoleInventory inv = new ConsoleInventory();
                inv.setScheme(opened.getScheme());
                inv.setHostname(ConsoleManagerImpl.selectConsoleProxyHostname(null, CoreGlobalProperty.CONSOLE_PROXY_OVERRIDDEN_IP,
                        CoreGlobalProperty.CONSOLE_PROXY_OVERRIDDEN_IPV4, CoreGlobalProperty.CONSOLE_PROXY_OVERRIDDEN_IPV6,
                        CoreGlobalProperty.UNIT_TEST_ON, Platform.getManagementServerIp(),
                        Platform.getManagementServerIp4(), Platform.getManagementServerIp6()));
                inv.setPort(opened.getProxyPort());
                inv.setToken(token);
                inv.setExpiredDate(opened.getExpiredDate());
                completion.success(inv);
            }

            @Override
            public void fail(ErrorCode errorCode) {
                completion.fail(errorCode);
            }
        });
    }

    private void setupPublicKey() {
        File pubKeyFile = PathUtil.findFileOnClassPath(AnsibleConstant.RSA_PUBLIC_KEY);
        String script = PathUtil.findFileOnClassPath(AnsibleConstant.IMPORT_PUBLIC_KEY_SCRIPT_PATH, true).getAbsolutePath();

        if (pubKeyFile != null) {
            ShellUtils.run(String.format("sh %s '%s'", script, pubKeyFile.getAbsolutePath()));
        }
    }

    protected void doConnectAgent(final Completion completion) {
        doConnectAgent(false, completion);
    }

    protected void doConnectAgent(boolean fullDeploy, final Completion completion) {
        thdf.chainSubmit(new ChainTask(completion) {
            @Override
            public String getSyncSignature() {
                return String.format("deploy-console-agent-%s", Platform.getManagementServerId());
            }

            @Override
            @Deferred
            public void run(final SyncTaskChain chain) {
                ConsoleProxyAgentVO vo = dbf.findByUuid(Platform.getManagementServerId(), ConsoleProxyAgentVO.class);
                if (vo == null) {
                    vo = new ConsoleProxyAgentVO();
                    vo.setManagementIp(Platform.getManagementServerIp());
                    vo.setUuid(Platform.getManagementServerId());
                    vo.setConsoleProxyOverriddenIp(CoreGlobalProperty.CONSOLE_PROXY_OVERRIDDEN_IP);
                    vo.setConsoleProxyOverriddenIpv4(CoreGlobalProperty.CONSOLE_PROXY_OVERRIDDEN_IPV4);
                    vo.setConsoleProxyOverriddenIpv6(CoreGlobalProperty.CONSOLE_PROXY_OVERRIDDEN_IPV6);
                    vo.setConsoleProxyPort(CoreGlobalProperty.CONSOLE_PROXY_PORT);
                    vo.setState(ConsoleProxyAgentState.Enabled);
                    vo.setStatus(ConsoleProxyAgentStatus.Connecting);
                    vo.setDescription(String.format("Console proxy agent running on the management node[uuid:%s]", Platform.getManagementServerId()));
                    vo.setType(ConsoleConstants.MANAGEMENT_SERVER_CONSOLE_PROXY_TYPE);
                    vo = dbf.persistAndRefresh(vo);
                }

                final ConsoleProxyAgentVO finalVo = vo;
                Defer.guard(new Runnable() {
                    @Override
                    public void run() {
                        finalVo.setStatus(ConsoleProxyAgentStatus.Disconnected);
                        dbf.update(finalVo);
                    }
                });

                if (CoreGlobalProperty.UNIT_TEST_ON) {
                    finalVo.setStatus(ConsoleProxyAgentStatus.Connected);
                    dbf.update(finalVo);

                    connected = true;
                    logger.debug("successfully deploy console proxy agent by ansible");
                    completion.success();
                    chain.next();
                    return;
                }

                try {
                    ShellUtils.run("rm -rf /var/lib/zstack/consoleProxy/ && mkdir -p /var/lib/zstack/consoleProxy/");
                    StringBuilder builder = new StringBuilder();
                    String[] ports = ConsoleGlobalConfig.VNC_ALLOW_PORTS_LIST.value(String.class).split(",");
                    if (!ConsoleGlobalProperty.MN_NETWORKS.isEmpty()) {
                        builder.append(String.format("sudo ipset create ZS-MN hash:net -exist; sudo ipset flush ZS-MN"));
                        for (String net : ConsoleGlobalProperty.MN_NETWORKS) {
                            builder.append(String.format(";sudo ipset add ZS-MN %s", net));
                        }

                        builder.append(String.format(";sudo iptables-save | grep '%s' | while read LINE;do drule=${LINE//\\\"/};sudo iptables -w ${drule/-A/-D};done",
                                ConsoleConstants.VNC_IPTABLES_COMMENTS));
                        for (String dport : ports) {
                            builder.append(String.format(";sudo iptables -w -I INPUT -m set --match-set ZS-MN src -p tcp -m comment --comment %s -m tcp --dport %s -j ACCEPT",
                                    ConsoleConstants.VNC_IPTABLES_COMMENTS, dport));
                        }
                        builder.append(String.format(";sudo iptables -w -I INPUT -m set --match-set ZS-MN src -p tcp -m comment --comment %s -m tcp ! -s 127.0.0.1 --dport %s -j REJECT",
                                ConsoleConstants.VNC_IPTABLES_COMMENTS, agentPort));
                    } else {
                        builder.append(String.format("sudo iptables-save | grep '%s' | while read LINE;do drule=${LINE//\\\"/};sudo iptables -w ${drule/-A/-D};done",
                                ConsoleConstants.VNC_IPTABLES_COMMENTS));
                        for (String dport : ports) {
                            builder.append(String.format(";sudo iptables -w -I INPUT -p tcp -m comment --comment %s -m tcp --dport %s -j ACCEPT",
                                    ConsoleConstants.VNC_IPTABLES_COMMENTS, dport));
                        }
                        builder.append(String.format(";sudo iptables -w -I INPUT -p tcp -m comment --comment %s -m tcp ! -s 127.0.0.1 --dport %s -j REJECT",
                                ConsoleConstants.VNC_IPTABLES_COMMENTS, agentPort));
                    }
                    ShellUtils.run(builder.toString());

                    setupPublicKey();
                    File privKeyFile = PathUtil.findFileOnClassPath("ansible/rsaKeys/id_rsa");
                    if (privKeyFile == null) {
                        completion.fail(operr(ORG_ZSTACK_CONSOLE_10000, "Ansible private key not found."));
                        chain.next();
                        return;
                    }

                    String privKey = FileUtils.readFileToString(privKeyFile);

                    String srcPath = PathUtil.findFileOnClassPath(String.format("ansible/consoleproxy/%s", agentPackageName), true).getAbsolutePath();
                    String destPath = String.format("/var/lib/zstack/console/package/%s", agentPackageName);
                    SshFileMd5Checker checker = new SshFileMd5Checker();
                    checker.setTargetIp("127.0.0.1");
                    checker.setUsername("root");
                    checker.setPrivateKey(privKey);
                    checker.addSrcDestPair(SshFileMd5Checker.ZSTACKLIB_SRC_PATH, String.format("/var/lib/zstack/console/package/%s", AnsibleGlobalProperty.ZSTACKLIB_PACKAGE_NAME));
                    checker.addSrcDestPair(srcPath, destPath);

                    AnsibleRunner runner = new AnsibleRunner();
                    runner.setRunOnLocal(true);
                    runner.setLocalPublicKey(true);
                    runner.installChecker(checker);
                    runner.setUsername("root");
                    runner.setPrivateKey(privKey);
                    runner.setAgentPort(7758);
                    runner.setTargetIp(Platform.getManagementServerIp());
                    runner.setTargetUuid(Platform.getManagementServerId());
                    runner.setPlayBookName(ANSIBLE_PLAYBOOK_NAME);
                    runner.setFullDeploy(fullDeploy);

                    ConsoleProxyDeployArguments deployArguments = new ConsoleProxyDeployArguments();
                    deployArguments.setHttpConsoleProxyPort(String.valueOf(CoreGlobalProperty.HTTP_CONSOLE_PROXY_PORT));
                    runner.setDeployArguments(deployArguments);
                    runner.run(new ReturnValueCompletion<Boolean>(completion, chain) {
                        @Override
                        public void success(Boolean deployed) {
                            finalVo.setStatus(ConsoleProxyAgentStatus.Connected);
                            dbf.update(finalVo);

                            connected = true;
                            logger.debug("successfully deploy console proxy agent by ansible");
                            completion.success();
                            chain.next();
                        }

                        @Override
                        public void fail(ErrorCode errorCode) {
                            finalVo.setStatus(ConsoleProxyAgentStatus.Disconnected);
                            dbf.update(finalVo);

                            connected = false;
                            logger.warn(String.format("failed to deploy console proxy agent by ansible, %s", errorCode.getDetails()));
                            completion.fail(errorCode);
                            chain.next();
                        }
                    });
                } catch (IOException e) {
                    throw new CloudRuntimeException(e);
                }
            }

            @Override
            public String getName() {
                return getSyncSignature();
            }
        });
    }

    @Override
    @AsyncThread
    protected void connectAgent() {
        doConnectAgent(new NopeCompletion());
    }

    @Override
    protected boolean isAgentConnected() {
        return connected;
    }

    @Override
    public String getConsoleBackendType() {
        return ConsoleConstants.MANAGEMENT_SERVER_CONSOLE_PROXY_BACKEND;
    }

    @Override
    public void deleteConsoleSession(ConsoleProxyInventory consoleProxy, Completion completion) {
        ConsoleProxy proxy = getConsoleProxy(consoleProxy);
        proxy.deleteProxy(consoleProxy, completion);
    }

    @Override
    public String returnServiceIdForConsoleAgentMsg(ConsoleProxyAgentMessage msg, String agentUuid) {
        return bus.makeServiceIdByManagementNodeId(ConsoleConstants.SERVICE_ID, Platform.getManagementServerId());
    }

    @Override
    @MessageSafe
    public void handleMessage(Message msg) {
        if (msg instanceof APIMessage) {
            handleApiMessage((APIMessage) msg);
        } else {
            handleLocalMessage(msg);
        }

    }

    private void handleLocalMessage(Message msg) {
        if (msg instanceof ReconnectConsoleProxyMsg) {
            handle((ReconnectConsoleProxyMsg) msg);
        } else if (msg instanceof PingConsoleProxyAgentMsg) {
            handle((PingConsoleProxyAgentMsg) msg);
        } else if (msg instanceof UpdateConsoleProxyAgentMsg) {
            handle((UpdateConsoleProxyAgentMsg) msg);
        } else {
            bus.dealWithUnknownMessage(msg);
        }
    }

    private void handle(PingConsoleProxyAgentMsg msg) {
        ConsoleProxyCommands.PingCmd cmd = new ConsoleProxyCommands.PingCmd();
        String url = URLBuilder.buildHttpUrl("127.0.0.1", agentPort, ConsoleConstants.CONSOLE_PROXY_PING_PATH);
        ConsoleProxyAgentVO vo = dbf.findByUuid(Platform.getManagementServerId(), ConsoleProxyAgentVO.class);

        boolean success;
        boolean reconnect = false;
        try {
            restf.syncJsonPost(url, cmd, ConsoleProxyCommands.PingRsp.class);
            success = true;
            if (vo != null) {
                reconnect = vo.getStatus() == ConsoleProxyAgentStatus.Disconnected;

                if (vo.getStatus() != ConsoleProxyAgentStatus.Connected) {
                    vo.setStatus(ConsoleProxyAgentStatus.Connected);
                    dbf.update(vo);
                }
            } else {
                reconnect = true;
            }

        } catch (Exception e) {
            logger.warn(String.format("cannot ping console proxy agent, %s", e.getMessage()), e);

            if (vo != null) {
                vo.setStatus(ConsoleProxyAgentStatus.Disconnected);
                dbf.update(vo);
            }
            success = false;
        }

        PingConsoleProxyAgentReply reply = new PingConsoleProxyAgentReply();
        reply.setConnected(success);
        reply.setDoReconnect(reconnect);
        bus.reply(msg, reply);
    }

    private void handle(final ReconnectConsoleProxyMsg msg) {
        final ReconnectConsoleProxyReply reply = new ReconnectConsoleProxyReply();

        // Currently this message only do some local shell operations in management node,
        // so we skip it during unit test.
        if (CoreGlobalProperty.UNIT_TEST_ON) {
            bus.reply(msg, reply);
            return;
        }

        doConnectAgent(msg.isFullDeploy(), new Completion(msg) {
            @Override
            public void success() {
                bus.reply(msg, reply);
            }

            @Override
            public void fail(ErrorCode errorCode) {
                reply.setError(errorCode);
                bus.reply(msg, reply);
            }
        });
    }

    private void handleApiMessage(APIMessage msg) {
        if (msg instanceof APIReconnectConsoleProxyAgentMsg) {
            handle((APIReconnectConsoleProxyAgentMsg) msg);
        } else if (msg instanceof APIUpdateConsoleProxyAgentMsg){
            handle((APIUpdateConsoleProxyAgentMsg) msg);
        } else {
            bus.dealWithUnknownMessage(msg);
        }
    }

    private void handle(final APIReconnectConsoleProxyAgentMsg msg) {
        final APIReconnectConsoleProxyAgentEvent evt = new APIReconnectConsoleProxyAgentEvent(msg.getId());

        SimpleQuery<ManagementNodeVO> q = dbf.createQuery(ManagementNodeVO.class);
        q.select(ManagementNodeVO_.uuid);

        if (msg.getAgentUuids() != null) {
            q.add(ManagementNodeVO_.uuid, SimpleQuery.Op.IN, msg.getAgentUuids());
        }

        final List<String> mgmtNodeUuids = q.listValue();

        final Map<String, Object> errors = new HashMap<String, Object>();

        if (msg.getAgentUuids() != null) {
            for (String uuid : msg.getAgentUuids()) {
                if (!mgmtNodeUuids.contains(uuid)) {
                    errors.put(uuid, argerr(ORG_ZSTACK_CONSOLE_10001, "invalid management node UUID[%s]", uuid));
                }
            }
        }

        if (mgmtNodeUuids.isEmpty()) {
            evt.setInventory(errors);
            bus.publish(evt);
            return;
        }

        final List<ReconnectConsoleProxyMsg> rmsgs = CollectionUtils.transformToList(mgmtNodeUuids, new Function<ReconnectConsoleProxyMsg, String>() {
            @Override
            public ReconnectConsoleProxyMsg call(String arg) {
                ReconnectConsoleProxyMsg rmsg = new ReconnectConsoleProxyMsg();
                rmsg.setAgentUuid(arg);
                bus.makeServiceIdByManagementNodeId(rmsg, ConsoleConstants.SERVICE_ID, arg);
                return rmsg;
            }
        });

        bus.send(rmsgs, new CloudBusListCallBack(msg) {
            ErrorCodeList errorCodes = new ErrorCodeList();

            @Override
            public void run(List<MessageReply> replies) {
                for (MessageReply r : replies) {
                    String mgmgUuid = mgmtNodeUuids.get(replies.indexOf(r));
                    if (r.isSuccess()) {
                        errors.put(mgmgUuid, true);
                    } else {
                        errors.put(mgmgUuid, r.getError());
                        errorCodes.getCauses().add(r.getError());
                    }
                }
                if (!errorCodes.getCauses().isEmpty()) {
                    evt.setError(errorCodes);
                }
                evt.setInventory(errors);
                bus.publish(evt);
            }
        });
    }

    private void handle(APIUpdateConsoleProxyAgentMsg msg) {
        final APIUpdateConsoleProxyAgentEvent evt = new APIUpdateConsoleProxyAgentEvent(msg.getId());

        UpdateConsoleProxyAgentMsg umsg = new UpdateConsoleProxyAgentMsg();
        umsg.setUuid(msg.getUuid());
        umsg.setConsoleProxyOverriddenIp(msg.getConsoleProxyOverriddenIp());
        umsg.setConsoleProxyOverriddenIpv4(msg.getConsoleProxyOverriddenIpv4());
        umsg.setConsoleProxyOverriddenIpv6(msg.getConsoleProxyOverriddenIpv6());
        umsg.setConsoleProxyPort(msg.getConsoleProxyPort());
        bus.makeServiceIdByManagementNodeId(umsg, ConsoleConstants.SERVICE_ID, msg.getUuid());
        bus.send(umsg, new CloudBusCallBack(msg) {
            @Override
            public void run(MessageReply reply) {
                if (reply.isSuccess()) {
                    bus.publish(evt);
                } else {
                    evt.setError(reply.getError());
                    bus.publish(evt);
                }
            }
        });
    }

    private void handle(UpdateConsoleProxyAgentMsg msg) {
        final UpdateConsoleProxyAgentReply reply = new UpdateConsoleProxyAgentReply();

        FlowChain chain = FlowChainBuilder.newShareFlowChain();
        chain.setName(String.format("update-console-proxy-agent-%s", msg.getUuid()));
        chain.then(new ShareFlow() {
            ConsoleProxyAgentVO vo;
            String oldProxyIp;
            String oldProxyIpv4;
            String oldProxyIpv6;
            String newProxyIp;
            String newProxyIpv4;
            String newProxyIpv6;
            int oldProxyPort;
            int newProxyPort = msg.getConsoleProxyPort() == null ? CoreGlobalProperty.CONSOLE_PROXY_PORT : msg.getConsoleProxyPort();


            @Override
            public void setup() {
                flow(new NoRollbackFlow() {
                    String __name__ = "verify-console-proxy-port";
                    @Override
                    public void run(FlowTrigger trigger, Map data) {
                        if (msg.getConsoleProxyPort() == null) {
                            trigger.next();
                            return;
                        }

                        vo = dbf.findByUuid(msg.getUuid(), ConsoleProxyAgentVO.class);
                        if ((int)msg.getConsoleProxyPort() == vo.getConsoleProxyPort()) {
                            trigger.next();
                            return;
                        }

                        ShellUtils.ShellRunner runner = new ShellUtils.ShellRunner();
                        runner.setCommand(String.format("netstat -nltp | grep -E ':%d\\s+'", msg.getConsoleProxyPort()));
                        runner.setVerbose(false);
                        runner.setWithSudo(true);
                        runner.setSuppressTraceLog(true);
                        ShellResult res = runner.run();
                        String stdout = res.getStdout();
                        if (res.getRetCode() == 0) {
                            trigger.fail(argerr(ORG_ZSTACK_CONSOLE_10002, "there is other process using the port: %s", stdout));
                        } else {
                            trigger.next();
                        }
                    }
                });
                flow(new Flow() {
                    String __name__ = "update-console-proxy-agent-vo";
                    @Override
                    public void run(FlowTrigger trigger, Map data) {
                        vo = dbf.findByUuid(msg.getUuid(), ConsoleProxyAgentVO.class);
                        oldProxyIp = vo.getConsoleProxyOverriddenIp();
                        oldProxyIpv4 = vo.getConsoleProxyOverriddenIpv4();
                        oldProxyIpv6 = vo.getConsoleProxyOverriddenIpv6();
                        oldProxyPort = vo.getConsoleProxyPort();
                        ConsoleProxyAddressConfig addressConfig = normalizeForUpdate(vo, msg);
                        newProxyIp = addressConfig.legacy;
                        newProxyIpv4 = addressConfig.ipv4;
                        newProxyIpv6 = addressConfig.ipv6;
                        vo.setConsoleProxyOverriddenIp(newProxyIp);
                        vo.setConsoleProxyOverriddenIpv4(newProxyIpv4);
                        vo.setConsoleProxyOverriddenIpv6(newProxyIpv6);
                        vo.setConsoleProxyPort(newProxyPort);
                        dbf.update(vo);
                        trigger.next();
                    }

                    @Override
                    public void rollback(FlowRollback trigger, Map data) {
                        vo = dbf.reload(vo);
                        vo.setConsoleProxyOverriddenIp(oldProxyIp);
                        vo.setConsoleProxyOverriddenIpv4(oldProxyIpv4);
                        vo.setConsoleProxyOverriddenIpv6(oldProxyIpv6);
                        vo.setConsoleProxyPort(oldProxyPort);
                        dbf.update(vo);
                        trigger.rollback();
                    }
                });

                flow(new Flow() {
                    String __name__ = "update-platform-global-properties";
                    @Override
                    public void run(FlowTrigger trigger, Map data) {
                        Platform.getGlobalProperties().put("consoleProxyOverriddenIp", formatConsoleProxyConfigureValue(newProxyIp));
                        Platform.getGlobalProperties().put("consoleProxyOverriddenIpv4", formatConsoleProxyConfigureValue(newProxyIpv4));
                        Platform.getGlobalProperties().put("consoleProxyOverriddenIpv6", formatConsoleProxyConfigureValue(newProxyIpv6));
                        Platform.getGlobalProperties().put("consoleProxyPort", Integer.toString(newProxyPort));
                        CoreGlobalProperty.CONSOLE_PROXY_OVERRIDDEN_IP = newProxyIp;
                        CoreGlobalProperty.CONSOLE_PROXY_OVERRIDDEN_IPV4 = newProxyIpv4;
                        CoreGlobalProperty.CONSOLE_PROXY_OVERRIDDEN_IPV6 = newProxyIpv6;
                        CoreGlobalProperty.CONSOLE_PROXY_PORT = newProxyPort;
                        trigger.next();
                    }

                    @Override
                    public void rollback(FlowRollback trigger, Map data) {
                        Platform.getGlobalProperties().put("consoleProxyOverriddenIp", formatConsoleProxyConfigureValue(oldProxyIp));
                        Platform.getGlobalProperties().put("consoleProxyOverriddenIpv4", formatConsoleProxyConfigureValue(oldProxyIpv4));
                        Platform.getGlobalProperties().put("consoleProxyOverriddenIpv6", formatConsoleProxyConfigureValue(oldProxyIpv6));
                        Platform.getGlobalProperties().put("consoleProxyPort", Integer.toString(oldProxyPort));
                        CoreGlobalProperty.CONSOLE_PROXY_OVERRIDDEN_IP = oldProxyIp;
                        CoreGlobalProperty.CONSOLE_PROXY_OVERRIDDEN_IPV4 = oldProxyIpv4;
                        CoreGlobalProperty.CONSOLE_PROXY_OVERRIDDEN_IPV6 = oldProxyIpv6;
                        CoreGlobalProperty.CONSOLE_PROXY_PORT = oldProxyPort;
                        trigger.rollback();
                    }
                });

                flow(new Flow() {
                    String __name__ = "zstack-ctl-configure-consoleProxyOverriddenIp";
                    @Override
                    public void run(FlowTrigger trigger, Map data) {
                        int rst = setConsoleProxyOverridenIp(newProxyIp);
                        int ipv4Rst = setConsoleProxyOverridenIpv4(newProxyIpv4);
                        int ipv6Rst = setConsoleProxyOverridenIpv6(newProxyIpv6);
                        int portRst = setConsoleProxyPort(newProxyPort);
                        if (rst == 0 && ipv4Rst == 0 && ipv6Rst == 0 && portRst == 0) {
                            trigger.next();
                        } else {
                            trigger.fail(operr(ORG_ZSTACK_CONSOLE_10015, "failed to configure consoleProxyOverriddenIp[code:%d], consoleProxyOverriddenIpv4[code:%d], consoleProxyOverriddenIpv6[code:%d], or consoleProxyPort[code:%d]", rst, ipv4Rst, ipv6Rst, portRst));
                        }
                    }

                    @Override
                    public void rollback(FlowRollback trigger, Map data) {
                        setConsoleProxyOverridenIp(oldProxyIp);
                        setConsoleProxyOverridenIpv4(oldProxyIpv4);
                        setConsoleProxyOverridenIpv6(oldProxyIpv6);
                        setConsoleProxyPort(oldProxyPort);
                        trigger.rollback();
                    }
                });

                flow(new NoRollbackFlow() {
                    String __name__ = "reconnect-console-proxy";
                    @Override
                    public void run(FlowTrigger trigger, Map data) {
                        ReconnectConsoleProxyMsg rmsg = new ReconnectConsoleProxyMsg();
                        rmsg.setAgentUuid(msg.getUuid());
                        bus.makeServiceIdByManagementNodeId(rmsg, ConsoleConstants.SERVICE_ID, msg.getUuid());
                        bus.send(rmsg, new CloudBusCallBack(trigger) {
                            @Override
                            public void run(MessageReply reply) {
                                if (!reply.isSuccess()) {
                                    trigger.fail(operr(ORG_ZSTACK_CONSOLE_10004, "failed to reconnect console proxy"));
                                } else {
                                    trigger.next();
                                }
                            }
                        });
                    }
                });

                done(new FlowDoneHandler(msg) {
                    @Override
                    public void handle(Map data) {
                        vo = dbf.reload(vo);
                        reply.setInventory(ConsoleProxyAgentInventory.valueOf(vo));
                        bus.reply(msg, reply);
                    }
                });

                error(new FlowErrorHandler(msg) {
                    @Override
                    public void handle(ErrorCode errCode, Map data) {
                        reply.setError(errCode);
                        bus.reply(msg, reply);
                    }
                });
            }
        }).start();
    }

    @Override
    public boolean start() {
        tracker.track(Platform.getManagementServerId());
        return super.start();
    }


    public int getAgentPort() {
        return agentPort;
    }

    public void setAgentPort(int agentPort) {
        this.agentPort = agentPort;
    }
}
