package org.zstack.network.securitygroup;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.transaction.annotation.Transactional;
import org.zstack.compute.vm.VmSystemTags;
import org.zstack.core.cloudbus.CloudBus;
import org.zstack.core.db.DatabaseFacade;
import org.zstack.core.db.Q;
import org.zstack.core.db.SQL;
import org.zstack.core.db.SimpleQuery;
import org.zstack.core.db.SimpleQuery.Op;
import org.zstack.core.errorcode.ErrorFacade;
import org.zstack.header.apimediator.ApiMessageInterceptionException;
import org.zstack.header.apimediator.ApiMessageInterceptor;
import org.zstack.header.apimediator.GlobalApiMessageInterceptor;
import org.zstack.header.apimediator.StopRoutingException;
import org.zstack.header.errorcode.SysErrors;
import org.zstack.header.identity.AccountVO;
import org.zstack.header.identity.AccountVO_;
import org.zstack.header.identity.AccountConstant;
import org.zstack.header.identity.AccountResourceRefVO;
import org.zstack.header.identity.AccountResourceRefVO_;
import org.zstack.header.identity.APIChangeResourceOwnerMsg;
import org.zstack.header.identity.APIRevokeResourceSharingMsg;
import org.zstack.header.identity.APIShareResourceMsg;
import org.zstack.identity.Account;
import org.zstack.identity.AccountManager;
import org.zstack.identity.QuotaUtil;
import org.zstack.header.message.APIMessage;
import org.zstack.header.network.service.NetworkServiceL3NetworkRefVO;
import org.zstack.header.network.service.NetworkServiceL3NetworkRefVO_;
import org.zstack.header.vm.APIAttachL3NetworkToVmMsg;
import org.zstack.header.vm.VmInstanceConstant;
import org.zstack.header.vm.VmInstanceVO;
import org.zstack.header.vm.VmNicVO;
import org.zstack.header.vm.VmNicVO_;
import org.zstack.utils.Utils;
import org.zstack.utils.gson.JSONObjectUtil;
import org.zstack.utils.network.IPv6Constants;
import org.zstack.utils.network.IPv6NetworkUtils;
import org.zstack.utils.network.NetworkUtils;
import org.zstack.utils.logging.CLogger;

import org.apache.commons.lang.StringUtils;

import javax.persistence.TypedQuery;

import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.Collections;
import java.util.Arrays;

import static java.util.Arrays.asList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Comparator;
import java.util.stream.Stream;
import java.util.stream.Collectors;

import static org.zstack.core.Platform.*;
import static org.zstack.utils.clouderrorcode.CloudOperationsErrorCode.*;

/**
 */
public class SecurityGroupApiInterceptor implements ApiMessageInterceptor, GlobalApiMessageInterceptor {
    private static CLogger logger = Utils.getLogger(SecurityGroupApiInterceptor.class);

    @Autowired
    private CloudBus bus;
    @Autowired
    private DatabaseFacade dbf;
    @Autowired
    private ErrorFacade errf;
    @Autowired
    private SecurityGroupPermissionChecker permissionChecker;
    @Autowired
    private AccountManager acntMgr;

    private void setServiceId(APIMessage msg) {
        if (msg instanceof AddSecurityGroupRuleMessage) {
            AddSecurityGroupRuleMessage amsg = (AddSecurityGroupRuleMessage)msg;
            bus.makeTargetServiceIdByResourceUuid(msg, SecurityGroupConstant.SERVICE_ID, amsg.getSecurityGroupUuid());
        } else if (msg instanceof SecurityGroupMessage) {
            SecurityGroupMessage smsg = (SecurityGroupMessage)msg;
            bus.makeTargetServiceIdByResourceUuid(msg, SecurityGroupConstant.SERVICE_ID, smsg.getSecurityGroupUuid());
        } else if (msg instanceof VmNicSecurityGroupMessage) {
            VmNicSecurityGroupMessage vmsg = (VmNicSecurityGroupMessage)msg;
            bus.makeTargetServiceIdByResourceUuid(msg, SecurityGroupConstant.SERVICE_ID, vmsg.getVmNicUuid());
        }
    }


    @Override
    public List<Class> getMessageClassToIntercept() {
        List<Class> ret = new ArrayList<>();
        ret.add(APIChangeResourceOwnerMsg.class);
        ret.add(APIAttachL3NetworkToVmMsg.class);
        ret.add(APIShareResourceMsg.class);
        ret.add(APIRevokeResourceSharingMsg.class);
        return ret;
    }

    @Override
    public InterceptorPosition getPosition() {
        return InterceptorPosition.END;
    }

    @Override
    public APIMessage intercept(APIMessage msg) throws ApiMessageInterceptionException {
        if (msg instanceof APISetSecurityGroupSharingMsg) {
            validate((APISetSecurityGroupSharingMsg) msg);
        } else if (msg instanceof APIShareResourceMsg) {
            validate((APIShareResourceMsg) msg);
        } else if (msg instanceof APIRevokeResourceSharingMsg) {
            validate((APIRevokeResourceSharingMsg) msg);
        } else if (msg instanceof APIGetCandidateVmNicForSecurityGroupMsg) {
            validate((APIGetCandidateVmNicForSecurityGroupMsg) msg);
        } else if (msg instanceof APIUpdateSecurityGroupMsg) {
            validate((APIUpdateSecurityGroupMsg) msg);
        } else if (msg instanceof APIChangeSecurityGroupStateMsg) {
            validate((APIChangeSecurityGroupStateMsg) msg);
        } else if (msg instanceof APIAddSecurityGroupRuleMsg) {
            validate((APIAddSecurityGroupRuleMsg) msg);
        } else if (msg instanceof APIAddVmNicToSecurityGroupMsg) {
            validate((APIAddVmNicToSecurityGroupMsg) msg);
        } else if (msg instanceof APIAttachSecurityGroupToL3NetworkMsg) {
            validate((APIAttachSecurityGroupToL3NetworkMsg) msg);
        } else if (msg instanceof APIDeleteSecurityGroupMsg) {
            validate((APIDeleteSecurityGroupMsg) msg);
        } else if (msg instanceof APIDeleteSecurityGroupRuleMsg) {
            validate((APIDeleteSecurityGroupRuleMsg) msg);
        } else if (msg instanceof APIDeleteVmNicFromSecurityGroupMsg) {
            validate((APIDeleteVmNicFromSecurityGroupMsg) msg);
        } else if (msg instanceof APIDetachSecurityGroupFromL3NetworkMsg) {
            validate((APIDetachSecurityGroupFromL3NetworkMsg) msg);
        } else if (msg instanceof APICreateSecurityGroupMsg) {
            validate((APICreateSecurityGroupMsg) msg);
        } else if (msg instanceof APIChangeSecurityGroupRuleMsg) {
            validate((APIChangeSecurityGroupRuleMsg) msg);
        } else if (msg instanceof APIUpdateSecurityGroupRulePriorityMsg) {
            validate((APIUpdateSecurityGroupRulePriorityMsg) msg);
        } else if (msg instanceof APIChangeVmNicSecurityPolicyMsg) {
            validate((APIChangeVmNicSecurityPolicyMsg) msg);
        } else if (msg instanceof APIChangeSecurityGroupRuleStateMsg) {
            validate((APIChangeSecurityGroupRuleStateMsg) msg);
        } else if (msg instanceof APISetVmNicSecurityGroupMsg) {
            validate((APISetVmNicSecurityGroupMsg) msg);
        } else if (msg instanceof APIValidateSecurityGroupRuleMsg) {
            validate((APIValidateSecurityGroupRuleMsg) msg);
        } else if (msg instanceof APIChangeResourceOwnerMsg) {
            validate((APIChangeResourceOwnerMsg) msg);
        } else if (msg instanceof APIAttachL3NetworkToVmMsg) {
            validate((APIAttachL3NetworkToVmMsg) msg);
        }
        setServiceId(msg);
        return msg;
    }

    private void validate(APIShareResourceMsg msg) {
        if (Q.New(SecurityGroupVO.class).in(SecurityGroupVO_.uuid, msg.getResourceUuids()).isExists()) {
            throw new ApiMessageInterceptionException(argerr(ORG_ZSTACK_NETWORK_SECURITYGROUP_10151,
                    "cannot change security group sharing through the resource sharing API. Use SetSecurityGroupSharing instead"));
        }
    }

    private void validate(APIRevokeResourceSharingMsg msg) {
        if (Q.New(SecurityGroupVO.class).in(SecurityGroupVO_.uuid, msg.getResourceUuids()).isExists()) {
            throw new ApiMessageInterceptionException(argerr(ORG_ZSTACK_NETWORK_SECURITYGROUP_10151,
                    "cannot change security group sharing through the resource sharing API. Use SetSecurityGroupSharing instead"));
        }
    }

    private void validate(APIGetCandidateVmNicForSecurityGroupMsg msg) {
        permissionChecker.checkUse(msg.getSession().getAccountUuid(), Collections.singletonList(msg.getSecurityGroupUuid()));
    }

    private void validate(APIUpdateSecurityGroupMsg msg) {
        permissionChecker.checkManage(msg.getSession(), msg.getSecurityGroupUuid());
    }

    private void validate(APIChangeSecurityGroupStateMsg msg) {
        permissionChecker.checkManage(msg.getSession(), msg.getUuid());
    }

    private void validate(APIAttachL3NetworkToVmMsg msg) {
        VmInstanceVO vm = dbf.findByUuid(msg.getVmInstanceUuid(), VmInstanceVO.class);
        if (vm == null || !VmInstanceConstant.USER_VM_TYPE.equals(vm.getType())
                || !VmInstanceConstant.KVM_HYPERVISOR_TYPE.equals(vm.getHypervisorType())) {
            return;
        }

        String l3Uuid = msg.getL3NetworkUuid();
        List<String> systemTags = VmSystemTags.L3_NETWORK_SECURITY_GROUP_UUIDS_REF.getTags(vm.getUuid());
        if (msg.getSystemTags() != null) {
            for (String tag : msg.getSystemTags()) {
                String tagL3Uuid = VmSystemTags.L3_NETWORK_SECURITY_GROUP_UUIDS_REF.getTokenByTag(tag, VmSystemTags.L3_UUID_TOKEN);
                if (tagL3Uuid == null) {
                    tagL3Uuid = VmSystemTags.SECURITY_GROUP_POLICY.getTokenByTag(tag, VmSystemTags.L3_UUID_TOKEN);
                }
                if (tagL3Uuid != null && !l3Uuid.equals(tagL3Uuid)) {
                    throw new ApiMessageInterceptionException(argerr(ORG_ZSTACK_IAM2_SECURITYGROUP_10004,
                            "the l3Uuid[%s] in the label is inconsistent with the l3Uuid[%s] in the parameter", tagL3Uuid, l3Uuid));
                }
            }
            systemTags = new ArrayList<>(systemTags);
            systemTags.addAll(msg.getSystemTags());
        }
        List<String> securityGroupUuids = SecurityGroupVmInstanceExtension.getSecurityGroupsByL3(systemTags)
                .getOrDefault(l3Uuid, Collections.emptyList());
        if (!securityGroupUuids.isEmpty()) {
            permissionChecker.checkBindingUse(msg.getSession(), acntMgr.getOwnerAccountUuidOfResource(vm.getUuid()), securityGroupUuids);
        }
    }

