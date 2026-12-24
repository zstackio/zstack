package org.zstack.tag;

import org.junit.Test;
import org.zstack.core.config.GlobalConfig;
import org.zstack.core.config.GlobalConfigFacadeImpl;
import org.zstack.core.plugin.LoadedFeaturePlugin;
import org.zstack.header.exception.CloudRuntimeException;
import org.zstack.header.tag.AdminOnlyTag;
import org.zstack.header.tag.TagDefinition;
import org.zstack.header.vm.VmInstanceVO;
import org.zstack.resourceconfig.ResourceConfig;
import org.zstack.resourceconfig.ResourceConfigFacade;
import org.zstack.utils.FieldUtils;

import java.lang.reflect.Field;
import java.lang.reflect.Proxy;
import java.net.URL;
import java.net.URLClassLoader;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotSame;
import static org.junit.Assert.assertSame;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

/**
 * TagManagerImpl built without Spring, taking the system tags of plugins as the loader has it do. A plugin's class is
 * defined by a throw-away class loader of its own.
 */
public class TestPluginSystemTags {
    @TagDefinition
    static class TpmTags {
        @AdminOnlyTag
        static PatternedSystemTag OPTION = new PatternedSystemTag("tpm::option::{value}", VmInstanceVO.class);
    }

    // public: a plugin's class, defined by another loader, extends it
    @TagDefinition
    public static class PlatformTags {
        public static SystemTag SHARED = new SystemTag("platform::shared", VmInstanceVO.class);
    }

    @TagDefinition
    static class OtherTags {
        static PatternedSystemTag LEVEL = new PatternedSystemTag("other::level::{level}", VmInstanceVO.class);
    }

    // a plugin's tags class extending a platform one: only its own field is the plugin's
    @TagDefinition
    static class ExtendingTags extends PlatformTags {
        static PatternedSystemTag OWN = new PatternedSystemTag("ext::own::{value}", VmInstanceVO.class);
    }

    // defects a load refuses before it registers anything; the first field of each is fine
    @TagDefinition
    static class NullTags {
        static PatternedSystemTag GOOD = new PatternedSystemTag("good::{value}", VmInstanceVO.class);
        static SystemTag NONE = null;
    }

    @TagDefinition
    static class NoResourceClassTags {
        static PatternedSystemTag GOOD = new PatternedSystemTag("good::{value}", VmInstanceVO.class);
        static SystemTag NO_CLASS = new SystemTag("noclass::tag", null);
    }

    @TagDefinition
    static class EmptyFormatTags {
        static PatternedSystemTag GOOD = new PatternedSystemTag("good::{value}", VmInstanceVO.class);
        static SystemTag EMPTY = new SystemTag("", VmInstanceVO.class);
    }

    @TagDefinition
    static class LonePlaceholderTags {
        static PatternedSystemTag ANY = new PatternedSystemTag("{anything}", VmInstanceVO.class);
    }

    @TagDefinition
    static class PlatformFormatTags {
        static SystemTag SAME = new SystemTag("platform::shared", VmInstanceVO.class);
    }

    private final TagManagerImpl mgr = new TagManagerImpl();

    @org.zstack.header.tag.TagResourceType(VmInstanceVO.class)
    static class CreateTaggedResource extends org.zstack.header.message.APICreateMessage {
    }

    @Test
    public void createMessageMappingLastsUntilPluginDrain() throws Exception {
        LoadedFeaturePlugin p = new LoadedFeaturePlugin("test", getClass().getClassLoader(),
                Arrays.asList(VmInstanceVO.class, CreateTaggedResource.class), Collections.emptyMap(),
                Collections.singletonList(VmInstanceVO.class), null);
        Field field = TagManagerImpl.class.getDeclaredField("resourceTypeCreateMessageMap");
        field.setAccessible(true);
        Map<?, ?> types = (Map<?, ?>) field.get(mgr);
        mgr.featurePluginLoaded(p);
        assertSame(VmInstanceVO.class, types.get(CreateTaggedResource.class));
        mgr.featurePluginUnloading(p);
        assertSame(VmInstanceVO.class, types.get(CreateTaggedResource.class));
        mgr.featurePluginDrained(p);
        assertFalse(types.containsKey(CreateTaggedResource.class));
    }

    // the class defined again by a loader of its own, as a plugin's class is
    private static Class<?> loadApart(Class<?> c) throws Exception {
        URL where = c.getProtectionDomain().getCodeSource().getLocation();
        ClassLoader loader = new URLClassLoader(new URL[]{where}, c.getClassLoader()) {
            @Override
            protected Class<?> loadClass(String name, boolean resolve) throws ClassNotFoundException {
                if (!name.equals(c.getName())) {
                    return super.loadClass(name, resolve);
                }
                synchronized (getClassLoadingLock(name)) {
                    Class<?> loaded = findLoadedClass(name);
                    return loaded != null ? loaded : findClass(name);
                }
            }
        };
        return loader.loadClass(c.getName());
    }

