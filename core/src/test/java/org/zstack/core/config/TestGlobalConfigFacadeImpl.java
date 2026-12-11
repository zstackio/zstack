package org.zstack.core.config;

import org.junit.Test;

import java.util.Arrays;
import java.util.Collections;
import java.util.HashSet;
import java.util.Set;

import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

/**
 * Which database rows no definition has a management node removes when it starts, before it loads the feature
 * plugins installed.
 */
public class TestGlobalConfigFacadeImpl {
    private static final Set<String> DEFINED = new HashSet<>(Arrays.asList("vm", "apiTimeout", "configurableTimeout"));
    private static final Set<String> INSTALLED = Collections.singleton("net");

    private static GlobalConfig row(String category, String name, String defaultValue, String value) {
        GlobalConfigVO vo = new GlobalConfigVO();
        vo.setCategory(category);
        vo.setName(name);
        vo.setDefaultValue(defaultValue);
        vo.setValue(value);
        return GlobalConfig.valueOf(vo);
    }

    @Test
    public void theTimeoutAnAdminChangedForAnInstalledPluginsMessageSurvivesAStart() {
        // the plugin's classes are unknown to the node until it loads the plugin
        assertFalse(GlobalConfigFacadeImpl.removedAtStart(row("apiTimeout", "org.net.APIProbeNetMsg", "1800000",
                "18000000"), DEFINED, INSTALLED));
        assertFalse(GlobalConfigFacadeImpl.removedAtStart(row("configurableTimeout", "org.net.ProbeNetMsg", "1800000",
                "60000"), DEFINED, INSTALLED));
        // an unchanged one is generated again, identically, when the plugin loads
        assertTrue(GlobalConfigFacadeImpl.removedAtStart(row("apiTimeout", "org.net.APIProbeNetMsg", "1800000",
                "1800000"), DEFINED, INSTALLED));
        assertTrue(GlobalConfigFacadeImpl.removedAtStart(row("configurableTimeout", "org.net.ProbeNetMsg", "1800000",
                "1800000"), DEFINED, INSTALLED));
    }

    @Test
    public void withoutAnInstalledPluginObsoleteRowsGoAsBefore() {
        assertTrue(GlobalConfigFacadeImpl.removedAtStart(row("apiTimeout", "org.old.APIGoneMsg", "1800000",
                "18000000"), DEFINED, Collections.emptySet()));
        assertTrue(GlobalConfigFacadeImpl.removedAtStart(row("vm", "gone", "1", "2"), DEFINED, INSTALLED));
        // an installed plugin's own values, and a category no definition uses, stay
        assertFalse(GlobalConfigFacadeImpl.removedAtStart(row("net", "tickInterval", "1", "1"),
                new HashSet<>(Arrays.asList("vm", "net")), INSTALLED));
        assertFalse(GlobalConfigFacadeImpl.removedAtStart(row("gone-plugin", "x", "1", "2"), DEFINED, INSTALLED));
    }
}