    private void validate(APISetSecurityGroupSharingMsg msg) {
        permissionChecker.checkManage(msg.getSession(), msg.getSecurityGroupUuid());
        permissionChecker.checkShareable(msg.getSecurityGroupUuid());
        List<String> accounts = msg.getAccountUuids() == null ? Collections.emptyList() : new ArrayList<>(new LinkedHashSet<>(msg.getAccountUuids()));
        if (SecurityGroupConstant.SHARING_MODE_SPECIFIED.equals(msg.getMode())) {
            if (accounts.isEmpty()) {
                throw new ApiMessageInterceptionException(argerr(ORG_ZSTACK_NETWORK_SECURITYGROUP_10139, "accountUuids cannot be empty for Specified sharing"));
            }
            List<String> existing = Q.New(AccountVO.class).select(AccountVO_.uuid).in(AccountVO_.uuid, accounts).listValues();
            if (!existing.containsAll(accounts)) {
                accounts.removeAll(existing);
                throw new ApiMessageInterceptionException(argerr(ORG_ZSTACK_NETWORK_SECURITYGROUP_10147, "accounts[uuids:%s] do not exist", accounts));
            }
        } else if (!accounts.isEmpty()) {
            throw new ApiMessageInterceptionException(argerr(ORG_ZSTACK_NETWORK_SECURITYGROUP_10148, "accountUuids must be empty for sharing mode[%s]", msg.getMode()));
        }
        msg.setAccountUuids(accounts);
    }

    private String normalizeIpOrPort(String value) {
        if (value == null) {
            return null;
        }
        value = StringUtils.deleteWhitespace(value);
        return Stream.of(value.split(SecurityGroupConstant.IP_SPLIT, -1))
                .map(ip -> ip.endsWith("/0") && NetworkUtils.isCidr(ip) ? NetworkUtils.fmtCidr(ip) : ip)
                .collect(Collectors.joining(SecurityGroupConstant.IP_SPLIT));
    }

    private void validate(APIChangeResourceOwnerMsg msg) {
        AccountResourceRefVO ref = Q.New(AccountResourceRefVO.class).eq(AccountResourceRefVO_.resourceUuid, msg.getResourceUuid()).find();
        if (ref == null) {
            return;
        }

        if (SecurityGroupVO.class.getSimpleName().equals(ref.getResourceType()) && permissionChecker.isShared(msg.getResourceUuid())) {
            throw new ApiMessageInterceptionException(operr(ORG_ZSTACK_NETWORK_SECURITYGROUP_10144,
                    "cannot change the owner of shared security group[uuid:%s]. Revoke sharing first", msg.getResourceUuid()));
        }
    }

    private void validate(APIValidateSecurityGroupRuleMsg msg) {
        if (!Q.New(SecurityGroupVO.class).eq(SecurityGroupVO_.uuid, msg.getSecurityGroupUuid()).isExists()) {
            throw new ApiMessageInterceptionException(err(ORG_ZSTACK_NETWORK_SECURITYGROUP_10001, SecurityGroupErrors.RESOURCE_NOT_EXIST_ERROR, "invalid security group rule, because security group[uuid:%s] not found", msg.getSecurityGroupUuid()));
        }

        if (msg.getRemoteSecurityGroupUuid() != null) {
            if (!Q.New(SecurityGroupVO.class).eq(SecurityGroupVO_.uuid, msg.getRemoteSecurityGroupUuid()).isExists()) {
                throw new ApiMessageInterceptionException(err(ORG_ZSTACK_NETWORK_SECURITYGROUP_10002, SecurityGroupErrors.RESOURCE_NOT_EXIST_ERROR, "invalid security group rule, because remote security group[uuid:%s] not found", msg.getRemoteSecurityGroupUuid()));
            }
        }

        if (msg.getIpVersion() == null) {
            msg.setIpVersion(IPv6Constants.IPv4);
        }
        if (msg.getAction() == null) {
            msg.setAction(SecurityGroupRuleAction.ACCEPT.toString());
        }

        if (msg.getAllowedCidr() == null) {
            msg.setAllowedCidr(msg.getIpVersion() == IPv6Constants.IPv4 ? SecurityGroupConstant.WORLD_OPEN_CIDR : SecurityGroupConstant.WORLD_OPEN_CIDR_IPV6);
        } else {
            //remove extra space characters
            msg.setAllowedCidr(normalizeIpOrPort(msg.getAllowedCidr()));
            validateIps(msg.getAllowedCidr(), msg.getIpVersion());
        }

        if (msg.getStartPort() == null) {
            msg.setStartPort(-1);
        }

        if (msg.getEndPort() == null) {
            msg.setEndPort(-1);
        }

        if (msg.getSrcIpRange() != null) {
            msg.setSrcIpRange(normalizeIpOrPort(msg.getSrcIpRange()));;
            validateIps(msg.getSrcIpRange(), msg.getIpVersion());
        }

        if (msg.getDstIpRange() != null) {
            msg.setDstIpRange(normalizeIpOrPort(msg.getDstIpRange()));
            validateIps(msg.getDstIpRange(), msg.getIpVersion());
        }

        if (msg.getDstPortRange() != null) {
            msg.setDstPortRange(normalizeIpOrPort(msg.getDstPortRange()));
            validatePorts(msg.getDstPortRange());
        }

        if (SecurityGroupRuleProtocolType.ALL.toString().equals(msg.getProtocol()) || SecurityGroupRuleProtocolType.ICMP.toString().equals(msg.getProtocol())) {
            if (msg.getStartPort() != -1 || msg.getEndPort() != -1) {
                throw new ApiMessageInterceptionException(err(ORG_ZSTACK_NETWORK_SECURITYGROUP_10003, SecurityGroupErrors.RULE_PORT_FIELD_ERROR, "invalid security group rule, because startPort and endPort must be -1 when protocol is ALL or ICMP"));
            }
        } else {
            if (msg.getStartPort() > msg.getEndPort()) {
                throw new ApiMessageInterceptionException(err(ORG_ZSTACK_NETWORK_SECURITYGROUP_10004, SecurityGroupErrors.RULE_PORT_FIELD_ERROR, "invalid security group rule, because invalid endPort[%d], endPort must be greater than or equal to startPort[%d]", msg.getEndPort(), msg.getStartPort()));
            }
            if (msg.getStartPort() > 65535) {
                throw new ApiMessageInterceptionException(err(ORG_ZSTACK_NETWORK_SECURITYGROUP_10005, SecurityGroupErrors.RULE_PORT_FIELD_ERROR, "invalid security group rule, because startPort[%d] must less than 65535 when protocol is[%s]", msg.getStartPort(), msg.getProtocol()));
            }
        }

        if (msg.getRemoteSecurityGroupUuid() != null) {
            if (msg.getSrcIpRange() != null || msg.getDstIpRange() != null) {
                throw new ApiMessageInterceptionException(err(ORG_ZSTACK_NETWORK_SECURITYGROUP_10006, SecurityGroupErrors.RULE_FILED_CONFLICT_ERROR, "remoteSecurityGroupUuid[%s] and srcIpRange/dstIpRange cannot be set at the same time", msg.getRemoteSecurityGroupUuid()));
            }
            if (!SecurityGroupConstant.WORLD_OPEN_CIDR.equals(msg.getAllowedCidr()) && !SecurityGroupConstant.WORLD_OPEN_CIDR_IPV6.equals(msg.getAllowedCidr())) {
                throw new ApiMessageInterceptionException(err(ORG_ZSTACK_NETWORK_SECURITYGROUP_10007, SecurityGroupErrors.RULE_FILED_CONFLICT_ERROR, "remoteSecurityGroupUuid[%s] and allowedCidr[%s] cannot be set at the same time", msg.getRemoteSecurityGroupUuid(), msg.getAllowedCidr()));
            }
        }

        if (msg.getSrcIpRange() != null) {
            if (msg.getDstIpRange() != null) {
                throw new ApiMessageInterceptionException(err(ORG_ZSTACK_NETWORK_SECURITYGROUP_10008, SecurityGroupErrors.RULE_FILED_CONFLICT_ERROR, "srcIpRange[%s] and dstIpRange[%s] cannot be set at the same time", msg.getSrcIpRange(), msg.getDstIpRange()));
            }
            if (SecurityGroupRuleType.Egress.toString().equals(msg.getType())) {
                throw new ApiMessageInterceptionException(err(ORG_ZSTACK_NETWORK_SECURITYGROUP_10009, SecurityGroupErrors.RULE_FILED_NOT_SUPPORT_ERROR, "srcIpRange cannot be set in Egress rule"));
            }
        }

        if (msg.getDstIpRange() != null) {
            if (SecurityGroupRuleType.Ingress.toString().equals(msg.getType())) {
                throw new ApiMessageInterceptionException(err(ORG_ZSTACK_NETWORK_SECURITYGROUP_10010, SecurityGroupErrors.RULE_FILED_NOT_SUPPORT_ERROR, "dstIpRange cannot be set in Ingress rule"));
            }
        }

        if (msg.getDstPortRange() != null) {
            if (SecurityGroupRuleProtocolType.ALL.toString().equals(msg.getProtocol()) || SecurityGroupRuleProtocolType.ICMP.toString().equals(msg.getProtocol())) {
                throw new ApiMessageInterceptionException(err(ORG_ZSTACK_NETWORK_SECURITYGROUP_10011, SecurityGroupErrors.RULE_FILED_NOT_SUPPORT_ERROR, "dstPortRange cannot be set when rule protocol is ALL or ICMP"));
            }

            if (msg.getStartPort() != -1 || msg.getEndPort() != -1) {
                throw new ApiMessageInterceptionException(err(ORG_ZSTACK_NETWORK_SECURITYGROUP_10012, SecurityGroupErrors.RULE_FILED_CONFLICT_ERROR, "dstPortRange and startPort/endPort cannot be set at the same time"));
            }
        } else if (msg.getStartPort() >= 0) {
            if (msg.getStartPort().equals(msg.getEndPort())) {
                msg.setDstPortRange(String.valueOf(msg.getStartPort()));
            } else {
                msg.setDstPortRange(String.format("%s-%s", msg.getStartPort(), msg.getEndPort()));
            }
        }

        if (!SecurityGroupConstant.WORLD_OPEN_CIDR.equals(msg.getAllowedCidr()) && !SecurityGroupConstant.WORLD_OPEN_CIDR_IPV6.equals(msg.getAllowedCidr())) {
            if (msg.getSrcIpRange() != null || msg.getDstIpRange() != null) {
                throw new ApiMessageInterceptionException(err(ORG_ZSTACK_NETWORK_SECURITYGROUP_10013, SecurityGroupErrors.RULE_FILED_CONFLICT_ERROR, "allowCidr and srcIpRange/dstIpRange cannot be set at the same time"));
            }

            if (SecurityGroupRuleType.Ingress.toString().equals(msg.getType())) {
                msg.setSrcIpRange(msg.getAllowedCidr());
            } else {
                msg.setDstIpRange(msg.getAllowedCidr());
            }
        }

        APIAddSecurityGroupRuleMsg.SecurityGroupRuleAO targetRule = new APIAddSecurityGroupRuleMsg.SecurityGroupRuleAO();
        targetRule.setType(msg.getType());
        targetRule.setRemoteSecurityGroupUuid(msg.getRemoteSecurityGroupUuid());
        targetRule.setAction(msg.getAction());
        targetRule.setProtocol(msg.getProtocol());
        targetRule.setIpVersion(msg.getIpVersion());
        targetRule.setDstIpRange(msg.getDstIpRange());
        targetRule.setSrcIpRange(msg.getSrcIpRange());
        targetRule.setDstPortRange(msg.getDstPortRange());

        // Deduplicate in DB
        List<SecurityGroupRuleVO> vos = Q.New(SecurityGroupRuleVO.class).eq(SecurityGroupRuleVO_.securityGroupUuid, msg.getSecurityGroupUuid()).eq(SecurityGroupRuleVO_.type, SecurityGroupRuleType.valueOf(msg.getType())).list();

        for (SecurityGroupRuleVO vo : vos) {
            APIAddSecurityGroupRuleMsg.SecurityGroupRuleAO ao = new APIAddSecurityGroupRuleMsg.SecurityGroupRuleAO();
            ao.setType(vo.getType().toString());
            ao.setProtocol(vo.getProtocol().toString());
            ao.setIpVersion(vo.getIpVersion());
            ao.setRemoteSecurityGroupUuid(vo.getRemoteSecurityGroupUuid());
            ao.setAction(vo.getAction());
            ao.setSrcIpRange(vo.getSrcIpRange());
            ao.setDstIpRange(vo.getDstIpRange());
            ao.setDstPortRange(vo.getDstPortRange());
            if (ao.equals(targetRule)) {
                throw new ApiMessageInterceptionException(err(ORG_ZSTACK_NETWORK_SECURITYGROUP_10014, SecurityGroupErrors.RULE_DUPLICATE_ERROR, "duplicated to rule[uuid:%s] in datebase", vo.getUuid()));
            }
        }
    }

