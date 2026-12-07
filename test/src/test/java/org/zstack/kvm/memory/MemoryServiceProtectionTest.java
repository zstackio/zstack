package org.zstack.kvm.memory;

import org.junit.Test;
import org.zstack.header.physicalserver.RoleServiceManifest;
import org.zstack.utils.gson.JSONObjectUtil;

import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Function;
import java.util.stream.Collectors;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

public class MemoryServiceProtectionTest {
    private static final long MIB = 1L << 20;

    private static Map<String, Map<String, Object>> shipped() {
        List<RoleServiceManifest> roles = Arrays.asList(
                RoleServiceManifest.load("physical-server-roles/compute.yaml", "COMPUTE"),
                RoleServiceManifest.load("physical-server-roles/management.yaml", "MANAGEMENT"),
                RoleServiceManifest.loadObservation("physical-server-roles/zbs.yaml", "ZBS"));
        return MemoryServiceProtection.entries(roles, MemoryServiceProtection.rules()).stream()
                .collect(Collectors.toMap(e -> (String) e.get("unit"), Function.identity()));
    }

    @Test
    public void roleServicesTakeTheDefaultsUnlessTheRulesGiveTheirOwn() {
        Map<String, Map<String, Object>> entries = shipped();
        Map<String, Object> exporter = entries.get("node_exporter.service");
        assertEquals(0.001, (Double) exporter.get("ratio"), 0);
        assertEquals(64 * MIB, exporter.get("capBytes"));
        assertEquals(-990, exporter.get("oomScoreAdjust"));
        assertEquals(256 * MIB, entries.get("zstack-kvmagent.service").get("capBytes"));
        assertEquals(8192 * MIB, entries.get("zstack-management-node.service").get("capBytes"));
        assertTrue(entries.containsKey("zram-memory.service"));
        assertTrue(entries.containsKey("zstack-memory-observer.service"));
        assertTrue(entries.containsKey("prometheus2.service"));
        assertFalse(entries.containsKey("prometheus.service"));
    }

    @Test
    public void systemServicesInNoRoleAreAdded() {
        Map<String, Map<String, Object>> entries = shipped();
        assertEquals(-1000, entries.get("sshd.service").get("oomScoreAdjust"));
        assertEquals(32 * MIB, entries.get("sshd.service").get("capBytes"));
        // VMs inherit libvirtd's kill order.
        assertFalse(entries.get("libvirtd.service").containsKey("oomScoreAdjust"));
        assertEquals(true, entries.get("user-0.slice").get("managementNode"));
    }

    @Test
    public void slicesOfOtherProductsAreKeptFromSwapOnly() {
        Map<String, Object> zstone = shipped().get("zstone.share.slice");
        assertEquals(true, zstone.get("swapOnly"));
        assertNull(zstone.get("capBytes"));
    }

    @Test
    public void theManagementNodeSessionsAndTheirFrontEndGetNoReservationOfTheirOwn() {
        Map<String, Map<String, Object>> entries = shipped();
        // A reservation on root's sessions would not reach the session groups inside.
        assertEquals(true, entries.get("user-0.slice").get("managementNode"));
        assertEquals(64 * MIB, entries.get("aios-management-node-nginx.service").get("capBytes"));
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> summary(String json) {
        return JSONObjectUtil.toObject(MemoryServiceProtection.summary(JSONObjectUtil.toObject(json, LinkedHashMap.class)),
                LinkedHashMap.class);
    }

    @Test
    public void theSummaryListsWhatIsNotProtectedAndTheSlicesTheirLimitCutsOff() {
        Map<String, Object> s = summary("{'enabled':true,'cgroupVersion':2,'scale':0.25,"
                + "'services':[{'unit':'sshd.service','status':'PROTECTED'},"
                + "{'unit':'multipathd.service','status':'NOT_FOUND'},"
                + "{'unit':'mariadb.service','status':'UNSUPPORTED','reason':'MEMORY_MIN_NOT_APPLIED'}],"
                + "'slices':{'zstack-compute.slice':{'memoryMinBytes':268435456,'memoryMaxBytes':134217728},"
                + "'system.slice':{'memoryMinBytes':100663296,'memoryMaxBytes':null}},"
                + "'manualDropIns':['sshd.service']}");
        assertEquals(MemoryServiceProtection.PARTIALLY_PROTECTED, s.get("status"));
        assertEquals(0.25, ((Number) s.get("scale")).doubleValue(), 0);
        assertEquals(Arrays.asList("zstack-compute.slice"), s.get("truncatedSlices"));
        assertEquals(Arrays.asList("sshd.service"), s.get("manualDropIns"));
        List<Map<String, Object>> unprotected = (List<Map<String, Object>>) s.get("unprotected");
        // A unit not on this Host is not listed.
        assertEquals(1, unprotected.size());
        assertEquals("mariadb.service", unprotected.get(0).get("unit"));
        assertEquals("MEMORY_MIN_NOT_APPLIED", unprotected.get(0).get("reason"));
    }

    @Test
    public void theSummaryTellsProtectedDisabledAndCgroupV1Apart() {
        assertEquals(MemoryServiceProtection.PROTECTED, summary(
                "{'enabled':true,'cgroupVersion':2,'scale':1.0,'services':[{'unit':'a.service','status':'PROTECTED'}],'slices':{}}").get("status"));
        assertEquals(MemoryServiceProtection.DISABLED, summary("{'enabled':false,'services':[],'slices':{}}").get("status"));
        assertEquals(MemoryServiceProtection.UNSUPPORTED, summary(
                "{'enabled':true,'cgroupVersion':1,'services':[{'unit':'a.service','status':'PROTECTED','reason':'CGROUP_V1'}],'slices':{}}").get("status"));
        assertNull(MemoryServiceProtection.summary(null));
    }
}
