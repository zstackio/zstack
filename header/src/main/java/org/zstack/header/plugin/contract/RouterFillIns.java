package org.zstack.header.plugin.contract;

import org.zstack.header.core.Completion;
import org.zstack.header.plugin.sdk.PluginSdk;

/**
 * Sets a feature plugin's fill-ins on a cloud router: lines zvr adds at declared places of the haproxy, firewall and
 * dnsmasq configuration it writes itself. Each call replaces the plugin's complete set on that router; an empty set
 * removes it. The plugin's descriptor must declare each slot it uses (vrouter.fillIns), and zvr checks every line
 * against its allow-lists and the service's own checker; a set or line it refuses leaves the router on its own
 * configuration and the plugin Failed on that router. Send the set again from RouterConnectHook.onConnected and
 * whenever the plugin's data changes. caller is the plugin's own object (usually this): the plugin id is taken from
 * its class.
 */
@PluginSdk(since = "1.7")
public interface RouterFillIns {
    void set(Object caller, String routerUuid, RouterFillInSet set, Completion completion);

    /**
     * Like set, then on the router's HA peer if it has one.
     */
    void setWithPeer(Object caller, String routerUuid, RouterFillInSet set, Completion completion);
}
