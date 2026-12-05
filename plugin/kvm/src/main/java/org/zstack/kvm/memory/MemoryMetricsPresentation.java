package org.zstack.kvm.memory;

import com.google.gson.Gson;
import com.google.gson.JsonObject;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;
import org.zstack.utils.Utils;
import org.zstack.utils.logging.CLogger;

/** Replace cached Agent savings, never mutate the persisted observation. */
final class MemoryMetricsPresentation {
    private static final CLogger logger = Utils.getLogger(MemoryMetricsPresentation.class);
    /** How long a sample is shown: three of the management node's 30-second observation passes. */
    static final long DISPLAY_TTL_MILLIS = 90_000L;

    private MemoryMetricsPresentation() { }

    static MemoryStateVO withSavings(MemoryStateVO source, Map<String, Object> savings) {
        Gson gson = new Gson();
        MemoryStateVO copy = gson.fromJson(gson.toJson(source), MemoryStateVO.class);
        JsonObject state = new JsonObject();
        if (source.getState() != null) {
            com.google.gson.JsonElement parsed = MemoryObservationRules.readJson(source.getState(),
                    com.google.gson.JsonElement.class, String.format(
                            "Host[%s] memory observation is unreadable; only its savings are used", source.getHostUuid()));
            if (parsed != null && parsed.isJsonObject()) {
                state = parsed.getAsJsonObject();
            } else if (parsed != null) {
                // The savings come from Prometheus and still count; the damaged observation is reported.
                logger.error(String.format("Host[%s] memory observation is not an object; only its savings are used",
                        source.getHostUuid()));
            }
        }
        state.add("savings", gson.toJsonTree(savings == null ? Collections.emptyMap() : savings));
        copy.setState(gson.toJson(state));
        return copy;
    }

    /**
     * The savings sample with presentation metadata. Clients use the server's
     * TTL and elapsed time since this response, not their own clocks.
     */
    static Map<String, Object> metrics(Map<String, Object> savings, long now) {
        Map<String, Object> metrics = savings == null ? new LinkedHashMap<>() : new LinkedHashMap<>(savings);
        if (savings != null) {
            metrics.put("displayTtlMillis", MemoryMetricsPresentation.DISPLAY_TTL_MILLIS);
            metrics.put("presentationTime", now);
        }
        return metrics;
    }

    /** The quality of the metric sample, which may be older than the Host observation. */
    static String quality(Map<String, Object> savings, long now) {
        Object time = savings == null ? null : savings.get("sampleTime");
        Object quality = savings == null ? null : savings.get("quality");
        Long sampled = time instanceof Number ? ((Number) time).longValue() : null;
        return sampled == null || sampled > now + 5000 ? "Unknown"
                : now - sampled >= MemoryMetricsPresentation.DISPLAY_TTL_MILLIS ? "Stale"
                : quality instanceof String ? (String) quality : "Unknown";
    }
}
