package org.zstack.header.plugin.contract;

import org.zstack.header.plugin.sdk.PluginSdk;

import java.util.List;

/**
 * One read-only bean per plugin. Match a plugin option before the platform applies
 * ordering and pagination. The resource is the name of the list as the package declares
 * it, FlatNetwork and not the L3Network its rows are. Reject unknown resources, columns
 * and options. Return unique UUIDs of rows of that list, an empty list for no matches,
 * never SQL or expressions. The platform refuses more than 10000 matches.
 */
@PluginSdk(since = "1.6")
public interface ListColumnFilter {
    List<String> match(String resource, String column, String optionUuid);
}
