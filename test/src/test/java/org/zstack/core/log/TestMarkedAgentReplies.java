package org.zstack.core.log;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import featureplugin.KeptStatics;
import org.apache.logging.log4j.Level;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.core.Appender;
import org.apache.logging.log4j.core.LogEvent;
import org.apache.logging.log4j.core.appender.AbstractAppender;
import org.apache.logging.log4j.core.config.Configurator;
import org.apache.logging.log4j.core.config.Property;
import org.junit.ClassRule;
import org.junit.Test;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.zstack.core.log.LogSafeGson;
import org.zstack.core.rest.RESTFacadeImpl;
import org.zstack.header.rest.RESTConstant;
import org.zstack.header.rest.RestHttp;
import org.zstack.utils.gson.JSONObjectUtil;

import javax.servlet.http.HttpServletRequest;
import javax.servlet.http.HttpServletResponse;
import java.io.BufferedReader;
import java.io.StringReader;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Callable;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.Assert.*;

/**
 * An agent's reply naming its masked fields in SENSITIVE_FIELDS: the management node prints those fields masked in
 * every line and kept record of the reply (RESTFacadeImpl rows 1-5 of Task 26), a reply without the member exactly
 * as before, and the reply itself reaches the caller unchanged; the helper never throws.
 */
public class TestMarkedAgentReplies {
    @ClassRule
    public static final KeptStatics LOG_MASKS = new KeptStatics(LogSafeGson.class);

    private static final String URL = "http://127.0.0.1:7070/vm/guesttools/exec";
    private static final String OUT = "made-up-output-4b1f";
    private static final String ERR = "made-up-error-8c2d";
    private static final String NESTED = "made-up-nested-9e3a";

    // a marked reply as the agent sends it (simplejson's separators)
    private static final String MARKED = "{\"success\": true, \"stdout\": \"" + OUT + "\\nsecond line\", \"stderr\": \""
            + ERR + "\", \"result\": {\"password\": \"" + NESTED + "\", \"user\": \"root\"}, \"exitCode\": 3,"
            + " \"SENSITIVE_FIELDS\": [\"stdout\", \"stderr\", \"result.password\"]}";
    // two platform replies as the agent sends them: the @log.sensitive_fields of their constructors writes the member
    // in the agent's own expression form (vm_plugin.py TakeVmConsoleScreenshotRsp, ReadVmHostFileContentResponse)
    static final String SCREENSHOT = "{\"SENSITIVE_FIELDS\": [\"obj['imageData']\"], \"success\": true, \"error\": \"\","
            + " \"imageData\": \"iVBORw0KGgoAAAANSUhEUg" + OUT + "\"}";
    static final String HOST_FILES = "{\"SENSITIVE_FIELDS\": [\"obj['hostFiles']\"], \"success\": true, \"error\": \"\","
            + " \"hostFiles\": [{\"path\": \"/etc/hosts\", \"contentBase64\": \"" + OUT + "\", \"fileFormat\": \"text\"}]}";
    private static final String UNMARKED = "{\"success\": true, \"stdout\": \"" + OUT + "\", \"stderr\": \"\","
            + " \"exitCode\": 0}";

    // the lines logged meanwhile by the facade's and LogSafeGson's loggers, at the level given
    static class Logged {
        final List<String> lines = new ArrayList<>();
        final List<String> warns = new ArrayList<>();
    }

    private static <T> T logged(Level level, Logged logged, Callable<T> run) throws Exception {
        return withLogger(RESTFacadeImpl.class.getName(), level, logged,
                () -> withLogger(LogSafeGson.class.getName(), level, logged, run));
    }

    private static <T> T withLogger(String loggerName, Level atLevel, Logged logged, Callable<T> run) throws Exception {
        org.apache.logging.log4j.core.Logger logger =
                (org.apache.logging.log4j.core.Logger) LogManager.getLogger(loggerName);
        Level level = logger.getLevel();
        Appender appender = new AbstractAppender("test-" + loggerName, null, null, true, Property.EMPTY_ARRAY) {
            @Override
            public void append(LogEvent event) {
                String text = event.getMessage().getFormattedMessage();
                synchronized (logged) {
                    logged.lines.add(text);
                    if (event.getLevel() == Level.WARN) {
                        logged.warns.add(text);
                    }
                }
            }
        };
        appender.start();
        logger.addAppender(appender);
        Configurator.setLevel(loggerName, atLevel);
        try {
            return run.call();
        } finally {
            logger.removeAppender(appender);
            Configurator.setLevel(loggerName, level);
        }
    }

