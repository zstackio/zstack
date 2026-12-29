package org.zstack.rest;

import org.junit.Test;
import org.springframework.http.HttpHeaders;
import org.zstack.header.configuration.NoPython;
import org.zstack.header.message.APIMessage;
import org.zstack.header.message.APISyncCallMessage;
import org.zstack.header.query.APIQueryMessage;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;

/**
 * The check RestServer.handleApi makes first, before it authenticates, builds or sends the message of a call: a call
 * marked read (X-Read-Only: true) is refused unless its API is a synchronous one. RestServer itself is not built here:
 * its class initialization starts the platform.
 */
public class TestReadOnlyHeader {
    // an API answered by an event: it runs as a job
    @NoPython
    public static class APIProbeDeleteThingMsg extends APIMessage {
    }

    // a synchronous API, answered at once, as the platform's reads are
    @NoPython
    public static class APIProbeGetThingMsg extends APISyncCallMessage {
    }

    @NoPython
    public static class APIProbeQueryThingMsg extends APIQueryMessage {
    }

    private static HttpHeaders headers(String readOnly) {
        HttpHeaders headers = new HttpHeaders();
        headers.add("Content-Type", "application/json");
        if (readOnly != null) {
            headers.add(RestConstants.HEADER_READ_ONLY, readOnly);
        }
        return headers;
    }

    @Test
    public void anAsyncApiWithTheReadHeaderIsRefusedBeforeItRuns() {
        assertEquals("X-Read-Only", RestConstants.HEADER_READ_ONLY);
        assertNotNull(ReadOnlyCall.refusal(headers("true"), APIProbeDeleteThingMsg.class));
        // header names are not case sensitive, nor is the value
        HttpHeaders lower = new HttpHeaders();
        lower.add("x-read-only", "TRUE");
        assertNotNull(ReadOnlyCall.refusal(lower, APIProbeDeleteThingMsg.class));
    }

    @Test
    public void aSyncApiWithTheReadHeaderIsAnswered() {
        assertNull(ReadOnlyCall.refusal(headers("true"), APIProbeGetThingMsg.class));
        assertNull(ReadOnlyCall.refusal(headers("true"), APIProbeQueryThingMsg.class));
        // a positive control in the same call: the API answered by an event is refused
        assertNotNull(ReadOnlyCall.refusal(headers("true"), APIProbeDeleteThingMsg.class));
    }

    @Test
    public void aCallWithoutTheHeaderIsUnchanged() {
        assertNull(ReadOnlyCall.refusal(headers(null), APIProbeDeleteThingMsg.class));
        assertNull(ReadOnlyCall.refusal(headers(null), APIProbeGetThingMsg.class));
        assertNull(ReadOnlyCall.refusal(headers("false"), APIProbeDeleteThingMsg.class));
    }

    @Test
    public void theRefusalNamesTheApi() {
        assertEquals("the API APIProbeDeleteThingMsg is not a read: only a synchronous API is called as a read",
                ReadOnlyCall.refusal(headers("true"), APIProbeDeleteThingMsg.class));
    }
}
