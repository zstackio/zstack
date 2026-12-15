package org.zstack.query;

import org.zstack.header.errorcode.OperationFailureException;
import org.zstack.header.longjob.LongJobInventory;
import org.zstack.header.zql.ASTNode;

import static org.zstack.core.Platform.argerr;

public final class LongJobQueryGuard {
    private LongJobQueryGuard() {
    }

    public static boolean isRestricted(Class<?> inventoryClass, String field) {
        return "jobData".equals(field) && LongJobInventory.class.isAssignableFrom(inventoryClass);
    }

    public static void checkOrderBy(Class<?> inventoryClass, ASTNode.OrderBy orderBy) {
        if (orderBy != null) {
            for (ASTNode.OrderByExpr expression : orderBy.getExprs()) {
                for (String field : expression.getExpr().getFields()) {
                    check(inventoryClass, field);
                }
            }
        }
    }

    public static void check(Class<?> inventoryClass, String field) {
        if (isRestricted(inventoryClass, field)) {
            throw new OperationFailureException(argerr(null, "LongJob field[jobData] cannot be used in query conditions or sorting"));
        }
    }
}
