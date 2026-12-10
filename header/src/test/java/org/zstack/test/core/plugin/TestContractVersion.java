package org.zstack.test.core.plugin;

import org.junit.Test;
import org.zstack.header.core.external.plugin.APIGetFeaturePluginsMsg;
import org.zstack.header.core.external.plugin.APIGetFeaturePluginsReply;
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

    public static class APIAdminRunMsg extends APIMessage {
    }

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
