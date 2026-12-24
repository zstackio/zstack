package org.zstack.network.service.lb;

import com.google.common.collect.ContiguousSet;
import com.google.common.collect.DiscreteDomain;
import com.google.common.collect.Range;
import com.google.common.collect.RangeSet;
import org.apache.commons.lang.StringUtils;
import org.apache.commons.net.util.SubnetUtils;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.transaction.annotation.Transactional;
import org.zstack.core.cloudbus.CloudBus;
import org.zstack.core.db.DatabaseFacade;
import org.zstack.core.db.Q;
import org.zstack.core.db.SQL;
import org.zstack.core.db.SimpleQuery;
import org.zstack.core.db.SimpleQuery.Op;
import org.zstack.core.errorcode.ErrorFacade;
import org.zstack.header.acl.*;
import org.zstack.header.apimediator.ApiMessageInterceptionException;
import org.zstack.header.apimediator.ApiMessageInterceptor;
import org.zstack.header.apimediator.GlobalApiMessageInterceptor;
import org.zstack.header.apimediator.StopRoutingException;
import org.zstack.header.errorcode.OperationFailureException;
import org.zstack.header.exception.CloudRuntimeException;
import org.zstack.header.message.APICreateMessage;
import org.zstack.header.message.APIMessage;
import org.zstack.header.network.l3.AddressPoolVO;
import org.zstack.header.network.l3.UsedIpVO;
import org.zstack.header.network.l3.UsedIpVO_;
import org.zstack.header.network.service.NetworkServiceL3NetworkRefVO;
import org.zstack.header.network.service.NetworkServiceL3NetworkRefVO_;
import org.zstack.header.tag.SystemTagVO;
import org.zstack.header.tag.SystemTagVO_;
import org.zstack.header.vm.VmNicVO;
import org.zstack.header.vm.VmNicVO_;
import org.zstack.network.l3.IpRangeHelper;
import org.zstack.network.service.vip.VipNetworkServicesRefVO;
import org.zstack.network.service.vip.VipNetworkServicesRefVO_;
import org.zstack.network.service.vip.VipVO;
import org.zstack.network.service.vip.VipVO_;
import org.zstack.tag.PatternedSystemTag;
import org.zstack.tag.TagManager;
import org.zstack.core.upgrade.UpgradeGlobalConfig;
import org.zstack.utils.*;
import org.zstack.utils.function.ForEachFunction;
import org.zstack.utils.logging.CLogger;
import org.zstack.utils.logging.CLoggerImpl;
import org.zstack.utils.network.IPv6Constants;
import org.zstack.utils.network.IPv6NetworkUtils;
import org.zstack.utils.network.NetworkUtils;

import javax.persistence.TypedQuery;
import java.util.*;
import java.util.stream.Collectors;

import static org.zstack.core.Platform.argerr;
import static org.zstack.core.Platform.operr;
import static org.zstack.network.service.lb.LoadBalancerConstants.*;
import static org.zstack.utils.CollectionDSL.e;
import static org.zstack.utils.CollectionDSL.map;
import static org.zstack.utils.clouderrorcode.CloudOperationsErrorCode.*;

/**
 * Created by frank on 8/12/2015.
 */
public class LoadBalancerApiInterceptor implements ApiMessageInterceptor, GlobalApiMessageInterceptor {
    @Autowired
    private CloudBus bus;
    @Autowired
    private DatabaseFacade dbf;
    @Autowired
    private ErrorFacade errf;
    @Autowired
    private TagManager tagMgr;
    @Autowired
    private LoadBalancerManager lbMgr;

    private static final CLogger logger = CLoggerImpl.getLogger(LoadBalancerApiInterceptor.class);
    private static String SPLIT = "-";
    private static String IP_SPLIT = ",";

    @Override
    public List<Class> getMessageClassToIntercept() {
        List<Class> ret = new ArrayList<>();
        ret.add(APIDeleteAccessControlListMsg.class);
        ret.add(APIAddAccessControlListEntryMsg.class);
        ret.add(APIAddAccessControlListRedirectRuleMsg.class);
        return ret;
    }

    @Override
    public InterceptorPosition getPosition() {
        return InterceptorPosition.END;
    }

    @Override
    public int getPriority() {
        return -1;
    }

    @Override
    public APIMessage intercept(APIMessage msg) throws ApiMessageInterceptionException {
        if (msg instanceof APIDeleteLoadBalancerListenerMsg) {
            validate((APIDeleteLoadBalancerListenerMsg)msg);
        } else if (msg instanceof APICreateLoadBalancerListenerMsg) {
            validate((APICreateLoadBalancerListenerMsg) msg);
        } else if (msg instanceof APIAddVmNicToLoadBalancerMsg) {
            validate((APIAddVmNicToLoadBalancerMsg) msg);
        } else if (msg instanceof APICreateLoadBalancerMsg) {
            validate((APICreateLoadBalancerMsg) msg);
        } else if (msg instanceof APIRemoveVmNicFromLoadBalancerMsg) {
            validate((APIRemoveVmNicFromLoadBalancerMsg) msg);
        } else if (msg instanceof APIGetCandidateVmNicsForLoadBalancerMsg) {
            validate((APIGetCandidateVmNicsForLoadBalancerMsg) msg);
        } else if (msg instanceof APIGetCandidateL3NetworksForLoadBalancerMsg) {
            validate((APIGetCandidateL3NetworksForLoadBalancerMsg) msg);
        } else if(msg instanceof APIGetCandidateL3NetworksForServerGroupMsg){
            validate((APIGetCandidateL3NetworksForServerGroupMsg) msg);
        } else if(msg instanceof APIUpdateLoadBalancerListenerMsg){
            validate((APIUpdateLoadBalancerListenerMsg) msg);
        } else if(msg instanceof APIAddCertificateToLoadBalancerListenerMsg){
            validate((APIAddCertificateToLoadBalancerListenerMsg) msg);
        } else if(msg instanceof APIRemoveCertificateFromLoadBalancerListenerMsg){
            validate((APIRemoveCertificateFromLoadBalancerListenerMsg) msg);
        } else if(msg instanceof APIChangeLoadBalancerListenerMsg){
            validate((APIChangeLoadBalancerListenerMsg) msg);
        } else if (msg instanceof APIChangeAccessControlListServerGroupMsg) {
            validate((APIChangeAccessControlListServerGroupMsg)msg);
        } else if (msg instanceof APIAddAccessControlListToLoadBalancerMsg) {
            validate((APIAddAccessControlListToLoadBalancerMsg) msg);
        } else if (msg instanceof APIRemoveAccessControlListFromLoadBalancerMsg) {
            validate((APIRemoveAccessControlListFromLoadBalancerMsg) msg);
        } else if (msg instanceof APIAddAccessControlListEntryMsg) {
            validate((APIAddAccessControlListEntryMsg) msg);
        } else if (msg instanceof APIAddAccessControlListRedirectRuleMsg) {
            validate((APIAddAccessControlListRedirectRuleMsg) msg);
        } else if (msg instanceof APIDeleteAccessControlListMsg) {
            validate((APIDeleteAccessControlListMsg) msg);
        } else if (msg instanceof APIAddServerGroupToLoadBalancerListenerMsg){
            validate((APIAddServerGroupToLoadBalancerListenerMsg) msg);
        } else if (msg instanceof APICreateLoadBalancerServerGroupMsg){
            validate((APICreateLoadBalancerServerGroupMsg) msg);
        } else if (msg instanceof APIAddBackendServerToServerGroupMsg){
            validate((APIAddBackendServerToServerGroupMsg) msg);
        } else if (msg instanceof APIUpdateLoadBalancerServerGroupMsg) {
            validate((APIUpdateLoadBalancerServerGroupMsg) msg);
        } else if (msg instanceof APIRemoveServerGroupFromLoadBalancerListenerMsg){
            validate((APIRemoveServerGroupFromLoadBalancerListenerMsg) msg);
        } else if (msg instanceof APIRemoveBackendServerFromServerGroupMsg) {
            validate((APIRemoveBackendServerFromServerGroupMsg) msg);
        } else if (msg instanceof APIDeleteLoadBalancerServerGroupMsg) {
            validate((APIDeleteLoadBalancerServerGroupMsg) msg);
        } else if (msg instanceof APIGetCandidateVmNicsForLoadBalancerServerGroupMsg) {
            validate((APIGetCandidateVmNicsForLoadBalancerServerGroupMsg)msg);
        } else if (msg instanceof APIGetLoadBalancerServerGroupBackendServerMsg) {
            validate((APIGetLoadBalancerServerGroupBackendServerMsg)msg);
        } else if (msg instanceof APIChangeLoadBalancerBackendServerMsg) {
            validate((APIChangeLoadBalancerBackendServerMsg)msg);
        } else if (msg instanceof APIChangeLoadBalancerListenerBackendServerStateMsg) {
            validate((APIChangeLoadBalancerListenerBackendServerStateMsg) msg);
        } else if (msg instanceof APIGetLoadBalancerListenerBackendServersMsg) {
            validate((APIGetLoadBalancerListenerBackendServersMsg) msg);
        } else if (msg instanceof APIDeleteLoadBalancerMsg) {
            validate((APIDeleteLoadBalancerMsg) msg);
        }
        return msg;
    }

    private void validate(APIDeleteLoadBalancerMsg msg) {
        if (UpgradeGlobalConfig.GRAYSCALE_UPGRADE.value(Boolean.class)) {
            LoadBalancerVO lb = dbf.findByUuid(msg.getUuid(), LoadBalancerVO.class);
            if (lb != null && lb.getType() == LoadBalancerType.SLB) {
                throw new ApiMessageInterceptionException(argerr(
                        "cannot delete the standalone load balancer[uuid:%s] during grayscale upgrade", msg.getUuid()));
            }
        }
    }

    private void validate(APIDeleteAccessControlListMsg msg) {
        /*List<String> refs = Q.New(LoadBalancerListenerACLRefVO.class).select(LoadBalancerListenerACLRefVO_.listenerUuid)
                             .eq(LoadBalancerListenerACLRefVO_.aclUuid, msg.getUuid()).isNull(LoadBalancerListenerACLRefVO_.serverGroupUuid).listValues();
        if ( !refs.isEmpty()) {
            throw new ApiMessageInterceptionException(argerr("the access control list group[%s] is being used by the load balancer listeners[%s]", msg.getUuid(), refs));
        }*/
    }

    private void validate(APIGetCandidateVmNicsForLoadBalancerMsg msg) {
        SimpleQuery<LoadBalancerListenerVO> lq = dbf.createQuery(LoadBalancerListenerVO.class);
        lq.select(LoadBalancerListenerVO_.loadBalancerUuid);
        lq.add(LoadBalancerListenerVO_.uuid, Op.EQ, msg.getListenerUuid());
        String lbuuid = lq.findValue();
        msg.setLoadBalancerUuid(lbuuid);
    }

    private void validate(APIGetCandidateVmNicsForLoadBalancerServerGroupMsg msg) {
        if (msg.getServergroupUuid() != null) {
            LoadBalancerServerGroupVO groupVO = dbf.findByUuid(msg.getServergroupUuid(), LoadBalancerServerGroupVO.class);
            msg.setLoadBalancerUuid(groupVO.getLoadBalancerUuid());
        } else if (msg.getLoadBalancerUuid() == null) {
            throw new ApiMessageInterceptionException(
                    operr(ORG_ZSTACK_NETWORK_SERVICE_LB_10028, "could not get candidate vmnic, because both load balancer uuid and server group uuid are not specified"));
        }

        if (msg.getIpVersion() == null) {
            msg.setIpVersion(4);
        }
    }

    private void validate(APIGetLoadBalancerServerGroupBackendServerMsg msg) {
        String loadBalancerUuid = Q.New(LoadBalancerListenerVO.class)
                .select(LoadBalancerListenerVO_.loadBalancerUuid)
                .eq(LoadBalancerListenerVO_.uuid, msg.getListenerUuid())
                .findValue();
        if (loadBalancerUuid == null) {
            throw new ApiMessageInterceptionException(
                    argerr("could not find the load balancer of the listener[uuid:%s], maybe the listener doesn't exist", msg.getListenerUuid()));
        }
        msg.setLoadBalancerUuid(loadBalancerUuid);
    }

    private void validate(APIGetCandidateL3NetworksForLoadBalancerMsg msg) {
        SimpleQuery<LoadBalancerListenerVO> lq = dbf.createQuery(LoadBalancerListenerVO.class);
        lq.select(LoadBalancerListenerVO_.loadBalancerUuid);
        lq.add(LoadBalancerListenerVO_.uuid, Op.EQ, msg.getListenerUuid());
        String lbuuid = lq.findValue();
        msg.setLoadBalancerUuid(lbuuid);
    }

    private void validate(APIGetCandidateL3NetworksForServerGroupMsg msg) {
        if (msg.getServerGroupUuid() != null) {
            LoadBalancerServerGroupVO groupVO = dbf.findByUuid(msg.getServerGroupUuid(), LoadBalancerServerGroupVO.class);
            msg.setLoadBalancerUuid(groupVO.getLoadBalancerUuid());
        } else if (msg.getLoadBalancerUuid() == null) {
            throw new ApiMessageInterceptionException(
                    operr(ORG_ZSTACK_NETWORK_SERVICE_LB_10029, "could not get candidate l3 network, because both load balancer uuid and server group uuid are not specified"));
        }
    }

    private void validate(APIRemoveAccessControlListFromLoadBalancerMsg msg) {
        LoadBalancerListenerVO vo = Q.New(LoadBalancerListenerVO.class).eq(LoadBalancerListenerVO_.uuid, msg.getListenerUuid()).find();
        msg.setLoadBalancerUuid(vo.getLoadBalancerUuid());

        List<String> existingAcls = Q.New(LoadBalancerListenerACLRefVO.class).select(LoadBalancerListenerACLRefVO_.aclUuid)
                                     .eq(LoadBalancerListenerACLRefVO_.listenerUuid, msg.getListenerUuid()).in(LoadBalancerListenerACLRefVO_.aclUuid, msg.getAclUuids())
                                     .listValues();
        if (existingAcls.isEmpty()) {
            APIRemoveAccessControlListFromLoadBalancerEvent evt = new APIRemoveAccessControlListFromLoadBalancerEvent(msg.getId());
            evt.setInventory(LoadBalancerListenerInventory.valueOf(vo));
            bus.publish(evt);
            throw new StopRoutingException();
        }
    }

    private void validate(APIRemoveVmNicFromLoadBalancerMsg msg) {
        LoadBalancerListenerVO listenerVO = dbf.findByUuid(msg.getListenerUuid(), LoadBalancerListenerVO.class);
        LoadBalancerServerGroupVO groupVO = lbMgr.getDefaultServerGroup(listenerVO);
        if (groupVO == null) {
            throw new ApiMessageInterceptionException(
                    operr(ORG_ZSTACK_NETWORK_SERVICE_LB_10030, "could not detach vm nic to load balancer listener[uuid:%s], because default server group for listener has been deleted",
                            msg.getListenerUuid()));
        }

        msg.setLoadBalancerUuid(listenerVO.getLoadBalancerUuid());
    }

    private void validate(APICreateLoadBalancerMsg msg) {
        if (StringUtils.isEmpty(msg.getVipUuid()) && StringUtils.isEmpty(msg.getIpv6VipUuid())) {
            throw new ApiMessageInterceptionException(argerr(ORG_ZSTACK_NETWORK_SERVICE_LB_10031, "could not create loadbalancer, because param of vip and ipv6 vip is empty"));
        }

        List<String> l3Uuids = Q.New(VipVO.class).select(VipVO_.l3NetworkUuid).in(VipVO_.uuid, Arrays.asList(msg.getIpv6VipUuid(), msg.getVipUuid())).listValues();
        int countOfL3 = l3Uuids.stream().distinct().collect(Collectors.toList()).size();
        if (countOfL3 > 1) {
            throw new ApiMessageInterceptionException(argerr(ORG_ZSTACK_NETWORK_SERVICE_LB_10032, "could not create loadbalancer, because l3 network of vip and ipv6 vip are not the same l3 network"));
        }

        if (!StringUtils.isEmpty(msg.getVipUuid())) {
            validateVipOfLoadBalancer(IPv6Constants.IPv4, msg.getVipUuid());
        }

        if (!StringUtils.isEmpty(msg.getIpv6VipUuid())) {
            validateVipOfLoadBalancer(IPv6Constants.IPv6, msg.getIpv6VipUuid());
        }
    }

    private void validateVipOfLoadBalancer(int vipIpVersion, String vipUuid) {
        List<String> useFor = Q.New(VipNetworkServicesRefVO.class).select(VipNetworkServicesRefVO_.serviceType).eq(VipNetworkServicesRefVO_.vipUuid, vipUuid).listValues();
        if(useFor != null && !useFor.isEmpty()){
            VipUseForList useForList = new VipUseForList(useFor);
            if(!useForList.validateNewAdded(LoadBalancerConstants.LB_NETWORK_SERVICE_TYPE_STRING)){
                throw new ApiMessageInterceptionException(argerr(ORG_ZSTACK_NETWORK_SERVICE_LB_10033, "the vip[uuid:%s] has been occupied other network service entity[%s]", vipUuid, useForList.toString()));
            }
        }

        /* the vip can not the first of the last ip of the cidr */
        VipVO vipVO = dbf.findByUuid(vipUuid, VipVO.class);
        if (IPv6Constants.IPv4 == vipIpVersion) {
            if (NetworkUtils.isIpv4Address(vipVO.getIp())) {
                AddressPoolVO addressPoolVO = dbf.findByUuid(vipVO.getIpRangeUuid(), AddressPoolVO.class);
                if (addressPoolVO == null) {
                    return;
                }

                SubnetUtils utils = new SubnetUtils(addressPoolVO.getNetworkCidr());
                SubnetUtils.SubnetInfo subnet = utils.getInfo();
                String firstIp = NetworkUtils.longToIpv4String(NetworkUtils.ipv4StringToLong(subnet.getLowAddress()) - 1);
                String lastIp = NetworkUtils.longToIpv4String(NetworkUtils.ipv4StringToLong(subnet.getHighAddress()) + 1);
                if (vipVO.getIp().equals(firstIp) || vipVO.getIp().equals(lastIp)) {
                    throw new ApiMessageInterceptionException(argerr(ORG_ZSTACK_NETWORK_SERVICE_LB_10034, "Load balancer VIP [%s] cannot be the first or the last IP of the CIDR with the public address pool type", vipVO.getIp()));
                }
            } else {
                throw new ApiMessageInterceptionException(argerr(ORG_ZSTACK_NETWORK_SERVICE_LB_10035, "cloud not create loadbalancer, because param vipUuid point to VIP[%s] is not ipv4 VIP", vipVO.getUuid()));
            }
        } else if (IPv6Constants.IPv6 == vipIpVersion) {
            if (!IPv6NetworkUtils.isIpv6Address(vipVO.getIp())) {
                throw new ApiMessageInterceptionException(argerr(ORG_ZSTACK_NETWORK_SERVICE_LB_10036, "cloud not create loadbalancer, because param ipv6VipUuid point to VIP[%s] is not ipv6 VIP", vipVO.getUuid()));
            }
        }
    }

    private boolean validateIpRange(String startIp, String endIp) {
        if (NetworkUtils.isIpv4Address(startIp) && !NetworkUtils.isIpv4Address(endIp)) {
            return false;
        }

        if (IPv6NetworkUtils.isIpv6Address(startIp) && !IPv6NetworkUtils.isIpv6Address(endIp)) {
            return false;
        }

        try {
            if (NetworkUtils.isIpv4Address(startIp)) {
                NetworkUtils.validateIpRange(startIp, endIp);
            } else {
                //IPv6NetworkUtils.validateIpRange(startIp, endIp);
            }
            return true;
        } catch (IllegalArgumentException e) {
            return false;
        }
    }

