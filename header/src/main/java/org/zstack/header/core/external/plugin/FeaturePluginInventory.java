package org.zstack.header.core.external.plugin;

import java.util.List;
import java.util.Map;

public class FeaturePluginInventory {
    public static final String STATUS_LOADED = "Loaded";
    public static final String STATUS_FAILED = "Failed";
    // set by zstack-ctl plugin reconcile when it cannot bring a plugin to its desired state
    public static final String STATUS_INCOMPATIBLE = "Incompatible";
    public static final String STATUS_PACKAGE_MISSING = "PackageMissing";
    // set by it for a plugin the administrator disabled; the error then says that a node still runs it
    public static final String STATUS_DISABLED = "Disabled";
    // a license checker refused the plugin when the management node started
    public static final String STATUS_UNLICENSED = "Unlicensed";

    private String id;
    private String name;
    private String category;
    private String version;
    private String status;
    private String error;
    private String sha256;
    private String licenseAddon;
    // whether the plugin says what uses it, which APICheckFeaturePluginDisableMsg then answers
    private Boolean tellsUsage;
    // hosts that do not run the plugin's agent part: they get it when they connect, or they refused or failed it; null
    // for a plugin without an agent part
    private Integer deployingHosts;
    // Per-router delivery is independent of KVM host deployment and management node loading.
    private Integer deployingRouters;
    private List<Map<String, String>> routerStates;
    // at most 20 of those hosts, those that refused or failed it first: [{hostUuid, hostName, state, version, reason}];
    // state is Waiting, Refused or Failed, version the one the host still runs (none if it runs nothing of the plugin)
    private List<Map<String, String>> hostStates;
    // reported in another state or package by some management nodes: the nodes running the package reported, Loaded
    private List<String> appliedNodes;
    // the plugins this one requires: [{id, version}]; version is a constraint or null
    private List<Map<String, String>> requires;
    // the settings of the platform the plugin gives another default, null for none: [{category, name, value, inEffect}];
    // inEffect is "true" while the platform uses this value, else "false"
    private List<Map<String, String>> declaredDefaults;

    /**
     * Whether zstack-ctl could not lay the plugin's files out on this node (status Failed or Incompatible).
     */
    public boolean notLaidOut() {
        return STATUS_FAILED.equals(status) || STATUS_INCOMPATIBLE.equals(status);
    }

    public Integer getDeployingRouters() {
        return deployingRouters;
    }

    public void setDeployingRouters(Integer deployingRouters) {
        this.deployingRouters = deployingRouters;
    }

    public List<Map<String, String>> getRouterStates() {
        return routerStates;
    }

    public void setRouterStates(List<Map<String, String>> routerStates) {
        this.routerStates = routerStates;
    }

    public Integer getDeployingHosts() {
        return deployingHosts;
    }

    public void setDeployingHosts(Integer deployingHosts) {
        this.deployingHosts = deployingHosts;
    }

    public List<Map<String, String>> getHostStates() {
        return hostStates;
    }

    public void setHostStates(List<Map<String, String>> hostStates) {
        this.hostStates = hostStates;
    }

    public String getId() {
        return id;
    }

    public void setId(String id) {
        this.id = id;
    }

    public String getName() {
        return name;
    }

    public void setName(String name) {
        this.name = name;
    }

    public String getCategory() {
        return category;
    }

    public void setCategory(String category) {
        this.category = category;
    }

    public String getVersion() {
        return version;
    }

    public void setVersion(String version) {
        this.version = version;
    }

    public String getStatus() {
        return status;
    }

    public void setStatus(String status) {
        this.status = status;
    }

    public String getError() {
        return error;
    }

    public void setError(String error) {
        this.error = error;
    }

    public String getSha256() {
        return sha256;
    }

    public void setSha256(String sha256) {
        this.sha256 = sha256;
    }

    public String getLicenseAddon() {
        return licenseAddon;
    }

    public void setLicenseAddon(String licenseAddon) {
        this.licenseAddon = licenseAddon;
    }

    public Boolean getTellsUsage() {
        return tellsUsage;
    }

    public void setTellsUsage(Boolean tellsUsage) {
        this.tellsUsage = tellsUsage;
    }

    public List<String> getAppliedNodes() {
        return appliedNodes;
    }

    public void setAppliedNodes(List<String> appliedNodes) {
        this.appliedNodes = appliedNodes;
    }

    public List<Map<String, String>> getRequires() {
        return requires;
    }

    public void setRequires(List<Map<String, String>> requires) {
        this.requires = requires;
    }

    public List<Map<String, String>> getDeclaredDefaults() {
        return declaredDefaults;
    }

    public void setDeclaredDefaults(List<Map<String, String>> declaredDefaults) {
        this.declaredDefaults = declaredDefaults;
    }
}
