package org.zstack.rest;

import org.junit.Test;
import org.springframework.http.HttpHeaders;
import org.zstack.header.configuration.NoPython;
import org.zstack.header.longjob.APIRerunLongJobMsg;
import org.zstack.header.longjob.APISubmitLongJobMsg;
import org.zstack.header.message.APIMessage;

import java.util.Collections;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNull;

/**
 * The check RestServer.handleApi makes before it authenticates, builds or sends the message of a call: a call with the
 * operations a feature plugin declares runs only one of them. RestServer itself is not built here: its class
 * initialization starts the platform.
 */
public class TestPluginPlatformCall {
    @NoPython
    public static class APIProbeAttachThingMsg extends APIMessage {
    }

    @NoPython
    public static class APIProbeDeleteThingMsg extends APIMessage {
    }

    private static final String ATTACH = "org.zstack.probe.APIProbeAttachThingMsg";

    private static HttpHeaders declaring(String header) {
        HttpHeaders headers = new HttpHeaders();
        headers.add("Content-Type", "application/json");
        if (header != null) {
            headers.add("X-Plugin-Platform-Apis", header);
        }
        return headers;
    }

    private static String longJob(String header, Object jobName) {
        return PluginPlatformCall.undeclared(declaring(header), APISubmitLongJobMsg.class,
                Collections.singletonMap("jobName", jobName));
    }

    @Test
    public void onlyADeclaredOperationRuns() {
        String attach = APIProbeAttachThingMsg.class.getName();
        assertNull(PluginPlatformCall.undeclared(declaring(attach), APIProbeAttachThingMsg.class, null));
        assertNull(PluginPlatformCall.undeclared(declaring("org.zstack.probe.APIOtherMsg, " + attach),
                APIProbeAttachThingMsg.class, null));
        assertEquals("APIProbeDeleteThingMsg",
                PluginPlatformCall.undeclared(declaring(attach), APIProbeDeleteThingMsg.class, null));
        // the class decides, not a name another package gives its own
        assertEquals("APIProbeAttachThingMsg",
                PluginPlatformCall.undeclared(declaring(ATTACH), APIProbeAttachThingMsg.class, null));
        assertEquals("a declaration without operations allows none", "APIProbeAttachThingMsg",
                PluginPlatformCall.undeclared(declaring(""), APIProbeAttachThingMsg.class, null));
    }

    @Test
    public void aCallWithoutTheHeaderIsUnchanged() {
        assertNull(PluginPlatformCall.undeclared(declaring(null), APIProbeDeleteThingMsg.class, null));
        assertNull(longJob(null, "APIProbeDeleteThingMsg"));
    }

    @Test
    public void aLongJobIsTheOperationItRuns() {
        assertNull(longJob(ATTACH, "APIProbeAttachThingMsg"));
        assertNull(longJob("org.zstack.probe.APIOtherMsg," + ATTACH, "APIProbeAttachThingMsg"));
        assertEquals("APIProbeDeleteThingMsg", longJob(ATTACH, "APIProbeDeleteThingMsg"));
        assertEquals("AttachThingMsg", longJob(ATTACH, "AttachThingMsg"));
        assertEquals("a job without its operation", "APISubmitLongJobMsg", longJob(ATTACH, null));
        assertEquals("an empty name is none", "APISubmitLongJobMsg", longJob("", ""));
        assertEquals("APISubmitLongJobMsg",
                PluginPlatformCall.undeclared(declaring(ATTACH), APISubmitLongJobMsg.class, null));
        // to declare the API that submits any job declares no operation
        assertEquals("APIProbeDeleteThingMsg", longJob(APISubmitLongJobMsg.class.getName(), "APIProbeDeleteThingMsg"));
        assertEquals("APIRerunLongJobMsg", PluginPlatformCall.undeclared(declaring(ATTACH), APIRerunLongJobMsg.class, null));
    }
}