    private void validate(APISetVmNicSecurityGroupMsg msg) {
        VmNicVO nic = Q.New(VmNicVO.class).eq(VmNicVO_.uuid, msg.getVmNicUuid()).find();
        if (nic == null) {
            throw new ApiMessageInterceptionException(argerr(ORG_ZSTACK_NETWORK_SECURITYGROUP_10015, "could no set vm nic security group, because vm nic[uuid:%s] not found", msg.getVmNicUuid()));
        }

        List<VmNicSecurityGroupRefVO> refs = Q.New(VmNicSecurityGroupRefVO.class).eq(VmNicSecurityGroupRefVO_.vmNicUuid, msg.getVmNicUuid()).list();

        if (msg.getRefs().isEmpty() && refs.isEmpty()) {
            throw new ApiMessageInterceptionException(argerr(ORG_ZSTACK_NETWORK_SECURITYGROUP_10016, "could no set vm nic security group, because the vm nic[uuid:%s] not attached to any security group", msg.getVmNicUuid()));
        }

        Map<Integer, String> aoMap = new HashMap<Integer, String>();
        final String vmAccountUuid = new QuotaUtil().getResourceOwnerAccountUuid(nic.getVmInstanceUuid());
        List<String> requestedUuids = msg.getRefs().stream().map(APISetVmNicSecurityGroupMsg.VmNicSecurityGroupRefAO::getSecurityGroupUuid).collect(Collectors.toList());
        msg.setRequestedSecurityGroupUuids(new ArrayList<>(requestedUuids));
        permissionChecker.checkBindingUse(msg.getSession(), vmAccountUuid, requestedUuids);
        for (APISetVmNicSecurityGroupMsg.VmNicSecurityGroupRefAO ao : msg.getRefs()) {

            if (!Q.New(SecurityGroupVO.class).eq(SecurityGroupVO_.uuid, ao.getSecurityGroupUuid()).isExists()) {
                throw new ApiMessageInterceptionException(argerr(ORG_ZSTACK_NETWORK_SECURITYGROUP_10017, "could no set vm nic security group, because security group[uuid:%s] not found", ao.getSecurityGroupUuid()));
            }

            Integer priority = ao.getPriority();
            if (priority < 1) {
                throw new ApiMessageInterceptionException(argerr(ORG_ZSTACK_NETWORK_SECURITYGROUP_10018, "could no set vm nic security group, because invalid priority, priority[%d] cannot be less than 1", priority));
            }
            
            if (aoMap.containsKey(priority)) {
                throw new ApiMessageInterceptionException(argerr(ORG_ZSTACK_NETWORK_SECURITYGROUP_10019, "could no set vm nic security group, because duplicate priority, both security group %s and %s have priority[%d]", aoMap.get(priority), ao.getSecurityGroupUuid(), priority));
            }
            if (aoMap.containsValue(ao.getSecurityGroupUuid())) {
                throw new ApiMessageInterceptionException(argerr(ORG_ZSTACK_NETWORK_SECURITYGROUP_10020, "could no set vm nic security group, because duplicate security group[uuid:%s]", ao.getSecurityGroupUuid()));
            }
            aoMap.put(priority, ao.getSecurityGroupUuid());

            if (!refs.stream().anyMatch(r -> r.getSecurityGroupUuid().equals(ao.getSecurityGroupUuid()))) {
                checkIfL3NetworkSupportSecurityGroup(asList(msg.getVmNicUuid()));
            }
        }

        if (!AccountConstant.isAdminPermission(msg.getSession())) {
            List<VmNicSecurityGroupRefVO> otherRefs = new ArrayList<>();

            for (VmNicSecurityGroupRefVO ref : refs) {
                if (permissionChecker.isHiddenAdminSecurityGroup(vmAccountUuid, ref.getSecurityGroupUuid())) {
                    otherRefs.add(ref);
                }
            }

            List<VmNicSecurityGroupRefVO> sortedOtherRefs = otherRefs.stream().sorted(Comparator.comparingInt(VmNicSecurityGroupRefVO::getPriority)).collect(Collectors.toList());
            List<APISetVmNicSecurityGroupMsg.VmNicSecurityGroupRefAO> sortedUserAOs = msg.getRefs().stream().sorted(Comparator.comparingInt(APISetVmNicSecurityGroupMsg.VmNicSecurityGroupRefAO::getPriority)).collect(Collectors.toList());

            if (!sortedOtherRefs.isEmpty()) {
                int count = sortedOtherRefs.size();
                List<APISetVmNicSecurityGroupMsg.VmNicSecurityGroupRefAO> newAOs = new ArrayList<>();
                sortedOtherRefs.forEach(r -> {
                    APISetVmNicSecurityGroupMsg.VmNicSecurityGroupRefAO ao = new APISetVmNicSecurityGroupMsg.VmNicSecurityGroupRefAO();
                    ao.setPriority(sortedOtherRefs.indexOf(r) + 1);
                    ao.setSecurityGroupUuid(r.getSecurityGroupUuid());
                    newAOs.add(ao);
                });
                sortedUserAOs.forEach(a -> {
                    a.setPriority(sortedUserAOs.indexOf(a) + count + 1);
                    newAOs.add(a);
                });

                msg.setRefs(newAOs);
            }
        }
    }

    private void validate(APIChangeSecurityGroupRuleStateMsg msg) {
        if (msg.getRuleUuids().isEmpty()) {
            throw new ApiMessageInterceptionException(argerr(ORG_ZSTACK_NETWORK_SECURITYGROUP_10026, "could no change security group rule state, because ruleUuids is empty"));
        }

        if (!Q.New(SecurityGroupVO.class).eq(SecurityGroupVO_.uuid, msg.getSecurityGroupUuid()).isExists()) {
            throw new ApiMessageInterceptionException(argerr(ORG_ZSTACK_NETWORK_SECURITYGROUP_10027, "could no change security group rule state, because security group[uuid:%s] not found", msg.getSecurityGroupUuid()));
        }

        permissionChecker.checkManage(msg.getSession(), msg.getSecurityGroupUuid());
        List<String> toChange = new ArrayList<>();
        List<SecurityGroupRuleVO> rvos = Q.New(SecurityGroupRuleVO.class).eq(SecurityGroupRuleVO_.securityGroupUuid, msg.getSecurityGroupUuid()).in(SecurityGroupRuleVO_.uuid, msg.getRuleUuids()).list();
        msg.getRuleUuids().stream().forEach(r -> {
            SecurityGroupRuleVO vo = rvos.stream().filter(rvo -> rvo.getUuid().equals(r)).findAny().orElse(null);
            if (vo == null) {
                throw new ApiMessageInterceptionException(argerr(ORG_ZSTACK_NETWORK_SECURITYGROUP_10028, "could no change security group rule state, because security group rule[uuid:%s] not found", r));
            }

            if (!vo.getState().toString().equals(msg.getState())) {
                toChange.add(r);
            }
        });

        if (toChange.isEmpty()) {
            throw new ApiMessageInterceptionException(argerr(ORG_ZSTACK_NETWORK_SECURITYGROUP_10029, "could no change security group rule state, because no security group rule state need to change"));
        } else {
            msg.setRuleUuids(toChange);
        }
    }

    private void validate(APIChangeVmNicSecurityPolicyMsg msg) {
        if (msg.getIngressPolicy() == null && msg.getEgressPolicy() == null) {
            throw new ApiMessageInterceptionException(argerr(ORG_ZSTACK_NETWORK_SECURITYGROUP_10030, "could no change vm nic security policy, because ingress policy and egress policy cannot be both null"));
        }
        if (msg.getIngressPolicy() != null && !VmNicSecurityPolicy.isValid(msg.getIngressPolicy())) {
            throw new ApiMessageInterceptionException(argerr(ORG_ZSTACK_NETWORK_SECURITYGROUP_10031, "could no change vm nic security policy, because invalid ingress policy[%s]", msg.getIngressPolicy()));
        }

        if (msg.getEgressPolicy() != null && !VmNicSecurityPolicy.isValid(msg.getEgressPolicy())) {
            throw new ApiMessageInterceptionException(argerr(ORG_ZSTACK_NETWORK_SECURITYGROUP_10032, "could no change vm nic security policy, because invalid egress policy[%s]", msg.getEgressPolicy()));
        }

        if (!Q.New(VmNicVO.class).eq(VmNicVO_.uuid, msg.getVmNicUuid()).isExists()) {
            throw new ApiMessageInterceptionException(argerr(ORG_ZSTACK_NETWORK_SECURITYGROUP_10033, "could no change vm nic security policy, because vm nic[uuid:%s] not found", msg.getVmNicUuid()));
        }

        VmNicSecurityPolicyVO policy = Q.New(VmNicSecurityPolicyVO.class).eq(VmNicSecurityPolicyVO_.vmNicUuid, msg.getVmNicUuid()).find();
        if (policy == null) {
            throw new ApiMessageInterceptionException(argerr(ORG_ZSTACK_NETWORK_SECURITYGROUP_10034, "could no change vm nic security policy, because vm nic[uuid:%s] has no security policy", msg.getVmNicUuid()));
        }
        
        if (policy.getIngressPolicy().equals(msg.getIngressPolicy())) {
            msg.setIngressPolicy(null);
        }
        
        if (policy.getEgressPolicy().equals(msg.getEgressPolicy())) {
            msg.setEgressPolicy(null);
        }
    }

