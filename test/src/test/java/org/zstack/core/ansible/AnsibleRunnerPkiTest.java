package org.zstack.core.ansible;

import org.junit.Test;
import org.zstack.core.CoreGlobalProperty;
import org.zstack.core.rest.AgentTransport;
import org.zstack.core.rest.RESTFacadeImpl;
import org.zstack.header.core.ReturnValueCompletion;
import org.zstack.header.exception.CloudRuntimeException;

import java.lang.reflect.Field;
import java.util.Arrays;

import static org.junit.Assert.*;
import static org.mockito.Mockito.*;

public class AnsibleRunnerPkiTest {
    @Test
    public void everyPlaybookReceivesTheConfiguredDirectoryWithoutInitializingTls() throws Exception {
        RESTFacadeImpl rest = mock(RESTFacadeImpl.class);
        AgentTransport transport = mock(AgentTransport.class);
        when(rest.getAgentTransport()).thenReturn(transport);
        when(transport.getPkiDirectory()).thenReturn("/custom/agent-pki");
        // Stop before any deployment operation; inspect the prepared arguments.
        RuntimeException stop = new RuntimeException("stop before deployment");
        when(rest.getBaseUrl()).thenThrow(stop);
        boolean unitTest = CoreGlobalProperty.UNIT_TEST_ON;
        try {
            CoreGlobalProperty.UNIT_TEST_ON = false;
            for (String playbook : Arrays.asList("kvm.py", "appliancevm.py", "new-component.py")) {
                AnsibleRunner runner = runner(rest);
                runner.setPlayBookName(playbook);
                runner.setForceRun(true);
                try {
                    // No callback is needed: the test stops before deployment.
                    runner.run(null);
                    fail("Expected to stop before deployment");
                } catch (CloudRuntimeException expected) {
                    assertSame(stop, expected.getCause().getCause());
                }
                assertEquals("/custom/agent-pki", runner.getArguments().get("agent_pki_dir"));
            }
            verify(transport, never()).initialize();
        } finally {
            CoreGlobalProperty.UNIT_TEST_ON = unitTest;
        }
    }

    @Test
    public void skippedDeploymentDoesNotReadPkiConfiguration() throws Exception {
        RESTFacadeImpl rest = mock(RESTFacadeImpl.class);
        AnsibleRunner runner = runner(rest);
        runner.setFullDeploy(false);
        runner.setAnsibleNeedRun(() -> false);
        ReturnValueCompletion<Boolean> completion = mock(ReturnValueCompletion.class);
        boolean unitTest = CoreGlobalProperty.UNIT_TEST_ON;
        try {
            CoreGlobalProperty.UNIT_TEST_ON = false;
            runner.run(completion);
            verify(completion).success(false);
            verifyNoInteractions(rest);
            assertFalse(runner.getArguments().containsKey("agent_pki_dir"));
        } finally {
            CoreGlobalProperty.UNIT_TEST_ON = unitTest;
        }
    }

    private AnsibleRunner runner(RESTFacadeImpl rest) throws Exception {
        AnsibleRunner runner = new AnsibleRunner();
        runner.setTargetIp("192.0.2.10");
        Field facade = AnsibleRunner.class.getDeclaredField("restf");
        facade.setAccessible(true);
        facade.set(runner, rest);
        return runner;
    }
}