    private void validateIp(String ips, AccessControlListVO acl) {
        DebugUtils.Assert(acl != null, "the invalide null AccessControlListVO");
        Integer ipVer = acl.getIpVersion();
        if (!ipVer.equals(IPv6Constants.IPv4)) {
            throw new ApiMessageInterceptionException(argerr(ORG_ZSTACK_NETWORK_SERVICE_LB_10037, "operation failure, not support the ip version %d", ipVer));
        }
        try {
            RangeSet<Long> ipRanges = IpRangeSet.listAllRanges(ips);
            String[] ipcount = ips.split(IP_SPLIT);
            if (ipRanges.asRanges().size() < ipcount.length) {
                throw new ApiMessageInterceptionException(argerr(ORG_ZSTACK_NETWORK_SERVICE_LB_10038, "operation failure, duplicate/overlap ip entry in %s of accesscontrol list group:%s", ips, acl.getUuid()));
            }
            for (Range<Long> range : ipRanges.asRanges()) {
                final Range<Long> frange = ContiguousSet.create(range, DiscreteDomain.longs()).range();
                String startIp = NetworkUtils.longToIpv4String(frange.lowerEndpoint());
                String endIp = NetworkUtils.longToIpv4String(frange.upperEndpoint());
                if (!validateIpRange(startIp, endIp)) {
                    throw new ApiMessageInterceptionException(argerr(ORG_ZSTACK_NETWORK_SERVICE_LB_10039, "operation failure, ip format only supports ip/iprange/cidr, but find %s", ips));
                }
                ipRanges.asRanges().stream().forEach(r -> {
                    if (!frange.equals(r) && NetworkUtils.isIpv4RangeOverlap(startIp, endIp, NetworkUtils.longToIpv4String(r.lowerEndpoint()), NetworkUtils.longToIpv4String(r.upperEndpoint()))) {
                        throw new ApiMessageInterceptionException(argerr(ORG_ZSTACK_NETWORK_SERVICE_LB_10040, "ip range[%s, %s] is overlap with start ip:%s, end ip: %s of access-control-list group:%s",
                                startIp, endIp, NetworkUtils.longToIpv4String(r.lowerEndpoint()), NetworkUtils.longToIpv4String(r.upperEndpoint()), acl.getUuid()));
                    }
                });
            }

        } catch (IllegalArgumentException e) {
            throw new ApiMessageInterceptionException(argerr(ORG_ZSTACK_NETWORK_SERVICE_LB_10041, "Invalid rule expression, the detail: %s", e.getMessage()));
        }

    }

    private void validateAcl(List<String> newAclUuids, List<String> oriAclUuids, String lbUuid) {
        LoadBalancerVO lb = Q.New(LoadBalancerVO.class).eq(LoadBalancerVO_.uuid, lbUuid).find();
        VipVO vip = Q.New(VipVO.class).eq(VipVO_.uuid, lb.getVipUuid()).find();

        List<AccessControlListVO> acls = Q.New(AccessControlListVO.class)
                                          .in(AccessControlListVO_.uuid, newAclUuids).list();
        if (!acls.isEmpty()) {
            /*check if the ip version is same*/
            List<String> aclUuids = acls.stream().filter(acl -> !acl.getIpVersion().equals(NetworkUtils.getIpversion(vip.getIp()))).map(AccessControlListVO::getUuid).collect(Collectors.toList());
            if (!aclUuids.isEmpty()) {
                throw new ApiMessageInterceptionException(argerr(ORG_ZSTACK_NETWORK_SERVICE_LB_10042, "Can't attach the type access-control-list group[%s] whose ip version is different with LoadBalancer[%s]", aclUuids, lbUuid));
            }

            List<AccessControlListVO> allAcl = acls;
            if ( !oriAclUuids.isEmpty()) {
                List<AccessControlListVO> attached = Q.New(AccessControlListVO.class).in(AccessControlListVO_.uuid, oriAclUuids).list();
                allAcl.addAll(attached);
            }
            /*check all the ip entry not overlap include with each other*/
            for (AccessControlListVO acl : acls) {
                if (acl.getEntries().isEmpty()) {
                    continue;
                }
                List<String> ipentries = acl.getEntries().stream().map(AccessControlListEntryVO::getIpEntries).collect(Collectors.toList());
                for (AccessControlListVO acl2 : allAcl) {
                    if ( acl.getUuid().equals(acl2.getUuid())) {
                        continue;
                    }
                    if (acl2.getEntries().isEmpty()) {
                        continue;
                    }
                    List<String> ipentries2 = acl2.getEntries().stream().map(AccessControlListEntryVO::getIpEntries).collect(Collectors.toList());
                    ipentries2.addAll(ipentries);
                    validateIp(StringUtils.join(ipentries2.toArray(), ','), acl2);
                }
            }
        }
    }

    private void validate(APIAddAccessControlListEntryMsg msg) {
        List<String> listenerUuids = Q.New(LoadBalancerListenerACLRefVO.class).select(LoadBalancerListenerACLRefVO_.listenerUuid)
                                    .eq(LoadBalancerListenerACLRefVO_.aclUuid, msg.getAclUuid()).listValues();
        if (listenerUuids.isEmpty()) {
            return;
        }

        List<String> aclUuids = Q.New(LoadBalancerListenerACLRefVO.class).select(LoadBalancerListenerACLRefVO_.aclUuid)
                                 .in(LoadBalancerListenerACLRefVO_.listenerUuid, listenerUuids).listValues();
        if (aclUuids.isEmpty()) {
            return;
        }
        List<AccessControlListVO> acls = Q.New(AccessControlListVO.class).in(AccessControlListVO_.uuid, aclUuids).list();

        for (AccessControlListVO acl : acls) {
            if (acl.getEntries().isEmpty()) {
                continue;
            }
            List<String> ipentries = acl.getEntries().stream().filter(entry -> entry.getType().equals(AclEntryType.IpEntry.toString())).map(AccessControlListEntryVO::getIpEntries).collect(Collectors.toList());
            ipentries.add(msg.getEntries());
            validateIp(StringUtils.join(ipentries.toArray(), ','), acl);
        }
    }

    private void validate(APIAddAccessControlListRedirectRuleMsg msg) {
        List<String> listenerUuids = Q.New(LoadBalancerListenerACLRefVO.class).select(LoadBalancerListenerACLRefVO_.listenerUuid)
                .eq(LoadBalancerListenerACLRefVO_.aclUuid, msg.getAclUuid()).listValues();
        if (listenerUuids.isEmpty()) {
            return;
        }

        List<String> aclUuids = Q.New(LoadBalancerListenerACLRefVO.class).select(LoadBalancerListenerACLRefVO_.aclUuid)
                .in(LoadBalancerListenerACLRefVO_.listenerUuid, listenerUuids).listValues();
        if (aclUuids.isEmpty()) {
            return;
        }
        List<AccessControlListVO> acls = Q.New(AccessControlListVO.class).in(AccessControlListVO_.uuid, aclUuids).list();

        for (AccessControlListVO acl : acls) {
            if (acl.getEntries().isEmpty()) {
                continue;
            }
            Set<AccessControlListEntryVO> aclEntries = acl.getEntries();
            for (AccessControlListEntryVO aclEntry : aclEntries) {
                if (StringDSL.equals(msg.getDomain(), aclEntry.getDomain())) {
                    if (StringDSL.equals(msg.getUrl(), aclEntry.getUrl())) {
                        throw new ApiMessageInterceptionException(argerr(ORG_ZSTACK_NETWORK_SERVICE_LB_10043, "domian[%s], url[%s] duplicate/overlap redirect rule with access-control-list group:%s", aclEntry.getDomain(), aclEntry.getUrl(), acl.getUuid()));
                    }
                }
            }
        }
    }

    @Transactional(readOnly = true)
    private void validate(APIAddAccessControlListToLoadBalancerMsg msg) {
        List<String> aclEntriesType = SQL.New("select aclEntry.type from AccessControlListEntryVO aclEntry where" +
                " aclEntry.aclUuid in (:aclUuids)")
                .param("aclUuids", msg.getAclUuids())
                .list();

        if (msg.getAclType().equals(LoadBalancerAclType.redirect.toString())) {
            if (!aclEntriesType.isEmpty()) {
                boolean ipEntryExsit = aclEntriesType.stream().anyMatch(entry -> entry.equals(AclEntryType.IpEntry.toString()));
                if (ipEntryExsit) {
                    throw new ApiMessageInterceptionException(argerr(ORG_ZSTACK_NETWORK_SERVICE_LB_10044, "access-control-list groups[uuid:%s] use to redirect, but there some access-control-list not has redirect rule but ip entry", msg.getAclUuids()));
                }
            }

            if (msg.getServerGroupUuids() == null || msg.getServerGroupUuids().isEmpty()) {
                throw new ApiMessageInterceptionException(argerr(ORG_ZSTACK_NETWORK_SERVICE_LB_10045, "redirect access-control-list groups[uuid:%s] cannot only attach to load balancer listener, must assign server group", msg.getAclUuids()));
            }

            String protocol = Q.New(LoadBalancerListenerVO.class).select(LoadBalancerListenerVO_.protocol).eq(LoadBalancerListenerVO_.uuid, msg.getListenerUuid()).findValue();
            if (StringUtils.isBlank(protocol) || (!protocol.equals(LB_PROTOCOL_HTTPS) && !protocol.equals(LB_PROTOCOL_HTTP))) {
                throw new ApiMessageInterceptionException(argerr(ORG_ZSTACK_NETWORK_SERVICE_LB_10046, "access-control-list groups[uuid:%s] attach to load balancer listener[uuid:%s] not https or http", msg.getAclUuids(), msg.getListenerUuid()));
            }

            /*filter the server group own acl and server group not attach to listen*/
            //if server group not attach listener, ignore it
            List<String> sgUuids = Q.New(LoadBalancerListenerServerGroupRefVO.class).eq(LoadBalancerListenerServerGroupRefVO_.listenerUuid, msg.getListenerUuid()).select(LoadBalancerListenerServerGroupRefVO_.serverGroupUuid).listValues();
            List<String> newSgUuids = msg.getServerGroupUuids().stream().filter(sg -> sgUuids.contains(sg)).collect(Collectors.toList());
            if (newSgUuids.isEmpty()) {
                throw new ApiMessageInterceptionException(argerr(ORG_ZSTACK_NETWORK_SERVICE_LB_10047, "server group[%s] not attach to load balancer listener[%s]", msg.getServerGroupUuids(), msg.getListenerUuid()));
            }
            msg.setServerGroupUuids(newSgUuids);

            String lbUuid = Q.New(LoadBalancerListenerVO.class).select(LoadBalancerListenerVO_.loadBalancerUuid).eq(LoadBalancerListenerVO_.uuid, msg.getListenerUuid()).findValue();
            msg.setLoadBalancerUuid(lbUuid);

            //check if exist duplicate rule
            List<String> aclTmp = Q.New(AccessControlListEntryVO.class).in(AccessControlListEntryVO_.aclUuid, msg.getAclUuids()).select(AccessControlListEntryVO_.aclUuid).eq(AccessControlListEntryVO_.type, AclEntryType.RedirectRule.toString()).listValues();
            List<String> aclOwnRedirectRuleUuids = msg.getAclUuids().stream().filter(aclUuid -> aclTmp.contains(aclUuid)).collect(Collectors.toList());
            if (aclOwnRedirectRuleUuids.isEmpty()) {
                throw new ApiMessageInterceptionException(argerr(ORG_ZSTACK_NETWORK_SERVICE_LB_10048, "access-control-list groups[uuid:%s] has no redirect rule", msg.getAclUuids()));
            }
            msg.setAclUuids(aclOwnRedirectRuleUuids);

            List<LoadBalancerListenerACLRefVO> refVOs = Q.New(LoadBalancerListenerACLRefVO.class).in(LoadBalancerListenerACLRefVO_.aclUuid, msg.getAclUuids()).eq(LoadBalancerListenerACLRefVO_.type, LoadBalancerAclType.redirect).list();
            for (LoadBalancerListenerACLRefVO ref : refVOs) {
                //when acl is used to redirect, only can attach to one listener
                if (!ref.getListenerUuid().equals(msg.getListenerUuid())) {
                    msg.getAclUuids().remove(ref.getAclUuid());
                }
            }

            if (msg.getAclUuids().isEmpty()) {
                throw new ApiMessageInterceptionException(argerr(ORG_ZSTACK_NETWORK_SERVICE_LB_10049, "access-control-list groups[uuid:%s] has attach to another load balancer listener[uuid:%s]", msg.getAclUuids(), msg.getListenerUuid()));
            }

            List<String> aclUuids = Q.New(LoadBalancerListenerACLRefVO.class).eq(LoadBalancerListenerACLRefVO_.listenerUuid, msg.getListenerUuid())
                    .eq(LoadBalancerListenerACLRefVO_.type, LoadBalancerAclType.redirect).select(LoadBalancerListenerACLRefVO_.aclUuid).listValues();
            int size = aclUuids.stream().distinct().collect(Collectors.toList()).size();

            if (!aclUuids.isEmpty()) {

                List<String> newAclUuids = msg.getAclUuids().stream().filter(aclUuid -> !aclUuids.contains(aclUuid)).collect(Collectors.toList());
                if (!newAclUuids.isEmpty()) {
                    if (newAclUuids.size() + size > LoadBalancerGlobalConfig.ACL_REDIRECT_MAX_COUNT.value(Long.class)) {
                        throw new ApiMessageInterceptionException(argerr(ORG_ZSTACK_NETWORK_SERVICE_LB_10050, "the load balancer listener[uuid:%s] can't  attach more than %d redirect rule access-control-list groups", msg.getListenerUuid(), LoadBalancerGlobalConfig.ACL_REDIRECT_MAX_COUNT.value(Long.class)));
                    }

                    //check if exist duplicate rule
                    List<AccessControlListEntryVO> aclEntries = Q.New(AccessControlListEntryVO.class).in(AccessControlListEntryVO_.aclUuid, aclUuids).eq(AccessControlListEntryVO_.type, AclEntryType.RedirectRule.toString()).list();
                    if (aclEntries.isEmpty()) {
                        return;
                    }

                    List<AccessControlListEntryVO> newAclEntries = Q.New(AccessControlListEntryVO.class).in(AccessControlListEntryVO_.aclUuid, newAclUuids).eq(AccessControlListEntryVO_.type, AclEntryType.RedirectRule.toString()).list();
                    if (newAclEntries.isEmpty()) {
                        return;
                    }

                    List<String> redireRuleExistAclUuid = new ArrayList<>();
                    for (AccessControlListEntryVO newAclEntry : newAclEntries) {
                        for (AccessControlListEntryVO aclEntry : aclEntries) {
                            if (StringDSL.equals(newAclEntry.getDomain(), aclEntry.getDomain())) {
                                if (StringDSL.equals(newAclEntry.getUrl(), aclEntry.getUrl())) {
                                    redireRuleExistAclUuid.add(newAclEntry.getAclUuid());
                                    msg.getAclUuids().remove(newAclEntry.getAclUuid());
                                }
                            }
                        }
                    }
                    if (msg.getAclUuids().isEmpty()) {
                        throw new ApiMessageInterceptionException(argerr(ORG_ZSTACK_NETWORK_SERVICE_LB_10051, "load balancer listener [uuid:%s] had redirect rule of access-control-list groups[uuid:%s]", msg.getListenerUuid(), redireRuleExistAclUuid));
                    }
                }
            } else {
                if (msg.getAclUuids().size() + size > LoadBalancerGlobalConfig.ACL_REDIRECT_MAX_COUNT.value(Long.class)) {
                    throw new ApiMessageInterceptionException(argerr(ORG_ZSTACK_NETWORK_SERVICE_LB_10052, "the load balancer listener[uuid:%s] can't  attach more than %d redirect rule access-control-list groups", msg.getListenerUuid(), LoadBalancerGlobalConfig.ACL_REDIRECT_MAX_COUNT.value(Long.class)));
                }
            }
        } else {
            if (!aclEntriesType.isEmpty()) {
                boolean ipEntryExsit = aclEntriesType.stream().anyMatch(entry -> entry.equals(AclEntryType.RedirectRule.toString()));
                if (ipEntryExsit) {
                    throw new ApiMessageInterceptionException(argerr(ORG_ZSTACK_NETWORK_SERVICE_LB_10053, "access-control-list groups[uuid:%s] use to %s, but there some access-control-list not has ip entry but redirect rule", msg.getAclType(), msg.getAclUuids()));
                }
            }

            List<LoadBalancerListenerACLRefVO> refVOs = Q.New(LoadBalancerListenerACLRefVO.class).eq(LoadBalancerListenerACLRefVO_.listenerUuid, msg.getListenerUuid()).notEq(LoadBalancerListenerACLRefVO_.type, LoadBalancerAclType.redirect).list();
            if (!refVOs.isEmpty()) {
                /*check if duplicated*/
                List<String> existingAcls = refVOs.stream().filter(vo -> msg.getAclUuids().contains(vo.getAclUuid())).map(vo -> vo.getAclUuid()).collect(Collectors.toList());
                if (!existingAcls.isEmpty()) {
                    throw new ApiMessageInterceptionException(argerr(ORG_ZSTACK_NETWORK_SERVICE_LB_10054, "the access-control-list groups[uuid:%s] are already on the load balancer listener[uuid:%s]", existingAcls, msg.getListenerUuid()));
                }

                /*when use for white list or black list, check if type is same*/
                LoadBalancerAclType type = refVOs.get(0).getType();
                if (!type.equals(LoadBalancerAclType.valueOf(msg.getAclType()))) {
                    throw new ApiMessageInterceptionException(argerr(ORG_ZSTACK_NETWORK_SERVICE_LB_10055, "the load balancer listener[uuid:%s] just only attach the %s type access-control-list group", msg.getListenerUuid(), type.toString()));
                }
            }

            if (msg.getAclUuids().size() + refVOs.size() > LoadBalancerGlobalConfig.ACL_MAX_COUNT.value(Long.class)) {
                throw new ApiMessageInterceptionException(argerr(ORG_ZSTACK_NETWORK_SERVICE_LB_10056, "the load balancer listener[uuid:%s] can't  attach more than %d access-control-list groups", msg.getListenerUuid(), LoadBalancerGlobalConfig.ACL_MAX_COUNT.value(Long.class)));
            }

            String lbUuid = Q.New(LoadBalancerListenerVO.class).select(LoadBalancerListenerVO_.loadBalancerUuid).eq(LoadBalancerListenerVO_.uuid, msg.getListenerUuid()).findValue();
            msg.setLoadBalancerUuid(lbUuid);

            validateAcl(msg.getAclUuids(), refVOs.stream().map(LoadBalancerListenerACLRefVO::getAclUuid).collect(Collectors.toList()), lbUuid);
        }
    }

    @Transactional(readOnly = true)
    private void validate(APIChangeAccessControlListServerGroupMsg msg) {
        String lbUuid = Q.New(LoadBalancerListenerVO.class).select(LoadBalancerListenerVO_.loadBalancerUuid).eq(LoadBalancerListenerVO_.uuid, msg.getListenerUuid()).findValue();
        msg.setLoadBalancerUuid(lbUuid);


        List<String> sgUuids = Q.New(LoadBalancerListenerServerGroupRefVO.class).eq(LoadBalancerListenerServerGroupRefVO_.listenerUuid, msg.getListenerUuid())
                .select(LoadBalancerListenerServerGroupRefVO_.serverGroupUuid).listValues();
        List<String> newSgUuids = msg.getServerGroupUuids().stream().filter(sg -> sgUuids.contains(sg)).collect(Collectors.toList());

        if (newSgUuids.isEmpty()) {
            throw new ApiMessageInterceptionException(argerr(ORG_ZSTACK_NETWORK_SERVICE_LB_10057, "server group[%s] not attach to load balancer listener[%s]", msg.getServerGroupUuids(), msg.getListenerUuid()));
        }
        msg.setServerGroupUuids(newSgUuids);

        List<LoadBalancerListenerACLRefVO> refVOs = Q.New(LoadBalancerListenerACLRefVO.class).eq(LoadBalancerListenerACLRefVO_.aclUuid, msg.getAclUuid()).eq(LoadBalancerListenerACLRefVO_.type, LoadBalancerAclType.redirect).list();

        for (LoadBalancerListenerACLRefVO ref : refVOs) {
            if (!ref.getListenerUuid().equals(msg.getListenerUuid())) {
                throw new ApiMessageInterceptionException(argerr(ORG_ZSTACK_NETWORK_SERVICE_LB_10058, "acl[%s] not attach to load balancer listener[%s]", msg.getAclUuid(), msg.getListenerUuid()));
            }
        }
    }

