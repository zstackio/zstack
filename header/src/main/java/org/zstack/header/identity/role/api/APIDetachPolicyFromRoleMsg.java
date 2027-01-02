package org.zstack.header.identity.role.api;

import org.springframework.http.HttpMethod;
import org.zstack.header.identity.PolicyVO;
import org.zstack.header.identity.role.RoleVO;
import org.zstack.header.message.APIEvent;
import org.zstack.header.message.APIMessage;
import org.zstack.header.message.APIParam;
import org.zstack.header.other.APIAuditor;
import org.zstack.header.other.APIMultiAuditor;
import org.zstack.header.rest.RestRequest;

import java.util.List;

import static java.util.Arrays.asList;

@RestRequest(path = "/identities/policies/{policyUuid}/roles/{roleUuid}", method = HttpMethod.DELETE, responseClass = APIDetachPolicyFromRoleEvent.class)
public class APIDetachPolicyFromRoleMsg extends APIMessage implements RoleMessage, APIMultiAuditor {
    @APIParam
    private String roleUuid;
    @APIParam
    private String policyUuid;

    public String getRoleUuid() {
        return roleUuid;
    }

    public void setRoleUuid(String roleUuid) {
        this.roleUuid = roleUuid;
    }

    public String getPolicyUuid() {
        return policyUuid;
    }

    public void setPolicyUuid(String policyUuid) {
        this.policyUuid = policyUuid;
    }

    public static APIDetachPolicyFromRoleMsg __example__() {
        APIDetachPolicyFromRoleMsg msg = new APIDetachPolicyFromRoleMsg();
        msg.setRoleUuid(uuid());
        msg.setPolicyUuid(uuid());

        return msg;
    }

    @Override
    public List<APIAuditor.Result> multiAudit(APIMessage msg, APIEvent rsp) {
        APIDetachPolicyFromRoleMsg amsg = (APIDetachPolicyFromRoleMsg) msg;
        return asList(new APIAuditor.Result(amsg.getRoleUuid(), RoleVO.class),
                new APIAuditor.Result(amsg.getPolicyUuid(), PolicyVO.class));
    }
}
