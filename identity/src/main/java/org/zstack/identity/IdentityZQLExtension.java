package org.zstack.identity;

import org.antlr.v4.runtime.CharStreams;
import org.antlr.v4.runtime.CommonTokenStream;
import org.springframework.beans.factory.annotation.Autowired;
import org.zstack.core.Platform;
import org.zstack.core.config.GlobalConfigVO;
import org.zstack.core.db.EntityMetadata;
import org.zstack.core.db.FeaturePluginPersistenceUnits;
import org.zstack.core.db.Q;
import org.zstack.header.core.external.plugin.FeaturePluginVO;
import org.zstack.header.core.external.plugin.FeaturePluginVO_;
import org.zstack.header.identity.AccountConstant;
import org.zstack.header.identity.SessionInventory;
import org.zstack.header.zql.ASTNode;
import org.zstack.header.zql.MarshalZQLASTTreeExtensionPoint;
import org.zstack.header.zql.RestrictByExprExtensionPoint;
import org.zstack.header.zql.ZQLExtensionContext;
import org.zstack.zql.ZQLContext;
import org.zstack.zql.antlr4.ZQLLexer;
import org.zstack.zql.antlr4.ZQLParser;
import org.zstack.zql.ast.ZQLMetadata;
import org.zstack.zql.ast.parser.visitors.ConditionVisitor;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.stream.Collectors;

public class IdentityZQLExtension implements MarshalZQLASTTreeExtensionPoint, RestrictByExprExtensionPoint {
    protected static final String ENTITY_NAME = "__ACCOUNT_FILTER__";
    protected static final String ENTITY_FIELD = "__ACCOUNT_FILTER_FIELD__";
    private static final String NO_ROW_FIELD = "__NO_ROW_FIELD__";

    public static final String SKIP_IDENTITY_FILTER = "__SKIP_IDENTITY_FILTER __";

    @Autowired
    protected AccountManager acntMgr;

    @Override
    public void marshalZQLASTTree(ASTNode.Query node) {
        SessionInventory session = ZQLContext.getAPISession();
        if (session == null) {
            return;
        }

        if (!AccountConstant.isAdminPermission(session)) {
            hidePluginSettings(node);
        }
        addRestrictExpr(node, ENTITY_FIELD);
    }

    private void addRestrictExpr(ASTNode.Query node, String field) {
        ASTNode.RestrictExpr expr = new ASTNode.RestrictExpr();
        expr.setEntity(ENTITY_NAME);
        expr.setField(field);

        node.addRestrictExpr(expr);
    }

    /**
     * Settings have no owner, so the account filter leaves them out and every account reads them. Those of an installed
     * feature plugin are the administrator's. No extension is asked about a nested question, and one about settings tells
     * a value as well: it gets the same condition here.
     */
    private void hidePluginSettings(ASTNode.Query node) {
        node.setConditions(hidePluginSettings(node.getTarget().getEntity(), node.getConditions()));

        List<ASTNode.JoinClause> joins = node.getTarget().getJoinClauseList();
        if (joins == null) {
            return;
        }
        joins.forEach(join -> join.getConditions().forEach(this::hidePluginSettings));
        if (joins.stream().anyMatch(join -> isSettings(join.getQueryTarget().getEntity())) && !installedPluginIds().isEmpty()) {
            // a condition names fields of the question's own table only
            addRestrictExpr(node, NO_ROW_FIELD);
        }
    }

    private void hidePluginSettings(ASTNode.Condition condition) {
        if (condition instanceof ASTNode.LogicalOperator) {
            hidePluginSettings(((ASTNode.LogicalOperator) condition).getLeft());
            hidePluginSettings(((ASTNode.LogicalOperator) condition).getRight());
        } else if (condition instanceof ASTNode.Expr && ((ASTNode.Expr) condition).getRight() instanceof ASTNode.ComplexValue) {
            ASTNode.SubQuery nested = ((ASTNode.ComplexValue) ((ASTNode.Expr) condition).getRight()).getSubQuery();
            nested.setConditions(hidePluginSettings(nested.getTarget().getEntity(), nested.getConditions()));
        }
    }