    @Transactional(readOnly = true)
    private void validate(APIAddVmNicToLoadBalancerMsg msg) {
        String sql = "select nic.l3NetworkUuid from VmNicVO nic where nic.uuid in (:uuids) group by nic.l3NetworkUuid";
        TypedQuery<String> q = dbf.getEntityManager().createQuery(sql, String.class);
        q.setParameter("uuids", msg.getVmNicUuids());
        Set<String> l3Uuids = new HashSet<>(q.getResultList());
        DebugUtils.Assert(!l3Uuids.isEmpty(), "cannot find the l3Network");

        Set<String> networksAttachedLbService = new HashSet<>(Q.New(NetworkServiceL3NetworkRefVO.class)
                .select(NetworkServiceL3NetworkRefVO_.l3NetworkUuid)
                .in(NetworkServiceL3NetworkRefVO_.l3NetworkUuid, l3Uuids)
                .eq(NetworkServiceL3NetworkRefVO_.networkServiceType, LoadBalancerConstants.LB_NETWORK_SERVICE_TYPE_STRING)
                .listValues());

        l3Uuids.removeAll(networksAttachedLbService);
        if (l3Uuids.size() > 0) {
            throw new ApiMessageInterceptionException(
                    operr(ORG_ZSTACK_NETWORK_SERVICE_LB_10059, "L3 networks[uuids:%s] of the vm nics has no network service[%s] enabled",
                            l3Uuids, LoadBalancerConstants.LB_NETWORK_SERVICE_TYPE_STRING));
        }

        LoadBalancerListenerVO listenerVO = dbf.findByUuid(msg.getListenerUuid(), LoadBalancerListenerVO.class);
        LoadBalancerServerGroupVO groupVO = lbMgr.getDefaultServerGroup(listenerVO);
        if (groupVO != null) {
            List<String> oldL3Uuids = groupVO.getLoadBalancerServerGroupVmNicRefs().stream().map(LoadBalancerServerGroupVmNicRefVO::getVmNicUuid).collect(Collectors.toList());
            for (String nicUuid : msg.getVmNicUuids()) {
                if (oldL3Uuids.contains(nicUuid)) {
                    throw new ApiMessageInterceptionException(operr(ORG_ZSTACK_NETWORK_SERVICE_LB_10060, "could not attach vm nic to load balancer listener, because the vm nic[uuid:%s] are already on the default server group [uuid:%s]", nicUuid, groupVO.getUuid()));
                }
            }
        }

        if (LoadBalancerConstants.BALANCE_ALGORITHM_WEIGHT_ROUND_ROBIN.equals(
                LoadBalancerSystemTags.BALANCER_ALGORITHM.getTokenByResourceUuid(
                        msg.getListenerUuid(), LoadBalancerSystemTags.BALANCER_ALGORITHM_TOKEN))) {
            Map<String, Long> weight = new LoadBalancerWeightOperator().getWeight(msg.getSystemTags());
            CollectionUtils.forEach(msg.getVmNicUuids(), new ForEachFunction<String>() {
                @Override
                public void run(String arg) {
                    if (!weight.containsKey(arg)) {
                        msg.addSystemTag(LoadBalancerSystemTags.BALANCER_WEIGHT.instantiateTag(
                                map(e(LoadBalancerSystemTags.BALANCER_NIC_TOKEN, arg),
                                        e(LoadBalancerSystemTags.BALANCER_WEIGHT_TOKEN, LoadBalancerConstants.BALANCER_WEIGHT_default)))
                        );
                    }
                }
            });
        }

        sql = "select l.loadBalancerUuid from LoadBalancerListenerVO l where l.uuid = :uuid";
        q = dbf.getEntityManager().createQuery(sql, String.class);
        q.setParameter("uuid", msg.getListenerUuid());
        msg.setLoadBalancerUuid(q.getSingleResult());

        // When the load balancer has a VIP configured, the NIC's corresponding IP must be within L3 CIDR
        LoadBalancerVO lbVO = dbf.findByUuid(msg.getLoadBalancerUuid(), LoadBalancerVO.class);
        for (String nicUuid : msg.getVmNicUuids()) {
            VmNicVO nicVO = dbf.findByUuid(nicUuid, VmNicVO.class);
            if (nicVO == null) {
                continue;
            }
            for (UsedIpVO usedIpVO : nicVO.getUsedIps()) {
                if (!IpRangeHelper.isIpOutsideL3NetworkCidr(usedIpVO.getIp(), usedIpVO.getL3NetworkUuid())) {
                    continue;
                }
                if (lbVO.getVipUuid() != null && usedIpVO.getIpVersion() == IPv6Constants.IPv4) {
                    throw new ApiMessageInterceptionException(argerr(ORG_ZSTACK_NETWORK_SERVICE_LB_10176,
                            "cannot add VM NIC[uuid:%s] with IPv4 address[%s] which is outside L3 network CIDR range to load balancer",
                            nicUuid, usedIpVO.getIp()));
                }
                if (lbVO.getIpv6VipUuid() != null && usedIpVO.getIpVersion() == IPv6Constants.IPv6) {
                    throw new ApiMessageInterceptionException(argerr(ORG_ZSTACK_NETWORK_SERVICE_LB_10173,
                            "cannot add VM NIC[uuid:%s] with IPv6 address[%s] which is outside L3 network CIDR range to load balancer",
                            nicUuid, usedIpVO.getIp()));
                }
            }
        }
    }

    private boolean hasTag(APIMessage msg, PatternedSystemTag tag) {
        if (msg.getSystemTags() == null) {
            return false;
        }

        for (String t : msg.getSystemTags()) {
            if (tag.isMatch(t)) {
                return true;
            }
        }
        return false;
    }

    private List<String> getSystemTagTokens(APIMessage msg, PatternedSystemTag tag, String token) {
        List<String> tokens = new ArrayList<>();
        if (msg.getSystemTags() == null) {
            return tokens;
        }

        for (String t : msg.getSystemTags()) {
            if (tag.isMatch(t)) {
                tokens.add(tag.getTokenByTag(t, token));
            }
        }

        return tokens;
    }

    private void insertTagIfNotExisting(APICreateMessage msg, PatternedSystemTag tag, String value) {
        if (!hasTag(msg, tag)) {
            msg.addSystemTag(value);
        }
    }

    private Boolean verifyHttpCode(String httpCode) {
        List<String> codes = Arrays.asList(httpCode.split(","));
        return codes.stream().allMatch(code -> {
            try {
                LoadBalancerConstants.HealthCheckStatusCode.valueOf(code);
                return true;
            } catch (IllegalArgumentException ec) {
                return false;
            }
        });
    }

    private boolean isHealthCheckProtocolNotSupportedByListenerProtocol(String listenerProtocol, String dataPlane, String healthCheckProtocol) {
        boolean isUdpListener = LoadBalancerConstants.LB_PROTOCOL_UDP.equals(listenerProtocol);
        boolean isTcpIpvsListener = isTcpIpvsListener(listenerProtocol, dataPlane);
        boolean isUdpHealthCheck = LoadBalancerConstants.HEALTH_CHECK_TARGET_PROTOCL_UDP.equals(healthCheckProtocol);
        boolean isTcpHealthCheck = LoadBalancerConstants.HEALTH_CHECK_TARGET_PROTOCL_TCP.equals(healthCheckProtocol);
        boolean isNoneHealthCheck = LoadBalancerConstants.HEALTH_CHECK_TARGET_PROTOCL_NONE.equals(healthCheckProtocol);

        if (isUdpListener) {
            return !(isUdpHealthCheck || isTcpHealthCheck || isHttpBasedHealthCheck(healthCheckProtocol) || isNoneHealthCheck);
        }

        if (isTcpIpvsListener) {
            return !(isTcpHealthCheck || isNoneHealthCheck);
        }

        return isUdpHealthCheck || isNoneHealthCheck;
    }

    private String getListenerDataPlane(String listenerUuid) {
        LoadBalancerListenerVO listener = Q.New(LoadBalancerListenerVO.class)
                .eq(LoadBalancerListenerVO_.uuid, listenerUuid)
                .find();
        return listener == null || listener.getDataPlane() == null ? DATA_PLANE_HAPROXY : listener.getDataPlane();
    }

    private boolean isTcpIpvsListener(String listenerProtocol, String dataPlane) {
        return LoadBalancerConstants.LB_PROTOCOL_TCP.equals(listenerProtocol) &&
                DATA_PLANE_IPVS.equals(dataPlane);
    }

    private boolean isTcpIpvsListener(String listenerUuid) {
        LoadBalancerListenerVO listenerVO = Q.New(LoadBalancerListenerVO.class)
                .eq(LoadBalancerListenerVO_.uuid, listenerUuid)
                .find();
        return listenerVO != null && isTcpIpvsListener(listenerVO.getProtocol(),
                listenerVO.getDataPlane() == null ? DATA_PLANE_HAPROXY : listenerVO.getDataPlane());
    }

    private boolean hasTcpIpvsListenerOnServerGroup(String serverGroupUuid) {
        List<String> listenerUuids = Q.New(LoadBalancerListenerServerGroupRefVO.class)
                .select(LoadBalancerListenerServerGroupRefVO_.listenerUuid)
                .eq(LoadBalancerListenerServerGroupRefVO_.serverGroupUuid, serverGroupUuid)
                .listValues();
        return listenerUuids.stream().anyMatch(this::isTcpIpvsListener);
    }

    private boolean hasIpv6ServerIp(String serverGroupUuid) {
        List<String> serverIps = Q.New(LoadBalancerServerGroupServerIpVO.class)
                .select(LoadBalancerServerGroupServerIpVO_.ipAddress)
                .eq(LoadBalancerServerGroupServerIpVO_.serverGroupUuid, serverGroupUuid)
                .listValues();
        return serverIps.stream().anyMatch(IPv6NetworkUtils::isIpv6Address);
    }

    private void validateTcpIpvsDoesNotUseIpv6Vip(LoadBalancerVO lbVO) {
        if (lbVO != null && !StringUtils.isEmpty(lbVO.getIpv6VipUuid())) {
            throw new ApiMessageInterceptionException(
                    operr(ORG_ZSTACK_NETWORK_SERVICE_LB_10180, "tcp ipvs listener doesn't support ipv6 vip"));
        }
    }

    private void validateTcpIpvsDoesNotUseIpv6ServerGroup(LoadBalancerServerGroupVO groupVO) {
        if (groupVO != null && groupVO.getIpVersion() != null && IPv6Constants.IPv6 == groupVO.getIpVersion()) {
            throw new ApiMessageInterceptionException(
                    operr(ORG_ZSTACK_NETWORK_SERVICE_LB_10181, "tcp ipvs listener doesn't support ipv6 server group"));
        }
    }

    private void validateTcpIpvsDoesNotUseIpv6BackendIp(String ipAddress) {
        if (IPv6NetworkUtils.isIpv6Address(ipAddress)) {
            throw new ApiMessageInterceptionException(
                    operr(ORG_ZSTACK_NETWORK_SERVICE_LB_10182, "tcp ipvs listener doesn't support ipv6 backend server ip"));
        }
    }

    private boolean hasHttpHealthCheckParameters(APICreateLoadBalancerListenerMsg msg) {
        return msg.getHealthCheckMethod() != null ||
                msg.getHealthCheckURI() != null ||
                msg.getHealthCheckHttpCode() != null;
    }

    private boolean hasHttpHealthCheckParameters(APIChangeLoadBalancerListenerMsg msg) {
        return msg.getHealthCheckMethod() != null ||
                msg.getHealthCheckURI() != null ||
                msg.getHealthCheckHttpCode() != null;
    }

    private boolean hasEnabledTcpProxyProtocol(String tcpProxyProtocol) {
        return !StringUtils.isEmpty(tcpProxyProtocol) &&
                !DisableLbSupportTcpProxyProtocol.equals(tcpProxyProtocol);
    }

    private void validateTcpIpvsDoesNotUseTcpProxyProtocol(String protocol, String dataPlane, String tcpProxyProtocol) {
        if (isTcpIpvsListener(protocol, dataPlane) && hasEnabledTcpProxyProtocol(tcpProxyProtocol)) {
            throw new ApiMessageInterceptionException(
                    operr(ORG_ZSTACK_NETWORK_SERVICE_LB_10191, "tcp ipvs listener doesn't support tcpProxyProtocol"));
        }
    }

    private boolean isHttpBasedHealthCheck(String healthCheckProtocol) {
        return LoadBalancerConstants.HEALTH_CHECK_TARGET_PROTOCL_HTTP.equals(healthCheckProtocol) ||
                LoadBalancerConstants.HEALTH_CHECK_TARGET_PROTOCL_HTTPS.equals(healthCheckProtocol);
    }

    private String getHealthCheckProtocolFromTarget(String healthCheckTarget) {
        if (healthCheckTarget == null) {
            return null;
        }

        String[] ts = healthCheckTarget.split(":");
        return ts.length == 2 ? ts[0] : null;
    }

    private String getHealthCheckPortFromTarget(String healthCheckTarget) {
        if (healthCheckTarget == null) {
            return null;
        }

        String[] ts = healthCheckTarget.split(":");
        return ts.length == 2 ? ts[1] : null;
    }

    private boolean isNoneHealthCheckTargetWithSpecificPort(String healthCheckTarget) {
        if (healthCheckTarget == null) {
            return false;
        }

        String[] ts = healthCheckTarget.split(":");
        return ts.length == 2 &&
                LoadBalancerConstants.HEALTH_CHECK_TARGET_PROTOCL_NONE.equals(ts[0]) &&
                !"default".equals(ts[1]);
    }

    private boolean isValidHealthCheckProtocolInTarget(String protocol) {
        return LoadBalancerConstants.HEALTH_CHECK_TARGET_PROTOCL_TCP.equals(protocol) ||
                LoadBalancerConstants.HEALTH_CHECK_TARGET_PROTOCL_UDP.equals(protocol) ||
                LoadBalancerConstants.HEALTH_CHECK_TARGET_PROTOCL_HTTP.equals(protocol) ||
                LoadBalancerConstants.HEALTH_CHECK_TARGET_PROTOCL_HTTPS.equals(protocol) ||
                LoadBalancerConstants.HEALTH_CHECK_TARGET_PROTOCL_NONE.equals(protocol);
    }

    private void normalizeChangeHealthCheckTarget(APIChangeLoadBalancerListenerMsg msg) {
        String target = msg.getHealthCheckTarget();
        if (target == null || !target.contains(":")) {
            return;
        }

        String[] ts = target.split(":");
        if (ts.length != 2 || !isValidHealthCheckProtocolInTarget(ts[0])) {
            throw new ApiMessageInterceptionException(
                    argerr(ORG_ZSTACK_NETWORK_SERVICE_LB_10100, "healthCheck target [%s] error, it must be 'default' or number between[1~65535] ",
                            target));
        }

        if (msg.getHealthCheckProtocol() != null && !msg.getHealthCheckProtocol().equals(ts[0])) {
            throw new ApiMessageInterceptionException(
                    operr(ORG_ZSTACK_NETWORK_SERVICE_LB_10179, "the health check protocol [%s] conflicts with health check target [%s]",
                            msg.getHealthCheckProtocol(), target));
        }

        msg.setHealthCheckProtocol(ts[0]);
        msg.setHealthCheckTarget(ts[1]);
    }

