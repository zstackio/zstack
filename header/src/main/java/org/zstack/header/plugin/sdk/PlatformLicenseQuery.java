package org.zstack.header.plugin.sdk;

/**
 * Asks the platform about its own license, read only; a feature plugin gets it by autowiring this interface.
 * Not about licensing a plugin itself (that is {@link PluginLicenseChecker}).
 *
 * A platform capability can need a license that the platform checks only in its API layer, which a plugin calling
 * the platform's internal messages does not pass. A plugin using such a capability asks here first and does not use
 * it when the answer is no. A platform without its license module has no implementation of this interface.
 */
@PluginSdk(since = "1.1")
public interface PlatformLicenseQuery {
    /**
     * @return whether the platform's license is an enterprise license at this moment; the answer can change while
     * the platform runs, as its license changes, so ask each time before using the capability
     */
    boolean isEnterprise();

    /**
     * Since contract 1.8.
     *
     * @param module a module of the platform's license, named as in license.addon of a plugin.yaml
     * @return whether the platform's license lets the module run at this moment, as the platform asks it for its own
     * functions: a trial license lets every module run
     */
    boolean isAuthorized(String module);
}
