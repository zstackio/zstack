package org.zstack.header.plugin.contract;

import org.zstack.header.plugin.sdk.PluginSdk;

import java.util.List;

/**
 * One read-only bean per plugin. Match a plugin option before the platform applies
 * ordering and pagination. Reject unknown resources, columns and options. Return
 * unique resource UUIDs, an empty list for no matches, never SQL or expressions.
 */
@PluginSdk(since = "1.6")
public interface ListColumnFilter {
    List<String> match(String resource, String column, String optionUuid);
}
