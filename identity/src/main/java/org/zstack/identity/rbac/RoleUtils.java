package org.zstack.identity.rbac;

import org.springframework.beans.factory.annotation.Autowire;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Configurable;
import org.zstack.core.componentloader.PluginRegistry;
import org.zstack.core.db.Q;
import org.zstack.core.db.SQL;
import org.zstack.core.plugin.FeaturePlugins;
import org.zstack.header.message.APIMessage;
import org.zstack.core.Platform;
import org.zstack.header.core.external.plugin.FeaturePluginVO;
import org.zstack.header.exception.CloudRuntimeException;
import org.zstack.header.identity.AccountConstant;
import org.zstack.header.identity.SessionInventory;
import org.zstack.header.identity.AccountResourceRefVO;
import org.zstack.header.identity.PolicyStatement;
import org.zstack.header.identity.SharedResourceVO;
import org.zstack.header.identity.rbac.RBAC;
import org.zstack.header.identity.role.*;
import org.zstack.header.resource.ResourceSourceRefVO;
import org.zstack.header.rest.NoSDK;
import org.zstack.header.vo.ResourceVO;
import org.zstack.header.vo.ResourceVO_;
import org.zstack.utils.gson.JSONObjectUtil;

import javax.persistence.EntityManager;
import javax.persistence.LockModeType;
import java.nio.charset.StandardCharsets;
import java.util.*;

import static org.zstack.header.resource.ResourceSourceConstant.SOURCE_TYPE_FEATURE_PLUGIN;
import static org.zstack.header.resource.ResourceSourceConstant.SYNC_TYPE_PLUGIN_INSTALL;

/**
 * Created by Qi Le on 2021/6/3
 */
@Configurable(preConstruction = true, autowire = Autowire.BY_TYPE)
public class RoleUtils {
    @Autowired
    private PluginRegistry pluginRgty;

    static void createPredefinedRole(EntityManager em, RBAC.Role role) {
        SystemRoleVO rvo = new SystemRoleVO();
        rvo.setUuid(role.getUuid());
        rvo.setName(String.format("predefined: %s", role.getName()));
        rvo.setSystemRoleType(role.isAdminOnly() ? SystemRoleType.Admin : SystemRoleType.Normal);
        rvo.setType(RoleType.Predefined);
        rvo.setAccountUuid(AccountConstant.INITIAL_SYSTEM_ADMIN_UUID);
        em.persist(rvo);

        SharedResourceVO sh = new SharedResourceVO();
        sh.setOwnerAccountUuid(rvo.getAccountUuid());
        sh.setResourceType(RoleVO.class.getSimpleName());
        sh.setResourceUuid(rvo.getUuid());
        sh.setToPublic(true);
        em.persist(sh);

        role.toStatements().forEach(s -> {
            RolePolicyStatementVO rp = new RolePolicyStatementVO();
            rp.setRoleUuid(rvo.getUuid());
            rp.setUuid(Platform.getUuid());
            rp.setStatement(JSONObjectUtil.toJsonString(s));
            em.persist(rp);
        });
    }

