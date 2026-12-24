package org.zstack.network.service.virtualrouter;

import com.google.gson.Gson;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParseException;
import com.google.gson.JsonParser;
import com.google.gson.reflect.TypeToken;
import org.apache.commons.codec.digest.DigestUtils;
import org.zstack.core.plugin.RouterPluginSnapshot;
import org.zstack.header.core.ReturnValueCompletion;
import org.zstack.header.errorcode.ErrorCode;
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
        /** The plugin's channel, or null when the delivery does not include the plugin or is not current any more. */
        RouterPluginChannel forInstalledPlugin(String routerUuid, String pluginId);

        /** Whether the plugin is in the delivery, current or not. */
        default boolean includes(String pluginId) {
            return true;
        }
    }

    /** Posts a JSON body to a zvr command of one router and returns zvr's JSON answer. */
    interface Poster {
        String post(String path, String body, String logBody, long timeoutMillis) throws IOException;
    }

    /** Posts like Poster without holding a thread while the router answers. */
    interface AsyncPoster {
        void post(String path, String body, String logBody, long timeoutMillis, ReturnValueCompletion<String> completion);
    }

    /** The router has no such command: a zvr older than the router plugin runtime. */
    static final class NotFound extends IOException {
        NotFound(String message) {
            super(message);
        }
    }

    /** The exception of a failed router call; an HTTP 404 answer is a NotFound. */
    static IOException failure(ErrorCode error) {
        String details = error == null || error.getDetails() == null ? "router call failed" : error.getDetails();
        // the REST facade puts the HTTP status first: "404 Not Found"
        return details.matches("404(\\D[\\s\\S]*)?") ? new NotFound(details) : new IOException(details);
    }

    /**
     * Whether a router command path belongs to the router plugin runtime (/pluginruntime/...) or a plugin's program
     * (/plugin/...): only the platform's router plugin services send those, never a VirtualRouterAsyncHttpCallMsg.
     */
    static boolean reservedPath(String path) {
        if (path == null || path.contains("%") || path.contains("\\") || path.contains("?") || path.contains("#")) {
            return true;
        }
        // the first segment the router's HTTP server resolves the path to
        java.util.Deque<String> segments = new java.util.ArrayDeque<>();
        for (String segment : path.split("/")) {
            if (segment.equals("..")) {
                if (segments.isEmpty()) {
                    return true;
                }
                segments.removeLast();
            } else if (!segment.isEmpty() && !segment.equals(".")) {
                segments.addLast(segment);
            }
        }
        String first = segments.isEmpty() ? "" : segments.getFirst();
        return first.equals("plugin") || first.equals("pluginruntime");
    }

    /** The complete plugin set of one router, as the sender needs it. */
    interface RouterSet {
        /**
         * The revision of the set actually sent: the snapshot's, or the next one when this attempt sends a set that
         * differs from the one already sent at it; always greater than above, the revision a router already holds.
         */
        long revisionFor(Map<String, String> desired, long above);

        Set<String> ids();

        byte[] cut(String id, String architecture) throws IOException;

        /** The plugins of the set this router cannot take, each with its reason. */
        Map<String, String> unsupported(String os, String architecture, int minor);
    }

    static final int MAX_BYTES = 65536;
    // zvr's own bound for a plugin command is 30 seconds
    static final long COMMAND_TIMEOUT = 35_000;
    static final long APPLY_TIMEOUT = 120_000;
    private static final String OPERATION = "[A-Za-z0-9][A-Za-z0-9_-]{0,63}";

    private final String routerUuid;
    private final String pluginId;
    private final Poster poster;
    private final long timeout;

    RouterPluginChannel(String routerUuid, String pluginId, Poster poster) {
        this(routerUuid, pluginId, poster, COMMAND_TIMEOUT);
    }

    private RouterPluginChannel(String routerUuid, String pluginId, Poster poster, long timeout) {
        if (!validId(pluginId) || poster == null) {
            throw new IllegalArgumentException("Invalid plugin id");
        }
        this.routerUuid = routerUuid;
        this.pluginId = pluginId;
        this.poster = poster;
        this.timeout = timeout;
    }

    /** The same channel with a shorter bound, for a caller that must answer within its own. */
    RouterPluginChannel withTimeout(long timeoutMillis) {
        return new RouterPluginChannel(routerUuid, pluginId, poster, Math.min(timeout, timeoutMillis));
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

    /** The path of a plugin's command after checking the operation and its JSON body. */
    static String commandPath(String pluginId, String operation, String json) {
        if (!validId(pluginId) || operation == null || !operation.matches(OPERATION) || json == null
                || json.getBytes(StandardCharsets.UTF_8).length > MAX_BYTES) {
            throw new IllegalArgumentException("Invalid plugin operation or request size");
        }
        try {
            new JsonParser().parse(json);
        } catch (JsonParseException e) {
            throw new IllegalArgumentException("A plugin command takes a JSON body");
        }
        return "/plugin/" + pluginId + "/" + operation;
    }

    /** The program's answer in zvr's reply to a command, "" for none. */
    static String commandAnswer(String reply) {
        JsonElement answer = succeeded(parse(reply)).get("reply");
        return answer == null || answer.isJsonNull() ? "" : answer.toString();
    }

    @Override
    public String apply(String operation, String json) {
        String path = commandPath(pluginId, operation, json);
        try {
            return commandAnswer(poster.post(path, json, json, timeout));
        } catch (IOException e) {
            throw new IllegalStateException("Router plugin channel unavailable", e);
        }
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
            throw new RouterPluginSnapshot.Refused(RouterPluginSnapshot.Delivery.IncompatibleTarget,
                    routerUuid.equals(result.get("routerUuid")) && VirtualRouterConstant.X86_VPC_VYOS_GUEST_OS_TYPE.equals(os));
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
            if (routerUuid == null || !routerUuid.matches("[a-f0-9]{32}") || set.ids().size() > 64) {
                throw new IllegalArgumentException("Invalid router snapshot");
            }
            JsonObject facts;
            try {
                String echo = "{\"routerUuid\":\"" + routerUuid + "\"}";
                facts = succeeded(parse(poster.post("/pluginruntime/echo", echo, echo, COMMAND_TIMEOUT)));
            } catch (NotFound e) {
                // a router still on an older zvr: it gets the runtime at its next reconnect, which asks again
                throw new RouterPluginSnapshot.Refused(RouterPluginSnapshot.Delivery.IncompatibleTarget, true);
            }
            Map<String, String> target = verifyTarget(routerUuid, facts);
            String arch = target.get("architecture");
            // a plugin this router cannot take, or whose cut fails the check, keeps what the router has of it: its
            // installed version, or nothing; the others and the removals still go, and it shows Refused here. Only
            // an uninstall from the catalog removes a plugin. A failure that verifies nothing (no publisher keys)
            // throws before anything is sent.
            Map<String, String> refused = new TreeMap<>(set.unsupported(target.get("guestOsType"), arch,
                    Integer.parseInt(target.get("contract").substring(2))));

            Map<String, byte[]> cuts = new TreeMap<>();
            Map<String, String> desired = new TreeMap<>();
            long total = 0;
            for (String id : set.ids()) {
                if (refused.containsKey(id)) {
                    continue;
                }
                byte[] cut;
                try {
                    cut = set.cut(id, arch);
                } catch (RouterPluginSnapshot.Refused r) {
                    refused.put(id, r.getMessage());
                    continue;
                }
                total += cut.length;
                if (!validId(id) || total > (64L << 20)) {
                    throw new IllegalArgumentException("Invalid router package set");
                }
                cuts.put(id, cut);
                desired.put(id, DigestUtils.sha256Hex(cut));
            }
            Map<String, String> kept = new TreeMap<>();
            if (!refused.isEmpty()) {
                Map<String, Map<String, String>> installed = status(routerUuid);
                for (String id : refused.keySet()) {
                    String sha = installed.containsKey(id) ? installed.get(id).get("sha256") : null;
                    if (sha != null && sha.matches("[a-f0-9]{64}")) {
                        kept.put(id, sha);
                    }
                }
            }
            desired.putAll(kept);
            long revision = set.revisionFor(desired, 0);
            if (revision <= 0) {
                throw new IllegalArgumentException("Invalid router snapshot");
            }
            JsonObject reconcile = offer(routerUuid, revision, desired, lifecycle);
            long held = ahead(reconcile, revision);
            if (held > 0) {
                revision = set.revisionFor(desired, held);
                reconcile = offer(routerUuid, revision, desired, lifecycle);
            }
            succeeded(reconcile);
            List<String> missing = reconcile.has("missing") && reconcile.get("missing").isJsonArray()
                    ? new Gson().<List<String>>fromJson(reconcile.get("missing"), new TypeToken<List<String>>() {}.getType())
                    : Collections.emptyList();
            for (String id : missing) {
                if (kept.containsKey(id)) {
                    continue; // left out, and the router never ran the version it names
                }
                if (!cuts.containsKey(id)) {
                    throw new IllegalStateException("Router asked for a package outside its set");
                }
                Map<String, Object> apply = new LinkedHashMap<>();
                apply.put("routerUuid", routerUuid);
                apply.put("revision", revision);
                apply.put("pluginId", id);
                apply.put("sha256", desired.get(id));
                apply.put("cut", Base64.getEncoder().encodeToString(cuts.get(id)));
                String log = String.format("{\"routerUuid\":\"%s\",\"pluginId\":\"%s\",\"sha256\":\"%s\",\"cut\":\"[%d bytes]\"}",
                        routerUuid, id, desired.get(id), cuts.get(id).length);
                JsonObject reply = parse(poster.post("/pluginruntime/apply", JSONObjectUtil.toJsonString(apply), log, APPLY_TIMEOUT));
                if (reply.has("refused") && reply.get("refused").getAsBoolean()) {
                    refused.put(id, reply.has("error") && !reply.get("error").isJsonNull()
                            ? reply.get("error").getAsString() : RouterPluginSnapshot.Delivery.PackageRefused.reason());
                    continue;
                }
                succeeded(reply);
            }
            Map<String, Map<String, String>> states = new TreeMap<>(status(routerUuid));
            refused.forEach((id, reason) -> leaveOut(states, id,
                    kept.containsKey(id) ? reason + "; the router keeps its installed version" : reason));
            // after a delivery, so at each reconnect and every five minutes, a set of fill-ins goes out once more
            states.values().forEach(state -> state.remove("fillInDigest"));
            return states;
        }

        /** Why a plugin is left out, over what the router reports of it: "runs" is the version from before, if it runs. */
        static void leaveOut(Map<String, Map<String, String>> states, String id, String reason) {
            Map<String, String> state = new TreeMap<>(states.getOrDefault(id, Collections.emptyMap()));
            String installed = state.remove("sha256");
            if (installed != null && !"Refused".equals(state.get("state")) && !"Failed".equals(state.get("state"))) {
                state.put("runs", installed);
            }
            state.put("state", "Refused");
            state.put("reason", reason);
            states.put(id, state);
        }

        private JsonObject offer(String routerUuid, long revision, Map<String, String> desired, boolean lifecycle) throws IOException {
            Map<String, Object> cmd = new LinkedHashMap<>();
            cmd.put("routerUuid", routerUuid);
            cmd.put("revision", revision);
            cmd.put("complete", true);
            cmd.put("desired", desired);
            cmd.put("lifecycle", lifecycle);
            String body = JSONObjectUtil.toJsonString(cmd);
            return parse(poster.post("/pluginruntime/reconcile", body, body, COMMAND_TIMEOUT));
        }

        /**
         * The router's own revision when it refused the set for its number, else 0: it holds this revision with another
         * set, or a later one. So it is after the platform's database was restored to an earlier state, or when a set
         * changed on the way reached the router. Without a higher number the router would refuse every later set too.
         */
        private long ahead(JsonObject answer, long revision) {
            try {
                succeeded(answer);
                return 0;
            } catch (IllegalStateException refused) {
                if (!refused.getMessage().contains("stale router plugin revision")
                        && !refused.getMessage().contains("conflicts with the set the router has")) {
                    return 0;
                }
            }
            try {
                JsonElement held = succeeded(parse(poster.post("/pluginruntime/status", "{}", "{}", COMMAND_TIMEOUT))).get("revision");
                return held == null || held.isJsonNull() || held.getAsLong() < revision ? 0 : held.getAsLong();
            } catch (IOException | IllegalStateException unavailable) {
                return 0;
            }
        }

        @Override
        public Map<String, Map<String, String>> status(String routerUuid) throws IOException {
            return states(succeeded(parse(poster.post("/pluginruntime/status", "{}", "{}", COMMAND_TIMEOUT))));
        }
    }
}
