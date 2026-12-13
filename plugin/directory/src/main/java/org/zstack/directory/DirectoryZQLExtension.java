package org.zstack.directory;

import org.zstack.header.identity.AccountConstant;
import org.zstack.header.identity.SessionInventory;
import org.zstack.header.zql.ASTNode;
import org.zstack.header.zql.MarshalZQLASTTreeExtensionPoint;
import org.zstack.header.zql.RestrictByExprExtensionPoint;
import org.zstack.header.zql.ZQLExtensionContext;
import org.zstack.zql.ZQLContext;

public class DirectoryZQLExtension implements MarshalZQLASTTreeExtensionPoint, RestrictByExprExtensionPoint {
    private static final String ZONE_LOCAL_PATH = "__DIRECTORY_ZONE_LOCAL_PATH__";

    @Override
    public void marshalZQLASTTree(ASTNode.Query query) {
        SessionInventory session = ZQLContext.getAPISession();
        if (!DirectoryInventory.class.getName().equals(ZQLContext.getQueryTargetInventoryName()) ||
                session == null || AccountConstant.isAdmin(session)) {
            return;
        }
        ASTNode.RestrictExpr expr = new ASTNode.RestrictExpr();
        expr.setEntity(ZONE_LOCAL_PATH);
        expr.setField("uuid");
        query.addRestrictExpr(expr);
    }

    @Override
    public String restrictByExpr(ZQLExtensionContext context, ASTNode.RestrictExpr expr) {
        if (!ZONE_LOCAL_PATH.equals(expr.getEntity()) ||
                !DirectoryInventory.class.getName().equals(context.getQueryTargetInventoryName())) {
            return null;
        }

        String dir = DirectoryInventory.class.getSimpleName();
        // Each materialized path segment must have a parent in the same zone and tree.
        return dir + ".groupName is not null and " + dir + ".rootDirectoryUuid is not null and not exists " +
                "(select ancestor.uuid from DirectoryVO ancestor left join DirectoryVO parent " +
                "on parent.uuid = ancestor.parentUuid where (ancestor.uuid = " + dir + ".uuid or " +
                "(ancestor.rootDirectoryUuid = " + dir + ".rootDirectoryUuid and " +
                "locate(concat(ancestor.groupName, '/'), " + dir + ".groupName) = 1)) and " +
                "(ancestor.zoneUuid is null or ancestor.zoneUuid <> " + dir + ".zoneUuid or " +
                "ancestor.name is null or ancestor.groupName is null or " +
                "(ancestor.parentUuid is null and ancestor.groupName <> ancestor.name) or " +
                "(ancestor.parentUuid is not null and (parent.uuid is null or parent.zoneUuid is null or " +
                "parent.zoneUuid <> ancestor.zoneUuid or parent.rootDirectoryUuid is null or " +
                "parent.rootDirectoryUuid <> ancestor.rootDirectoryUuid or parent.groupName is null or " +
                "ancestor.groupName <> concat(concat(parent.groupName, '/'), ancestor.name)))))";
    }
}
