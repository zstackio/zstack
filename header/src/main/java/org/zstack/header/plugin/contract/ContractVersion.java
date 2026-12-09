package org.zstack.header.plugin.contract;

import java.util.Collection;
import java.util.Map;

/**
 * The plugin contract version this platform provides; a feature plugin in contract mode requires it in its
 * plugin.yaml as requires.contract. zstack-ctl reads the same value from pluginSdk.properties
 * (plugin-contract.version) while the management node is stopped.
 */
public final class ContractVersion {
    public static final String CURRENT = "1.0";

    private ContractVersion() {
    }

    /**
     * Whether a plugin.yaml's requires puts the plugin in contract mode: requires.contract is present and not empty,
     * as zpkg_tool and zstack-ctl decide it (they refuse an empty, zero or false value as malformed).
     */
    public static boolean requiredBy(Map<String, Object> requires) {
        Object spec = requires == null ? null : requires.get("contract");
        if (spec == null || Boolean.FALSE.equals(spec) || "".equals(spec)) {
            return false;
        }
        if (spec instanceof Number) {
            return ((Number) spec).doubleValue() != 0;
        }
        if (spec instanceof Collection) {
            return !((Collection<?>) spec).isEmpty();
        }
        return !(spec instanceof Map) || !((Map<?, ?>) spec).isEmpty();
    }
}
