package org.zstack.network.securitygroup;

import org.springframework.beans.factory.annotation.Autowired;
import org.zstack.core.db.Q;
import org.zstack.core.db.SQL;
import org.zstack.core.plugin.DeclaredCheck;
import org.zstack.header.identity.AccountType;
import org.zstack.header.identity.AccountVO;
import org.zstack.header.identity.AccountVO_;
import org.zstack.header.errorcode.OperationFailureException;
import org.zstack.header.identity.AccountConstant;
import org.zstack.header.identity.IdentityErrors;
import org.zstack.header.identity.SessionInventory;
import org.zstack.header.identity.SharedResourceVO;
import org.zstack.header.identity.SharedResourceVO_;
import org.zstack.identity.AccountManager;

import javax.persistence.LockModeType;
import java.util.*;
import java.util.stream.Collectors;

import static org.zstack.core.Platform.err;
import static org.zstack.core.Platform.operr;
import static org.zstack.utils.clouderrorcode.CloudOperationsErrorCode.*;

public class SecurityGroupPermissionChecker {
    @Autowired
    private AccountManager acntMgr;
    @Autowired
    private DeclaredCheck declaredCheck;

    /**
     * Checks use of an existing group through admin access, ownership, or a read sharing grant.
     */
    boolean canUse(String accountUuid, String securityGroupUuid) {
        if (accountUuid == null || !Q.New(SecurityGroupVO.class).eq(SecurityGroupVO_.uuid, securityGroupUuid).isExists()) {
            return false;
        }

        if (AccountConstant.isAdminPermission(accountUuid) || accountUuid.equals(acntMgr.getOwnerAccountUuidOfResource(securityGroupUuid))) {
            return true;
        }

        return !SQL.New("select s.id from SharedResourceVO s where s.resourceUuid = :sgUuid" +
                        " and (s.toPublic = true or s.receiverAccountUuid = :accountUuid) and s.permission in (:permissions)", Long.class)
                .param("sgUuid", securityGroupUuid).param("accountUuid", accountUuid)
                .param("permissions", java.util.Arrays.asList(SharedResourceVO.PERMISSION_READ, SharedResourceVO.PERMISSION_READ | SharedResourceVO.PERMISSION_WRITE)).limit(1).list().isEmpty();
    }

    /**
     * Rejects any group that the resource account has no permission to use.
     */
    void checkUse(String accountUuid, List<String> securityGroupUuids) {
        for (String uuid : securityGroupUuids) {
            if (!canUse(accountUuid, uuid)) {
                throw new OperationFailureException(err(ORG_ZSTACK_NETWORK_SECURITYGROUP_10133, IdentityErrors.PERMISSION_DENIED,
                        "account[uuid:%s] has no permission to use security group[uuid:%s]", accountUuid, uuid));
            }
        }
    }

    /**
     * Identifies an admin-owned group that the resource account has no permission to use.
     */
    public boolean isHiddenAdminSecurityGroup(String accountUuid, String securityGroupUuid) {
        return AccountConstant.isAdminPermission(acntMgr.getOwnerAccountUuidOfResource(securityGroupUuid))
                && !canUse(accountUuid, securityGroupUuid);
    }

    /**
     * Returns hidden admin groups in their first-occurrence order in the input.
     */
    Set<String> getHiddenAdminSecurityGroupUuids(String accountUuid, Collection<String> securityGroupUuids) {
        Set<String> hidden = new LinkedHashSet<>();
        for (String uuid : new LinkedHashSet<>(securityGroupUuids)) {
            if (isHiddenAdminSecurityGroup(accountUuid, uuid)) {
                hidden.add(uuid);
            }
        }
        return hidden;
    }

    /**
     * Checks requested permissions and trusted backend inheritance for each L3.
     * Inherited groups must still belong to admin and appear in the final configuration on that L3.
     */
    void validateCreateSecurityGroupSelection(String accountUuid, Map<String, List<String>> groups,
                                             Map<String, List<String>> requested, Map<String, List<String>> inherited) {
        if (requested == null || inherited == null) {
            throw new OperationFailureException(operr(ORG_ZSTACK_NETWORK_SECURITYGROUP_10146, "could not check vm security groups because the list of requested or inherited groups is missing"));
        }

        Set<String> checked = requested.values().stream().flatMap(Collection::stream)
                .collect(Collectors.toCollection(LinkedHashSet::new));
        // Explicit selections still require permission when the same UUID is also inherited.
        checkUse(accountUuid, new ArrayList<>(checked));
        for (Map.Entry<String, List<String>> entry : groups.entrySet()) {
            List<String> inheritedUuids = inherited.getOrDefault(entry.getKey(), Collections.emptyList());
            for (String uuid : inheritedUuids) {
                if (!AccountConstant.isAdminPermission(acntMgr.getOwnerAccountUuidOfResource(uuid)) || !entry.getValue().contains(uuid)) {
                    throw new OperationFailureException(operr(ORG_ZSTACK_NETWORK_SECURITYGROUP_10143,
                            "cannot inherit security group[uuid:%s] on L3 network[uuid:%s]. The group must be owned by the initial admin account and included in the vm security group list for that network", uuid, entry.getKey()));
                }
            }
            List<String> toCheck = entry.getValue().stream().filter(uuid -> !inheritedUuids.contains(uuid))
                    .filter(checked::add).collect(Collectors.toList());
            checkUse(accountUuid, toCheck);
        }
    }

