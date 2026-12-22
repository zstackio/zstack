package org.zstack.zql.ast.visitors.plugin;

import org.apache.commons.lang.StringUtils;
import org.zstack.core.db.EntityMetadata;
import org.zstack.header.zql.ASTNode;
import org.zstack.zql.ast.ZQLMetadata;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.stream.Collectors;

import static org.zstack.zql.ast.visitors.constants.MySqlKeyword.isDistinct;

public class QueryPlugin extends AbstractQueryVisitorPlugin {
    // MyISAM with millions of rows: an index on its time does not hold the key, every page would read and sort the table
    private static final String AUDITS = "AuditsVO";

    public QueryPlugin() {
    }

    public QueryPlugin(ASTNode.Query node) {
        super(node);
    }

    @Override
    public String selectTarget() {
        String queryTarget = "";
        String groupByTarget = "";
        List<String> queryNames = node.getTarget().getFields() == null ? new ArrayList<>() : node.getTarget().getFields();
        List<String> groupByNames = node.getGroupBy() == null ? new ArrayList<>() : node.getGroupBy().getFields();
        ASTNode.Function function = node.getTarget().getFunction();


        if (queryNames.isEmpty()) {
            if (function != null) {
                if (isDistinct(function)) {
                    queryTarget = String.format("%s %s", function.getFunctionName(), entityAlias);
                } else {
                    queryTarget = String.format("%s(%s)", function.getFunctionName(), entityAlias);
                }
            } else {
                queryTarget = entityAlias;
            }
        }
        if (!queryNames.isEmpty()) {
            // with the alias: in a query with a join Hibernate does not know whose field a bare name is
            String names = queryNames.stream().map(qt -> String.format("%s.%s", entityAlias, qt)).collect(Collectors.joining(","));
            if (function != null) {
                if (isDistinct(function)) {
                    queryTarget = String.format("%s %s", function.getFunctionName(), names);
                } else {
                    queryTarget = queryNames.stream().map(qt -> String.format("%s(%s.%s)", function.getFunctionName(), entityAlias, qt)).collect(Collectors.joining(","));
                }
            } else {
                queryTarget = names;
            }
        }
        if (!groupByNames.isEmpty()) {
            List<String> qt = groupByNames
                    .stream().map(f -> String.format("%s.%s", inventory.simpleInventoryName(), f))
                    .collect(Collectors.toList());
            groupByTarget = StringUtils.join(qt, ",");
        }

        if (StringUtils.isBlank(groupByTarget)) {
            return queryTarget;
        } else {
            if (StringUtils.isNotBlank(queryTarget)) {
                if (isDistinct(function)) {
                    return queryTarget.concat(",").concat(groupByTarget);
                } else if (function != null) {
                    return groupByTarget.concat(",").concat(queryTarget);
                } else {
                    return queryTarget;
                }
            } else {
                return groupByTarget;
            }
        }
    }

    /**
     * Rows with equal sort keys come back in any order, so one of them could be on two pages of a list and another on
     * none: the entity's key completes the order of a page. It goes in the direction of the last requested one: an
     * InnoDB index on that one holds the entity's key as well and still serves the order, not so in mixed directions.
     */
    @Override
    public String orderBy() {
        String orderBy = super.orderBy();
        if (orderBy == null || node.getLimit() == null && node.getOffset() == null || node.getGroupBy() != null
                || node.getTarget().getFunction() != null || AUDITS.equals(entityVOName)) {
            return orderBy;
        }

        List<ASTNode.OrderByExpr> exprs = node.getOrderBy().getExprs();
        String key = primaryKey();
        if (key == null || exprs.stream().anyMatch(it -> isField(it.getExpr(), key))) {
            return orderBy;
        }

        String direction = exprs.get(exprs.size() - 1).getDirection().toUpperCase();
        return String.format("%s,%s.%s %s", orderBy, entityAlias, key, direction);
    }

    // null if the entity has none, or several
    private String primaryKey() {
        try {
            return EntityMetadata.getPrimaryKeyField(inventory.inventoryAnnotation.mappingVOClass()).getName();
        } catch (RuntimeException e) {
            return null;
        }
    }

    private boolean isField(ASTNode.ExprAtom expr, String field) {
        ASTNode.QueryTarget target = expr.getQueryTarget();
        if (target == null) {
            return field.equals(expr.getText());
        }
        return expr.getFunction() == null && Collections.singletonList(field).equals(target.getFields())
                && ZQLMetadata.findInventoryMetadata(target.getEntity()) == inventory;
    }

    @Override
    public ClauseType getClauseType() {
        return ClauseType.QUERY;
    }
}
