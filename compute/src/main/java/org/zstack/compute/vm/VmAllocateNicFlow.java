package org.zstack.compute.vm;

import org.apache.commons.lang.StringUtils;
import org.springframework.beans.factory.annotation.Autowire;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Configurable;
import org.zstack.core.Platform;
import org.zstack.core.asyncbatch.While;
import org.zstack.core.cloudbus.CloudBus;
import org.zstack.core.componentloader.PluginRegistry;
import org.zstack.core.db.DatabaseFacade;
import org.zstack.core.db.Q;
import org.zstack.core.db.SQLBatch;
import org.zstack.core.db.SQLBatchWithReturn;
import org.zstack.core.errorcode.ErrorFacade;
import org.zstack.header.core.Completion;
import org.zstack.header.core.WhileDoneCompletion;
import org.zstack.header.core.workflow.Flow;
import org.zstack.header.core.workflow.FlowRollback;
import org.zstack.header.core.workflow.FlowTrigger;
import org.zstack.header.errorcode.ErrorCode;
import org.zstack.header.errorcode.ErrorCodeList;
import org.zstack.header.errorcode.OperationFailureException;
import org.zstack.header.image.ImagePlatform;
import org.zstack.header.message.APIMessage;
import org.zstack.header.network.l3.*;
import org.zstack.header.vm.*;
import org.zstack.network.l3.IpRangeHelper;
import org.zstack.network.l3.L3NetworkManager;
import org.zstack.resourceconfig.ResourceConfig;
import org.zstack.resourceconfig.ResourceConfigFacade;
import org.zstack.utils.CollectionUtils;
import org.zstack.utils.ExceptionDSL;
import org.zstack.utils.Utils;
import org.zstack.utils.logging.CLogger;
import org.zstack.utils.network.IPv6NetworkUtils;
import org.zstack.utils.network.NicIpAddressInfo;
import org.zstack.utils.network.IPv6Constants;
import org.zstack.utils.network.NetworkUtils;

import java.sql.SQLIntegrityConstraintViolationException;
import java.util.*;
import java.util.stream.Collectors;

import static org.zstack.core.Platform.argerr;
import static org.zstack.core.Platform.operr;
import static org.zstack.core.progress.ProgressReportService.taskProgress;
import static org.zstack.utils.clouderrorcode.CloudOperationsErrorCode.*;

@Configurable(preConstruction = true, autowire = Autowire.BY_TYPE)
public class VmAllocateNicFlow implements Flow {
    private static final CLogger logger = Utils.getLogger(VmAllocateNicFlow.class);
    @Autowired
    protected DatabaseFacade dbf;
    @Autowired
    protected CloudBus bus;
    @Autowired
    protected ErrorFacade errf;
    @Autowired
    protected L3NetworkManager l3nm;
    @Autowired
    private VmNicManager nicManager;
    @Autowired
    protected VmInstanceManager vmMgr;
    @Autowired
    protected PluginRegistry pluginRgty;
    @Autowired
    protected org.zstack.header.vm.devices.VmInstanceDeviceManager vidm;

    @Autowired
    protected ResourceConfigFacade rcf;

