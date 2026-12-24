package org.zstack.test.core.plugin;

import org.junit.Test;
import org.zstack.header.core.external.plugin.APIGetFeaturePluginsMsg;
import org.zstack.header.core.external.plugin.APIGetFeaturePluginsReply;
import org.zstack.header.exception.CloudRuntimeException;
import org.zstack.header.identity.Action;
import org.zstack.header.identity.SuppressCredentialCheck;
import org.zstack.header.identity.rbac.RBAC;
import org.zstack.header.identity.rbac.RBACDescription;
import org.zstack.header.message.APIMessage;
import org.zstack.header.plugin.contract.ContractVersion;
import org.zstack.header.rest.RestResponse;

import java.io.FileInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.URL;
import java.net.URLClassLoader;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.Properties;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

public class TestContractVersion {
    @Test
    public void theControlToolReadsTheSameVersion() throws IOException {
        Properties p = new Properties();
        try (InputStream in = new FileInputStream("../conf/pluginSdk.properties")) {
            p.load(in);
        }
        assertEquals(ContractVersion.CURRENT, p.getProperty("plugin-contract.version"));
    }

    @Test
    public void thePluginListCarriesTheVersion() {
        assertTrue(Arrays.asList(APIGetFeaturePluginsReply.class.getAnnotation(RestResponse.class).fieldsTo())
                .contains("contractVersion"));
        assertEquals(ContractVersion.CURRENT, APIGetFeaturePluginsReply.__example__().getContractVersion());
    }

    @Test
    public void requiresContractIsAbsentASpecOrMalformed() {
        assertEquals(ContractVersion.Requirement.SPEC, ContractVersion.requiredBy(Collections.singletonMap("contract", ">=1.0")));
        // the values zpkg_tool and zstack-ctl refuse; a package from older tools may still carry one
        for (Object spec : Arrays.asList("x", "1.0", ">=1", ">=1.0\n", ">=\u0661.\u0660", 1.0, 1, true, null, "", 0,
                false, Collections.emptyList(), Collections.emptyMap())) {
            assertEquals(String.valueOf(spec), ContractVersion.Requirement.MALFORMED,
                    ContractVersion.requiredBy(Collections.singletonMap("contract", spec)));
        }
        assertEquals(ContractVersion.Requirement.NONE, ContractVersion.requiredBy(Collections.singletonMap("sdk", ">=1.0 <2")));
        assertEquals(ContractVersion.Requirement.NONE, ContractVersion.requiredBy(null));
    }

    @Test
    public void aPluginOptsIntoOnlyItsDeclaredMinor() {
        assertEquals(4, ContractVersion.requiredMinor(Collections.singletonMap("contract", ">=1.4")));
        assertEquals(5, ContractVersion.requiredMinor(Collections.singletonMap("contract", ">=01.05")));
        assertEquals(6, ContractVersion.requiredMinor(Collections.singletonMap("contract", ">=1.6")));
        assertEquals(7, ContractVersion.requiredMinor(Collections.singletonMap("contract", ">=1.7")));
        assertEquals(8, ContractVersion.requiredMinor(Collections.singletonMap("contract", ">=1.8")));
        assertEquals(9, ContractVersion.requiredMinor(Collections.singletonMap("contract", ">=1.9")));
        for (String spec : Arrays.asList(">=1.10", ">=2.0", ">=0.5", ">=1.999999", ">=1.9999999999999999999", "1.5")) {
            try {
                ContractVersion.requiredMinor(Collections.singletonMap("contract", spec));
                org.junit.Assert.fail("accepted " + spec);
            } catch (IllegalArgumentException expected) {
                // No unsupported version can opt into tenant permissions.
            }
        }
    }

    public static class APIAdminRunMsg extends APIMessage {
    }

    @Action(category = "trial")
    public static class APIOpenRunMsg extends APIMessage {
    }

    public abstract static class APIBaseRunMsg extends APIMessage {
    }

    public static class AdminOnlyRun implements RBACDescription {
        @Override
        public void permissions() {
            permissionBuilder().name("trial-contract-admin-run").adminOnlyAPIs(APIAdminRunMsg.class).build();
        }

        @Override
        public void contributeToRoles() {
        }

        @Override
        public void roles() {
        }

        @Override
        public void globalReadableResources() {
        }
    }

