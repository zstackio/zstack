package org.zstack.tag;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.transaction.annotation.Transactional;
import org.zstack.core.db.DatabaseFacade;
import org.zstack.core.db.SimpleQuery;
import org.zstack.core.db.SimpleQuery.Op;
import org.zstack.core.errorcode.ErrorFacade;
import org.zstack.header.apimediator.ApiMessageInterceptionException;
import org.zstack.header.apimediator.ApiMessageInterceptor;
import org.zstack.header.errorcode.OperationFailureException;
import org.zstack.header.identity.IdentityErrors;
import org.zstack.header.message.APIMessage;
import org.zstack.header.tag.*;
import org.zstack.identity.QuotaUtil;

import javax.persistence.TypedQuery;

import static org.zstack.core.Platform.*;
import static org.zstack.utils.clouderrorcode.CloudOperationsErrorCode.*;

/**
 */
public class TagApiInterceptor implements ApiMessageInterceptor {
    @Autowired
    private DatabaseFacade dbf;
    @Autowired
    private ErrorFacade errf;
    @Autowired
    private TagManager tagMgr;
    @Autowired
    private TagManagerImpl tagMgrImpl;

    @Override
    public APIMessage intercept(APIMessage msg) throws ApiMessageInterceptionException {
        if (msg instanceof APIDeleteTagMsg) {
            validate((APIDeleteTagMsg) msg);
        } else if (msg instanceof APIAbstractCreateTagMsg) {
            validate((APIAbstractCreateTagMsg) msg);
        } else if (msg instanceof APIUpdateSystemTagMsg) {
            validate((APIUpdateSystemTagMsg) msg);
        } else if (msg instanceof APICreateSystemTagsMsg) {
            validate((APICreateSystemTagsMsg) msg);
        }

        return msg;
    }

    private void validate(APICreateSystemTagsMsg msg) {
        if (!tagMgr.getManagedEntityNames().contains(msg.getResourceType())) {
            throw new ApiMessageInterceptionException(argerr(ORG_ZSTACK_TAG_10009, "no resource type[%s] found in tag system", msg.getResourceType()));
        }

        msg.getTags().forEach(tagMgrImpl::validateSensitiveTagInput);
        for (String tag : msg.getTags()) {
            // early return if new system tag match resource config
            if (tagMgr.isResourceConfigSystemTag(tag)) {
                return;
            }

            try {
                tagMgr.validateSystemTag(msg.getResourceUuid(), msg.getResourceType(), tag);
            } catch (OperationFailureException oe) {
                throw new ApiMessageInterceptionException(oe.getErrorCode());
            }
            checkIfResourceHasThisTagType(msg.getResourceUuid(), msg.getResourceType());
        }

    }

    private void validate(APIUpdateSystemTagMsg msg) {
        SystemTagVO vo = dbf.findByUuid(msg.getUuid(), SystemTagVO.class);
        tagMgrImpl.validateSensitiveTagInput(msg.getTag());
        try {
            tagMgr.validateSystemTag(vo.getResourceUuid(), vo.getResourceType(), msg.getTag());
        } catch (OperationFailureException oe) {
            throw new ApiMessageInterceptionException(oe.getErrorCode());
        }
    }


    private void validate(APIAbstractCreateTagMsg msg) {
        if (!tagMgr.getManagedEntityNames().contains(msg.getResourceType())) {
            throw new ApiMessageInterceptionException(argerr(ORG_ZSTACK_TAG_10010, "no resource type[%s] found in tag system", msg.getResourceType()));
        }

        if (msg instanceof APICreateSystemTagMsg) {
            tagMgrImpl.validateSensitiveTagInput(msg.getTag());
            // early return if new system tag match resource config
            if (tagMgr.isResourceConfigSystemTag(msg.getTag())) {
                return;
            }

            try {
                tagMgr.validateSystemTag(msg.getResourceUuid(), msg.getResourceType(), msg.getTag());
            } catch (OperationFailureException oe) {
                throw new ApiMessageInterceptionException(oe.getErrorCode());
            }
            checkIfResourceHasThisTagType(msg.getResourceUuid(), msg.getResourceType());
        }
    }

