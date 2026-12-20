package org.zstack.network.service.virtualrouter.vyos;

import org.apache.commons.codec.digest.DigestUtils;
import org.zstack.network.service.virtualrouter.RouterPluginTrustBundle;
import java.io.File;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.nio.file.StandardCopyOption;
import java.util.Arrays;
import org.springframework.beans.factory.annotation.Autowire;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Configurable;
import org.zstack.appliancevm.*;
import org.zstack.appliancevm.ApplianceVmConstant.Params;
import org.zstack.core.CoreGlobalProperty;
import org.zstack.core.Platform;
import org.zstack.core.ansible.AnsibleFacade;
import org.zstack.core.db.DatabaseFacade;
import org.zstack.core.thread.CancelablePeriodicTask;
import org.zstack.core.thread.ThreadFacade;
import org.zstack.core.upgrade.UpgradeChecker;
import org.zstack.core.upgrade.UpgradeGlobalConfig;
import org.zstack.header.core.workflow.FlowRollback;
import org.zstack.header.core.workflow.FlowTrigger;
import org.zstack.header.core.workflow.NoRollbackFlow;
import org.zstack.header.vm.APIRebootVmInstanceMsg;
import org.zstack.header.vm.APIStartVmInstanceMsg;
import org.zstack.header.vm.RebootVmInstanceMsg;
import org.zstack.header.vm.VmInstanceConstant;
import org.zstack.header.vm.VmInstanceConstant.VmOperation;
import org.zstack.header.vm.VmInstanceSpec;
import org.zstack.header.vm.VmNicInventory;
import org.zstack.network.service.virtualrouter.*;
import org.zstack.utils.*;
import org.zstack.utils.function.Function;
import org.zstack.utils.logging.CLogger;
import org.zstack.utils.network.NetworkUtils;
import org.zstack.utils.path.PathUtil;
import org.zstack.utils.ssh.Ssh;
import org.zstack.utils.ssh.SshException;
import org.zstack.utils.ssh.SshResult;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;

import static org.zstack.core.Platform.err;
import static org.zstack.utils.clouderrorcode.CloudOperationsErrorCode.*;

/**
 * Created by xing5 on 2016/10/31.
 */
@Configurable(preConstruction = true, autowire = Autowire.BY_TYPE)
public class VyosDeployAgentFlow extends NoRollbackFlow {
    private static final CLogger logger = Utils.getLogger(VyosDeployAgentFlow.class);

    @Autowired
    private AnsibleFacade asf;
    @Autowired
    private DatabaseFacade dbf;
    @Autowired
    private ThreadFacade thdf;
    @Autowired
    private UpgradeChecker upgradeChecker;

    private final boolean upgradeOnApiStartOrRebootDuringGrayscale;

    public VyosDeployAgentFlow() {
        this(false);
    }

    public VyosDeployAgentFlow(boolean upgradeOnApiStartOrRebootDuringGrayscale) {
        this.upgradeOnApiStartOrRebootDuringGrayscale = upgradeOnApiStartOrRebootDuringGrayscale;
    }

    private final String REMOTE_USER = "REMOTE_USER";
    private final String REMOTE_PASS = VirtualRouterGlobalConfig.VYOS_PASSWORD.value();
    private final int    REMOTE_PORT = VirtualRouterGlobalConfig.SSH_PORT.value(Integer.class);

    private final String REMOTE_ZVR_DIR = "REMOTE_ZVR_DIR";
    private final String REMOTE_ZVR_BIN_PATH = "REMOTE_ZVR_BIN_PATH";
    private final String REMOTE_ZVRBOOT_BIN_PATH = "REMOTE_ZVRBOOT_BIN_PATH";

    private String storeDataToMap(Map map, String key, String value) {
        map.put(key, value);
        return value;
    }

    private String getRemoteUser(Map data) {
        return (String) data.get(REMOTE_USER);
    }

    private String getRemoteZvrDir(Map data) {
        return (String) data.get(REMOTE_ZVR_DIR);
    }

    private String getRemoteZvrBinPath(Map data) {
        return (String) data.get(REMOTE_ZVR_BIN_PATH);
    }

    private String getRemoteZvrbootBinPath(Map data) {
        return (String) data.get(REMOTE_ZVRBOOT_BIN_PATH);
    }

