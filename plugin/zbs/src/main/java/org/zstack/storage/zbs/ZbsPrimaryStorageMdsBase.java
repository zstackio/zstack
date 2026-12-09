package org.zstack.storage.zbs;

import org.springframework.beans.factory.annotation.Autowired;
import org.zstack.compute.host.HostGlobalConfig;
import org.zstack.core.CoreGlobalProperty;
import org.zstack.core.Platform;
import org.zstack.core.ansible.*;
import org.zstack.core.asyncbatch.While;
import org.zstack.core.cloudbus.CloudBusGlobalProperty;
import org.zstack.core.db.DatabaseFacade;
import org.zstack.core.thread.ChainTask;
import org.zstack.core.thread.SyncTaskChain;
import org.zstack.core.thread.ThreadFacade;
import org.zstack.core.workflow.FlowChainBuilder;
import org.zstack.core.workflow.ShareFlow;
import org.zstack.header.core.Completion;
import org.zstack.header.core.ReturnValueCompletion;
import org.zstack.header.core.WhileDoneCompletion;
import org.zstack.header.core.workflow.*;
import org.zstack.header.errorcode.ErrorCode;
import org.zstack.header.errorcode.ErrorCodeList;
import org.zstack.header.errorcode.OperationFailureException;
import org.zstack.header.rest.JsonAsyncRESTCallback;
import org.zstack.utils.Utils;
import org.zstack.utils.logging.CLogger;
import org.zstack.utils.path.PathUtil;
import org.zstack.utils.ssh.Ssh;
import org.zstack.utils.ssh.SshException;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;

import static org.zstack.core.Platform.operr;
import static org.zstack.utils.clouderrorcode.CloudOperationsErrorCode.*;

/**
 * @author Xingwei Yu
 * @date 2024/4/2 11:48
 */
public class ZbsPrimaryStorageMdsBase extends ZbsMdsBase {
    private static final CLogger logger = Utils.getLogger(ZbsPrimaryStorageMdsBase.class);

    private String syncId;

    @Autowired
    @Deprecated
    private ThreadFacade thdf;

    @Autowired
    @Deprecated
    private DatabaseFacade dbf;

    public static final String ECHO_PATH = "/zbs/primarystorage/echo";
    public static final String PING_PATH = "/zbs/primarystorage/ping";
    public static final String SYNC_METADATA_PATH = "/zbs/primarystorage/metadata/sync";

    public ZbsPrimaryStorageMdsBase(MdsInfo self) {
        super(self);
        this.syncId = String.format("connect-mds-%s", self.getAddr());
    }

