package org.zstack.network.service.flat;

import org.apache.commons.lang.StringUtils;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.transaction.annotation.Transactional;
import org.zstack.compute.vm.UserdataBuilder;
import org.zstack.compute.vm.VmSystemTags;
import org.zstack.core.asyncbatch.While;
import org.zstack.core.cloudbus.CloudBus;
import org.zstack.core.cloudbus.CloudBusCallBack;
import org.zstack.core.componentloader.PluginRegistry;
import org.zstack.core.db.DatabaseFacade;
import org.zstack.core.db.Q;
import org.zstack.core.db.SQL;
import org.zstack.core.gc.GC;
import org.zstack.core.gc.GCCompletion;
import org.zstack.core.gc.TimeBasedGarbageCollector;
import org.zstack.core.timeout.ApiTimeoutManager;
import org.zstack.core.upgrade.GrayVersion;
import org.zstack.core.workflow.FlowChainBuilder;
import org.zstack.core.workflow.ShareFlow;
import org.zstack.header.core.Completion;
import org.zstack.header.core.ReturnValueCompletion;
import org.zstack.header.core.WhileDoneCompletion;
import org.zstack.header.core.workflow.*;
import org.zstack.header.errorcode.ErrorCode;
import org.zstack.header.errorcode.ErrorCodeList;
import org.zstack.header.host.HostConstant;
import org.zstack.header.host.HostStatus;
import org.zstack.header.host.HostVO;
import org.zstack.header.host.HostVO_;
import org.zstack.header.message.MessageReply;
import org.zstack.header.network.l2.L2NetworkInventory;
import org.zstack.header.network.l2.L2NetworkUpdateExtensionPoint;
import org.zstack.header.network.l3.*;
import org.zstack.header.network.service.*;
import org.zstack.header.tag.UserTagVO;
import org.zstack.header.tag.UserTagVO_;
import org.zstack.header.vm.*;
import org.zstack.header.zone.ZoneVO;
import org.zstack.kvm.*;
import org.zstack.kvm.KVMAgentCommands.AgentResponse;
import org.zstack.network.l2.L2NetworkHostHelper;
import org.zstack.network.service.NetworkProviderFinder;
import org.zstack.network.service.NetworkServiceFilter;
import org.zstack.network.service.NetworkServiceManager;
import org.zstack.network.service.userdata.*;
import org.zstack.utils.CollectionUtils;
import org.zstack.utils.Utils;
import org.zstack.utils.function.Function;
import org.zstack.utils.logging.CLogger;
import org.zstack.utils.network.IPv6Constants;

import javax.persistence.Tuple;
import javax.persistence.TypedQuery;
import java.util.*;
import java.util.concurrent.Callable;
import java.util.concurrent.TimeUnit;
import java.util.stream.Collectors;

import static org.zstack.core.Platform.operr;
import static org.zstack.utils.clouderrorcode.CloudOperationsErrorCode.*;

/**
 * Created by frank on 10/13/2015.
 */