    // Called in the identity manager's transaction. A concurrent startup or a CLI reconcile may see
    // the same package. Lock the desired row before inspecting any grants, and reject stale loaders.
    static void installFeaturePluginRoles(EntityManager em, String id, String sha, List<RBAC.Role> roles) {
        if (roles.isEmpty()) {
            if (!ownedRoles(em, id).isEmpty()) {
                throw new CloudRuntimeException("feature plugin upgrade omits installed roles: " + id);
            }
            return;
        }
        FeaturePluginVO desired = em.find(FeaturePluginVO.class, id, LockModeType.PESSIMISTIC_WRITE);
        if (desired == null || sha == null || !sha.equals(desired.getSha256())) {
            throw new CloudRuntimeException("feature plugin package changed during role installation: " + id);
        }
        Set<String> owned = ownedRoles(em, id);
        for (RBAC.Role role : roles) {
            String uuid = role.getUuid();
            // Loading a ResourceVO joins the table of every resource type, more than MariaDB allows in a query.
            boolean taken = Q.New(ResourceVO.class).eq(ResourceVO_.uuid, uuid).isExists();
            SystemRoleVO existing = taken ? em.find(SystemRoleVO.class, uuid) : null;
            // The original preset remains a platform role. Never turn it into a plugin-owned deletion target.
            if (!role.legacyActions().isEmpty() && taken) {
                if (existing == null || !matchesModuleRole(em, existing, role)) {
                    throw new CloudRuntimeException("platform module role differs from its catalog: " + uuid);
                }
                continue;
            }
            if (owned.remove(uuid)) {
                if (existing == null || !matches(em, id, existing, role.toStatement())) {
                    throw new CloudRuntimeException("feature plugin role ownership or policy changed: " + uuid);
                }
                continue;
            }
            if (taken || assigned(em, uuid) || !em.createQuery("select r.uuid from RoleVO r where r.name = :name")
                    .setParameter("name", "predefined: " + role.getName()).setMaxResults(1).getResultList().isEmpty()) {
                throw new CloudRuntimeException("feature plugin role already exists: " + uuid);
            }
            createPredefinedRole(em, role);
            if (!role.legacyActions().isEmpty()) {
                continue;
            }
            ResourceSourceRefVO source = new ResourceSourceRefVO();
            source.setUuid(sourceUuid(id, uuid, role.toStatement()));
            source.setResourceUuid(uuid);
            source.setResourceType(RoleVO.class.getSimpleName());
            source.setSourceType(SOURCE_TYPE_FEATURE_PLUGIN);
            source.setSourceName(id);
            source.setSyncType(SYNC_TYPE_PLUGIN_INSTALL);
            em.persist(source);
        }
        if (!owned.isEmpty()) {
            throw new CloudRuntimeException("feature plugin upgrade omits installed roles: " + owned);
        }
    }

    private static Set<String> ownedRoles(EntityManager em, String id) {
        return new TreeSet<>(em.createQuery("select s.resourceUuid from ResourceSourceRefVO s"
                        + " where s.resourceType = :type and s.sourceType = :source and s.syncType = :sync and s.sourceName = :id",
                String.class).setParameter("type", RoleVO.class.getSimpleName()).setParameter("source", SOURCE_TYPE_FEATURE_PLUGIN)
                .setParameter("sync", SYNC_TYPE_PLUGIN_INSTALL).setParameter("id", id).getResultList());
    }

    // Bind the source row to this exact statement, including its principals and conditions.
    // A changed grant must not be adopted on restart or deleted as part of an uninstall.
    private static String sourceUuid(String id, String uuid, PolicyStatement statement) {
        Collections.sort(statement.getActions());
        return Platform.getUuidFromBytes((id + "/" + uuid + "/" + statement.toJSON()).getBytes(StandardCharsets.UTF_8));
    }

    // Provenance is supplied only by the project-scoped role query, never by policy JSON.
    @NoSDK
    private static class UnscopedGroupStatement extends PolicyStatement {
    }

    public static PolicyStatement unscopedGroupStatement(RolePolicyStatementVO row) {
        return JSONObjectUtil.toObject(row.getStatement(), UnscopedGroupStatement.class);
    }

    @NoSDK
    private static class PluginStatement extends PolicyStatement {
        private transient String pluginId;
        private transient String roleUuid;
    }

    public static PolicyStatement roleStatement(RolePolicyStatementVO row, ResourceSourceRefVO source) {
        if (source == null) {
            return PolicyStatement.fromJSON(row.getStatement());
        }
        PluginStatement statement = JSONObjectUtil.toObject(row.getStatement(), PluginStatement.class);
        if (source.getUuid().equals(sourceUuid(source.getSourceName(), row.getRoleUuid(), statement))) {
            statement.pluginId = source.getSourceName();
            statement.roleUuid = row.getRoleUuid();
        }
        return statement;
    }

