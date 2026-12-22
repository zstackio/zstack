package org.zstack.header.plugin.contract;

import org.zstack.header.core.Completion;
import org.zstack.header.plugin.sdk.PluginSdk;

/**
 * Sets a feature plugin's fill-ins on a cloud router: lines zvr adds at declared places of the haproxy, firewall and
 * dnsmasq configuration it writes itself. Each call replaces the plugin's complete set on that router; an empty set
 * removes it. The plugin's descriptor must declare each slot it uses (vrouter.fillIns), and zvr checks every line
 * against its allow-lists and the service's own checker. A set with a line or a slot that is not allowed is refused
 * as a whole and changes nothing: the plugin's previous set stays in effect. Lines the service's checker refuses leave
 * that listener, table or service on the router's own configuration. In both cases the plugin is Failed on that
 * router, with the reason. Send the set again from RouterConnectHook.onConnected and whenever the plugin's data
 * changes. A plugin autowires the bean into its own beans and gets an instance bound to itself at injection.
 */
@PluginSdk(since = "1.7")
public interface RouterFillIns {
    void set(String routerUuid, RouterFillInSet set, Completion completion);

    /**
     * Like set, on the router and its HA peer if it has one, both at once; a failure names the outcome on each.
     */
    void setWithPeer(String routerUuid, RouterFillInSet set, Completion completion);
}
