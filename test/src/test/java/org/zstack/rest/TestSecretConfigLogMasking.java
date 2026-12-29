package org.zstack.rest;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import featureplugin.KeptStatics;
import org.junit.After;
import org.junit.BeforeClass;
import org.junit.ClassRule;
import org.junit.Test;
import org.zstack.core.cloudbus.CloudBusGson;
import org.zstack.core.config.APIUpdateGlobalConfigMsg;
import org.zstack.core.config.GlobalConfig;
import org.zstack.core.log.LogSafeGson;
import org.zstack.header.message.APIMessage;
import org.zstack.resourceconfig.APIUpdateResourceConfigMsg;
import org.zstack.resourceconfig.APIUpdateResourceConfigsMsg;
import org.zstack.resourceconfig.ResourceConfigFacadeImpl;

import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertSame;
import static org.junit.Assert.assertTrue;

/**
 * 25c: a secret setting's value is printed {@code *****} in the logs of the three update APIs — the REST request log's
 * body (L1), the bus/WARN/request-store dumps of the three update messages (L2, the request store following the log),
 * through Task 2's masker lists. An ordinary setting's body is logged byte-for-byte as before. The maskers are
 * registered once from {@link ResourceConfigFacadeImpl#registerSecretLogMaskers}, here with a test registry of secret
 * identities in place of the config registry.
 */
public class TestSecretConfigLogMasking {
    @ClassRule
    public static final KeptStatics LOG_MASKS = new KeptStatics(LogSafeGson.class);

    // made-up values, no real secret
    private static final String SECRET = "made-up-secret-9b2";
    private static final String PLAIN = "made-up-plain-4a7";

    // the identities a test marks secret; the production predicate reads the config registry instead
    private static final Set<String> SECRETS = ConcurrentHashMap.newKeySet();

    @BeforeClass
    public static void register() throws Exception {
        // a started platform has these maskers already, with the settings it knows
        LOG_MASKS.clear("messageMaskers");
        // registered once, as the facade's start does; the predicate reads the test registry at mask time
        ResourceConfigFacadeImpl.registerSecretLogMaskers((category, name) ->
                SECRETS.contains(GlobalConfig.produceIdentity(category, name)));
    }

    @After
    public void tearDown() {
        SECRETS.clear();
    }

    private static void markSecret(String category, String name) {
        SECRETS.add(GlobalConfig.produceIdentity(category, name));
    }

    // the message as the bus log prints it: {"<class name>": {...}}
    private static JsonObject busLog(APIMessage msg) {
        JsonObject printed = JsonParser.parseString(CloudBusGson.toLogSafeJson(msg)).getAsJsonObject();
        return printed.getAsJsonObject(msg.getClass().getName());
    }

    private static String value(JsonObject json) {
        return json.get("value").getAsString();
    }

    // ---- L1: the request log's body ----

    @Test
    public void theRequestLogMasksTheValueOfASecretSettingInEachOfTheThreeApis() {
        markSecret("probe", "secret");

        // the single global update: the value under the action name, category and name from the path
        Map<String, String> globalPath = new HashMap<>();
        globalPath.put("category", "probe");
        globalPath.put("name", "secret");
        String globalBody = "{\"updateGlobalConfig\":{\"value\":\"" + SECRET + "\"}}";
        JsonObject global = request(APIUpdateGlobalConfigMsg.class, "updateGlobalConfig", globalPath, globalBody);
        assertEquals(GlobalConfig.SECRET_MARK, value(global.getAsJsonObject("updateGlobalConfig")));

        // the single resource update: the value under the action name, category/name/resourceUuid from the path
        Map<String, String> resourcePath = new HashMap<>();
        resourcePath.put("category", "probe");
        resourcePath.put("name", "secret");
        resourcePath.put("resourceUuid", "res1");
        String resourceBody = "{\"updateResourceConfig\":{\"value\":\"" + SECRET + "\"}}";
        JsonObject resource = request(APIUpdateResourceConfigMsg.class, "updateResourceConfig", resourcePath,
                resourceBody);
        assertEquals(GlobalConfig.SECRET_MARK, value(resource.getAsJsonObject("updateResourceConfig")));

        // the batch update: each item masked by its own category and name, the ordinary item left as given
        Map<String, String> batchPath = Collections.singletonMap("resourceUuid", "res1");
        String batchBody = "{\"params\":{\"resourceConfigs\":["
                + "{\"category\":\"probe\",\"name\":\"secret\",\"value\":\"" + SECRET + "\"},"
                + "{\"category\":\"probe\",\"name\":\"plain\",\"value\":\"" + PLAIN + "\"}]}}";
        JsonObject batch = request(APIUpdateResourceConfigsMsg.class, "params", batchPath, batchBody);
        JsonArray items = batch.getAsJsonObject("params").getAsJsonArray("resourceConfigs");
        assertEquals(GlobalConfig.SECRET_MARK, value(items.get(0).getAsJsonObject()));
        assertEquals(PLAIN, value(items.get(1).getAsJsonObject()));

        // no clear secret is left in any of the three printed bodies
        assertFalse(global.toString(), global.toString().contains(SECRET));
        assertFalse(resource.toString(), resource.toString().contains(SECRET));
        assertFalse(batch.toString(), batch.toString().contains(SECRET));
    }

