package org.zstack.kvm;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import featureplugin.KeptStatics;
import org.junit.BeforeClass;
import org.junit.ClassRule;
import org.junit.Test;
import org.zstack.core.cloudbus.CloudBusGson;
import org.zstack.core.log.LogSafeGson;
import org.zstack.header.message.MessageReply;
import org.zstack.utils.gson.JSONObjectUtil;

import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.junit.Assert.*;

/**
 * The reply map of a host call, as the bus logs print it: the fields the agent's reply names in SENSITIVE_FIELDS
 * masked, through the maskers KVMHostFactory registers at the platform's start; a reply without the member printed
 * as before; the reply itself unchanged for its reader.
 */
public class TestMarkedHostCallReplies {
    @ClassRule
    public static final KeptStatics LOG_MASKS = new KeptStatics(LogSafeGson.class);

    private static final String OUT = "made-up-output-6d3c";
    private static final String NESTED = "made-up-nested-2f7b";
    private static final String MARKED = "{\"success\": true, \"stdout\": \"" + OUT + "\", \"stderr\": \"\","
            + " \"result\": {\"password\": \"" + NESTED + "\", \"user\": \"root\"}, \"exitCode\": 0,"
            + " \"SENSITIVE_FIELDS\": [\"stdout\", \"stderr\", \"result.password\"]}";
    private static final String UNMARKED = "{\"success\": true, \"stdout\": \"" + OUT + "\", \"stderr\": \"\","
            + " \"exitCode\": 0}";

    // two platform replies in the agent's own form of the member (TakeVmConsoleScreenshotRsp,
    // ReadVmHostFileContentResponse): no mark
    private static final String SCREENSHOT = "{\"SENSITIVE_FIELDS\": [\"obj['imageData']\"], \"success\": true,"
            + " \"error\": \"\", \"imageData\": \"iVBORw0KGgo" + OUT + "\"}";
    private static final String HOST_FILES = "{\"SENSITIVE_FIELDS\": [\"obj['hostFiles']\"], \"success\": true,"
            + " \"error\": \"\", \"hostFiles\": [{\"path\": \"/etc/hosts\", \"contentBase64\": \"" + OUT + "\"}]}";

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

    // the lines LogSafeGson logs while run runs
    private static List<String> logSafeGsonLines(Runnable run) {
        List<String> lines = new ArrayList<>();
        String name = LogSafeGson.class.getName();
        org.apache.logging.log4j.core.Logger logger =
                (org.apache.logging.log4j.core.Logger) org.apache.logging.log4j.LogManager.getLogger(name);
        org.apache.logging.log4j.Level level = logger.getLevel();
        org.apache.logging.log4j.core.Appender appender = new org.apache.logging.log4j.core.appender.AbstractAppender(
                "test-" + name, null, null, true, org.apache.logging.log4j.core.config.Property.EMPTY_ARRAY) {
            @Override
            public void append(org.apache.logging.log4j.core.LogEvent event) {
                lines.add(event.getMessage().getFormattedMessage());
            }
        };
        appender.start();
        logger.addAppender(appender);
        org.apache.logging.log4j.core.config.Configurator.setLevel(name, org.apache.logging.log4j.Level.INFO);
        try {
            run.run();
        } finally {
            logger.removeAppender(appender);
            org.apache.logging.log4j.core.config.Configurator.setLevel(name, level);
        }
        return lines;
    }

    private static JsonObject before(MessageReply reply, JsonObject printed) {
        Object response = reply instanceof KVMHostAsyncHttpCallReply
                ? ((KVMHostAsyncHttpCallReply) reply).getResponse() : ((KVMHostSyncHttpCallReply) reply).getResponse();
        JsonObject before = new JsonObject();
        before.add("response", JsonParser.parseString(JSONObjectUtil.toJsonString(response)));
        JsonParser.parseString(LogSafeGson.toJson(new MessageReply())).getAsJsonObject().entrySet()
                .forEach(e -> before.add(e.getKey(), e.getValue()));
        before.add("id", printed.get("id"));
        before.add("createdTime", printed.get("createdTime"));
        return before;
    }

    @Test
    public void aPlatformReplyInTheAgentsFormPrintsAsBefore() {
        for (String text : new String[]{SCREENSHOT, HOST_FILES}) {
            KVMHostAsyncHttpCallReply async = new KVMHostAsyncHttpCallReply();
            async.setResponse(map(text));
            KVMHostSyncHttpCallReply sync = new KVMHostSyncHttpCallReply();
            sync.setResponse(map(text));
            for (MessageReply reply : new MessageReply[]{async, sync}) {
                List<JsonObject> printed = new ArrayList<>();
                List<String> lines = logSafeGsonLines(() -> printed.add(busDump(reply)));
                assertEquals(Collections.emptyList(), lines);
                assertEquals(before(reply, printed.get(0)).toString(), printed.get(0).toString());
                assertTrue(printed.get(0).toString().contains(OUT));
            }
            assertFalse(KVMHostFactory.hasReplyMark(async.getResponse()));
        }
    }

    @Test
    public void onlyAMarkedReplyIsCopiedForTheMasker() {
        // the masker's test, asked before any copy: no for a reply without the member or in the agent's form
        assertFalse(KVMHostFactory.hasReplyMark(map(UNMARKED)));
        assertFalse(KVMHostFactory.hasReplyMark(map(SCREENSHOT)));
        assertFalse(KVMHostFactory.hasReplyMark(map(HOST_FILES)));
        assertFalse(KVMHostFactory.hasReplyMark("a reply that is not a map"));
        assertFalse(KVMHostFactory.hasReplyMark(null));
        assertTrue(KVMHostFactory.hasReplyMark(map(MARKED)));
        assertTrue(KVMHostFactory.hasReplyMark(map("{\"SENSITIVE_FIELDS\": [\"obj['a']\", \"stdout\"],"
                + " \"stdout\": \"" + OUT + "\"}")));

        // and a marked reply is still masked
        KVMHostAsyncHttpCallReply async = new KVMHostAsyncHttpCallReply();
        async.setResponse(map(MARKED));
        assertMaskedResponse(busDump(async));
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