    private void validate(APIUpdateSecurityGroupRulePriorityMsg msg) {
        permissionChecker.checkManage(msg.getSession(), msg.getSecurityGroupUuid());
        if (!SecurityGroupRuleType.isValid(msg.getType())) {
            throw new ApiMessageInterceptionException(argerr(ORG_ZSTACK_NETWORK_SECURITYGROUP_10035, "could not update security group rule priority, because invalid type[%s]", msg.getType()));
        }

        SecurityGroupVO sgvo = dbf.findByUuid(msg.getSecurityGroupUuid(), SecurityGroupVO.class);
        if (sgvo == null) {
            throw new ApiMessageInterceptionException(argerr(ORG_ZSTACK_NETWORK_SECURITYGROUP_10036, "could not update security group rule priority, because security group[uuid:%s] is not exist", msg.getSecurityGroupUuid()));
        }

        if (msg.getRules().isEmpty()) {
            throw new ApiMessageInterceptionException(argerr(ORG_ZSTACK_NETWORK_SECURITYGROUP_10037, "could not update security group rule priority, because rules is empty"));
        }

        HashMap<Integer, String> priorityMap = new HashMap<Integer, String>();
        List<SecurityGroupRuleVO> rvos = Q.New(SecurityGroupRuleVO.class)
                .eq(SecurityGroupRuleVO_.securityGroupUuid, msg.getSecurityGroupUuid())
                .eq(SecurityGroupRuleVO_.type, SecurityGroupRuleType.valueOf(msg.getType()))
                .notEq(SecurityGroupRuleVO_.priority, SecurityGroupConstant.DEFAULT_RULE_PRIORITY)
                .list();
        if (rvos.size() != msg.getRules().size()) {
            throw new ApiMessageInterceptionException(argerr(ORG_ZSTACK_NETWORK_SECURITYGROUP_10038, "could not update security group rule priority, because security group[uuid:%s] rules size not match", msg.getSecurityGroupUuid()));
        }

        for (APIUpdateSecurityGroupRulePriorityMsg.SecurityGroupRulePriorityAO ao : msg.getRules()) {
            if (ao.getPriority() == SecurityGroupConstant.DEFAULT_RULE_PRIORITY) {
                throw new ApiMessageInterceptionException(argerr(ORG_ZSTACK_NETWORK_SECURITYGROUP_10039, "could not update security group rule priority, because rule priority[%d] is invalid", ao.getPriority()));
            }
            if (priorityMap.containsKey(ao.getPriority())) {
                throw new ApiMessageInterceptionException(argerr(ORG_ZSTACK_NETWORK_SECURITYGROUP_10040, "could not update security group rule priority, because priority[%d] has duplicate", ao.getPriority()));
            } else {
                priorityMap.put(ao.getPriority(), ao.getRuleUuid());
            }

            rvos.stream().filter(rvo -> rvo.getUuid().equals(ao.getRuleUuid())).findFirst().orElseThrow(() ->
                    new ApiMessageInterceptionException(argerr(ORG_ZSTACK_NETWORK_SECURITYGROUP_10041, "could not update security group rule priority, because rule[uuid:%s] not in security group[uuid:%s]", ao.getRuleUuid(), msg.getSecurityGroupUuid())));

            if (ao.getPriority() < 1 || ao.getPriority() > SecurityGroupGlobalConfig.SECURITY_GROUP_RULES_NUM_LIMIT.value(Integer.class)) {
                throw new ApiMessageInterceptionException(argerr(ORG_ZSTACK_NETWORK_SECURITYGROUP_10042, "could not update security group rule priority, because priority[%d] is out of valid range [1, %d]", ao.getPriority(), SecurityGroupGlobalConfig.SECURITY_GROUP_RULES_NUM_LIMIT.value(Integer.class)));
            }
        }

        List<String> uuidList = new ArrayList<>(priorityMap.values());
        if ((int)uuidList.stream().distinct().count() != uuidList.size()) {
            throw new ApiMessageInterceptionException(argerr(ORG_ZSTACK_NETWORK_SECURITYGROUP_10043, "could not update security group rule priority, because rule uuid duplicate"));
        }
    }

    private void validate(APIChangeSecurityGroupRuleMsg msg) {
        SecurityGroupRuleVO vo = Q.New(SecurityGroupRuleVO.class).eq((SecurityGroupRuleVO_.uuid), msg.getUuid()).find();
        if (vo == null) {
            throw new ApiMessageInterceptionException(argerr(ORG_ZSTACK_NETWORK_SECURITYGROUP_10044, "could not change security group rule, because security group rule uuid[%s] is not exist", msg.getUuid()));
        }

        permissionChecker.checkManage(msg.getSession(), vo.getSecurityGroupUuid());
        if (StringUtils.isNotEmpty(msg.getRemoteSecurityGroupUuid())) {
            permissionChecker.checkUse(acntMgr.getOwnerAccountUuidOfResource(vo.getSecurityGroupUuid()), Collections.singletonList(msg.getRemoteSecurityGroupUuid()));
        }

        if (vo.getPriority() == 0) {
            if (msg.getProtocol() != null || msg.getAction() != null || msg.getRemoteSecurityGroupUuid() != null || msg.getSrcIpRange() != null
                || msg.getDstIpRange() != null || msg.getDstPortRange() != null || msg.getPriority() != null) {
                throw new ApiMessageInterceptionException(argerr(ORG_ZSTACK_NETWORK_SECURITYGROUP_10045, "could not change security group rule, because security group rule[%s] is default rule, only the description and status can be set", msg.getUuid()));
                }
        }

        if (msg.getPriority() != null) {
            if (msg.getPriority() == SecurityGroupConstant.DEFAULT_RULE_PRIORITY) {
                throw new ApiMessageInterceptionException(argerr(ORG_ZSTACK_NETWORK_SECURITYGROUP_10046, "could not change security group rule, because security group rule[%s] priority cannot be set to default rule priority[%d]", msg.getUuid(), SecurityGroupConstant.DEFAULT_RULE_PRIORITY));
            }

            Long count = Q.New(SecurityGroupRuleVO.class)
                    .eq(SecurityGroupRuleVO_.securityGroupUuid, vo.getSecurityGroupUuid())
                    .eq(SecurityGroupRuleVO_.type, vo.getType())
                    .notEq(SecurityGroupRuleVO_.priority, SecurityGroupConstant.DEFAULT_RULE_PRIORITY)
                    .count();
            if (count.intValue() > SecurityGroupGlobalConfig.SECURITY_GROUP_RULES_NUM_LIMIT.value(Integer.class)) {
                throw new ApiMessageInterceptionException(argerr(ORG_ZSTACK_NETWORK_SECURITYGROUP_10047, "could not change security group rule, because security group %s rules number[%d] is out of max limit[%d]", vo.getType(), count.intValue(), SecurityGroupGlobalConfig.SECURITY_GROUP_RULES_NUM_LIMIT.value(Integer.class)));
            }
            if (msg.getPriority() > SecurityGroupGlobalConfig.SECURITY_GROUP_RULES_NUM_LIMIT.value(Integer.class)) {
                throw new ApiMessageInterceptionException(argerr(ORG_ZSTACK_NETWORK_SECURITYGROUP_10048, "could not change security group rule, because the maximum priority of %s rule is [%d]", vo.getType().toString(), SecurityGroupGlobalConfig.SECURITY_GROUP_RULES_NUM_LIMIT.value(Integer.class)));
            }
            if (msg.getPriority() < 0) {
                msg.setPriority(SecurityGroupConstant.LOWEST_RULE_PRIORITY);
            }
        }

        if (msg.getState() != null) {
            if (!SecurityGroupRuleState.isValid(msg.getState())) {
                throw new ApiMessageInterceptionException(argerr(ORG_ZSTACK_NETWORK_SECURITYGROUP_10049, "could not change security group rule, because invalid state[%s]", msg.getState()));
            }
        } else {
            msg.setState(vo.getState().toString());
        }

        if (msg.getAction() != null) {
            if (!SecurityGroupRuleAction.isValid(msg.getAction())) {
                throw new ApiMessageInterceptionException(argerr(ORG_ZSTACK_NETWORK_SECURITYGROUP_10050, "could not change security group rule, because invalid action[%s]", msg.getAction()));
            }
        } else {
            msg.setAction(vo.getAction());
        }

        if (msg.getProtocol() != null) {
            if (!SecurityGroupRuleProtocolType.isValid(msg.getProtocol())) {
                throw new ApiMessageInterceptionException(argerr(ORG_ZSTACK_NETWORK_SECURITYGROUP_10051, "could not change security group rule, because invalid protocol[%s]", msg.getProtocol()));
            }
        } else {
            msg.setProtocol(vo.getProtocol().toString());
        }

        if (msg.getDescription() != null) {
            if (msg.getDescription().isEmpty()) {
                msg.setDescription(null);
            }
        } else {
            msg.setDescription(vo.getDescription());
        }

        if (StringUtils.isNotEmpty(msg.getSrcIpRange())) {
            if (SecurityGroupRuleType.Egress.equals(vo.getType())) {
                throw new ApiMessageInterceptionException(argerr(ORG_ZSTACK_NETWORK_SECURITYGROUP_10052, "could not change security group rule, because security group rule[%s] type is Egress, srcIpRange[%s] cannot be set", msg.getUuid(),  msg.getSrcIpRange()));
            }
            if (StringUtils.isNotEmpty(msg.getDstIpRange())) {
                throw new ApiMessageInterceptionException(argerr(ORG_ZSTACK_NETWORK_SECURITYGROUP_10053, "could not change security group rule, because security group rule[%s] type is Ingress, dstIpRange[%s] cannot be set", msg.getUuid(), msg.getDstIpRange()));
            }
            if (StringUtils.isNotEmpty(msg.getRemoteSecurityGroupUuid())) {
                throw new ApiMessageInterceptionException(argerr(ORG_ZSTACK_NETWORK_SECURITYGROUP_10054, "could not change security group rule, because srcIpRange[%s] is set, remoteSecurityGroupUuid[%s] must be empty", msg.getSrcIpRange(), msg.getRemoteSecurityGroupUuid()));
            }

            msg.setSrcIpRange(normalizeIpOrPort(msg.getSrcIpRange()));
            validateIps(msg.getSrcIpRange(), vo.getIpVersion());
        }

        if (StringUtils.isNotEmpty(msg.getDstIpRange())) {
            if (SecurityGroupRuleType.Ingress.equals(vo.getType())) {
                throw new ApiMessageInterceptionException(argerr(ORG_ZSTACK_NETWORK_SECURITYGROUP_10055, "could not change security group rule, because security group rule[%s] type is Ingress, dstIpRange[%s] cannot be set", msg.getUuid(), msg.getDstIpRange()));
            }
            if (StringUtils.isNotEmpty(msg.getSrcIpRange())) {
                throw new ApiMessageInterceptionException(argerr(ORG_ZSTACK_NETWORK_SECURITYGROUP_10056, "could not change security group rule, because security group rule[%s] type is Egress, srcIpRange[%s] cannot be set", msg.getUuid(), msg.getSrcIpRange()));
            }
            if (StringUtils.isNotEmpty(msg.getRemoteSecurityGroupUuid())) {
                throw new ApiMessageInterceptionException(argerr(ORG_ZSTACK_NETWORK_SECURITYGROUP_10057, "could not change security group rule, because dstIpRange[%s] is set, remoteSecurityGroupUuid[%s] must be empty", msg.getDstIpRange(), msg.getRemoteSecurityGroupUuid()));
            }

            msg.setDstIpRange(normalizeIpOrPort(msg.getDstIpRange()));
            validateIps(msg.getDstIpRange(), vo.getIpVersion());
        }

        if (StringUtils.isNotEmpty(msg.getRemoteSecurityGroupUuid())) {
            if (!Q.New(SecurityGroupVO.class).eq(SecurityGroupVO_.uuid, msg.getRemoteSecurityGroupUuid()).isExists()) {
                throw new ApiMessageInterceptionException(argerr(ORG_ZSTACK_NETWORK_SECURITYGROUP_10058, "could not change security group rule, because remote security group[uuid:%s] not found", msg.getRemoteSecurityGroupUuid()));
            }
            if (StringUtils.isNotEmpty(msg.getSrcIpRange()) || StringUtils.isNotEmpty(msg.getDstIpRange())) {
                throw new ApiMessageInterceptionException(argerr(ORG_ZSTACK_NETWORK_SECURITYGROUP_10059, "could not change security group rule, because remote security group[uuid:%s] is set, srcIpRange and dstIpRange must be empty", msg.getRemoteSecurityGroupUuid()));
            }
        }

        if (StringUtils.isNotEmpty(msg.getSrcIpRange()) || StringUtils.isNotEmpty(msg.getDstIpRange()) || StringUtils.isNotEmpty(msg.getRemoteSecurityGroupUuid())) {
            if (StringUtils.isNotEmpty(msg.getSrcIpRange())) {
                msg.setRemoteSecurityGroupUuid(null);
                msg.setDstIpRange(null);
            }
            if (StringUtils.isNotEmpty(msg.getDstIpRange())) {
                msg.setRemoteSecurityGroupUuid(null);
                msg.setSrcIpRange(null);
            }
            if (StringUtils.isNotEmpty(msg.getRemoteSecurityGroupUuid())) {
                msg.setSrcIpRange(null);
                msg.setDstIpRange(null);
            }
        } else {
            if (msg.getSrcIpRange() != null && msg.getSrcIpRange().isEmpty()) {
                msg.setSrcIpRange(null);
            } else {
                msg.setSrcIpRange(vo.getSrcIpRange());
            }

            if (msg.getDstIpRange() != null && msg.getDstIpRange().isEmpty()) {
                msg.setDstIpRange(null);
            } else {
                msg.setDstIpRange(vo.getDstIpRange());
            }

            if (msg.getRemoteSecurityGroupUuid() != null && msg.getRemoteSecurityGroupUuid().isEmpty()) {
                msg.setRemoteSecurityGroupUuid(null);
            } else {
                msg.setRemoteSecurityGroupUuid(vo.getRemoteSecurityGroupUuid());
            }

        }

        if (StringUtils.isNotEmpty(msg.getDstPortRange())) {
            if (SecurityGroupRuleProtocolType.ICMP.toString().equals(msg.getProtocol()) || SecurityGroupRuleProtocolType.ALL.toString().equals(msg.getProtocol())) {
                throw new ApiMessageInterceptionException(argerr(ORG_ZSTACK_NETWORK_SECURITYGROUP_10060, "could not change security group rule, because rule protocol is [%s], dstPortRange cannot be set", msg.getProtocol()));
            }
            msg.setDstPortRange(normalizeIpOrPort(msg.getDstPortRange()));
            validatePorts(msg.getDstPortRange());
        } else if (msg.getDstPortRange() != null) {
            if (SecurityGroupRuleProtocolType.TCP.toString().equals(msg.getProtocol()) || SecurityGroupRuleProtocolType.UDP.toString().equals(msg.getProtocol())) {
                throw new ApiMessageInterceptionException(argerr(ORG_ZSTACK_NETWORK_SECURITYGROUP_10061, "could not change security group rule, because rule protocol is [%s], dstPortRange cannot be empty", msg.getProtocol()));
            }
            msg.setDstPortRange(null);
        } else {
            if (SecurityGroupRuleProtocolType.ICMP.toString().equals(msg.getProtocol()) || SecurityGroupRuleProtocolType.ALL.toString().equals(msg.getProtocol())) {
                msg.setDstPortRange(null);
            } else {
                if (vo.getDstPortRange() == null) {
                    throw new ApiMessageInterceptionException(argerr(ORG_ZSTACK_NETWORK_SECURITYGROUP_10062, "could not change security group rule, because rule protocol is [%s], dstPortRange must be set", msg.getProtocol()));
                }
                msg.setDstPortRange(vo.getDstPortRange());
            }
        }

        APIAddSecurityGroupRuleMsg.SecurityGroupRuleAO sao = new APIAddSecurityGroupRuleMsg.SecurityGroupRuleAO();
        sao.setType(vo.getType().toString());
        sao.setIpVersion(vo.getIpVersion());
        sao.setAction(msg.getAction());
        sao.setProtocol(msg.getProtocol());
        sao.setSrcIpRange(msg.getSrcIpRange());
        sao.setDstIpRange(msg.getDstIpRange());
        sao.setDstPortRange(msg.getDstPortRange());
        sao.setRemoteSecurityGroupUuid(msg.getRemoteSecurityGroupUuid());

        // check duplicate in database
        List<SecurityGroupRuleVO> others = Q.New(SecurityGroupRuleVO.class).eq(SecurityGroupRuleVO_.securityGroupUuid, vo.getSecurityGroupUuid())
                .eq(SecurityGroupRuleVO_.type, vo.getType())
                .notEq(SecurityGroupRuleVO_.uuid, vo.getUuid()).list();
        for (SecurityGroupRuleVO o : others) {
            APIAddSecurityGroupRuleMsg.SecurityGroupRuleAO ao = new APIAddSecurityGroupRuleMsg.SecurityGroupRuleAO();
            ao.setType(o.getType().toString());
            ao.setIpVersion(o.getIpVersion());
            ao.setProtocol(o.getProtocol().toString());
            ao.setRemoteSecurityGroupUuid(o.getRemoteSecurityGroupUuid());
            ao.setAction(o.getAction());
            ao.setSrcIpRange(o.getSrcIpRange());
            ao.setDstIpRange(o.getDstIpRange());
            ao.setDstPortRange(o.getDstPortRange());
            if (sao.equals(ao)) {
                throw new ApiMessageInterceptionException(argerr(ORG_ZSTACK_NETWORK_SECURITYGROUP_10063, "could not change security group rule, because rule[%s] is duplicated to rule[uuid:%s] in datebase", JSONObjectUtil.toJsonString(sao), o.getUuid()));
            }
        }
    }