    @Test
    public void aContractPluginsApisMustBeAdminOnly() {
        List<Class<?>> classes = Arrays.asList(APIAdminRunMsg.class, APIOpenRunMsg.class, APIBaseRunMsg.class,
                AdminOnlyRun.class);
        RBAC.PluginRbac rbac = RBAC.addDescriptions(Collections.singletonList(AdminOnlyRun.class));
        try {
            assertEquals(Collections.singletonList(APIOpenRunMsg.class.getName()),
                    RBAC.apisNotAdminOnly(classes, getClass().getClassLoader()));
            // only the classes the plugin's class loader defines are the plugin's APIs
            assertEquals(Collections.emptyList(), RBAC.apisNotAdminOnly(classes, new URLClassLoader(new URL[0])));
        } finally {
            RBAC.remove(rbac);
        }
    }

    public static class OriginalRole extends AdminOnlyRun {
        @Override
        public void permissions() {
            permissionBuilder().name("existing").normalAPIs(APIOpenRunMsg.class).build();
        }

        @Override
        public void roles() {
            roleBuilder().name("existing").uuid("12345678901234567890123456789012")
                    .permissionsByName("existing").build();
        }
    }

    public static class OriginalTarget extends org.zstack.header.vo.ResourceVO {
    }

    public static class OriginalTargetRole extends OriginalRole {
        @Override
        public void permissions() {
            permissionBuilder().name("existing").normalAPIs(APIOpenRunMsg.class).targetResources(OriginalTarget.class).build();
        }
    }

    @Test
    public void originalRoleCannotDropOrSubstituteTheResourceUsedForOperationChecks() {
        RBAC.AdoptedRole role = new RBAC.AdoptedRole("existing", "12345678901234567890123456789012", "existing",
                Collections.singletonList(APIOpenRunMsg.class.getName()), Collections.singletonList("legacy.**"),
                Collections.singletonList(OriginalTarget.class.getName()));
        ClassLoader loader = getClass().getClassLoader();
        for (List<Class<?>> wrong : Arrays.<List<Class<?>>>asList(
                Arrays.asList(OriginalRole.class, APIOpenRunMsg.class, OriginalTarget.class),
                Arrays.asList(OriginalTargetRole.class, APIOpenRunMsg.class))) {
            try {
                RBAC.remove(RBAC.addContractDescriptions("trial", wrong, loader, role));
                throw new AssertionError("missing target accepted");
            } catch (CloudRuntimeException expected) {
                assertFalse(RBAC.isAdoptedAPI(APIOpenRunMsg.class));
            }
        }
        RBAC.PluginRbac added = RBAC.addContractDescriptions("trial", Arrays.asList(
                OriginalTargetRole.class, APIOpenRunMsg.class, OriginalTarget.class), loader, role);
        try {
            assertEquals(Collections.singletonList(OriginalTarget.class),
                    RBAC.contractTenantPermission(APIOpenRunMsg.class).getTargetResources());
        } finally {
            RBAC.remove(added);
        }
        assertFalse(RBAC.isAdoptedAPI(APIOpenRunMsg.class));
    }

    @Test
    public void originalRoleRequiresTheExactCatalogEntryAndCurrentClass() {
        List<Class<?>> classes = Arrays.asList(OriginalRole.class, APIOpenRunMsg.class);
        ClassLoader loader = getClass().getClassLoader();
        String uuid = "12345678901234567890123456789012";
        List<String> apis = Collections.singletonList(APIOpenRunMsg.class.getName());
        List<String> legacy = Collections.singletonList("org.zstack.test.core.plugin.**");
        reject("invalid tenant permission", OriginalRole.class, APIOpenRunMsg.class);
        for (RBAC.AdoptedRole wrong : Arrays.asList(
                new RBAC.AdoptedRole("existing", uuid, "existing", Collections.singletonList(APIAdminRunMsg.class.getName()), legacy),
                new RBAC.AdoptedRole("existing", "22345678901234567890123456789012", "existing", apis, legacy))) {
            try {
                RBAC.PluginRbac added = RBAC.addContractDescriptions("trial", classes, loader, wrong);
                RBAC.remove(added);
                throw new AssertionError("mismatched original role accepted");
            } catch (CloudRuntimeException expected) {
                assertFalse(RBAC.isAdoptedAPI(APIOpenRunMsg.class));
            }
        }
        RBAC.PluginRbac added = RBAC.addContractDescriptions("trial", classes, loader,
                new RBAC.AdoptedRole("existing", uuid, "existing", apis, legacy));
        try {
            assertTrue(RBAC.isAdoptedAPI(APIOpenRunMsg.class));
            assertFalse(RBAC.isAdoptedAPI(APIAdminRunMsg.class));
            assertEquals(Collections.singleton(legacy.get(0)), added.getRoles().get(0).legacyActions());
            assertEquals(apis, added.getRoles().get(0).toStatement().getActions());
        } finally {
            RBAC.remove(added);
        }
        assertFalse(RBAC.isAdoptedAPI(APIOpenRunMsg.class));
    }

