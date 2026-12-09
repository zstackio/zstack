package org.zstack.test.core.plugin;

import org.junit.Test;
import org.zstack.header.core.external.plugin.APIGetFeaturePluginsReply;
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
    public void contractModeIsARequiresContractPresentAndNotEmpty() {
        // as zpkg_tool and zstack-ctl decide it; they refuse an empty, zero or false value as malformed
        for (Object spec : Arrays.asList(">=1.0", "x", 1.0, 1, true)) {
            assertTrue(String.valueOf(spec), ContractVersion.requiredBy(Collections.singletonMap("contract", spec)));
        }
        for (Object spec : Arrays.asList(null, "", 0, 0.0, false, Collections.emptyList(), Collections.emptyMap())) {
            assertFalse(String.valueOf(spec), ContractVersion.requiredBy(Collections.singletonMap("contract", spec)));
        }
        assertFalse(ContractVersion.requiredBy(Collections.singletonMap("sdk", ">=1.0 <2")));
        assertFalse(ContractVersion.requiredBy(null));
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
}