    private void validatePorts(String ports) {
        if (ports.isEmpty() || ports.startsWith(SecurityGroupConstant.IP_SPLIT) || ports.endsWith(SecurityGroupConstant.IP_SPLIT)) {
            throw new ApiMessageInterceptionException(err(ORG_ZSTACK_NETWORK_SECURITYGROUP_10064, SecurityGroupErrors.RULE_PORT_FIELD_ERROR, "invalid ports[%s]", ports));
        }
        String portArray[];
        if (ports.contains(SecurityGroupConstant.IP_SPLIT)) {
            // The port range in iptables, such as 10-20, will occupy the number of two multiports
            String[] tmpPorts = ports.split(String.format("%s|%s", SecurityGroupConstant.IP_SPLIT, SecurityGroupConstant.RANGE_SPLIT));
            if (tmpPorts.length > SecurityGroupGlobalProperty.PORT_GROUP_NUMBER_LIMIT) {
                throw new ApiMessageInterceptionException(err(ORG_ZSTACK_NETWORK_SECURITYGROUP_10065, SecurityGroupErrors.RULE_PORT_FIELD_ERROR, "invalid ports[%s], port range[%s] number[%d] is out of max limit[%d]", ports, Arrays.toString(tmpPorts), tmpPorts.length, SecurityGroupGlobalProperty.PORT_GROUP_NUMBER_LIMIT));
            }

            portArray = ports.split(SecurityGroupConstant.IP_SPLIT);
            Stream<String> stream = Stream.of(portArray).distinct();
            if (portArray.length != stream.count()) {
                throw new ApiMessageInterceptionException(err(ORG_ZSTACK_NETWORK_SECURITYGROUP_10066, SecurityGroupErrors.RULE_PORT_FIELD_ERROR, "invalid ports[%s], port duplicate", ports));
            }
        } else {
            portArray = new String[]{ports};
        }

        for (String port : portArray) {
            if (port.isEmpty()) {
                throw new ApiMessageInterceptionException(err(ORG_ZSTACK_NETWORK_SECURITYGROUP_10067, SecurityGroupErrors.RULE_PORT_FIELD_ERROR, "invalid ports[%s]", ports));
            }
            if (port.contains(SecurityGroupConstant.RANGE_SPLIT)) {
                String portRange[] = port.split(SecurityGroupConstant.RANGE_SPLIT);
                if (portRange.length != 2) {
                    throw new ApiMessageInterceptionException(err(ORG_ZSTACK_NETWORK_SECURITYGROUP_10068, SecurityGroupErrors.RULE_PORT_FIELD_ERROR, "invalid port range[%s]", port));
                }

                try {
                    Integer startPort = Integer.valueOf(portRange[0]);
                    Integer endPort = Integer.valueOf(portRange[1]);
                    if (startPort >= endPort || startPort < SecurityGroupConstant.PORT_NUMBER_MIN
                        || endPort > SecurityGroupConstant.PORT_NUMBER_MAX) {
                        throw new ApiMessageInterceptionException(err(ORG_ZSTACK_NETWORK_SECURITYGROUP_10069, SecurityGroupErrors.RULE_PORT_FIELD_ERROR, "invalid port range[%s]", port));
                    }
                } catch (NumberFormatException e) {
                    throw new ApiMessageInterceptionException(err(ORG_ZSTACK_NETWORK_SECURITYGROUP_10070, SecurityGroupErrors.RULE_PORT_FIELD_ERROR, "invalid port range[%s]", port));
                }
            } else {
                try {
                    Integer.valueOf(port);
                    if (Integer.valueOf(port) < SecurityGroupConstant.PORT_NUMBER_MIN
                        || Integer.valueOf(port) > SecurityGroupConstant.PORT_NUMBER_MAX) {
                        throw new ApiMessageInterceptionException(err(ORG_ZSTACK_NETWORK_SECURITYGROUP_10071, SecurityGroupErrors.RULE_PORT_FIELD_ERROR, "invalid port[%s]", port));
                    }
                } catch (NumberFormatException e) {
                    throw new ApiMessageInterceptionException(err(ORG_ZSTACK_NETWORK_SECURITYGROUP_10072, SecurityGroupErrors.RULE_PORT_FIELD_ERROR, "invalid port[%s]", port));
                }
            }
        }
    }

