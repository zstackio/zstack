package org.zstack.rest;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonNull;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import org.zstack.core.log.LogSafeGson;
import org.zstack.header.exception.CloudRuntimeException;
import org.zstack.header.message.APIMessage;
import org.zstack.utils.Utils;
import org.zstack.utils.gson.JSONObjectUtil;
import org.zstack.utils.logging.CLogger;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * Created by xing5 on 2017/1/2.
 */
public class RequestData {
    private static final CLogger logger = Utils.getLogger(RequestData.class);

    String webHook;
    APIMessage apiMessage;
    RestServer.RequestInfo requestInfo;
    private String apiClassName;

    static RequestData fromJson(String jsonstr) {
        Map m = JSONObjectUtil.toObject(jsonstr, LinkedHashMap.class);

        RequestData d = new RequestData();
        d.webHook = (String) m.get("webHook");
        d.apiClassName = (String) m.get("apiClassName");
        d.requestInfo = JSONObjectUtil.rehashObject(m.get("requestInfo"), RestServer.RequestInfo.class);

        if (d.apiClassName != null) {
            try {
                Class<? extends APIMessage> clz = (Class<? extends APIMessage>) org.zstack.utils.FeaturePluginClasses.forName(d.apiClassName);
                d.apiMessage = JSONObjectUtil.rehashObject(m.get("apiMessage"), clz);
            } catch (Exception e) {
                throw new CloudRuntimeException(e);
            }
        }

        return d;
    }

    /**
     * The request as the store keeps it: a value the platform's log masks (@NoLogging, see LogSafeGson) is kept as the
     * log shows it where it is a text, and not at all otherwise, so that the stored request still rebuilds.
     */
    String toJson() {
        if (apiMessage != null) {
            apiClassName = apiMessage.getClass().getName();
        }

        String json = RequestDataJSONObjectUtil.toJsonString(this);
        if (apiMessage == null) {
            return json;
        }

        try {
            JsonObject stored = JsonParser.parseString(json).getAsJsonObject();
            JsonElement plain = stored.get("apiMessage");
            JsonElement kept = withoutMaskedValues(plain, LogSafeGson.toJsonElement(apiMessage));
            if (kept == plain) {
                return json;
            }

            stored.add("apiMessage", kept);
            String masked = RequestDataJSONObjectUtil.toJsonString(stored);
            fromJson(masked);
            return masked;
        } catch (Exception e) {
            // a request that would not rebuild would break the completion of its API call
            logger.warn(String.format("cannot leave the masked values out of the stored request of %s[uuid:%s]: %s",
                    apiClassName, apiMessage.getId(), e.getClass().getName()));
            return json;
        }
    }

    /**
     * @return plain itself where the log changes nothing; else a copy where each value the log masks is the log's text
     * if the value is a text, and is left out (null) if not
     */
    private static JsonElement withoutMaskedValues(JsonElement plain, JsonElement masked) {
        if (plain == null || masked == null || plain.equals(masked)) {
            return plain;
        }

        if (plain.isJsonObject() && masked.isJsonObject()) {
            JsonObject ret = null;
            for (Map.Entry<String, JsonElement> e : plain.getAsJsonObject().entrySet()) {
                JsonElement v = withoutMaskedValues(e.getValue(), masked.getAsJsonObject().get(e.getKey()));
                if (v != e.getValue()) {
                    ret = ret == null ? plain.getAsJsonObject().deepCopy() : ret;
                    if (v.isJsonNull()) {
                        ret.remove(e.getKey());
                    } else {
                        ret.add(e.getKey(), v);
                    }
                }
            }
            return ret == null ? plain : ret;
        }

        if (plain.isJsonArray() && masked.isJsonArray()) {
            JsonArray p = plain.getAsJsonArray();
            JsonArray m = masked.getAsJsonArray();
            if (p.size() != m.size()) {
                return JsonNull.INSTANCE;
            }
            JsonArray ret = null;
            for (int i = 0; i < p.size(); i++) {
                JsonElement v = withoutMaskedValues(p.get(i), m.get(i));
                if (v != p.get(i)) {
                    ret = ret == null ? p.deepCopy() : ret;
                    ret.set(i, v);
                }
            }
            return ret == null ? plain : ret;
        }

        // the log writes a masked value as a text
        if (masked.isJsonPrimitive() && masked.getAsJsonPrimitive().isString()) {
            return plain.isJsonPrimitive() && plain.getAsJsonPrimitive().isString() ? masked : JsonNull.INSTANCE;
        }

        // a text the log shows otherwise (as the object it holds, @NoLogging classNameField): masked there, not kept
        if (plain.isJsonPrimitive() && plain.getAsJsonPrimitive().isString()) {
            return JsonNull.INSTANCE;
        }

        // a difference of form only (the log's Gson writes maps with complex keys as arrays)
        return plain;
    }
}
