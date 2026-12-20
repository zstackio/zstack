package org.zstack.header.plugin.contract;

import org.zstack.header.core.Completion;
import org.zstack.header.plugin.sdk.PluginSdk;

/** A named action in the platform scheduler. Register a bean named <plugin-id>.<action>. */
@PluginSdk(since = "1.5")
public interface ScheduledAction {
    String TYPE = "featurePlugin";
    String ACTION = "action";

    /** Recheck operation-specific conditions and answer once. A timeout does not interrupt work. */
    void run(String jobUuid, String accountUuid, String targetResourceUuid, Completion completion);
}