    private static HttpEntity<String> callback(String body, String taskUuid) {
        HttpHeaders headers = new HttpHeaders();
        if (taskUuid != null) {
            headers.set(RESTConstant.TASK_UUID, taskUuid);
        }
        return new HttpEntity<>(body, headers);
    }

    private static JsonObject printedBody(String line) {
        return JsonParser.parseString(line.substring(line.indexOf('{'), line.lastIndexOf('}') + 1)).getAsJsonObject();
    }

    private static void assertMasked(String line) {
        assertFalse(line, line.contains(OUT));
        assertFalse(line, line.contains(ERR));
        assertFalse(line, line.contains(NESTED));
        JsonObject printed = printedBody(line);
        assertEquals("*****", printed.get("stdout").getAsString());
        assertEquals("*****", printed.get("stderr").getAsString());
        assertEquals("*****", printed.getAsJsonObject("result").get("password").getAsString());
        assertEquals("root", printed.getAsJsonObject("result").get("user").getAsString());
        assertEquals(3, printed.get("exitCode").getAsInt());
        assertTrue(printed.get("success").getAsBoolean());
        assertEquals(JsonParser.parseString("[\"stdout\", \"stderr\", \"result.password\"]"),
                printed.get(LogSafeGson.SENSITIVE_FIELDS));
    }

    // what the facade's servlet entry of agent callbacks does with a callback carrying the body
    static class Servlet {
        final RESTFacadeImpl facade = new RESTFacadeImpl();
        final List<Integer> answered = new ArrayList<>();

        void callback(String body, String taskUuid) throws Exception {
            Map<String, String> headers = taskUuid == null ? Collections.emptyMap()
                    : Collections.singletonMap(RESTConstant.TASK_UUID, taskUuid);
            HttpServletRequest req = (HttpServletRequest) Proxy.newProxyInstance(getClass().getClassLoader(),
                    new Class<?>[]{HttpServletRequest.class}, (p, m, args) -> {
                        switch (m.getName()) {
                            case "getHeader":
                                return headers.get((String) args[0]);
                            case "getHeaderNames":
                                return Collections.enumeration(headers.keySet());
                            case "getReader":
                                return new BufferedReader(new StringReader(body));
                            default:
                                return null;
                        }
                    });
            HttpServletResponse rsp = (HttpServletResponse) Proxy.newProxyInstance(getClass().getClassLoader(),
                    new Class<?>[]{HttpServletResponse.class}, (p, m, args) -> {
                        if (m.getName().equals("sendError") || m.getName().equals("setStatus")) {
                            answered.add((Integer) args[0]);
                        }
                        return null;
                    });
            Method notify = RESTFacadeImpl.class.getDeclaredMethod("notifyCallback",
                    HttpServletRequest.class, HttpServletResponse.class);
            notify.setAccessible(true);
            notify.invoke(facade, req, rsp);
        }

        @SuppressWarnings("unchecked")
        Map<String, String> kept() throws Exception {
            Field f = RESTFacadeImpl.class.getDeclaredField("notifiedFailureHttpTasks");
            f.setAccessible(true);
            return (Map<String, String>) f.get(facade);
        }

        // a call waiting for its callback: records the entity it is given
        AtomicReference<HttpEntity<String>> waiting(String taskUuid) throws Exception {
            AtomicReference<HttpEntity<String>> got = new AtomicReference<>();
            Class<?> wrapperClass = Class.forName(RESTFacadeImpl.class.getName() + "$AsyncHttpWrapper");
            Object wrapper = Proxy.newProxyInstance(RESTFacadeImpl.class.getClassLoader(), new Class<?>[]{wrapperClass},
                    (p, m, args) -> {
                        if (m.getName().equals("success")) {
                            got.set((HttpEntity<String>) args[0]);
                        }
                        return null;
                    });
            Field f = RESTFacadeImpl.class.getDeclaredField("wrappers");
            f.setAccessible(true);
            ((Map<String, Object>) f.get(facade)).put(taskUuid, wrapper);
            return got;
        }
    }

    // a facade whose synchronous calls are answered with the body given, without sending anything
    static class AnsweringFacade extends RESTFacadeImpl {
        final String answer;

