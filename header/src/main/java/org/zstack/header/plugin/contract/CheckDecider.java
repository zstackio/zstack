package org.zstack.header.plugin.contract;

import org.zstack.header.plugin.sdk.PluginSdk;

import java.util.Map;

/**
 * A bean named for a check declared by the platform. Exactly one plugin may own a check. DEFAULT retains the
 * platform check, ALLOW waives only that check and DENY stops the operation. A thrown error or timeout cannot
 * waive a check. The context contains only the read-only fields of the named check.
 */
@PluginSdk(since = "1.4")
public interface CheckDecider {
    enum Decision { DEFAULT, ALLOW, DENY }

    Decision decide(Map<String, String> context);
}
