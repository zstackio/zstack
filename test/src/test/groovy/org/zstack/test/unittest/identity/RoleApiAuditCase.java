package org.zstack.test.unittest.identity;

import org.junit.Test;
import org.zstack.header.errorcode.ErrorCode;
import org.zstack.header.identity.role.RoleInventory;
import org.zstack.header.identity.role.api.APICreateRoleEvent;
import org.zstack.header.identity.role.api.APICreateRoleMsg;
import org.zstack.header.identity.role.api.APIDetachPolicyFromRoleEvent;
import org.zstack.header.identity.role.api.APIDetachPolicyFromRoleMsg;
import org.zstack.header.identity.role.api.APIDetachRoleFromAccountEvent;
import org.zstack.header.identity.role.api.APIDetachRoleFromAccountMsg;
import org.zstack.header.message.APIEvent;
import org.zstack.header.message.APIMessage;
import org.zstack.header.other.APIAuditor;
import org.zstack.header.other.APIMultiAuditor;

import java.util.Collections;
import java.util.List;
import java.util.stream.Collectors;

import static java.util.Arrays.asList;
import static java.util.Collections.singletonList;
import static org.junit.Assert.assertEquals;

/**
 * The audit records of these calls name the role, and the account or policy that was taken from it.
 */
public class RoleApiAuditCase {
    private static List<String> named(APIMessage msg, APIEvent evt) {
        List<APIAuditor.Result> results = Collections.emptyList();
        if (msg instanceof APIAuditor) {
            results = singletonList(((APIAuditor) msg).audit(msg, evt));
        } else if (msg instanceof APIMultiAuditor) {
            results = ((APIMultiAuditor) msg).multiAudit(msg, evt);
        }
        return results.stream().map(r -> r.getResourceType().getSimpleName() + " " + r.getResourceUuid())
                .collect(Collectors.toList());
    }

    @Test
    public void aRoleCreatedWithoutPoliciesIsNamed() {
        RoleInventory role = new RoleInventory();
        role.setUuid("role-uuid");
        APICreateRoleEvent evt = new APICreateRoleEvent("api-uuid");
        evt.setInventory(role);

        assertEquals(singletonList("RoleVO role-uuid"), named(new APICreateRoleMsg(), evt));
    }

    @Test
    public void aRoleThatCouldNotBeCreatedStillLeavesARecord() {
        APICreateRoleEvent evt = new APICreateRoleEvent("api-uuid");
        evt.setError(new ErrorCode());

        assertEquals(singletonList("RoleVO "), named(new APICreateRoleMsg(), evt));
    }

    @Test
    public void aRoleTakenFromAnAccountNamesBoth() {
        APIDetachRoleFromAccountMsg msg = new APIDetachRoleFromAccountMsg();
        msg.setRoleUuid("role-uuid");
        msg.setAccountUuid("account-uuid");

        assertEquals(asList("RoleVO role-uuid", "AccountVO account-uuid"),
                named(msg, new APIDetachRoleFromAccountEvent("api-uuid")));
    }

    @Test
    public void aPolicyTakenFromARoleNamesBoth() {
        APIDetachPolicyFromRoleMsg msg = new APIDetachPolicyFromRoleMsg();
        msg.setRoleUuid("role-uuid");
        msg.setPolicyUuid("policy-uuid");

        assertEquals(asList("RoleVO role-uuid", "PolicyVO policy-uuid"),
                named(msg, new APIDetachPolicyFromRoleEvent("api-uuid")));
    }
}
