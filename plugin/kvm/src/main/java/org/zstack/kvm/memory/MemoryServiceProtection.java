package org.zstack.kvm.memory;

import org.zstack.header.physicalserver.ResourceConsumerHandle;
import org.zstack.header.physicalserver.RoleServiceManifest;
import org.zstack.utils.SizeUtils;
import org.zstack.utils.YamlUtils;
import org.zstack.utils.gson.JSONObjectUtil;
import org.zstack.utils.path.PathUtil;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;

/**
 * What a Host's Agent keeps from swap, never reclaims and kills last (FR-34).
 *
 * Every service and slice in the physical server role manifests is protected. memory-protection.yaml
 * gives their values where the default does not fit, and adds the system services that belong to no
 * role: those are protected only, never moved into a role slice. Sent whenever resource isolation is
 * on, whatever the memory optimisation license or configuration.
 */
public class MemoryServiceProtection {
    static final String RULES_PATH = "memory/memory-protection.yaml";
    static final String AGENT_ACTION = "service-protection";
    /** A service restarted into its role slice counts there from the next send. */
    static final long RESEND_MILLIS = TimeUnit.MINUTES.toMillis(10);

    public static class Rule {
        private String value;
        private Double memoryMinRatio;
        private String memoryMinCap;
        private Integer oomScoreAdjust;
        /** VMs inherit the kill order of the service that starts them: leave it as it is. */
        private Boolean keepOomScoreAdjust;
        /** The management node where high availability runs it in root's sessions. */
        private Boolean managementNode;

        public String getValue() { return value; }
        public void setValue(String value) { this.value = value; }
        public Double getMemoryMinRatio() { return memoryMinRatio; }
        public void setMemoryMinRatio(Double memoryMinRatio) { this.memoryMinRatio = memoryMinRatio; }
        public String getMemoryMinCap() { return memoryMinCap; }
        public void setMemoryMinCap(String memoryMinCap) { this.memoryMinCap = memoryMinCap; }
        public Integer getOomScoreAdjust() { return oomScoreAdjust; }
        public void setOomScoreAdjust(Integer oomScoreAdjust) { this.oomScoreAdjust = oomScoreAdjust; }
        public Boolean getKeepOomScoreAdjust() { return keepOomScoreAdjust; }
        public void setKeepOomScoreAdjust(Boolean keepOomScoreAdjust) { this.keepOomScoreAdjust = keepOomScoreAdjust; }
        public Boolean getManagementNode() { return managementNode; }
        public void setManagementNode(Boolean managementNode) { this.managementNode = managementNode; }
    }

    public static class Rules {
        private Rule defaults = new Rule();
        private List<Rule> services = new ArrayList<>();

        public Rule getDefaults() { return defaults; }
        public void setDefaults(Rule defaults) { this.defaults = defaults; }
        public List<Rule> getServices() { return services; }
        public void setServices(List<Rule> services) { this.services = services; }
    }

    static Rules rules() {
        Rules rules = YamlUtils.load(PathUtil.readFileToString(
                PathUtil.findFileOnClassPath(RULES_PATH, true).getAbsolutePath(), StandardCharsets.UTF_8), Rules.class);
        Rule defaults = rules == null ? null : rules.getDefaults();
        if (defaults == null || defaults.getMemoryMinRatio() == null || defaults.getMemoryMinCap() == null) {
            throw new IllegalStateException(String.format("%s must give the default memoryMinRatio and memoryMinCap", RULES_PATH));
        }
        if (rules.getServices() == null) {
            rules.setServices(new ArrayList<>());
        }
        return rules;
    }

    /** One entry per unit: a role manifest's services and slices first, then the services of memory-protection.yaml. */
    static List<Map<String, Object>> entries(Collection<RoleServiceManifest> roles, Rules rules) {
        Map<String, Map<String, Object>> entries = new LinkedHashMap<>();
        for (RoleServiceManifest role : roles) {
            for (RoleServiceManifest.Service service : role.getServices()) {
                if (ResourceConsumerHandle.SYSTEMD_UNIT.equals(service.getHandleType())) {
                    entries.putIfAbsent(service.getValue(), entry(service.getValue(), rules.getDefaults(), null));
                } else if (service.getHandleType() == null && service.getName().endsWith(".slice")) {
                    // A slice another product reports, whose services it controls itself: kept from swap only.
                    Map<String, Object> slice = new LinkedHashMap<>();
                    slice.put("unit", service.getName());
                    slice.put("swapOnly", true);
                    entries.putIfAbsent(service.getName(), slice);
                }
            }
        }
        for (Rule rule : rules.getServices()) {
            entries.put(rule.getValue(), entry(rule.getValue(), rules.getDefaults(), rule));
        }
        return new ArrayList<>(entries.values());
    }