    /**
     * Checks group use for the VM owner, allowing admin to manage bindings of its own groups.
     */
    void checkBindingUse(SessionInventory session, String vmAccountUuid, List<String> securityGroupUuids) {
        List<String> toCheck = new ArrayList<>(securityGroupUuids);
        if (AccountConstant.isAdminPermission(session)) {
            toCheck.removeIf(uuid -> session.getAccountUuid().equals(acntMgr.getOwnerAccountUuidOfResource(uuid)));
        }
        checkUse(vmAccountUuid, toCheck);
    }

    /**
     * Requires the caller to be admin or the owner of the group.
     */
    public void checkManage(SessionInventory session, String securityGroupUuid) {
        if (!AccountConstant.isAdminPermission(session) && !session.getAccountUuid().equals(acntMgr.getOwnerAccountUuidOfResource(securityGroupUuid))) {
            throw new OperationFailureException(err(ORG_ZSTACK_NETWORK_SECURITYGROUP_10134, IdentityErrors.PERMISSION_DENIED,
                    "account[uuid:%s] has no permission to modify security group[uuid:%s]", session.getAccountUuid(), securityGroupUuid));
        }
    }

    /**
     * Requires an existing admin-owned group before its sharing scope can be changed.
     */
    void checkShareable(String securityGroupUuid) {
        if (!Q.New(SecurityGroupVO.class).eq(SecurityGroupVO_.uuid, securityGroupUuid).isExists()) {
            throw new OperationFailureException(operr(ORG_ZSTACK_NETWORK_SECURITYGROUP_10140, "security group[uuid:%s] does not exist", securityGroupUuid));
        }
        if (!AccountConstant.isAdminPermission(acntMgr.getOwnerAccountUuidOfResource(securityGroupUuid))) {
            throw new OperationFailureException(operr(ORG_ZSTACK_NETWORK_SECURITYGROUP_10135, "cannot share security group[uuid:%s] because it is not owned by the initial admin account", securityGroupUuid));
        }
    }

    /**
     * Returns whether any sharing record exists for the group.
     */
    boolean isShared(String securityGroupUuid) {
        return Q.New(SharedResourceVO.class).eq(SharedResourceVO_.resourceUuid, securityGroupUuid).isExists();
    }

    /**
     * Evaluates use permission under the requested final sharing scope.
     */
    private boolean canUseAfterSharing(String accountUuid, String ownerAccountUuid, boolean targetPublic, List<String> targetAccounts) {
        return AccountConstant.isAdminPermission(accountUuid) || (accountUuid != null && accountUuid.equals(ownerAccountUuid))
                || targetPublic || targetAccounts.contains(accountUuid);
    }

    /**
     * Rejects scope reductions that remove permission from accounts with NIC or external rule references.
     * Existing hidden admin bindings are not treated as recalled sharing grants.
     */
    void checkSharingReferences(String securityGroupUuid, boolean targetPublic, List<String> targetAccounts) {
        String ownerAccountUuid = acntMgr.getOwnerAccountUuidOfResource(securityGroupUuid);
        for (VmNicSecurityGroupRefVO ref : Q.New(VmNicSecurityGroupRefVO.class).eq(VmNicSecurityGroupRefVO_.securityGroupUuid, securityGroupUuid).<VmNicSecurityGroupRefVO>list()) {
            String accountUuid = acntMgr.getOwnerAccountUuidOfResource(ref.getVmInstanceUuid());
            if (canUse(accountUuid, securityGroupUuid) && !canUseAfterSharing(accountUuid, ownerAccountUuid, targetPublic, targetAccounts)) {
                throw new OperationFailureException(operr(ORG_ZSTACK_NETWORK_SECURITYGROUP_10136, "cannot revoke access to security group[uuid:%s] for account[uuid:%s] because vm[uuid:%s] still uses it on nic[uuid:%s]",
                        securityGroupUuid, accountUuid, ref.getVmInstanceUuid(), ref.getVmNicUuid()));
            }
        }

        for (SecurityGroupRuleVO rule : Q.New(SecurityGroupRuleVO.class).eq(SecurityGroupRuleVO_.remoteSecurityGroupUuid, securityGroupUuid)
                .notEq(SecurityGroupRuleVO_.securityGroupUuid, securityGroupUuid).<SecurityGroupRuleVO>list()) {
            String accountUuid = acntMgr.getOwnerAccountUuidOfResource(rule.getSecurityGroupUuid());
            if (canUse(accountUuid, securityGroupUuid) && !canUseAfterSharing(accountUuid, ownerAccountUuid, targetPublic, targetAccounts)) {
                throw new OperationFailureException(operr(ORG_ZSTACK_NETWORK_SECURITYGROUP_10149, "cannot revoke access to security group[uuid:%s] for account[uuid:%s] because security group[uuid:%s] still references it in rule[uuid:%s]",
                        securityGroupUuid, accountUuid, rule.getSecurityGroupUuid(), rule.getUuid()));
            }
        }
    }