    @Test
    public void anOrdinarySettingsBodyIsLoggedAsBefore() {
        // nothing marked secret: each body is returned as the very text given, byte for byte
        String globalBody = "{\"updateGlobalConfig\":{\"value\":\"" + PLAIN + "\"}}";
        Map<String, String> globalPath = new HashMap<>();
        globalPath.put("category", "probe");
        globalPath.put("name", "plain");
        assertSame(globalBody, LogSafeGson.maskRequestBody(APIUpdateGlobalConfigMsg.class, "updateGlobalConfig",
                globalPath, globalBody));

        String batchBody = "{\"params\":{\"resourceConfigs\":["
                + "{\"category\":\"probe\",\"name\":\"plain\",\"value\":\"" + PLAIN + "\"}]}}";
        assertSame(batchBody, LogSafeGson.maskRequestBody(APIUpdateResourceConfigsMsg.class, "params",
                Collections.singletonMap("resourceUuid", "res1"), batchBody));
    }

    private static JsonObject request(Class<?> apiClass, String parameterName, Map<String, String> pathFields,
                                      String body) {
        return JsonParser.parseString(LogSafeGson.maskRequestBody(apiClass, parameterName, pathFields, body))
                .getAsJsonObject();
    }

    // ---- L2: the bus log of the three messages, and the request store that follows it ----

    @Test
    public void theBusLogMasksTheValueInEachOfTheThreeMessages() {
        markSecret("probe", "secret");

        APIUpdateGlobalConfigMsg global = new APIUpdateGlobalConfigMsg();
        global.setCategory("probe");
        global.setName("secret");
        global.setValue(SECRET);
        assertEquals(GlobalConfig.SECRET_MARK, value(busLog(global)));
        assertEquals(SECRET, global.getValue());   // the message itself is not changed

        APIUpdateResourceConfigMsg resource = new APIUpdateResourceConfigMsg();
        resource.setCategory("probe");
        resource.setName("secret");
        resource.setResourceUuid("res1");
        resource.setValue(SECRET);
        assertEquals(GlobalConfig.SECRET_MARK, value(busLog(resource)));

        APIUpdateResourceConfigsMsg batch = new APIUpdateResourceConfigsMsg();
        batch.setResourceUuid("res1");
        batch.setResourceConfigs(Arrays.asList(ao("probe", "secret", SECRET), ao("probe", "plain", PLAIN)));
        JsonArray items = busLog(batch).getAsJsonArray("resourceConfigs");
        assertEquals(GlobalConfig.SECRET_MARK, value(items.get(0).getAsJsonObject()));
        assertEquals(PLAIN, value(items.get(1).getAsJsonObject()));   // the ordinary item keeps its real value

        // an ordinary global setting's message is printed as given
        SECRETS.clear();
        APIUpdateGlobalConfigMsg ordinary = new APIUpdateGlobalConfigMsg();
        ordinary.setCategory("probe");
        ordinary.setName("plain");
        ordinary.setValue(PLAIN);
        assertEquals(PLAIN, value(busLog(ordinary)));
    }

    @Test
    public void theStoredRequestHoldsTheMark() {
        markSecret("probe", "secret");

        APIUpdateGlobalConfigMsg msg = new APIUpdateGlobalConfigMsg();
        msg.setCategory("probe");
        msg.setName("secret");
        msg.setValue(SECRET);

        RequestData d = new RequestData();
        d.apiMessage = msg;
        String json = d.toJson();

        assertFalse(json, json.contains(SECRET));
        APIUpdateGlobalConfigMsg back = (APIUpdateGlobalConfigMsg) RequestData.fromJson(json).apiMessage;
        assertEquals("probe", back.getCategory());
        assertEquals(GlobalConfig.SECRET_MARK, back.getValue());   // the store keeps the log's mark
        assertEquals(SECRET, msg.getValue());                      // the message as sent is not changed
    }

    private static APIUpdateResourceConfigsMsg.ResourceConfigAO ao(String category, String name, String value) {
        APIUpdateResourceConfigsMsg.ResourceConfigAO ao = new APIUpdateResourceConfigsMsg.ResourceConfigAO();
        ao.setCategory(category);
        ao.setName(name);
        ao.setValue(value);
        return ao;
    }
}