    private static LoadedFeaturePlugin plugin(String id, Class<?> c) {
        return new LoadedFeaturePlugin(id, c.getClassLoader(), Collections.singletonList(c), Collections.emptyMap(),
                Collections.emptyList(), null);
    }

    // the registry's lists and map as they are, compared by the tags they hold
    private Map<String, Object> state() throws Exception {
        Map<String, Object> state = new HashMap<>();
        for (String name : new String[]{"systemTags", "adminOnlySystemTags", "sensitiveTags", "nonCloneableTags"}) {
            Field f = TagManagerImpl.class.getDeclaredField(name);
            f.setAccessible(true);
            state.put(name, new ArrayList<>((List<?>) f.get(mgr)));
        }
        Field f = TagManagerImpl.class.getDeclaredField("resourceTypeSystemTagMap");
        f.setAccessible(true);
        Map<String, List<SystemTag>> byType = new HashMap<>();
        ((Map<String, List<SystemTag>>) f.get(mgr)).forEach((k, v) -> byType.put(k, new ArrayList<>(v)));
        state.put("resourceTypeSystemTagMap", byType);
        Field p = TagManagerImpl.class.getDeclaredField("pluginTags");
        p.setAccessible(true);
        state.put("pluginTags", new HashMap<>((Map<?, ?>) p.get(mgr)));
        return state;
    }

    @Test
    public void aPluginTagMatchesOnlyWhileLoaded() throws Exception {
        Class<?> tpm = loadApart(TpmTags.class);
        Field option = tpm.getDeclaredField("OPTION");
        option.setAccessible(true);
        Object declared = option.get(null);
        Map<String, Object> before = state();
        assertFalse(mgr.isMatchedSystemTag("tpm::option::on"));
        // a type without a tag knows none
        List<String> given = Collections.singletonList("tpm::option::on");
        assertEquals(Collections.emptyList(), mgr.filterSystemTags(given, VmInstanceVO.class.getSimpleName()));

        mgr.featurePluginLoaded(plugin("tpm", tpm));
        assertTrue(mgr.isMatchedSystemTag("tpm::option::on"));
        assertEquals(given, mgr.filterSystemTags(given, VmInstanceVO.class.getSimpleName()));
        // registered as the platform's are: the field holds the registry's copy, admin only as annotated
        SystemTag registered = (SystemTag) option.get(null);
        assertNotSame(declared, registered);
        assertSame(mgr, registered.tagMgr);
        assertEquals(Collections.singletonList(registered), state().get("adminOnlySystemTags"));

        mgr.featurePluginUnloading(plugin("tpm", tpm));
        assertFalse(mgr.isMatchedSystemTag("tpm::option::on"));
        assertEquals(before, state());
    }

    @Test
    public void unloadKeepsThePlatformsTags() throws Exception {
        // the platform's tags as its start registers them, field by field
        for (Field f : FieldUtils.getAllFields(PlatformTags.class)) {
            mgr.registerTagField(f);
        }
        Map<String, Object> platform = state();
        Class<?> tpm = loadApart(TpmTags.class);
        Class<?> other = loadApart(OtherTags.class);
        mgr.featurePluginLoaded(plugin("other", other));
        Map<String, Object> withOther = state();

        mgr.featurePluginLoaded(plugin("tpm", tpm));
        mgr.featurePluginUnloading(plugin("tpm", tpm));
        assertEquals(withOther, state());
        assertFalse(mgr.isMatchedSystemTag("tpm::option::on"));
        assertTrue(mgr.isMatchedSystemTag("other::level::high"));
        assertTrue(mgr.isMatchedSystemTag("platform::shared"));

        mgr.featurePluginUnloading(plugin("other", other));
        assertEquals(platform, state());
        assertFalse(mgr.isMatchedSystemTag("other::level::high"));
        assertTrue(mgr.isMatchedSystemTag("platform::shared"));
    }

    private void registerPlatformTags() throws Exception {
        for (Field f : FieldUtils.getAllFields(PlatformTags.class)) {
            mgr.registerTagField(f);
        }
    }

