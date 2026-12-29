package org.zstack.rest;

import featureplugin.KeptStatics;
import org.junit.After;
import org.junit.Before;
import org.junit.ClassRule;
import org.junit.Test;
import org.zstack.core.log.LogSafeGson;
import org.zstack.header.configuration.NoPython;
import org.zstack.header.log.NoLogging;
import org.zstack.header.message.APIMessage;
import org.zstack.utils.gson.JSONObjectUtil;

import java.io.Serializable;
import java.util.Arrays;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

public class TestRequestDataStore {
    // made-up values, no real secret
    private static final String SECRET = "made-up-secret-7f3a";
    private static final String SECRET_TAG = "probeSecret::" + SECRET;

    public static class Credential implements Serializable {
        public String user;
        @NoLogging
        public String password;
    }

    @NoPython
    public static class APIStringSecretMsg extends APIMessage {
        public String name;
        @NoLogging
        public String password;
    }

    @NoPython
    public static class APIOtherSecretsMsg extends APIMessage {
        public String name;
        @NoLogging
        public List<String> keys;
        @NoLogging
        public Map<String, String> secrets;
        @NoLogging
        public int pin;
        // as in the log: a platform-package object is masked by its own @NoLogging fields
        @NoLogging
        public Credential wholeCredential;
        // not annotated: its own @NoLogging field is masked, the rest of it kept
        public Credential credential;
        public List<Credential> credentials;
    }

    @NoPython
    public static class APITagSecretMsg extends APIMessage {
        public String name;
        @NoLogging(type = NoLogging.Type.Tag)
        public List<String> tags;
    }

    @NoPython
    public static class APIJsonSecretMsg extends APIMessage {
        public String className;
        // a JSON text the log reads as an object of className and masks there
        @NoLogging(behavior = NoLogging.Behavior.Auto, classNameField = "className")
        public String payload;
    }

    @NoPython
    public static class APINoSecretMsg extends APIMessage {
        public String name;
        public List<String> items;
        public Map<String, Integer> counts;
        public Credential owner;
    }

    @ClassRule
    public static final KeptStatics LOG_MASKS = new KeptStatics(LogSafeGson.class);

    @Before
    public void setUp() {
        // as the plugin loader does for a plugin's classes
        LogSafeGson.addClasses(Arrays.asList(Credential.class, APIStringSecretMsg.class, APIOtherSecretsMsg.class,
                APITagSecretMsg.class, APIJsonSecretMsg.class, APINoSecretMsg.class));
        LogSafeGson.registryTagHider(t -> t.startsWith("probeSecret::") ? "probeSecret::*****" : t);
    }

    @After
    public void tearDown() {
        LogSafeGson.registryTagHider(t -> t);
    }

    private static RequestData request(APIMessage msg) {
        RequestData d = new RequestData();
        d.apiMessage = msg;
        d.webHook = "http://127.0.0.1:1/hook";
        return d;
    }

    private static Credential credential(String user) {
        Credential c = new Credential();
        c.user = user;
        c.password = SECRET;
        return c;
    }

    @Test
    public void aSecretStringIsNotStoredAndTheRequestRebuilds() {
        APIStringSecretMsg msg = new APIStringSecretMsg();
        msg.name = "n1";
        msg.password = SECRET;
        msg.setSystemTags(Collections.singletonList("other::tag"));

        String json = request(msg).toJson();
        assertFalse(json, json.contains(SECRET));

        RequestData d = RequestData.fromJson(json);
        assertEquals("http://127.0.0.1:1/hook", d.webHook);
        APIStringSecretMsg back = (APIStringSecretMsg) d.apiMessage;
        assertEquals(msg.getId(), back.getId());
        assertEquals("n1", back.name);
        assertEquals(Collections.singletonList("other::tag"), back.getSystemTags());
        assertFalse(SECRET.equals(back.password));
        // the message as sent is not changed
        assertEquals(SECRET, msg.password);
    }