    @Override
    public void run(final FlowTrigger trigger, final Map data) {
        taskProgress("create nics");

        final VmInstanceSpec spec = (VmInstanceSpec) data.get(VmInstanceConstant.Params.VmInstanceSpec.toString());
        List<VmNicSpec> l3Networks = spec.getL3Networks();
        for (VmNicSpec l3Network : l3Networks) {
            for (VmPreAttachL3NetworkExtensionPoint ext : pluginRgty.getExtensionList(VmPreAttachL3NetworkExtensionPoint.class)) {
                for (L3NetworkInventory l3Inv : l3Network.getL3Invs()) {
                    ext.vmPreAttachL3Network(spec.getVmInventory(), l3Inv);
                }
            }
        }
        final Map<String, NicIpAddressInfo> nicNetworkInfoMap =
                Optional.ofNullable(data.get(VmInstanceConstant.Params.VmAllocateNicFlow_nicNetworkInfo.toString()))
                .map(obj -> (Map<String, NicIpAddressInfo>) obj)
                .orElse(new StaticIpOperator().getNicNetworkInfoByVmUuid(spec.getVmInventory().getUuid()));

        final List<String> disableL3Networks = new ArrayList<>();
        if (spec.getDisableL3Networks() != null && !spec.getDisableL3Networks().isEmpty()) {
            disableL3Networks.addAll(spec.getDisableL3Networks());
        }

        // it's unlikely a vm having more than 512 nics
        final BitSet deviceIdBitmap = new BitSet(512);
        for (VmNicInventory nic : spec.getVmInventory().getVmNics()) {
            deviceIdBitmap.set(nic.getDeviceId());
        }

        List<VmNicInventory> nics = new ArrayList<>();
        data.put(VmInstanceConstant.Params.VmAllocateNicFlow_nics.toString(), nics);
        List<ErrorCode> errs = new ArrayList<>();
        List<String> vmSystemTags = spec.getMessage() instanceof APIMessage ? ((APIMessage) spec.getMessage()).getSystemTags() : null;

        new While<>(VmNicSpec.getFirstL3NetworkInventoryOfSpec(spec.getL3Networks())).each((nicSpec, wcomp) -> {
            L3NetworkInventory nw = nicSpec.getL3Invs().get(0);
            int deviceId = deviceIdBitmap.nextClearBit(0);
            deviceIdBitmap.set(deviceId);
            MacOperator mo = new MacOperator();
            final String customMac = mo.getMac(spec.getVmInventory().getUuid(), nw.getUuid());
            final String mac = allocateMac(customMac, deviceId);
            CustomNicOperator nicOperator = new CustomNicOperator(spec.getVmInventory().getUuid(),nw.getUuid());
            final String customNicUuid = nicOperator.getCustomNicId();

            // choose vnic factory based on enableSRIOV system tag & enableVhostUser globalConfig
            VmNicType type = nicManager.getVmNicType(spec.getVmInventory().getUuid(), nw, vmSystemTags);
            if (type == null) {
                errs.add(Platform.operr(ORG_ZSTACK_COMPUTE_VM_10068, "there is no available nicType on L3 network [%s]", nw.getUuid()));
                wcomp.allDone();
                return;
            }
            VmInstanceNicFactory vnicFactory = vmMgr.getVmInstanceNicFactory(type);

            ErrorCode qosError = validateVmNicQos(nw.getUuid(), nicSpec);
            if (qosError != null) {
                errs.add(qosError);
                wcomp.allDone();
                return;
            }

            VmNicInventory nic;
            try {
                nic = buildNicInventory(spec, nicSpec, nw, mac, customNicUuid, deviceId, disableL3Networks);
                nic.setType(type.toString());
                if (type.getDriverModel() == VmNicDriverModel.Passthrough && StringUtils.isEmpty(nicSpec.getNicDriverType())) {
                    nic.setDriverType(null);
                }
                nicManager.validateNicDriver(nic, spec.getVmInventory(), !StringUtils.isEmpty(nicSpec.getNicDriverType()));
            } catch (OperationFailureException e) {
                errs.add(e.getErrorCode());
                wcomp.allDone();
                return;
            }
            int tries = VmMacAddressSchemaType.Ip.name().equals(VmGlobalProperty.vmMacAddressSchema) ? 5 : 1;
            while (mo.checkDuplicateMac(nic.getHypervisorType(), nic.getL3NetworkUuid(), nic.getMac())) {
                if (customMac != null || --tries == 0) {
                    errs.add(operr(ORG_ZSTACK_COMPUTE_VM_10069, "Duplicate mac address [%s]", nic.getMac()));
                    wcomp.allDone();
                    return;
                }
                nic.setMac(allocateMac(customMac, deviceId));
            }

            // Persist VmNicVO first so that ResourceVO entry exists before extensions
            // (e.g. SDN controllers) attempt to create SystemTags referencing the NIC UUID.
            VmNicVO nicVO;
            try {
                nicVO = new SQLBatchWithReturn<VmNicVO>() {
                    @Override
                    protected VmNicVO scripts() {
                        VmInstanceVO vmVO = dbf.getEntityManager().find(VmInstanceVO.class,
                                spec.getVmInventory().getUuid());
                        VmInstanceInventory current = VmInstanceInventory.valueOf(vmVO);
                        if (StringUtils.isEmpty(nicSpec.getNicDriverType()) && type.getDriverModel() != VmNicDriverModel.Passthrough) {
                            nic.setDriverType(nicManager.getDefaultNicDriver(current, VmSystemTags.VIRTIO.hasTag(vmVO.getUuid())));
                        }
                        nicManager.validateNicDriver(nic, current, !StringUtils.isEmpty(nicSpec.getNicDriverType()));
                        return vnicFactory.createVmNic(nic, spec);
                    }
                }.execute();
            } catch (org.zstack.header.core.workflow.FlowException e) {
                errs.add(e.getErrorCode());
                wcomp.allDone();
                return;
            } catch (OperationFailureException e) {
                errs.add(e.getErrorCode());
                wcomp.allDone();
                return;
            }

            callBeforeAllocateVmNicExtensions(nic, spec, new Completion(wcomp) {
                @Override
                public void success() {
                    try {
                        new SQLBatch() {
                            @Override
                            protected void scripts() {
                                persistStaticIpIfNeeded(nic, nicVO, nw, nicNetworkInfoMap, spec);
                                VmNicVO updated = dbf.updateAndRefresh(nicVO);
                                addVmNicConfig(updated, spec, nicSpec);
                            }
                        }.execute();
                    } catch (OperationFailureException e) {
                        fail(e.getErrorCode());
                        return;
                    } catch (RuntimeException e) {
                        if (ExceptionDSL.isCausedBy(e, SQLIntegrityConstraintViolationException.class)) {
                            fail(argerr(ORG_ZSTACK_COMPUTE_VM_10360,
                                    "static IP on L3 network[uuid:%s] has already been allocated", nw.getUuid()));
                            return;
                        }
                        fail(errf.throwableToInternalError(e));
                        return;
                    }
                    nics.add(nic);
                    if (customMac != null) {
                        mo.deleteCustomMacSystemTag(spec.getVmInventory().getUuid(), nw.getUuid(), customMac);
                    }
                    wcomp.done();
                }

                @Override
                public void fail(ErrorCode errorCode) {
                    try {
                        dbf.removeByPrimaryKey(nicVO.getUuid(), VmNicVO.class);
                        spec.getDestNics().removeIf(inv -> nicVO.getUuid().equals(inv.getUuid()));
                    } catch (Throwable t) {
                        logger.warn(String.format("failed to remove VmNicVO[uuid:%s] after before allocate extension failure",
                                nicVO.getUuid()), t);
                    }
                    errs.add(errorCode);
                    wcomp.allDone();
                }
            });

        }).run(new WhileDoneCompletion(trigger) {
            @Override
            public void done(ErrorCodeList errorCodeList) {
                if (errs.size() > 0) {
                    trigger.fail(errs.get(0));
                } else if (errorCodeList != null && !errorCodeList.getCauses().isEmpty()) {
                    trigger.fail(errorCodeList.getCauses().get(0));
                } else {
                    trigger.next();
                }
            }
        });
    }