    private void doConnect(final Completion completion) {
        getSelf().setStatus(MdsStatus.Connecting);

        final FlowChain chain = FlowChainBuilder.newShareFlowChain();
        chain.setName("connect-mds");
        chain.allowEmptyFlow();
        chain.then(new ShareFlow() {
            @Override
            public void setup() {
                if (!CoreGlobalProperty.UNIT_TEST_ON) {
                    flow(new NoRollbackFlow() {
                        String __name__ = "check-mds";

                        @Override
                        public void run(FlowTrigger trigger, Map data) {
                            checkSshAndTools();
                            checkStorageHealth();
                            trigger.next();
                        }
                    });

                    flow(new NoRollbackFlow() {
                        String __name__ = "deploy-agent";

                        @Override
                        public void run(FlowTrigger trigger, Map data) {
                            SshFileMd5Checker checker = new SshFileMd5Checker();
                            checker.setTargetIp(getSelf().getAddr());
                            checker.setUsername(getSelf().getUsername());
                            checker.setPassword(getSelf().getPassword());
                            checker.setSshPort(getSelf().getPort());
                            checker.addSrcDestPair(SshFileMd5Checker.ZSTACKLIB_SRC_PATH, String.format("/var/lib/zstack/zbsp/package/%s", AnsibleGlobalProperty.ZSTACKLIB_PACKAGE_NAME));
                            checker.addSrcDestPair(PathUtil.findFileOnClassPath(String.format("ansible/zbsp/%s", ZbsGlobalProperty.PRIMARY_STORAGE_PACKAGE_NAME), true).getAbsolutePath(),
                                    String.format("/var/lib/zstack/zbsp/package/%s", ZbsGlobalProperty.PRIMARY_STORAGE_PACKAGE_NAME));

                            SshFileExistChecker clientConfigChecker = new SshFileExistChecker();
                            clientConfigChecker.setTargetIp(getSelf().getAddr());
                            clientConfigChecker.setUsername(getSelf().getUsername());
                            clientConfigChecker.setPassword(getSelf().getPassword());
                            clientConfigChecker.setSshPort(getSelf().getPort());
                            clientConfigChecker.setFilePath("/etc/zbs/client.conf");

                            SshChronyConfigChecker chronyChecker = new SshChronyConfigChecker();
                            chronyChecker.setTargetIp(getSelf().getAddr());
                            chronyChecker.setUsername(getSelf().getUsername());
                            chronyChecker.setPassword(getSelf().getPassword());
                            chronyChecker.setSshPort(getSelf().getPort());

                            SshYumRepoChecker repoChecker = new SshYumRepoChecker();
                            repoChecker.setTargetIp(getSelf().getAddr());
                            repoChecker.setUsername(getSelf().getUsername());
                            repoChecker.setPassword(getSelf().getPassword());
                            repoChecker.setSshPort(getSelf().getPort());

                            CallBackNetworkChecker callBackChecker = new CallBackNetworkChecker();
                            callBackChecker.setTargetIp(getSelf().getAddr());
                            callBackChecker.setUsername(getSelf().getUsername());
                            callBackChecker.setPassword(getSelf().getPassword());
                            callBackChecker.setPort(getSelf().getPort());
                            callBackChecker.setCallBackPort(CloudBusGlobalProperty.HTTP_PORT);

                            AnsibleRunner runner = new AnsibleRunner();
                            runner.installChecker(checker);
                            runner.installChecker(clientConfigChecker);
                            runner.installChecker(chronyChecker);
                            runner.installChecker(repoChecker);
                            runner.installChecker(callBackChecker);
                            runner.setUsername(getSelf().getUsername());
                            runner.setPassword(getSelf().getPassword());
                            runner.setSshPort(getSelf().getPort());
                            runner.setTargetIp(getSelf().getAddr());
                            runner.setTargetUuid(getSelf().getAddr());
                            runner.setAgentPort(ZbsGlobalProperty.PRIMARY_STORAGE_AGENT_PORT);
                            runner.setPlayBookName(ZbsGlobalProperty.PRIMARY_STORAGE_PLAYBOOK_NAME);

                            ZbsPrimaryStorageDeployArguments deployArguments = new ZbsPrimaryStorageDeployArguments();
                            runner.setDeployArguments(deployArguments);
                            runner.run(new ReturnValueCompletion<Boolean>(trigger) {
                                @Override
                                public void success(Boolean returnValue) {
                                    trigger.next();
                                }

                                @Override
                                public void fail(ErrorCode errorCode) {
                                    trigger.fail(errorCode);
                                }
                            });

                        }
                    });

                    flow(new NoRollbackFlow() {
                        String __name__ = "configure-iptables";

                        @Autowired
                        public void run(FlowTrigger trigger, Map data) {
                            StringBuilder builder = new StringBuilder();
                            String allowPorts = ZbsConstants.ZBS_PS_ALLOW_PORTS + ',' + HostGlobalConfig.NBD_PORT_RANGE.value(String.class);
                            if (!ZbsGlobalProperty.MN_NETWORKS.isEmpty()) {
                                builder.append(String.format("sudo bash %s -m %s -p %s -c %s",
                                        "/var/lib/zstack/zbsp/package/zbsps-iptables",
                                        ZbsConstants.ZBS_PS_IPTABLES_COMMENTS,
                                        allowPorts,
                                        String.join(",", ZbsGlobalProperty.MN_NETWORKS)));
                            } else {
                                builder.append(String.format("sudo bash %s -m %s -p %s",
                                        "/var/lib/zstack/zbsp/package/zbsps-iptables",
                                        ZbsConstants.ZBS_PS_IPTABLES_COMMENTS,
                                        allowPorts));
                            }

                            try {
                                new Ssh().shell(builder.toString())
                                        .setUsername(getSelf().getUsername())
                                        .setPassword(getSelf().getPassword())
                                        .setHostname(getSelf().getAddr())
                                        .setPort(getSelf().getPort()).runErrorByExceptionAndClose();
                            } catch (SshException ex) {
                                throw new OperationFailureException(operr(ORG_ZSTACK_STORAGE_ZBS_10033, ex.toString()));
                            }

                            trigger.next();
                        }
                    });
                }

                flow(new NoRollbackFlow() {
                    String __name__ = "echo-agent";

                    @Override
                    public void run(FlowTrigger trigger, Map data) {
                        restf.echo(ZbsAgentUrl.primaryStorageUrl(getSelf().getAddr(), ECHO_PATH), new Completion(trigger) {
                            @Override
                            public void success() {
                                trigger.next();
                            }

                            @Override
                            public void fail(ErrorCode errorCode) {
                                trigger.fail(errorCode);
                            }
                        });
                    }
                });

                flow(new NoRollbackFlow() {
                    String __name__ = "sync-metadata";

                    @Override
                    public void run(FlowTrigger trigger, Map data) {
                        SyncMetadataCmd cmd = new SyncMetadataCmd();
                        cmd.setAddr(getSelf().getAddr());
                        // TODO: use agent version not zstack version
                        cmd.setAgentVersion(dbf.getDbVersion());

                        restf.asyncJsonPost(ZbsAgentUrl.primaryStorageUrl(getSelf().getAddr(), SYNC_METADATA_PATH), cmd, new JsonAsyncRESTCallback<SyncMetadataRsp>(trigger) {
                            @Override
                            public void success(SyncMetadataRsp ret) {
                                if (!ret.isSuccess()) {
                                    trigger.fail(operr(ORG_ZSTACK_STORAGE_ZBS_10034, "unable to sync metadata from ZBS primary storage MDS[%s], because %s",
                                            getSelf().getAddr(), ret.getError()));
                                    return;
                                }

                                getSelf().setExternalAddr(ret.getExternalAddr());
                                String serialNumber = Platform.normalizeMachineSerialNumber(
                                        ret.getPhysicalServerSerialNumber());
                                if (serialNumber != null) {
                                    getSelf().setPhysicalServerSerialNumber(serialNumber);
                                }
                                trigger.next();
                            }

                            @Override
                            public void fail(ErrorCode err) {
                                trigger.fail(err);
                            }

                            @Override
                            public Class<SyncMetadataRsp> getReturnClass() {
                                return SyncMetadataRsp.class;
                            }
                        });
                    }
                });

                done(new FlowDoneHandler(completion) {
                    @Override
                    public void handle(Map data) {
                        getSelf().setStatus(MdsStatus.Connected);
                        completion.success();
                    }
                });

                error(new FlowErrorHandler(completion) {
                    @Override
                    public void handle(ErrorCode errCode, Map data) {
                        getSelf().setStatus(MdsStatus.Disconnected);
                        completion.fail(errCode);
                    }
                });
            }
        }).start();
    }