    public static class TenantRun extends AdminOnlyRun {
        @Override
        public void permissions() {
            super.permissions();
            permissionBuilder().name("trial.read").normalAPIs(APIOpenRunMsg.class).build();
        }

        @Override
        public void roles() {
            roleBuilder().name("trial.reader").uuid("12345678901234567890123456789012")
                    .permissionsByName("trial.read").build();
        }
    }

    @Test
    public void contractRolesAreLocalAndReversible() {
        List<Class<?>> classes = Arrays.asList(TenantRun.class, APIAdminRunMsg.class, APIOpenRunMsg.class);
        int before = RBAC.permissions.size();
        for (int i = 0; i < 2; i++) {
            RBAC.PluginRbac added = RBAC.addContractDescriptions("trial", classes, getClass().getClassLoader());
            try {
                assertTrue(RBAC.isAdminOnlyAPI(APIAdminRunMsg.class.getName()));
                assertFalse(RBAC.isAdminOnlyAPI(APIOpenRunMsg.class.getName()));
                assertEquals(1, added.getRoles().size());
                RBAC.Role role = added.getRoles().get(0);
                assertEquals(Collections.singletonList(APIOpenRunMsg.class.getName()), role.toStatement().getActions());
                assertFalse(RBAC.roles.contains(role));
                String api = APIOpenRunMsg.class.getName();
                assertTrue(RBAC.isContractTenantAPI(api));
                assertEquals("trial", RBAC.contractTenantOwner(api));
                assertEquals("trial.read", RBAC.contractTenantPermission(APIOpenRunMsg.class).getName());
                assertEquals(null, RBAC.contractTenantPermission(APIAdminRunMsg.class));
                assertEquals(null, RBAC.contractTenantOwner(APIAdminRunMsg.class.getName()));
                assertTrue(RBAC.contractRoleAllows(api, APIOpenRunMsg.class, "trial", role.getUuid()));
                assertFalse(RBAC.contractRoleAllows(api, APIAdminRunMsg.class, "trial", role.getUuid()));
                assertFalse(RBAC.contractRoleAllows(api, APIOpenRunMsg.class, "other", role.getUuid()));
                assertFalse(RBAC.contractRoleAllows(api, APIOpenRunMsg.class, "trial", "foreign"));
                reject("conflicting tenant API", TenantOnly.class, APIOpenRunMsg.class);
                assertFalse(RBAC.permissions.stream().anyMatch(p -> p.getNormalAPIs().contains(APIOpenRunMsg.class.getName())));
            } finally {
                RBAC.remove(added);
            }
            assertEquals(before, RBAC.permissions.size());
            assertFalse(RBAC.isContractTenantAPI(APIOpenRunMsg.class.getName()));
            assertEquals(null, RBAC.contractTenantOwner(APIOpenRunMsg.class.getName()));
            assertEquals(null, RBAC.contractTenantPermission(APIOpenRunMsg.class));
            assertFalse(RBAC.isAdminOnlyAPI(APIAdminRunMsg.class.getName()));
        }
    }

    public static class TenantOnly extends TenantRun {
        @Override
        public void permissions() {
            permissionBuilder().name("trial.read").normalAPIs(APIOpenRunMsg.class).build();
        }
    }

    public static class BroadAdmin extends AdminOnlyRun {
        @Override
        public void permissions() {
            permissionBuilder().name("trial.admin").adminOnlyAPIs("org.zstack.**").build();
        }
    }

    @Test
    public void contractAdminPatternsOnlyRestrictOwnedApis() {
        List<Class<?>> classes = Arrays.asList(BroadAdmin.class, APIAdminRunMsg.class);
        RBAC.PluginRbac added = RBAC.addContractDescriptions("trial", classes, getClass().getClassLoader());
        try {
            assertTrue(RBAC.isAdminOnlyAPI(APIAdminRunMsg.class.getName()));
            assertFalse(RBAC.isAdminOnlyAPI(APIOpenRunMsg.class.getName()));
            assertFalse(RBAC.isAdminOnlyAPI("other." + APIAdminRunMsg.class.getName()));
            assertFalse(RBAC.isAdminOnlyAPI("org.zstack.header.vm.APIStartVmInstanceMsg"));
        } finally {
            RBAC.remove(added);
        }
    }

    public static class Wildcard extends TenantRun {
        @Override
        public void permissions() {
            permissionBuilder().name("trial.read").normalAPIs("org.zstack.**").build();
        }
    }

