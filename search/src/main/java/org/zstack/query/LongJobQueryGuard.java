package org.zstack.query;

import org.zstack.header.errorcode.OperationFailureException;
import org.zstack.header.longjob.LongJobInventory;
import org.zstack.header.zql.ASTNode;
import org.zstack.zql.ast.ZQLMetadata;

import java.util.List;

import static org.zstack.core.Platform.argerr;
import static org.zstack.utils.clouderrorcode.CloudOperationsErrorCode.ORG_ZSTACK_QUERY_10022;
import static org.zstack.zql.ast.visitors.constants.MySqlKeyword.isDistinct;

public final class LongJobQueryGuard {
    private LongJobQueryGuard() {
    }

    public static boolean isRestricted(Class<?> inventoryClass, String field) {
        return "jobData".equals(field) && LongJobInventory.class.isAssignableFrom(inventoryClass);
    }

    public static void checkQuery(Class<?> inventoryClass, ASTNode.Query query) {
        for (ASTNode.QueryTargetWithFunction target = query.getTarget(); target != null; target = target.getSubTarget()) {
            if (query instanceof ASTNode.Sum || (target.getFunction() != null && !isDistinct(target.getFunction()))) {
                checkFields(inventoryClass, target.getFields());
                break;
            }
        }

        ASTNode.OrderBy orderBy = query.getOrderBy();
        if (orderBy != null) {
            for (ASTNode.OrderByExpr expression : orderBy.getExprs()) {
                checkFields(inventoryClass, expression.getExpr().getFields());
            }
        }
    }

    public static void checkQualifiedTarget(ASTNode.QueryTarget target) {
        if (target.getFields() != null && target.getFields().contains("jobData")) {
            checkFields(ZQLMetadata.findInventoryMetadata(target.getEntity()).selfInventoryClass, target.getFields());
        }
    }

    public static void checkFields(Class<?> inventoryClass, List<String> fields) {
        if (fields != null) {
            fields.forEach(field -> check(inventoryClass, field));
        }
    }

    public static void check(Class<?> inventoryClass, String field) {
        if (isRestricted(inventoryClass, field)) {
            throw new OperationFailureException(argerr(ORG_ZSTACK_QUERY_10022,
                    "LongJob field[jobData] cannot be used in query conditions, sorting or calculations"));
        }
    }
}