    @Override
    public void connect(Completion completion) {
        thdf.chainSubmit(new ChainTask(completion) {
            @Override
            public void run(SyncTaskChain chain) {
                doConnect(new Completion(completion, chain) {
                    @Override
                    public void success() {
                        completion.success();
                        chain.next();
                    }

                    @Override
                    public void fail(ErrorCode errorCode) {
                        completion.fail(errorCode);
                        chain.next();
                    }
                });
            }

            @Override
            public String getSyncSignature() {
                return syncId;
            }

            @Override
            public String getName() {
                return String.format("mds-%s", getSelf().getAddr());
            }
        });
    }

    @Override
    public void ping(ClusterInfo clusterInfo, Completion completion) {
        thdf.chainSubmit(new ChainTask(completion) {
            @Override
            public String getSyncSignature() {
                return syncId;
            }

            @Override
            public void run(final SyncTaskChain chain) {
                pingMds(clusterInfo, new Completion(completion) {
                    @Override
                    public void success() {
                        completion.success();
                        chain.next();
                    }

                    @Override
                    public void fail(ErrorCode errorCode) {
                        completion.fail(errorCode);
                        chain.next();
                    }
                });
            }

            @Override
            public String getName() {
                return String.format("ping-zbs-primary-storage-mds-%s", getSelf().getAddr());
            }
        });
    }