        AnsweringFacade(String answer) {
            this.answer = answer;
        }

        @Override
        public ResponseEntity<String> syncRawJson(String url, HttpEntity<String> req, HttpMethod method, TimeUnit unit,
                                                  long timeout) {
            return new ResponseEntity<>(answer, HttpStatus.OK);
        }

        @Override
        public <T> ResponseEntity<String> syncRawJson(HttpEntity<String> req, RestHttp<T> http) {
            return new ResponseEntity<>(answer, HttpStatus.OK);
        }

        ResponseEntity<String> syncCall(String url) {
            return syncJson(new RestHttp<>(LinkedHashMap.class).withPath(url));
        }
    }

    // a reply whose JSON nests deeper than the parser's recursion reaches: parsing it fails
    private static String unparsableMarked() {
        return unparsable("[\"stdout\"]");
    }

    private static String unparsable(String member) {
        StringBuilder sb = new StringBuilder("{\"stdout\": \"" + OUT + "\", \"SENSITIVE_FIELDS\": " + member + ", \"deep\": ");
        int depth = 200000;
        for (int i = 0; i < depth; i++) {
            sb.append('[');
        }
        for (int i = 0; i < depth; i++) {
            sb.append(']');
        }
        return sb.append('}').toString();
    }

    // runs on a thread of a small stack, so that the recursion of the parser fails alike on every machine
    private static <T> T onSmallStack(Callable<T> run) throws Exception {
        AtomicReference<Object> result = new AtomicReference<>();
        Thread t = new Thread(null, () -> {
            try {
                result.set(run.call());
            } catch (Throwable e) {
                result.set(e);
            }
        }, "small-stack", 256 * 1024);
        t.start();
        t.join();
        if (result.get() instanceof Throwable) {
            throw new AssertionError("failed on the small stack", (Throwable) result.get());
        }
        @SuppressWarnings("unchecked")
        T r = (T) result.get();
        return r;
    }

    @Test
    public void aMarkedBodyIsMaskedInEachOfTheCallbackLines() throws Exception {
        Logged logged = new Logged();
        logged(Level.TRACE, logged, () -> {
            // row 1: the TRACE line of the callback, with and without the task uuid
            String line = RESTFacadeImpl.asyncReplyTraceLine(URL, callback(MARKED, "task-1"));
            assertTrue(line, line.startsWith("[http response(url: " + URL + ", taskUuid: task-1)] {"));
            assertMasked(line);
            line = RESTFacadeImpl.asyncReplyTraceLine(URL, callback(MARKED, null));
            assertTrue(line, line.startsWith("[http response(url: " + URL + ")] {"));
            assertMasked(line);

            // row 4: the WARN of a reply whose error code fails validation
            line = RESTFacadeImpl.validationFailureLine(MARKED);
            assertTrue(line, line.startsWith("error response that causes validation failure: {"));
            assertMasked(line);
            return null;
        });

        // rows 2 and 3: a callback without a task uuid, and one whose call is gone (the body kept for the signal)
        Servlet servlet = new Servlet();
        logged = new Logged();
        Logged finalLogged = logged;
        logged(Level.INFO, logged, () -> {
            servlet.callback(MARKED, null);
            servlet.callback(MARKED, "task-gone");
            return null;
        });
        assertEquals(2, finalLogged.warns.size());
        assertTrue(finalLogged.warns.get(0), finalLogged.warns.get(0).startsWith(
                "Received a callback request, but no 'taskUuid' found in headers. request body: {"));
        assertMasked(finalLogged.warns.get(0));
        assertTrue(finalLogged.warns.get(1), finalLogged.warns.get(1).startsWith(
                "Received a callback request, but no 'callback found for taskUuid[task-gone]. request body: {"));
        assertMasked(finalLogged.warns.get(1));
        assertMasked(servlet.kept().get("task-gone"));
        assertEquals(java.util.Arrays.asList(400, 404), servlet.answered);
    }

