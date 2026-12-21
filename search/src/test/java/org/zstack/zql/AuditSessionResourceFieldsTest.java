package org.zstack.zql;

import org.junit.Test;

import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.Map;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;

public class AuditSessionResourceFieldsTest {
    private static final String SESSION_UUID = "0123456789abcdef0123456789abcdef";
    private static final String VM_UUID = "6b9f97d852b64f29b0c96d9ff8ca6d1d";
    private static final String IMAGE_UUID = "aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa";
    private static final String REQUEST_UUID = "bbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbb";

    public static class AuditsInventory {
    }

    private static Map<String, Object> project(List<String> requested, String resourceUuid, String resourceType) {
        List<String> selected = AuditSessionResourceFields.selectFields(AuditsInventory.class, requested);
        Object[] row = selected.contains(AuditSessionResourceFields.RESOURCE_TYPE)
                ? new Object[]{resourceUuid, resourceType}
                : new Object[]{resourceUuid};
        if (requested.size() > 1) {
            row = selected.contains(AuditSessionResourceFields.RESOURCE_TYPE)
                    ? new Object[]{resourceUuid, REQUEST_UUID, resourceType}
                    : new Object[]{resourceUuid, REQUEST_UUID};
        }
        return AuditSessionResourceFields.toPublicFields(AuditsInventory.class, requested, selected, row);
    }

    @Test
    public void projectingOnlyResourceUuidHidesSessionId() {
        Map<String, Object> pub = project(Collections.singletonList("resourceUuid"), SESSION_UUID, "SessionVO");

        assertFalse(pub.containsKey("resourceType"));
        assertEquals(AuditSessionResourceFields.MASK, pub.get("resourceUuid"));
        assertFalse(String.valueOf(pub.get("resourceUuid")).contains(SESSION_UUID));
    }

    @Test
    public void projectingOnlyResourceUuidHidesFullyQualifiedSessionType() {
        Map<String, Object> pub = project(Collections.singletonList("resourceUuid"), SESSION_UUID,
                "org.zstack.header.identity.SessionVO");

        assertEquals(AuditSessionResourceFields.MASK, pub.get("resourceUuid"));
    }

    @Test
    public void projectingOnlyResourceUuidKeepsOrdinaryResourcesAndEmptyValues() {
        assertEquals(VM_UUID, project(Collections.singletonList("resourceUuid"), VM_UUID, "VmInstanceVO").get("resourceUuid"));
        assertEquals(IMAGE_UUID, project(Collections.singletonList("resourceUuid"), IMAGE_UUID, "ImageVO").get("resourceUuid"));
        assertEquals("", project(Collections.singletonList("resourceUuid"), "", "SessionVO").get("resourceUuid"));
        assertEquals(null, project(Collections.singletonList("resourceUuid"), null, "SessionVO").get("resourceUuid"));
    }

    @Test
    public void projectionDoesNotMaskEveryUuidField() {
        Map<String, Object> pub = project(Arrays.asList("resourceUuid", "requestUuid"), SESSION_UUID, "SessionVO");

        assertEquals(AuditSessionResourceFields.MASK, pub.get("resourceUuid"));
        assertEquals(REQUEST_UUID, pub.get("requestUuid"));
    }
}
