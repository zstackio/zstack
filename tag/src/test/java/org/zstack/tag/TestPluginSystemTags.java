package org.zstack.tag;

import org.junit.Test;
import org.zstack.core.plugin.LoadedFeaturePlugin;
import org.zstack.header.tag.AdminOnlyTag;
import org.zstack.header.tag.TagDefinition;
import org.zstack.header.vm.VmInstanceVO;
import org.zstack.utils.FieldUtils;

import java.lang.reflect.Field;
import java.net.URL;
import java.net.URLClassLoader;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotSame;
import static org.junit.Assert.assertSame;
import static org.junit.Assert.assertTrue;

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

    @TagDefinition
    static class PlatformTags {
        static SystemTag SHARED = new SystemTag("platform::shared", VmInstanceVO.class);
    }

    private final TagManagerImpl mgr = new TagManagerImpl();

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

        mgr.featurePluginLoaded(plugin("tpm", tpm));
        assertTrue(mgr.isMatchedSystemTag("tpm::option::on"));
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
        Class<?> other = loadApart(TpmTags.class);
        mgr.featurePluginLoaded(plugin("other", other));
        Map<String, Object> withOther = state();

        mgr.featurePluginLoaded(plugin("tpm", tpm));
        mgr.featurePluginUnloading(plugin("tpm", tpm));
        assertEquals(withOther, state());
        assertTrue(mgr.isMatchedSystemTag("tpm::option::on"));
        assertTrue(mgr.isMatchedSystemTag("platform::shared"));

        mgr.featurePluginUnloading(plugin("other", other));
        assertEquals(platform, state());
        assertFalse(mgr.isMatchedSystemTag("tpm::option::on"));
        assertTrue(mgr.isMatchedSystemTag("platform::shared"));
    }
}
