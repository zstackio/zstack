package org.zstack.test.core.identity;

import org.junit.Test;
import org.zstack.header.errorcode.ErrorCode;
import org.zstack.header.identity.role.RoleInventory;
import org.zstack.header.identity.role.api.APICreateRoleEvent;
import org.zstack.header.identity.role.api.APICreateRoleMsg;
import org.zstack.header.identity.role.api.APIDetachPolicyFromRoleEvent;
import org.zstack.header.identity.role.api.APIDetachPolicyFromRoleMsg;
import org.zstack.header.identity.role.api.APIDetachRoleFromAccountEvent;
import org.zstack.header.identity.role.api.APIDetachRoleFromAccountMsg;
import org.zstack.header.other.APIAuditor;

import java.util.List;
import java.util.stream.Collectors;

import static java.util.Arrays.asList;
import static java.util.Collections.singletonList;
import static org.junit.Assert.assertEquals;

/** The audit records of these calls name the role, and the account or policy that was taken from it. */
public class TestRoleApiAuditors {
    private static List<String> named(List<APIAuditor.Result> results) {
        return results.stream().map(r -> r.getResourceType().getSimpleName() + " " + r.getResourceUuid())
                .collect(Collectors.toList());
    }

    @Test
    public void aRoleCreatedWithoutPoliciesIsNamed() {
        RoleInventory role = new RoleInventory();
        role.setUuid("role-uuid");
        APICreateRoleEvent evt = new APICreateRoleEvent("api-uuid");
        evt.setInventory(role);

        APICreateRoleMsg msg = new APICreateRoleMsg();
        assertEquals(singletonList("RoleVO role-uuid"), named(singletonList(msg.audit(msg, evt))));
    }

    @Test
    public void aRoleThatCouldNotBeCreatedStillLeavesARecord() {
        APICreateRoleEvent evt = new APICreateRoleEvent("api-uuid");
        evt.setError(new ErrorCode());

        APICreateRoleMsg msg = new APICreateRoleMsg();
        assertEquals(singletonList("RoleVO "), named(singletonList(msg.audit(msg, evt))));
    }

    @Test
    public void aRoleTakenFromAnAccountNamesBoth() {
        APIDetachRoleFromAccountMsg msg = new APIDetachRoleFromAccountMsg();
        msg.setRoleUuid("role-uuid");
        msg.setAccountUuid("account-uuid");

        assertEquals(asList("RoleVO role-uuid", "AccountVO account-uuid"),
                named(msg.multiAudit(msg, new APIDetachRoleFromAccountEvent("api-uuid"))));
    }

    @Test
    public void aPolicyTakenFromARoleNamesBoth() {
        APIDetachPolicyFromRoleMsg msg = new APIDetachPolicyFromRoleMsg();
        msg.setRoleUuid("role-uuid");
        msg.setPolicyUuid("policy-uuid");

        assertEquals(asList("RoleVO role-uuid", "PolicyVO policy-uuid"),
                named(msg.multiAudit(msg, new APIDetachPolicyFromRoleEvent("api-uuid"))));
    }
}