    /**
     * Blocks deletion of shared groups with NIC bindings or external rule references.
     * Private groups retain the existing deletion behavior.
     */
    void checkDelete(String securityGroupUuid) {
        if (!isShared(securityGroupUuid)) {
            return;
        }
        VmNicSecurityGroupRefVO ref = Q.New(VmNicSecurityGroupRefVO.class).eq(VmNicSecurityGroupRefVO_.securityGroupUuid, securityGroupUuid).limit(1).find();
        if (ref != null) {
            throw new OperationFailureException(operr(ORG_ZSTACK_NETWORK_SECURITYGROUP_10137, "cannot delete shared security group[uuid:%s] because vm[uuid:%s] still uses it on nic[uuid:%s]",
                    securityGroupUuid, ref.getVmInstanceUuid(), ref.getVmNicUuid()));
        }
        SecurityGroupRuleVO rule = Q.New(SecurityGroupRuleVO.class).eq(SecurityGroupRuleVO_.remoteSecurityGroupUuid, securityGroupUuid)
                .notEq(SecurityGroupRuleVO_.securityGroupUuid, securityGroupUuid).limit(1).find();
        if (rule != null) {
            throw new OperationFailureException(operr(ORG_ZSTACK_NETWORK_SECURITYGROUP_10150, "cannot delete shared security group[uuid:%s] because security group[uuid:%s] still references it in rule[uuid:%s]",
                    securityGroupUuid, rule.getSecurityGroupUuid(), rule.getUuid()));
        }
    }

    /**
     * Requires use permission unless an explicit policy retains existing hidden admin protection.
     */
    void checkVmOwnerChange(String vmUuid, String targetAccountUuid, boolean fromAdmin) {
        List<String> sgUuids = Q.New(VmNicSecurityGroupRefVO.class).select(VmNicSecurityGroupRefVO_.securityGroupUuid)
                .eq(VmNicSecurityGroupRefVO_.vmInstanceUuid, vmUuid).listValues();
        Set<String> hidden = new LinkedHashSet<>();
        for (String sgUuid : sgUuids) {
            if (canUse(targetAccountUuid, sgUuid)) {
                continue;
            }
            if (!fromAdmin || targetAccountUuid == null || !declaredCheck.hasProvider(DeclaredCheck.VM_OWNER_SECURITY_GROUP)
                    || !Q.New(SecurityGroupVO.class).eq(SecurityGroupVO_.uuid, sgUuid).isExists()
                    || !AccountConstant.isAdminPermission(acntMgr.getOwnerAccountUuidOfResource(sgUuid))) {
                throw ownerChangeDenied(vmUuid, targetAccountUuid, sgUuid);
            }
            hidden.add(sgUuid);
        }
        if (hidden.isEmpty()) {
            return;
        }

        // The existing bindings stay admin-managed. This decision never grants use of a group.
        AccountType type = Q.New(AccountVO.class).select(AccountVO_.type).eq(AccountVO_.uuid, targetAccountUuid).findValue();
        if (type == null || !declaredCheck.allows(DeclaredCheck.VM_OWNER_SECURITY_GROUP,
                Collections.singletonMap("targetAccountType", type.name()))
                || !protectionUnchanged(vmUuid, hidden, sgUuids)) {
            throw ownerChangeDenied(vmUuid, targetAccountUuid, hidden.iterator().next());
        }
    }

    // Only lock after the callback returns. Keep the original no-provider and ordinary grant paths unchanged.
    private boolean protectionUnchanged(String vmUuid, Set<String> hidden, List<String> groups) {
        Set<String> resources = new TreeSet<>(hidden);
        resources.add(vmUuid);
        List<String> owned = SQL.New("select r.resourceUuid from AccountResourceRefVO r where r.resourceUuid in (:resources)" +
                        " and r.accountUuid = :admin and r.ownerAccountUuid = :admin order by r.resourceUuid", String.class)
                .param("resources", resources).param("admin", AccountConstant.INITIAL_SYSTEM_ADMIN_UUID)
                .lock(LockModeType.PESSIMISTIC_WRITE).list();
        if (owned.size() != resources.size() || !resources.equals(new HashSet<>(owned))) {
            return false;
        }

        List<String> current = SQL.New("select r.securityGroupUuid from VmNicSecurityGroupRefVO r where r.vmInstanceUuid = :vmUuid", String.class)
                .param("vmUuid", vmUuid).lock(LockModeType.PESSIMISTIC_READ).list();
        return groups.stream().sorted().collect(Collectors.toList()).equals(current.stream().sorted().collect(Collectors.toList()));
    }

    private OperationFailureException ownerChangeDenied(String vmUuid, String targetAccountUuid, String sgUuid) {
        return new OperationFailureException(operr(ORG_ZSTACK_NETWORK_SECURITYGROUP_10138, "cannot transfer vm[uuid:%s] to account[uuid:%s] because the account has no permission to use security group[uuid:%s]. Detach the security group first",
                vmUuid, targetAccountUuid, sgUuid));
    }
}