    @Test
    public void aMarkedSyncReplyIsMasked() throws Exception {
        AnsweringFacade facade = new AnsweringFacade(MARKED);
        Logged logged = new Logged();
        Object[] got = logged(Level.TRACE, logged, () -> new Object[]{
                facade.syncJsonPost(URL, "{}", null, LinkedHashMap.class),
                facade.syncJsonPost(URL, "{}", null, Void.class),
                facade.syncCall(URL)
        });

        List<String> responses = new ArrayList<>();
        logged.lines.stream().filter(l -> l.startsWith("[http response(url: " + URL + ")] ")).forEach(responses::add);
        assertEquals(3, responses.size());
        responses.forEach(TestMarkedAgentReplies::assertMasked);
        assertEquals(Collections.emptyList(), logged.warns);

        // the caller reads the values in clear
        LinkedHashMap map = (LinkedHashMap) got[0];
        assertEquals(OUT + "\nsecond line", map.get("stdout"));
        assertEquals(ERR, map.get("stderr"));
        assertEquals(NESTED, ((Map) map.get("result")).get("password"));
        assertNull(got[1]);
        assertSame(MARKED, ((ResponseEntity) got[2]).getBody());
    }

    @Test
    public void anUnmarkedBodyIsReturnedUnparsed() throws Exception {
        assertSame(UNMARKED, LogSafeGson.maskMarkedReply(UNMARKED));
        String notJson = "Traceback (most recent call last): stdout " + OUT;
        assertSame(notJson, LogSafeGson.maskMarkedReply(notJson));
        assertNull(LogSafeGson.maskMarkedReply((String) null));

        // every place prints the same string as before
        Logged logged = new Logged();
        logged(Level.TRACE, logged, () -> {
            assertEquals(String.format("[http response(url: %s, taskUuid: %s)] %s", URL, "task-1", UNMARKED),
                    RESTFacadeImpl.asyncReplyTraceLine(URL, callback(UNMARKED, "task-1")));
            assertEquals(String.format("[http response(url: %s)] %s", URL, UNMARKED),
                    RESTFacadeImpl.asyncReplyTraceLine(URL, callback(UNMARKED, null)));
            assertEquals(String.format("error response that causes validation failure: %s", UNMARKED),
                    RESTFacadeImpl.validationFailureLine(UNMARKED));
            return null;
        });

        Servlet servlet = new Servlet();
        logged(Level.INFO, logged, () -> {
            servlet.callback(UNMARKED, null);
            servlet.callback(UNMARKED, "task-gone");
            return null;
        });
        assertEquals(java.util.Arrays.asList(
                String.format("Received a callback request, but no 'taskUuid' found in headers. request body: %s",
                        UNMARKED),
                String.format("Received a callback request, but no 'callback found for taskUuid[%s]. request body: %s",
                        "task-gone", UNMARKED)), logged.warns);
        assertEquals(UNMARKED, servlet.kept().get("task-gone"));

        AnsweringFacade facade = new AnsweringFacade(UNMARKED);
        Logged sync = new Logged();
        logged(Level.TRACE, sync, () -> {
            facade.syncJsonPost(URL, "{}", null, LinkedHashMap.class);
            facade.syncJsonPost(URL, "{}", null, Void.class);
            return facade.syncCall(URL);
        });
        String before = String.format("[http response(url: %s)] %s", URL, UNMARKED);
        assertEquals(java.util.Arrays.asList(before, before, before),
                sync.lines.stream().filter(l -> l.startsWith("[http response")).collect(
                        java.util.stream.Collectors.toList()));
        assertEquals(Collections.emptyList(), sync.warns);

        // below TRACE no line is built
        Logged quiet = new Logged();
        logged(Level.DEBUG, quiet, () -> {
            assertNull(RESTFacadeImpl.asyncReplyTraceLine(URL, callback(MARKED, "task-1")));
            return null;
        });
        assertEquals(Collections.emptyList(), quiet.lines);
    }

    @Test
    public void aBodyWithTheTextButNoTopLevelKeyIsReturnedAsIs() throws Exception {
        Logged logged = new Logged();
        logged(Level.TRACE, logged, () -> {
            String nested = "{\"stdout\": \"" + OUT + "\", \"inner\": {\"SENSITIVE_FIELDS\": [\"stdout\"]}}";
            assertSame(nested, LogSafeGson.maskMarkedReply(nested));
            String array = "[{\"stdout\": \"" + OUT + "\", \"SENSITIVE_FIELDS\": [\"stdout\"]}]";
            assertSame(array, LogSafeGson.maskMarkedReply(array));
            String text = "Traceback: \"SENSITIVE_FIELDS\" " + OUT;
            assertSame(text, LogSafeGson.maskMarkedReply(text));
            String inValue = "{\"stdout\": \"" + OUT + "\", \"note\": \"\\\"SENSITIVE_FIELDS\\\"\"}";
            assertSame(inValue, LogSafeGson.maskMarkedReply(inValue));
            return null;
        });
        assertEquals(Collections.emptyList(), logged.lines);
    }

