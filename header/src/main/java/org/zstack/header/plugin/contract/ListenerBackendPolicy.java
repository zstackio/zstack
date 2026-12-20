package org.zstack.header.plugin.contract;

import org.zstack.header.plugin.sdk.PluginSdk;
import java.util.List;
import java.util.Map;

/**
 * Resolve backend settings for the HTTPS listeners owned by one router.
 * Return each supplied UUID exactly once. An empty record explicitly keeps the
 * native backend. A TLS record contains only serverName and a managed trustId.
 * On incomplete reads throw to retain the last acknowledged configuration.
 */
@PluginSdk(since = "1.6")
public interface ListenerBackendPolicy {
    Map<String, Map<String, String>> resolve(List<String> listenerUuids);
}