    // the load fails with the message; nothing of the plugin is registered, neither after the failure nor after the
    // loader's undo; returns the message
    private String refused(String id, Class<?> c) throws Exception {
        Map<String, Object> before = state();
        LoadedFeaturePlugin p = plugin(id, loadApart(c));
        String message = null;
        for (int attempt = 0; attempt < 2; attempt++) {
            try {
                mgr.featurePluginLoaded(p);
                fail("loaded " + c.getName());
            } catch (CloudRuntimeException e) {
                message = e.getMessage();
            }
            assertEquals(before, state());
            mgr.featurePluginUnloading(p);
            assertEquals(before, state());
        }
        return message;
    }

    @Test
    public void aDefectiveTagFailsTheLoadBeforeAnythingIsRegistered() throws Exception {
        registerPlatformTags();
        String prefix = "feature plugin tpm declares the system tag org.zstack.tag.TestPluginSystemTags$";
        assertEquals(prefix + "NullTags.NONE, which is null", refused("tpm", NullTags.class));
        assertEquals(prefix + "NoResourceClassTags.NO_CLASS with no resource class",
                refused("tpm", NoResourceClassTags.class));
        assertEquals(prefix + "EmptyFormatTags.EMPTY with no format", refused("tpm", EmptyFormatTags.class));
        assertFalse(mgr.isMatchedSystemTag("good::on"));
    }

    @Test
    public void aPluginTagIsItsOwn() throws Exception {
        registerPlatformTags();
        String prefix = "feature plugin tpm declares the system tag org.zstack.tag.TestPluginSystemTags$";
        assertEquals(prefix + "LonePlaceholderTags.ANY with the format {anything}, which does not begin with a literal"
                + " token", refused("tpm", LonePlaceholderTags.class));
        assertEquals(prefix + "PlatformFormatTags.SAME with the format platform::shared, which collides with the"
                + " system tag platform::shared", refused("tpm", PlatformFormatTags.class));

        Class<?> tpm = loadApart(TpmTags.class);
        mgr.featurePluginLoaded(plugin("tpm", tpm));
        assertTrue(mgr.isMatchedSystemTag("tpm::option::on"));
        assertEquals("feature plugin again declares the system tag org.zstack.tag.TestPluginSystemTags$TpmTags.OPTION"
                + " with the format tpm::option::{value}, which collides with the system tag tpm::option::{value}",
                refused("again", TpmTags.class));
        mgr.featurePluginUnloading(plugin("tpm", tpm));
        assertFalse(mgr.isMatchedSystemTag("tpm::option::on"));
    }

    @Test
    public void onlyThePluginsOwnFieldsRegister() throws Exception {
        registerPlatformTags();
        SystemTag shared = PlatformTags.SHARED;
        Map<String, Object> platform = state();
        Class<?> ext = loadApart(ExtendingTags.class);

        mgr.featurePluginLoaded(plugin("ext", ext));
        assertTrue(mgr.isMatchedSystemTag("ext::own::on"));
        assertSame(shared, PlatformTags.SHARED);
        assertEquals(1, ((List<?>) state().get("systemTags")).stream().filter(t -> t == shared).count());

        mgr.featurePluginUnloading(plugin("ext", ext));
        assertEquals(platform, state());
        assertSame(shared, PlatformTags.SHARED);
    }

    // what the resource configs were asked: "validate <identity> <value>", "update <identity> <resource> <value>"
    private final List<String> asked = new ArrayList<>();

    private class AskedConfig extends ResourceConfig {
        AskedConfig(String category, String name) {
            globalConfig = new GlobalConfig(category, name);
        }

        AskedConfig(GlobalConfig gc) {
            globalConfig = gc;
        }

        @Override
        public void validateOnly(String newValue) {
            asked.add("validate " + globalConfig.getIdentity() + " " + newValue);
        }

        @Override
        public void updateValue(String resourceUuid, String newValue) {
            asked.add("update " + globalConfig.getIdentity() + " " + resourceUuid + " " + newValue);
        }
    }

    // the resource config tag with its facades: tpm.flag is bound and declared by the plugin tpm, vm.shared is the
    // platform's, no.such is no config
    private ResourceConfigSystemTag resourceConfigTag() throws Exception {
        Map<String, ResourceConfig> bound = new HashMap<>();
        bound.put("tpm.flag", new AskedConfig("tpm", "flag"));
        bound.put("vm.shared", new AskedConfig("vm", "shared"));
        ResourceConfigFacade rcf = (ResourceConfigFacade) Proxy.newProxyInstance(getClass().getClassLoader(),
                new Class<?>[]{ResourceConfigFacade.class}, (proxy, method, args) -> {
                    if (method.getName().equals("getResourceConfig")) {
                        return bound.get((String) args[0]);
                    }
                    throw new UnsupportedOperationException(method.getName());
                });
        GlobalConfigFacadeImpl gcf = new GlobalConfigFacadeImpl();
        Field d = GlobalConfigFacadeImpl.class.getDeclaredField("pluginConfigs");
        d.setAccessible(true);
        ((Map<String, Set<String>>) d.get(gcf)).put("tpm", Collections.singleton("tpm.flag"));

        ResourceConfigSystemTag tag = new ResourceConfigSystemTag();
        for (Object[] f : new Object[][]{{"rcf", rcf}, {"gcf", gcf}}) {
            Field field = ResourceConfigSystemTag.class.getDeclaredField((String) f[0]);
            field.setAccessible(true);
            field.set(tag, f[1]);
        }
        return tag;
    }