    public static class NamedAction extends TenantRun {
        @Override
        public void permissions() {
            permissionBuilder().name("trial.read").normalAPIs(APIOpenRunMsg.class.getName()).build();
        }
    }

    public static class GlobalGrant extends AdminOnlyRun {
        @Override
        public void globalReadableResources() {
            globalReadableResourceBuilder().resources(APIAdminRunMsg.class).build();
        }
    }

    public static class TakeOver extends AdminOnlyRun {
        @Override
        public void contributeToRoles() {
            registerAPIPermissionChecker(APIAdminRunMsg.class, true, msg -> true);
        }
    }

    public static class RoleCollision extends TenantRun {
        @Override
        public void roles() {
            super.roles();
            roleBuilder().name("trial.other").uuid("12345678901234567890123456789012")
                    .permissionsByName("trial.read").build();
        }
    }

    public static class ForeignGrant extends TenantRun {
        @Override
        public void roles() {
            roleBuilder().name("trial.reader").uuid("12345678901234567890123456789012")
                    .permissionsByName("other.read").build();
        }
    }

    public static class DirectAction extends TenantRun {
        @Override
        public void roles() {
            roleBuilder().name("trial.reader").uuid("12345678901234567890123456789012")
                    .actions(APIGetFeaturePluginsMsg.class).permissionsByName("trial.read").build();
        }
    }

    public static class MissingRole extends TenantRun {
        @Override
        public void roles() {
        }
    }

    public static class Conflict extends TenantRun {
        @Override
        public void permissions() {
            super.permissions();
            permissionBuilder().name("trial.admin").adminOnlyAPIs(APIOpenRunMsg.class).build();
        }
    }

    @SuppressCredentialCheck
    public static class APIAnonymousMsg extends APIMessage {
    }

    private void reject(String message, Class<?>... classes) {
        int before = RBAC.permissions.size();
        int roles = RBAC.roles.size();
        try {
            RBAC.PluginRbac unexpected = RBAC.addContractDescriptions("trial", Arrays.asList(classes), getClass().getClassLoader());
            RBAC.remove(unexpected);
            org.junit.Assert.fail("accepted " + Arrays.toString(classes));
        } catch (CloudRuntimeException expected) {
            assertTrue(expected.getMessage(), expected.getMessage().contains(message));
        }
        assertEquals(before, RBAC.permissions.size());
        assertEquals(roles, RBAC.roles.size());
    }

    @Test
    public void invalidDeclarationsLeaveNoRolesOrPermissions() {
        reject("exact tenant API", TenantRun.class, APIAdminRunMsg.class);
        reject("exact tenant API", Wildcard.class, APIOpenRunMsg.class);
        reject("exact tenant API", NamedAction.class, APIOpenRunMsg.class);
        reject("conflicting tenant role", DirectAction.class, APIOpenRunMsg.class);
        reject("conflicting tenant role", RoleCollision.class, APIOpenRunMsg.class);
        reject("cannot reference permission", ForeignGrant.class, APIOpenRunMsg.class);
        reject("require a role", MissingRole.class, APIOpenRunMsg.class);
        reject("exact tenant API", Conflict.class, APIOpenRunMsg.class);
        reject("cannot suppress", AdminOnlyRun.class, APIAnonymousMsg.class);
        reject("cannot modify platform RBAC", GlobalGrant.class, APIAdminRunMsg.class);
        reject("cannot modify platform RBAC", TakeOver.class, APIAdminRunMsg.class);
        assertFalse(RBAC.isResourceGlobalReadable(APIAdminRunMsg.class));
        assertFalse(RBAC.permissionCheckers.containsKey(APIAdminRunMsg.class));
    }

    // the plugin package's permissions; its role contribution needs the platform's roles
    public static class FeaturePluginPermissions extends org.zstack.header.core.external.plugin.RBACInfo {
        @Override
        public void contributeToRoles() {
        }
    }

    @Test
    public void thePluginListIsAdminOnly() {
        // as every other feature plugin API: the request checker refuses it to any session but the admin account's
        assertFalse(APIGetFeaturePluginsMsg.class.isAnnotationPresent(SuppressCredentialCheck.class));
        RBAC.PluginRbac rbac = RBAC.addDescriptions(Collections.singletonList(FeaturePluginPermissions.class));
        try {
            assertTrue(RBAC.isAdminOnlyAPI(APIGetFeaturePluginsMsg.class.getName()));
        } finally {
            RBAC.remove(rbac);
        }
    }
}
