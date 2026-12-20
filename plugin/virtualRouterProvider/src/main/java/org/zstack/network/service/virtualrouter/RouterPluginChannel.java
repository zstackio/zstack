package org.zstack.network.service.virtualrouter;

import com.google.gson.Gson;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParseException;
import com.google.gson.JsonParser;
import com.google.gson.reflect.TypeToken;
import org.apache.commons.codec.digest.DigestUtils;
import org.zstack.core.plugin.RouterPluginSnapshot;
import org.zstack.utils.gson.JSONObjectUtil;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.Base64;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.function.BiFunction;

/**
 * A plugin's commands to its program on one router, over the native router command channel (channel A). The
 * management node supplies the router and the plugin id; a plugin chooses neither. The router checks every package
 * signature itself.
 */
final class RouterPluginChannel implements BiFunction<String, String, String> {
    interface Provider {
        RouterPluginChannel forInstalledPlugin(String routerUuid, String pluginId);
    }

    /** Posts a JSON body to a zvr command of one router and returns zvr's JSON answer. */
    interface Poster {
        String post(String path, String body, String logBody, long timeoutMillis) throws IOException;
    }

    /** The complete plugin set of one router, as the sender needs it. */
    interface RouterSet {
        long revision();

        Set<String> ids();

        byte[] cut(String id, String architecture) throws IOException;

        void requireSupport(String os, String architecture, int minor);
    }

    static final int MAX_BYTES = 65536;
    // zvr's own bound for a plugin command is 30 seconds
    static final long COMMAND_TIMEOUT = 35_000;
    static final long APPLY_TIMEOUT = 120_000;
    private static final String OPERATION = "[A-Za-z0-9][A-Za-z0-9_-]{0,63}";

    private final String routerUuid;
    private final String pluginId;
    private final Poster poster;

    RouterPluginChannel(String routerUuid, String pluginId, Poster poster) {
        if (!validId(pluginId) || poster == null) {
            throw new IllegalArgumentException("Invalid plugin id");
        }
        this.routerUuid = routerUuid;
        this.pluginId = pluginId;
        this.poster = poster;
    }

    static boolean validId(String id) {
        return id != null && id.matches("[A-Za-z0-9][A-Za-z0-9._-]{0,63}");
    }

    private static JsonObject parse(String reply) {
        try {
            return new JsonParser().parse(reply).getAsJsonObject();
        } catch (JsonParseException | IllegalStateException e) {
            throw new IllegalStateException("Invalid router answer");
        }
    }

    private static JsonObject succeeded(JsonObject reply) {
        if (!reply.has("success") || !reply.get("success").getAsBoolean()) {
            String error = reply.has("error") && !reply.get("error").isJsonNull() ? reply.get("error").getAsString() : "";
            throw new IllegalStateException("Router refused the command: " + error);
        }
        return reply;
    }

    @Override
    public String apply(String operation, String json) {
        if (operation == null || !operation.matches(OPERATION) || json == null
                || json.getBytes(StandardCharsets.UTF_8).length > MAX_BYTES) {
            throw new IllegalArgumentException("Invalid plugin operation or request size");
        }
        try {
            new JsonParser().parse(json);
        } catch (JsonParseException e) {
            throw new IllegalArgumentException("A plugin command takes a JSON body");
        }
        JsonObject reply;
        try {
            reply = succeeded(parse(poster.post("/plugin/" + pluginId + "/" + operation, json, json, COMMAND_TIMEOUT)));
        } catch (IOException e) {
            throw new IllegalStateException("Router plugin channel unavailable", e);
        }
        JsonElement answer = reply.get("reply");
        return answer == null || answer.isJsonNull() ? "" : answer.toString();
    }

    static Map<String, String> verifyTarget(String routerUuid, JsonObject facts) {
        Map<String, String> result = new TreeMap<>();
        for (String field : new String[]{"routerUuid", "guestOsType", "architecture", "contract"}) {
            JsonElement value = facts.get(field);
            result.put(field, value == null || !value.isJsonPrimitive() ? "" : value.getAsString());
        }
        String os = result.get("guestOsType");
        String arch = result.get("architecture");
        if (!routerUuid.equals(result.get("routerUuid"))
                || !result.get("contract").matches("1[.]([7-9]|[1-9][0-9]{1,8})")
                || !(VirtualRouterConstant.X86_VPC_EULER_GUEST_OS_TYPE.equals(os)
                || VirtualRouterConstant.ARM_VPC_VYOS_GUEST_OS_TYPE.equals(os))
                || !("x86_64".equals(arch) || "aarch64".equals(arch) || "loongarch64".equals(arch))) {
            throw new RouterPluginSnapshot.Refused(RouterPluginSnapshot.Delivery.IncompatibleTarget);
        }
        return result;
    }