    @Test
    public void onlyTruthyValuesAreMasked() throws Exception {
        String body = "{\"n\": null, \"f\": false, \"z\": 0, \"zf\": 0.0, \"e\": \"\", \"ea\": [], \"eo\": {},"
                + " \"text\": \"plain\", \"zero\": \"0\", \"t\": true, \"one\": 1, \"neg\": -0.5, \"a\": [0],"
                + " \"o\": {\"k\": null}, \"space\": \" \", \"deep\": {\"x\": {\"y\": \"" + NESTED + "\"}},"
                + " \"SENSITIVE_FIELDS\": [\"n\", \"f\", \"z\", \"zf\", \"e\", \"ea\", \"eo\", \"missing\","
                + " \"text.below\", \"zero\", \"t\", \"one\", \"neg\", \"a\", \"o\", \"space\", \"deep.x.y\","
                + " \"deep.none.y\"]}";
        Logged logged = new Logged();
        JsonObject printed = logged(Level.INFO, logged,
                () -> JsonParser.parseString(LogSafeGson.maskMarkedReply(body)).getAsJsonObject());
        assertEquals(Collections.emptyList(), logged.lines);

        JsonObject expected = JsonParser.parseString(body).getAsJsonObject();
        for (String masked : new String[]{"zero", "t", "one", "neg", "a", "o", "space"}) {
            expected.addProperty(masked, "*****");
        }
        expected.getAsJsonObject("deep").getAsJsonObject("x").addProperty("y", "*****");
        assertEquals(expected, printed);

        // the same rule on a reply map's JSON, masked in place
        JsonObject reply = JsonParser.parseString(body).getAsJsonObject();
        LogSafeGson.maskMarkedReply(reply);
        assertEquals(expected, reply);

        // a marked reply whose marked values are all empty is printed as it came
        String empty = "{\"stdout\": \"\", \"stderr\": null, \"SENSITIVE_FIELDS\": [\"stdout\", \"stderr\"]}";
        assertSame(empty, LogSafeGson.maskMarkedReply(empty));
    }

    @Test
    public void aMalformedKeyMasksNothingAndWarns() throws Exception {
        String[] members = {"\"stdout\"", "[\"stdout\", 1]", "[\"stdout\", \"a..b\"]", "[\"stdout\", \"a[0]\"]",
                "[\"stdout\", \"1a\"]", "[\"stdout\", null]", "{\"stdout\": true}", "null", "[[\"stdout\"]]"};
        for (String member : members) {
            String body = "{\"stdout\": \"" + OUT + "\", \"SENSITIVE_FIELDS\": " + member + "}";
            Logged logged = new Logged();
            String printed = logged(Level.INFO, logged, () -> LogSafeGson.maskMarkedReply(body));
            assertSame(member, body, printed);
            assertEquals(member, 1, logged.warns.size());
            assertFalse(logged.warns.get(0), logged.warns.get(0).contains(OUT));
            assertTrue(logged.warns.get(0), logged.warns.get(0).contains(LogSafeGson.SENSITIVE_FIELDS));

            JsonObject reply = JsonParser.parseString(body).getAsJsonObject();
            JsonObject copy = reply.deepCopy();
            Logged inPlace = new Logged();
            logged(Level.INFO, inPlace, () -> {
                LogSafeGson.maskMarkedReply(reply);
                return null;
            });
            assertEquals(copy, reply);
            assertEquals(member, 1, inPlace.warns.size());
        }
    }

    @Test
    public void aHelperThatFailsReturnsTheBodyAndWarnsWithoutValue() throws Exception {
        String body = unparsableMarked();
        Logged logged = new Logged();
        String printed = logged(Level.INFO, logged, () -> onSmallStack(() -> LogSafeGson.maskMarkedReply(body)));
        assertSame(body, printed);
        assertEquals(1, logged.warns.size());
        String warn = logged.warns.get(0);
        assertFalse(warn, warn.contains(OUT));
        assertTrue(warn, warn.contains(StackOverflowError.class.getName()));
    }