    private String allocateMac(String customMac, int deviceId) {
        if (customMac != null) {
            return customMac.toLowerCase();
        }
        return MacOperator.generateMacWithDeviceId((short) deviceId);
    }

    private VmNicInventory buildNicInventory(VmInstanceSpec spec, VmNicSpec nicSpec,
                                              L3NetworkInventory nw, String mac, String customNicUuid,
                                              int deviceId, List<String> disableL3Networks) {
        VmNicInventory nic = new VmNicInventory();
        nic.setUuid(customNicUuid != null ? customNicUuid : Platform.getUuid());
        /* the first ip is ipv4 address for dual stack nic */
        nic.setVmInstanceUuid(spec.getVmInventory().getUuid());
        nic.setL3NetworkUuid(nw.getUuid());
        nic.setMac(mac);
        nic.setHypervisorType(spec.getDestHost() == null ?
                spec.getVmInventory().getHypervisorType() : spec.getDestHost().getHypervisorType());

        if (!StringUtils.isEmpty(nicSpec.getNicDriverType())) {
            nic.setDriverType(nicSpec.getNicDriverType());
        } else {
            boolean vmImageHasVirtio = VmSystemTags.VIRTIO.hasTag(spec.getVmInventory().getUuid());
            nicManager.setNicDriverType(nic, vmImageHasVirtio,
                    ImagePlatform.valueOf(spec.getVmInventory().getPlatform()).isParaVirtualization(),
                    spec.getVmInventory());
        }

        nic.setDeviceId(deviceId);
        nic.setInternalName(VmNicVO.generateNicInternalName(spec.getVmInventory().getInternalId(), nic.getDeviceId()));
        nic.setState(disableL3Networks.contains(nic.getL3NetworkUuid()) ? VmNicState.disable.toString() : VmNicState.enable.toString());
        return nic;
    }

