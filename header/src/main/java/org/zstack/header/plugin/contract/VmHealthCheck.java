package org.zstack.header.plugin.contract;

import org.zstack.header.plugin.sdk.PluginSdk;

import java.util.Map;

/**
 * Says which running VMs of a host are ill there, and why: a bean of the plugin that implements this interface (no
 * extension declaration is needed). The platform decides what follows from it. Since contract 1.8.
 */
@PluginSdk(since = "1.8")
public interface VmHealthCheck {
    /**
     * Answer from what the plugin already knows, within 500 ms; a late answer and a throw count as no finding. The
     * platform asks again before it acts on a finding: the VM must then have the same kind of fault.
     *
     * @return VM uuid -> kind of the fault, [A-Z][A-Z0-9_]* of at most 64 characters; a VM without an entry has no
     * finding. Null or empty for none
     */
    Map<String, String> unhealthy(VmHealthContext context);
}
