package org.zstack.header.core.external.plugin;

import java.util.List;
import java.util.Map;

public class FeaturePluginPackageInventory {
    public static final String SOURCE_UPLOAD = "upload";
    public static final String SOURCE_ISO = "iso";

    private String path;
    private String source;
    private String id;
    private String name;
    private String category;
    private String version;
    private Boolean installed;
    private String sha256;
    private Boolean desired;
    private String licenseAddon;
    private String activation;
    private String type;
    private String module;
    private String error;
    // why the package cannot be installed on this platform build, e.g. one uploaded before a platform upgrade
    private String incompatible;
    // what the plugin requires: [{id, version}], a module package's id ends with -module; version is a constraint or null
    private List<Map<String, String>> requires;
    private List<String> routerArchitectures;
    private List<String> routerGuestOsTypes;
    private String routerContract;
    // the operations of the platform the plugin's pages declare, as full class names
    private List<String> platformActions;

    public List<String> getRouterArchitectures() {
        return routerArchitectures;
    }

    public void setRouterArchitectures(List<String> routerArchitectures) {
        this.routerArchitectures = routerArchitectures;
    }

    public List<String> getRouterGuestOsTypes() {
        return routerGuestOsTypes;
    }

    public void setRouterGuestOsTypes(List<String> routerGuestOsTypes) {
        this.routerGuestOsTypes = routerGuestOsTypes;
    }

    public String getRouterContract() {
        return routerContract;
    }

    public void setRouterContract(String routerContract) {
        this.routerContract = routerContract;
    }

    public List<String> getPlatformActions() {
        return platformActions;
    }

    public void setPlatformActions(List<String> platformActions) {
        this.platformActions = platformActions;
    }

    public String getActivation() {
        return activation;
    }

    public void setActivation(String activation) {
        this.activation = activation;
    }

    public String getPath() {
        return path;
    }

    public void setPath(String path) {
        this.path = path;
    }

    public String getSource() {
        return source;
    }

    public void setSource(String source) {
        this.source = source;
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

    public Boolean getInstalled() {
        return installed;
    }

    public void setInstalled(Boolean installed) {
        this.installed = installed;
    }

    public String getError() {
        return error;
    }

    public void setError(String error) {
        this.error = error;
    }

    public static FeaturePluginPackageInventory __example__() {
        FeaturePluginPackageInventory inv = new FeaturePluginPackageInventory();
        inv.setPath("/opt/zstack-dvd/x86_64/h84r/feature-plugins/flowMeter-5.5.48-1.zpkg");
        inv.setSource(SOURCE_ISO);
        inv.setId("flowMeter");
        inv.setName("flowMeter");
        inv.setCategory("network");
        inv.setVersion("5.5.48-1");
        inv.setInstalled(false);
        return inv;
    }

    public String getSha256() {
        return sha256;
    }

    public void setSha256(String sha256) {
        this.sha256 = sha256;
    }

    public Boolean getDesired() {
        return desired;
    }

    public void setDesired(Boolean desired) {
        this.desired = desired;
    }

    public String getLicenseAddon() {
        return licenseAddon;
    }

    public void setLicenseAddon(String licenseAddon) {
        this.licenseAddon = licenseAddon;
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

    public String getIncompatible() {
        return incompatible;
    }

    public void setIncompatible(String incompatible) {
        this.incompatible = incompatible;
    }

    public List<Map<String, String>> getRequires() {
        return requires;
    }

    public void setRequires(List<Map<String, String>> requires) {
        this.requires = requires;
    }
}
