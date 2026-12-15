package org.zstack.core.rest;

import org.springframework.beans.factory.annotation.Autowired;
import org.zstack.core.CoreGlobalProperty;
import org.zstack.header.managementnode.ManagementNodeReadyExtensionPoint;
import org.zstack.header.rest.RESTFacade;

/** Initializes local Agent TLS clients when the management node is ready. */
public class AgentTransportInitializer implements ManagementNodeReadyExtensionPoint {
    @Autowired private RESTFacade restf;

    @Override
    public void managementNodeReady() {
        if (!CoreGlobalProperty.UNIT_TEST_ON) {
            ((RESTFacadeImpl) restf).getAgentTransport().initialize();
        }
    }
}