    private void validate(APICreateLoadBalancerListenerMsg msg) {
        LoadBalancerVO lbVO = dbf.findByUuid(msg.getLoadBalancerUuid(), LoadBalancerVO.class);

        if (msg.getInstancePort() == null) {
            msg.setInstancePort(msg.getLoadBalancerPort());
        }
        if (msg.getProtocol() == null) {
            msg.setProtocol(LoadBalancerConstants.LB_PROTOCOL_TCP);
        }

        if (msg.getProtocol().equals(LB_PROTOCOL_UDP)) {
            if (!StringUtils.isEmpty(lbVO.getVipUuid()) && !StringUtils.isEmpty(lbVO.getIpv6VipUuid())) {
                throw new ApiMessageInterceptionException(
                        operr(ORG_ZSTACK_NETWORK_SERVICE_LB_10061, "can not create listener because udp listener can not have both ipv4 and ipv6 vip",
                                msg.getProtocol(), msg.getHealthCheckProtocol()));
            }
        }

        if (msg.getDataPlane() == null) {
            msg.setDataPlane(LoadBalancerConstants.DATA_PLANE_HAPROXY);
        }

        if (LoadBalancerConstants.DATA_PLANE_IPVS.equals(msg.getDataPlane())) {
            if (!LB_PROTOCOL_TCP.equals(msg.getProtocol())) {
                throw new ApiMessageInterceptionException(
                        operr(ORG_ZSTACK_NETWORK_SERVICE_LB_10183, "data plane [%s] only supports tcp listener", msg.getDataPlane()));
            }
            validateTcpIpvsDoesNotUseIpv6Vip(lbVO);

            if (msg.getForwardMode() == null) {
                msg.setForwardMode(LoadBalancerConstants.FORWARD_MODE_FULL_NAT);
            }

            List<String> supportedForwardModes = Arrays.asList(
                    LoadBalancerConstants.FORWARD_MODE_FULL_NAT,
                    LoadBalancerConstants.FORWARD_MODE_NAT,
                    LoadBalancerConstants.FORWARD_MODE_DR);
            if (!supportedForwardModes.contains(msg.getForwardMode())) {
                throw new ApiMessageInterceptionException(
                        operr(ORG_ZSTACK_NETWORK_SERVICE_LB_10184, "TCP IPVS only supports forwardMode%s, but got [%s]",
                                supportedForwardModes, msg.getForwardMode()));
            }

        } else {
            if (!LoadBalancerConstants.DATA_PLANE_HAPROXY.equals(msg.getDataPlane())) {
                throw new ApiMessageInterceptionException(
                        operr(ORG_ZSTACK_NETWORK_SERVICE_LB_10185, "invalid dataPlane[%s], valid dataPlanes are [haproxy, ipvs]", msg.getDataPlane()));
            }

            if (msg.getForwardMode() != null) {
                throw new ApiMessageInterceptionException(
                        operr(ORG_ZSTACK_NETWORK_SERVICE_LB_10186, "forwardMode is only supported when dataPlane is ipvs"));
            }
        }
        String dataPlane = msg.getDataPlane();

        List<String> healthCheckTargets = getSystemTagTokens(msg, LoadBalancerSystemTags.HEALTH_TARGET,
                LoadBalancerSystemTags.HEALTH_TARGET_TOKEN);
        if (healthCheckTargets.size() > 1) {
            throw new ApiMessageInterceptionException(
                    operr(ORG_ZSTACK_NETWORK_SERVICE_LB_10177, "only one health check target is allowed, but got %s",
                            healthCheckTargets));
        }
        String healthCheckTarget = healthCheckTargets.isEmpty() ? null : healthCheckTargets.get(0);
        if (isNoneHealthCheckTargetWithSpecificPort(healthCheckTarget)) {
            throw new ApiMessageInterceptionException(
                    operr(ORG_ZSTACK_NETWORK_SERVICE_LB_10178, "the health check target [%s] is invalid, health check protocol none only supports default target",
                            healthCheckTarget));
        }
        String healthCheckProtocolInTarget = getHealthCheckProtocolFromTarget(healthCheckTarget);

        if (msg.getHealthCheckProtocol() == null) {
            if (healthCheckProtocolInTarget != null) {
                msg.setHealthCheckProtocol(healthCheckProtocolInTarget);
            } else if (LoadBalancerConstants.LB_PROTOCOL_UDP.equals(msg.getProtocol())) {
                msg.setHealthCheckProtocol(LoadBalancerConstants.HEALTH_CHECK_TARGET_PROTOCL_UDP);
            } else {
                msg.setHealthCheckProtocol(LoadBalancerConstants.HEALTH_CHECK_TARGET_PROTOCL_TCP);
            }
        } else {
            if (healthCheckProtocolInTarget != null && !healthCheckProtocolInTarget.equals(msg.getHealthCheckProtocol())) {
                throw new ApiMessageInterceptionException(
                        operr(ORG_ZSTACK_NETWORK_SERVICE_LB_10179, "the health check protocol [%s] conflicts with health check target [%s]",
                                msg.getHealthCheckProtocol(), healthCheckTarget));
            }
        }

        if (isTcpIpvsListener(msg.getProtocol(), dataPlane) &&
                (hasHttpHealthCheckParameters(msg) || hasTag(msg, LoadBalancerSystemTags.HEALTH_PARAMETER))) {
            throw new ApiMessageInterceptionException(
                    operr(ORG_ZSTACK_NETWORK_SERVICE_LB_10187, "tcp ipvs listener doesn't support http health check parameters"));
        }
        if (isTcpIpvsListener(msg.getProtocol(), dataPlane) &&
                (msg.getHealthCheckTimeout() != null || hasTag(msg, LoadBalancerSystemTags.HEALTH_TIMEOUT))) {
            throw new ApiMessageInterceptionException(
                    operr(ORG_ZSTACK_NETWORK_SERVICE_LB_10189, "tcp ipvs listener doesn't support healthCheckTimeout"));
        }

        if (isHealthCheckProtocolNotSupportedByListenerProtocol(msg.getProtocol(), dataPlane, msg.getHealthCheckProtocol())) {
            throw new ApiMessageInterceptionException(
                    operr(ORG_ZSTACK_NETWORK_SERVICE_LB_10062, "the listener with protocol [%s] doesn't support this health check:[%s]",
                            msg.getProtocol(), msg.getHealthCheckProtocol()));
        }
        if (isHttpBasedHealthCheck(msg.getHealthCheckProtocol())) {
            if (msg.getHealthCheckURI() == null) {
                throw new ApiMessageInterceptionException(
                        operr(ORG_ZSTACK_NETWORK_SERVICE_LB_10063, "the http health check protocol must be specified its healthy checking parameter healthCheckURI"));
            }

            if (msg.getHealthCheckMethod() == null) {
                msg.setHealthCheckMethod(LoadBalancerConstants.HealthCheckMothod.HEAD.toString());
            }
        }
        if (msg.getHealthCheckHttpCode() != null && !verifyHttpCode(msg.getHealthCheckHttpCode())) {
            throw new ApiMessageInterceptionException(
                    operr(ORG_ZSTACK_NETWORK_SERVICE_LB_10064, "the http health check protocol's expecting code [%s] is invalidate", msg.getHealthCheckHttpCode()));
        }

        if (isHttpBasedHealthCheck(msg.getHealthCheckProtocol())) {
            String expectResult = LoadBalancerConstants.HealthCheckStatusCode.http_2xx.toString();
            if (msg.getHealthCheckHttpCode() != null) {
                expectResult = msg.getHealthCheckHttpCode();
            }
            insertTagIfNotExisting(
                    msg, LoadBalancerSystemTags.HEALTH_PARAMETER,
                    LoadBalancerSystemTags.HEALTH_PARAMETER.instantiateTag(
                            map(e(LoadBalancerSystemTags.HEALTH_PARAMETER_TOKEN, String.format("%s:%s:%s", msg.getHealthCheckMethod(), msg.getHealthCheckURI(), expectResult)))
                    )
            );
        }

        if (msg.getAclUuids() != null) {
            if (msg.getAclUuids().size() > LoadBalancerGlobalConfig.ACL_MAX_COUNT.value(Long.class)) {
                throw new ApiMessageInterceptionException(argerr(ORG_ZSTACK_NETWORK_SERVICE_LB_10065, "Can't attach more than %d access-control-list groups to a listener", LoadBalancerGlobalConfig.ACL_MAX_COUNT.value(Long.class)));
            }
            validateAcl(msg.getAclUuids(),new ArrayList<>(), msg.getLoadBalancerUuid());
        }

        insertTagIfNotExisting(
                msg, LoadBalancerSystemTags.CONNECTION_IDLE_TIMEOUT,
                LoadBalancerSystemTags.CONNECTION_IDLE_TIMEOUT.instantiateTag(
                        map(e(LoadBalancerSystemTags.CONNECTION_IDLE_TIMEOUT_TOKEN, LoadBalancerGlobalConfig.CONNECTION_IDLE_TIMEOUT.value(Long.class)))
                )
        );

        insertTagIfNotExisting(
                msg, LoadBalancerSystemTags.HEALTHY_THRESHOLD,
                LoadBalancerSystemTags.HEALTHY_THRESHOLD.instantiateTag(
                        map(e(LoadBalancerSystemTags.HEALTHY_THRESHOLD_TOKEN, LoadBalancerGlobalConfig.HEALTHY_THRESHOLD.value(Long.class)))
                )
        );

        insertTagIfNotExisting(
                msg, LoadBalancerSystemTags.HEALTH_INTERVAL,
                LoadBalancerSystemTags.HEALTH_INTERVAL.instantiateTag(
                        map(e(LoadBalancerSystemTags.HEALTH_INTERVAL_TOKEN, LoadBalancerGlobalConfig.HEALTH_INTERVAL.value(Long.class)))
                )
        );

        insertTagIfNotExisting(
                msg, LoadBalancerSystemTags.HEALTH_TARGET,
                LoadBalancerSystemTags.HEALTH_TARGET.instantiateTag(
                        map(e(LoadBalancerSystemTags.HEALTH_TARGET_TOKEN,
                                msg.getHealthCheckProtocol() + ":" +
                                        (msg.getHealthCheckTarget() == null ?
                                                LoadBalancerConstants.HEALTH_CHECK_TARGET_DEFAULT :
                                                msg.getHealthCheckTarget())))
                )
        );

        if (!isTcpIpvsListener(msg.getProtocol(), dataPlane)) {
            insertTagIfNotExisting(
                    msg, LoadBalancerSystemTags.HEALTH_TIMEOUT,
                    LoadBalancerSystemTags.HEALTH_TIMEOUT.instantiateTag(
                            map(e(LoadBalancerSystemTags.HEALTH_TIMEOUT_TOKEN,
                                    msg.getHealthCheckTimeout() == null ?
                                            LoadBalancerGlobalConfig.HEALTH_TIMEOUT.value(Long.class) :
                                            msg.getHealthCheckTimeout()))
                    )
            );
        }

        insertTagIfNotExisting(
                msg, LoadBalancerSystemTags.UNHEALTHY_THRESHOLD,
                LoadBalancerSystemTags.UNHEALTHY_THRESHOLD.instantiateTag(
                        map(e(LoadBalancerSystemTags.UNHEALTHY_THRESHOLD_TOKEN, LoadBalancerGlobalConfig.UNHEALTHY_THRESHOLD.value(Long.class)))
                )
        );

        insertTagIfNotExisting(
                msg, LoadBalancerSystemTags.MAX_CONNECTION,
                LoadBalancerSystemTags.MAX_CONNECTION.instantiateTag(
                        map(e(LoadBalancerSystemTags.MAX_CONNECTION_TOKEN, LoadBalancerGlobalConfig.MAX_CONNECTION.value(Long.class)))
                )
        );

        insertTagIfNotExisting(
                msg, LoadBalancerSystemTags.BALANCER_ALGORITHM,
                LoadBalancerSystemTags.BALANCER_ALGORITHM.instantiateTag(
                        map(e(LoadBalancerSystemTags.BALANCER_ALGORITHM_TOKEN, LoadBalancerGlobalConfig.BALANCER_ALGORITHM.value()))
                )
        );

        insertTagIfNotExisting(
                msg, LoadBalancerSystemTags.BALANCER_ACL,
                LoadBalancerSystemTags.BALANCER_ACL.instantiateTag(
                        map(e(LoadBalancerSystemTags.BALANCER_ACL_TOKEN, msg.getAclStatus()))
                )
        );

        insertTagIfNotExisting(
                msg, LoadBalancerSystemTags.NUMBER_OF_PROCESS,
                LoadBalancerSystemTags.NUMBER_OF_PROCESS.instantiateTag(
                        map(e(LoadBalancerSystemTags.NUMBER_OF_PROCESS_TOKEN, LoadBalancerGlobalConfig.NUMBER_OF_PROCESS.value()))
                )
        );


        if (LoadBalancerConstants.LB_PROTOCOL_HTTP.equals(msg.getProtocol()) || LoadBalancerConstants.LB_PROTOCOL_HTTPS.equals(msg.getProtocol())) {
            insertTagIfNotExisting(
                    msg, LoadBalancerSystemTags.HTTP_MODE,
                    LoadBalancerSystemTags.HTTP_MODE.instantiateTag(
                            map(e(LoadBalancerSystemTags.HTTP_MODE_TOKEN, LoadBalancerGlobalConfig.HTTP_MODE.value()))
                    )
            );
        }

        /*can not modify l4's session persistence*/
        if (LoadBalancerConstants.LB_PROTOCOL_UDP.equals(msg.getProtocol()) || LoadBalancerConstants.LB_PROTOCOL_TCP.equals(msg.getProtocol())) {
            for (String tag : msg.getSystemTags()) {
                if (LoadBalancerSystemTags.SESSION_PERSISTENCE.isMatch(tag) || LoadBalancerSystemTags.SESSION_IDLE_TIMEOUT.isMatch(tag) || LoadBalancerSystemTags.COOKIE_NAME.isMatch(tag)) {
                    throw new ApiMessageInterceptionException(argerr(ORG_ZSTACK_NETWORK_SERVICE_LB_10066, "l4[%s] loadBalancer listener[%s] doesn't support assigning session persistence state", msg.getProtocol(),  msg.getName()));
                }
            }
        }

        String algorithm = null, seessionPersistence = null, httpRedirectHttps = null, redirectPort = null, statusCode = null;
        for (String tag : msg.getSystemTags()) {
            if (LoadBalancerSystemTags.BALANCER_ALGORITHM.isMatch(tag)) {
                algorithm = LoadBalancerSystemTags.BALANCER_ALGORITHM.getTokenByTag(tag,
                        LoadBalancerSystemTags.BALANCER_ALGORITHM_TOKEN);
            }
            if (LoadBalancerSystemTags.SESSION_PERSISTENCE.isMatch(tag)) {
                seessionPersistence = LoadBalancerSystemTags.SESSION_PERSISTENCE.getTokenByTag(tag,
                        LoadBalancerSystemTags.SESSION_PERSISTENCE_TOKEN);
            }
            if (LoadBalancerSystemTags.HTTP_REDIRECT_HTTPS.isMatch(tag)) {
                httpRedirectHttps = LoadBalancerSystemTags.HTTP_REDIRECT_HTTPS.getTokenByTag(tag,
                        LoadBalancerSystemTags.HTTP_REDIRECT_HTTPS_TOKEN);
            }
            if (LoadBalancerSystemTags.REDIRECT_PORT.isMatch(tag)) {
                redirectPort = LoadBalancerSystemTags.REDIRECT_PORT.getTokenByTag(tag,
                        LoadBalancerSystemTags.REDIRECT_PORT_TOKEN);
            }
            if (LoadBalancerSystemTags.STATUS_CODE.isMatch(tag)) {
                statusCode = LoadBalancerSystemTags.STATUS_CODE.getTokenByTag(tag,
                        LoadBalancerSystemTags.STATUS_CODE_TOKEN);
            }
            if (LoadBalancerSystemTags.HTTP_COMPRESS_ALGOS.isMatch(tag)) {
                String compressAlgos = LoadBalancerSystemTags.HTTP_COMPRESS_ALGOS.getTokenByTag(tag,
                        LoadBalancerSystemTags.HTTP_COMPRESS_ALGOS_TOKEN);
                if (DisableLbSupportHttpCompressAlgos.equals(compressAlgos)) {
                    throw new ApiMessageInterceptionException(argerr(ORG_ZSTACK_NETWORK_SERVICE_LB_10172,
                            "could not create the loadbalancer listener with systemTag httpCompressAlgos::disable, please remove this tag"));
                }
            }
        }

        if ((redirectPort != null || statusCode != null) && (httpRedirectHttps == null || HttpRedirectHttps.disable.toString().equals(httpRedirectHttps))) {
            throw new ApiMessageInterceptionException(argerr(ORG_ZSTACK_NETWORK_SERVICE_LB_10067, "could not assign redirect port or status code without specifying http redirect https"));
        }

        List<String> validRedirectValues = Arrays.asList("disable", "enable");
        if (httpRedirectHttps != null && !validRedirectValues.contains(httpRedirectHttps)) {
            throw new ApiMessageInterceptionException(argerr(ORG_ZSTACK_NETWORK_SERVICE_LB_10068, "invalid redirect status [%s], it only support %s", httpRedirectHttps, validRedirectValues));
        }

        List<String> validCodeValues = Arrays.asList("301", "302", "303", "307", "308");
        if (statusCode != null && !validCodeValues.contains(statusCode)) {
            throw new ApiMessageInterceptionException(argerr(ORG_ZSTACK_NETWORK_SERVICE_LB_10069, "invalid status code [%s], it only support %s", statusCode, validCodeValues));
        }

        if (HttpRedirectHttps.enable.toString().equals(httpRedirectHttps)) {
            if (!LB_PROTOCOL_HTTP.equals(msg.getProtocol())) {
                throw new ApiMessageInterceptionException(argerr(ORG_ZSTACK_NETWORK_SERVICE_LB_10070, "could not support protocols other than HTTP when specifying http redirect https"));
            }
            if (redirectPort == null) {
                insertTagIfNotExisting(
                        msg, LoadBalancerSystemTags.REDIRECT_PORT,
                        LoadBalancerSystemTags.REDIRECT_PORT.instantiateTag(
                                map(e(LoadBalancerSystemTags.REDIRECT_PORT_TOKEN, LoadBalancerConstants.REDIRECT_PORT_DEFAULT))
                        )
                );
            }
            if (statusCode == null) {
                insertTagIfNotExisting(
                        msg, LoadBalancerSystemTags.STATUS_CODE,
                        LoadBalancerSystemTags.STATUS_CODE.instantiateTag(
                                map(e(LoadBalancerSystemTags.STATUS_CODE_TOKEN, STATUS_CODE_DEFAULT))
                        )
                );
            }
            if (seessionPersistence != null && !LoadBalancerSessionPersistence.disable.toString().equals(seessionPersistence)) {
                throw new ApiMessageInterceptionException(argerr(ORG_ZSTACK_NETWORK_SERVICE_LB_10071, "could not support both HTTP redirect HTTPS and session persistence at the same time"));
            }
        }

        List<String> validPersistenceValues = Arrays.asList("disable", "iphash", "insert", "rewrite");
        if (seessionPersistence != null && !validPersistenceValues.contains(seessionPersistence)) {
            throw new ApiMessageInterceptionException(argerr(ORG_ZSTACK_NETWORK_SERVICE_LB_10072, "invalid session persistence status [%s], it only support %s", seessionPersistence, validPersistenceValues));
        }

        /*can not modify session persistence when the listener algorithm is leastconn except disable*/
        if (LoadBalancerConstants.BALANCE_ALGORITHM_LEAST_CONN.equals(algorithm)) {
            for (String tag : msg.getSystemTags()) {
                if ((!LoadBalancerSessionPersistence.disable.toString().equals(seessionPersistence) && seessionPersistence != null) || LoadBalancerSystemTags.SESSION_IDLE_TIMEOUT.isMatch(tag) || LoadBalancerSystemTags.COOKIE_NAME.isMatch(tag)) {
                    throw new ApiMessageInterceptionException(argerr(ORG_ZSTACK_NETWORK_SERVICE_LB_10073, "loadBalancer[%s] listener[%s] %s algorithm doesn't support assigning session persistence state except assigning disable explicitly", msg.getLoadBalancerUuid(), msg.getName(), algorithm));
                }
            }
            insertTagIfNotExisting(
                    msg, LoadBalancerSystemTags.SESSION_PERSISTENCE,
                    LoadBalancerSystemTags.SESSION_PERSISTENCE.instantiateTag(
                            map(e(LoadBalancerSystemTags.SESSION_PERSISTENCE_TOKEN, LoadBalancerSessionPersistence.disable))
                    )
            );
        }

        /*can not modify session persistence when the listener algorithm is source except iphash*/
        if (LoadBalancerConstants.BALANCE_ALGORITHM_LEAST_SOURCE.equals(algorithm)) {
            for (String tag : msg.getSystemTags()) {
                if ((!LoadBalancerSessionPersistence.iphash.toString().equals(seessionPersistence) && seessionPersistence != null) || LoadBalancerSystemTags.SESSION_IDLE_TIMEOUT.isMatch(tag) || LoadBalancerSystemTags.COOKIE_NAME.isMatch(tag)) {
                    throw new ApiMessageInterceptionException(argerr(ORG_ZSTACK_NETWORK_SERVICE_LB_10074, "loadBalancer[%s] listener[%s] %s algorithm doesn't support assigning session persistence state except assigning iphash explicitly", msg.getLoadBalancerUuid(), msg.getName(), algorithm));
                }
            }
            insertTagIfNotExisting(
                    msg, LoadBalancerSystemTags.SESSION_PERSISTENCE,
                    LoadBalancerSystemTags.SESSION_PERSISTENCE.instantiateTag(
                            map(e(LoadBalancerSystemTags.SESSION_PERSISTENCE_TOKEN, LoadBalancerSessionPersistence.iphash))
                    )
            );
        }
        
        /*modify session persistence when the listener algorithm is roundrobin or weightroundrobin*/
        if (LB_PROTOCOL_HTTP.equals(msg.getProtocol()) || LB_PROTOCOL_HTTPS.equals(msg.getProtocol())) {
            if (LoadBalancerConstants.BALANCE_ALGORITHM_ROUND_ROBIN.equals(algorithm) || LoadBalancerConstants.BALANCE_ALGORITHM_WEIGHT_ROUND_ROBIN.equals(algorithm)) {
                String enableSession = null, timeout = null, cookieName = null, httpMode = null;
                for (String tag : msg.getSystemTags()) {
                    if (LoadBalancerSystemTags.HTTP_MODE.isMatch(tag)) {
                        httpMode = LoadBalancerSystemTags.HTTP_MODE.getTokenByTag(tag,
                                LoadBalancerSystemTags.HTTP_MODE_TOKEN);
                    }
                    if (LoadBalancerSystemTags.SESSION_PERSISTENCE.isMatch(tag)) {
                        enableSession = LoadBalancerSystemTags.SESSION_PERSISTENCE.getTokenByTag(tag,
                                LoadBalancerSystemTags.SESSION_PERSISTENCE_TOKEN);
                        try {
                            LoadBalancerSessionPersistence.valueOf(LoadBalancerSessionPersistence.class, enableSession);
                        } catch (Exception e) {
                            throw new ApiMessageInterceptionException(argerr(ORG_ZSTACK_NETWORK_SERVICE_LB_10075, "invalid session persistence type[%s], it only support %s", enableSession, Arrays.toString(LoadBalancerSessionPersistence.values())));
                        }
                    }
                    if (LoadBalancerSystemTags.SESSION_IDLE_TIMEOUT.isMatch(tag)) {
                        timeout = LoadBalancerSystemTags.SESSION_IDLE_TIMEOUT.getTokenByTag(tag,
                                LoadBalancerSystemTags.SESSION_IDLE_TIMEOUT_TOKEN);
                        if (Long.parseLong(timeout) < LoadBalancerConstants.SESSION_IDLE_TIMEOUT_MIN || Long.parseLong(timeout) > LoadBalancerConstants.SESSION_IDLE_TIMEOUT_MAX) {
                            throw new ApiMessageInterceptionException(argerr(ORG_ZSTACK_NETWORK_SERVICE_LB_10076, "invalid session idle timeout[%s], it must be the number between[%s~%s] ", timeout, LoadBalancerConstants.SESSION_IDLE_TIMEOUT_MIN, LoadBalancerConstants.SESSION_IDLE_TIMEOUT_MAX));
                        }
                    }
                    if (LoadBalancerSystemTags.COOKIE_NAME.isMatch(tag)) {
                        cookieName = LoadBalancerSystemTags.COOKIE_NAME.getTokenByTag(tag,
                                LoadBalancerSystemTags.COOKIE_NAME_TOKEN);
                        if (cookieName.length() > 20) {
                            throw new ApiMessageInterceptionException(argerr(ORG_ZSTACK_NETWORK_SERVICE_LB_10077, "invalid session cookie name[%s], it must be shorter than [%s] characters", cookieName, COOKIE_NAME_MAX));
                        }
                        if (!cookieName.matches(COOKIE_NAME_REGEX)) {
                            throw new ApiMessageInterceptionException(argerr(ORG_ZSTACK_NETWORK_SERVICE_LB_10078, "invalid session cookie name[%s], it must only contains letters, numbers and underscores", cookieName));
                        }
                    }
                    if (enableSession != null && timeout != null && cookieName != null) {
                        throw new ApiMessageInterceptionException(argerr(ORG_ZSTACK_NETWORK_SERVICE_LB_10079, "loadBalancer[%s] listener[%s] doesn't support assigning idle timeout and cookie name at the same time", msg.getLoadBalancerUuid(), msg.getName()));
                    }
                }

                /*can not assign session idle timeout and cookie name without specifying session persistence*/
                if (enableSession == null && (timeout != null || cookieName != null)) {
                    throw new ApiMessageInterceptionException(argerr(ORG_ZSTACK_NETWORK_SERVICE_LB_10080, "loadBalancer[%s] listener[%s] doesn't support assigning idle timeout and cookie name, it must specify session persistence", msg.getLoadBalancerUuid(), msg.getName()));
                }

                if (LoadBalancerSessionPersistence.disable.toString().equals(enableSession) && (timeout != null || cookieName != null)) {
                    throw new ApiMessageInterceptionException(argerr(ORG_ZSTACK_NETWORK_SERVICE_LB_10081, "loadBalancer[%s] listener[%s] doesn't support assigning idle timeout and cookie name when the session persistence is disabled", msg.getLoadBalancerUuid(), msg.getName()));
                }

                if (LoadBalancerSessionPersistence.insert.toString().equals(enableSession) && timeout == null) {
                    insertTagIfNotExisting(
                            msg, LoadBalancerSystemTags.SESSION_IDLE_TIMEOUT,
                            LoadBalancerSystemTags.SESSION_IDLE_TIMEOUT.instantiateTag(
                                    map(e(LoadBalancerSystemTags.SESSION_IDLE_TIMEOUT_TOKEN, LoadBalancerConstants.SESSION_IDLE_TIMEOUT_DEFAULT))
                            )
                    );
                }

                /*can not assign session persistence rewrite without cookie name*/
                if (LoadBalancerSessionPersistence.rewrite.toString().equals(enableSession) && cookieName == null) {
                    throw new ApiMessageInterceptionException(argerr(ORG_ZSTACK_NETWORK_SERVICE_LB_10082, "loadBalancer[%s] listener[%s] doesn't support assigning session persistence rewrite without assigning cookie name", msg.getLoadBalancerUuid(), msg.getName()));
                }

                /*can not assign session persistence idle timeout without insert mode*/
                if (LoadBalancerSessionPersistence.rewrite.toString().equals(enableSession) && timeout != null) {
                    throw new ApiMessageInterceptionException(argerr(ORG_ZSTACK_NETWORK_SERVICE_LB_10083, "loadBalancer[%s] listener[%s] doesn't support assigning session persistence idle timeout without assigning rewrite mode", msg.getLoadBalancerUuid(), msg.getName()));
                }

                /*can not assign session persistence cookie name without rewrite mode*/
                if (LoadBalancerSessionPersistence.insert.toString().equals(enableSession) && cookieName != null) {
                    throw new ApiMessageInterceptionException(argerr(ORG_ZSTACK_NETWORK_SERVICE_LB_10084, "loadBalancer[%s] listener[%s] doesn't support assigning session persistence cookieName without assigning insert mode", msg.getLoadBalancerUuid(), msg.getName()));
                }

            }
            if (LoadBalancerConstants.BALANCE_ALGORITHM_LEAST_SOURCE.equals(algorithm)) {
                for (String tag : msg.getSystemTags()) {
                    if (LoadBalancerSystemTags.SESSION_PERSISTENCE.isMatch(tag)) {
                        String enableSession = LoadBalancerSystemTags.SESSION_PERSISTENCE.getTokenByTag(tag,
                                LoadBalancerSystemTags.SESSION_PERSISTENCE_TOKEN);
                        if (!LoadBalancerSessionPersistence.iphash.toString().equals(enableSession)) {
                            /*can not assign other session persistence with source algorithm*/
                            throw new ApiMessageInterceptionException(argerr(ORG_ZSTACK_NETWORK_SERVICE_LB_10085, "loadBalancer[%s] listener[%s] doesn't support assigning other session persistence when the source balancer algorithm is source", msg.getLoadBalancerUuid(), msg.getName()));
                        }
                    }
                }
            }
            for (String tag : msg.getSystemTags()) {
                if (LoadBalancerSystemTags.SESSION_PERSISTENCE.isMatch(tag)) {
                    String enableSession = LoadBalancerSystemTags.SESSION_PERSISTENCE.getTokenByTag(tag,
                            LoadBalancerSystemTags.SESSION_PERSISTENCE_TOKEN);
                    if (LoadBalancerSessionPersistence.iphash.toString().equals(enableSession)) {
                        if (!LoadBalancerConstants.BALANCE_ALGORITHM_LEAST_SOURCE.equals(algorithm)) {
                            /*can not assign session persistence iphash without source algorithm*/
                            throw new ApiMessageInterceptionException(argerr(ORG_ZSTACK_NETWORK_SERVICE_LB_10086, "loadBalancer[%s] listener[%s] doesn't support assigning session persistence iphash", msg.getLoadBalancerUuid(), msg.getName()));
                        }
                    }
                }
            }
        }

        /*check the validation of systemtags*/
        for (String tag : msg.getSystemTags()) {
            try {
                tagMgr.validateSystemTag(msg.getResourceUuid(), LoadBalancerListenerVO.class.getSimpleName(), tag);
                /*it'd better add this section code into the validateSystemTag function of MAX_CONNECTION.
                * keep the previous version to work and just add it in API intercepter only
                * */
                if (LoadBalancerSystemTags.MAX_CONNECTION.isMatch(tag)) {
                    String s = LoadBalancerSystemTags.MAX_CONNECTION.getTokenByTag(tag,
                            LoadBalancerSystemTags.MAX_CONNECTION_TOKEN);
                    if (Long.parseLong(s) > LoadBalancerConstants.MAX_CONNECTION_LIMIT) {
                        throw new OperationFailureException(argerr(ORG_ZSTACK_NETWORK_SERVICE_LB_10087, "invalid max connection[%s], %s is larger than upper threshold %d", tag, s, LoadBalancerConstants.MAX_CONNECTION_LIMIT));
                    }
                }

                // Match change-API ranges only for new TCP IPVS listeners; preserve other data planes.
                if (isTcpIpvsListener(msg.getProtocol(), dataPlane)) {
                    String value;
                    long min;
                    long max;
                    if (LoadBalancerSystemTags.MAX_CONNECTION.isMatch(tag)) {
                        value = LoadBalancerSystemTags.MAX_CONNECTION.getTokenByTag(tag, LoadBalancerSystemTags.MAX_CONNECTION_TOKEN);
                        min = MAXIMUM_CONNECTION_MIN;
                        max = MAXIMUM_CONNECTION_MAX;
                    } else if (LoadBalancerSystemTags.HEALTH_INTERVAL.isMatch(tag)) {
                        value = LoadBalancerSystemTags.HEALTH_INTERVAL.getTokenByTag(tag, LoadBalancerSystemTags.HEALTH_INTERVAL_TOKEN);
                        min = HEALTH_CHECK_INTERVAL_MIN;
                        max = HEALTH_CHECK_INTERVAL_MAX;
                    } else if (LoadBalancerSystemTags.HEALTHY_THRESHOLD.isMatch(tag)) {
                        value = LoadBalancerSystemTags.HEALTHY_THRESHOLD.getTokenByTag(tag, LoadBalancerSystemTags.HEALTHY_THRESHOLD_TOKEN);
                        min = HEALTH_CHECK_THRESHOLD_MIN;
                        max = HEALTH_CHECK_THRESHOLD_MAX;
                    } else if (LoadBalancerSystemTags.UNHEALTHY_THRESHOLD.isMatch(tag)) {
                        value = LoadBalancerSystemTags.UNHEALTHY_THRESHOLD.getTokenByTag(tag, LoadBalancerSystemTags.UNHEALTHY_THRESHOLD_TOKEN);
                        min = UNHEALTH_CHECK_THRESHOLD_MIN;
                        max = UNHEALTH_CHECK_THRESHOLD_MAX;
                    } else {
                        continue;
                    }

                    long number = Long.parseLong(value);
                    if (number < min || number > max) {
                        throw new OperationFailureException(argerr(ORG_ZSTACK_NETWORK_SERVICE_LB_10195,
                                "invalid tcp ipvs listener system tag[%s], value must be in the range [%d, %d]", tag, min, max));
                    }
                }
            } catch (OperationFailureException oe) {
                ApiMessageInterceptionException ae = new ApiMessageInterceptionException(oe.getErrorCode());
                ae.initCause(oe);
                throw ae;
            }
        }

        SimpleQuery<LoadBalancerListenerVO> q = dbf.createQuery(LoadBalancerListenerVO.class);
        q.select(LoadBalancerListenerVO_.uuid);
        q.add(LoadBalancerListenerVO_.loadBalancerPort, Op.EQ, msg.getLoadBalancerPort());
        q.add(LoadBalancerListenerVO_.loadBalancerUuid, Op.EQ, msg.getLoadBalancerUuid());
        if (LoadBalancerConstants.LB_PROTOCOL_UDP.equals(msg.getProtocol())) {
            q.add(LoadBalancerListenerVO_.protocol, Op.EQ, LoadBalancerConstants.LB_PROTOCOL_UDP);
        } else {
            q.add(LoadBalancerListenerVO_.protocol, Op.IN, Arrays.asList(LoadBalancerConstants.LB_PROTOCOL_TCP, LoadBalancerConstants.LB_PROTOCOL_HTTP,
                    LoadBalancerConstants.LB_PROTOCOL_HTTPS));
        }
        String luuid = q.findValue();
        if (luuid != null) {
            throw new ApiMessageInterceptionException(argerr(ORG_ZSTACK_NETWORK_SERVICE_LB_10088, "conflict loadBalancerPort[%s], a listener[uuid:%s] has used that port", msg.getLoadBalancerPort(), luuid));
        }

        if (msg.getSecurityPolicyType() != null) {
            if (!msg.getProtocol().equals(LB_PROTOCOL_HTTPS)) {
                throw new ApiMessageInterceptionException(operr(ORG_ZSTACK_NETWORK_SERVICE_LB_10089, "the listener with protocol [%s] doesn't support select security policy", msg.getProtocol(), msg.getHealthCheckProtocol()));
            }
        }

        if (!CollectionUtils.isEmpty(msg.getHttpVersions())) {
            if (!LoadBalancerConstants.LB_PROTOCOL_HTTPS.equals(msg.getProtocol())) {
                throw new ApiMessageInterceptionException(
                        argerr(ORG_ZSTACK_NETWORK_SERVICE_LB_10090, "cloud not change the loadbalancer listener, because the listener with protocol [%s] doesn't support select http version:[%s]",
                                msg.getProtocol(), msg.getHttpVersions()));
            }

            if (hasNotSupportedHttpVersion(msg.getHttpVersions())) {
                throw new ApiMessageInterceptionException(
                        argerr(ORG_ZSTACK_NETWORK_SERVICE_LB_10091, "cloud not create the loadbalancer listener, because the listener with protocol https only support http version:[h1, h2]"));
            }

            String httpVersions = String.join(",", msg.getHttpVersions());
            insertTagIfNotExisting(
                    msg, LoadBalancerSystemTags.HTTP_VERSIONS,
                    LoadBalancerSystemTags.HTTP_VERSIONS.instantiateTag(
                            map(e(LoadBalancerSystemTags.HTTP_VERSIONS_TOKEN, httpVersions))
                    )
            );
        }

        if (!StringUtils.isEmpty(msg.getTcpProxyProtocol())) {
            if (!LoadBalancerConstants.LB_PROTOCOL_TCP.equals(msg.getProtocol())) {
                throw new ApiMessageInterceptionException(
                        argerr(ORG_ZSTACK_NETWORK_SERVICE_LB_10092, "cloud not create the loadbalancer listener, because the listener with protocol tcp only support tcp proxy protocol param"));
            }

            if (!LbSupportTcpProxyProtocol.contains(msg.getTcpProxyProtocol())) {
                throw new ApiMessageInterceptionException(
                        argerr(ORG_ZSTACK_NETWORK_SERVICE_LB_10093, "cloud not create the loadbalancer listener, because only support tcp proxy protocol %s", LbSupportTcpProxyProtocol));
            }
            validateTcpIpvsDoesNotUseTcpProxyProtocol(msg.getProtocol(), dataPlane, msg.getTcpProxyProtocol());

            if (!msg.getTcpProxyProtocol().equals(DisableLbSupportTcpProxyProtocol)) {
                insertTagIfNotExisting(
                        msg, LoadBalancerSystemTags.TCP_PROXYPROTOCOL,
                        LoadBalancerSystemTags.TCP_PROXYPROTOCOL.instantiateTag(
                                map(e(LoadBalancerSystemTags.TCP_PROXYPROTOCOL_TOKEN, msg.getTcpProxyProtocol()))
                        )
                );
            }
        }

        if (!CollectionUtils.isEmpty(msg.getHttpCompressAlgos())) {
            if (!LoadBalancerConstants.LB_PROTOCOL_HTTPS.equals(msg.getProtocol()) && !LB_PROTOCOL_HTTP.equals(msg.getProtocol())) {
                throw new ApiMessageInterceptionException(
                        argerr(ORG_ZSTACK_NETWORK_SERVICE_LB_10094, "cloud not create the loadbalancer listener, because the listener with protocol [%s] doesn't support compress content",
                                msg.getProtocol(), msg.getHttpVersions()));
            }

            if (hasNotSupportedHttpCompressAlgos(msg.getHttpCompressAlgos())) {
                throw new ApiMessageInterceptionException(
                        argerr(ORG_ZSTACK_NETWORK_SERVICE_LB_10095, "cloud not create the loadbalancer listener, because only support compress algos[%s]", LbSupportHttpCompressAlgos));
            }

            if (!msg.getHttpCompressAlgos().contains(DisableLbSupportHttpCompressAlgos)) {
                insertTagIfNotExisting(
                        msg, LoadBalancerSystemTags.HTTP_COMPRESS_ALGOS,
                        LoadBalancerSystemTags.HTTP_COMPRESS_ALGOS.instantiateTag(
                                map(e(LoadBalancerSystemTags.HTTP_COMPRESS_ALGOS_TOKEN, String.join(" ", msg.getHttpCompressAlgos())))
                        )
                );
            }
        }
    }