    @Test
    public void theCallbackStillRunsWhenTheHelperFails() throws Exception {
        String failing = unparsableMarked();
        Logged logged = new Logged();
        String line = logged(Level.TRACE, logged,
                () -> onSmallStack(() -> RESTFacadeImpl.asyncReplyTraceLine(URL, callback(failing, "task-1"))));
        assertEquals(String.format("[http response(url: %s, taskUuid: %s)] %s", URL, "task-1", failing), line);
        assertEquals(1, logged.warns.size());

        // the callback of the waiting call gets the very body, the marked values in clear
        Servlet servlet = new Servlet();
        AtomicReference<HttpEntity<String>> got = servlet.waiting("task-1");
        AtomicReference<HttpEntity<String>> gotMarked = servlet.waiting("task-2");
        logged(Level.TRACE, new Logged(), () -> {
            servlet.callback(failing, "task-1");
            servlet.callback(MARKED, "task-2");
            return null;
        });
        assertEquals(failing, got.get().getBody());
        assertEquals(MARKED, gotMarked.get().getBody());
        assertEquals(java.util.Arrays.asList(200, 200), servlet.answered);
    }

    @Test
    public void aReplyInTheAgentsOwnFormIsNoMark() throws Exception {
        for (String body : new String[]{SCREENSHOT, HOST_FILES}) {
            Logged logged = new Logged();
            logged(Level.TRACE, logged, () -> {
                assertSame(body, LogSafeGson.maskMarkedReply(body));
                assertEquals(String.format("[http response(url: %s, taskUuid: %s)] %s", URL, "task-1", body),
                        RESTFacadeImpl.asyncReplyTraceLine(URL, callback(body, "task-1")));
                assertEquals(String.format("[http response(url: %s)] %s", URL, body),
                        RESTFacadeImpl.asyncReplyTraceLine(URL, callback(body, null)));
                assertEquals(String.format("error response that causes validation failure: %s", body),
                        RESTFacadeImpl.validationFailureLine(body));
                return null;
            });
            assertEquals(Collections.emptyList(), logged.warns);

            Servlet servlet = new Servlet();
            Logged callbacks = new Logged();
            logged(Level.INFO, callbacks, () -> {
                servlet.callback(body, null);
                servlet.callback(body, "task-gone");
                return null;
            });
            assertEquals(java.util.Arrays.asList(
                    String.format("Received a callback request, but no 'taskUuid' found in headers. request body: %s",
                            body),
                    String.format("Received a callback request, but no 'callback found for taskUuid[%s]. request body: %s",
                            "task-gone", body)), callbacks.warns);
            assertEquals(body, servlet.kept().get("task-gone"));

            AnsweringFacade facade = new AnsweringFacade(body);
            Logged sync = new Logged();
            logged(Level.TRACE, sync, () -> {
                facade.syncJsonPost(URL, "{}", null, LinkedHashMap.class);
                facade.syncJsonPost(URL, "{}", null, Void.class);
                return facade.syncCall(URL);
            });
            String before = String.format("[http response(url: %s)] %s", URL, body);
            assertEquals(java.util.Arrays.asList(before, before, before),
                    sync.lines.stream().filter(l -> l.startsWith("[http response")).collect(
                            java.util.stream.Collectors.toList()));
            assertEquals(Collections.emptyList(), sync.warns);

            // the reply's JSON form, as a bus masker gets it
            JsonObject reply = JsonParser.parseString(body).getAsJsonObject();
            JsonObject copy = reply.deepCopy();
            Logged inPlace = new Logged();
            logged(Level.INFO, inPlace, () -> {
                LogSafeGson.maskMarkedReply(reply);
                return null;
            });
            assertEquals(copy, reply);
            assertEquals(Collections.emptyList(), inPlace.lines);
            assertFalse(LogSafeGson.isReplyMark(JSONObjectUtil.toObject(body, LinkedHashMap.class)
                    .get(LogSafeGson.SENSITIVE_FIELDS)));
        }
    }