    static final String PROTECTED = "Protected";
    static final String PARTIALLY_PROTECTED = "PartiallyProtected";
    static final String UNSUPPORTED = "Unsupported";
    static final String DISABLED = "Disabled";

    /**
     * What the Host's last report says, for the Host memory state: the outcome, the factor the reserved
     * memory shrank the reservations by, the slices whose own limit cuts their reservation off, the
     * hand-written drop-ins and every unit not protected with its reason. Null when nothing was reported.
     */
    @SuppressWarnings("unchecked")
    static String summary(Object reported) {
        if (!(reported instanceof Map)) {
            return null;
        }
        Map<String, Object> state = (Map<String, Object>) reported;
        Map<String, Object> summary = new LinkedHashMap<>();
        List<Map<String, Object>> unprotected = new ArrayList<>();
        List<String> truncated = new ArrayList<>();
        Object services = state.get("services");
        if (services instanceof Collection) {
            for (Object item : (Collection<Object>) services) {
                Map<String, Object> service = item instanceof Map ? (Map<String, Object>) item : null;
                // A unit not on this Host is not a gap in its protection.
                if (service != null && "UNSUPPORTED".equals(service.get("status"))) {
                    unprotected.add(unit(service.get("unit"), service.get("reason")));
                }
            }
        }
        Object slices = state.get("slices");
        if (slices instanceof Map) {
            for (Map.Entry<String, Object> e : ((Map<String, Object>) slices).entrySet()) {
                if (!(e.getValue() instanceof Map)) {
                    continue;
                }
                Map<String, Object> slice = (Map<String, Object>) e.getValue();
                if (slice.get("reason") != null) {
                    unprotected.add(unit(e.getKey(), slice.get("reason")));
                }
                Object min = slice.get("memoryMinBytes"), max = slice.get("memoryMaxBytes");
                if (min instanceof Number && max instanceof Number
                        && ((Number) max).longValue() < ((Number) min).longValue()) {
                    truncated.add(e.getKey());
                }
            }
        }
        String status;
        if (!Boolean.TRUE.equals(state.get("enabled"))) {
            status = DISABLED;
        } else if (state.get("cgroupVersion") instanceof Number && ((Number) state.get("cgroupVersion")).intValue() == 1) {
            // cgroup v1 keeps only the kill order.
            status = UNSUPPORTED;
        } else {
            status = unprotected.isEmpty() ? PROTECTED : PARTIALLY_PROTECTED;
        }
        summary.put("status", status);
        summary.put("scale", state.get("scale"));
        summary.put("truncatedSlices", truncated);
        summary.put("manualDropIns", state.get("manualDropIns") instanceof Collection
                ? state.get("manualDropIns") : new ArrayList<>());
        summary.put("unprotected", unprotected);
        return JSONObjectUtil.toJsonString(summary);
    }

    private static Map<String, Object> unit(Object name, Object reason) {
        Map<String, Object> unit = new LinkedHashMap<>();
        unit.put("unit", name);
        unit.put("reason", reason);
        return unit;
    }

    private static Map<String, Object> entry(String unit, Rule defaults, Rule rule) {
        Map<String, Object> entry = new LinkedHashMap<>();
        entry.put("unit", unit);
        Double ratio = rule != null && rule.getMemoryMinRatio() != null ? rule.getMemoryMinRatio() : defaults.getMemoryMinRatio();
        String cap = rule != null && rule.getMemoryMinCap() != null ? rule.getMemoryMinCap() : defaults.getMemoryMinCap();
        entry.put("ratio", ratio);
        entry.put("capBytes", SizeUtils.sizeStringToBytes(cap));
        if (rule == null || !Boolean.TRUE.equals(rule.getKeepOomScoreAdjust())) {
            entry.put("oomScoreAdjust", rule != null && rule.getOomScoreAdjust() != null
                    ? rule.getOomScoreAdjust() : defaults.getOomScoreAdjust());
        }
        if (rule != null && Boolean.TRUE.equals(rule.getManagementNode())) {
            entry.put("managementNode", true);
        }
        return entry;
    }
}