    private void validate(APIDeleteLoadBalancerListenerMsg msg) {
        SimpleQuery<LoadBalancerListenerVO> q = dbf.createQuery(LoadBalancerListenerVO.class);
        q.select(LoadBalancerListenerVO_.loadBalancerUuid);
        q.add(LoadBalancerListenerVO_.uuid, Op.EQ, msg.getUuid());
        String lbUuid = q.findValue();
        if (lbUuid == null) {
            throw new CloudRuntimeException(String.format("cannot find load balancer uuid of LoadBalancerListenerVO[uuid:%s]", msg.getUuid()));
        }

        msg.setLoadBalancerUuid(lbUuid);
    }
    private void validate(APIUpdateLoadBalancerListenerMsg msg) {
        String loadBalancerUuid = Q.New(LoadBalancerListenerVO.class).
                select(LoadBalancerListenerVO_.loadBalancerUuid).
                eq(LoadBalancerListenerVO_.uuid,msg.
                        getLoadBalancerListenerUuid()).findValue();
        msg.setLoadBalancerUuid(loadBalancerUuid);
        bus.makeTargetServiceIdByResourceUuid(msg, LoadBalancerConstants.SERVICE_ID, loadBalancerUuid);
    }

    private void validate(APIAddCertificateToLoadBalancerListenerMsg msg) {
        LoadBalancerListenerVO vo = dbf.findByUuid(msg.getListenerUuid(), LoadBalancerListenerVO.class);
        if (!vo.getProtocol().equals(LoadBalancerConstants.LB_PROTOCOL_HTTPS)) {
            throw new ApiMessageInterceptionException(argerr(ORG_ZSTACK_NETWORK_SERVICE_LB_10096, "loadbalancer listener with type %s does not need certificate", vo.getProtocol()));
        }

        if (Q.New(LoadBalancerListenerCertificateRefVO.class).eq(LoadBalancerListenerCertificateRefVO_.listenerUuid, msg.getListenerUuid()).isExists()) {
            throw new ApiMessageInterceptionException(argerr(ORG_ZSTACK_NETWORK_SERVICE_LB_10097, "loadbalancer listener [uuid:%s] already had certificate[uuid:%s]",
                     msg.getListenerUuid(),msg.getCertificateUuid()));
        }

        msg.setLoadBalancerUuid(vo.getLoadBalancerUuid());
    }

    private void validate(APIRemoveCertificateFromLoadBalancerListenerMsg msg) {
        if (!Q.New(LoadBalancerListenerCertificateRefVO.class).eq(LoadBalancerListenerCertificateRefVO_.listenerUuid, msg.getListenerUuid())
                .eq(LoadBalancerListenerCertificateRefVO_.certificateUuid, msg.getCertificateUuid()).isExists()) {
            throw new ApiMessageInterceptionException(argerr(ORG_ZSTACK_NETWORK_SERVICE_LB_10098, "certificate [uuid:%s] is not added to loadbalancer listener [uuid:%s]",
                    msg.getCertificateUuid(), msg.getListenerUuid()));
        }

        LoadBalancerListenerVO vo = dbf.findByUuid(msg.getListenerUuid(), LoadBalancerListenerVO.class);
        msg.setLoadBalancerUuid(vo.getLoadBalancerUuid());
    }

