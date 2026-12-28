package org.zstack.test.physicalserver;

import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;
import org.zstack.header.physicalserver.ResourceConsumerHandle;
import org.zstack.header.physicalserver.RoleServiceManifest;

import java.io.File;
import java.net.URL;
import java.net.URLClassLoader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.List;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

public class TestServiceMemoryProtection {
    @Rule
    public TemporaryFolder profiles = new TemporaryFolder();

    private ResourceConsumerHandle service(List<ResourceConsumerHandle> handles, String unit) {
        return handles.stream().filter(h -> unit.equals(h.getValue())).findFirst().get();
    }

    @Test
    public void rejectInvalidServiceProtectionBeforeApplyingTheRole() throws Exception {
        ClassLoader previous = Thread.currentThread().getContextClassLoader();
        URL conf = profiles.getRoot().toURI().toURL();
        try (URLClassLoader loader = new URLClassLoader(new URL[]{conf}, previous)) {
            Thread.currentThread().setContextClassLoader(loader);
            for (String setting : new String[]{"memoryMin: 123", "oomScoreAdjust: -1001", "oomScoreAdjust: 50"}) {
                File profile = profiles.newFile();
                String yaml = "roleType: COMPUTE\nsliceName: zstack-compute.slice\nservices:\n" +
                        "  - name: agent\n    handleType: SYSTEMD_UNIT\n    value: agent.service\n" +
                        "    required: true\n    restartable: false\n    " + setting + "\n";
                Files.write(profile.toPath(), yaml.getBytes(StandardCharsets.UTF_8));
                try {
                    RoleServiceManifest.load(profile.getName(), "COMPUTE");
                    fail("Accepted invalid setting " + setting);
                } catch (IllegalStateException e) {
                    assertTrue(e.getMessage().contains(setting.split(":")[0]));
                }
            }
        } finally {
            Thread.currentThread().setContextClassLoader(previous);
        }
    }

    @Test
    public void roleCommandsCarryOnlyTheSelectedServicePolicies() throws Exception {
        ClassLoader previous = Thread.currentThread().getContextClassLoader();
        URL conf = new File("../conf").toURI().toURL();
        try (URLClassLoader loader = new URLClassLoader(new URL[]{conf}, previous)) {
            Thread.currentThread().setContextClassLoader(loader);
            List<ResourceConsumerHandle> compute =
                    RoleServiceManifest.load("physical-server-roles/compute.yaml", "COMPUTE").handles();
            List<ResourceConsumerHandle> management =
                    RoleServiceManifest.load("physical-server-roles/management.yaml", "MANAGEMENT").handles();
            for (ResourceConsumerHandle handle : new ResourceConsumerHandle[]{
                    service(compute, "zstack-kvmagent.service"), service(management, "zstack-management-node.service"),
                    service(management, "mariadb.service")}) {
                assertTrue(handle.getMemoryMin() > 0);
                assertEquals(Boolean.TRUE, handle.getDisableSwap());
                assertEquals(Integer.valueOf(-990), handle.getOomScoreAdjust());
            }
            assertNull(service(compute, "virtlogd.service").getOomScoreAdjust());
            ResourceConsumerHandle exporter = service(compute, "node_exporter.service");
            assertNull(exporter.getMemoryMin());
            assertNull(exporter.getDisableSwap());
            assertNull(exporter.getOomScoreAdjust());
        } finally {
            Thread.currentThread().setContextClassLoader(previous);
        }
    }
}