    private void persistStaticIpIfNeeded(VmNicInventory nic, VmNicVO nicVO,
                                          L3NetworkInventory nw, Map<String, NicIpAddressInfo> nicNetworkInfoMap,
                                          VmInstanceSpec spec) {
        if (nw.enableIpAddressAllocation() || nicNetworkInfoMap == null
                || !nicNetworkInfoMap.containsKey(nw.getUuid())
                || !spec.getVmInventory().getType().equals(VmInstanceConstant.USER_VM_TYPE)) {
            return;
        }

        NicIpAddressInfo nicIpAddressInfo = nicNetworkInfoMap.get(nic.getL3NetworkUuid());
        if (!nicIpAddressInfo.ipv6Address.isEmpty()) {
            String canonicalIp6 = IpRangeHelper.toCanonicalIp(nicIpAddressInfo.ipv6Address);
            if (Q.New(UsedIpVO.class)
                    .eq(UsedIpVO_.l3NetworkUuid, nic.getL3NetworkUuid())
                    .eq(UsedIpVO_.ip, canonicalIp6)
                    .isExists()) {
                throw new OperationFailureException(argerr(ORG_ZSTACK_COMPUTE_VM_10361,
                        "IPv6 address[%s] has already been allocated on L3 network[uuid:%s]",
                        canonicalIp6, nic.getL3NetworkUuid()));
            }
            UsedIpVO vo = new UsedIpVO();
            vo.setUuid(IpRangeHelper.makeDeterministicUsedIpUuid(nic.getL3NetworkUuid(), canonicalIp6));
            vo.setIp(canonicalIp6);
            vo.setNetmask(IPv6NetworkUtils.getFormalNetmaskOfNetworkCidr(nicIpAddressInfo.ipv6Address + "/" + nicIpAddressInfo.ipv6Prefix));
            vo.setGateway(nicIpAddressInfo.ipv6Gateway.isEmpty() ? "" : IPv6NetworkUtils.getIpv6AddressCanonicalString(nicIpAddressInfo.ipv6Gateway));
            vo.setIpVersion(IPv6Constants.IPv6);
            vo.setVmNicUuid(nic.getUuid());
            vo.setL3NetworkUuid(nic.getL3NetworkUuid());
            vo.setIpInBinary(NetworkUtils.ipStringToBytes(vo.getIp()));
            vo.setIpRangeUuid(new StaticIpOperator().getIpRangeUuid(nic.getL3NetworkUuid(), vo.getIp()));
            nic.setUsedIpUuid(vo.getUuid());
            nicVO.setUsedIpUuid(vo.getUuid());
            nicVO.setIp(vo.getIp());
            nicVO.setNetmask(vo.getNetmask());
            nicVO.setGateway(vo.getGateway());
            dbf.persist(vo);
        }
        if (!nicIpAddressInfo.ipv4Address.isEmpty()) {
            String canonicalIp4 = IpRangeHelper.toCanonicalIp(nicIpAddressInfo.ipv4Address);
            if (Q.New(UsedIpVO.class)
                    .eq(UsedIpVO_.l3NetworkUuid, nic.getL3NetworkUuid())
                    .eq(UsedIpVO_.ip, canonicalIp4)
                    .isExists()) {
                throw new OperationFailureException(argerr(ORG_ZSTACK_COMPUTE_VM_10362,
                        "IPv4 address[%s] has already been allocated on L3 network[uuid:%s]",
                        canonicalIp4, nic.getL3NetworkUuid()));
            }
            UsedIpVO vo = new UsedIpVO();
            vo.setUuid(IpRangeHelper.makeDeterministicUsedIpUuid(nic.getL3NetworkUuid(), canonicalIp4));
            vo.setIp(canonicalIp4);
            vo.setGateway(nicIpAddressInfo.ipv4Gateway);
            vo.setNetmask(nicIpAddressInfo.ipv4Netmask);
            vo.setIpVersion(IPv6Constants.IPv4);
            vo.setVmNicUuid(nic.getUuid());
            vo.setL3NetworkUuid(nic.getL3NetworkUuid());
            vo.setIpInLong(NetworkUtils.ipv4StringToLong(vo.getIp()));
            vo.setIpInBinary(NetworkUtils.ipStringToBytes(vo.getIp()));
            vo.setIpRangeUuid(new StaticIpOperator().getIpRangeUuid(nic.getL3NetworkUuid(), vo.getIp()));
            nic.setUsedIpUuid(vo.getUuid());
            nicVO.setUsedIpUuid(vo.getUuid());
            nicVO.setIp(vo.getIp());
            nicVO.setNetmask(vo.getNetmask());
            nicVO.setGateway(vo.getGateway());
            dbf.persist(vo);
        }
    }