    private void validate(APIChangeLoadBalancerListenerMsg msg) {
        if (msg.getForwardMode() != null) {
            throw new ApiMessageInterceptionException(
                    operr(ORG_ZSTACK_NETWORK_SERVICE_LB_10188, "forwardMode cannot be changed after load balancer listener is created"));
        }

        normalizeChangeHealthCheckTarget(msg);
        String target = msg.getHealthCheckTarget();
        if (target != null) {
            if (!LoadBalancerConstants.HEALTH_CHECK_TARGET_DEFAULT.equals(target)) {
                try {
                    int port = Integer.parseInt(target);
                    if (port < 1 || port > 65535) {
                        throw new ApiMessageInterceptionException(argerr(ORG_ZSTACK_NETWORK_SERVICE_LB_10099, "healthCheck target [%s] error, it must be 'default' or number between[1~65535] ",
                                target));
                    }
                } catch (Exception e) {
                    throw new ApiMessageInterceptionException(argerr(ORG_ZSTACK_NETWORK_SERVICE_LB_10100, "healthCheck target [%s] error, it must be 'default' or number between[1~65535] ",
                            target));
                }
            }
        }

        LoadBalancerListenerVO listener = Q.New(LoadBalancerListenerVO.class).
                eq(LoadBalancerListenerVO_.uuid,msg.getUuid())
                .find();

        if ((msg.getRedirectPort() != null || msg.getStatusCode() != null) && (msg.getHttpRedirectHttps() == null || HttpRedirectHttps.disable.toString().equals(msg.getHttpRedirectHttps()))) {
            throw new ApiMessageInterceptionException(argerr(ORG_ZSTACK_NETWORK_SERVICE_LB_10101, "could not assign redirect port or status code without specifying http redirect https"));
        }

        if (HttpRedirectHttps.enable.toString().equals(msg.getHttpRedirectHttps())) {
            if (!LB_PROTOCOL_HTTP.equals(listener.getProtocol())) {
                throw new ApiMessageInterceptionException(argerr(ORG_ZSTACK_NETWORK_SERVICE_LB_10102, "could not support protocols other than HTTP when specifying http redirect https"));
            }

            if (msg.getRedirectPort() == null) {
               msg.setRedirectPort(REDIRECT_PORT_DEFAULT);
            }

            if (msg.getStatusCode() == null) {
                msg.setStatusCode(STATUS_CODE_DEFAULT);
            }

            Boolean sessionPersistence = Q.New(SystemTagVO.class).eq(SystemTagVO_.resourceType, LoadBalancerListenerVO.class.getSimpleName())
                    .in(SystemTagVO_.tag, Arrays.asList("sessionPersistence::rewrite", "sessionPersistence::insert", "sessionPersistence::iphash"))
                    .eq(SystemTagVO_.resourceUuid, listener.getUuid()).isExists();
            if (sessionPersistence || (msg.getSessionPersistence() != null && !LoadBalancerSessionPersistence.disable.toString().equals(msg.getSessionPersistence()))) {
                throw new ApiMessageInterceptionException(argerr(ORG_ZSTACK_NETWORK_SERVICE_LB_10103, "could not support both HTTP redirect HTTPS and session persistence at the same time"));
            }
        }

        /*can not modify l4's session persistence*/
        if (LoadBalancerConstants.LB_PROTOCOL_UDP.equals(listener.getProtocol()) || LoadBalancerConstants.LB_PROTOCOL_TCP.equals(listener.getProtocol())) {
            if (msg.getSessionPersistence() != null || msg.getSessionIdleTimeout() != null || msg.getCookieName() != null) {
                throw new ApiMessageInterceptionException(argerr(ORG_ZSTACK_NETWORK_SERVICE_LB_10104, "l4[%s] loadBalancer listener[%s] doesn't support modifying session persistence state", listener.getProtocol(), listener.getName()));
            }
        }

        /*must assign session persistence rewrite without http-tunnel*/
        if (LoadBalancerConstants.LB_PROTOCOL_HTTP.equals(listener.getProtocol())) {
            Boolean httpRedirectHttps = Q.New(SystemTagVO.class).eq(SystemTagVO_.resourceType, LoadBalancerListenerVO.class.getSimpleName())
                    .eq(SystemTagVO_.tag, "httpRedirectHttps::enable")
                    .eq(SystemTagVO_.resourceUuid, listener.getUuid()).isExists();
            if (httpRedirectHttps && (msg.getSessionPersistence() != null && !LoadBalancerSessionPersistence.disable.toString().equals(msg.getSessionPersistence()))) {
                throw new ApiMessageInterceptionException(argerr(ORG_ZSTACK_NETWORK_SERVICE_LB_10105, "could not support both HTTP redirect HTTPS and session persistence at the same time"));
            }
            if (LoadBalancerSessionPersistence.rewrite.toString().equals(msg.getSessionPersistence()) && msg.getHttpMode() == null) {
                Boolean httpModeTunnel = Q.New(SystemTagVO.class).eq(SystemTagVO_.resourceType, LoadBalancerListenerVO.class.getSimpleName())
                        .eq(SystemTagVO_.tag, "httpMode::http-tunnel")
                        .eq(SystemTagVO_.resourceUuid, listener.getUuid()).isExists();
                if (httpModeTunnel) {
                    throw new ApiMessageInterceptionException(argerr(ORG_ZSTACK_NETWORK_SERVICE_LB_10106, "listener[%s] can not modifying session persistence rewrite when the http mode is http-tunnel", msg.getUuid()));
                }
            }
        }

        /*can not assign session persistence iphash without source algorithm*/
        if (!LoadBalancerConstants.BALANCE_ALGORITHM_LEAST_SOURCE.equals(msg.getBalancerAlgorithm()) && LoadBalancerSessionPersistence.iphash.toString().equals(msg.getSessionPersistence())) {
            throw new ApiMessageInterceptionException(argerr(ORG_ZSTACK_NETWORK_SERVICE_LB_10107, "listener[%s] changes session persistence to iphash, it must specify source balancer algorithm", msg.getUuid()));
        }

        /*can not modify session persistence without specifying balancer algorithm*/
        if (msg.getBalancerAlgorithm() == null && (msg.getSessionPersistence() != null || msg.getSessionIdleTimeout() != null || msg.getCookieName() != null)) {
            throw new ApiMessageInterceptionException(argerr(ORG_ZSTACK_NETWORK_SERVICE_LB_10108, "listener[%s] modifies session persistence, it must specify balancer algorithm", msg.getUuid()));
        }

        /*can not modify session persistence except iphash when the listener algorithm is source*/
        if (LoadBalancerConstants.BALANCE_ALGORITHM_LEAST_SOURCE.equals(msg.getBalancerAlgorithm())) {
            if ((!LoadBalancerSessionPersistence.iphash.toString().equals(msg.getSessionPersistence()) && msg.getSessionPersistence() != null) || msg.getSessionIdleTimeout() != null || msg.getCookieName() != null) {
                throw new ApiMessageInterceptionException(argerr(ORG_ZSTACK_NETWORK_SERVICE_LB_10109, "listener[%s] %s algorithm doesn't support modifying session persistence except assigning iphash explicitly", msg.getUuid(), msg.getBalancerAlgorithm()));
            }
            msg.setSessionPersistence(LoadBalancerSessionPersistence.iphash.toString());
        }

        /*can not modify session persistence except disable when the listener algorithm is leastconn*/
        if (LoadBalancerConstants.BALANCE_ALGORITHM_LEAST_CONN.equals(msg.getBalancerAlgorithm())) {
            if ((!LoadBalancerSessionPersistence.disable.toString().equals(msg.getSessionPersistence()) && msg.getSessionPersistence() != null) || msg.getSessionIdleTimeout() != null || msg.getCookieName() != null) {
                throw new ApiMessageInterceptionException(argerr(ORG_ZSTACK_NETWORK_SERVICE_LB_10110, "listener[%s] %s algorithm doesn't support modifying session persistence except assigning disable explicitly", msg.getUuid(), msg.getBalancerAlgorithm()));
            }
            msg.setSessionPersistence(LoadBalancerSessionPersistence.disable.toString());
        }

        if (BALANCE_ALGORITHM_ROUND_ROBIN.equals(msg.getBalancerAlgorithm()) || BALANCE_ALGORITHM_WEIGHT_ROUND_ROBIN.equals(msg.getBalancerAlgorithm())) {
            /*can not modify session idle timeout and cookie name without specifying session persistence*/
            if (msg.getSessionPersistence() == null && (msg.getSessionIdleTimeout() != null || msg.getCookieName() != null)) {
                throw new ApiMessageInterceptionException(argerr(ORG_ZSTACK_NETWORK_SERVICE_LB_10111, "listener[%s] doesn't support modifying idle timeout and cookie name, it must specify session persistence", msg.getUuid()));
            }
            /*can not modify session idle timeout without specifying session persistence insert*/
            if (!LoadBalancerSessionPersistence.insert.toString().equals(msg.getSessionPersistence()) && msg.getSessionIdleTimeout() != null) {
                throw new ApiMessageInterceptionException(argerr(ORG_ZSTACK_NETWORK_SERVICE_LB_10112, "listener[%s] doesn't support modifying idle timeout when the session persistence is not insert", msg.getUuid()));
            }
            /*can not modify session cookie name without specifying session persistence rewrite*/
            if (!LoadBalancerSessionPersistence.rewrite.toString().equals(msg.getSessionPersistence()) && msg.getCookieName() != null) {
                throw new ApiMessageInterceptionException(argerr(ORG_ZSTACK_NETWORK_SERVICE_LB_10113, "listener[%s] doesn't support modifying cookie name when the session persistence is not rewrite", msg.getUuid()));
            }
            /*can not modify session persistence rewrite without modifying session cookie name*/
            if (LoadBalancerSessionPersistence.rewrite.toString().equals(msg.getSessionPersistence()) && msg.getCookieName() == null) {
                throw new ApiMessageInterceptionException(argerr(ORG_ZSTACK_NETWORK_SERVICE_LB_10114, "listener[%s] doesn't support modifying session rewrite without modifying cookie name", msg.getUuid()));
            }
            if (LoadBalancerSessionPersistence.insert.toString().equals(msg.getSessionPersistence()) && msg.getSessionIdleTimeout() == null) {
                msg.setSessionIdleTimeout(LoadBalancerConstants.SESSION_IDLE_TIMEOUT_DEFAULT);
            }

            if (msg.getSessionPersistence() == null && msg.getBalancerAlgorithm() != null) {
                msg.setSessionPersistence(LoadBalancerSessionPersistence.disable.toString());
            }
        }

        Integer timeout = msg.getSessionIdleTimeout();
        if (timeout != null) {
            if (timeout < LoadBalancerConstants.SESSION_IDLE_TIMEOUT_MIN || timeout > LoadBalancerConstants.SESSION_IDLE_TIMEOUT_MAX) {
                throw new ApiMessageInterceptionException(argerr(ORG_ZSTACK_NETWORK_SERVICE_LB_10115, "invalid session idle timeout[%s], it must be the number between[%s~%s]", timeout, LoadBalancerConstants.SESSION_IDLE_TIMEOUT_MIN, LoadBalancerConstants.SESSION_IDLE_TIMEOUT_MAX));
            }
        }

        if (msg.getHealthCheckProtocol() != null && isHttpBasedHealthCheck(msg.getHealthCheckProtocol())) {
            if (msg.getHealthCheckMethod() == null) {
                msg.setHealthCheckMethod(LoadBalancerConstants.HealthCheckMothod.HEAD.toString());
            }
            String tg = LoadBalancerSystemTags.HEALTH_TARGET.getTokenByResourceUuid(msg.getUuid(),
                    LoadBalancerSystemTags.HEALTH_TARGET_TOKEN);
            String[] ts = tg.split(":");
            if (!msg.getHealthCheckProtocol().equals(ts[0]) && msg.getHealthCheckURI() == null) {
                throw new ApiMessageInterceptionException(
                        operr(ORG_ZSTACK_NETWORK_SERVICE_LB_10116, "the http health check protocol must be specified its healthy checking parameter healthCheckURI"));
            }
        }

        if (msg.getHealthCheckHttpCode() != null) {
            if (!verifyHttpCode(msg.getHealthCheckHttpCode())) {
                throw new ApiMessageInterceptionException(
                        operr(ORG_ZSTACK_NETWORK_SERVICE_LB_10117, "the http health check protocol's expecting code [%s] is invalidate", msg.getHealthCheckHttpCode()));
            }
        }

        LoadBalancerListenerVO listenerVO = Q.New(LoadBalancerListenerVO.class).
                                           eq(LoadBalancerListenerVO_.uuid,msg.getLoadBalancerListenerUuid()).find();
        String dataPlane = getListenerDataPlane(msg.getLoadBalancerListenerUuid());

        if (msg.getSecurityPolicyType() != null) {
            if (!listenerVO.getProtocol().equals(LB_PROTOCOL_HTTPS)) {
                throw new ApiMessageInterceptionException(operr(ORG_ZSTACK_NETWORK_SERVICE_LB_10118, "the listener with protocol [%s] doesn't support select security policy", listenerVO.getProtocol(), msg.getHealthCheckProtocol()));
            }
        }

        if (msg.getCertificateUuid() != null && !listenerVO.getProtocol().equals(LB_PROTOCOL_HTTPS)) {
            throw new ApiMessageInterceptionException(argerr(ORG_ZSTACK_NETWORK_SERVICE_LB_10096, "loadbalancer listener with type %s does not need certificate", listenerVO.getProtocol()));
        }

        String healthTarget = LoadBalancerSystemTags.HEALTH_TARGET.getTokenByResourceUuid(msg.getLoadBalancerListenerUuid(),
                LoadBalancerSystemTags.HEALTH_TARGET_TOKEN);
        String currentHealthCheckProtocol = getHealthCheckProtocolFromTarget(healthTarget);
        String currentHealthCheckTarget = getHealthCheckPortFromTarget(healthTarget);
        String effectiveHealthCheckProtocol = msg.getHealthCheckProtocol() == null ? currentHealthCheckProtocol : msg.getHealthCheckProtocol();
        String effectiveHealthCheckTarget;
        if (LoadBalancerConstants.HEALTH_CHECK_TARGET_PROTOCL_NONE.equals(msg.getHealthCheckProtocol()) &&
                msg.getHealthCheckTarget() == null) {
            effectiveHealthCheckTarget = LoadBalancerConstants.HEALTH_CHECK_TARGET_DEFAULT;
        } else {
            effectiveHealthCheckTarget = msg.getHealthCheckTarget() == null ? currentHealthCheckTarget : msg.getHealthCheckTarget();
        }
        if (LoadBalancerConstants.HEALTH_CHECK_TARGET_PROTOCL_NONE.equals(effectiveHealthCheckProtocol) &&
                !LoadBalancerConstants.HEALTH_CHECK_TARGET_DEFAULT.equals(effectiveHealthCheckTarget)) {
            throw new ApiMessageInterceptionException(
                    operr(ORG_ZSTACK_NETWORK_SERVICE_LB_10178, "the health check target [%s] is invalid, health check protocol none only supports default target",
                            effectiveHealthCheckTarget));
        }

        if (isTcpIpvsListener(listenerVO.getProtocol(), dataPlane) && msg.getHealthCheckTimeout() != null) {
            throw new ApiMessageInterceptionException(
                    operr(ORG_ZSTACK_NETWORK_SERVICE_LB_10189, "tcp ipvs listener doesn't support healthCheckTimeout"));
        }
        if (isTcpIpvsListener(listenerVO.getProtocol(), dataPlane) && hasHttpHealthCheckParameters(msg)) {
            throw new ApiMessageInterceptionException(
                    operr(ORG_ZSTACK_NETWORK_SERVICE_LB_10187, "tcp ipvs listener doesn't support http health check parameters"));
        }
        if (msg.getHealthCheckProtocol() != null) {
            if (isHealthCheckProtocolNotSupportedByListenerProtocol(listenerVO.getProtocol(), dataPlane, msg.getHealthCheckProtocol())) {
                throw new ApiMessageInterceptionException(
                        operr(ORG_ZSTACK_NETWORK_SERVICE_LB_10120, "the listener with protocol [%s] doesn't support this health check:[%s]",
                                listenerVO.getProtocol(), msg.getHealthCheckProtocol()));
            }
        }

        if (isHttpBasedHealthCheck(msg.getHealthCheckProtocol())) {
            String[] ts = healthTarget.split(":");
            if (ts.length != 2) {
                throw new OperationFailureException(argerr(ORG_ZSTACK_NETWORK_SERVICE_LB_10119, "invalid health target[%s], the format is targetCheckProtocol:port, for example, tcp:default", target));
            }

            if (!isHttpBasedHealthCheck(ts[0]) && (msg.getHealthCheckMethod() == null || msg.getHealthCheckURI() == null)) {
                throw new ApiMessageInterceptionException(
                        operr(ORG_ZSTACK_NETWORK_SERVICE_LB_10121, "the http health check protocol must be specified its healthy checking parameters including healthCheckMethod and healthCheckURI"));
            }
        }

        if (!CollectionUtils.isEmpty(msg.getHttpVersions())) {
            if (!LoadBalancerConstants.LB_PROTOCOL_HTTPS.equals(listener.getProtocol())) {
                throw new ApiMessageInterceptionException(
                        argerr(ORG_ZSTACK_NETWORK_SERVICE_LB_10122, "cloud not change the loadbalancer listener, because the listener with protocol [%s] doesn't support select http version:[%s]",
                                listenerVO.getProtocol(), msg.getHttpVersions()));
            }

            if (hasNotSupportedHttpVersion(msg.getHttpVersions())) {
                throw new ApiMessageInterceptionException(
                        argerr(ORG_ZSTACK_NETWORK_SERVICE_LB_10123, "cloud not change the loadbalancer listener, because the listener with protocol https only support http version:[%s]", LbSupportHttpVersion));
            }
        }

        if (!StringUtils.isEmpty(msg.getTcpProxyProtocol())) {
            if (!LoadBalancerConstants.LB_PROTOCOL_TCP.equals(listener.getProtocol())) {
                throw new ApiMessageInterceptionException(
                        argerr(ORG_ZSTACK_NETWORK_SERVICE_LB_10124, "cloud not change the loadbalancer listener, because the listener with protocol tcp only support tcp proxy protocol for param"));
            }

            if (!LbSupportTcpProxyProtocol.contains(msg.getTcpProxyProtocol())) {
                throw new ApiMessageInterceptionException(
                        argerr(ORG_ZSTACK_NETWORK_SERVICE_LB_10125, "cloud not change the loadbalancer listener, because only support tcp proxy protocol %s", LbSupportTcpProxyProtocol));
            }
            validateTcpIpvsDoesNotUseTcpProxyProtocol(listenerVO.getProtocol(), dataPlane, msg.getTcpProxyProtocol());
        }

        if (!CollectionUtils.isEmpty(msg.getHttpCompressAlgos())) {
            if (!LoadBalancerConstants.LB_PROTOCOL_HTTPS.equals(listener.getProtocol()) && !LB_PROTOCOL_HTTP.equals(listener.getProtocol())) {
                throw new ApiMessageInterceptionException(
                        argerr(ORG_ZSTACK_NETWORK_SERVICE_LB_10126, "cloud not change the loadbalancer listener, because the listener with protocol [%s] doesn't support compress content",
                                listenerVO.getProtocol(), msg.getHttpVersions()));
            }

            if (hasNotSupportedHttpCompressAlgos(msg.getHttpCompressAlgos())) {
                throw new ApiMessageInterceptionException(
                        argerr(ORG_ZSTACK_NETWORK_SERVICE_LB_10127, "cloud not change the loadbalancer listener, because only support compress algos[%s]", LbSupportHttpCompressAlgos));
            }
        }

        msg.setLoadBalancerUuid(listenerVO.getLoadBalancerUuid());
        bus.makeTargetServiceIdByResourceUuid(msg, LoadBalancerConstants.SERVICE_ID, listenerVO.getLoadBalancerUuid());
    }

    private boolean hasNotSupportedHttpVersion(List<String> httpVersions) {
        if (CollectionUtils.isEmpty(httpVersions)) {
            return false;
        }

        return !new HashSet<>(LbSupportHttpVersion).containsAll(httpVersions);
    }

    private boolean hasNotSupportedHttpCompressAlgos(List<String> httpCompressAlgos) {
        if (CollectionUtils.isEmpty(httpCompressAlgos)) {
            return false;
        }

        return !new HashSet<>(LbSupportHttpCompressAlgos).containsAll(httpCompressAlgos);
    }


    private void validate(APICreateLoadBalancerServerGroupMsg msg){
        isExist(msg.getLoadBalancerUuid());
        if (msg.getIpVersion() == null) {
            msg.setIpVersion(IPv6Constants.IPv4);
        } else if (!msg.getIpVersion().equals(IPv6Constants.IPv4) && !msg.getIpVersion().equals(IPv6Constants.IPv6)) {
            throw new ApiMessageInterceptionException(argerr(ORG_ZSTACK_NETWORK_SERVICE_LB_10128, "invalid ip version[%s], it must be %s or %s", msg.getIpVersion(), IPv6Constants.IPv4, IPv6Constants.IPv6));
        }
    }