    private void validate(APIDeleteTagMsg msg) {
        SimpleQuery<SystemTagVO> q = dbf.createQuery(SystemTagVO.class);
        q.add(SystemTagVO_.uuid, Op.EQ, msg.getUuid());
        q.add(SystemTagVO_.inherent, Op.EQ, true);
        if (q.isExists()) {
            throw new ApiMessageInterceptionException(operr(ORG_ZSTACK_TAG_10011, "tag[uuid:%s] is an inherent system tag, can not be removed", msg.getUuid()));
        }

        boolean userTag = dbf.isExist(msg.getUuid(), UserTagVO.class);
        boolean sysTag = dbf.isExist(msg.getUuid(), SystemTagVO.class);
        boolean tagPattern = dbf.isExist(msg.getUuid(), TagPatternVO.class);
        if (!new QuotaUtil().isAdminAccount(msg.getSession().getAccountUuid())) {
            if (userTag) {
                checkAccountForUserTag(msg);
            } else if (sysTag) {
                checkAccountForSystemTag(msg);
            } else if (tagPattern) {
                checkAccountForTagPattern(msg);
            }
        }
    }

    @Transactional(readOnly = true)
    private void checkIfResourceHasThisTagType(String resourceUuid, String resourceType) {
        String sql = String.format("select count(vo.uuid) from %s vo where " +
                " vo.uuid = :resourceUuid", resourceType);
        TypedQuery<Long> q = dbf.getEntityManager().createQuery(sql, Long.class);
        q.setParameter("resourceUuid", resourceUuid);

        Long size = q.getSingleResult();
        if (size <= 0) {
            throw new ApiMessageInterceptionException(argerr(ORG_ZSTACK_TAG_10012, "The argument :'resourceType' doesn't match uuid"));
        }

    }

    @Transactional(readOnly = true)
    private void checkAccountForSystemTag(APIDeleteTagMsg msg) {
        String sql = "select ref.accountUuid" +
                " from SystemTagVO tag, AccountResourceRefVO ref" +
                " where tag.resourceUuid = ref.resourceUuid" +
                " and tag.uuid = :tuuid";
        TypedQuery<String> q = dbf.getEntityManager().createQuery(sql, String.class);
        q.setParameter("tuuid", msg.getUuid());
        String accountUuid = q.getSingleResult();
        if (!msg.getSession().getAccountUuid().equals(accountUuid)) {
            throw new ApiMessageInterceptionException(err(ORG_ZSTACK_TAG_10013, IdentityErrors.PERMISSION_DENIED,
                    "permission denied. The system tag[uuid: %s] refer to a resource not belonging to the account[uuid: %s]",
                    msg.getUuid(), msg.getSession().getAccountUuid()
            ));
        }
    }

    @Transactional(readOnly = true)
    private void checkAccountForUserTag(APIDeleteTagMsg msg) {
        String sql = "select ref.accountUuid from UserTagVO tag, AccountResourceRefVO ref where tag.resourceUuid = ref.resourceUuid and tag.uuid = :tuuid";
        TypedQuery<String> q = dbf.getEntityManager().createQuery(sql, String.class);
        q.setParameter("tuuid", msg.getUuid());
        String accountUuid = q.getSingleResult();
        if (!msg.getSession().getAccountUuid().equals(accountUuid)) {
            throw new ApiMessageInterceptionException(err(ORG_ZSTACK_TAG_10014, IdentityErrors.PERMISSION_DENIED,
                    "permission denied. The user tag[uuid: %s] refer to a resource not belonging to the account[uuid: %s]",
                    msg.getUuid(), msg.getSession().getAccountUuid()
            ));
        }
    }

    private void checkAccountForTagPattern(APIDeleteTagMsg msg) {
        String sql = "select ref.accountUuid from TagPatternVO tag, AccountResourceRefVO ref where tag.uuid = ref.resourceUuid and tag.uuid = :tuuid";
        TypedQuery<String> q = dbf.getEntityManager().createQuery(sql, String.class);
        q.setParameter("tuuid", msg.getUuid());
        String accountUuid = q.getSingleResult();
        if (!msg.getSession().getAccountUuid().equals(accountUuid)) {
            throw new ApiMessageInterceptionException(err(ORG_ZSTACK_TAG_10015, IdentityErrors.PERMISSION_DENIED,
                    "permission denied. The tag pattern[uuid: %s] refer to a resource not belonging to the account[uuid: %s]",
                    msg.getUuid(), msg.getSession().getAccountUuid()
            ));
        }
    }
}