    private void addVmNicConfig(VmNicVO vmNicVO, VmInstanceSpec vmSpec, VmNicSpec nicSpec) {
        if (nicSpec == null) {
            return;
        }

        List<VmNicParam> vmNicParms = nicSpec.getVmNicParams();
        if (CollectionUtils.isEmpty(vmNicParms)) {
            return;
        }

        VmNicParam vmNicParm = vmNicParms.get(0);

        // add vmnic bandwidth systemtag
        if (vmNicParm.getInboundBandwidth() != null || vmNicParm.getOutboundBandwidth() != null) {
            VmNicQosConfigBackend backend = vmMgr.getVmNicQosConfigBackend(vmSpec.getVmInventory().getType());
            backend.addNicQos(vmSpec.getVmInventory().getUuid(), vmNicVO.getUuid(), vmNicParm.getInboundBandwidth(), vmNicParm.getOutboundBandwidth());
        }

        //add vmnic multiqueue config
        if (vmNicParm.getMultiQueueNum() != null) {
            ResourceConfig multiQueues = rcf.getResourceConfig(VmGlobalConfig.VM_NIC_MULTIQUEUE_NUM.getIdentity());
            Integer queues = vmNicParm.getMultiQueueNum();
            multiQueues.updateValue(vmNicVO.getUuid(), queues.toString());
        }
    }

    private ErrorCode validateVmNicQos(String l3NetworkUuid, VmNicSpec nicSpec) {
        if (CollectionUtils.isEmpty(nicSpec.getVmNicParams())) {
            return null;
        }
        VmNicParam param = nicSpec.getVmNicParams().get(0);
        if (param.getInboundBandwidth() == null && param.getOutboundBandwidth() == null) {
            return null;
        }
        for (VmNicQosConfigExtensionPoint extension :
                pluginRgty.getExtensionList(VmNicQosConfigExtensionPoint.class)) {
            ErrorCode error = extension.validateVmNicQos(l3NetworkUuid);
            if (error != null) {
                return error;
            }
        }
        return null;
    }

    private void callBeforeAllocateVmNicExtensions(VmNicInventory nic, VmInstanceSpec spec, Completion completion) {
        List<BeforeAllocateVmNicExtensionPoint> exts = pluginRgty.getExtensionList(BeforeAllocateVmNicExtensionPoint.class);
        if (exts.isEmpty()) {
            completion.success();
            return;
        }

        new While<>(exts).each((ext, wcomp) -> {
            ext.beforeAllocateVmNic(nic, spec, new Completion(wcomp) {
                @Override
                public void success() {
                    wcomp.done();
                }

                @Override
                public void fail(ErrorCode errorCode) {
                    wcomp.addError(errorCode);
                    wcomp.allDone();
                }
            });
        }).run(new WhileDoneCompletion(completion) {
            @Override
            public void done(ErrorCodeList errorCodeList) {
                if (errorCodeList.getCauses().isEmpty()) {
                    completion.success();
                } else {
                    completion.fail(errorCodeList.getCauses().get(0));
                }
            }
        });
    }

    @Override
    public void rollback(final FlowRollback chain, Map data) {
        final VmInstanceSpec spec = (VmInstanceSpec) data.get(VmInstanceConstant.Params.VmInstanceSpec.toString());
        final List<VmNicInventory> destNics = spec.getDestNics();
        if (destNics == null || destNics.isEmpty()) {
            chain.rollback();
            return;
        }
        logger.debug(String.format("%s nic need for delete", destNics.size()));
        for (VmNicInventory vmNic : destNics) {
            for (VmDetachNicExtensionPoint ext : pluginRgty.getExtensionList(VmDetachNicExtensionPoint.class)) {
                ext.afterDetachNic(vmNic);
            }

            VmNicType type = VmNicType.valueOf(vmNic.getType());
            VmInstanceNicFactory vnicFactory = vmMgr.getVmInstanceNicFactory(type);
            vnicFactory.releaseVmNic(vmNic);
            vidm.deleteVmDeviceAddress(vmNic.getUuid());
            vidm.deleteVmDeviceAddress(VmNicHelper.getVfSecondaryDeviceUuid(vmNic.getUuid()));
        }
        dbf.removeByPrimaryKeys(destNics.stream().map(VmNicInventory::getUuid).collect(Collectors.toList()), VmNicVO.class);

        chain.rollback();
    }
}
