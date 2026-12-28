package org.zstack.compute.vm;

import org.springframework.beans.factory.annotation.Autowire;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Configurable;
import org.zstack.core.Platform;
import org.zstack.core.asyncbatch.While;
import org.zstack.core.cloudbus.CloudBus;
import org.zstack.core.cloudbus.CloudBusCallBack;
import org.zstack.core.cloudbus.CloudBusListCallBack;
import org.zstack.core.db.DatabaseFacade;
import org.zstack.core.db.Q;
import org.zstack.core.errorcode.ErrorFacade;
import org.zstack.header.core.WhileDoneCompletion;
import org.zstack.header.core.workflow.Flow;
import org.zstack.header.core.workflow.FlowRollback;
import org.zstack.header.core.workflow.FlowTrigger;
import org.zstack.header.errorcode.ErrorCode;
import org.zstack.header.errorcode.ErrorCodeList;
import org.zstack.header.errorcode.OperationFailureException;
import org.zstack.header.message.MessageReply;
import org.zstack.header.network.l3.*;
import org.zstack.header.vm.*;
import org.zstack.network.l3.L3NetworkManager;
import org.zstack.utils.Utils;
import org.zstack.utils.logging.CLogger;
import org.zstack.utils.network.IPv6Constants;

import java.util.*;
import java.util.stream.Collectors;

import static org.zstack.core.Platform.operr;
import static org.zstack.core.progress.ProgressReportService.taskProgress;
import static org.zstack.utils.clouderrorcode.CloudOperationsErrorCode.*;

@Configurable(preConstruction = true, autowire = Autowire.BY_TYPE)
public class VmAllocateNicIpFlow implements Flow {
    private static final CLogger logger = Utils.getLogger(VmAllocateNicIpFlow.class);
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

    static final class NicAllocation {
        final String nicUuid;
        final L3NetworkInventory network;

        NicAllocation(VmNicInventory nic, L3NetworkInventory network) {
            this.nicUuid = nic.getUuid();
            this.network = network;
        }
    }

    static List<NicAllocation> bindNics(List<VmNicInventory> nics, List<VmNicSpec> specs) {
        // VmAllocateNicFlow creates one NIC per non-empty spec, in While.each order.
        // Pair before filtering so a skipped NIC cannot shift another NIC on the same L3.
        List<VmNicSpec> firstL3s = VmNicSpec.getFirstL3NetworkInventoryOfSpec(specs);
        if (nics.size() != firstL3s.size()) {
            throw new IllegalStateException("Allocated NIC count does not match the NIC specifications");
        }
        List<NicAllocation> allocations = new ArrayList<>(nics.size());
        for (int i = 0; i < firstL3s.size(); i++) {
            VmNicInventory nic = nics.get(i);
            L3NetworkInventory network = firstL3s.get(i).getL3Invs().get(0);
            if (!Objects.equals(nic.getL3NetworkUuid(), network.getUuid())) {
                throw new IllegalStateException("L3 network does not match allocated NIC " + nic.getUuid());
            }
            allocations.add(new NicAllocation(nic, network));
        }
        return allocations;
    }

