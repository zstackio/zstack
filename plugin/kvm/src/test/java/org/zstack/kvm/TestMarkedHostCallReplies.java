package org.zstack.kvm;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import org.junit.BeforeClass;
import org.junit.Test;
import org.zstack.core.cloudbus.CloudBusGson;
import org.zstack.core.log.LogSafeGson;
import org.zstack.header.message.MessageReply;
import org.zstack.utils.gson.JSONObjectUtil;

import java.util.LinkedHashMap;
import java.util.Map;

import static org.junit.Assert.*;

/**
 * The reply map of a host call, as the bus logs print it: the fields the agent's reply names in SENSITIVE_FIELDS
 * masked, through the maskers KVMHostFactory registers at the platform's start; a reply without the member printed
 * as before; the reply itself unchanged for its reader.
 */
public class TestMarkedHostCallReplies {
    private static final String OUT = "made-up-output-6d3c";
    private static final String NESTED = "made-up-nested-2f7b";
    private static final String MARKED = "{\"success\": true, \"stdout\": \"" + OUT + "\", \"stderr\": \"\","
            + " \"result\": {\"password\": \"" + NESTED + "\", \"user\": \"root\"}, \"exitCode\": 0,"
            + " \"SENSITIVE_FIELDS\": [\"stdout\", \"stderr\", \"result.password\"]}";
    private static final String UNMARKED = "{\"success\": true, \"stdout\": \"" + OUT + "\", \"stderr\": \"\","
            + " \"exitCode\": 0}";

    @BeforeClass
    public static void registerAtStart() {
        KVMHostFactory.addHostCallReplyMaskers();
    }

    // the reply map as KVMHost builds it from the agent's text
    private static LinkedHashMap map(String text) {
        return JSONObjectUtil.toObject(text, LinkedHashMap.class);
    }

    // the JSON of the message as CloudBusImpl3's dump prints it
    private static JsonObject busDump(MessageReply reply) {
        String line = CloudBusGson.toLogSafeJson(reply);
        return JsonParser.parseString(line).getAsJsonObject().getAsJsonObject(reply.getClass().getName());
    }

    private static void assertMaskedResponse(JsonObject printed) {
        String text = printed.toString();
        assertFalse(text, text.contains(OUT));
        assertFalse(text, text.contains(NESTED));
        JsonObject response = printed.getAsJsonObject("response");
        assertEquals("*****", response.get("stdout").getAsString());
        assertEquals("", response.get("stderr").getAsString());
        assertEquals("*****", response.getAsJsonObject("result").get("password").getAsString());
        assertEquals("root", response.getAsJsonObject("result").get("user").getAsString());
        assertEquals(JsonParser.parseString("[\"stdout\", \"stderr\", \"result.password\"]"),
                response.get(LogSafeGson.SENSITIVE_FIELDS));
    }

    @Test
    public void theReplyMapOfAHostCallIsMaskedInTheBusDump() {
        KVMHostAsyncHttpCallReply async = new KVMHostAsyncHttpCallReply();
        async.setResponse(map(MARKED));
        assertMaskedResponse(busDump(async));
        assertMaskedResponse(LogSafeGson.toJsonElement(async).getAsJsonObject());

        KVMHostSyncHttpCallReply sync = new KVMHostSyncHttpCallReply();
        sync.setResponse(map(MARKED));
        assertMaskedResponse(busDump(sync));

        // the reply's reader and the bus between nodes get the values in clear
        assertEquals(OUT, async.getResponse().get("stdout"));
        assertEquals(NESTED, ((Map) async.getResponse().get("result")).get("password"));
        assertEquals(OUT, sync.toResponse(LinkedHashMap.class).get("stdout"));
        String wire = CloudBusGson.toJson(async);
        assertTrue(wire.contains(OUT) && wire.contains(NESTED));
        KVMHostAsyncHttpCallReply received = (KVMHostAsyncHttpCallReply) CloudBusGson.fromJson(wire);
        assertEquals(OUT, received.getResponse().get("stdout"));
    }

    @Test
    public void aReplyWithoutTheKeyPrintsAsBefore() {
        KVMHostAsyncHttpCallReply async = new KVMHostAsyncHttpCallReply();
        async.setResponse(map(UNMARKED));
        KVMHostSyncHttpCallReply sync = new KVMHostSyncHttpCallReply();
        sync.setResponse(map(UNMARKED));
        KVMHostSyncHttpCallReply text = new KVMHostSyncHttpCallReply();
        text.setResponse("a reply that is not a map: " + OUT);

        for (MessageReply reply : new MessageReply[]{async, sync, text}) {
            JsonObject printed = busDump(reply);
            // before: the response as given, then the members of a reply
            Object response = reply instanceof KVMHostAsyncHttpCallReply
                    ? ((KVMHostAsyncHttpCallReply) reply).getResponse() : ((KVMHostSyncHttpCallReply) reply).getResponse();
            JsonObject before = new JsonObject();
            before.add("response", JsonParser.parseString(JSONObjectUtil.toJsonString(response)));
            JsonParser.parseString(LogSafeGson.toJson(new MessageReply())).getAsJsonObject().entrySet()
                    .forEach(e -> before.add(e.getKey(), e.getValue()));
            before.add("id", printed.get("id"));
            before.add("createdTime", printed.get("createdTime"));
            assertEquals(before, printed);
            assertEquals(before.toString(), printed.toString());
            assertTrue(printed.toString().contains(OUT));
        }
    }
}