    static boolean shouldUpgradeOnApiStartOrReboot(Map data, boolean enabled, boolean grayscaleUpgrade) {
        if (!enabled || !grayscaleUpgrade) {
            return false;
        }

        VmInstanceSpec spec = (VmInstanceSpec) data.get(VmInstanceConstant.Params.VmInstanceSpec.toString());
        if (spec == null) {
            return false;
        }

        if (spec.getCurrentVmOperation() == VmOperation.Start) {
            return spec.getMessage() instanceof APIStartVmInstanceMsg;
        }

        return spec.getCurrentVmOperation() == VmOperation.Reboot &&
                (spec.getMessage() instanceof APIRebootVmInstanceMsg ||
                        (spec.getMessage() instanceof RebootVmInstanceMsg &&
                                ((RebootVmInstanceMsg) spec.getMessage()).isFromApi()));
    }

    @Override
    public void run(FlowTrigger trigger, Map data) {
        final String vrUuid = (String) data.get(VmInstanceConstant.Params.vmInstanceUuid.toString());
        if (CoreGlobalProperty.UNIT_TEST_ON) {
            trigger.next();
            return;
        }

        boolean fromApi = Boolean.parseBoolean(String.valueOf(data.get(Params.fromApi.toString())));
        boolean upgradeOnApiStartOrReboot = shouldUpgradeOnApiStartOrReboot(data,
                upgradeOnApiStartOrRebootDuringGrayscale, UpgradeGlobalConfig.GRAYSCALE_UPGRADE.value(Boolean.class));
        boolean skipGrayscaleUpgradeCheck = Boolean.parseBoolean(String.valueOf(data.get(Params.skipGrayscaleUpgradeCheck.toString())));
        boolean isReconnect = Boolean.parseBoolean(String.valueOf(data.get(Params.isReconnect.toString())));
        if (!fromApi && !upgradeOnApiStartOrReboot && !skipGrayscaleUpgradeCheck &&
                upgradeChecker.skipInnerDeployOrInitOnCurrentAgent(vrUuid)) {
            trigger.next();
            return;
        }

        String vrUserTag = VirtualRouterSystemTags.VIRTUAL_ROUTER_LOGIN_USER.getTokenByResourceUuid(
                            vrUuid, VirtualRouterVmVO.class, VirtualRouterSystemTags.VIRTUAL_ROUTER_LOGIN_USER_TOKEN);
        String remoteUser = storeDataToMap(data, REMOTE_USER, vrUserTag != null ? vrUserTag : "vyos"); //old vpc vrouter has no tag, that's vyos.
        String remoteZvrDir = storeDataToMap(data, REMOTE_ZVR_DIR, String.format("/home/%s/zvr", remoteUser));
        String remoteZvrBinPath = storeDataToMap(data, REMOTE_ZVR_BIN_PATH, String.format("/home/%s/zvr.bin", remoteUser));
        String remoteZvrBootBinPath =  storeDataToMap(data, REMOTE_ZVRBOOT_BIN_PATH, String.format("/home/%s/zvrboot.bin", remoteUser));


        if (!isReconnect &&
                !upgradeOnApiStartOrReboot &&
                !ApplianceVmGlobalConfig.DEPLOY_AGENT_ON_START.value(Boolean.class) &&
                !ApplianceVmSystemTags.APPLIANCEVM_DEPLOY_AGENT_ON_START.hasTag(vrUuid)) {
            // no need to deploy agent
            trigger.next();
            return;
        }

        String mgmtNicIp;
        if (!isReconnect) {
            VmNicInventory mgmtNic;
            final VmInstanceSpec spec = (VmInstanceSpec) data.get(VmInstanceConstant.Params.VmInstanceSpec.toString());
            if (spec.getCurrentVmOperation() == VmOperation.NewCreate) {
                final ApplianceVmSpec aspec = spec.getExtensionData(ApplianceVmConstant.Params.applianceVmSpec.toString(), ApplianceVmSpec.class);
                mgmtNic = CollectionUtils.find(spec.getDestNics(), new Function<VmNicInventory, VmNicInventory>() {
                    @Override
                    public VmNicInventory call(VmNicInventory arg) {
                        return arg.getL3NetworkUuid().equals(aspec.getManagementNic().getL3NetworkUuid()) ? arg : null;
                    }
                });
            } else {
                ApplianceVmVO avo = dbf.findByUuid(spec.getVmInventory().getUuid(), ApplianceVmVO.class);
                ApplianceVmInventory ainv = ApplianceVmInventory.valueOf(avo);
                mgmtNic = ainv.getManagementNic();
            }
            mgmtNicIp = mgmtNic.getIp();
        } else {
            mgmtNicIp = (String) data.get(Params.managementNicIp.toString());
        }

        int timeoutInSeconds = ApplianceVmGlobalConfig.CONNECT_TIMEOUT.value(Integer.class);
        long timeout = System.currentTimeMillis() + TimeUnit.SECONDS.toMillis(timeoutInSeconds);

        List<Throwable> errors = new ArrayList<>();
        thdf.submitCancelablePeriodicTask(new CancelablePeriodicTask() {
            @Override
            public boolean run() {
                try {
                    boolean forceReboot = false;
                    long now = System.currentTimeMillis();
                    if (now > timeout) {
                        trigger.fail(err(ORG_ZSTACK_NETWORK_SERVICE_VIRTUALROUTER_VYOS_10004, ApplianceVmErrors.UNABLE_TO_START, "virtual router deploy agent failed, because %s",
                                errors.get(errors.size() -1)));
                        return true;
                    }

                    if (NetworkUtils.isRemotePortOpen(mgmtNicIp, REMOTE_PORT, 2000)) {
                        if(isZvrMd5Changed(mgmtNicIp, REMOTE_PORT, data)){
                            logger.debug(String.format("will deploy virtual router agent by remote user[%s] from management", remoteUser));
                            deployAgent(REMOTE_PORT);
                            forceReboot = true;
                        }
                        uploadPluginTrust(mgmtNicIp, REMOTE_PORT, data);
                        rebootAgent(REMOTE_PORT, forceReboot);
                        if (ApplianceVmSystemTags.APPLIANCEVM_DEPLOY_AGENT_ON_START.hasTag(vrUuid)) {
                            ApplianceVmSystemTags.APPLIANCEVM_DEPLOY_AGENT_ON_START.deleteInherentTag(vrUuid);
                        }
                        trigger.next();
                        return true;
                    } else {
                        errors.add(new Throwable(String.format("virtual router agent port %s is not opened on managment nic %s", REMOTE_PORT, mgmtNicIp)));
                        return false;
                    }
                } catch (Throwable t) {
                    logger.warn("virtual router deploy agent failed", t);
                    errors.add(t);
                    return false;
                }
            }

            private void deployAgent(int port) {
                try {
                    Platform.<Ssh>New(Ssh::new).setTimeout(300).scpUpload(
                            PathUtil.findFileOnClassPath("ansible/zvr/zvr.bin", true).getAbsolutePath(),
                            remoteZvrBinPath
                    ).scpUpload(
                            PathUtil.findFileOnClassPath("ansible/zvr/zvrboot.bin", true).getAbsolutePath(),
                            remoteZvrBootBinPath
                    ).scpUpload(
                            PathUtil.findFileOnClassPath("ansible/zvr/version", true).getAbsolutePath(),
                            String.format("%s/mn_zvr_version", remoteZvrDir)
                    ).setPrivateKey(asf.getPrivateKey()).setUsername(remoteUser).setHostname(mgmtNicIp).setPort(port).runErrorByExceptionAndClose();

                } catch (SshException  e ) {
                    /*
                    ZSTAC-18352, try again with password when key fail
                     */
                    Platform.<Ssh>New(Ssh::new).setTimeout(300).scpUpload(
                            PathUtil.findFileOnClassPath("ansible/zvr/zvr.bin", true).getAbsolutePath(),
                            remoteZvrBinPath
                    ).scpUpload(
                            PathUtil.findFileOnClassPath("ansible/zvr/zvrboot.bin", true).getAbsolutePath(),
                            remoteZvrBootBinPath
                    ).scpUpload(
                            PathUtil.findFileOnClassPath("ansible/zvr/version", true).getAbsolutePath(),
                            String.format("%s/mn_zvr_version", remoteZvrDir)
                    ).setPassword(REMOTE_PASS).setUsername(remoteUser).setHostname(mgmtNicIp).setPort(port).runErrorByExceptionAndClose();
                }
            }

            private void rebootAgent(int port, boolean forceReboot) {
                String script = String.format("sudo bash %s\n" +
                        "sudo bash %s\n" +
                        "sudo bash %s/ssh/zvr-reboot.sh %s\n",
                        remoteZvrBootBinPath, remoteZvrBinPath, remoteZvrDir, forceReboot);

                try {
                    Platform.<Ssh>New(Ssh::new).shell(script
                    ).setTimeout(300).setPrivateKey(asf.getPrivateKey()).setUsername(remoteUser).setHostname(mgmtNicIp).setPort(port).runErrorByExceptionAndClose();
                } catch (SshException  e ) {
                    /*
                    ZSTAC-18352, try again with password when key fail
                     */
                    Platform.<Ssh>New(Ssh::new).shell(script
                    ).setTimeout(300).setPassword(REMOTE_PASS).setUsername(remoteUser).setHostname(mgmtNicIp).setPort(port).runErrorByExceptionAndClose();
                }
            }

            @Override
            public TimeUnit getTimeUnit() {
                return TimeUnit.SECONDS;
            }

            @Override
            public long getInterval() {
                /* retry too fast will produce too much useless log */
                return 20;
            }

            @Override
            public String getName() {
                return VyosDeployAgentFlow.class.getName();
            }
        });
    }