    private static Map<String, Map<String, String>> states(JsonObject reply) {
        if (!reply.has("states") || !reply.get("states").isJsonObject()) {
            return Collections.emptyMap();
        }
        Map<String, Map<String, String>> states = new Gson().fromJson(reply.get("states"),
                new TypeToken<Map<String, Map<String, String>>>() {}.getType());
        return states == null ? Collections.emptyMap() : states;
    }

    /** Delivers a router's complete plugin set: the set first, then each package the router lacks. */
    static final class Sender implements RouterPluginDeployment.Sender {
        private final Poster poster;

        Sender(Poster poster) {
            this.poster = poster;
        }

        @Override
        public Map<String, Map<String, String>> reconcile(String routerUuid, RouterSet set, boolean lifecycle) throws IOException {
            if (routerUuid == null || !routerUuid.matches("[a-f0-9]{32}") || set.revision() <= 0 || set.ids().size() > 64) {
                throw new IllegalArgumentException("Invalid router snapshot");
            }
            JsonObject facts;
            try {
                String echo = "{\"routerUuid\":\"" + routerUuid + "\"}";
                facts = succeeded(parse(poster.post("/pluginruntime/echo", echo, echo, COMMAND_TIMEOUT)));
            } catch (IOException e) {
                if (String.valueOf(e.getMessage()).contains("404")) {
                    // a router still on an older zvr: it gets the runtime at its next reconnect
                    throw new RouterPluginSnapshot.Refused(RouterPluginSnapshot.Delivery.IncompatibleTarget);
                }
                throw e;
            }
            Map<String, String> target = verifyTarget(routerUuid, facts);
            String arch = target.get("architecture");
            set.requireSupport(target.get("guestOsType"), arch, Integer.parseInt(target.get("contract").substring(2)));

            Map<String, byte[]> cuts = new TreeMap<>();
            Map<String, String> desired = new TreeMap<>();
            long total = 0;
            for (String id : set.ids()) {
                byte[] cut = set.cut(id, arch);
                total += cut.length;
                if (!validId(id) || total > (64L << 20)) {
                    throw new IllegalArgumentException("Invalid router package set");
                }
                cuts.put(id, cut);
                desired.put(id, DigestUtils.sha256Hex(cut));
            }
            Map<String, Object> cmd = new LinkedHashMap<>();
            cmd.put("routerUuid", routerUuid);
            cmd.put("revision", set.revision());
            cmd.put("complete", true);
            cmd.put("desired", desired);
            cmd.put("lifecycle", lifecycle);
            String body = JSONObjectUtil.toJsonString(cmd);
            JsonObject reconcile = succeeded(parse(poster.post("/pluginruntime/reconcile", body, body, COMMAND_TIMEOUT)));
            List<String> missing = reconcile.has("missing") && reconcile.get("missing").isJsonArray()
                    ? new Gson().<List<String>>fromJson(reconcile.get("missing"), new TypeToken<List<String>>() {}.getType())
                    : Collections.emptyList();
            for (String id : missing) {
                if (!cuts.containsKey(id)) {
                    throw new IllegalStateException("Router asked for a package outside its set");
                }
                Map<String, Object> apply = new LinkedHashMap<>();
                apply.put("routerUuid", routerUuid);
                apply.put("revision", set.revision());
                apply.put("pluginId", id);
                apply.put("sha256", desired.get(id));
                apply.put("cut", Base64.getEncoder().encodeToString(cuts.get(id)));
                String log = String.format("{\"routerUuid\":\"%s\",\"pluginId\":\"%s\",\"sha256\":\"%s\",\"cut\":\"[%d bytes]\"}",
                        routerUuid, id, desired.get(id), cuts.get(id).length);
                JsonObject reply = parse(poster.post("/pluginruntime/apply", JSONObjectUtil.toJsonString(apply), log, APPLY_TIMEOUT));
                if (reply.has("refused") && reply.get("refused").getAsBoolean()) {
                    throw new RouterPluginSnapshot.Refused(RouterPluginSnapshot.Delivery.PackageRefused);
                }
                succeeded(reply);
            }
            return status(routerUuid);
        }

        @Override
        public Map<String, Map<String, String>> status(String routerUuid) throws IOException {
            return states(succeeded(parse(poster.post("/pluginruntime/status", "{}", "{}", COMMAND_TIMEOUT))));
        }
    }
}
