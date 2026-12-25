package org.zstack.network.service.userdata;

import org.apache.commons.lang.StringUtils;
import org.springframework.beans.factory.annotation.Autowired;
import org.zstack.compute.vm.UserdataBuilder;
import org.zstack.compute.vm.UserdataMetadataManager;
import org.zstack.core.cloudbus.CloudBus;
import org.zstack.core.componentloader.PluginRegistry;
import org.zstack.core.db.DatabaseFacade;
import org.zstack.core.db.Q;
import org.zstack.core.thread.ChainTask;
import org.zstack.core.thread.SyncTaskChain;
import org.zstack.core.thread.ThreadFacade;
import org.zstack.header.Component;
import org.zstack.header.core.Completion;
import org.zstack.header.core.NoErrorCompletion;
import org.zstack.header.errorcode.ErrorCode;
import org.zstack.header.errorcode.SysErrors;
import org.zstack.header.exception.CloudRuntimeException;
import org.zstack.header.network.NetworkOperationContext;
import org.zstack.header.network.l3.L3NetworkInventory;
import org.zstack.header.network.l3.L3NetworkVO;
import org.zstack.header.network.l3.L3NetworkVO_;
import org.zstack.header.network.service.*;
import org.zstack.header.vm.VmAfterAttachNicExtensionPoint;
import org.zstack.header.vm.VmDetachNicExtensionPoint;
import org.zstack.header.vm.VmInstanceInventory;
import org.zstack.header.vm.VmInstanceSpec;
import org.zstack.header.vm.VmInstanceState;
import org.zstack.header.vm.VmInstanceVO;
import org.zstack.header.vm.VmInstanceVO_;
import org.zstack.header.vm.VmNicInventory;
import org.zstack.header.vm.VmNicSpec;
import org.zstack.header.vm.VmNicVO;
import org.zstack.header.vm.VmNicVO_;
import org.zstack.network.securitygroup.SecurityGroupGetDefaultRuleExtensionPoint;
import org.zstack.network.service.AbstractNetworkServiceExtension;
import org.zstack.utils.CollectionUtils;
import org.zstack.utils.Utils;
import org.zstack.utils.logging.CLogger;
import org.zstack.utils.network.IPv6Constants;

import java.util.*;
import java.util.concurrent.TimeUnit;

/**
 * Created by frank on 10/13/2015.
 */