    private void validateIps(String ips, Integer ipVersion) {
        if (ips.isEmpty() || ips.startsWith(SecurityGroupConstant.IP_SPLIT) || ips.endsWith(SecurityGroupConstant.IP_SPLIT)) {
            throw new ApiMessageInterceptionException(err(ORG_ZSTACK_NETWORK_SECURITYGROUP_10073, SecurityGroupErrors.RULE_IP_FIELD_ERROR, "invalid ips[%s]", ips));
        }
        String ipArray[];
        if (ips.contains(SecurityGroupConstant.IP_SPLIT)) {
            ipArray = ips.split(SecurityGroupConstant.IP_SPLIT);
            if (ipArray.length > SecurityGroupGlobalProperty.IP_GROUP_NUMBER_LIMIT) {
                throw new ApiMessageInterceptionException(err(ORG_ZSTACK_NETWORK_SECURITYGROUP_10074, SecurityGroupErrors.RULE_IP_FIELD_ERROR, "invalid ips[%s], ip number[%d] is out of max limit[%d]", ips, ipArray.length, SecurityGroupGlobalProperty.IP_GROUP_NUMBER_LIMIT));
            }
            Stream<String> stream = Stream.of(ipArray).distinct();
            if (ipArray.length != stream.count()) {
                throw new ApiMessageInterceptionException(err(ORG_ZSTACK_NETWORK_SECURITYGROUP_10075, SecurityGroupErrors.RULE_IP_FIELD_ERROR, "invalid ips[%s], ip duplicate", ips));
            }
            if (ipVersion == IPv6Constants.IPv6) {
                List<String> ipv6List = Stream.of(ipArray).filter(ip -> ip.contains(SecurityGroupConstant.RANGE_SPLIT)).collect(Collectors.toList());
                if (!ipv6List.isEmpty()) {
                    throw new ApiMessageInterceptionException(err(ORG_ZSTACK_NETWORK_SECURITYGROUP_10076, SecurityGroupErrors.RULE_IP_FIELD_ERROR, "invalid ips[%s], ip range cannot be used when specifying multiple ipv6 addresses", ips));
                }
            }
        } else {
            ipArray = new String[]{ips};
        }

        int ipCount = ipArray.length;
        for (String ip : ipArray) {
            if (ip.isEmpty()) {
                throw new ApiMessageInterceptionException(err(ORG_ZSTACK_NETWORK_SECURITYGROUP_10077, SecurityGroupErrors.RULE_IP_FIELD_ERROR, "invalid ips[%s]", ips));
            }
            if (ip.contains(SecurityGroupConstant.CIDR_SPLIT)) {
                if (!NetworkUtils.isCidr(ip, ipVersion)) {
                    throw new ApiMessageInterceptionException(err(ORG_ZSTACK_NETWORK_SECURITYGROUP_10078, SecurityGroupErrors.RULE_IP_FIELD_ERROR, "invalid cidr[%s], ipVersion[%d]", ip, ipVersion));
                }
                boolean fullCidr = ipVersion == IPv6Constants.IPv4 ? NetworkUtils.isFullCidr(ip) : IPv6NetworkUtils.isFullCidr(ip);
                if (ipCount > 1 && fullCidr) {
                    String errorCode = ipVersion == IPv6Constants.IPv4 ? ORG_ZSTACK_NETWORK_SECURITYGROUP_10079 : ORG_ZSTACK_NETWORK_SECURITYGROUP_10080;
                    throw new ApiMessageInterceptionException(err(errorCode, SecurityGroupErrors.RULE_IP_FIELD_ERROR, "cidr[%s] with /0 cannot be used with other ip addresses", ip));
                }
                continue;
            }
            if (ip.contains(SecurityGroupConstant.RANGE_SPLIT)) {
                String[] ipRangeArray = ip.split(SecurityGroupConstant.RANGE_SPLIT);
                if (ipRangeArray.length != 2) {
                    throw new ApiMessageInterceptionException(err(ORG_ZSTACK_NETWORK_SECURITYGROUP_10081, SecurityGroupErrors.RULE_IP_FIELD_ERROR, "invalid ip range[%s]", ip));
                }
                String startIp = ipRangeArray[0];
                String endIp = ipRangeArray[1];
                if (ipVersion == IPv6Constants.IPv4) {
                    NetworkUtils.validateIpRange(startIp, endIp);
                } else {
                    if (!IPv6NetworkUtils.isIpv6Address(startIp) || !IPv6NetworkUtils.isIpv6Address(endIp) || startIp.compareTo(endIp) > 0) {
                        throw new ApiMessageInterceptionException(err(ORG_ZSTACK_NETWORK_SECURITYGROUP_10082, SecurityGroupErrors.RULE_IP_FIELD_ERROR, "invalid ip range[%s]", ip));
                    }
                }
                continue;
            }
            if (ipVersion == IPv6Constants.IPv4) {
                if (!NetworkUtils.isIpv4Address(ip)) {
                    throw new ApiMessageInterceptionException(err(ORG_ZSTACK_NETWORK_SECURITYGROUP_10083, SecurityGroupErrors.RULE_IP_FIELD_ERROR, "invalid ip[%s], ipVersion[%d]", ip, ipVersion));
                }
            } else {
                if (!IPv6NetworkUtils.isValidIpv6(ip)) {
                    throw new ApiMessageInterceptionException(err(ORG_ZSTACK_NETWORK_SECURITYGROUP_10084, SecurityGroupErrors.RULE_IP_FIELD_ERROR, "invalid ip[%s], ipVersion[%d]", ip, ipVersion));
                }
            }
        }
    }

    private void validate(APIDetachSecurityGroupFromL3NetworkMsg msg) {
        SimpleQuery<SecurityGroupL3NetworkRefVO> q = dbf.createQuery(SecurityGroupL3NetworkRefVO.class);
        q.add(SecurityGroupL3NetworkRefVO_.l3NetworkUuid, Op.EQ, msg.getL3NetworkUuid());
        q.add(SecurityGroupL3NetworkRefVO_.securityGroupUuid, Op.EQ, msg.getSecurityGroupUuid());
        if (!q.isExists()) {
            throw new ApiMessageInterceptionException(operr(ORG_ZSTACK_NETWORK_SECURITYGROUP_10085, "security group[uuid:%s] has not attached to l3Network[uuid:%s], can't detach",
                            msg.getSecurityGroupUuid(), msg.getL3NetworkUuid()));
        }
    }

    private void validate(APIDeleteVmNicFromSecurityGroupMsg msg) {
        for (VmNicVO nic : Q.New(VmNicVO.class).in(VmNicVO_.uuid, msg.getVmNicUuids()).<VmNicVO>list()) {
            permissionChecker.checkBindingUse(msg.getSession(), acntMgr.getOwnerAccountUuidOfResource(nic.getVmInstanceUuid()), Collections.singletonList(msg.getSecurityGroupUuid()));
        }
        SimpleQuery<VmNicSecurityGroupRefVO> q = dbf.createQuery(VmNicSecurityGroupRefVO.class);
        q.select(VmNicSecurityGroupRefVO_.vmNicUuid);
        q.add(VmNicSecurityGroupRefVO_.vmNicUuid, Op.IN, msg.getVmNicUuids());
        q.add(VmNicSecurityGroupRefVO_.securityGroupUuid, Op.EQ, msg.getSecurityGroupUuid());
        List<String> vmNicUuids = q.listValue();
        if (vmNicUuids.isEmpty()) {
            APIDeleteVmNicFromSecurityGroupEvent evt = new APIDeleteVmNicFromSecurityGroupEvent(msg.getId());
            bus.publish(evt);
            throw new StopRoutingException();
        }

        msg.setVmNicUuids(vmNicUuids);
    }

    private void validate(APIDeleteSecurityGroupRuleMsg msg) {
        SimpleQuery<SecurityGroupRuleVO> q = dbf.createQuery(SecurityGroupRuleVO.class);
        q.select(SecurityGroupRuleVO_.uuid);
        q.add(SecurityGroupRuleVO_.uuid, Op.IN, msg.getRuleUuids());
        List<String> uuids = q.listValue();
        uuids.retainAll(msg.getRuleUuids());
        if (uuids.isEmpty()) {
            APIDeleteSecurityGroupRuleEvent evt = new APIDeleteSecurityGroupRuleEvent(msg.getId());
            bus.publish(evt);
            throw new StopRoutingException();
        }

        List<SecurityGroupRuleVO> vos = Q.New(SecurityGroupRuleVO.class).in(SecurityGroupRuleVO_.uuid, uuids).list();
        String sguuid = vos.get(0).getSecurityGroupUuid();
        permissionChecker.checkManage(msg.getSession(), sguuid);
        vos.stream().forEach(vo -> {
            if (!sguuid.equals(vo.getSecurityGroupUuid())) {
                throw new ApiMessageInterceptionException(argerr(ORG_ZSTACK_NETWORK_SECURITYGROUP_10086, "can't delete rules of different security group"));
            }
            if (vo.getPriority() == SecurityGroupConstant.DEFAULT_RULE_PRIORITY) {
                throw new ApiMessageInterceptionException(argerr(ORG_ZSTACK_NETWORK_SECURITYGROUP_10087, "can't delete default rule[uuid:%s]", vo.getUuid()));
            }
        });

        msg.setRuleUuids(uuids);
    }

    private void validate(APIDeleteSecurityGroupMsg msg) {
        if (!dbf.isExist(msg.getUuid(), SecurityGroupVO.class)) {
            APIDeleteSecurityGroupEvent evt = new APIDeleteSecurityGroupEvent(msg.getId());
            bus.publish(evt);
            throw new StopRoutingException();
        }
        permissionChecker.checkManage(msg.getSession(), msg.getUuid());
        permissionChecker.checkDelete(msg.getUuid());
    }

    private void validate(APIAttachSecurityGroupToL3NetworkMsg msg) {
        SimpleQuery<SecurityGroupL3NetworkRefVO> q = dbf.createQuery(SecurityGroupL3NetworkRefVO.class);
        q.add(SecurityGroupL3NetworkRefVO_.l3NetworkUuid, Op.EQ, msg.getL3NetworkUuid());
        q.add(SecurityGroupL3NetworkRefVO_.securityGroupUuid, Op.EQ, msg.getSecurityGroupUuid());
        if (q.isExists()) {
            throw new ApiMessageInterceptionException(operr(ORG_ZSTACK_NETWORK_SECURITYGROUP_10088, "security group[uuid:%s] has attached to l3Network[uuid:%s], can't attach again",
                            msg.getSecurityGroupUuid(), msg.getL3NetworkUuid()));
        }

        SimpleQuery<NetworkServiceL3NetworkRefVO> nq = dbf.createQuery(NetworkServiceL3NetworkRefVO.class);
        nq.add(NetworkServiceL3NetworkRefVO_.l3NetworkUuid, Op.EQ, msg.getL3NetworkUuid());
        nq.add(NetworkServiceL3NetworkRefVO_.networkServiceType, Op.EQ, SecurityGroupConstant.SECURITY_GROUP_NETWORK_SERVICE_TYPE);
        if (!nq.isExists()) {
            throw new ApiMessageInterceptionException(argerr(ORG_ZSTACK_NETWORK_SECURITYGROUP_10089, "the L3 network[uuid:%s] doesn't have the network service type[%s] enabled", msg.getL3NetworkUuid(), SecurityGroupConstant.SECURITY_GROUP_NETWORK_SERVICE_TYPE));
        }
    }

    private void validate(APIAddVmNicToSecurityGroupMsg msg) {
        List<VmNicVO> nics = Q.New(VmNicVO.class).in(VmNicVO_.uuid, msg.getVmNicUuids()).list();
        List<String> uuids = nics.stream().map(VmNicVO::getUuid).collect(Collectors.toList());
        if (!uuids.containsAll(msg.getVmNicUuids())) {
            msg.getVmNicUuids().removeAll(uuids);
            throw new ApiMessageInterceptionException(err(ORG_ZSTACK_NETWORK_SECURITYGROUP_10090, SysErrors.RESOURCE_NOT_FOUND,
                    "cannot find vm nics[uuids:%s]", msg.getVmNicUuids()
            ));
        }

        List<VmNicSecurityGroupRefVO> refs = Q.New(VmNicSecurityGroupRefVO.class).in(VmNicSecurityGroupRefVO_.vmNicUuid, uuids).list();
        for (VmNicSecurityGroupRefVO ref : refs) {
            if (ref.getSecurityGroupUuid().equals(msg.getSecurityGroupUuid())) {
                throw new ApiMessageInterceptionException(argerr(ORG_ZSTACK_NETWORK_SECURITYGROUP_10091,
                        "vm nic[uuid:%s] has been attach to security group[uuid:%s]", ref.getVmNicUuid(), msg.getSecurityGroupUuid()));
            }
        }

        Map<String, Long> counts = refs.stream().collect(Collectors.groupingBy(VmNicSecurityGroupRefVO::getVmNicUuid, Collectors.counting()));
        int limit = SecurityGroupGlobalConfig.VMNIC_SECURITY_GROUP_NUM_LIMIT.value(Integer.class);
        for (String uuid : uuids) {
            long count = counts.getOrDefault(uuid, 0L) + 1;
            if (count > limit) {
                throw new ApiMessageInterceptionException(argerr(ORG_ZSTACK_NETWORK_SECURITYGROUP_10130,
                        "cannot bind %d security groups to a vm nic, the maximum allowed number is %d", count, limit));
            }
        }

        for (VmNicVO nic : nics) {
            permissionChecker.checkBindingUse(msg.getSession(), acntMgr.getOwnerAccountUuidOfResource(nic.getVmInstanceUuid()), Collections.singletonList(msg.getSecurityGroupUuid()));
        }
        checkIfL3NetworkSupportSecurityGroup(uuids);

        msg.setVmNicUuids(uuids);
    }