    // Only narrow allows. Denies retain the platform matcher, including wildcards.
    static boolean canGrant(PolicyStatement statement, String action, String api, Class<?> type, SessionInventory session) {
        if (statement instanceof PluginStatement) {
            PluginStatement plugin = (PluginStatement) statement;
            if (!api.equals(action)) {
                return false;
            }
            // Conditional actions and additional permissions carry an API name only.
            Class<?> target = type != null ? type : APIMessage.apiMessageClasses.stream()
                    .filter(candidate -> candidate.getName().equals(api)).findFirst().orElse(null);
            return FeaturePlugins.tenantApiReady(plugin.pluginId, target)
                    && RBAC.contractRoleAllows(api, target, plugin.pluginId, plugin.roleUuid);
        }
        if (!RBAC.isContractTenantAPI(api) || AccountConstant.isAdmin(session)) {
            return true;
        }
        if (statement instanceof UnscopedGroupStatement) {
            return false;
        }
        // Only catalogued APIs keep matching existing platform policies. The caller still evaluates the
        // statement, principal and resource permissions. A stale loader cannot inherit the permission.
        Class<?> target = type != null ? type : APIMessage.apiMessageClasses.stream()
                .filter(candidate -> candidate.getName().equals(api)).findFirst().orElse(null);
        return target != null && api.equals(target.getName()) && RBAC.isAdoptedAPI(target)
                && FeaturePlugins.tenantApiReady(RBAC.contractTenantOwner(api), target);
    }

    private static boolean matchesModuleRole(EntityManager em, SystemRoleVO stored, RBAC.Role role) {
        if (!stored.getSourceRefs().isEmpty() || !matchesPreset(em, stored, role.toStatement())) {
            return false;
        }
        PolicyStatement actual = PolicyStatement.fromJSON(stored.getStatements().iterator().next().getStatement());
        if (actual.getActions() == null) {
            return false;
        }
        PolicyStatement legacy = role.toStatement();
        legacy.setActions(new ArrayList<>(role.legacyActions()));
        String actualId = sourceUuid("", role.getUuid(), actual);
        return actualId.equals(sourceUuid("", role.getUuid(), legacy))
                || actualId.equals(sourceUuid("", role.getUuid(), role.toStatement()));
    }

    private static boolean matchesPreset(EntityManager em, SystemRoleVO stored, PolicyStatement expected) {
        if (stored.getType() != RoleType.Predefined || stored.getSystemRoleType() != SystemRoleType.Normal
                || !("predefined: " + expected.getName()).equals(stored.getName()) || !stored.getPolicies().isEmpty()
                || stored.getStatements().size() != 1) {
            return false;
        }
        List<AccountResourceRefVO> owners = em.createQuery("from AccountResourceRefVO where resourceUuid = :uuid",
                AccountResourceRefVO.class).setParameter("uuid", stored.getUuid()).getResultList();
        if (owners.size() != 1 || !RoleVO.class.getSimpleName().equals(owners.get(0).getResourceType())
                || !AccountConstant.INITIAL_SYSTEM_ADMIN_UUID.equals(owners.get(0).getOwnerAccountUuid())
                || !AccountConstant.INITIAL_SYSTEM_ADMIN_UUID.equals(owners.get(0).getAccountUuid())) {
            return false;
        }
        List<SharedResourceVO> shares = em.createQuery("from SharedResourceVO where resourceUuid = :uuid",
                SharedResourceVO.class).setParameter("uuid", stored.getUuid()).getResultList();
        // The account of each project that uses the role gets a share of its own next to the public one.
        return shares.stream().filter(SharedResourceVO::isToPublic).count() == 1
                && shares.stream().allMatch(share -> RoleVO.class.getSimpleName().equals(share.getResourceType())
                && AccountConstant.INITIAL_SYSTEM_ADMIN_UUID.equals(share.getOwnerAccountUuid())
                && (share.isToPublic() ? share.getPermission() == SharedResourceVO.PERMISSION_READ
                        : share.getReceiverAccountUuid() != null));
    }

