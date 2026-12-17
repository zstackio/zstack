package org.zstack.compute.vm;

import org.junit.Test;
import org.zstack.core.cloudbus.CloudBusGson;
import org.zstack.header.vm.APIRegisterVmInstanceFromMetadataMsg;

import java.nio.charset.StandardCharsets;

import static org.junit.Assert.assertThrows;
import static org.junit.Assert.assertEquals;

public class VmMetadataRegistrationValidationTest {
    private static final String UUID = "source-vm";
    private static final String PS = "target-ps";
    private static final String VOLUME = "{\"vo\":\"{\\\"primaryStorageUuid\\\":\\\"" + PS + "\\\"}\"}";
    private static final String METADATA = "{\"schemaVersion\":\"1.1\"," +
            "\"vm\":{\"resourceUuid\":\"" + UUID + "\"},\"volumes\":[" + VOLUME + "," + VOLUME + "]}";

    private static APIRegisterVmInstanceFromMetadataMsg parse(String metadata) {
        return parse(metadata, Long.MAX_VALUE);
    }

    private static APIRegisterVmInstanceFromMetadataMsg parse(String metadata, long payloadLimit) {
        APIRegisterVmInstanceFromMetadataMsg msg = new APIRegisterVmInstanceFromMetadataMsg();
        msg.setMetadata(metadata);
        VmInstanceApiInterceptor.parseRegistrationMetadata(msg, payloadLimit);
        return msg;
    }

    @Test
    public void acceptsInlineWithoutAStorageMetadataPath() {
        assertEquals(UUID, parse(METADATA).getDto().getVm().getResourceUuid());
    }

    @Test
    public void acceptsMetadataWithoutSchemaVersion() {
        assertEquals(PS, parse(METADATA.replace("\"schemaVersion\":\"1.1\",", "")).getPrimaryStorageUuid());
    }

    @Test
    public void acceptsMetadataFromCallersThatStillSendTheLegacyCategory() {
        String legacy = "{\"vmCategory\":\"VM\"," + METADATA.substring(1);
        assertEquals(UUID, parse(legacy).getDto().getVm().getResourceUuid());
    }

    @Test
    public void routedMessagePreservesVolumeJsonAndDerivedStorage() {
        APIRegisterVmInstanceFromMetadataMsg msg = parse(METADATA);
        APIRegisterVmInstanceFromMetadataMsg routed =
                (APIRegisterVmInstanceFromMetadataMsg) CloudBusGson.fromJson(CloudBusGson.toJson(msg));
        assertEquals(PS, routed.getPrimaryStorageUuid());
        assertEquals(UUID, routed.getDto().getVm().getResourceUuid());
        assertEquals(2, routed.getDto().getVolumes().size());
        routed.getDto().getVolumes().forEach(disk ->
                assertEquals("{\"primaryStorageUuid\":\"" + PS + "\"}", disk.getVo()));
    }

    @Test
    public void routesByStorageRegardlessOfVmIdentity() {
        assertEquals(PS, parse(METADATA).getPrimaryStorageUuid());
        String secondVm = METADATA.replace(UUID, "22222222222222222222222222222222");
        assertEquals(PS, parse(secondVm).getPrimaryStorageUuid());
        assertEquals(UUID, parse(METADATA.replace(PS, UUID)).getPrimaryStorageUuid());
    }

    @Test
    public void rejectsDisksWithoutOneUnambiguousRoutingKey() {
        for (String input : new String[]{METADATA.replaceFirst(PS, UUID), METADATA.replaceFirst(PS, ""),
                METADATA.replace(VOLUME, "{}"),
                METADATA.replace(VOLUME, "{\"vo\":\"[\"}")}) {
            assertThrows(IllegalArgumentException.class, () -> parse(input));
        }
    }

    @Test
    public void rejectsBlankInputs() {
        for (String input : new String[]{null, "", " ", "\n\t"}) {
            assertThrows(IllegalArgumentException.class, () -> parse(input));
        }
    }

    @Test
    public void rejectsMalformedJsonAndMissingVmIdentity() {
        for (String input : new String[]{"{", "{}", METADATA.replace(UUID, " ")}) {
            assertThrows(IllegalArgumentException.class, () -> parse(input));
        }
    }

    @Test
    public void limitsTheUtf8PayloadInBytes() {
        String payload = METADATA.replace("1.1", "盘");
        int size = payload.getBytes(StandardCharsets.UTF_8).length;
        assertEquals(PS, parse(payload, size).getPrimaryStorageUuid());
        assertThrows(IllegalArgumentException.class, () -> parse(payload, size - 1));
    }
}