    @Test
    public void aMemberInTheAgentsFormIsDecidedOnTheText() throws Exception {
        // not parsed: a body the parser fails on (as aHelperThatFails... shows) comes back without a WARN
        String deep = unparsable("[\"obj['imageData']\", \"obj['result']['password']\"]");
        Logged logged = new Logged();
        String printed = logged(Level.INFO, logged, () -> onSmallStack(() -> LogSafeGson.maskMarkedReply(deep)));
        assertSame(deep, printed);
        assertEquals(Collections.emptyList(), logged.lines);

        // the member's name a second time deeper inside: the text decides nothing, the parsed top level does
        String agentTop = "{\"SENSITIVE_FIELDS\": [\"obj['imageData']\"], \"imageData\": \"" + OUT + "\","
                + " \"inner\": {\"SENSITIVE_FIELDS\": [\"x\"], \"x\": \"" + NESTED + "\"}}";
        String pathsTop = "{\"stdout\": \"" + OUT + "\", \"inner\": {\"SENSITIVE_FIELDS\": [\"obj['x']\"]},"
                + " \"SENSITIVE_FIELDS\": [\"stdout\"]}";
        // a mixed member, which the agent never sends: its paths are masked, its expressions skipped quietly
        String mixed = "{\"SENSITIVE_FIELDS\": [\"obj['imageData']\", \"stdout\"], \"imageData\": \"img\","
                + " \"stdout\": \"" + OUT + "\"}";
        Logged parsed = new Logged();
        logged(Level.INFO, parsed, () -> {
            assertSame(agentTop, LogSafeGson.maskMarkedReply(agentTop));
            JsonObject masked = JsonParser.parseString(LogSafeGson.maskMarkedReply(pathsTop)).getAsJsonObject();
            assertEquals("*****", masked.get("stdout").getAsString());
            masked = JsonParser.parseString(LogSafeGson.maskMarkedReply(mixed)).getAsJsonObject();
            assertEquals("*****", masked.get("stdout").getAsString());
            assertEquals("img", masked.get("imageData").getAsString());
            return null;
        });
        assertEquals(Collections.emptyList(), parsed.lines);

        assertFalse(LogSafeGson.isReplyMark(null));
        assertFalse(LogSafeGson.isReplyMark(java.util.Arrays.asList("obj['a']", "obj['b']['c']")));
        assertTrue(LogSafeGson.isReplyMark(java.util.Arrays.asList("stdout")));
        assertTrue(LogSafeGson.isReplyMark(java.util.Arrays.asList("obj['a']", "stdout")));
        assertTrue(LogSafeGson.isReplyMark("stdout"));
    }

    public static class ProbeTestedReply extends org.zstack.header.message.MessageReply {
        String value;
        boolean marked;
    }

    public static class ProbeUntestedReply extends org.zstack.header.message.MessageReply {
        String value;
    }

    @Test
    public void aMaskerWhoseTestSaysNoIsNotRun() {
        List<Object> asked = new ArrayList<>();
        java.util.concurrent.atomic.AtomicInteger ran = new java.util.concurrent.atomic.AtomicInteger();
        LogSafeGson.addMessageMasker(ProbeTestedReply.class, r -> {
            asked.add(r);
            return r.marked;
        }, json -> {
            ran.incrementAndGet();
            json.addProperty("value", "*****");
        });

        ProbeTestedReply plain = new ProbeTestedReply();
        plain.value = OUT;
        JsonObject printed = LogSafeGson.toJsonElement(plain).getAsJsonObject();
        assertEquals(OUT, printed.get("value").getAsString());
        assertEquals(1, asked.size());
        assertSame(plain, asked.get(0));
        assertEquals(0, ran.get());

        ProbeTestedReply marked = new ProbeTestedReply();
        marked.value = OUT;
        marked.marked = true;
        printed = LogSafeGson.toJsonElement(marked).getAsJsonObject();
        assertEquals("*****", printed.get("value").getAsString());
        assertEquals(1, ran.get());
        assertEquals(OUT, marked.value);
    }

    @Test
    public void anEntryWithoutATestStillCopiesAndMasks() {
        java.util.concurrent.atomic.AtomicInteger ran = new java.util.concurrent.atomic.AtomicInteger();
        LogSafeGson.addMessageMasker(ProbeUntestedReply.class, json -> {
            ran.incrementAndGet();
            json.addProperty("value", "*****");
        });
        ProbeUntestedReply reply = new ProbeUntestedReply();
        reply.value = OUT;
        assertEquals("*****", LogSafeGson.toJsonElement(reply).getAsJsonObject().get("value").getAsString());
        assertEquals("*****", LogSafeGson.toJsonElement(reply).getAsJsonObject().get("value").getAsString());
        assertEquals(2, ran.get());
        assertEquals(OUT, reply.value);
    }
}