    @Test
    public void secretsOfOtherTypesAreNotStoredAndTheRequestRebuilds() {
        APIOtherSecretsMsg msg = new APIOtherSecretsMsg();
        msg.name = "n2";
        msg.keys = Arrays.asList(SECRET, SECRET + "-2");
        msg.secrets = new LinkedHashMap<>();
        msg.secrets.put("k", SECRET);
        msg.pin = 7493829;
        msg.wholeCredential = credential("wholeUser-9c1");
        msg.credential = credential("u1");
        msg.credentials = Arrays.asList(credential("u2"), credential("u3"));

        String json = request(msg).toJson();
        assertFalse(json, json.contains(SECRET));
        assertFalse(json, json.contains("7493829"));

        APIOtherSecretsMsg back = (APIOtherSecretsMsg) RequestData.fromJson(json).apiMessage;
        assertEquals("n2", back.name);
        assertEquals(2, back.keys.size());
        assertFalse(back.keys.contains(SECRET));
        assertNull(back.secrets);
        assertEquals(0, back.pin);
        assertEquals("wholeUser-9c1", back.wholeCredential.user);
        assertFalse(SECRET.equals(back.wholeCredential.password));
        assertEquals("u1", back.credential.user);
        assertFalse(SECRET.equals(back.credential.password));
        assertEquals("u2", back.credentials.get(0).user);
        assertEquals("u3", back.credentials.get(1).user);
        assertFalse(SECRET.equals(back.credentials.get(1).password));
    }

    @Test
    public void aSensitiveTagLosesItsValueAndTheOtherTagsAreKept() {
        APITagSecretMsg msg = new APITagSecretMsg();
        msg.name = "n3";
        msg.tags = Arrays.asList("plain::one", SECRET_TAG, "plain::two");

        String json = request(msg).toJson();
        assertFalse(json, json.contains(SECRET));

        APITagSecretMsg back = (APITagSecretMsg) RequestData.fromJson(json).apiMessage;
        assertEquals("n3", back.name);
        assertEquals(Arrays.asList("plain::one", "probeSecret::*****", "plain::two"), back.tags);
    }

    @Test
    public void aSensitiveTagIsMaskedInTheStoredRequest() {
        APINoSecretMsg msg = new APINoSecretMsg();
        msg.name = "n6";
        msg.setSystemTags(Arrays.asList("plain::one", SECRET_TAG));
        msg.setUserTags(Collections.singletonList(SECRET_TAG));

        String json = request(msg).toJson();
        assertFalse(json, json.contains(SECRET));

        APINoSecretMsg back = (APINoSecretMsg) RequestData.fromJson(json).apiMessage;
        assertEquals("n6", back.name);
        assertEquals(Arrays.asList("plain::one", "probeSecret::*****"), back.getSystemTags());
        assertEquals(Collections.singletonList("probeSecret::*****"), back.getUserTags());
        // the message as sent is not changed
        assertEquals(Arrays.asList("plain::one", SECRET_TAG), msg.getSystemTags());
    }

    @Test
    public void aTextTheLogShowsAsAnObjectIsNotStored() {
        APIJsonSecretMsg msg = new APIJsonSecretMsg();
        msg.className = Credential.class.getName();
        msg.payload = JSONObjectUtil.toJsonString(credential("u5"));

        String json = request(msg).toJson();
        assertFalse(json, json.contains(SECRET));

        APIJsonSecretMsg back = (APIJsonSecretMsg) RequestData.fromJson(json).apiMessage;
        assertEquals(Credential.class.getName(), back.className);
        assertNull(back.payload);
    }

    @Test
    public void aRequestWithoutSecretsIsStoredAsBefore() {
        APINoSecretMsg msg = new APINoSecretMsg();
        msg.name = "n4";
        msg.items = Arrays.asList("a", "b");
        msg.counts = Collections.singletonMap("c", 3);
        msg.owner = new Credential();
        msg.owner.user = "u4";

        RequestData d = request(msg);
        String json = d.toJson();
        assertEquals(RequestDataJSONObjectUtil.toJsonString(d), json);
        assertTrue(json, json.contains("\"apiClassName\":\"" + APINoSecretMsg.class.getName() + "\""));
        assertEquals("u4", ((APINoSecretMsg) RequestData.fromJson(json).apiMessage).owner.user);
    }
}