    private void pingMds(ClusterInfo clusterInfo, final Completion completion) {
        final Integer MAX_PING_CNT = ZbsConstants.MDS_PING_RETRY_PER_CYCLE;
        final List<Integer> stepCount = new ArrayList<>();
        for (int i = 1; i <= MAX_PING_CNT; i++) {
            stepCount.add(i);
        }

        String[] version = new String[1];
        new While<>(stepCount).each((step, comp) -> {
            PingCmd cmd = new PingCmd();
            cmd.setClusterInfo(clusterInfo);
            cmd.setAddr(getSelf().getAddr());
            restf.asyncJsonPost(ZbsAgentUrl.primaryStorageUrl(getSelf().getAddr(), PING_PATH),
                    cmd, new JsonAsyncRESTCallback<PingRsp>(completion) {
                        @Override
                        public void success(PingRsp rsp) {
                            if (rsp.isSuccess()) {
                                version[0] = rsp.agentVersion;
                                comp.allDone();
                                return;
                            }

                            comp.addError(operr(ORG_ZSTACK_STORAGE_ZBS_10035, "%s", rsp.getError()));

                            if (step.equals(MAX_PING_CNT)) {
                                comp.allDone();
                                return;
                            }

                            comp.done();
                        }

                        @Override
                        public void fail(ErrorCode errorCode) {
                            logger.warn(String.format("ping ZBS primary storage MDS[%s] failed (%d/%d): %s", getSelf().getAddr(), step, MAX_PING_CNT, errorCode.toString()));
                            comp.addError(errorCode);

                            if (step.equals(MAX_PING_CNT)) {
                                comp.allDone();
                                return;
                            }

                            comp.done();
                        }

                        @Override
                        public Class<PingRsp> getReturnClass() {
                            return PingRsp.class;
                        }
                    }, TimeUnit.SECONDS, 60);
        }).run(new WhileDoneCompletion(completion) {
            @Override
            public void done(ErrorCodeList errorCodeList) {
                if (errorCodeList.getCauses().size() == MAX_PING_CNT) {
                    completion.fail(errorCodeList.getCauses().get(0));
                    return;
                }

                if (!dbf.getDbVersion().equals(version[0])) {
                    completion.fail(operr(ORG_ZSTACK_STORAGE_ZBS_10036, "ZBS primary storage MDS[%s] version[%s] is different" +
                                    " from management node[%s], please reconnect the MDS and check SSH connection",
                            getSelf().getAddr(), version[0], dbf.getDbVersion()));
                    return;
                }
                completion.success();
            }
        });
    }

    public static class PingRsp extends ZbsMdsBase.AgentResponse {
        private String agentVersion;

        public void setAgentVersion(String agentVersion) {
            this.agentVersion = agentVersion;
        }

        public String getAgentVersion() {
            return agentVersion;
        }
    }

    public static class PingCmd extends ZbsMdsBase.AgentCommand {
        private ClusterInfo clusterInfo;

        public ClusterInfo getClusterInfo() {
            return clusterInfo;
        }

        public void setClusterInfo(ClusterInfo clusterInfo) {
            this.clusterInfo = clusterInfo;
        }
    }

    public static class SyncMetadataRsp extends ZbsMdsBase.AgentResponse {
        private String externalAddr;
        private String physicalServerSerialNumber;

        public String getExternalAddr() {
            return externalAddr;
        }

        public void setExternalAddr(String externalAddr) {
            this.externalAddr = externalAddr;
        }

        public String getPhysicalServerSerialNumber() {
            return physicalServerSerialNumber;
        }

        public void setPhysicalServerSerialNumber(String physicalServerSerialNumber) {
            this.physicalServerSerialNumber = physicalServerSerialNumber;
        }
    }

    public static class SyncMetadataCmd extends ZbsMdsBase.AgentCommand {
        private String agentVersion;

        public void setAgentVersion(String agentVersion) {
            this.agentVersion = agentVersion;
        }

        public String getAgentVersion() {
            return agentVersion;
        }
    }

    @Override
    protected String makeHttpPath(String ip, String path) {
        return ZbsAgentUrl.primaryStorageUrl(ip, path);
    }
}
