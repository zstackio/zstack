package org.zstack.header.plugin.contract;

import org.zstack.header.plugin.sdk.PluginSdk;

/**
 * Lets a plugin with a VmHealthCheck say that a host needs its check now. The platform provides the bean; a plugin
 * autowires it into its own beans. Since contract 1.8.
 */
@PluginSdk(since = "1.8")
public interface VmHealthReview {
    /**
     * Has the host checked at once, not at its next sync; to be called on any management node. Such a check starts at
     * most once in 30 seconds per host: the calls in that time and those made while the host is being read count as
     * one, which the host's next ping after it serves. A host that is not connected is left alone.
     */
    void checkHost(String hostUuid);
}
