package org.zstack.header.plugin.sdk;

/**
 * When the platform checks the license of a feature plugin.
 */
@PluginSdk(since = "1.0")
public enum LicenseCheckPoint {
    /**
     * before installing a plugin through the API
     */
    INSTALL,
    /**
     * before loading a plugin with a declared add-on, otherwise after loading
     */
    LOAD
}