    private void validate(APIDeleteLoadBalancerServerGroupMsg msg){
        String loadBalancerUuid = Q.New(LoadBalancerServerGroupVO.class)
                .select(LoadBalancerServerGroupVO_.loadBalancerUuid)
                .eq(LoadBalancerServerGroupVO_.uuid,msg.getUuid())
                .findValue();
        msg.setLoadBalancerUuid(loadBalancerUuid);

        if(Q.New(LoadBalancerVO.class)
                .eq(LoadBalancerVO_.serverGroupUuid,msg.getUuid())
                .isExists()){
            throw new ApiMessageInterceptionException(argerr(ORG_ZSTACK_NETWORK_SERVICE_LB_10129, "could not allow to delete default serverGroup[uuid:%s]",msg.getUuid()));
        }	
    }

    private void validate(APIUpdateLoadBalancerServerGroupMsg msg){
        String loadBalancerUuid = Q.New(LoadBalancerServerGroupVO.class)
                .select(LoadBalancerServerGroupVO_.loadBalancerUuid)
                .eq(LoadBalancerServerGroupVO_.uuid,msg.getUuid())
                .findValue();
        msg.setLoadBalancerUuid(loadBalancerUuid);
    }

    private void validate(APIAddBackendServerToServerGroupMsg msg){
        LoadBalancerServerGroupVO groupVO = dbf.findByUuid(msg.getServerGroupUuid(), LoadBalancerServerGroupVO.class);
        String loadBalancerUuid = Q.New(LoadBalancerServerGroupVO.class)
                .select(LoadBalancerServerGroupVO_.loadBalancerUuid)
                .eq(LoadBalancerServerGroupVO_.uuid, msg.getServerGroupUuid())
                .findValue();
        if (loadBalancerUuid == null ) {
            throw new ApiMessageInterceptionException(argerr(ORG_ZSTACK_NETWORK_SERVICE_LB_10130, "loadbalacerServerGroup [%s] is non-existent", msg.getServerGroupUuid()));
        }
        LoadBalancerVO lbVO = dbf.findByUuid(loadBalancerUuid, LoadBalancerVO.class);

        boolean canAddVmNic = false;
        boolean canAddServerIp = false;

        List<String> usedIps = new ArrayList<>();
        List <String> usedVmNicUuids = Q.New(LoadBalancerServerGroupVmNicRefVO.class)
                .select(LoadBalancerServerGroupVmNicRefVO_.vmNicUuid)
                .eq(LoadBalancerServerGroupVmNicRefVO_.serverGroupUuid,msg.getServerGroupUuid())
                .listValues();
        if(usedVmNicUuids!=null && !usedVmNicUuids.isEmpty()){
            usedIps.addAll(Q.New(VmNicVO.class)
                    .select(VmNicVO_.ip)
                    .in(VmNicVO_.uuid,usedVmNicUuids)
                    .listValues());
        }
        List<String> useServerIps = Q.New(LoadBalancerServerGroupServerIpVO.class)
                .select(LoadBalancerServerGroupServerIpVO_.ipAddress)
                .eq(LoadBalancerServerGroupServerIpVO_.serverGroupUuid,msg.getServerGroupUuid())
                .listValues();
        if(useServerIps!=null && !useServerIps.isEmpty()){
            usedIps.addAll(useServerIps);
        }

        List<Map<String,String>> vmNics = msg.getVmNics();
        List<String> vmNicUuids = new ArrayList<>();
        if(vmNics != null && !vmNics.isEmpty()){
            for(Map<String,String> vmNic:vmNics){
                if(vmNic.containsKey("uuid")){
                    vmNicUuids.add(vmNic.get("uuid"));
                }else{
                    throw new ApiMessageInterceptionException(argerr(ORG_ZSTACK_NETWORK_SERVICE_LB_10131, "could not add backend server vmnic to serverGroup[uuid:%s],because vmnic uuid is null",msg.getServerGroupUuid()));
                }

                boolean isVmNicExist = Q.New(VmNicVO.class)
                        .eq(VmNicVO_.uuid,vmNic.get("uuid"))
                        .isExists();
                if(!isVmNicExist){
                    throw new ApiMessageInterceptionException(argerr(ORG_ZSTACK_NETWORK_SERVICE_LB_10132, "could not add backend server vmnic[uuid:%s] to serverGroup[uuid:%s],because vmnic uuid is not exist",vmNic.get("uuid"),msg.getServerGroupUuid()));
                }

                if(vmNic.containsKey("weight") && vmNic.get("weight")!=null){
                    try{
                        Long vmNicWeight = Long.valueOf(vmNic.get("weight"));
                        if (vmNicWeight < LoadBalancerConstants.BALANCER_WEIGHT_MIN || vmNicWeight > LoadBalancerConstants.BALANCER_WEIGHT_MAX) {
                            throw new ApiMessageInterceptionException(argerr(ORG_ZSTACK_NETWORK_SERVICE_LB_10133, "invalid balancer weight[vimNic:%s,weight:%s], weight is not in the range [%d, %d]",
                                    vmNic.get("uuid"), vmNicWeight, LoadBalancerConstants.BALANCER_WEIGHT_MIN, LoadBalancerConstants.BALANCER_WEIGHT_MAX));
                        }
                    }catch (Exception e) {
                        throw new ApiMessageInterceptionException(argerr(ORG_ZSTACK_NETWORK_SERVICE_LB_10134, "could not add backend server vmnic to serverGroup[uuid:%s] ,because vmnic weight[%s] not a correct number",vmNic.get("weight")));
                    }
                }

            }

            Set<String> l3Uuids = new HashSet<>(Q.New(VmNicVO.class)
                    .select(VmNicVO_.l3NetworkUuid)
                    .in(VmNicVO_.uuid, vmNicUuids)
                    .listValues());

            Set<String> networksAttachedLbService = new HashSet<>(Q.New(NetworkServiceL3NetworkRefVO.class)
                    .select(NetworkServiceL3NetworkRefVO_.l3NetworkUuid)
                    .in(NetworkServiceL3NetworkRefVO_.l3NetworkUuid, l3Uuids)
                    .eq(NetworkServiceL3NetworkRefVO_.networkServiceType, LoadBalancerConstants.LB_NETWORK_SERVICE_TYPE_STRING)
                    .listValues());

            l3Uuids.removeAll(networksAttachedLbService);
            if (l3Uuids.size() > 0) {
                throw new ApiMessageInterceptionException(
                        operr(ORG_ZSTACK_NETWORK_SERVICE_LB_10135, "L3 networks[uuids:%s] of the vm nics has no network service[%s] enabled",
                                l3Uuids, LoadBalancerConstants.LB_NETWORK_SERVICE_TYPE_STRING));
            }

            List<String> existingNics = Q.New(LoadBalancerServerGroupVmNicRefVO.class)
                    .select(LoadBalancerServerGroupVmNicRefVO_.vmNicUuid)
                    .in(LoadBalancerServerGroupVmNicRefVO_.vmNicUuid,vmNicUuids)
                    .eq(LoadBalancerServerGroupVmNicRefVO_.serverGroupUuid,msg.getServerGroupUuid())
                    .listValues();
            if (!existingNics.isEmpty()) {
                throw new ApiMessageInterceptionException(operr(ORG_ZSTACK_NETWORK_SERVICE_LB_10136, "the vm nics[uuid:%s] are already on the load balancer servegroup [uuid:%s]", existingNics, msg.getServerGroupUuid()));
            }

            List<String> vmNicIps = Q.New(UsedIpVO.class)
                    .select(UsedIpVO_.ip)
                    .in(UsedIpVO_.vmNicUuid,vmNicUuids)
                    .listValues();

            if(!Collections.disjoint(usedIps,vmNicIps)){
                throw new ApiMessageInterceptionException(operr(ORG_ZSTACK_NETWORK_SERVICE_LB_10137, "could not add backend server vmnic to serverGroup [uuid:%s], because vmnic ip [ipAddress:%s] is repeated",msg.getServerGroupUuid(),vmNicIps));
            }else{
                usedIps.addAll(vmNicIps);
            }

            List<String> listenerUuids = groupVO.getLoadBalancerListenerServerGroupRefs().stream()
                    .map(LoadBalancerListenerServerGroupRefVO::getListenerUuid).collect(Collectors.toList());
            if (!listenerUuids.isEmpty()) {
                List<LoadBalancerListenerVO> listenerVOS = Q.New(LoadBalancerListenerVO.class)
                        .in(LoadBalancerListenerVO_.uuid, listenerUuids).list();
                for (LoadBalancerListenerVO listenerVO : listenerVOS) {
                    if (listenerVO.getAttachedVmNics().stream().anyMatch(uuid -> vmNicUuids.contains(uuid))) {
                        throw new ApiMessageInterceptionException(operr(ORG_ZSTACK_NETWORK_SERVICE_LB_10138, "could not add vm nic [uuid:%s] to server group" +
                                        " [uuid:%s] because listener [uuid:%s] attached this server group already the nic to be added",
                                vmNicUuids, msg.getServerGroupUuid(), listenerVO.getUuid()));
                    }
                }
            }

            // When server group has an IP version, the vmnic's corresponding IP must be within L3 CIDR
            if (groupVO.getIpVersion() != null) {
                for (String nicUuid : vmNicUuids) {
                    VmNicVO nicVO = dbf.findByUuid(nicUuid, VmNicVO.class);
                    if (nicVO == null) {
                        continue;
                    }
                    for (UsedIpVO usedIpVO : nicVO.getUsedIps()) {
                        if (!IpRangeHelper.isIpOutsideL3NetworkCidr(usedIpVO.getIp(), usedIpVO.getL3NetworkUuid())) {
                            continue;
                        }
                        if (groupVO.getIpVersion() == IPv6Constants.IPv4 && usedIpVO.getIpVersion() == IPv6Constants.IPv4) {
                            throw new ApiMessageInterceptionException(argerr(ORG_ZSTACK_NETWORK_SERVICE_LB_10174,
                                    "cannot add VM NIC[uuid:%s] with IPv4 address[%s] which is outside L3 network CIDR range to server group[uuid:%s]",
                                    nicUuid, usedIpVO.getIp(), msg.getServerGroupUuid()));
                        }
                        if (groupVO.getIpVersion() == IPv6Constants.IPv6 && usedIpVO.getIpVersion() == IPv6Constants.IPv6) {
                            throw new ApiMessageInterceptionException(argerr(ORG_ZSTACK_NETWORK_SERVICE_LB_10175,
                                    "cannot add VM NIC[uuid:%s] with IPv6 address[%s] which is outside L3 network CIDR range to server group[uuid:%s]",
                                    nicUuid, usedIpVO.getIp(), msg.getServerGroupUuid()));
                        }
                    }
                }
            }

            canAddVmNic = true;
        }

        List<Map<String,String>> servers = msg.getServers();
        List <String> serverIps = new ArrayList<>();
        if(servers != null && !servers.isEmpty()){
            for(Map<String,String> server:servers){
                if(server.containsKey("ipAddress") && NetworkUtils.isIpAddress(server.get("ipAddress"))){
                    if(usedIps.contains(server.get("ipAddress"))){
                        throw new ApiMessageInterceptionException(operr(ORG_ZSTACK_NETWORK_SERVICE_LB_10139, "could not add backend server ip to serverGroup [uuid:%s], because ip [ipAddress:%s] is repeated",msg.getServerGroupUuid(),server.get("ipAddress")));
                    }
                    serverIps.add(server.get("ipAddress"));
                }else{
                    throw new ApiMessageInterceptionException(operr(ORG_ZSTACK_NETWORK_SERVICE_LB_10140, "could not add backend server ip to serverGroup [uuid:%s], because ip [ipAddress:%s] is invalid",msg.getServerGroupUuid(),serverIps));
                }

                if(server.containsKey("weight") && server.get("weight")!=null){
                    try{
                        Long serverIpWeight = Long.valueOf(server.get("weight"));
                        if (serverIpWeight < LoadBalancerConstants.BALANCER_WEIGHT_MIN || serverIpWeight > LoadBalancerConstants.BALANCER_WEIGHT_MAX) {
                            throw new ApiMessageInterceptionException(argerr(ORG_ZSTACK_NETWORK_SERVICE_LB_10141, "invalid  weight[serverIp:%s,weight:%s], weight is not in the range [%d, %d]",
                                    server.get("ipAddress"), serverIpWeight, LoadBalancerConstants.BALANCER_WEIGHT_MIN, LoadBalancerConstants.BALANCER_WEIGHT_MAX));
                        }
                    }catch (Exception e) {
                        throw new ApiMessageInterceptionException(argerr(ORG_ZSTACK_NETWORK_SERVICE_LB_10142, "could not add backend server ip to serverGroup[uuid:%s] ,because vmnic weight[%s] not a correct number",server.get("weight")));
                    }
                }
            }

            Set<String> existingServerIps = new HashSet<>(Q.New(LoadBalancerServerGroupServerIpVO.class)
                    .select(LoadBalancerServerGroupServerIpVO_.ipAddress)
                    .in(LoadBalancerServerGroupServerIpVO_.ipAddress,serverIps)
                    .eq(LoadBalancerServerGroupServerIpVO_.serverGroupUuid,msg.getServerGroupUuid())
                    .listValues());
            if (!existingServerIps.isEmpty()) {
                throw new ApiMessageInterceptionException(operr(ORG_ZSTACK_NETWORK_SERVICE_LB_10143, "the server ips [uuid:%s] are already on the load balancer servegroup [uuid:%s]", existingServerIps, msg.getServerGroupUuid()));
            }

            if (hasTcpIpvsListenerOnServerGroup(msg.getServerGroupUuid())) {
                serverIps.forEach(this::validateTcpIpvsDoesNotUseIpv6BackendIp);
            }
            if (lbVO.getType() == LoadBalancerType.Shared) {
                throw new ApiMessageInterceptionException(argerr(ORG_ZSTACK_NETWORK_SERVICE_LB_10144, "could not add server ip to share load balancer server group"));
            }
            canAddServerIp = true;
        }

        if( canAddVmNic || canAddServerIp){
            msg.setLoadBalancerUuid(loadBalancerUuid);
        } else{
            throw new ApiMessageInterceptionException(argerr(ORG_ZSTACK_NETWORK_SERVICE_LB_10145, "vmnic or ip is null"));
        }
    }

    private void validate(APIRemoveBackendServerFromServerGroupMsg msg){
        boolean isNicExist = false;
        boolean isIpExist = false;

        List<String> vmNicUuids =  msg.getVmNicUuids();
        if(vmNicUuids != null && !vmNicUuids.isEmpty()){
            Set<String> existingNics = new HashSet<>(Q.New(LoadBalancerServerGroupVmNicRefVO.class)
                    .select(LoadBalancerServerGroupVmNicRefVO_.vmNicUuid)
                    .in(LoadBalancerServerGroupVmNicRefVO_.vmNicUuid,msg.getVmNicUuids())
                    .eq(LoadBalancerServerGroupVmNicRefVO_.serverGroupUuid,msg.getServerGroupUuid())
                    .listValues()
            );

            if(existingNics.isEmpty()) {
                throw new ApiMessageInterceptionException(operr(ORG_ZSTACK_NETWORK_SERVICE_LB_10146, "vmnics are all not in servergroup [%s]",msg.getServerGroupUuid()));
            }else{
                isNicExist = true;
                msg.setVmNicUuids(new ArrayList<>(existingNics));
            }
        } else {
            msg.setVmNicUuids(new ArrayList<>());
        }

        List <String> serverIps = msg.getServerIps();
        if(serverIps!=null && !serverIps.isEmpty()){
            Set<String> existingServerIps = new HashSet<>(Q.New(LoadBalancerServerGroupServerIpVO.class)
                    .select(LoadBalancerServerGroupServerIpVO_.ipAddress)
                    .in(LoadBalancerServerGroupServerIpVO_.ipAddress,msg.getServerIps())
                    .eq(LoadBalancerServerGroupVmNicRefVO_.serverGroupUuid,msg.getServerGroupUuid())
                    .listValues());
            if(existingServerIps.isEmpty()){
                throw new ApiMessageInterceptionException(operr(ORG_ZSTACK_NETWORK_SERVICE_LB_10147, "serverips are all not in servergroup [%s]", msg.getServerGroupUuid()));
            }else{
                isIpExist = true;
                msg.setServerIps(new ArrayList<>(existingServerIps));
            }
        } else {
            msg.setServerIps(new ArrayList<>());
        }

        if(isNicExist || isIpExist ){
            String loadBalancerUuid = Q.New(LoadBalancerServerGroupVO.class)
                    .select(LoadBalancerServerGroupVO_.loadBalancerUuid)
                    .eq(LoadBalancerServerGroupVO_.uuid,msg.getServerGroupUuid())
                    .findValue();
            if (loadBalancerUuid == null) {
                throw new ApiMessageInterceptionException(argerr(ORG_ZSTACK_NETWORK_SERVICE_LB_10148, "loadbalacerServerGroup [%s] is non-existent", msg.getServerGroupUuid()));
            }
            msg.setLoadBalancerUuid(loadBalancerUuid);
        }else{
            throw new ApiMessageInterceptionException(argerr(ORG_ZSTACK_NETWORK_SERVICE_LB_10149, "vmnic or ip is null"));
        }
    }