    private boolean isZvrMd5Changed(String ip, int port, Map data){
        int interval = 30 ;
        Ssh ssh = Platform.New(Ssh::new);
        ssh.setUsername(getRemoteUser(data))
                .setPrivateKey(asf.getPrivateKey())
                .setPort(port)
                .setHostname(ip)
                .setTimeout(interval);

        String remoteZvrMd5 = "";
        String remoteZvrbootMd5 = "";

        String localZvrPath = PathUtil.findFileOnClassPath("ansible/zvr/zvr.bin", true).getAbsolutePath();
        String localZvrBootPath = PathUtil.findFileOnClassPath("ansible/zvr/zvrboot.bin", true).getAbsolutePath();


        try {
            ssh.command(String.format("sudo -S md5sum %s 2>/dev/null", getRemoteZvrBinPath(data)));
            SshResult ret = ssh.run();
            if (ret.getReturnCode() == 0) {
                remoteZvrMd5 =  ret.getStdout().split(" ")[0];
            }
            ssh.reset();

            ShellResult zvrRet = ShellUtils.runAndReturn(String.format("md5sum %s", localZvrPath));
            zvrRet.raiseExceptionIfFail();
            String localZvrMd5 = zvrRet.getStdout().split(" ")[0];

            if (!remoteZvrMd5.equals(localZvrMd5)) {
                logger.debug(String.format("file MD5 changed, local[%s, md5:%s] remote[%s, md5: %s]", localZvrPath,
                        localZvrMd5, getRemoteZvrBinPath(data), remoteZvrMd5));
                return true;
            }

            ssh.command(String.format("sudo -S md5sum %s", getRemoteZvrbootBinPath(data)));
            ret = ssh.run();
            if (ret.getReturnCode() == 0) {
                remoteZvrbootMd5 =  ret.getStdout().split(" ")[0];
            }

            ShellResult zvrbootRet = ShellUtils.runAndReturn(String.format("md5sum %s",localZvrBootPath));
            zvrbootRet.raiseExceptionIfFail();
            String localZvrbootMd5 = zvrbootRet.getStdout().split(" ")[0];


            if (!remoteZvrbootMd5.equals(localZvrbootMd5)) {
                logger.debug(String.format("file MD5 changed, local[%s, md5:%s] remote[%s, md5: %s]", localZvrBootPath,
                        localZvrbootMd5, getRemoteZvrbootBinPath(data), remoteZvrbootMd5));
                return true;
            }

        }catch (SshException  e ) {
            logger.debug(String.format("unable to check virtual router[ip:%s, port:%s] zvr md5", ip, port, e.getMessage()));
        }finally {
            ssh.close();
        }

        return false;
    }

