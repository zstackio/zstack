package org.zstack.header.plugin.contract;

import java.util.Map;
import java.util.regex.Pattern;

/**
 * The plugin contract version this platform provides; a feature plugin in contract mode requires it in its
 * plugin.yaml as requires.contract. zstack-ctl reads the same value from pluginSdk.properties
 * (plugin-contract.version) while the management node is stopped.
 */
public final class ContractVersion {
    public static final String CURRENT = "1.3";

    // the whole value, ASCII digits only, as zpkg_tool and zstack-ctl match it
    private static final Pattern SPEC = Pattern.compile(">=[0-9]+\\.[0-9]+");

    /**
     * NONE: the earlier design, no requires.contract; SPEC: contract mode; MALFORMED: requires.contract is present
     * but not >=MAJOR.MINOR (empty, zero, false and null included), which zpkg_tool and zstack-ctl refuse.
     */
    public enum Requirement {
        NONE, SPEC, MALFORMED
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
