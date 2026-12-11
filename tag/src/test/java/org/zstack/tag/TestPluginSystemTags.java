package org.zstack.tag;

import org.junit.Test;
import org.zstack.core.config.GlobalConfigFacadeImpl;
import org.zstack.core.plugin.LoadedFeaturePlugin;
import org.zstack.header.exception.CloudRuntimeException;
import org.zstack.header.identity.AccountConstant;
import org.zstack.header.identity.SessionInventory;
import org.zstack.header.message.APIMessage;
import org.zstack.header.tag.AdminOnlyTag;
import org.zstack.header.tag.TagDefinition;
import org.zstack.header.vm.APIAttachL3NetworkToVmMsg;
import org.zstack.header.vm.APICreateVmInstanceMsg;
import org.zstack.header.vm.VmInstanceVO;
import org.zstack.utils.FieldUtils;

import java.lang.reflect.Field;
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
import static org.junit.Assert.assertNull;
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

    private static final String PLUGIN_TAG = "resourceConfig::tpm::flag::true";
    private static final String PLATFORM_TAG = "resourceConfig::vm::shared::true";

    // the plugin tpm declares the config tpm.flag, as GlobalConfigFacadeImpl records it when it loads the plugin
    private void declarePluginConfig() throws Exception {
        GlobalConfigFacadeImpl gcf = new GlobalConfigFacadeImpl();
        Field d = GlobalConfigFacadeImpl.class.getDeclaredField("pluginConfigs");
        d.setAccessible(true);
        ((Map<String, Set<String>>) d.get(gcf)).put("tpm", Collections.singleton("tpm.flag"));
        Field g = TagManagerImpl.class.getDeclaredField("gcf");
        g.setAccessible(true);
        g.set(mgr, gcf);
        Field r = TagManagerImpl.class.getDeclaredField("resourceConfigSystemTag");
        r.setAccessible(true);
        r.set(mgr, new ResourceConfigSystemTag());
    }

    private static SessionInventory session(String accountUuid) {
        SessionInventory session = new SessionInventory();
        session.setUuid("5e55105e55105e55105e55105e551050");
        session.setAccountUuid(accountUuid);
        session.setUserUuid(accountUuid);
        return session;
    }

    private static final SessionInventory ADMIN = session(AccountConstant.INITIAL_SYSTEM_ADMIN_UUID);
    private static final SessionInventory TENANT = session("1f2e3d4c5b6a49788796a5b4c3d2e1f0");

    private static <T extends APIMessage> T by(SessionInventory session, T msg, String... systemTags) {
        msg.setSession(session);
        msg.setSystemTags(new ArrayList<>(Arrays.asList(systemTags)));
        return msg;
    }

    @Test
    public void aPluginConfigTagIsTheAdminsOnly() throws Exception {
        declarePluginConfig();

        // the check of a create API's tags and of the tag APIs
        assertTrue(mgr.isOnlyForAdmin(PLUGIN_TAG, TENANT));
        assertFalse(mgr.isOnlyForAdmin(PLUGIN_TAG, ADMIN));
        assertFalse(mgr.isOnlyForAdmin(PLATFORM_TAG, TENANT));

        // the system tags of any other API, which may reach the tag manager too
        assertEquals(PLUGIN_TAG, mgr.pluginConfigTagRefused(
                by(TENANT, new APIAttachL3NetworkToVmMsg(), "l3::other", PLUGIN_TAG)));
        assertNull(mgr.pluginConfigTagRefused(by(ADMIN, new APIAttachL3NetworkToVmMsg(), PLUGIN_TAG)));
        assertNull(mgr.pluginConfigTagRefused(by(TENANT, new APIAttachL3NetworkToVmMsg(), PLATFORM_TAG)));
        assertNull(mgr.pluginConfigTagRefused(by(TENANT, new APIAttachL3NetworkToVmMsg())));
        // a create API's tags take the create check, as before
        assertNull(mgr.pluginConfigTagRefused(by(TENANT, new APICreateVmInstanceMsg(), PLUGIN_TAG)));
    }

    @Test
    public void otherTagsKeepTheirRules() throws Exception {
        declarePluginConfig();
        mgr.featurePluginLoaded(plugin("tpm", loadApart(TpmTags.class)));

        // an admin-only tag stays the admin's on the create and tag APIs, and is not checked on the other APIs
        assertTrue(mgr.isOnlyForAdmin("tpm::option::on", TENANT));
        assertFalse(mgr.isOnlyForAdmin("tpm::option::on", ADMIN));
        assertNull(mgr.pluginConfigTagRefused(by(TENANT, new APIAttachL3NetworkToVmMsg(), "tpm::option::on")));
        assertFalse(mgr.isOnlyForAdmin("other::level::1", TENANT));

        // once the plugin's configs are gone its tag is an unknown resource config, which the existing checks refuse
        Field g = TagManagerImpl.class.getDeclaredField("gcf");
        g.setAccessible(true);
        ((GlobalConfigFacadeImpl) g.get(mgr)).removePluginConfigs("tpm");
        assertFalse(mgr.isOnlyForAdmin(PLUGIN_TAG, TENANT));
    }
}