    private static boolean matches(EntityManager em, String id, SystemRoleVO stored, PolicyStatement expected) {
        if (stored.getSourceRefs().size() != 1 || !matchesPreset(em, stored, expected)) {
            return false;
        }
        ResourceSourceRefVO source = stored.getSourceRefs().iterator().next();
        if (!SOURCE_TYPE_FEATURE_PLUGIN.equals(source.getSourceType()) || !SYNC_TYPE_PLUGIN_INSTALL.equals(source.getSyncType())
                || !id.equals(source.getSourceName())) {
            return false;
        }
        PolicyStatement actual = PolicyStatement.fromJSON(stored.getStatements().iterator().next().getStatement());
        return source.getUuid().equals(sourceUuid(id, stored.getUuid(), expected))
                && source.getUuid().equals(sourceUuid(id, stored.getUuid(), actual));
    }

    static void checkFeaturePluginRoles(EntityManager em, PluginRegistry registry, String id, String removalSha,
                                         List<String> backup) {
        boolean remove = removalSha != null;
        if (remove) {
            List<?> hashes = em.createNativeQuery("select sha256 from FeaturePluginRemovalVO where id = :id for update")
                    .setParameter("id", id).getResultList();
            if (hashes.size() != 1 || !removalSha.equals(hashes.get(0))
                    || em.find(FeaturePluginVO.class, id, LockModeType.PESSIMISTIC_WRITE) != null) {
                throw new CloudRuntimeException("plugin removal changed: " + id);
            }
            // Lock every role before the first snapshot read. An attachment that finished while
            // waiting for a lock must be visible even at MySQL's repeatable-read isolation.
            for (String uuid : new TreeSet<>(backup)) {
                em.createNativeQuery("select uuid from RoleVO where uuid = :uuid for update")
                        .setParameter("uuid", uuid).getResultList();
            }
        }
        Set<String> owned = ownedRoles(em, id);
        if (remove && (owned.size() != backup.size() || !owned.equals(new HashSet<>(backup)))) {
            throw new CloudRuntimeException("role backup does not match the installed roles of " + id);
        }
        for (String uuid : owned) {
            SystemRoleVO role = em.find(SystemRoleVO.class, uuid);
            if (role == null || role.getStatements().size() != 1
                    || !matches(em, id, role, PolicyStatement.fromJSON(role.getStatements().iterator().next().getStatement()))) {
                throw new CloudRuntimeException("feature plugin role ownership or policy changed: " + uuid);
            }
            List<DeleteRoleExtensionPoint> extensions = registry.getExtensionList(DeleteRoleExtensionPoint.class);
            if (assigned(em, uuid) || extensions.stream().anyMatch(ext -> ext.isRoleAssigned(uuid))) {
                throw new CloudRuntimeException("feature plugin role is still assigned: " + uuid);
            }
            if (remove) {
                extensions.forEach(ext -> ext.beforeDeleteRole(uuid));
                em.remove(role.getStatements().iterator().next());
                em.remove(role.getSourceRefs().iterator().next());
                em.createQuery("delete from SharedResourceVO where resourceUuid = :uuid").setParameter("uuid", uuid).executeUpdate();
                em.createQuery("delete from AccountResourceRefVO where resourceUuid = :uuid").setParameter("uuid", uuid).executeUpdate();
                em.remove(role);
            }
        }
    }

    private static boolean assigned(EntityManager em, String uuid) {
        for (Class<?> type : Arrays.asList(RoleAccountRefVO.class, RoleUserRefVO.class, RoleUserGroupRefVO.class)) {
            if (!em.createQuery("select r.roleUuid from " + type.getSimpleName() + " r where r.roleUuid = :uuid")
                    .setParameter("uuid", uuid).setMaxResults(1).getResultList().isEmpty()) {
                return true;
            }
        }
        return false;
    }

    public void deleteRole(String uuid) {
        for(DeleteRoleExtensionPoint ext : pluginRgty.getExtensionList(DeleteRoleExtensionPoint.class)) {
            ext.beforeDeleteRole(uuid);
        }

        SQL.New(RoleVO.class).eq(RoleVO_.uuid, uuid).hardDelete();
        SQL.New(RolePolicyStatementVO.class).eq(RolePolicyStatementVO_.roleUuid, uuid).hardDelete();
    }
}
