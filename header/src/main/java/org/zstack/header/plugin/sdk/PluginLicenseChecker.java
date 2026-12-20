package org.zstack.header.plugin.sdk;

import org.zstack.header.errorcode.ErrorCode;

/**
 * A declared license.addon needs a checker at installation and before loading, including for older packages.
 */
@PluginSdk(since = "1.0")
public interface PluginLicenseChecker {
    /**
     * @return null if the plugin is allowed, otherwise why it is not
     */
    ErrorCode check(PluginDescriptor plugin, LicenseCheckPoint point);
}
