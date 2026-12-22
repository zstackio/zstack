package org.zstack.header.identity.role.api;

import org.springframework.http.HttpMethod;
import org.zstack.header.Constants;
import org.zstack.header.identity.AccountVO;
import org.zstack.header.identity.role.RoleVO;
import org.zstack.header.message.APIDeleteMessage;
import org.zstack.header.message.APIEvent;
import org.zstack.header.message.APIMessage;
import org.zstack.header.message.APIParam;
import org.zstack.header.other.APIAuditor;
import org.zstack.header.other.APIMultiAuditor;
import org.zstack.header.rest.RestRequest;

import java.util.List;

import static java.util.Arrays.asList;

@RestRequest(path = "/identities/accounts/{accountUuid}/roles/{roleUuid}", method = HttpMethod.DELETE, responseClass = APIDetachRoleFromAccountEvent.class, morphTransform = Constants.MORPH_TRANSFORM_IAM1)
public class APIDetachRoleFromAccountMsg extends APIDeleteMessage implements RoleMessage, APIMultiAuditor {
    @APIParam
    private String roleUuid;
    @APIParam
    private String accountUuid;

    public String getRoleUuid() {
        return roleUuid;
    }

    public void setRoleUuid(String roleUuid) {
        this.roleUuid = roleUuid;
    }

    public String getAccountUuid() {
        return accountUuid;
    }

    public void setAccountUuid(String accountUuid) {
        this.accountUuid = accountUuid;
    }

    public static APIDetachRoleFromAccountMsg __example__() {
        APIDetachRoleFromAccountMsg msg = new APIDetachRoleFromAccountMsg();

        msg.setRoleUuid(uuid());
        msg.setAccountUuid(uuid());

        return msg;
    }

    @Override
    public List<APIAuditor.Result> multiAudit(APIMessage msg, APIEvent rsp) {
        APIDetachRoleFromAccountMsg amsg = (APIDetachRoleFromAccountMsg) msg;
        return asList(new APIAuditor.Result(amsg.getRoleUuid(), RoleVO.class),
                new APIAuditor.Result(amsg.getAccountUuid(), AccountVO.class));
    }
}
