package org.zstack.header.plugin.contract;

import org.zstack.header.plugin.sdk.PluginSdk;

import java.util.Collections;
import java.util.LinkedHashSet;
import java.util.Map;
import java.util.Set;

/** What a VmHealthCheck sees of one host, to be read only. Since contract 1.8. */
@PluginSdk(since = "1.8")
public final class VmHealthContext {
    private final String hostUuid;
    private final Set<String> vmUuids;
    private final Map<String, Map<String, Map<String, Boolean>>> nicLinks;

    public VmHealthContext(String hostUuid, Set<String> vmUuids,
                           Map<String, Map<String, Map<String, Boolean>>> nicLinks) {
        this.hostUuid = hostUuid;
        this.vmUuids = Collections.unmodifiableSet(new LinkedHashSet<>(vmUuids));
        this.nicLinks = Collections.unmodifiableMap(nicLinks);
    }

    public String hostUuid() {
        return hostUuid;
    }

    /** The VMs asked about: running user VMs on the host with high availability that do not inhibit it. */
    public Set<String> vmUuids() {
        return vmUuids;
    }

    /**
     * VM uuid -> NIC uuid -> interface of the host -> whether it has a link, for the VMs with SR-IOV NICs; empty when
     * the host has none.
     */
    public Map<String, Map<String, Map<String, Boolean>>> nicLinks() {
        return nicLinks;
    }
}
