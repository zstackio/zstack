package org.zstack.header.plugin.contract;

import org.zstack.header.plugin.sdk.PluginSdk;
import java.util.Map;

/** One platform snapshot. Return the supported signal name or null for no finding. */
@PluginSdk(since = "1.6")
public interface NetworkLinkHealthPolicy {
    String evaluate(Map<String, Map<String, Boolean>> carriersByNic);
}
