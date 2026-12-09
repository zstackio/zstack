package org.zstack.header.plugin.contract;

/**
 * The plugin contract version this platform provides; a feature plugin in contract mode requires it in its
 * plugin.yaml as requires.contract. zstack-ctl reads the same value from pluginSdk.properties
 * (plugin-contract.version) while the management node is stopped.
 */
public final class ContractVersion {
    public static final String CURRENT = "1.0";

    private ContractVersion() {
    }
}
