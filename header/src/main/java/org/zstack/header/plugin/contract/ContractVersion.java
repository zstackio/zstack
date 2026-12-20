package org.zstack.header.plugin.contract;

import java.util.Map;
import java.util.regex.Pattern;

/**
 * The plugin contract version this platform provides; a feature plugin in contract mode requires it in its
 * plugin.yaml as requires.contract. zstack-ctl reads the same value from pluginSdk.properties
 * (plugin-contract.version) while the management node is stopped.
 */
public final class ContractVersion {
    public static final String CURRENT = "1.7";

    // the whole value, ASCII digits only, as zpkg_tool and zstack-ctl match it
    private static final Pattern SPEC = Pattern.compile(">=[0-9]+\\.[0-9]+");

    /**
     * NONE: the earlier design, no requires.contract; SPEC: contract mode; MALFORMED: requires.contract is present
     * but not >=MAJOR.MINOR (empty, zero, false and null included), which zpkg_tool and zstack-ctl refuse.
     */
    public enum Requirement {
        NONE, SPEC, MALFORMED
    }

    // Enforce the same major and maximum minor as zstack-ctl and the agent, including
    // packages restored at startup. Only a declared floor opts into new capabilities.
    public static int requiredMinor(Map<String, Object> requires) {
        if (requiredBy(requires) != Requirement.SPEC) {
            throw new IllegalArgumentException("expected requires.contract >=MAJOR.MINOR");
        }
        String spec = (String) requires.get("contract");
        int dot = spec.indexOf('.');
        int major = Integer.parseInt(spec.substring(2, dot));
        int minor = Integer.parseInt(spec.substring(dot + 1));
        int separator = CURRENT.indexOf('.');
        if (major != Integer.parseInt(CURRENT.substring(0, separator))
                || minor > Integer.parseInt(CURRENT.substring(separator + 1))) {
            throw new IllegalArgumentException("plugin contract " + CURRENT + " does not satisfy " + spec);
        }
        return minor;
    }

    private ContractVersion() {
    }

    /**
     * What a plugin.yaml's requires says of the plugin contract.
     */
    public static Requirement requiredBy(Map<String, Object> requires) {
        if (requires == null || !requires.containsKey("contract")) {
            return Requirement.NONE;
        }
        Object spec = requires.get("contract");
        return spec instanceof String && SPEC.matcher((String) spec).matches() ? Requirement.SPEC : Requirement.MALFORMED;
    }
}