    @Override
    public void run(final FlowTrigger trigger, final Map data) {
        taskProgress("allocate nics ip");

        final VmInstanceSpec spec = (VmInstanceSpec) data.get(VmInstanceConstant.Params.VmInstanceSpec.toString());
        final List<VmNicInventory> nics = (List<VmNicInventory>) data.get(VmInstanceConstant.Params.VmAllocateNicFlow_nics.toString());
        Boolean allowDuplicatedAddress = (Boolean) data.get(VmInstanceConstant.Params.VmAllocateNicFlow_allowDuplicatedAddress.toString());
        Map<String, List<String>> vmStaticIps = new StaticIpOperator().getStaticIpbyVmUuid(spec.getVmInventory().getUuid());
        List<ErrorCode> errs = new ArrayList<>();
        Set<UsedIpVO> ipVOS = new HashSet<>();
        List<VmNicVO> nicsWithIp = new ArrayList<>();
        List<UsedIpInventory> ips = new ArrayList<>();
        data.put(VmInstanceConstant.Params.VmAllocateNicFlow_nics.toString(), nicsWithIp);
        data.put(VmInstanceConstant.Params.VmAllocateNicFlow_ips.toString(), ips);

        if (spec.isSkipIpAllocation()) {
            trigger.next();
            return;
        }
        List<NicAllocation> allocations;
        try {
            allocations = bindNics(nics, spec.getL3Networks());
        } catch (IllegalStateException e) {
            trigger.fail(errf.throwableToInternalError(e));
            return;
        }
        List<NicAllocation> toAllocate = allocations
                .stream()
                .filter(v -> {
                    if (v.network.enableIpAddressAllocation()) {
                        return true;
                    }

                    /* if dhcp is disabled, will not allocate ip address for user vm
                     *  allocated ip to appliance vm based on following conditions */
                    if (spec.getVmInventory().getType().equals(VmInstanceConstant.USER_VM_TYPE)) {
                        return false;
                    } else {
                        L3NetworkInventory nw = v.network;
                        VmNicVO nic = dbf.findByUuid(v.nicUuid, VmNicVO.class);

                        /* if there is no ip range, or created ip in VmAllocateNicFlow from systemTags  */
                        if (!nic.getUsedIps().isEmpty() || nw.getIpRanges().isEmpty()) {
                            return false;
                        } else {
                            return true;
                        }
                    }
                })
                .peek(v -> {
                    if (!Q.New(NormalIpRangeVO.class)
                            .eq(NormalIpRangeVO_.l3NetworkUuid, v.network.getUuid())
                            .isExists()) {
                        throw new OperationFailureException(Platform.operr(ORG_ZSTACK_COMPUTE_VM_10079, "there is no available ipRange on L3 network [%s]", v.network.getUuid()));
                    }
                })
                .collect(Collectors.toList());

        new While<>(toAllocate).each((allocation, wcomp) -> {
            L3NetworkInventory nw = allocation.network;
            VmNicVO nic = dbf.findByUuid(allocation.nicUuid, VmNicVO.class);
            List<Integer> ipVersions = nw.getIpVersions();
            Map<Integer, String> nicStaticIpMap = new StaticIpOperator().getNicStaticIpMap(vmStaticIps.get(nw.getUuid()));
            List<AllocateIpMsg> msgs = new ArrayList<>();
            for (int ipversion : ipVersions) {
                AllocateIpMsg msg = new AllocateIpMsg();
                msg.setL3NetworkUuid(nw.getUuid());
                msg.setAllocateStrategy(spec.getIpAllocatorStrategy());
                String staticIp = nicStaticIpMap.get(ipversion);
                if (staticIp != null) {
                    msg.setRequiredIp(staticIp);
                } else {
                    if (ipversion == IPv6Constants.IPv6) {
                        l3nm.updateIpAllocationMsg(msg, nic.getMac());
                    }
                }
                if (allowDuplicatedAddress != null) {
                    msg.setDuplicatedIpAllowed(allowDuplicatedAddress);
                }
                msg.setIpVersion(ipversion);
                bus.makeTargetServiceIdByResourceUuid(msg, L3NetworkConstant.SERVICE_ID, nw.getUuid());
                msgs.add(msg);
            }
            List<ErrorCode> ipErrs = new ArrayList<>();
            List<UsedIpInventory> nicIps = new ArrayList<>();
            new While<>(msgs).each((msg, wcompl) -> {
                bus.send(msg, new CloudBusCallBack(wcompl) {
                    @Override
                    public void run(MessageReply reply) {
                        if (reply.isSuccess()) {
                            AllocateIpReply areply = reply.castReply();
                            ips.add(areply.getIpInventory());
                            nicIps.add(areply.getIpInventory());
                            wcompl.done();
                        } else {
                            ipErrs.add(reply.getError());
                            wcompl.allDone();
                        }
                    }
                });
            }).run(new WhileDoneCompletion(wcomp) {
                @Override
                public void done(ErrorCodeList errorCodeList) {
                    if (ipErrs.size() > 0) {
                        errs.add(ipErrs.get(0));
                        wcomp.allDone();
                    } else {
                        List<UsedIpInventory> sortedNicsIps = nicIps.stream()
                                .sorted(Comparator.comparingInt(UsedIpInventory::getIpVersion))
                                .collect(Collectors.toList());
                        UsedIpInventory ip = sortedNicsIps.get(0);
                        nic.setIp(ip.getIp());
                        nic.setIpVersion(ip.getIpVersion());
                        nic.setUsedIpUuid(ip.getUuid());
                        nic.setNetmask(ip.getNetmask());
                        nic.setGateway(ip.getGateway());
                        for (UsedIpInventory usedIp : sortedNicsIps) {
                            /* update usedIpVo */
                            UsedIpVO ipVO = Q.New(UsedIpVO.class).eq(UsedIpVO_.uuid, usedIp.getUuid()).find();
                            ipVO.setVmNicUuid(nic.getUuid());
                            ipVOS.add(ipVO);
                            nic.getUsedIps().add(ipVO);
                        }
                        nicsWithIp.add(nic);
                        spec.getDestNics().removeIf(inv -> nic.getUuid().equals(inv.getUuid()));
                        spec.getDestNics().add(VmNicInventory.valueOf(nic));
                        wcomp.done();
                    }
                }
            });
        }).run(new WhileDoneCompletion(trigger) {
            @Override
            public void done(ErrorCodeList errorCodeList) {
                if (errs.size() > 0) {
                    trigger.fail(errs.get(0));
                } else {
                    dbf.updateCollection(nicsWithIp);
                    dbf.updateCollection(ipVOS);
                    trigger.next();
                }
            }
        });
    }

    @Override
    public void rollback(final FlowRollback chain, Map data) {
        List<UsedIpInventory> ips = (List<UsedIpInventory>) data.get(VmInstanceConstant.Params.VmAllocateNicFlow_ips.toString());
        List<ReturnIpMsg> msgs = new ArrayList<>();
        for (UsedIpInventory ip : ips) {
            ReturnIpMsg msg = new ReturnIpMsg();
            msg.setL3NetworkUuid(ip.getL3NetworkUuid());
            msg.setUsedIpUuid(ip.getUuid());
            bus.makeTargetServiceIdByResourceUuid(msg, L3NetworkConstant.SERVICE_ID, ip.getL3NetworkUuid());
            msgs.add(msg);
        }
        if (msgs.isEmpty()) {
            chain.rollback();
            return;
        }
        bus.send(msgs, 1, new CloudBusListCallBack(chain) {
            @Override
            public void run(List<MessageReply> replies) {
                chain.rollback();
            }
        });
    }
}
