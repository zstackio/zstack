package org.zstack.header.plugin.contract;

import org.zstack.header.console.ConsoleInventory;
import org.zstack.header.core.ReturnValueCompletion;
import org.zstack.header.plugin.sdk.PluginSdk;

/**
 * Has the console proxy of this management node carry bytes between a browser and the plugin's part on a host, as it
 * carries the consoles of the VMs. The platform provides the bean. Since contract 1.9.
 */
@PluginSdk(since = "1.9")
public interface ConsoleStream {
    /**
     * The browser connects to ws(s)://hostname:port/websockify?token=TOKEN, protocol binary, as soon as the answer is
     * there: with nobody connected the proxy ends itself after the console's setting proxy.idleTimeout, also while the
     * token is good. An open connection goes on until one side ends it. The token only says where to: what listens on
     * the host lets nobody in without a secret of its own.
     *
     * @param token 16 to 80 letters, digits and '-', beginning with the plugin's id. The same token again replaces the
     * target and the time
     * @param hostUuid a host of the platform, reached at its management address
     * @param port 20000 to 30000, where the plugin's part listens
     * @param seconds 1 to 600, how long the token is good
     * @param completion hostname, port, scheme and token for the browser. Fails when a value is not as said here, and
     * when the console proxy does not answer
     */
    void open(String token, String hostUuid, int port, int seconds, ReturnValueCompletion<ConsoleInventory> completion);
}