    @Test
    public void aPluginConfigHasNoTagForm() throws Exception {
        ResourceConfigSystemTag tag = resourceConfigTag();

        // validation refuses it whoever sends it (the refusal is ORG_ZSTACK_RESOURCECONFIG_10010)
        assertTrue(tag.isPluginConfigTag("resourceConfig::tpm::flag::true"));
        // where a tag becomes a value, by any path, nothing is written
        tag.newResourceConfig("vm1", "resourceConfig::tpm::flag::true");
        assertTrue(asked.isEmpty());
    }

    // a secret global config, as a hot-loaded plugin's XML declares it
    private static GlobalConfig secretConfig(String category, String name) {
        org.zstack.core.config.schema.GlobalConfig.Config c = new org.zstack.core.config.schema.GlobalConfig.Config();
        c.setCategory(category);
        c.setName(name);
        c.setType(String.class.getName());
        c.setSecret(true);
        return GlobalConfig.valueOf(c);
    }

    @Test
    public void theTagFormIsRefusedForASecretSetting() throws Exception {
        // L5, pinned: a plugin's setting declared secret has no system-tag form. A secret setting is a plugin config,
        // which the tag path already refuses, so a value never reaches a stored setting through a tag and the clear
        // value is never read from one. Here the bound config is secret.
        Map<String, ResourceConfig> bound = new HashMap<>();
        bound.put("probe.key", new AskedConfig(secretConfig("probe", "key")));
        ResourceConfigFacade rcf = (ResourceConfigFacade) Proxy.newProxyInstance(getClass().getClassLoader(),
                new Class<?>[]{ResourceConfigFacade.class}, (proxy, method, args) -> {
                    if (method.getName().equals("getResourceConfig")) {
                        return bound.get((String) args[0]);
                    }
                    throw new UnsupportedOperationException(method.getName());
                });
        GlobalConfigFacadeImpl gcf = new GlobalConfigFacadeImpl();
        Field d = GlobalConfigFacadeImpl.class.getDeclaredField("pluginConfigs");
        d.setAccessible(true);
        ((Map<String, Set<String>>) d.get(gcf)).put("probe", Collections.singleton("probe.key"));

        ResourceConfigSystemTag tag = new ResourceConfigSystemTag();
        for (Object[] f : new Object[][]{{"rcf", rcf}, {"gcf", gcf}}) {
            Field field = ResourceConfigSystemTag.class.getDeclaredField((String) f[0]);
            field.setAccessible(true);
            field.set(tag, f[1]);
        }

        String secretTag = "resourceConfig::probe::key::made-up-secret-5e1";
        // the tag names a plugin config, so it has no tag form (validation refuses it with
        // ORG_ZSTACK_RESOURCECONFIG_10010, as aPluginConfigHasNoTagForm pins for any plugin config)
        assertTrue(tag.isPluginConfigTag(secretTag));
        // where a tag becomes a value, by any path, nothing is written: the clear value never reaches a setting
        tag.newResourceConfig("vm1", secretTag);
        assertTrue(asked.isEmpty());
    }

    @Test
    public void otherResourceConfigTagsAreAsBefore() throws Exception {
        ResourceConfigSystemTag tag = resourceConfigTag();

        assertFalse(tag.isPluginConfigTag("resourceConfig::vm::shared::true"));
        tag.validateResourceConfig("resourceConfig::vm::shared::true");
        tag.newResourceConfig("vm1", "resourceConfig::vm::shared::true");
        assertEquals(Arrays.asList("validate vm.shared true", "update vm.shared vm1 true"), asked);

        // a config that does not exist: refused as before, by the missing binding
        assertFalse(tag.isPluginConfigTag("resourceConfig::no::such::1"));
        for (Runnable r : new Runnable[]{() -> tag.validateResourceConfig("resourceConfig::no::such::1"),
                () -> tag.newResourceConfig("vm1", "resourceConfig::no::such::1")}) {
            try {
                r.run();
                fail("no such config");
            } catch (NullPointerException e) {
                // as before
            }
        }
        assertEquals(2, asked.size());
    }
}