public class UserdataExtension extends AbstractNetworkServiceExtension implements Component,
        SecurityGroupGetDefaultRuleExtensionPoint, VmAfterAttachNicExtensionPoint,
        VmDetachNicExtensionPoint, UserdataMetadataManager {
    private static final NetworkServiceType REGISTERED_USERDATA_TYPE = UserdataConstant.USERDATA_TYPE;
    private static final int REFRESH_USERDATA_RETRY_TIMES = 3;
    private static final long REFRESH_USERDATA_INITIAL_DELAY_SECONDS = 0;
    private static final long REFRESH_USERDATA_RETRY_DELAY_SECONDS = 5;

    private CLogger logger = Utils.getLogger(UserdataExtension.class);

    @Autowired
    private DatabaseFacade dbf;
    @Autowired
    private CloudBus bus;
    @Autowired
    private PluginRegistry pluginRgty;
    @Autowired
    private ThreadFacade thdf;

    private Map<String,  UserdataBackend> backends = new HashMap<String, UserdataBackend>();

    @Override
    public boolean start() {
        Objects.requireNonNull(REGISTERED_USERDATA_TYPE, "Userdata NetworkServiceType must not be null");
        populateExtensions();
        return true;
    }

    private void populateExtensions() {
        for (UserdataBackend bkd : pluginRgty.getExtensionList(UserdataBackend.class)) {
            UserdataBackend old = backends.get(bkd.getProviderType().toString());
            if (old != null) {
                throw new CloudRuntimeException(String.format("duplicated UserdataBackend[%s, %s] for type[%s]", bkd, old, old.getProviderType()));
            }

            backends.put(bkd.getProviderType().toString(), bkd);
        }
    }

    @Override
    public boolean stop() {
        return true;
    }

    @Override
    public NetworkServiceType getNetworkServiceType() {
        return UserdataConstant.USERDATA_TYPE;
    }

    private NetworkServiceProviderInventory findProvider(final L3NetworkInventory defaultL3) {
        if (defaultL3 == null || defaultL3.getNetworkServices() == null) {
            return null;
        }

        for (NetworkServiceL3NetworkRefInventory ref : defaultL3.getNetworkServices()) {
            if (UserdataConstant.USERDATA_TYPE_STRING.equals(ref.getNetworkServiceType())) {
                return NetworkServiceProviderInventory.valueOf(dbf.findByUuid(ref.getNetworkServiceProviderUuid(), NetworkServiceProviderVO.class));
            }
        }

        return null;
    }

    private UserdataBackend getUserdataBackend(String providerType) {
        UserdataBackend bkd = backends.get(providerType);
        if (bkd == null) {
            throw new CloudRuntimeException(String.format("cannot find UserdataBackend for provider[type:%s]", providerType));
        }

        return bkd;
    }

    @Override
    public void applyNetworkService(final VmInstanceSpec servedVm, Map<String, Object> data, Completion completion) {
        L3NetworkInventory defaultL3 = CollectionUtils.find(VmNicSpec.getL3NetworkInventoryOfSpec(servedVm.getL3Networks()),
                arg -> arg.getUuid().equals(servedVm.getVmInventory().getDefaultL3NetworkUuid()) ? arg : null);
        VmNicInventory defaultNic = null;
        if (defaultL3 == null && servedVm.getVmInventory().getDefaultL3NetworkUuid() != null && UserdataGlobalProperty.APPLY_WITH_NONE_DEFAULT_NIC) {
            L3NetworkVO l3 = Q.New(L3NetworkVO.class)
                    .eq(L3NetworkVO_.uuid, servedVm.getVmInventory().getDefaultL3NetworkUuid())
                    .find();
            if (l3 != null) {
                defaultL3 = L3NetworkInventory.valueOf(l3);
                final String defaultL3Uuid = defaultL3.getUuid();
                defaultNic = servedVm.getVmInventory().getVmNics().stream()
                        .filter(vmNic -> vmNic.getL3NetworkUuid().equals(defaultL3Uuid))
                        .findFirst()
                        .orElse(null);
            }
        }

        if (defaultL3 == null) {
            // the L3 for operation is not the default L3
            completion.success();
            return;
        }

        NetworkServiceProviderInventory provider = findProvider(defaultL3);
        if (provider == null) {
            completion.success();
            return;
        }

        UserdataBackend bkd = getUserdataBackend(provider.getType());
        if (!defaultL3.getIpVersions().contains(IPv6Constants.IPv4) && !bkd.supportsIpv6Only()) {
            // userdata depends on the ipv4 address unless backend explicitly supports IPv6-only
            completion.success();
            return;
        }

        UserdataStruct struct = new UserdataStruct();
        struct.setL3NetworkUuid(servedVm.getVmInventory().getDefaultL3NetworkUuid());
        struct.setParametersFromVmSpec(servedVm);
        struct.setUserdataList(servedVm.getUserdataList());
        if (defaultNic != null) {
            struct.getVmNics().add(defaultNic);
        }
        bkd.applyUserdata(struct, completion);
    }

    @Override
    public List<String> getGroupMembers(String sgUuid, int ipVersion) {
        List<String> members = new ArrayList<>();
        if (ipVersion != IPv6Constants.IPv4) {
            return members;
        }

        members.add(NetworkServiceConstants.METADATA_HOST_PREFIX.split("/")[0]);
        return members;
    }

    private boolean isAttachedNicOnDefaultL3(String nicUuid, VmInstanceInventory vm) {
        if (vm.getDefaultL3NetworkUuid() == null) {
            return false;
        }

        String l3NetworkUuid = Q.New(VmNicVO.class)
                .select(VmNicVO_.l3NetworkUuid)
                .eq(VmNicVO_.uuid, nicUuid)
                .eq(VmNicVO_.vmInstanceUuid, vm.getUuid())
                .findValue();

        return vm.getDefaultL3NetworkUuid().equals(l3NetworkUuid);
    }

    @Override
    public void afterAttachNic(String nicUuid, VmInstanceInventory vm, Completion completion) {
        if (!VmInstanceState.Running.toString().equals(vm.getState())) {
            completion.success();
            return;
        }

        if (vm.getDefaultL3NetworkUuid() == null || vm.getHostUuid() == null) {
            completion.success();
            return;
        }

        scheduleRefreshUserdataMetadata(vm.getUuid(), nicUuid, null,
                String.format("attaching nic[uuid:%s]", nicUuid),
                REFRESH_USERDATA_INITIAL_DELAY_SECONDS, 1);
        completion.success();
    }

    @Override
    public void afterAttachNicRollback(String nicUuid, VmInstanceInventory vmInstanceInventory, NoErrorCompletion completion) {
        completion.done();
    }

    @Override
    public void preDetachNic(VmNicInventory nic) {
    }

    @Override
    public void beforeDetachNic(VmNicInventory nic) {
    }

    @Override
    public void afterDetachNic(VmNicInventory nic) {
        if (nic == null || nic.getVmInstanceUuid() == null) {
            return;
        }

        boolean running = Q.New(VmInstanceVO.class)
                .eq(VmInstanceVO_.uuid, nic.getVmInstanceUuid())
                .eq(VmInstanceVO_.state, VmInstanceState.Running)
                .isExists();
        if (!running) {
            return;
        }

        scheduleRefreshUserdataMetadata(nic.getVmInstanceUuid(), null, nic.getUuid(),
                String.format("detaching nic[uuid:%s]", nic.getUuid()),
                REFRESH_USERDATA_INITIAL_DELAY_SECONDS, 1);
    }

    @Override
    public void failedToDetachNic(VmNicInventory nic, ErrorCode error) {
    }

    private boolean needRefreshUserdataMetadata(String attachedNicUuid, String excludedNicUuid, VmInstanceInventory vm) {
        if (!VmInstanceState.Running.toString().equals(vm.getState())) {
            return false;
        }

        if (vm.getDefaultL3NetworkUuid() == null || vm.getHostUuid() == null) {
            return false;
        }

        if (attachedNicUuid != null) {
            return !isAttachedNicOnDefaultL3(attachedNicUuid, vm);
        }

        return vm.getVmNics() != null && vm.getVmNics().stream()
                .anyMatch(nic -> vm.getDefaultL3NetworkUuid().equals(nic.getL3NetworkUuid())
                        && !Objects.equals(excludedNicUuid, nic.getUuid()));
    }

    private void scheduleRefreshUserdataMetadata(String vmUuid, String attachedNicUuid, String excludedNicUuid,
                                                 String triggerReason, long delaySeconds, int currentAttempt) {
        thdf.submitTimeoutTask(() -> thdf.chainSubmit(new ChainTask(null) {
            @Override
            public String getSyncSignature() {
                return String.format("refresh-userdata-metadata-vm-%s", vmUuid);
            }

            @Override
            public void run(SyncTaskChain chain) {
                refreshUserdataMetadataAsync(vmUuid, attachedNicUuid, excludedNicUuid, triggerReason, currentAttempt, new NoErrorCompletion(chain) {
                    @Override
                    public void done() {
                        chain.next();
                    }
                });
            }

            @Override
            public String getName() {
                return String.format("refresh-userdata-metadata-vm-%s", vmUuid);
            }
        }),
                TimeUnit.SECONDS, delaySeconds);
    }

    private void refreshUserdataMetadataAsync(String vmUuid, String attachedNicUuid, String excludedNicUuid,
                                              String triggerReason, int currentAttempt, NoErrorCompletion completion) {
        try {
            VmInstanceVO vmVO = dbf.findByUuid(vmUuid, VmInstanceVO.class);
            if (vmVO == null) {
                completion.done();
                return;
            }

            VmInstanceInventory vm = VmInstanceInventory.valueOf(vmVO);
            if (!needRefreshUserdataMetadata(attachedNicUuid, excludedNicUuid, vm)) {
                completion.done();
                return;
            }

            Class<?> lifecycleExtension = attachedNicUuid != null
                    ? VmAfterAttachNicExtensionPoint.class
                    : VmDetachNicExtensionPoint.class;
            applyUserdata(vm, excludedNicUuid, lifecycleExtension, new Completion(null) {
                @Override
                public void success() {
                    completion.done();
                }

                @Override
                public void fail(ErrorCode errorCode) {
                    retryRefreshUserdataMetadata(vmUuid, attachedNicUuid, excludedNicUuid, triggerReason, currentAttempt, errorCode, null);
                    completion.done();
                }
            });
        } catch (Throwable t) {
            if (t instanceof Error) {
                logger.warn(String.format("fatal error happened when refreshing userdata metadata after %s for vm[uuid:%s]",
                        triggerReason, vmUuid), t);
                completion.done();
                throw (Error) t;
            }

            retryRefreshUserdataMetadata(vmUuid, attachedNicUuid, excludedNicUuid, triggerReason, currentAttempt, null, t);
            completion.done();
        }
    }

    @Override
    public void refreshUserdataMetadata(String vmUuid, Completion completion) {
        VmInstanceVO vmVO = dbf.findByUuid(vmUuid, VmInstanceVO.class);
        if (vmVO == null) {
            completion.fail(errf.instantiateErrorCode(SysErrors.RESOURCE_NOT_FOUND,
                    String.format("cannot find vm[uuid:%s], it may have been deleted", vmUuid)));
            return;
        }
        if (vmVO.getState() != VmInstanceState.Running || StringUtils.isBlank(vmVO.getHostUuid())) {
            completion.fail(errf.instantiateErrorCode(SysErrors.OPERATION_ERROR,
                    String.format("cannot refresh userdata metadata for vm[uuid:%s, state:%s, hostUuid:%s], " +
                                    "only a running vm with an assigned host is supported",
                            vmUuid, vmVO.getState(), vmVO.getHostUuid())));
            return;
        }

        applyUserdata(VmInstanceInventory.valueOf(vmVO), null, null, completion);
    }

    private boolean backendHandlesExtension(UserdataBackend bkd, Class<?> extensionClass) {
        return extensionClass.isInstance(bkd)
                && pluginRgty.getExtensionList(extensionClass).contains(bkd);
    }

    private void applyUserdata(VmInstanceInventory vm, String excludedNicUuid, Class<?> lifecycleExtension, Completion completion) {
        L3NetworkVO defaultL3VO = Q.New(L3NetworkVO.class)
                .eq(L3NetworkVO_.uuid, vm.getDefaultL3NetworkUuid())
                .find();
        if (defaultL3VO == null) {
            completion.success();
            return;
        }

        L3NetworkInventory defaultL3 = L3NetworkInventory.valueOf(defaultL3VO);
        NetworkServiceProviderInventory provider = findProvider(defaultL3);
        if (provider == null) {
            completion.success();
            return;
        }

        UserdataBackend bkd = getUserdataBackend(provider.getType());
        if (lifecycleExtension != null && backendHandlesExtension(bkd, lifecycleExtension)) {
            completion.success();
            return;
        }
        if (!defaultL3.getIpVersions().contains(IPv6Constants.IPv4) && !bkd.supportsIpv6Only()) {
            completion.success();
            return;
        }

        UserdataStruct struct = new UserdataStruct();
        struct.setL3NetworkUuid(vm.getDefaultL3NetworkUuid());
        struct.setParametersFromVmInventory(vm);
        struct.setUserdataList(new UserdataBuilder().buildByVmUuid(vm.getUuid()));
        struct.setExcludedNicUuid(excludedNicUuid);

        bkd.applyUserdata(struct, completion);
    }

    private void retryRefreshUserdataMetadata(String vmUuid, String attachedNicUuid, String excludedNicUuid,
                                              String triggerReason, int currentAttempt, ErrorCode errorCode, Throwable t) {
        String reason = errorCode == null ? t.toString() : errorCode.toString();
        String warn = String.format("failed to refresh userdata metadata after %s for vm[uuid:%s], attempt %s/%s, %s",
                triggerReason, vmUuid, currentAttempt, REFRESH_USERDATA_RETRY_TIMES, reason);
        if (t == null) {
            logger.warn(warn);
        } else {
            logger.warn(warn, t);
        }

        if (currentAttempt >= REFRESH_USERDATA_RETRY_TIMES) {
            return;
        }

        scheduleRefreshUserdataMetadata(vmUuid, attachedNicUuid, excludedNicUuid, triggerReason,
                REFRESH_USERDATA_RETRY_DELAY_SECONDS, currentAttempt + 1);
    }

    @Override
    public void releaseNetworkService(final VmInstanceSpec servedVm, Map<String, Object> data, final NoErrorCompletion completion) {
        L3NetworkInventory defaultL3 = CollectionUtils.find(VmNicSpec.getL3NetworkInventoryOfSpec(servedVm.getL3Networks()),
                arg -> arg.getUuid().equals(servedVm.getVmInventory().getDefaultL3NetworkUuid()) ? arg : null);
        if (!Optional.ofNullable(servedVm.getDestHost()).isPresent()){
            completion.done();
            return;
        }
        if (defaultL3 == null) {
            // the L3 for operation is not the default L3
            completion.done();
            return;
        }

        NetworkServiceProviderInventory provider = findProvider(defaultL3);
        if (provider == null) {
            completion.done();
            return;
        }

        UserdataBackend bkd = getUserdataBackend(provider.getType());
        if (!defaultL3.getIpVersions().contains(IPv6Constants.IPv4) && !bkd.supportsIpv6Only()) {
            // userdata depends on the ipv4 address unless backend explicitly supports IPv6-only
            completion.done();
            return;
        }

        UserdataStruct struct = new UserdataStruct();
        struct.setL3NetworkUuid(servedVm.getVmInventory().getDefaultL3NetworkUuid());
        struct.setParametersFromVmSpec(servedVm);
        struct.setUserdataList(servedVm.getUserdataList());

        bkd.releaseUserdata(struct, new Completion(completion) {
            @Override
            public void success() {
                completion.done();
            }

            @Override
            public void fail(ErrorCode errorCode) {
                //TODO add GC
                logger.warn(String.format("unable to release user data for vm[uuid:%s], %s", servedVm.getVmInventory().getUuid(), errorCode));
                completion.done();
            }
        });
    }

    @Override
    public void enableNetworkService(L3NetworkVO l3VO, NetworkServiceProviderType providerType, List<String> systemTags, Completion completion) {
        enableNetworkService(l3VO, providerType, systemTags, null, completion);
    }

    @Override
    public void enableNetworkService(L3NetworkVO l3VO, NetworkServiceProviderType providerType, List<String> systemTags,
                                     NetworkOperationContext operation, Completion completion) {
        UserdataBackend bkd = providerType == null ? null : backends.get(providerType.toString());
        if (bkd == null) {
            completion.success();
            return;
        }
        bkd.enableUserdata(l3VO, systemTags, operation, completion);
    }

    @Override
    public void disableNetworkService(L3NetworkVO l3VO, NetworkServiceProviderType providerType, Completion completion) {
        disableNetworkService(l3VO, providerType, null, completion);
    }

    @Override
    public void disableNetworkService(L3NetworkVO l3VO, NetworkServiceProviderType providerType,
                                      NetworkOperationContext operation, Completion completion) {
        UserdataBackend bkd = providerType == null ? null : backends.get(providerType.toString());
        if (bkd == null) {
            completion.success();
            return;
        }
        bkd.disableUserdata(l3VO, operation, completion);
    }
}