    private void validate(APIAddServerGroupToLoadBalancerListenerMsg msg){
        List<LoadBalancerListenerServerGroupRefVO> existingRefs
                = Q.New(LoadBalancerListenerServerGroupRefVO.class)
                    .eq(LoadBalancerListenerServerGroupRefVO_.serverGroupUuid, msg.getServerGroupUuid())
                    .eq(LoadBalancerListenerServerGroupRefVO_.listenerUuid, msg.getlistenerUuid())
                    .list();
        if(existingRefs != null && !existingRefs.isEmpty()){
            throw new ApiMessageInterceptionException(operr(ORG_ZSTACK_NETWORK_SERVICE_LB_10150, "could not add server group[uuid:%s} to listener [uuid:%s] because it is already added ",
                    msg.getServerGroupUuid(),msg.getlistenerUuid()));
        }

        List<String> oldServerGroupUuids = Q.New(LoadBalancerListenerServerGroupRefVO.class)
                .eq(LoadBalancerListenerServerGroupRefVO_.listenerUuid, msg.getlistenerUuid())
                .select(LoadBalancerListenerServerGroupRefVO_.serverGroupUuid).listValues();
        if (!oldServerGroupUuids.isEmpty()) {
            List<String> oldVmNicUuids = Q.New(LoadBalancerServerGroupVmNicRefVO.class)
                    .in(LoadBalancerServerGroupVmNicRefVO_.serverGroupUuid, oldServerGroupUuids)
                    .select(LoadBalancerServerGroupVmNicRefVO_.vmNicUuid).listValues();
            List<String> newVmNicUuids = Q.New(LoadBalancerServerGroupVmNicRefVO.class)
                    .eq(LoadBalancerServerGroupVmNicRefVO_.serverGroupUuid, msg.getServerGroupUuid())
                    .select(LoadBalancerServerGroupVmNicRefVO_.vmNicUuid).listValues();
            if (!newVmNicUuids.isEmpty() && !oldVmNicUuids.isEmpty()) {
                for (String nicUuid : newVmNicUuids) {
                    if (oldVmNicUuids.contains(nicUuid)) {
                        throw new ApiMessageInterceptionException(operr(ORG_ZSTACK_NETWORK_SERVICE_LB_10151, "could not add server group[uuid:%s} to listener [uuid:%s] because nic [uuid:%s] is already added",
                                msg.getServerGroupUuid(),msg.getlistenerUuid(), nicUuid));
                    }
                }
            }

            List<String> oldServerIps = Q.New(LoadBalancerServerGroupServerIpVO.class)
                    .in(LoadBalancerServerGroupServerIpVO_.serverGroupUuid, oldServerGroupUuids)
                    .select(LoadBalancerServerGroupServerIpVO_.ipAddress).listValues();
            List<String> newServerIps = Q.New(LoadBalancerServerGroupServerIpVO.class)
                    .eq(LoadBalancerServerGroupServerIpVO_.serverGroupUuid, msg.getServerGroupUuid())
                    .select(LoadBalancerServerGroupServerIpVO_.ipAddress).listValues();
            if (!newServerIps.isEmpty() && !oldServerIps.isEmpty()) {
                for (String ipAddress : newServerIps) {
                    if (oldServerIps.contains(ipAddress)) {
                        throw new ApiMessageInterceptionException(operr(ORG_ZSTACK_NETWORK_SERVICE_LB_10152, "could not add server group[uuid:%s} to listener [uuid:%s] because server ip [%s] is already added",
                                msg.getServerGroupUuid(),msg.getlistenerUuid(), ipAddress));
                    }
                }
            }
        }
        String loadBalancerUuid = Q.New(LoadBalancerServerGroupVO.class)
                .select(LoadBalancerServerGroupVO_.loadBalancerUuid)
                .eq(LoadBalancerServerGroupVO_.uuid,msg.getServerGroupUuid())
                .findValue();
        msg.setLoadBalancerUuid(loadBalancerUuid);

        /* until 5.3.0, udp lb only has 2 use case: ipv4 vip --> ipv4 backend +
        * ipv6 vip --> ipv6 backend  */
        LoadBalancerListenerVO listenerVO = dbf.findByUuid(msg.getlistenerUuid(),
                LoadBalancerListenerVO.class);
        LoadBalancerVO lbVO = dbf.findByUuid(loadBalancerUuid, LoadBalancerVO.class);
        LoadBalancerServerGroupVO groupVO = dbf.findByUuid(msg.getServerGroupUuid(), LoadBalancerServerGroupVO.class);
        if (isTcpIpvsListener(msg.getlistenerUuid())) {
            validateTcpIpvsDoesNotUseIpv6Vip(lbVO);
            validateTcpIpvsDoesNotUseIpv6ServerGroup(groupVO);
            if (hasIpv6ServerIp(msg.getServerGroupUuid())) {
                throw new ApiMessageInterceptionException(
                        operr(ORG_ZSTACK_NETWORK_SERVICE_LB_10182, "tcp ipvs listener doesn't support ipv6 backend server ip"));
            }
        }
        if (listenerVO.getProtocol().equals(LB_PROTOCOL_UDP)) {
            if (!StringUtils.isEmpty(lbVO.getVipUuid()) &&
                    !StringUtils.isEmpty(lbVO.getIpv6VipUuid())) {
                throw new ApiMessageInterceptionException(operr(
                ORG_ZSTACK_NETWORK_SERVICE_LB_10153,         "could not add server group[uuid:%s} to listener [uuid:%s], " +
                                "because udp listener can not has both ipv4 and ipv6 vip",
                        msg.getServerGroupUuid(),msg.getlistenerUuid()));
            }

            if (groupVO.getIpVersion() == IPv6Constants.IPv4 && !StringUtils.isEmpty(lbVO.getIpv6VipUuid())) {
                throw new ApiMessageInterceptionException(operr(
                ORG_ZSTACK_NETWORK_SERVICE_LB_10154,         "could not add server group[uuid:%s} to listener [uuid:%s], " +
                                "because udp listener can not map ipv6 to ipv4 backend",
                        msg.getServerGroupUuid(),msg.getlistenerUuid()));
            }

            if (groupVO.getIpVersion() == IPv6Constants.IPv6 && !StringUtils.isEmpty(lbVO.getVipUuid())) {
                throw new ApiMessageInterceptionException(operr(
                ORG_ZSTACK_NETWORK_SERVICE_LB_10155,         "could not add server group[uuid:%s} to listener [uuid:%s], " +
                                "because udp listener can not map ipv4 to ipv6 backend",
                        msg.getServerGroupUuid(),msg.getlistenerUuid()));
            }
        }

    }

    private void validate(APIRemoveServerGroupFromLoadBalancerListenerMsg msg){
        Boolean httpRedirectHttps = Q.New(SystemTagVO.class).eq(SystemTagVO_.resourceType, LoadBalancerListenerVO.class.getSimpleName())
                .eq(SystemTagVO_.tag, "httpRedirectHttps::enable")
                .eq(SystemTagVO_.resourceUuid, msg.getListenerUuid()).isExists();
        if (httpRedirectHttps) {
            throw new ApiMessageInterceptionException(argerr(ORG_ZSTACK_NETWORK_SERVICE_LB_10156, "could not  remove server groups[uuid:%s} from listener [uuid:%s] because it has enable HTTP redirect HTTPS", msg.getServerGroupUuid(), msg.getListenerUuid()));
        }

        List<LoadBalancerListenerServerGroupRefVO> existingRefs
                = Q.New(LoadBalancerListenerServerGroupRefVO.class)
                .eq(LoadBalancerListenerServerGroupRefVO_.serverGroupUuid, msg.getServerGroupUuid())
                .eq(LoadBalancerListenerServerGroupRefVO_.listenerUuid, msg.getListenerUuid())
                .list();
        if(existingRefs == null || existingRefs.isEmpty()){
            throw new ApiMessageInterceptionException(operr(ORG_ZSTACK_NETWORK_SERVICE_LB_10157, "could not remove server group[uuid:%s} from listener [uuid:%s] because it is not added",msg.getServerGroupUuid(),msg.getListenerUuid()));
        }

        String loadBalancerUuid = Q.New(LoadBalancerServerGroupVO.class)
                .select(LoadBalancerServerGroupVO_.loadBalancerUuid)
                .eq(LoadBalancerServerGroupVO_.uuid,msg.getServerGroupUuid())
                .findValue();
        msg.setLoadBalancerUuid(loadBalancerUuid);
    }

    private boolean isExist(String loadBalancerUuid){
        long count = Q.New(LoadBalancerVO.class)
                .eq(LoadBalancerVO_.uuid,loadBalancerUuid)
                .count();
        if(count == 0){
            throw new ApiMessageInterceptionException(argerr(ORG_ZSTACK_NETWORK_SERVICE_LB_10158, "loadbalacerUuid [%s] is non-existent",loadBalancerUuid));
        }else{
            return true;
        }
    }

    private void validate(APIChangeLoadBalancerBackendServerMsg msg){
        boolean canChangeVmNic = false;
        boolean canChangeServerIp = false;

        String loadBalancerUuid = Q.New(LoadBalancerServerGroupVO.class)
                .select(LoadBalancerServerGroupVO_.loadBalancerUuid)
                .eq(LoadBalancerServerGroupVO_.uuid, msg.getServerGroupUuid())
                .findValue();
        if (loadBalancerUuid == null) {
            throw new ApiMessageInterceptionException(argerr(ORG_ZSTACK_NETWORK_SERVICE_LB_10159, "could not find loadBalancer with serverGroup [uuid:%s]",msg.getServerGroupUuid()));
        }
        LoadBalancerVO lbVO = dbf.findByUuid(loadBalancerUuid, LoadBalancerVO.class);


        List<Map<String,String>> vmNics = msg.getVmNics();
        List<String> vmNicUuids = new ArrayList<>();
        if(vmNics != null && !vmNics.isEmpty()){

            for(Map<String,String> vmNic:vmNics){
                if(vmNic.containsKey("uuid")){
                    LoadBalancerServerGroupVmNicRefVO serverGroupVmNicRefVO = Q.New(LoadBalancerServerGroupVmNicRefVO.class)
                            .eq(LoadBalancerServerGroupVmNicRefVO_.vmNicUuid,vmNic.get("uuid"))
                            .eq(LoadBalancerServerGroupVmNicRefVO_.serverGroupUuid,msg.getServerGroupUuid())
                            .find();
                    if(serverGroupVmNicRefVO == null){
                        throw new ApiMessageInterceptionException(argerr(ORG_ZSTACK_NETWORK_SERVICE_LB_10160, "could not update backend server vmnic of serverGroup,because serverGroup[uuid:%s] don not have vmnic [uuid:%s] ",msg.getServerGroupUuid(),vmNic.containsKey("uuid")));
                    }

                    vmNicUuids.add(vmNic.get("uuid"));

                    if(vmNic.containsKey("weight")){
                        if(vmNic.containsKey("weight") && vmNic.get("weight")!=null){
                            try{
                                Long vmNicWeight = Long.valueOf(vmNic.get("weight"));
                                if (vmNicWeight < LoadBalancerConstants.BALANCER_WEIGHT_MIN || vmNicWeight > LoadBalancerConstants.BALANCER_WEIGHT_MAX) {
                                    throw new ApiMessageInterceptionException(argerr(ORG_ZSTACK_NETWORK_SERVICE_LB_10161, "invalid balancer weight[vimNic:%s,weight:%s], weight is not in the range [%d, %d]",
                                            vmNic.get("uuid"), vmNicWeight, LoadBalancerConstants.BALANCER_WEIGHT_MIN, LoadBalancerConstants.BALANCER_WEIGHT_MAX));
                                }

                                canChangeVmNic = true;

                            }catch (Exception e) {
                                throw new ApiMessageInterceptionException(argerr(ORG_ZSTACK_NETWORK_SERVICE_LB_10162, "could not change backend server vmnic to serverGroup[uuid:%s] ,because vmnic weight[%s] not a correct number",vmNic.get("weight")));
                            }
                        }

                    }else{
                        throw new ApiMessageInterceptionException(argerr(ORG_ZSTACK_NETWORK_SERVICE_LB_10163, "invalid balancer weight[vimNic:%s], weight is null",vmNic.get("uuid")));
                    }
                }else{
                    throw new ApiMessageInterceptionException(argerr(ORG_ZSTACK_NETWORK_SERVICE_LB_10164, "could not update backend server vmnic of serverGroup[uuid:%s],because vmnic uuid is null",msg.getServerGroupUuid()));
                }
            }
        }

        List<Map<String,String>> servers = msg.getServers();
        List <String> serverIps = new ArrayList<>();
        if(servers != null && !servers.isEmpty()){
            for(Map<String,String> server:servers){
                if(server.containsKey("ipAddress") && NetworkUtils.isIpv4Address(server.get("ipAddress"))){
                    String ipAddress = server.get("ipAddress");
                    LoadBalancerServerGroupServerIpVO serverIpVO = Q.New(LoadBalancerServerGroupServerIpVO.class)
                            .eq(LoadBalancerServerGroupServerIpVO_.ipAddress,ipAddress)
                            .eq(LoadBalancerServerGroupServerIpVO_.serverGroupUuid,msg.getServerGroupUuid())
                            .find();
                    if(serverIpVO == null){
                        throw new ApiMessageInterceptionException(argerr(ORG_ZSTACK_NETWORK_SERVICE_LB_10165, "could not update backend server ip of serverGroup,because serverGroup[uuid:%s] don not have ip [ipAddress:%s] ",msg.getServerGroupUuid(),ipAddress));
                    }

                    serverIps.add(ipAddress);

                    if(server.containsKey("weight")){
                        try{
                            Long serverIpWeight = Long.valueOf(server.get("weight"));
                            if (serverIpWeight < LoadBalancerConstants.BALANCER_WEIGHT_MIN || serverIpWeight > LoadBalancerConstants.BALANCER_WEIGHT_MAX) {
                                throw new ApiMessageInterceptionException(argerr(ORG_ZSTACK_NETWORK_SERVICE_LB_10166, "invalid balancer weight[serverIp:%s,weight:%s], weight is not in the range [%d, %d]",
                                        server.get("ipAddress"), serverIpWeight, LoadBalancerConstants.BALANCER_WEIGHT_MIN, LoadBalancerConstants.BALANCER_WEIGHT_MAX));
                            }

                            canChangeServerIp = true;

                        }catch (Exception e) {
                            throw new ApiMessageInterceptionException(argerr(ORG_ZSTACK_NETWORK_SERVICE_LB_10167, "could not add backend server ip to serverGroup[uuid:%s] ,because vmnic weight[%s] not a correct number",server.get("weight")));
                        }
                    }else{
                        throw new ApiMessageInterceptionException(argerr(ORG_ZSTACK_NETWORK_SERVICE_LB_10168, "invalid balancer weight[serverIp:%s], weight is null",server.get("ipAddress")));
                    }

                }else{
                    throw new ApiMessageInterceptionException(operr(ORG_ZSTACK_NETWORK_SERVICE_LB_10169, "could not add backend server ip to serverGroup [uuid:%s], because ip [ipAddress:%s] is invalid",msg.getServerGroupUuid(),serverIps));
                }
            }

            if (lbVO.getType() == LoadBalancerType.Shared) {
                throw new ApiMessageInterceptionException(argerr(ORG_ZSTACK_NETWORK_SERVICE_LB_10170, "could not add server ip to share load balancer server group"));
            }
        }

        if( canChangeVmNic || canChangeServerIp){
            msg.setLoadBalancerUuid(loadBalancerUuid);
        }else{
            throw new ApiMessageInterceptionException(argerr(ORG_ZSTACK_NETWORK_SERVICE_LB_10171, "could not change backendserver, beacause vmincs and serverips is null"));
        }
    }

    private void validate(APIChangeLoadBalancerListenerBackendServerStateMsg msg) {
        List<String> vmNicUuids = msg.getVmNicUuids() == null
                ? Collections.emptyList() : msg.getVmNicUuids();
        List<String> serverIps = msg.getServerIps() == null
                ? Collections.emptyList() : msg.getServerIps();
        if (vmNicUuids.isEmpty() && serverIps.isEmpty()) {
            throw new ApiMessageInterceptionException(
                    errf.stringToInvalidArgumentError(
                            "vmNicUuids and serverIps cannot both be empty"));
        }
        msg.setVmNicUuids(new ArrayList<>(vmNicUuids));
        msg.setServerIps(new ArrayList<>(serverIps));

        LoadBalancerListenerVO listener = dbf.findByUuid(msg.getListenerUuid(), LoadBalancerListenerVO.class);
        if (listener == null) {
            throw new ApiMessageInterceptionException(errf.stringToInvalidArgumentError(
                    String.format("cannot find load balancer listener[uuid:%s]",
                            msg.getListenerUuid())));
        }

        LoadBalancerServerGroupVO group = dbf.findByUuid(msg.getServerGroupUuid(), LoadBalancerServerGroupVO.class);
        if (group == null || !Objects.equals(group.getLoadBalancerUuid(), listener.getLoadBalancerUuid())) {
            throw new ApiMessageInterceptionException(errf.stringToInvalidArgumentError(
                    String.format("cannot find server group[uuid:%s] in the load balancer of listener[uuid:%s]",
                            msg.getServerGroupUuid(), msg.getListenerUuid())));
        }

        boolean attached = Q.New(LoadBalancerListenerServerGroupRefVO.class)
                .eq(LoadBalancerListenerServerGroupRefVO_.listenerUuid, msg.getListenerUuid())
                .eq(LoadBalancerListenerServerGroupRefVO_.serverGroupUuid, msg.getServerGroupUuid())
                .isExists();
        if (!attached) {
            throw new ApiMessageInterceptionException(errf.stringToInvalidArgumentError(
                    String.format("server group[uuid:%s] is not attached to listener[uuid:%s]",
                            msg.getServerGroupUuid(), msg.getListenerUuid())));
        }

        validateBackendServerState(msg.getState());

        Set<String> requestedVmNicUuids = new HashSet<>(vmNicUuids);
        if (requestedVmNicUuids.size() != vmNicUuids.size()
                || requestedVmNicUuids.contains(null)) {
            throw new ApiMessageInterceptionException(
                    errf.stringToInvalidArgumentError("vmNicUuids contains null or duplicated uuid"));
        }

        if (!requestedVmNicUuids.isEmpty()) {
            List<String> existingVmNicUuids = Q.New(LoadBalancerServerGroupVmNicRefVO.class)
                    .select(LoadBalancerServerGroupVmNicRefVO_.vmNicUuid)
                    .eq(LoadBalancerServerGroupVmNicRefVO_.serverGroupUuid,
                            msg.getServerGroupUuid())
                    .in(LoadBalancerServerGroupVmNicRefVO_.vmNicUuid,
                            requestedVmNicUuids)
                    .listValues();
            if (existingVmNicUuids.size() != requestedVmNicUuids.size()) {
                throw new ApiMessageInterceptionException(errf.stringToInvalidArgumentError(
                        String.format("cannot find all requested vm nics in listener[uuid:%s] and server group[uuid:%s]",
                                msg.getListenerUuid(), msg.getServerGroupUuid())));
            }
        }

        Set<String> requestedServerIps = new HashSet<>(serverIps);
        if (requestedServerIps.size() != serverIps.size()
                || requestedServerIps.contains(null)
                || requestedServerIps.stream().anyMatch(ip -> !NetworkUtils.isIpAddress(ip))) {
            throw new ApiMessageInterceptionException(
                    errf.stringToInvalidArgumentError(
                            "serverIps contains null, duplicated, or invalid IP address"));
        }

        if (!requestedServerIps.isEmpty()) {
            LoadBalancerVO loadBalancer = dbf.findByUuid(
                    listener.getLoadBalancerUuid(), LoadBalancerVO.class);
            if (loadBalancer == null || loadBalancer.getType() != LoadBalancerType.SLB) {
                throw new ApiMessageInterceptionException(
                        errf.stringToInvalidArgumentError(
                                "serverIps backend state is only supported by SLB"));
            }

            List<String> existingServerIps = Q.New(LoadBalancerServerGroupServerIpVO.class)
                    .select(LoadBalancerServerGroupServerIpVO_.ipAddress)
                    .eq(LoadBalancerServerGroupServerIpVO_.serverGroupUuid,
                            msg.getServerGroupUuid())
                    .in(LoadBalancerServerGroupServerIpVO_.ipAddress,
                            requestedServerIps)
                    .listValues();
            if (existingServerIps.size() != requestedServerIps.size()) {
                throw new ApiMessageInterceptionException(errf.stringToInvalidArgumentError(
                        String.format("cannot find all requested server IPs in listener[uuid:%s] and server group[uuid:%s]",
                                msg.getListenerUuid(), msg.getServerGroupUuid())));
            }
        }

        msg.setLoadBalancerUuid(listener.getLoadBalancerUuid());
    }

    private void validate(APIGetLoadBalancerListenerBackendServersMsg msg) {
        LoadBalancerListenerVO listener = dbf.findByUuid(
                msg.getListenerUuid(), LoadBalancerListenerVO.class);
        if (listener == null) {
            throw new ApiMessageInterceptionException(errf.stringToInvalidArgumentError(
                    String.format("cannot find load balancer listener[uuid:%s]",
                            msg.getListenerUuid())));
        }

        LoadBalancerServerGroupVO group = dbf.findByUuid(
                msg.getServerGroupUuid(), LoadBalancerServerGroupVO.class);
        if (group == null || !Objects.equals(
                group.getLoadBalancerUuid(), listener.getLoadBalancerUuid())) {
            throw new ApiMessageInterceptionException(errf.stringToInvalidArgumentError(
                    String.format("cannot find server group[uuid:%s] in the load balancer of listener[uuid:%s]",
                            msg.getServerGroupUuid(), msg.getListenerUuid())));
        }

        boolean attached = Q.New(LoadBalancerListenerServerGroupRefVO.class)
                .eq(LoadBalancerListenerServerGroupRefVO_.listenerUuid,
                        msg.getListenerUuid())
                .eq(LoadBalancerListenerServerGroupRefVO_.serverGroupUuid,
                        msg.getServerGroupUuid())
                .isExists();
        if (!attached) {
            throw new ApiMessageInterceptionException(errf.stringToInvalidArgumentError(
                    String.format("server group[uuid:%s] is not attached to listener[uuid:%s]",
                            msg.getServerGroupUuid(), msg.getListenerUuid())));
        }

        msg.setLoadBalancerUuid(listener.getLoadBalancerUuid());
    }

    private void validateBackendServerState(String state) {
        try {
            LoadBalancerBackendServerState.valueOf(state);
        } catch (Exception e) {
            throw new ApiMessageInterceptionException(errf.stringToInvalidArgumentError(
                    String.format("invalid backend server state[%s], valid values are Enabled and Disabled",
                            state)));
        }
    }

}
