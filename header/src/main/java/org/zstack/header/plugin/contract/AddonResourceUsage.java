package org.zstack.header.plugin.contract;

import org.zstack.header.plugin.sdk.PluginSdk;

import java.util.Set;

/**
 * Supplies the UUIDs of resources charged to a licensed add-on. The platform obtains the add-on name from the
 * installed plugin's license.addon declaration; an implementation cannot choose or override that name.
 *
 * <p>Return the site-wide set of UUIDs for the requested quota type, not a management-node-local subset. A local
 * platform snapshot computes usage once per UUID; this contract does not assert server-side de-duplication across
 * nodes. Supported quota types are VM, Host, CPU_Socket and CPU_Core.
 * CPU_Socket and CPU_Core identify hosts whose CPUs are charged, so return host UUIDs for those types as well.
 *
 * <p>Return an empty set when there is no usage. Never return null. If usage cannot be determined, throw an exception
 * so collection fails visibly instead of silently reporting zero.
 */
@PluginSdk(since = "1.6")
public interface AddonResourceUsage {
    Set<String> resourceUuids(String quotaType);
}
