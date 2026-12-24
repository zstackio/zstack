package org.zstack.header.plugin.sdk;

import org.zstack.header.core.Completion;

/**
 * onConnected runs while a router connects after a create, start, reboot or reconnect. DHCP, SNAT, virtual IPs, port
 * forwarding, elastic IPs and load balancers are set, and lines given here are in what the platform writes after it.
 * Routes, VPC DNS, flow meter, OSPF, multicast, IPsec and firewall rules can still follow; the first onPoll, which
 * comes with the next ping of the connected router (every 15 seconds by default), finds them all.
 * A hook has 10 seconds, and as long as it runs, the routes, IPsec and the firewall rules of this router wait. So only
 * write lines in onConnected and leave everything slow to onPoll, which has 30 seconds.
 * A hook failure is reported to the plugin log and does not fail the router operation. Neither does a hook without an
 * answer in time: the platform marks its plugin as not responding and raises an alarm.
 * If the plugins could not be delivered at the event, for example because another one was being installed, the context
 * has no channel; onConnected is called again with one, for the same scenario, after the next delivery that succeeds.
 */
@PluginSdk(since = "1.5")
public interface RouterConnectHook {
    void onConnected(RouterConnectContext context, Completion completion);
    /** Optional incremental work after a successful health check and verified installation.
     * Calls may be skipped or repeated. Persist the last committed cursor in the plugin.
     * The default never replays lifecycle side effects of an existing plugin.
     */
    default void onPoll(RouterConnectContext context, Completion completion) {
        completion.success();
    }

    /**
     * The platform has just changed a part of a connected router's configuration, so work that depends on it need not
     * wait for the next onPoll. part is loadBalancer, firewall, nic, snat, eip, portForwarding, vip, dns, dhcp, route,
     * ospf, multicast, ipsec, ha or flowMeter; ignore what you do not know. Changes of one part within a second come as
     * one call. The context is the one of onPoll, and the two never run at the same time for a router. After a create,
     * start, reboot or reconnect comes onConnected instead. Each router of an HA pair gets its own call, and the first
     * one can come before the platform has recorded the pair. A call can be lost, for example when a management node
     * restarts, so do the same work in onPoll too. Complete at once. Since contract 1.8.
     */
    default void onConfigured(RouterConnectContext context, String part, Completion completion) {
        completion.success();
    }
}
