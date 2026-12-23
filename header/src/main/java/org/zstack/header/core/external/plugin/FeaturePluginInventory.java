package org.zstack.header.core.external.plugin;

import java.util.List;
import java.util.Map;

public class FeaturePluginInventory {
    public static final String STATUS_LOADED = "Loaded";
    public static final String STATUS_FAILED = "Failed";
    // set by zstack-ctl plugin reconcile when it cannot bring a plugin to its desired state
    public static final String STATUS_INCOMPATIBLE = "Incompatible";
    public static final String STATUS_PACKAGE_MISSING = "PackageMissing";
    // a license checker refused the plugin when the management node started
    public static final String STATUS_UNLICENSED = "Unlicensed";
    // a plugin taking effect with a restart was installed, upgraded or uninstalled after the node started
    public static final String STATUS_PENDING_RESTART = "PendingRestart";

    // laid into the war and started with the management node
    public static final String ACTIVATION_RESTART = "R";
    // hot loaded by the running management node
    public static final String ACTIVATION_HOT = "H";

    // what a restart of the management nodes does to a plugin pending one
    public static final String PENDING_INSTALL = "install";
    public static final String PENDING_UPGRADE = "upgrade";
    public static final String PENDING_UNINSTALL = "uninstall";

    // a feature plugin adds what the platform lacks; a module package replaces the files of a platform module
    public static final String TYPE_PLUGIN = "plugin";
    public static final String TYPE_MODULE = "module";

    private String id;
    private String name;
    private String category;
    private String version;
    private String status;
    private String error;
    private String sha256;
    private String licenseAddon;
    // hosts that do not run the plugin's agent part: they get it when they connect, or they refused or failed it
    private Integer deployingHosts;
    // Per-router delivery is independent of KVM host deployment and management node loading.
    private Integer deployingRouters;
    private List<Map<String, String>> routerStates;
    // at most 20 of those hosts, those that refused or failed it first: [{hostUuid, hostName, state, version, reason}];
    // state is Waiting, Refused or Failed, version the one the host still runs (none if it runs nothing of the plugin)
    private List<Map<String, String>> hostStates;
    // latest agent health reported by connected hosts: [{hostUuid, hostName, health, version, checkedAt}]
    private List<Map<String, String>> hostHealth;
    private String activation;
    private String pendingAction;
    private String type;
    // the platform module a module package replaces the files of
    private String module;
    // PendingRestart on some management nodes only: the nodes that already run the change, restarted on their own;
    // reported in another state or package by some management nodes: the nodes running the package reported, Loaded
    private List<String> appliedNodes;
    // what the plugin requires: [{id, version}], a module package's id ends with -module; version is a constraint or null
    private List<Map<String, String>> requires;
    // the settings of the platform the plugin gives another default, null for none: [{category, name, value, inEffect}];
    // inEffect is "true" while every setting of its group still has the platform's default, else "false"
    private List<Map<String, String>> declaredDefaults;

    /**
     * Whether zstack-ctl could not lay the plugin's files out on this node (status Failed or Incompatible).
     */
    public boolean notLaidOut() {
        return STATUS_FAILED.equals(status) || STATUS_INCOMPATIBLE.equals(status);
    }

    public String getType() {
        return type;
    }

    public void setType(String type) {
        this.type = type;
    }

    public String getModule() {
        return module;
    }

    public void setModule(String module) {
        this.module = module;
    }

    public String getActivation() {
        return activation;
    }

    public void setActivation(String activation) {
        this.activation = activation;
    }

    public String getPendingAction() {
        return pendingAction;
    }

    public void setPendingAction(String pendingAction) {
        this.pendingAction = pendingAction;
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

    public List<Map<String, String>> getHostHealth() {
        return hostHealth;
    }

    public void setHostHealth(List<Map<String, String>> hostHealth) {
        this.hostHealth = hostHealth;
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