    private List<ASTNode.Condition> hidePluginSettings(String entity, List<ASTNode.Condition> conditions) {
        conditions.forEach(this::hidePluginSettings);
        List<String> plugins = isSettings(entity) ? installedPluginIds() : Collections.emptyList();
        if (plugins.isEmpty()) {
            return conditions;
        }

        // the category of a plugin's setting is its id; the page server reads the default order of a list for its user
        ASTNode.Condition readable = new ZQLParser(new CommonTokenStream(new ZQLLexer(CharStreams.fromString(String.format(
                "category not in ('%s') or name like 'list.defaultOrder.%%'", String.join("','", plugins))))))
                .condition().accept(new ConditionVisitor());
        return Collections.singletonList(conditions.stream().reduce(readable, (left, right) -> {
            ASTNode.LogicalOperator both = new ASTNode.LogicalOperator();
            both.setLeft(left);
            both.setOperator("and");
            both.setRight(right);
            return both;
        }));
    }

    private static boolean isSettings(String entity) {
        return ZQLMetadata.findInventoryMetadata(entity).inventoryAnnotation.mappingVOClass() == GlobalConfigVO.class;
    }

    private static List<String> installedPluginIds() {
        return Q.New(FeaturePluginVO.class).select(FeaturePluginVO_.id).listValues();
    }

    protected List<String> getRestrictAccountUuids(SessionInventory session) {
        return null;
    }

    protected String getAccountScope(SessionInventory session) {
        List<String> restrictAccountUuids = getRestrictAccountUuids(session);
        String accountUuid = session.getAccountUuid();
        if (AccountConstant.INITIAL_SYSTEM_ADMIN_UUID.equals(accountUuid) && restrictAccountUuids == null) {
            throw new SkipThisRestrictExprException();
        }

        if (restrictAccountUuids == null) {
            restrictAccountUuids = new ArrayList<>();
        }
        restrictAccountUuids.add(accountUuid);
        return restrictAccountUuids.stream()
                .map(uuid -> String.format("'%s'", uuid))
                .collect(Collectors.joining(","));
    }

    @Override
    public String restrictByExpr(ZQLExtensionContext context, ASTNode.RestrictExpr expr) {
        if (ENTITY_NAME.equals(expr.getEntity()) && NO_ROW_FIELD.equals(expr.getField())) {
            return "(1 = 0)";
        }
        if (!ENTITY_NAME.equals(expr.getEntity()) || !ENTITY_FIELD.equals(expr.getField())) {
            // not for us
            return null;
        }

        Boolean skip = (Boolean) ZQLContext.getCustomizedContext(SKIP_IDENTITY_FILTER);
        if (skip != null && skip) {
            throw new SkipThisRestrictExprException();
        }

        String accountScope = getAccountScope(context.getAPISession());
        ZQLMetadata.InventoryMetadata src = ZQLMetadata.getInventoryMetadataByName(context.getQueryTargetInventoryName());
        if (!acntMgr.isResourceHavingAccountReference(src.inventoryAnnotation.mappingVOClass())) {
            throw new SkipThisRestrictExprException();
        }

        Class<?> entity = src.inventoryAnnotation.mappingVOClass();
        String primaryKey = EntityMetadata.getPrimaryKeyField(entity).getName();
        if (FeaturePluginPersistenceUnits.isAccountResource(entity)) {
            // Plugin resources currently support ownership only. A matching UUID for a
            // different resource type or a sharing row does not establish ownership.
            return FeaturePluginPersistenceUnits.ownerRestriction(src.simpleInventoryName(), accountScope, entity);
        }

        return getAccountResourceSql(src.simpleInventoryName(), primaryKey, accountScope);
    }

    protected String getAccountResourceSql(String inventoryName, String primaryKey, String accountStr) {
        return String.format("(%s.%s IN (SELECT accountresourcerefvo.resourceUuid FROM AccountResourceRefVO accountresourcerefvo WHERE" +
                        "  accountresourcerefvo.ownerAccountUuid in (%s) OR (accountresourcerefvo.resourceUuid" +
                        " IN (SELECT sharedresourcevo.resourceUuid FROM SharedResourceVO sharedresourcevo WHERE" +
                        " sharedresourcevo.receiverAccountUuid in (%s) OR sharedresourcevo.toPublic = 1))))",
                inventoryName, primaryKey, accountStr, accountStr);
    }
}