    private void checkIfL3NetworkSupportSecurityGroup(List<String> vmNicUuids) {
        if (vmNicUuids.isEmpty()) {
            return;
        }

        List<VmNicVO> nics = Q.New(VmNicVO.class).in(VmNicVO_.uuid, vmNicUuids).list();

        for(VmNicVO nic : nics) {
            if (!Q.New(NetworkServiceL3NetworkRefVO.class).eq(NetworkServiceL3NetworkRefVO_.l3NetworkUuid, nic.getL3NetworkUuid())
                    .eq(NetworkServiceL3NetworkRefVO_.networkServiceType, SecurityGroupConstant.SECURITY_GROUP_NETWORK_SERVICE_TYPE).isExists()) {
                throw new ApiMessageInterceptionException(argerr(ORG_ZSTACK_NETWORK_SECURITYGROUP_10092, "the netwotk service[type:%s] not enabled on the l3Network[uuid:%s] of nic[uuid:%s]", SecurityGroupConstant.SECURITY_GROUP_NETWORK_SERVICE_TYPE, nic.getL3NetworkUuid(), nic.getUuid()));
            }
        }
    }

    @Transactional(readOnly = true)
    private void checkIfVmNicFromAttachedL3Networks(String securityGroupUuid, List<String> uuids) {
        String sql = "select nic.uuid from SecurityGroupL3NetworkRefVO ref, VmNicVO nic, UsedIpVO ip where ref.l3NetworkUuid = ip.l3NetworkUuid and ip.vmNicUuid = nic.uuid " +
                " and ref.securityGroupUuid = :sgUuid and nic.uuid in (:nicUuids)";
        TypedQuery<String> q = dbf.getEntityManager().createQuery(sql, String.class);
        q.setParameter("nicUuids", uuids);
        q.setParameter("sgUuid", securityGroupUuid);
        List<String> nicUuids = q.getResultList();

        List<String> wrongUuids = new ArrayList<String>();
        for (String uuid : uuids) {
            if (!nicUuids.contains(uuid)) {
                wrongUuids.add(uuid);
            }
        }

        if (!wrongUuids.isEmpty()) {
            throw new ApiMessageInterceptionException(argerr(ORG_ZSTACK_NETWORK_SECURITYGROUP_10093, "VM nics[uuids:%s] are not on L3 networks that have been attached to the security group[uuid:%s]",
                            wrongUuids, securityGroupUuid));
        }
    }

    private boolean checkAllowedCidrValid(String cidr) {
        if (StringUtils.isEmpty(cidr)) {
            return false;
        }

        if (SecurityGroupConstant.WORLD_OPEN_CIDR.equals(cidr) || SecurityGroupConstant.WORLD_OPEN_CIDR_IPV6.equals(cidr)) {
            return false;

        }

        return true;
    }

