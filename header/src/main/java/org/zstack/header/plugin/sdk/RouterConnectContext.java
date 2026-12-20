package org.zstack.header.plugin.sdk;

import java.util.function.BiFunction;

/**
 * The router identity and lifecycle event for a router connection hook.
 */
@PluginSdk(since = "1.5")
public class RouterConnectContext {
    public enum Scenario {
        CREATE, START, REBOOT, RECONNECT, POLL
    }

    private final String routerUuid;
    private final Scenario scenario;
    private final BiFunction<String, String, String> channel;

    public RouterConnectContext(String routerUuid, Scenario scenario) {
        this(routerUuid, scenario, null);
    }

    public RouterConnectContext(String routerUuid, Scenario scenario, BiFunction<String, String, String> channel) {
        this.channel = channel;
        this.routerUuid = routerUuid;
        this.scenario = scenario;
    }

    public String routerUuid() {
        return routerUuid;
    }

    public Scenario scenario() {
        return scenario;
    }

    /** A channel is present only for a verified installation on this router. */
    public boolean hasPluginChannel() {
        return channel != null;
    }

    /** Post JSON to an operation of the current plugin. Neither the target nor the plugin id is caller-selected. */
    public String post(String operation, String json) {
        if (channel == null) {
            throw new IllegalStateException("No authenticated router plugin channel");
        }
        return channel.apply(operation, json);
    }
}
