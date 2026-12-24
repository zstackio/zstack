package org.zstack.test.integration.identity.account

import org.zstack.core.componentloader.PluginRegistry
import org.zstack.core.db.DatabaseFacade
import org.zstack.core.db.Q
import org.zstack.core.db.SQL
import org.zstack.core.db.SQLBatch
import org.zstack.core.plugin.FeaturePluginRoleExtensionPoint
import org.zstack.header.core.external.plugin.FeaturePluginVO
import org.zstack.header.core.external.plugin.FeaturePluginVO_
import org.zstack.header.exception.CloudRuntimeException
import org.zstack.header.identity.AccountConstant
import org.zstack.header.identity.AccountResourceRefVO
import org.zstack.header.identity.AccountResourceRefVO_
import org.zstack.header.identity.SharedResourceVO
import org.zstack.header.identity.SharedResourceVO_
import org.zstack.header.identity.rbac.RBAC
import org.zstack.header.identity.role.RoleVO
import org.zstack.sdk.AccountInventory
import org.zstack.sdk.SessionInventory
import org.zstack.sdk.identity.role.RoleInventory
import org.zstack.test.integration.ZStackTest
import org.zstack.testlib.EnvSpec
import org.zstack.testlib.SubCase

class FeaturePluginRoleCase extends SubCase {
    static final String PLUGIN = "sample-plugin"
    static final String ROLE = "6c1f0e5b7d2a4f3c9b8e1d0a5c7f2e41"

    EnvSpec env
    DatabaseFacade dbf
    FeaturePluginRoleExtensionPoint roles
    AccountInventory project

    @Override
    void setup() {
        useSpring(ZStackTest.springSpec)
    }

    @Override
    void environment() {
        env = env {
            account {
                name = "project"
                password = "password"
            }
        }
    }

    @Override
    void test() {
        env.create {
            dbf = bean(DatabaseFacade.class)
            roles = bean(PluginRegistry.class).getExtensionList(FeaturePluginRoleExtensionPoint.class)[0]
            project = env.inventoryByName("project") as AccountInventory

            install()
            load("0")
            // the row that a project gets when one of its members is given the role
            shareResource {
                resourceUuids = [ROLE]
                accountUuids = [project.uuid]
            }

            testRoleOfAProjectIsKept()
            testChangedRoleIsRefused()
            testRoleInUseStays()
            testAccountWorksOnWithoutThePlugin()
            testReturnedRoleIsRemoved()
        }
    }

    @Override
    void clean() {
        env.delete()
    }

    void testRoleOfAProjectIsKept() {
        load("1")
        // the next start of a management node
        load("1")
        assert shares().count() == 2
    }

    void testChangedRoleIsRefused() {
        String admin = AccountConstant.INITIAL_SYSTEM_ADMIN_UUID
        [
                new SharedResourceVO(ownerAccountUuid: admin, toPublic: true),
                new SharedResourceVO(ownerAccountUuid: project.uuid, receiverAccountUuid: project.uuid),
                new SharedResourceVO(ownerAccountUuid: admin)
        ].each {
            it.resourceType = RoleVO.class.simpleName
            it.resourceUuid = ROLE
            SharedResourceVO added = dbf.persistAndRefresh(it)
            refused("ownership or policy changed") { load("1") }
            dbf.remove(added)
        }

        def permission = { int value ->
            SQL.New(SharedResourceVO.class).eq(SharedResourceVO_.resourceUuid, ROLE).eq(SharedResourceVO_.toPublic, true)
                    .set(SharedResourceVO_.permission, value).update()
        }
        permission(SharedResourceVO.PERMISSION_WRITE)
        refused("ownership or policy changed") { load("1") }
        permission(SharedResourceVO.PERMISSION_READ)

        def owner = { String value ->
            SQL.New(AccountResourceRefVO.class).eq(AccountResourceRefVO_.resourceUuid, ROLE)
                    .set(AccountResourceRefVO_.ownerAccountUuid, value).update()
        }
        owner(project.uuid)
        refused("ownership or policy changed") { load("1") }
        owner(admin)
        load("1")
    }