    private void validate(APIAddSecurityGroupRuleMsg msg) {
        String sgUuid = msg.getSecurityGroupUuid();
        List<APIAddSecurityGroupRuleMsg.SecurityGroupRuleAO> rules = msg.getRules();

        if (!Q.New(SecurityGroupVO.class).eq(SecurityGroupVO_.uuid, sgUuid).isExists()) {
            throw new ApiMessageInterceptionException(argerr(ORG_ZSTACK_NETWORK_SECURITYGROUP_10094, "could not add security group rule, because security group[uuid:%s] does not exist", sgUuid));
        }
        if (rules.isEmpty() || rules.size() > SecurityGroupConstant.ONE_API_RULES_MAX_NUM) {
            throw new ApiMessageInterceptionException(argerr(ORG_ZSTACK_NETWORK_SECURITYGROUP_10095, "could not add security group rule, because the rules cannot be empty or exceed the max number %d",  SecurityGroupConstant.ONE_API_RULES_MAX_NUM));
        }

        if (msg.getRemoteSecurityGroupUuids() != null && !msg.getRemoteSecurityGroupUuids().isEmpty()) {
            if (msg.getRemoteSecurityGroupUuids().stream().distinct().count() != msg.getRemoteSecurityGroupUuids().size()) {
                throw new ApiMessageInterceptionException(argerr(ORG_ZSTACK_NETWORK_SECURITYGROUP_10096, "could not add security group rule, because duplicate uuid in remoteSecurityGroupUuids: %s", msg.getRemoteSecurityGroupUuids()));
            }

            List<String> sgUuids = Q.New(SecurityGroupVO.class).select(SecurityGroupVO_.uuid).in(SecurityGroupVO_.uuid, msg.getRemoteSecurityGroupUuids()).listValues();
            msg.getRemoteSecurityGroupUuids().stream().forEach(uuid -> {
                sgUuids.stream().filter(s -> s.equals(uuid)).findFirst().orElseThrow(() ->
                        new ApiMessageInterceptionException(argerr(ORG_ZSTACK_NETWORK_SECURITYGROUP_10097, "could not add security group rule, because security group[uuid:%s] does not exist", uuid)));
            });

            rules.stream().forEach(r -> {
                if (r.getRemoteSecurityGroupUuid() != null) {
                    throw new ApiMessageInterceptionException(argerr(ORG_ZSTACK_NETWORK_SECURITYGROUP_10098, "could not add security group rule, because the remote security group uuid is conflict"));
                }
            });

            List<APIAddSecurityGroupRuleMsg.SecurityGroupRuleAO> aos = new ArrayList<APIAddSecurityGroupRuleMsg.SecurityGroupRuleAO>();

            msg.getRemoteSecurityGroupUuids().stream().forEach(uuid -> {
                rules.stream().forEach(r -> {
                    APIAddSecurityGroupRuleMsg.SecurityGroupRuleAO ao = new APIAddSecurityGroupRuleMsg.SecurityGroupRuleAO();
                    ao.setType(r.getType());
                    ao.setState(r.getState());
                    ao.setDescription(r.getDescription());
                    ao.setRemoteSecurityGroupUuid(uuid);
                    ao.setIpVersion(r.getIpVersion());
                    ao.setProtocol(r.getProtocol());
                    ao.setSrcIpRange(r.getSrcIpRange());
                    ao.setDstIpRange(r.getDstIpRange());
                    ao.setDstPortRange(r.getDstPortRange());
                    ao.setAction(r.getAction());
                    ao.setAllowedCidr(r.getAllowedCidr());
                    ao.setStartPort(r.getStartPort());
                    ao.setEndPort(r.getEndPort());
                    aos.add(ao);
                });
            });

            if (!aos.isEmpty()) {
                msg.setRules(aos);
            }
        }

        if (msg.getPriority() == null || msg.getPriority() < 0) {
            msg.setPriority(SecurityGroupConstant.LOWEST_RULE_PRIORITY);
        }

        if (msg.getPriority() == SecurityGroupConstant.DEFAULT_RULE_PRIORITY) {
            throw new ApiMessageInterceptionException(argerr(ORG_ZSTACK_NETWORK_SECURITYGROUP_10099, "could not add security group rule, because rule priority must greater than %d or equals %d", SecurityGroupConstant.DEFAULT_RULE_PRIORITY, SecurityGroupConstant.LOWEST_RULE_PRIORITY));
        }

        List<APIAddSecurityGroupRuleMsg.SecurityGroupRuleAO> newRules = msg.getRules();

        permissionChecker.checkManage(msg.getSession(), sgUuid);
        List<String> remoteUuids = newRules.stream().map(APIAddSecurityGroupRuleMsg.SecurityGroupRuleAO::getRemoteSecurityGroupUuid)
                .filter(java.util.Objects::nonNull).distinct().collect(Collectors.toList());
        permissionChecker.checkUse(acntMgr.getOwnerAccountUuidOfResource(sgUuid), remoteUuids);

        // Basic check
        for (APIAddSecurityGroupRuleMsg.SecurityGroupRuleAO ao : newRules) {
            if (!SecurityGroupRuleProtocolType.isValid(ao.getProtocol())) {
                throw new ApiMessageInterceptionException(argerr(ORG_ZSTACK_NETWORK_SECURITYGROUP_10100, "could not add security group rule, because invalid rule protocol[%s], valid protocols are %s", ao.getProtocol(), SecurityGroupRuleProtocolType.getAllProtocol()));
            }

            if (ao.getAction() == null) {
                ao.setAction(SecurityGroupRuleAction.ACCEPT.toString());
            } else {
                if (!SecurityGroupRuleAction.isValid(ao.getAction())) {
                    throw new ApiMessageInterceptionException(argerr(ORG_ZSTACK_NETWORK_SECURITYGROUP_10101, "could not add security group rule, because invalid rule action[%s], valid actions are %s", ao.getAction(), SecurityGroupRuleAction.getAllAction()));
                }
            }

            if (ao.getIpVersion() == null) {
                ao.setIpVersion(IPv6Constants.IPv4);
            } else {
                if (ao.getIpVersion() != IPv6Constants.IPv4 && ao.getIpVersion() != IPv6Constants.IPv6) {
                    throw new ApiMessageInterceptionException(argerr(ORG_ZSTACK_NETWORK_SECURITYGROUP_10102, "could not add security group rule, because invalid rule ipVersion[%d], valid ipVersions are %d/%d", ao.getIpVersion(), IPv6Constants.IPv4, IPv6Constants.IPv6));
                }
            }

            if (StringUtils.isEmpty(ao.getAllowedCidr())) {
                ao.setAllowedCidr(ao.getIpVersion() == IPv6Constants.IPv4 ? SecurityGroupConstant.WORLD_OPEN_CIDR : SecurityGroupConstant.WORLD_OPEN_CIDR_IPV6);
            } else {
                ao.setAllowedCidr(normalizeIpOrPort(ao.getAllowedCidr()));
            }

            if (SecurityGroupRuleType.Egress.toString().equals(ao.getType())) {
                if (ao.getSrcIpRange() != null) {
                    throw new ApiMessageInterceptionException(argerr(ORG_ZSTACK_NETWORK_SECURITYGROUP_10103, "could not add security group rule, because the srcIpRange[%s] is not allowed to set for egress rule", ao.getSrcIpRange()));
                }

                if (checkAllowedCidrValid(ao.getAllowedCidr())) {
                    if (ao.getDstIpRange() != null) {
                        throw new ApiMessageInterceptionException(argerr(ORG_ZSTACK_NETWORK_SECURITYGROUP_10104, "could not add security group rule, because the allowedCidr[%s] and dstIpRange[%s] are in conflict", ao.getAllowedCidr(), ao.getDstIpRange()));
                    }
                    ao.setDstIpRange(ao.getAllowedCidr());
                }

                if (ao.getDstIpRange() != null) {
                    if (ao.getRemoteSecurityGroupUuid() != null) {
                        throw new ApiMessageInterceptionException(argerr(ORG_ZSTACK_NETWORK_SECURITYGROUP_10105, "could not add security group rule, because the ip range[%s] and remoteSecurityGroupUuid[%s] are in conflict", ao.getDstIpRange(), ao.getRemoteSecurityGroupUuid()));
                    }
                    ao.setDstIpRange(normalizeIpOrPort(ao.getDstIpRange()));
                    validateIps(ao.getDstIpRange(), ao.getIpVersion());
                }
            } else {
                if (ao.getDstIpRange() != null) {
                    throw new ApiMessageInterceptionException(argerr(ORG_ZSTACK_NETWORK_SECURITYGROUP_10106, "could not add security group rule, because the dstIpRange[%s] is not allowed to set for ingress rule", ao.getDstIpRange()));
                }

                if (checkAllowedCidrValid(ao.getAllowedCidr())) {
                    if (ao.getSrcIpRange() != null) {
                        throw new ApiMessageInterceptionException(argerr(ORG_ZSTACK_NETWORK_SECURITYGROUP_10107, "could not add security group rule, because the allowedCidr[%s] and srcIpRange[%s] are in conflict", ao.getAllowedCidr(), ao.getSrcIpRange()));
                    }
                    ao.setSrcIpRange(ao.getAllowedCidr());
                }

                if (ao.getSrcIpRange() != null) {
                    if (ao.getRemoteSecurityGroupUuid() != null) {
                        throw new ApiMessageInterceptionException(argerr(ORG_ZSTACK_NETWORK_SECURITYGROUP_10108, "could not add security group rule, because the ip range[%s] and remoteSecurityGroupUuid[%s] are in conflict", ao.getSrcIpRange(), ao.getRemoteSecurityGroupUuid()));
                    }
                    ao.setSrcIpRange(normalizeIpOrPort(ao.getSrcIpRange()));
                    validateIps(ao.getSrcIpRange(), ao.getIpVersion());
                }
            }

            if (ao.getStartPort() == null) {
                ao.setStartPort(-1);
            }

            if (ao.getEndPort() == null) {
                ao.setEndPort(-1);
            }

            if (SecurityGroupRuleProtocolType.ALL.toString().equals(ao.getProtocol()) || SecurityGroupRuleProtocolType.ICMP.toString().equals(ao.getProtocol())) {
                if (ao.getDstPortRange() != null) {
                    throw new ApiMessageInterceptionException(argerr(ORG_ZSTACK_NETWORK_SECURITYGROUP_10109, "could not add security group rule, because the protocol type ALL or ICMP cant not set dstPortRange[%s]", ao.getDstPortRange()));
                }
                if (ao.getStartPort() != -1 || ao.getEndPort() != -1) {
                    throw new ApiMessageInterceptionException(argerr(ORG_ZSTACK_NETWORK_SECURITYGROUP_10110, "could not add security group rule, because the protocol type ALL or ICMP cant not set startPort or endPort"));
                }
            } else {
                if (ao.getStartPort() >= SecurityGroupConstant.PORT_NUMBER_MIN && ao.getEndPort() <= SecurityGroupConstant.PORT_NUMBER_MAX) {
                    if (ao.getStartPort() > ao.getEndPort()) {
                        throw new ApiMessageInterceptionException(argerr(ORG_ZSTACK_NETWORK_SECURITYGROUP_10111, "could not add security group rule, because invalid rule endPort[%d], endPort must be greater than or equal to startPort[%d]", ao.getEndPort(), ao.getStartPort()));
                    }
                    if (ao.getDstPortRange() != null) {
                        throw new ApiMessageInterceptionException(argerr(ORG_ZSTACK_NETWORK_SECURITYGROUP_10112, "could not add security group rule, because dstPortRange[%s] and starPort[%s] are in conflict", ao.getDstPortRange(), ao.getStartPort()));
                    }


                    if (ao.getStartPort().equals(ao.getEndPort())) {
                        ao.setDstPortRange(String.valueOf(ao.getStartPort()));
                    } else {
                        ao.setDstPortRange(String.format("%s-%s", ao.getStartPort(), ao.getEndPort()));
                    }
                }

                if (ao.getDstPortRange() == null) {
                    throw new ApiMessageInterceptionException(argerr(ORG_ZSTACK_NETWORK_SECURITYGROUP_10113, "could not add security group rule, because the protocol type TCP/UDP must set dstPortRange"));
                }
                ao.setDstPortRange(normalizeIpOrPort(ao.getDstPortRange()));
                validatePorts(ao.getDstPortRange());
            }
        }

        // Deduplicate in API
        for (int i = 0; i < newRules.size() - 1; i++) {
            for (int j = newRules.size() - 1; j > i; j--) {
                if (newRules.get(i).equals(newRules.get(j))) {
                    throw new ApiMessageInterceptionException(argerr(ORG_ZSTACK_NETWORK_SECURITYGROUP_10114, "could not add security group rule, because rule[%s] and rule[%s] are dupilicated",
                            JSONObjectUtil.toJsonString(newRules.get(i)), JSONObjectUtil.toJsonString(newRules.get(j))));
                }
            }
        }

        // Deduplicate in DB
        List<SecurityGroupRuleVO> vos = Q.New(SecurityGroupRuleVO.class).eq(SecurityGroupRuleVO_.securityGroupUuid, sgUuid).list();

        for (SecurityGroupRuleVO vo : vos) {
            APIAddSecurityGroupRuleMsg.SecurityGroupRuleAO ao = new APIAddSecurityGroupRuleMsg.SecurityGroupRuleAO();
            ao.setType(vo.getType().toString());
            ao.setAllowedCidr(vo.getAllowedCidr());
            ao.setProtocol(vo.getProtocol().toString());
            ao.setStartPort(vo.getStartPort());
            ao.setEndPort(vo.getEndPort());
            ao.setIpVersion(vo.getIpVersion());
            ao.setRemoteSecurityGroupUuid(vo.getRemoteSecurityGroupUuid());
            ao.setAction(vo.getAction());
            ao.setSrcIpRange(vo.getSrcIpRange());
            ao.setDstIpRange(vo.getDstIpRange());
            ao.setDstPortRange(vo.getDstPortRange());
            for (APIAddSecurityGroupRuleMsg.SecurityGroupRuleAO sao : newRules) {
                if (ao.equals(sao)) {
                    throw new ApiMessageInterceptionException(argerr(ORG_ZSTACK_NETWORK_SECURITYGROUP_10115, "could not add security group rule, because rule[%s] is duplicated to rule[uuid:%s] in datebase", JSONObjectUtil.toJsonString(sao), vo.getUuid()));
                }
            }
        }

        int ingressRuleCount = vos.stream().filter(vo -> SecurityGroupRuleType.Ingress.equals(vo.getType()) && vo.getPriority() != SecurityGroupConstant.DEFAULT_RULE_PRIORITY).collect(Collectors.toList()).size();
        int egressRuleCount = vos.stream().filter(vo -> SecurityGroupRuleType.Egress.equals(vo.getType()) && vo.getPriority() != SecurityGroupConstant.DEFAULT_RULE_PRIORITY).collect(Collectors.toList()).size();
        int toCreateIngressRuleCount = newRules.stream().filter(ao -> SecurityGroupRuleType.Ingress.toString().equals(ao.getType())).collect(Collectors.toList()).size();
        int toCreateEgressRuleCount = newRules.stream().filter(ao -> SecurityGroupRuleType.Egress.toString().equals(ao.getType())).collect(Collectors.toList()).size();

        if (ingressRuleCount >= SecurityGroupGlobalConfig.SECURITY_GROUP_RULES_NUM_LIMIT.value(Integer.class) && toCreateIngressRuleCount > 0) {
            throw new ApiMessageInterceptionException(argerr(ORG_ZSTACK_NETWORK_SECURITYGROUP_10116, "could not add security group rule, because security group %s rules has reached the maximum limit[%d]",
                    SecurityGroupRuleType.Ingress, SecurityGroupGlobalConfig.SECURITY_GROUP_RULES_NUM_LIMIT.value(Integer.class)));
        }
        if (egressRuleCount >= SecurityGroupGlobalConfig.SECURITY_GROUP_RULES_NUM_LIMIT.value(Integer.class) && toCreateEgressRuleCount > 0) {
            throw new ApiMessageInterceptionException(argerr(ORG_ZSTACK_NETWORK_SECURITYGROUP_10117, "could not add security group rule, because security group %s rules has reached the maximum limit[%d]",
                    SecurityGroupRuleType.Egress, SecurityGroupGlobalConfig.SECURITY_GROUP_RULES_NUM_LIMIT.value(Integer.class)));
        }
        if ((ingressRuleCount + toCreateIngressRuleCount) > SecurityGroupGlobalConfig.SECURITY_GROUP_RULES_NUM_LIMIT.value(Integer.class)) {
            throw new ApiMessageInterceptionException(argerr(ORG_ZSTACK_NETWORK_SECURITYGROUP_10118, "could not add security group rule, because security group %s rules number[%d] is out of max limit[%d]",
                    SecurityGroupRuleType.Ingress, (ingressRuleCount + toCreateIngressRuleCount), SecurityGroupGlobalConfig.SECURITY_GROUP_RULES_NUM_LIMIT.value(Integer.class)));
        }
        if ((egressRuleCount + toCreateEgressRuleCount) > SecurityGroupGlobalConfig.SECURITY_GROUP_RULES_NUM_LIMIT.value(Integer.class)) {
            throw new ApiMessageInterceptionException(argerr(ORG_ZSTACK_NETWORK_SECURITYGROUP_10119, "could not add security group rule, because security group %s rules number[%d] is out of max limit[%d]",
                    SecurityGroupRuleType.Egress, (egressRuleCount + toCreateEgressRuleCount), SecurityGroupGlobalConfig.SECURITY_GROUP_RULES_NUM_LIMIT.value(Integer.class)));
        }
        if (msg.getPriority() > SecurityGroupGlobalConfig.SECURITY_GROUP_RULES_NUM_LIMIT.value(Integer.class) && toCreateIngressRuleCount > 0) {
            throw new ApiMessageInterceptionException(argerr(ORG_ZSTACK_NETWORK_SECURITYGROUP_10120, "could not add security group rule, because priority[%d] exceeds the maximum allowed priority [%d]", msg.getPriority(), SecurityGroupGlobalConfig.SECURITY_GROUP_RULES_NUM_LIMIT.value(Integer.class)));
        }
        if (msg.getPriority() > SecurityGroupGlobalConfig.SECURITY_GROUP_RULES_NUM_LIMIT.value(Integer.class) && toCreateEgressRuleCount > 0) {
            throw new ApiMessageInterceptionException(argerr(ORG_ZSTACK_NETWORK_SECURITYGROUP_10121, "could not add security group rule, because priority[%d] exceeds the maximum allowed priority [%d]", msg.getPriority(), SecurityGroupGlobalConfig.SECURITY_GROUP_RULES_NUM_LIMIT.value(Integer.class)));
        }
    }

    private void validate(APICreateSecurityGroupMsg msg) {
        if (msg.getIpVersion() == null) {
            msg.setIpVersion(IPv6Constants.IPv4);
        }
    }
}