public class FlatUserdataBackend implements UserdataBackend, KVMHostConnectExtensionPoint,
        L3NetworkDeleteExtensionPoint, L2NetworkUpdateExtensionPoint, VmInstanceMigrateExtensionPoint {
    private static final CLogger logger = Utils.getLogger(FlatUserdataBackend.class);

    @Autowired
    private CloudBus bus;
    @Autowired
    private DatabaseFacade dbf;
    @Autowired
    private ApiTimeoutManager timeoutMgr;
    @Autowired
    private FlatDhcpBackend dhcpBackend;
    @Autowired
    private PluginRegistry pluginRgty;
    @Autowired
    private NetworkServiceManager nsMgr;

    public static final String APPLY_USER_DATA = "/flatnetworkprovider/userdata/apply";
    public static final String BATCH_APPLY_USER_DATA = "/flatnetworkprovider/userdata/batchapply";
    public static final String RELEASE_USER_DATA = "/flatnetworkprovider/userdata/release";
    public static final String CLEANUP_USER_DATA = "/flatnetworkprovider/userdata/cleanup";

    private String getVmNicMacAddressByVmInstanceUuid(String vmInstanceUuid) {
        String sql = "SELECT nic.mac " +
                "FROM VmInstanceVO vm " +
                "JOIN VmNicVO nic ON vm.uuid = nic.vmInstanceUuid " +
                "WHERE vm.uuid = :vmInstanceUuid " +
                "AND nic.l3NetworkUuid = vm.defaultL3NetworkUuid";

        TypedQuery<String> q = dbf.getEntityManager().createQuery(sql, String.class);
        q.setParameter("vmInstanceUuid", vmInstanceUuid);

        List<String> resultList = q.getResultList();
        if (resultList.isEmpty()) {
            return null;
        }
        return resultList.get(0);
    }


    private String getZoneNameByVmInstanceUuid(String vmInstanceUuid) {
        VmInstanceVO vmInstance = dbf.findByUuid(vmInstanceUuid, VmInstanceVO.class);
        if (vmInstance == null || vmInstance.getZoneUuid() == null) {
            return null;
        }

        String zoneId = vmInstance.getZoneUuid();

        ZoneVO zone = dbf.findByUuid(zoneId, ZoneVO.class);
        if (zone == null) {
            return null;
        }

        return zone.getName();
    }

    private String getDnsServersIpFromVm(String vmInstanceUuid) {
        String sql = "SELECT dns.dns FROM VmInstanceVO AS v " +
                "JOIN L3NetworkDnsVO AS dns ON v.defaultL3NetworkUuid = dns.l3NetworkUuid " +
                "WHERE v.uuid = :vmInstanceUuid";

        TypedQuery<String> query = dbf.getEntityManager().createQuery(sql, String.class);
        query.setParameter("vmInstanceUuid", vmInstanceUuid);
        List<String> dnsServers = query.getResultList();
        if (dnsServers.isEmpty()) {
            return null;
        }

        StringBuilder dnsIpListBuilder = new StringBuilder();
        for (String dnsIp : dnsServers) {
            dnsIpListBuilder.append(dnsIp).append("\n");
        }
        // Delete the last extra newline character, if it exists.
        if (dnsIpListBuilder.length() > 0) {
            dnsIpListBuilder.setLength(dnsIpListBuilder.length() - 1);
        }

        return dnsIpListBuilder.toString();
    }

    private String getVpcIdByVmInstanceUuid(String vmInstanceUuid) {
        String sql = "SELECT DISTINCT vm.uuid " +
                "FROM VmInstanceVO vm " +
                "JOIN VmNicVO nic ON vm.uuid = nic.vmInstanceUuid " +
                "WHERE vm.type = 'ApplianceVm' " +
                "AND nic.l3NetworkUuid IN (" +
                "    SELECT v.defaultL3NetworkUuid " +
                "    FROM VmInstanceVO v " +
                "    WHERE v.uuid = :vmInstanceUuid" +
                ")";

        TypedQuery<String> query = dbf.getEntityManager().createQuery(sql, String.class);
        query.setParameter("vmInstanceUuid", vmInstanceUuid);

        List<String> results = query.getResultList();
        if (results.isEmpty()) {
            return null;
        }

        return results.get(0);
    }

    private boolean isNetworkInterfacesMetadataEnabled(String vmInstanceUuid) {
        return Q.New(UserTagVO.class)
                .eq(UserTagVO_.resourceUuid, vmInstanceUuid)
                .eq(UserTagVO_.resourceType, VmInstanceVO.class.getSimpleName())
                .eq(UserTagVO_.tag, UserdataConstant.NETWORK_INTERFACES_METADATA_USER_TAG)
                .isExists();
    }

    private List<String> filterVmsWithNetworkInterfacesMetadata(List<String> vmUuids) {
        if (vmUuids == null || vmUuids.isEmpty()) {
            return Collections.emptyList();
        }
        return Q.New(UserTagVO.class)
                .select(UserTagVO_.resourceUuid)
                .in(UserTagVO_.resourceUuid, vmUuids)
                .eq(UserTagVO_.resourceType, VmInstanceVO.class.getSimpleName())
                .eq(UserTagVO_.tag, UserdataConstant.NETWORK_INTERFACES_METADATA_USER_TAG)
                .listValues();
    }

    private List<NetworkInterfaceDetails> getNetworkInterfaceDetails(String vmInstanceUuid, String excludedNicUuid) {
        String sql = "select DISTINCT nic.mac, nic.ip, nic.netmask, nic.gateway, ipr.networkCidr " +
                "from VmNicVO nic " +
                "join IpRangeVO ipr on nic.l3NetworkUuid = ipr.l3NetworkUuid " +
                "where nic.vmInstanceUuid = :vmInstanceUuid " +
                "and nic.ipVersion = :ipVersion " +
                (excludedNicUuid != null ? "and nic.uuid != :excludedNicUuid " : "");

        TypedQuery<Tuple> q = dbf.getEntityManager().createQuery(sql, Tuple.class);
        q.setParameter("vmInstanceUuid", vmInstanceUuid);
        q.setParameter("ipVersion", IPv6Constants.IPv4);
        if (excludedNicUuid != null) {
            q.setParameter("excludedNicUuid", excludedNicUuid);
        }
        List<Tuple> ts = q.getResultList();

        List<NetworkInterfaceDetails> networkInterfaceDetailsList = new ArrayList<>();

        for (Tuple t : ts) {
            NetworkInterfaceDetails details = new NetworkInterfaceDetails();
            details.macAddress = t.get(0, String.class);
            details.ip = t.get(1, String.class);
            details.netmask = t.get(2, String.class);
            details.gateway = t.get(3, String.class);
            details.vpcCidrBlock = t.get(4, String.class);
            details.vSwitchCidrBlock = t.get(4, String.class);
            networkInterfaceDetailsList.add(details);
        }

        return networkInterfaceDetailsList;
    }

    @Override
    public Flow createKvmHostConnectingFlow(final KVMHostConnectedContext context) {
        return createHostPrepareUserdataFlow(context.getInventory().getUuid());
    }

    private Flow createHostPrepareUserdataFlow(final String hostUuid) {
        return new NoRollbackFlow() {
            String __name__ = "prepare-userdata";

            @Transactional(readOnly = true)
            private List<String> getVmsNeedUserdataOnHost() {
                String sql = "select vm.uuid from VmInstanceVO vm where vm.hostUuid = :huuid and vm.state = :state and vm.type = :type";
                TypedQuery<String> q = dbf.getEntityManager().createQuery(sql, String.class);
                q.setParameter("state", VmInstanceState.Running);
                q.setParameter("huuid", hostUuid);
                q.setParameter("type", VmInstanceConstant.USER_VM_TYPE);
                List<String> vmUuids = q.getResultList();
                if (vmUuids.isEmpty()) {
                    return null;
                }

                vmUuids = new NetworkServiceFilter().filterVmByServiceTypeAndProviderType(vmUuids, UserdataConstant.USERDATA_TYPE_STRING, FlatNetworkServiceConstant.FLAT_NETWORK_SERVICE_TYPE_STRING);
                if (vmUuids.isEmpty()) {
                    return null;
                }

                return vmUuids;
            }

            class VmIpL3Uuid {
                String vmIp;
                String netmask;
                String l3Uuid;
                String dhcpServerIp;
                String mac;
            }

            @Transactional(readOnly = true)
            private Map<String, VmIpL3Uuid> getVmIpL3Uuid(List<String> vmUuids) {
                String sql = "select vm.uuid, ip.ip, ip.l3NetworkUuid, ip.netmask, nic.mac from VmInstanceVO vm," +
                        "VmNicVO nic, NetworkServiceL3NetworkRefVO ref," +
                        "NetworkServiceProviderVO pro, UsedIpVO ip where " +
                        " vm.uuid = nic.vmInstanceUuid and vm.uuid in (:uuids)" +
                        " and nic.uuid = ip.vmNicUuid " +
                        " and ip.l3NetworkUuid = vm.defaultL3NetworkUuid and ip.ipVersion = :ipVersion" +
                        " and ref.networkServiceProviderUuid = pro.uuid" +
                        " and ref.l3NetworkUuid = vm.defaultL3NetworkUuid" +
                        " and pro.type = :proType";

                TypedQuery<Tuple> q = dbf.getEntityManager().createQuery(sql, Tuple.class);
                q.setParameter("uuids", vmUuids);
                q.setParameter("proType", FlatNetworkServiceConstant.FLAT_NETWORK_SERVICE_TYPE_STRING);
                /* current only ipv4 has userdata */
                q.setParameter("ipVersion", IPv6Constants.IPv4);
                List<Tuple> ts = q.getResultList();

                Map<String, VmIpL3Uuid> ret = new HashMap<String, VmIpL3Uuid>();
                for (Tuple t : ts) {
                    String vmUuid = t.get(0, String.class);
                    VmIpL3Uuid v = new VmIpL3Uuid();
                    v.vmIp = t.get(1, String.class);
                    v.l3Uuid = t.get(2, String.class);
                    v.netmask = t.get(3, String.class);
                    v.mac = t.get(4, String.class);
                    ret.put(vmUuid, v);
                }

                return ret;
            }

            @Transactional(readOnly = true)
            private Map<String, String> getZoneNameByVmUuid(List<String> vmUuids) {
                if (vmUuids.isEmpty()) {
                    return Collections.emptyMap();
                }

                String sql = "select vm.uuid, zone.name from VmInstanceVO vm, ZoneVO zone " +
                        "where vm.zoneUuid = zone.uuid and vm.uuid in (:vmUuids)";
                TypedQuery<Tuple> q = dbf.getEntityManager().createQuery(sql, Tuple.class);
                q.setParameter("vmUuids", vmUuids);

                Map<String, String> ret = new HashMap<>();
                for (Tuple t : q.getResultList()) {
                    ret.put(t.get(0, String.class), t.get(1, String.class));
                }

                return ret;
            }

            @Transactional(readOnly = true)
            private Map<String, String> getDnsServersIpByL3Uuid(Set<String> l3Uuids) {
                if (l3Uuids.isEmpty()) {
                    return Collections.emptyMap();
                }

                String sql = "select dns.l3NetworkUuid, dns.dns from L3NetworkDnsVO dns where dns.l3NetworkUuid in (:l3Uuids)";
                TypedQuery<Tuple> q = dbf.getEntityManager().createQuery(sql, Tuple.class);
                q.setParameter("l3Uuids", l3Uuids);

                Map<String, List<String>> dnsServers = new HashMap<>();
                for (Tuple t : q.getResultList()) {
                    String l3Uuid = t.get(0, String.class);
                    List<String> servers = dnsServers.computeIfAbsent(l3Uuid, k -> new ArrayList<>());
                    servers.add(t.get(1, String.class));
                }

                Map<String, String> ret = new HashMap<>();
                dnsServers.forEach((l3Uuid, servers) -> ret.put(l3Uuid, String.join("\n", servers)));
                return ret;
            }

            @Transactional(readOnly = true)
            private Map<String, String> getVpcIdByL3Uuid(Set<String> l3Uuids) {
                if (l3Uuids.isEmpty()) {
                    return Collections.emptyMap();
                }

                String sql = "select distinct nic.l3NetworkUuid, vm.uuid " +
                        "from VmInstanceVO vm join VmNicVO nic on vm.uuid = nic.vmInstanceUuid " +
                        "where vm.type = :vmType and nic.l3NetworkUuid in (:l3Uuids)";
                TypedQuery<Tuple> q = dbf.getEntityManager().createQuery(sql, Tuple.class);
                q.setParameter("vmType", VmInstanceConstant.APPLIANCE_VM_TYPE);
                q.setParameter("l3Uuids", l3Uuids);

                Map<String, String> ret = new HashMap<>();
                for (Tuple t : q.getResultList()) {
                    ret.putIfAbsent(t.get(0, String.class), t.get(1, String.class));
                }

                return ret;
            }

            @Transactional(readOnly = true)
            private Map<String, List<NetworkInterfaceDetails>> getNetworkInterfaceDetailsByVmUuid(List<String> vmUuids) {
                if (vmUuids.isEmpty()) {
                    return Collections.emptyMap();
                }

                String sql = "select DISTINCT nic.vmInstanceUuid, nic.mac, nic.ip, nic.netmask, nic.gateway, ipr.networkCidr " +
                        "from VmNicVO nic " +
                        "join IpRangeVO ipr on nic.l3NetworkUuid = ipr.l3NetworkUuid " +
                        "where nic.vmInstanceUuid in (:vmUuids) " +
                        "and nic.ipVersion = :ipVersion ";

                TypedQuery<Tuple> q = dbf.getEntityManager().createQuery(sql, Tuple.class);
                q.setParameter("vmUuids", vmUuids);
                q.setParameter("ipVersion", IPv6Constants.IPv4);

                Map<String, List<NetworkInterfaceDetails>> ret = new HashMap<>();
                for (Tuple t : q.getResultList()) {
                    String vmUuid = t.get(0, String.class);
                    NetworkInterfaceDetails details = new NetworkInterfaceDetails();
                    details.macAddress = t.get(1, String.class);
                    details.ip = t.get(2, String.class);
                    details.netmask = t.get(3, String.class);
                    details.gateway = t.get(4, String.class);
                    details.vpcCidrBlock = t.get(5, String.class);
                    details.vSwitchCidrBlock = t.get(5, String.class);
                    ret.computeIfAbsent(vmUuid, k -> new ArrayList<>()).add(details);
                }

                return ret;
            }

            private List<UserdataTO> getUserData() {
                List<String> vmUuids = getVmsNeedUserdataOnHost();
                if (vmUuids == null) {
                    return null;
                }

                Map<String, VmIpL3Uuid> vmipl3 = getVmIpL3Uuid(vmUuids);
                if (vmipl3.isEmpty()) {
                    return null;
                }

                // filter out vm that not using flat network provider
                vmUuids = vmUuids.stream().filter(vmipl3::containsKey).collect(Collectors.toList());
                if (vmUuids.isEmpty()) {
                    return null;
                }

                Map<String, List<String>> userdata = new UserdataBuilder().buildByVmUuids(vmUuids);
                Set<String> l3Uuids = vmipl3.values().stream().map(l -> l.l3Uuid).collect(Collectors.toSet());
                Map<String, String> l3DhcpIpMap = new HashMap<>();
                for (String l3Uuid : l3Uuids) {
                    String dhcpIp = dhcpBackend.allocateDhcpIp(l3Uuid, IPv6Constants.IPv4);
                    if (dhcpIp != null) {
                        l3DhcpIpMap.put(l3Uuid, dhcpIp);
                    }
                }
                for (VmIpL3Uuid l : vmipl3.values()) {
                    l.dhcpServerIp = l3DhcpIpMap.get(l.l3Uuid);
                }
                List<UserdataTO> tos = new ArrayList<>();
                if (l3Uuids.isEmpty()) {
                    return tos;
                }
                Map<String, String> bridgeNames = new BridgeNameFinder().findByL3Uuids(l3Uuids);
                List<String> l2Uuids = Q.New(L3NetworkVO.class)
                        .select(L3NetworkVO_.l2NetworkUuid).in(L3NetworkVO_.uuid, l3Uuids).listValues();
                Map<String, String> bridgesVlan = new BridgeVlanIdFinder().findByL2Uuids(l2Uuids);
                Map<String, String> dnsServers = getDnsServersIpByL3Uuid(l3Uuids);
                Map<String, String> vpcIds = getVpcIdByL3Uuid(l3Uuids);
                Map<String, String> zoneNames = getZoneNameByVmUuid(vmUuids);
                List<String> networkInterfacesVmUuids = filterVmsWithNetworkInterfacesMetadata(vmUuids);
                Map<String, List<NetworkInterfaceDetails>> networkInterfaceDetails = getNetworkInterfaceDetailsByVmUuid(networkInterfacesVmUuids);

                for (String vmuuid : vmUuids) {
                    UserdataTO to = new UserdataTO();
                    MetadataTO mto = new MetadataTO();
                    mto.vmUuid = vmuuid;
                    mto.vmHostname = VmSystemTags.HOSTNAME.getTokenByResourceUuid(vmuuid, VmSystemTags.HOSTNAME_TOKEN);
                    to.metadata = mto;

                    VmIpL3Uuid l = vmipl3.get(vmuuid);
                    if (l.vmIp == null) {
                        continue;
                    }

                    if (bridgeNames.get(l.l3Uuid) == null) {
                        continue;
                    }

                    if (l.netmask == null) {
                        /* user data config need netmask */
                        logger.info(String.format("can not get netmask for vmnic[ip:%s] for vm[uuid:%s]",
                                l.vmIp, vmuuid));
                        continue;
                    }

                    mto.regionName = zoneNames.get(vmuuid);
                    mto.mac = l.mac;
                    mto.dnsServersIp = dnsServers.get(l.l3Uuid);
                    mto.vpcId = vpcIds.get(l.l3Uuid);
                    to.networkInterfaces = networkInterfaceDetails.getOrDefault(vmuuid, Collections.emptyList());
                    to.dhcpServerIp = l.dhcpServerIp;
                    to.vmIp = l.vmIp;
                    to.netmask = l.netmask;
                    to.bridgeName = bridgeNames.get(l.l3Uuid);
                    to.vlanId = bridgesVlan.get(to.bridgeName);
                    to.namespaceName = FlatDhcpBackend.makeNamespaceName(to.bridgeName, l.l3Uuid);
                    if (userdata.get(vmuuid) != null) {
                        to.userdataList.addAll(userdata.get(vmuuid));
                    }
                    to.port = UserdataGlobalProperty.HOST_PORT;
                    to.l3NetworkUuid = l.l3Uuid;
                    to.agentConfig = new HashMap<>();
                    for (BeforeUpdateUserdataExtensionPoint ext : pluginRgty.getExtensionList(BeforeUpdateUserdataExtensionPoint.class)) {
                        ext.beforeApplyUserdata(vmuuid, to);
                    }
                    tos.add(to);
                }

                return tos;
            }

            @Override
            public void run(final FlowTrigger trigger, Map data) {
                List<UserdataTO> tos = getUserData();
                if (tos == null) {
                    trigger.next();
                    return;
                }

                BatchApplyUserdataCmd cmd = new BatchApplyUserdataCmd();
                cmd.userdata = tos;
                cmd.rebuild = true;

                new KvmCommandSender(hostUuid, true).send(cmd, BATCH_APPLY_USER_DATA, new KvmCommandFailureChecker() {
                    @Override
                    public ErrorCode getError(KvmResponseWrapper wrapper) {
                        AgentResponse rsp = wrapper.getResponse(AgentResponse.class);
                        return rsp.isSuccess() ? null : operr(ORG_ZSTACK_NETWORK_SERVICE_FLAT_10003, "operation error, because:%s", rsp.getError());
                    }
                }, new ReturnValueCompletion<KvmResponseWrapper>(trigger) {
                    @Override
                    public void success(KvmResponseWrapper returnValue) {
                        trigger.next();
                    }

                    @Override
                    public void fail(ErrorCode errorCode) {
                        trigger.fail(errorCode);
                    }
                });
            }
        };
    }

    @Override
    public String preDeleteL3Network(L3NetworkInventory inventory) {
        return null;
    }

    @Override
    public void beforeDeleteL3Network(L3NetworkInventory inventory) {
    }

    @Override
    public void afterDeleteL3Network(L3NetworkInventory l3) {
        Optional<NetworkServiceL3NetworkRefInventory> o = l3.getNetworkServices().stream().filter(n -> n.getNetworkServiceType().equals(UserdataConstant.USERDATA_TYPE_STRING)).findAny();
        if (!o.isPresent()) {
            return;
        }

        NetworkServiceL3NetworkRefInventory ref = o.get();
        if (!dbf.isExist(ref.getNetworkServiceProviderUuid(), NetworkServiceProviderVO.class)) {
            return;
        }

        List<String> hostUuids = new Callable<List<String>>() {
            @Override
            @Transactional(readOnly = true)
            public List<String> call() {
                String sql = "select h.uuid from HostVO h, L2NetworkClusterRefVO ref where h.clusterUuid = ref.clusterUuid" +
                        " and ref.l2NetworkUuid = :l2Uuid and h.hypervisorType = :hvType";
                TypedQuery<String> q = dbf.getEntityManager().createQuery(sql, String.class);
                q.setParameter("l2Uuid", l3.getL2NetworkUuid());
                q.setParameter("hvType", KVMConstant.KVM_HYPERVISOR_TYPE);
                return q.getResultList();
            }
        }.call();

        if (hostUuids.isEmpty()) {
            return;
        }

        CleanupUserdataCmd cmd = new CleanupUserdataCmd();
        cmd.bridgeName = new BridgeNameFinder().findByL3Uuid(l3.getUuid());
        cmd.l3NetworkUuid = l3.getUuid();
        cmd.namespaceName = FlatDhcpBackend.makeNamespaceName(cmd.bridgeName, cmd.l3NetworkUuid);

        for (String huuid : hostUuids) {
            new KvmCommandSender(huuid).send(cmd, CLEANUP_USER_DATA, new KvmCommandFailureChecker() {
                @Override
                public ErrorCode getError(KvmResponseWrapper w) {
                    CleanupUserdataRsp rsp = w.getResponse(CleanupUserdataRsp.class);
                    return rsp.isSuccess() ? null : operr(ORG_ZSTACK_NETWORK_SERVICE_FLAT_10004, "operation error, because:%s", rsp.getError());
                }
            }, new ReturnValueCompletion<KvmResponseWrapper>(null) {
                @Override
                public void success(KvmResponseWrapper w) {
                    logger.debug(String.format("successfully cleanup userdata service on the host[uuid:%s] for the deleted L3 network[uuid:%s, name:%s]",
                            huuid, l3.getUuid(), l3.getName()));
                }

                @Override
                public void fail(ErrorCode errorCode) {
                    //TODO: Add GC
                    logger.warn(errorCode.toString());
                }
            });
        }
    }

    private UserdataStruct makeUserdataStructForMigratingVm(VmInstanceInventory inv, String hostUuid) {
        if (!nsMgr.isVmNeedNetworkService(inv.getType(), UserdataConstant.USERDATA_TYPE)) {
            return null;
        }

        String providerType = new NetworkProviderFinder().getNetworkProviderTypeByNetworkServiceType(inv.getDefaultL3NetworkUuid(), UserdataConstant.USERDATA_TYPE_STRING);
        if (!FlatNetworkServiceConstant.FLAT_NETWORK_SERVICE_TYPE_STRING.equals(providerType)) {
            return null;
        }

        List<String> userdataList = new UserdataBuilder().buildByVmUuid(inv.getUuid());
        if (userdataList == null) {
            // Apply userdata anyway after migrating VM to redeploy lighttpd server
            // so that the VM can still send metric data to pushgateway through lighttpd
            userdataList = Collections.emptyList();
        }

        UserdataStruct struct = new UserdataStruct();
        struct.setParametersFromVmInventory(inv);
        struct.setHostUuid(hostUuid);
        struct.setL3NetworkUuid(inv.getDefaultL3NetworkUuid());
        struct.setUserdataList(userdataList);
        return struct;
    }


    @Override
    public void preMigrateVm(VmInstanceInventory inv, String destHostUuid, Completion completion) {
        UserdataStruct struct = makeUserdataStructForMigratingVm(inv, destHostUuid);
        if (struct == null) {
            completion.success();
            return;
        }

        applyUserdata(struct, completion);
    }

    @Override
    public void beforeMigrateVm(VmInstanceInventory inv, String destHostUuid) {

    }

    public static class UserdataReleseGC extends TimeBasedGarbageCollector {
        public static long INTERVAL = 300;

        @GC
        public UserdataStruct struct;

        @Override
        protected void triggerNow(GCCompletion completion) {

            HostStatus status = Q.New(HostVO.class).select(HostVO_.status).eq(HostVO_.uuid, struct.getHostUuid()).findValue();
            if (status == null) {
                // host deleted
                completion.cancel();
                return;
            }

            if (status != HostStatus.Connected) {
                completion.fail(operr(ORG_ZSTACK_NETWORK_SERVICE_FLAT_10005, "host[uuid:%s] is not connected", struct.getHostUuid()));
                return;
            }

            String vmIp = CollectionUtils.find(struct.getVmNics(), arg -> arg.getL3NetworkUuid().equals(struct.getL3NetworkUuid()) ? arg.getIp() : null);
            if (vmIp == null) {
                completion.cancel();
                return;
            }

            long activeOwnerCount = SQL.New("select count(vm.uuid) from VmInstanceVO vm, VmNicVO nic, UsedIpVO ip" +
                    " where vm.uuid = nic.vmInstanceUuid and nic.uuid = ip.vmNicUuid" +
                    " and ip.l3NetworkUuid = :l3Uuid and ip.ip = :vmIp" +
                    " and vm.hostUuid = :hostUuid and vm.state not in (:inactiveStates)", Long.class)
                    .param("l3Uuid", struct.getL3NetworkUuid())
                    .param("vmIp", vmIp)
                    .param("hostUuid", struct.getHostUuid())
                    .param("inactiveStates", Arrays.asList(
                            VmInstanceState.Stopped,
                            VmInstanceState.Destroyed,
                            VmInstanceState.Expunging))
                    .find();
            if (activeOwnerCount > 0) {
                logger.debug(String.format("cancel stale UserdataReleseGC for ip[%s] on l3[uuid:%s] host[uuid:%s] because an active VM currently uses it on this host",
                        vmIp, struct.getL3NetworkUuid(), struct.getHostUuid()));
                completion.cancel();
                return;
            }

            ReleaseUserdataCmd cmd = new ReleaseUserdataCmd();
            cmd.hostUuid = struct.getHostUuid();
            cmd.bridgeName = new BridgeNameFinder().findByL3Uuid(struct.getL3NetworkUuid());
            cmd.namespaceName = FlatDhcpBackend.makeNamespaceName(cmd.bridgeName, struct.getL3NetworkUuid());
            cmd.vmIp = vmIp;

            KVMHostAsyncHttpCallMsg msg = new KVMHostAsyncHttpCallMsg();
            msg.setHostUuid(struct.getHostUuid());
            msg.setCommand(cmd);
            msg.setPath(RELEASE_USER_DATA);
            bus.makeTargetServiceIdByResourceUuid(msg, HostConstant.SERVICE_ID, struct.getHostUuid());
            bus.send(msg, new CloudBusCallBack(completion) {
                @Override
                public void run(MessageReply reply) {
                    if (!reply.isSuccess()) {
                        completion.fail(reply.getError());
                        return;
                    }

                    KVMHostAsyncHttpCallReply r = reply.castReply();
                    ReleaseUserdataRsp rsp = r.toResponse(ReleaseUserdataRsp.class);
                    if (!rsp.isSuccess()) {
                        completion.fail(operr(ORG_ZSTACK_NETWORK_SERVICE_FLAT_10006, "operation error, because:%s", rsp.getError()));
                        return;
                    }

                    completion.success();
                }
            });
        }
    }

    @Override
    public void afterMigrateVm(VmInstanceInventory inv, String srcHostUuid) {
        UserdataStruct struct = makeUserdataStructForMigratingVm(inv, srcHostUuid);
        if (struct == null) {
            return;
        }

        releaseUserdata(struct, new Completion(null) {
            @Override
            public void success() {
                // nothing
            }

            @Override
            public void fail(ErrorCode errorCode) {
                logger.warn(String.format("failed to release userdata on the source host[uuid:%s]" +
                        " for the migrated VM[uuid: %s, name:%s], %s. GC will take care it", srcHostUuid, inv.getUuid(), inv.getName(), errorCode));
                UserdataReleseGC gc = new UserdataReleseGC();
                gc.struct = struct;
                gc.submit(UserdataReleseGC.INTERVAL, TimeUnit.SECONDS);
            }
        });
    }

    @Override
    public void failedToMigrateVm(VmInstanceInventory inv, String destHostUuid, ErrorCode reason) {
        if (destHostUuid == null) {
            return;
        }

        UserdataStruct struct = makeUserdataStructForMigratingVm(inv, destHostUuid);
        if (struct == null) {
            return;
        }

        // clean the userdata that set on the dest host
        releaseUserdata(struct, new Completion(null) {
            @Override
            public void success() {
                // nothing
            }

            @Override
            public void fail(ErrorCode errorCode) {
                UserdataReleseGC gc = new UserdataReleseGC();
                gc.struct = struct;
                gc.submit(UserdataReleseGC.INTERVAL, TimeUnit.SECONDS);
            }
        });
    }

    public static class UserdataTO {
        public MetadataTO metadata;
        public List<NetworkInterfaceDetails> networkInterfaces;
        public List<String> userdataList = new ArrayList<>();
        public String vmIp;
        public String netmask;
        public String dhcpServerIp;
        public String bridgeName;
        public String vlanId;
        public String namespaceName;
        public String l3NetworkUuid;
        public Map<String, String> agentConfig;
        public int port;
    }

    public static class MetadataTO {
        public String vmUuid;
        public String vmHostname;
        public String regionName;
        public String mac;
        public String dnsServersIp;
        public String vpcId;
    }

    public static class NetworkInterfaceDetails {
        public String macAddress;
        public String ip;
        public String vpcCidrBlock;
        public String vSwitchCidrBlock;
        public String netmask;
        public String gateway;
    }

    public static class CleanupUserdataCmd extends KVMAgentCommands.AgentCommand {
        @GrayVersion(value = "5.0.0")
        public String bridgeName;
        @GrayVersion(value = "5.0.0")
        public String l3NetworkUuid;
        @GrayVersion(value = "5.0.0")
        public String namespaceName;
    }

    public static class CleanupUserdataRsp extends KVMAgentCommands.AgentResponse {

    }

    public static class BatchApplyUserdataCmd extends KVMAgentCommands.AgentCommand {
        @GrayVersion(value = "5.0.0")
        public List<UserdataTO> userdata;
        @GrayVersion(value = "5.0.0")
        public boolean rebuild;
    }

    public static class ApplyUserdataCmd extends KVMAgentCommands.AgentCommand {
        @GrayVersion(value = "5.0.0")
        public String hostUuid;
        @GrayVersion(value = "5.0.0")
        public UserdataTO userdata;
    }

    public static class ApplyUserdataRsp extends KVMAgentCommands.AgentResponse {

    }

    public static class ReleaseUserdataCmd extends KVMAgentCommands.AgentCommand {
        @GrayVersion(value = "5.0.0")
        public String hostUuid;
        @GrayVersion(value = "5.0.0")
        public String vmIp;
        @GrayVersion(value = "5.0.0")
        public String bridgeName;
        @GrayVersion(value = "5.0.0")
        public String namespaceName;
    }

    public static class ReleaseUserdataRsp extends KVMAgentCommands.AgentResponse {
    }

    @Override
    public NetworkServiceProviderType getProviderType() {
        return FlatNetworkServiceConstant.FLAT_NETWORK_SERVICE_TYPE;
    }

    private boolean hasMetedata(UserdataStruct struct) {
        return VmSystemTags.HOSTNAME.getTokenByResourceUuid(struct.getVmUuid(), VmSystemTags.HOSTNAME_TOKEN) != null;
    }

    private boolean hasUserdata(UserdataStruct struct) {
        return struct.getUserdataList() != null && !struct.getUserdataList().isEmpty();
    }

    @Override
    public void applyUserdata(final UserdataStruct struct, final Completion completion) {
        if (!UserdataGlobalConfig.OPEN_USERDATA_SERVICE_BY_DEFAULT.value(Boolean.class)) {
            if (!hasMetedata(struct) && !hasUserdata(struct)) {
                completion.success();
                return;
            }
        }

        if (new FlatNetworkServiceValidator().validate(struct.getHostUuid())) {
            completion.success();
            return;
        }

        VmNicInventory destNic = CollectionUtils.find(struct.getVmNics(), new Function<VmNicInventory, VmNicInventory>() {
            @Override
            public VmNicInventory call(VmNicInventory arg) {
                if (Objects.equals(struct.getExcludedNicUuid(), arg.getUuid())) {
                    return null;
                }
                return arg.getL3NetworkUuid().equals(struct.getL3NetworkUuid()) ? arg : null;
            }
        });

        if (destNic == null) {
            completion.success();
            return;
        }

        L3NetworkVO defaultL3 = Q.New(L3NetworkVO.class).eq(L3NetworkVO_.uuid, struct.getL3NetworkUuid()).find();
        if (defaultL3 != null && defaultL3.getNetworkServices().stream().noneMatch(
                service -> Objects.equals(UserdataConstant.USERDATA_TYPE_STRING, service.getNetworkServiceType()))) {
            completion.success();
            return;
        }

        UsedIpVO ipv4 = Q.New(UsedIpVO.class).eq(UsedIpVO_.vmNicUuid, destNic.getUuid())
                .eq(UsedIpVO_.ipVersion, IPv6Constants.IPv4).limit(1).find();
        if (ipv4 == null) {
            // userdata depends on the ipv4 address
            completion.success();
            return;
        }
        if (StringUtils.isEmpty(ipv4.getNetmask())) {
            // userdata depends on the ipv4 netmask
            logger.info(String.format("can not get netmask for vmnic[ip:%s] for vm[uuid:%s]",
                    ipv4.getIp(), struct.getVmUuid()));
            completion.success();
            return;
        }


        FlowChain chain = FlowChainBuilder.newShareFlowChain();
        chain.setName(String.format("flat-network-userdata-set-for-vm-%s", struct.getVmUuid()));
        chain.then(new ShareFlow() {
            String dhcpServerIp;

            @Override
            public void setup() {
                flow(new NoRollbackFlow() {
                    String __name__ = "get-dhcp-server-ip";

                    @Override
                    public void run(final FlowTrigger trigger, Map data) {
                        FlatDhcpAcquireDhcpServerIpMsg msg = new FlatDhcpAcquireDhcpServerIpMsg();
                        msg.setL3NetworkUuid(struct.getL3NetworkUuid());
                        bus.makeTargetServiceIdByResourceUuid(msg, FlatNetworkServiceConstant.SERVICE_ID, struct.getL3NetworkUuid());
                        bus.send(msg, new CloudBusCallBack(trigger) {
                            @Override
                            public void run(MessageReply reply) {
                                if (!reply.isSuccess()) {
                                    trigger.fail(reply.getError());
                                    return;
                                }

                                FlatDhcpAcquireDhcpServerIpReply dreply = (FlatDhcpAcquireDhcpServerIpReply) reply;
                                if (dreply.getDhcpServerList() != null && !dreply.getDhcpServerList().isEmpty()) {
                                    dhcpServerIp = dreply.getDhcpServerList().get(0).getIp();
                                }


                                trigger.next();
                            }
                        });
                    }
                });

                flow(new NoRollbackFlow() {
                    String __name__ = "apply-user-data";

                    @Override
                    public void run(final FlowTrigger trigger, Map data) {
                        ApplyUserdataCmd cmd = new ApplyUserdataCmd();
                        cmd.hostUuid = struct.getHostUuid();

                        MetadataTO to = new MetadataTO();
                        to.vmUuid = struct.getVmUuid();
                        to.vmHostname = VmSystemTags.HOSTNAME.getTokenByResourceUuid(struct.getVmUuid(), VmSystemTags.HOSTNAME_TOKEN);
                        to.regionName = getZoneNameByVmInstanceUuid(struct.getVmUuid());
                        to.mac = destNic.getMac();
                        to.dnsServersIp = getDnsServersIpFromVm(struct.getVmUuid());
                        to.vpcId = getVpcIdByVmInstanceUuid(struct.getVmUuid());
                        UserdataTO uto = new UserdataTO();
                        uto.metadata = to;
                        uto.networkInterfaces = isNetworkInterfacesMetadataEnabled(struct.getVmUuid())
                                ? getNetworkInterfaceDetails(struct.getVmUuid(), struct.getExcludedNicUuid())
                                : Collections.emptyList();
                        uto.userdataList = struct.getUserdataList();
                        uto.dhcpServerIp = dhcpServerIp;
                        uto.vmIp = ipv4.getIp();
                        uto.netmask = ipv4.getNetmask();
                        uto.bridgeName = new BridgeNameFinder().findByL3Uuid(struct.getL3NetworkUuid());
                        uto.vlanId = new BridgeVlanIdFinder().findByL2Uuid(defaultL3.getL2NetworkUuid(), false);
                        uto.namespaceName = FlatDhcpBackend.makeNamespaceName(uto.bridgeName, struct.getL3NetworkUuid());
                        uto.port = UserdataGlobalProperty.HOST_PORT;
                        uto.l3NetworkUuid = struct.getL3NetworkUuid();
                        uto.agentConfig = new HashMap<>();
                        for (BeforeUpdateUserdataExtensionPoint ext : pluginRgty.getExtensionList(BeforeUpdateUserdataExtensionPoint.class)) {
                            ext.beforeApplyUserdata(struct.getVmUuid(), uto);
                        }
                        cmd.userdata = uto;

                        KVMHostAsyncHttpCallMsg msg = new KVMHostAsyncHttpCallMsg();
                        msg.setHostUuid(struct.getHostUuid());
                        msg.setCommand(cmd);
                        msg.setPath(APPLY_USER_DATA);
                        bus.makeTargetServiceIdByResourceUuid(msg, HostConstant.SERVICE_ID, struct.getHostUuid());
                        bus.send(msg, new CloudBusCallBack(trigger) {
                            @Override
                            public void run(MessageReply reply) {
                                if (!reply.isSuccess()) {
                                    trigger.fail(reply.getError());
                                    return;
                                }

                                KVMHostAsyncHttpCallReply r = reply.castReply();
                                ApplyUserdataRsp rsp = r.toResponse(ApplyUserdataRsp.class);
                                if (!rsp.isSuccess()) {
                                    trigger.fail(operr(ORG_ZSTACK_NETWORK_SERVICE_FLAT_10007, "operation error, because:%s", rsp.getError()));
                                    return;
                                }

                                trigger.next();
                            }
                        });
                    }
                });

                done(new FlowDoneHandler(completion) {
                    @Override
                    public void handle(Map data) {
                        completion.success();
                    }
                });

                error(new FlowErrorHandler(completion) {
                    @Override
                    public void handle(ErrorCode errCode, Map data) {
                        completion.fail(errCode);
                    }
                });
            }
        }).start();
    }

    @Override
    public void releaseUserdata(final UserdataStruct struct, final Completion completion) {
        if (new FlatNetworkServiceValidator().validate(struct.getHostUuid())) {
            completion.success();
            return;
        }


        VmNicInventory destNic = CollectionUtils.find(struct.getVmNics(), new Function<VmNicInventory, VmNicInventory>() {
            @Override
            public VmNicInventory call(VmNicInventory arg) {
                return arg.getL3NetworkUuid().equals(struct.getL3NetworkUuid()) ? arg : null;
            }
        });

        if (destNic == null) {
            completion.success();
            return;
        }

        UsedIpInventory ipv4 = destNic.getUsedIps().stream().filter(ip -> ip.getIpVersion() == IPv6Constants.IPv4).findAny().orElse(null);
        if (ipv4 == null) {
            // userdata depends on the ipv4 address
            completion.success();
            return;
        }

        FlowChain chain = FlowChainBuilder.newShareFlowChain();
        chain.setName(String.format("flat-network-userdata-release-for-vm-%s", struct.getVmUuid()));
        chain.then(new ShareFlow() {
            @Override
            public void setup() {
                flow(new NoRollbackFlow() {
                    String __name__ = "release-user-data";

                    @Override
                    public void run(final FlowTrigger trigger, Map data) {
                        ReleaseUserdataCmd cmd = new ReleaseUserdataCmd();
                        cmd.hostUuid = struct.getHostUuid();
                        cmd.bridgeName = new BridgeNameFinder().findByL3Uuid(struct.getL3NetworkUuid());
                        cmd.namespaceName = FlatDhcpBackend.makeNamespaceName(cmd.bridgeName, struct.getL3NetworkUuid());
                        cmd.vmIp = ipv4.getIp();

                        KVMHostAsyncHttpCallMsg msg = new KVMHostAsyncHttpCallMsg();
                        msg.setHostUuid(struct.getHostUuid());
                        msg.setCommand(cmd);
                        msg.setPath(RELEASE_USER_DATA);
                        bus.makeTargetServiceIdByResourceUuid(msg, HostConstant.SERVICE_ID, struct.getHostUuid());
                        bus.send(msg, new CloudBusCallBack(trigger) {
                            @Override
                            public void run(MessageReply reply) {
                                if (!reply.isSuccess()) {
                                    trigger.fail(reply.getError());
                                    return;
                                }

                                KVMHostAsyncHttpCallReply r = reply.castReply();
                                ReleaseUserdataRsp rsp = r.toResponse(ReleaseUserdataRsp.class);
                                if (!rsp.isSuccess()) {
                                    trigger.fail(operr(ORG_ZSTACK_NETWORK_SERVICE_FLAT_10008, "operation error, because:%s", rsp.getError()));
                                    return;
                                }

                                trigger.next();
                            }
                        });
                    }
                });

                done(new FlowDoneHandler(completion) {
                    @Override
                    public void handle(Map data) {
                        completion.success();
                    }
                });

                error(new FlowErrorHandler(completion) {
                    @Override
                    public void handle(ErrorCode errCode, Map data) {
                        completion.fail(errCode);
                    }
                });
            }
        }).start();
    }

    @Override
    public void beforeChangeL2NetworkVlanId(L2NetworkInventory l2Inv) {

    }

    @Override
    public void afterChangeL2NetworkVlanId(L2NetworkInventory l2Inv) {
        new While<>(L2NetworkHostHelper.getHostsByL2NetworkAttachedCluster(l2Inv)).step((host, whileCompletion) -> {
            FlowChain chain = FlowChainBuilder.newSimpleFlowChain();
            chain.setName(String.format("after-l2-%s-changed-flat-network-userdata-apply-in-host-%s",
                    l2Inv.getUuid(), host.getUuid()));
            chain.then(createHostPrepareUserdataFlow(host.getUuid()));
            chain.done(new FlowDoneHandler(whileCompletion) {
                @Override
                public void handle(Map data) {
                    whileCompletion.done();
                }
            }).error(new FlowErrorHandler(whileCompletion) {
                @Override
                public void handle(ErrorCode errCode, Map data) {
                    whileCompletion.addError(errCode);
                    whileCompletion.allDone();
                }
            }).start();
        }, 10).run(new WhileDoneCompletion(null) {
            @Override
            public void done(ErrorCodeList errorCodeList) {
                if (!errorCodeList.getCauses().isEmpty()) {
                    logger.error(String.format("apply userdata failed after L2Network changed, because:%s",
                            errorCodeList.getCauses().get(0)));
                } else {
                    logger.debug("apply userdata successful after L2Network changed");
                }
            }
        });
    }
}