    void testRoleInUseStays() {
        attachRoleToAccount {
            roleUuid = ROLE
            accountUuid = project.uuid
        }
        load("2")
        refused("is still assigned") { roles.checkFeaturePluginRolesUnused(PLUGIN) }
    }

    /** What zstack-ctl plugin uninstall --rollback leaves: no node loads the plugin, the account keeps its role. */
    void testAccountWorksOnWithoutThePlugin() {
        SQL.New(FeaturePluginVO.class).eq(FeaturePluginVO_.id, PLUGIN).hardDelete()

        SessionInventory session = logInByAccount {
            accountName = project.name
            password = "password"
        }
        createUser {
            name = "user"
            password = "password"
            sessionId = session.uuid
        }
        RoleInventory role = queryRole {
            conditions = ["uuid=${ROLE}"]
            sessionId = session.uuid
        }[0]
        assert role.sourceName == PLUGIN

        // the same package takes its role back, still assigned
        install()
        load("2")
        refused("is still assigned") { roles.checkFeaturePluginRolesUnused(PLUGIN) }
    }

    void testReturnedRoleIsRemoved() {
        detachRoleFromAccount {
            roleUuid = ROLE
            accountUuid = project.uuid
        }
        assert shares().count() == 2
        roles.checkFeaturePluginRolesUnused(PLUGIN)

        String sha = "2" * 64
        def rows = [ResourceVO: "uuid", RoleVO: "uuid", SystemRoleVO: "uuid", RolePolicyStatementVO: "roleUuid",
                    AccountResourceRefVO: "resourceUuid", SharedResourceVO: "resourceUuid", ResourceSourceRefVO: "resourceUuid"]
        def left = {
            rows.findAll { table, column ->
                sql("select count(*) from ${table} where ${column} = '${ROLE}'").longValue() != 0
            }.keySet() as List
        }
        assert left() == rows.keySet() as List

        SQL.New(FeaturePluginVO.class).eq(FeaturePluginVO_.id, PLUGIN).hardDelete()
        sql("insert into FeaturePluginRemovalVO (id, version, sha256) values ('${PLUGIN}', '1.0.2', '${sha}')")
        roles.removeFeaturePluginRoles(PLUGIN, sha, [ROLE])
        sql("delete from FeaturePluginRemovalVO where id = '${PLUGIN}'")
        assert left() == []
    }

    private void install() {
        dbf.persist(new FeaturePluginVO(id: PLUGIN, version: "1.0.0", sha256: "0" * 64,
                packageName: "sample-plugin-1.0.0.zpkg", descriptor: "{}"))
    }

    /** What a management node does with the roles of a package that it loaded, for a new version and at each start. */
    private void load(String digit) {
        String sha = digit * 64
        SQL.New(FeaturePluginVO.class).eq(FeaturePluginVO_.id, PLUGIN).set(FeaturePluginVO_.sha256, sha).update()
        RBAC.Role role = new RBAC.Role(uuid: ROLE, name: "sample-plugin.reader")
        role.allowedActions.add("org.zstack.sample.APIReadMsg")
        roles.installFeaturePluginRoles(PLUGIN, sha, [role])
    }

    private Q shares() {
        return Q.New(SharedResourceVO.class).eq(SharedResourceVO_.resourceUuid, ROLE)
    }

    private Object sql(String statement) {
        Object result = null
        new SQLBatch() {
            @Override
            protected void scripts() {
                def query = dbf.getEntityManager().createNativeQuery(statement)
                result = statement.startsWith("select") ? query.getSingleResult() : query.executeUpdate()
            }
        }.execute()
        return result
    }

    private static void refused(String why, Closure act) {
        String said = null
        try {
            act()
        } catch (CloudRuntimeException e) {
            said = e.message
        }
        assert said?.contains(why)
    }
}
