package org.zstack.sdk;

import org.junit.Test;

import java.util.Collections;

import static org.junit.Assert.*;

public class ModelServiceConfigurationSdkTest {
    @Test
    public void updateCanSendIndividualChangesWithoutSendingFullParameterMaps() {
        UpdateModelServiceInstanceGroupAction action = new UpdateModelServiceInstanceGroupAction();
        action.uuid = "2d4fdf6f4a65482aa8f0e8f2ebd7f9f0";
        action.sessionId = "test-session";
        action.environmentPatch = new ModelServiceParameterPatch();
        action.environmentPatch.setRemove(Collections.singletonList("OLD_SETTING"));
        action.startupPatch = new ModelServiceParameterPatch();
        action.startupPatch.setUpsert(Collections.singletonMap("workers", "2"));

        action.checkParameters();
        assertSame(action.environmentPatch, action.getParameterValue("environmentPatch"));
        assertEquals("OLD_SETTING", action.environmentPatch.getRemove().get(0));
        assertSame(action.startupPatch, action.getParameterValue("startupPatch"));
        assertEquals("2", action.startupPatch.getUpsert().get("workers"));
        assertNull(action.getParameterValue("environmentVariables"));
        assertNull(action.getParameterValue("startupParameters"));
    }

    @Test
    public void queryDecodesConfiguredAndWriteOnlyParametersUsingResponseSchema() {
        ApiResult response = new ApiResult();
        response.setResultString("{\"inventories\":[{\"editableConfig\":{\"environmentParameters\":["
                + "{\"name\":\"LOG_LEVEL\",\"value\":\"info\"},{\"name\":\"API_KEY\"}]}}],"
                + "\"schema\":{\"inventories[0]\":\"org.zstack.ai.entity.ModelServiceInstanceGroupInventory\","
                + "\"inventories[0].editableConfig.environmentParameters[0]\":\"org.zstack.ai.entity.ModelServiceConfigView$Parameter\","
                + "\"inventories[0].editableConfig.environmentParameters[1]\":\"org.zstack.ai.entity.ModelServiceConfigView$Parameter\"}}");

        QueryModelServiceInstanceGroupResult result = response.getResult(QueryModelServiceInstanceGroupResult.class);
        ModelServiceInstanceGroupInventory group = (ModelServiceInstanceGroupInventory) result.getInventories().get(0);
        ModelServiceConfigView config = group.getEditableConfig();
        Parameter visible = (Parameter) config.getEnvironmentParameters().get(0);
        Parameter writeOnly = (Parameter) config.getEnvironmentParameters().get(1);
        assertEquals("LOG_LEVEL", visible.getName());
        assertEquals("info", visible.getValue());
        assertEquals("API_KEY", writeOnly.getName());
        assertNull(writeOnly.getValue());
    }
}