    /**
     * Puts the feature plugin publisher keys and revocations where zvr reads them (zvr-plugin-trust.tar next to
     * zvr.bin), over this same bootstrap path, when they differ from the router's copy. zvr unpacks them at its start
     * and before installing a plugin. A failure here leaves the router's previous keys and does not fail the router.
     */
    private void uploadPluginTrust(String ip, int port, Map data) {
        Path local = Paths.get(CoreGlobalProperty.DATA_DIR, "feature-plugins", "vrouter-trust.tar");
        String remote = String.format("/home/%s/zvr-plugin-trust.tar", getRemoteUser(data));
        try {
            File war = PathUtil.findFolderOnClassPath("featurePluginKeys");
            byte[] bundle = RouterPluginTrustBundle.build(war == null ? null : war.toPath(),
                    Paths.get(CoreGlobalProperty.DATA_DIR, "feature-plugins", "keys"));
            if (!Files.exists(local) || !Arrays.equals(Files.readAllBytes(local), bundle)) {
                Files.createDirectories(local.getParent());
                Path tmp = Files.createTempFile(local.getParent(), ".vrouter-trust", ".tar");
                Files.write(tmp, bundle);
                Files.move(tmp, local, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
            }
            String md5 = DigestUtils.md5Hex(bundle);
            Ssh ssh = Platform.New(Ssh::new);
            ssh.setUsername(getRemoteUser(data)).setPrivateKey(asf.getPrivateKey()).setPort(port).setHostname(ip).setTimeout(30);
            String remoteMd5 = "";
            try {
                SshResult ret = ssh.command(String.format("md5sum %s 2>/dev/null", remote)).run();
                if (ret.getReturnCode() == 0) {
                    remoteMd5 = ret.getStdout().split(" ")[0];
                }
            } finally {
                ssh.close();
            }
            if (md5.equals(remoteMd5)) {
                return;
            }
            try {
                Platform.<Ssh>New(Ssh::new).setTimeout(60).scpUpload(local.toString(), remote).setPrivateKey(asf.getPrivateKey())
                        .setUsername(getRemoteUser(data)).setHostname(ip).setPort(port).runErrorByExceptionAndClose();
            } catch (SshException e) {
                // ZSTAC-18352: the same password fallback as zvr.bin itself
                Platform.<Ssh>New(Ssh::new).setTimeout(60).scpUpload(local.toString(), remote).setPassword(REMOTE_PASS)
                        .setUsername(getRemoteUser(data)).setHostname(ip).setPort(port).runErrorByExceptionAndClose();
            }
        } catch (IOException | RuntimeException e) {
            logger.warn(String.format("feature plugin keys not sent to virtual router[ip:%s]: %s", ip, e.getMessage()));
        }
    }

    @Override
    public void rollback(FlowRollback trigger, Map data) {
        boolean isReconnect = Boolean.parseBoolean((String) data.get(Params.isReconnect.toString()));

        String mgmtNicIp;
        if (!isReconnect) {
            VmNicInventory mgmtNic;
            final VmInstanceSpec spec = (VmInstanceSpec) data.get(VmInstanceConstant.Params.VmInstanceSpec.toString());
            if (spec.getCurrentVmOperation() == VmOperation.NewCreate) {
                final ApplianceVmSpec aspec = spec.getExtensionData(ApplianceVmConstant.Params.applianceVmSpec.toString(), ApplianceVmSpec.class);
                mgmtNic = CollectionUtils.find(spec.getDestNics(), new Function<VmNicInventory, VmNicInventory>() {
                    @Override
                    public VmNicInventory call(VmNicInventory arg) {
                        return arg.getL3NetworkUuid().equals(aspec.getManagementNic().getL3NetworkUuid()) ? arg : null;
                    }
                });
            } else {
                ApplianceVmVO avo = dbf.findByUuid(spec.getVmInventory().getUuid(), ApplianceVmVO.class);
                ApplianceVmInventory ainv = ApplianceVmInventory.valueOf(avo);
                mgmtNic = ainv.getManagementNic();
            }
            mgmtNicIp = mgmtNic.getIp();
        } else {
            mgmtNicIp = (String) data.get(Params.managementNicIp.toString());
        }

        debug(mgmtNicIp, 30, data);
        trigger.rollback();
    }

    private void debug (String vrMgtIp, int timeout, Map data) {
        if (!NetworkUtils.isRemotePortOpen(vrMgtIp, REMOTE_PORT, timeout)) {
            logger.debug(String.format("virtual router agent port %s is not opened on managment nic %s",
                    REMOTE_PORT, vrMgtIp));
            return;
        }
        Ssh ssh1 = Platform.New(Ssh::new);
        ssh1.setUsername(getRemoteUser(data)).setPrivateKey(asf.getPrivateKey()).setPort(REMOTE_PORT)
                .setHostname(vrMgtIp).setTimeout(timeout);
        SshResult ret1 = ssh1.command(String.format("sudo tail -n 300 %s/zvrReboot.log", getRemoteZvrDir(data))).runAndClose();
        if (ret1.getReturnCode() == 0) {
            logger.debug(String.format("virtual router reboot log %s", ret1.getStdout()));
        } else {
            logger.debug(String.format("get virtual router reboot log failed: %s", ret1.getStderr()));
        }

        Ssh ssh2 = Platform.New(Ssh::new);
        ssh2.setUsername(getRemoteUser(data)).setPrivateKey(asf.getPrivateKey()).setPort(REMOTE_PORT)
                .setHostname(vrMgtIp).setTimeout(timeout);
        SshResult ret2 = ssh2.command("sudo tail -n 300 /tmp/agentRestart.log").runAndClose();
        if (ret2.getReturnCode() == 0) {
            logger.debug(String.format("zvr start log %s", ret2.getStdout()));
        } else {
            logger.debug(String.format("get zvr start log failed: %s", ret2.getStderr()));
        }
    }
}
