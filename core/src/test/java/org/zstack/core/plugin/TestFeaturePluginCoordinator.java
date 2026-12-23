package org.zstack.core.plugin;

import org.apache.commons.io.FileUtils;
import org.junit.AfterClass;
import org.junit.Before;
import org.junit.BeforeClass;
import org.junit.Test;
import org.zstack.core.CoreGlobalProperty;
import org.zstack.core.cloudbus.CloudBus;
import org.zstack.core.componentloader.PluginExtension;
import org.zstack.core.componentloader.PluginRegistry;
import org.zstack.core.componentloader.PluginRegistryImpl;
import org.zstack.core.thread.Task;
import org.zstack.core.thread.ThreadFacade;
import org.zstack.header.core.ReturnValueCompletion;
import org.zstack.header.identity.rbac.RBAC;
import org.zstack.header.core.external.plugin.FeaturePluginInventory;
import org.zstack.header.core.external.plugin.FeaturePluginVO;
import org.zstack.header.core.external.plugin.FetchFeaturePluginPackageMsg;
import org.zstack.header.core.external.plugin.FetchFeaturePluginPackageReply;
import org.zstack.header.core.external.plugin.APIGetFeaturePluginsReply;
import org.zstack.header.core.external.plugin.GetFeaturePluginsOnNodeReply;
import org.zstack.header.core.external.plugin.SyncFeaturePluginPackageMsg;
import org.zstack.header.errorcode.ErrorCode;
import org.zstack.header.errorcode.OperationFailureException;
import org.zstack.header.exception.CloudRuntimeException;
import org.zstack.header.managementnode.ManagementNodeChangeListener;
import org.zstack.header.managementnode.ManagementNodeReadyExtensionPoint;
import org.zstack.header.managementnode.ManagementNodeVO;
import org.zstack.header.message.MessageReply;
import org.zstack.header.message.NeedReplyMessage;
import org.zstack.header.plugin.sdk.LicenseCheckPoint;
import org.zstack.header.plugin.sdk.PluginDescriptor;
import org.zstack.header.plugin.sdk.PluginLicenseChecker;
import org.zstack.utils.gson.JSONObjectUtil;

import java.io.File;
import java.lang.reflect.Constructor;
import java.lang.reflect.Field;
import java.lang.reflect.Proxy;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.time.OffsetDateTime;
import java.time.format.DateTimeFormatter;
import java.util.*;
import java.util.concurrent.Callable;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

/**
 * FeaturePluginCoordinator.apply with the records in a folder of its own and a loader that only remembers what it
 * loaded; the steps of an uninstall, of an undone install and of a fetch at start with zstack-ctl and the other
 * management nodes scripted.
 */
public class TestFeaturePluginCoordinator {
    private static final String SHA_OLD = repeat('a');
    private static final String SHA_NEW = repeat('b');
    private static File dataDir;
    private static String platformDataDir;

    private StubLoader loader;
    private FeaturePluginCoordinator coordinator;

    private static String repeat(char c) {
        char[] chars = new char[64];
        Arrays.fill(chars, c);
        return new String(chars);
    }

    static class StubLoader extends FeaturePluginLoader {
        final Map<String, File> loaded = new HashMap<>();
        // the package folder whose version cannot be registered; the loader goes back to the old one
        File refused;
        String cannotUnload;
        private final Set<String> retiring = new HashSet<>();

        @Override
        synchronized boolean retiring(String id) {
            return retiring.contains(id);
        }

        final Map<String, List<RBAC.Role>> roles = new HashMap<>();

        @Override
        List<RBAC.Role> contractRoles(String id) {
            return roles.getOrDefault(id, Collections.emptyList());
        }

        @Override
        public boolean isLoaded(String id) {
            return loaded.containsKey(id);
        }

        @Override
        public Set<String> loadedIds() {
            return new HashSet<>(loaded.keySet());
        }

        @Override
        public Map<String, ClassLoader> classLoaders() {
            return new HashMap<>();
        }

        @Override
        public LoadedFeaturePlugin load(String id, File dir) {
            loaded.put(id, dir);
            return new LoadedFeaturePlugin(id, getClass().getClassLoader(), Collections.emptyList(),
                    Collections.emptyMap(), Collections.emptyList(), null);
        }

        @Override
        public LoadedFeaturePlugin switchTo(String id, File dir) {
            if (dir.equals(refused)) {
                throw new CloudRuntimeException(String.format("feature plugin %s cannot be loaded: refused", id));
            }
            return load(id, dir);
        }

        @Override
        public void unload(String id) {
            if (id.equals(cannotUnload)) {
                retiring.add(id);
                throw new Busy(id);
            }
            retiring.remove(id);
            loaded.remove(id);
        }
    }

    @BeforeClass
    public static void setUpClass() throws Exception {
        dataDir = Files.createTempDirectory("feature-plugin-test").toFile();
        platformDataDir = CoreGlobalProperty.DATA_DIR;
        CoreGlobalProperty.DATA_DIR = dataDir.getAbsolutePath();
    }

    @AfterClass
    public static void tearDownClass() {
        CoreGlobalProperty.DATA_DIR = platformDataDir;
        FileUtils.deleteQuietly(dataDir);
    }

    @Before
    public void setUp() throws Exception {
        loader = new StubLoader();
        coordinator = new FeaturePluginCoordinator();
        set("loader", loader);
        set("declaredDefaults", new DeclaredDefaults());
        // no license checker
        set("pluginRgty", Proxy.newProxyInstance(getClass().getClassLoader(), new Class[]{PluginRegistry.class},
                (proxy, method, args) -> method.getReturnType() == List.class ? new ArrayList<>() : null));
    }

    private void set(String field, Object value) throws Exception {
        Field f = FeaturePluginCoordinator.class.getDeclaredField(field);
        f.setAccessible(true);
        f.set(coordinator, value);
    }

    private static void record(String id, String version, String sha256) throws Exception {
        File dir = FeaturePlugins.recordDir();
        FileUtils.writeStringToFile(new File(dir, id + ".yaml"), String.format("id: %s\nname: %s\nversion: %s\n"
                + "sha256: %s\nmn:\n  jars: []\n", id, id, version, sha256), StandardCharsets.UTF_8);
        // the records are read again when their folder changed
        dir.setLastModified(dir.lastModified() + 1000);
    }

    private static FeaturePluginInventory installed(String id) {
        return FeaturePlugins.installed().stream().filter(p -> p.getId().equals(id)).findFirst().get();
    }

    @Test
    public void aFailedAdoptedModuleIsVisibleUntilItLoadsAgain() throws Exception {
        String id = "module-probe";
        record(id, "1.0.0", SHA_OLD);
        File path = new File(FeaturePlugins.recordDir(), id + ".yaml");
        try {
            FileUtils.writeStringToFile(path, "adopts: probe\n", StandardCharsets.UTF_8, true);
            FeaturePlugins.refresh();
            coordinator.loadInstalledPlugins();
            assertTrue(FeaturePlugins.failedToLoad().isEmpty());
            record(id, "1.0.1", SHA_NEW);
            FileUtils.writeStringToFile(path, "adopts: probe\n", StandardCharsets.UTF_8, true);
            FeaturePlugins.refresh();
            loader.refused = FeaturePlugins.pluginDir(id, SHA_NEW);
            coordinator.loadInstalledPlugins();
            assertEquals(Collections.singletonList(id), FeaturePlugins.failedToLoad());
            assertEquals(FeaturePluginInventory.STATUS_FAILED, installed(id).getStatus());
            loader.refused = null;
            coordinator.loadInstalledPlugins();
            assertTrue(FeaturePlugins.failedToLoad().isEmpty());
        } finally {
            FileUtils.deleteQuietly(path);
            FeaturePlugins.clearState(id);
            FeaturePlugins.refresh();
        }
    }

    private void setPermittedPlugins(Set<String> permitted) throws Exception {
        PluginLicenseChecker checker = (plugin, point) -> plugin.getLicenseAddon() == null || permitted.contains(plugin.getId())
                ? null : new ErrorCode("test", "expired", "expired");
        set("pluginRgty", Proxy.newProxyInstance(getClass().getClassLoader(), new Class[]{PluginRegistry.class},
                (proxy, method, args) -> args[0] == PluginLicenseChecker.class
                        ? Collections.singletonList(checker) : Collections.emptyList()));
    }

    @Test
    public void licenseRefreshTracksBootedPackageAndKeepsPendingReplacementOut() throws Exception {
        String id = "licensed-restart";
        String publish = "reconcile --json --publish-ui --loaded-sha256=";
        ScriptedCoordinator current = new ScriptedCoordinator();
        List<String> publications = current.calls;
        Set<String> permitted = new HashSet<>();
        coordinator = current;
        set("loader", loader);
        set("declaredDefaults", new DeclaredDefaults());
        setPermittedPlugins(permitted);
        File path = new File(FeaturePlugins.recordDir(), id + ".yaml");
        String parts = "activation: R\nlicense:\n  addon: vtpm\n";
        try {
            record(id, "1.0.0", SHA_OLD);
            FileUtils.writeStringToFile(path, parts, StandardCharsets.UTF_8, true);
            FeaturePlugins.bootRecords().put(id, JSONObjectUtil.toObject("{\"sha256\":\"" + SHA_OLD + "\"}",
                    FeaturePlugins.BootRecord.class));
            coordinator.apply();
            assertEquals(FeaturePluginInventory.STATUS_UNLICENSED, installed(id).getStatus());
            permitted.add(id);
            coordinator.recheckHotLicensedPlugins();
            assertEquals(FeaturePluginInventory.STATUS_LOADED, installed(id).getStatus());
            assertEquals(publish + SHA_OLD, publications.get(publications.size() - 1));

            permitted.clear();
            coordinator.recheckHotLicensedPlugins();
            assertEquals(FeaturePluginInventory.STATUS_UNLICENSED, installed(id).getStatus());
            assertEquals(publish, publications.get(publications.size() - 1));
            int count = publications.size();
            coordinator.recheckHotLicensedPlugins();
            assertEquals(count, publications.size());

            record(id, "2.0.0", SHA_NEW);
            FileUtils.writeStringToFile(path, parts, StandardCharsets.UTF_8, true);
            permitted.add(id);
            coordinator.recheckHotLicensedPlugins();
            assertEquals(FeaturePluginInventory.STATUS_PENDING_RESTART, installed(id).getStatus());
            assertEquals(publish, publications.get(publications.size() - 1));
            assertFalse(loader.isLoaded(id));
        } finally {
            FeaturePlugins.bootRecords().remove(id);
            FeaturePlugins.clearState(id);
            FileUtils.deleteQuietly(path);
            FeaturePlugins.refresh();
        }
    }

    @Test
    public void restoredLicenseAllowsTheSameHotPackageAfterABusyUnload() throws Exception {
        String id = "licensed-busy";
        ScriptedCoordinator current = new ScriptedCoordinator();
        coordinator = current;
        set("loader", loader);
        set("declaredDefaults", new DeclaredDefaults());
        Set<String> permitted = new HashSet<>();
        setPermittedPlugins(permitted);
        File path = new File(FeaturePlugins.recordDir(), id + ".yaml");
        try {
            record(id, "1.0.0", SHA_OLD);
            FileUtils.writeStringToFile(path, "license:\n  addon: vtpm\n", StandardCharsets.UTF_8, true);
            permitted.add(id);
            coordinator.apply();
            assertTrue(loader.isLoaded(id));
            loader.cannotUnload = id;
            permitted.clear();
            coordinator.recheckHotLicensedPlugins();
            assertEquals(FeaturePluginInventory.STATUS_UNLICENSED, installed(id).getStatus());
            assertTrue(loader.isLoaded(id));
            assertEquals("reconcile --json --publish-ui --loaded-sha256=", current.calls.get(current.calls.size() - 1));
            assertTrue(loader.retiring(id));
            permitted.add(id);
            coordinator.recheckHotLicensedPlugins();
            assertTrue(loader.retiring(id));
            assertEquals("reconcile --json --publish-ui --loaded-sha256=", current.calls.get(current.calls.size() - 1));
            loader.cannotUnload = null;
            coordinator.recheckHotLicensedPlugins();
            assertEquals(FeaturePluginInventory.STATUS_LOADED, installed(id).getStatus());
            assertFalse(loader.retiring(id));
            assertEquals("reconcile --json --publish-ui --loaded-sha256=" + SHA_OLD, current.calls.get(current.calls.size() - 1));
        } finally {
            FeaturePlugins.clearState(id);
            FileUtils.deleteQuietly(path);
            FeaturePlugins.refresh();
        }
    }

    @Test
    public void restoredLicenseRequiresRoleReconciliationBeforePublication() throws Exception {
        String id = "licensed-tenant";
        ScriptedCoordinator current = new ScriptedCoordinator();
        coordinator = current;
        set("loader", loader);
        set("declaredDefaults", new DeclaredDefaults());
        File path = new File(FeaturePlugins.recordDir(), id + ".yaml");
        try {
            record(id, "1.0.0", SHA_OLD);
            FileUtils.writeStringToFile(path, "license:\n  addon: vtpm\n", StandardCharsets.UTF_8, true);
            loader.roles.put(id, Collections.singletonList(new RBAC.Role()));
            coordinator.apply();
            assertEquals(FeaturePluginInventory.STATUS_UNLICENSED, installed(id).getStatus());
            setPermittedPlugins(Collections.singleton(id));
            // No provider can restore the package's roles.
            coordinator.recheckHotLicensedPlugins();
            assertFalse(loader.isLoaded(id));
            assertEquals(FeaturePluginInventory.STATUS_FAILED, installed(id).getStatus());
            assertEquals(Collections.singletonList("reconcile --json --publish-ui --loaded-sha256="), current.calls);
        } finally {
            FeaturePlugins.clearState(id);
            FileUtils.deleteQuietly(path);
            FeaturePlugins.refresh();
        }
    }

    @Test
    public void licenseRefreshCannotApplyAConcurrentReplacement() throws Exception {
        String id = "licensed-changing";
        ScriptedCoordinator current = new ScriptedCoordinator();
        coordinator = current;
        set("loader", loader);
        set("declaredDefaults", new DeclaredDefaults());
        File path = new File(FeaturePlugins.recordDir(), id + ".yaml");
        String addon = "license:\n  addon: vtpm\n";
        try {
            record(id, "1.0.0", SHA_OLD);
            FileUtils.writeStringToFile(path, addon, StandardCharsets.UTF_8, true);
            coordinator.apply();
            assertEquals(FeaturePluginInventory.STATUS_UNLICENSED, installed(id).getStatus());
            PluginLicenseChecker checker = (plugin, point) -> {
                if ("1.0.0".equals(plugin.getVersion())) {
                    try {
                        record(id, "2.0.0", SHA_NEW);
                        FileUtils.writeStringToFile(path, addon, StandardCharsets.UTF_8, true);
                    } catch (Exception e) {
                        throw new AssertionError(e);
                    }
                }
                return null;
            };
            set("pluginRgty", Proxy.newProxyInstance(getClass().getClassLoader(), new Class[]{PluginRegistry.class},
                    (proxy, method, args) -> Collections.singletonList(checker)));
            coordinator.recheckHotLicensedPlugins();
            assertEquals(SHA_NEW, installed(id).getSha256());
            assertFalse(loader.isLoaded(id));
            coordinator.recheckHotLicensedPlugins();
            assertFalse(loader.isLoaded(id));
            assertTrue(current.calls.isEmpty());
            assertTrue(coordinator.apply().isEmpty());
            assertTrue(loader.isLoaded(id));
        } finally {
            FeaturePlugins.clearState(id);
            FileUtils.deleteQuietly(path);
            FeaturePlugins.refresh();
        }
    }

    @Test
    public void declaredAddonIsRequiredBeforeStartAndAgainWhenTheNodeReconciles() throws Exception {
        String id = "legacy-license";
        String ordinary = "ordinary";
        List<String> publications = new ArrayList<>();
        coordinator = new FeaturePluginCoordinator() {
            @Override
            void refreshDrivers() {
            }

            @Override
            Map<String, Object> runCtlJson(String args) {
                publications.add(args);
                return Collections.emptyMap();
            }
        };
        set("loader", loader);
        set("declaredDefaults", new DeclaredDefaults());
        set("pluginRgty", Proxy.newProxyInstance(getClass().getClassLoader(), new Class[]{PluginRegistry.class},
                (proxy, method, args) -> Collections.emptyList()));
        record(id, "1.0.0", SHA_OLD);
        record(ordinary, "1.0.0", SHA_OLD);
        File path = new File(FeaturePlugins.recordDir(), id + ".yaml");
        List<String> events = new ArrayList<>();
        try {
            // An existing record has no new contract marker. A missing checker must not grant the add-on.
            FileUtils.writeStringToFile(path, "license:\n  addon: vtpm\n", StandardCharsets.UTF_8, true);
            assertNotNull(coordinator.licenseError(new PluginDescriptor(id, "1.0.0", "vtpm"), LicenseCheckPoint.INSTALL));
            coordinator.loadInstalledPlugins();
            assertFalse(loader.isLoaded(id));
            assertTrue(loader.isLoaded(ordinary));
            assertEquals(FeaturePluginInventory.STATUS_UNLICENSED, installed(id).getStatus());

            PluginLicenseChecker checker = (plugin, point) -> {
                if (plugin.getLicenseAddon() == null) {
                    return null;
                }
                assertEquals("vtpm", plugin.getLicenseAddon());
                assertEquals(LicenseCheckPoint.LOAD, point);
                events.add(plugin.getId());
                if (events.size() == 1) {
                    assertFalse(loader.isLoaded(id));
                    return new ErrorCode("test", "expired", "expired");
                }
                if (events.size() == 3) {
                    throw new IllegalStateException("unavailable");
                }
                return null;
            };
            set("pluginRgty", Proxy.newProxyInstance(getClass().getClassLoader(), new Class[]{PluginRegistry.class},
                    (proxy, method, args) -> args[0] == PluginLicenseChecker.class
                            ? Collections.singletonList(checker) : Collections.emptyList()));
            assertEquals("expired", coordinator.applyAndPublish(false).get(id));
            assertFalse(loader.isLoaded(id));
            assertEquals("reconcile --json --publish-ui --loaded-sha256=", publications.get(publications.size() - 1));
            assertTrue(coordinator.applyAndPublish(false).isEmpty());
            assertTrue(loader.isLoaded(id));
            assertEquals(FeaturePluginInventory.STATUS_LOADED, installed(id).getStatus());
            assertEquals("reconcile --json --publish-ui --loaded-sha256=" + SHA_OLD, publications.get(publications.size() - 1));
            assertTrue(coordinator.applyAndPublish(false).containsKey(id));
            assertEquals("reconcile --json --publish-ui --loaded-sha256=", publications.get(publications.size() - 1));
            assertFalse(loader.isLoaded(id));
            assertTrue(loader.isLoaded(ordinary));
            assertEquals(FeaturePluginInventory.STATUS_UNLICENSED, installed(id).getStatus());
            assertTrue(coordinator.apply().isEmpty());
            assertTrue(loader.isLoaded(id));
            assertEquals(4, events.size());
        } finally {
            for (String name : Arrays.asList(id, ordinary)) {
                FileUtils.deleteQuietly(new File(FeaturePlugins.recordDir(), name + ".yaml"));
                FeaturePlugins.clearState(name);
            }
            FeaturePlugins.refresh();
        }
    }

    @Test
    public void tenantGrantNeedsBothTheCurrentLoaderAndSuccessfulLicenseCheck() throws Exception {
        String id = "tenant-license";
        record(id, "1.0.0", SHA_OLD);
        ClassLoader child = new ClassLoader(getClass().getClassLoader()) {};
        Class<?> api = Proxy.getProxyClass(child, Runnable.class);
        PluginLicenseChecker checker = (descriptor, point) -> id.equals(descriptor.getId())
                && "1.0.0".equals(descriptor.getVersion()) ? new ErrorCode("test", "not licensed", "not licensed") : null;
        set("pluginRgty", Proxy.newProxyInstance(getClass().getClassLoader(), new Class[]{PluginRegistry.class},
                (proxy, method, args) -> args[0] == PluginLicenseChecker.class
                        ? Collections.singletonList(checker) : Collections.emptyList()));
        try {
            assertTrue(coordinator.apply().isEmpty());
            assertEquals(FeaturePluginInventory.STATUS_UNLICENSED, installed(id).getStatus());
            FeaturePlugins.setClassLoaders(Collections.singletonMap(id, child));
            assertFalse(FeaturePlugins.tenantApiReady(id, api));
            record(id, "1.0.1", SHA_NEW);
            assertTrue(coordinator.apply().isEmpty());
            assertFalse(FeaturePlugins.tenantApiReady(id, api));
            FeaturePlugins.setClassLoaders(Collections.singletonMap(id, child));
            assertTrue(FeaturePlugins.tenantApiReady(id, api));
            assertFalse(FeaturePlugins.tenantApiReady(id, Runnable.class));
            FeaturePlugins.setState(id, FeaturePluginInventory.STATUS_FAILED, "failed to restore roles");
            assertFalse(FeaturePlugins.tenantApiReady(id, api));
        } finally {
            FeaturePlugins.setClassLoaders(Collections.emptyMap());
            FeaturePlugins.clearState(id);
            FileUtils.deleteQuietly(new File(FeaturePlugins.recordDir(), id + ".yaml"));
            FeaturePlugins.refresh();
        }
    }

    static class RoleProvider implements FeaturePluginRoleExtensionPoint {
        final List<String> writes = new ArrayList<>();
        boolean refuse;

        @Override
        public void installFeaturePluginRoles(String id, String sha, List<RBAC.Role> roles) {
            if (refuse) {
                throw new CloudRuntimeException("collision");
            }
            writes.add(id + "/" + sha);
        }

        @Override
        public void checkFeaturePluginRolesUnused(String id) {
        }

        @Override
        public void removeFeaturePluginRoles(String id, String sha, List<String> roles) {
            writes.add(id + "/" + sha + "/" + roles);
        }
    }

    @Test
    public void writesRolesOnceAfterPeerSuccessAndReportsProviderFailure() throws Exception {
        Map<String, String> peers = new HashMap<>();
        coordinator = new FeaturePluginCoordinator() {
            @Override
            Map<String, String> syncToPeers(String path, String id) {
                return peers;
            }

            @Override
            Map<String, String> applyAndPublish(boolean agentChanged) {
                return apply();
            }

            @Override
            String managementNodeIp() {
                return "here";
            }
        };
        set("loader", loader);
        set("declaredDefaults", new DeclaredDefaults());
        set("thdf", Proxy.newProxyInstance(getClass().getClassLoader(), new Class[]{ThreadFacade.class},
                (proxy, method, args) -> CompletableFuture.completedFuture(((Task<?>) args[0]).call())));
        RoleProvider provider = new RoleProvider();
        List<String> writes = provider.writes;
        List<FeaturePluginRoleExtensionPoint> providers = new ArrayList<>();
        set("pluginRgty", Proxy.newProxyInstance(getClass().getClassLoader(), new Class[]{PluginRegistry.class},
                (proxy, method, args) -> args[0] == FeaturePluginRoleExtensionPoint.class ? providers : Collections.emptyList()));
        providers.add(provider);
        record("tenant", "1.0.0", SHA_NEW);
        loader.roles.put("tenant", Collections.singletonList(new RBAC.Role()));
        peers.put("peer", "refused");
        assertEquals(peers, coordinator.applyOnAllNodes(null, false, "tenant"));
        assertTrue(writes.isEmpty());
        peers.clear();
        assertTrue(coordinator.applyOnAllNodes(null, false, "tenant").isEmpty());
        assertEquals(Collections.singletonList("tenant/" + SHA_NEW), writes);
        providers.clear();
        assertTrue(coordinator.applyOnAllNodes(null, false, "tenant").containsKey("here"));
        provider.refuse = true;
        providers.add(provider);
        assertTrue(coordinator.applyOnAllNodes(null, false, "tenant").containsKey("here"));
        loader.roles.remove("tenant");
        // Dropping the whole role list on upgrade must still reach the ownership check.
        assertTrue(coordinator.applyOnAllNodes(null, false, "tenant").containsKey("here"));
        loader.cannotUnload = "tenant";
        coordinator.loadInstalledPlugins();
        assertTrue(loader.isLoaded("tenant"));
        assertEquals(FeaturePluginInventory.STATUS_FAILED, installed("tenant").getStatus());
        loader.cannotUnload = null;
        coordinator.loadInstalledPlugins();
        assertFalse(loader.isLoaded("tenant"));
        assertEquals(FeaturePluginInventory.STATUS_FAILED, installed("tenant").getStatus());
    }

    @Test
    public void aRetiringLoadIsFinishedBeforeReapplyingTheSameDigest() throws Exception {
        List<String> events = new ArrayList<>();
        StubLoader busy = new StubLoader() {
            @Override
            boolean retiring(String id) {
                return id.equals("p") && !events.isEmpty();
            }

            @Override
            public void unload(String id) {
                events.add("unload " + id);
                super.unload(id);
            }

            @Override
            public LoadedFeaturePlugin load(String id, File dir) {
                events.add("load " + id);
                return super.load(id, dir);
            }
        };
        set("loader", busy);
        set("declaredDefaults", new DeclaredDefaults());
        record("p", "1.0.0", SHA_OLD);
        assertTrue(coordinator.apply().isEmpty());
        busy.cannotUnload = "p";
        record("other", "1.0.0", SHA_NEW);
        assertTrue(coordinator.apply().containsKey("p"));
        assertTrue(busy.isLoaded("other"));
        busy.cannotUnload = null;
        assertEquals(FeaturePluginInventory.STATUS_FAILED, installed("p").getStatus());
        assertTrue(coordinator.apply().isEmpty());
        assertEquals(FeaturePluginInventory.STATUS_LOADED, installed("p").getStatus());
        assertEquals(Arrays.asList("load p", "unload p", "load other", "unload p", "load p"), events);
    }

    @Test
    public void aPluginBackOnItsOldVersionAfterARefusedUpgradeIsLoaded() throws Exception {
        record("p", "0.9.0", SHA_OLD);
        assertTrue(coordinator.apply().isEmpty());

        // the upgrade: the new version cannot be registered, the loader loads the old one again
        loader.refused = FeaturePlugins.pluginDir("p", SHA_NEW);
        record("p", "1.0.1", SHA_NEW);
        Map<String, String> failures = coordinator.apply();
        assertEquals("feature plugin p cannot be loaded: refused", failures.get("p"));
        assertEquals(FeaturePluginInventory.STATUS_FAILED, installed("p").getStatus());
        assertEquals(FeaturePlugins.pluginDir("p", SHA_OLD), loader.loaded.get("p"));

        // the undo installs the old version again
        record("p", "0.9.0", SHA_OLD);
        assertTrue(coordinator.apply().isEmpty());
        FeaturePluginInventory inv = installed("p");
        assertEquals("0.9.0", inv.getVersion());
        assertEquals(FeaturePluginInventory.STATUS_LOADED, inv.getStatus());
        assertNull(inv.getError());
    }

    /**
     * zstack-ctl answers from a script, and the management nodes apply a change with the failures given.
     */
    static class ScriptedCoordinator extends FeaturePluginCoordinator {
        final List<String> calls = new ArrayList<>();
        final Map<String, String> answers = new HashMap<>();
        final Map<String, String> refused = new HashMap<>();
        Map<String, String> applyFailures = new HashMap<>();
        // what applying a change on all nodes throws, null: it returns applyFailures
        RuntimeException applyError;
        // whether each change applied on all nodes deploys the agent parts
        final List<Boolean> agentChanges = new ArrayList<>();
        // what zstack-ctl changes on this node with a command
        final Map<String, Runnable> effects = new HashMap<>();
        // what the other node lists, null: it does not answer
        List<FeaturePluginInventory> peerPlugins = new ArrayList<>();
        // what the other node's loader holds
        List<String> peerLoaded = new ArrayList<>();
        // what the other node answers of its routers, null: a node of an earlier version
        Map<String, Map<String, Map<String, String>>> peerRouters;
        // whether the other node knows of a running restart of the nodes, null: a node of an earlier version
        Boolean peerRestart = false;
        // whether the unit of the restart started here has ended
        boolean unitEnded;
        // what this node's loader holds
        final StubLoader stubLoader = new StubLoader();

        ScriptedCoordinator() throws Exception {
            Field loader = FeaturePluginCoordinator.class.getDeclaredField("loader");
            loader.setAccessible(true);
            loader.set(this, stubLoader);
            Field defaults = FeaturePluginCoordinator.class.getDeclaredField("declaredDefaults");
            defaults.setAccessible(true);
            defaults.set(this, new DeclaredDefaults());
            Field registry = FeaturePluginCoordinator.class.getDeclaredField("pluginRgty");
            registry.setAccessible(true);
            registry.set(this, Proxy.newProxyInstance(getClass().getClassLoader(), new Class[]{PluginRegistry.class},
                    (proxy, method, args) -> Collections.emptyList()));
            Field bus = FeaturePluginCoordinator.class.getDeclaredField("bus");
            bus.setAccessible(true);
            bus.set(this, Proxy.newProxyInstance(getClass().getClassLoader(), new Class[]{CloudBus.class},
                    (proxy, method, args) -> {
                        if (!"call".equals(method.getName())) {
                            return null;
                        }
                        GetFeaturePluginsOnNodeReply reply = new GetFeaturePluginsOnNodeReply();
                        if (peerPlugins == null) {
                            reply.setError(new ErrorCode("SYS.1001", "timeout", "no reply in 10s"));
                        } else {
                            reply.setInventories(peerPlugins);
                            reply.setLoadedIds(peerLoaded);
                            reply.setNodeUuid("peer");
                            reply.setRouterProblems(peerRouters);
                            reply.setRestartRunning(peerRestart);
                        }
                        return reply;
                    }));
        }

        @Override
        String runCtl(String args) {
            calls.add(args);
            if (effects.containsKey(args)) {
                effects.get(args).run();
            }
            if (refused.containsKey(args)) {
                throw new OperationFailureException(new ErrorCode("ORG_ZSTACK_CORE_PLUGIN_10002", "failed", refused.get(args)));
            }
            return answers.getOrDefault(args, "{}");
        }

        // the arguments of each error made for a user
        final List<Object[]> errors = new ArrayList<>();

        @Override
        ErrorCode error(String fmt, Object... args) {
            errors.add(args);
            return new ErrorCode("ORG_ZSTACK_CORE_PLUGIN_10002", "failed", String.format(fmt, args));
        }

        @Override
        void refreshDrivers() {
        }

        @Override
        boolean restartUnitEnded() {
            return unitEnded;
        }

        @Override
        Map<String, String> applyOnAllNodes(String packagePath, boolean agentChanged, String pluginId) {
            calls.add("APPLY " + packagePath);
            agentChanges.add(agentChanged);
            if (applyError != null) {
                throw applyError;
            }
            return applyFailures;
        }

        @Override
        Map<String, String> applyAndPublish(boolean agentChanged) {
            calls.add("APPLY HERE");
            agentChanges.add(agentChanged);
            return new HashMap<>();
        }

        @Override
        String managementNodeUuid() {
            return "node-one";
        }

        @Override
        String managementNodeIp() {
            return "10.0.0.1";
        }

        @Override
        List<ManagementNodeVO> runningPeers() {
            ManagementNodeVO peer = new ManagementNodeVO();
            peer.setUuid("peer");
            peer.setHostName("10.0.0.2");
            return Collections.singletonList(peer);
        }

        boolean locked;

        @Override
        void withOperationLock(Runnable change) {
            locked = true;
            change.run();
            locked = false;
        }

        // the descriptor zstack-ctl recorded for the install, null: none
        String descriptor;

        @Override
        String recordedDescriptor(String pluginId) {
            return descriptor;
        }
    }

    private static final String REMOVAL = "{\"id\": \"net\", \"backup\": \"/b/net-1.0.0-t.sql.gz\", \"removal\": true,"
            + " \"sha256\": \"" + SHA_OLD + "\"}";

    @Test
    public void listReportsTheLoaderIncludingUnlistedIdsAndDistinguishesSilentPeers() throws Exception {
        ScriptedCoordinator c = new ScriptedCoordinator();
        APIGetFeaturePluginsReply reply = new APIGetFeaturePluginsReply();
        c.peerLoaded.add("net");
        c.installedOnAllNodes(reply);
        assertEquals(Collections.emptyList(), reply.getLoadedIdsByNode().get("10.0.0.1"));
        assertEquals(Collections.singletonList("net"), reply.getLoadedIdsByNode().get("10.0.0.2"));
        assertTrue(reply.getUnknownNodes().isEmpty());

        c.peerLoaded = null;
        c.installedOnAllNodes(reply);
        assertEquals(Collections.singletonList("10.0.0.2"), reply.getUnknownNodes());
        assertFalse(reply.getLoadedIdsByNode().containsKey("10.0.0.2"));
        c.peerPlugins = null;
        c.installedOnAllNodes(reply);
        assertEquals(Collections.singletonList("10.0.0.2"), reply.getUnknownNodes());
        assertFalse(reply.getLoadedIdsByNode().containsKey("10.0.0.2"));
    }

    /** The cluster lock of the plugin operations is held while a node waits for another one. */
    @Test
    public void aNodeThatDoesNotAnswerIsNotWaitedForLongerThanAnInstallTakes() throws Exception {
        ScriptedCoordinator c = new ScriptedCoordinator();
        List<NeedReplyMessage> sent = new ArrayList<>();
        Field bus = FeaturePluginCoordinator.class.getDeclaredField("bus");
        bus.setAccessible(true);
        bus.set(c, Proxy.newProxyInstance(getClass().getClassLoader(), new Class[]{CloudBus.class},
                (proxy, method, args) -> {
                    if (!"call".equals(method.getName())) {
                        return null;
                    }
                    sent.add((NeedReplyMessage) args[0]);
                    MessageReply reply = new MessageReply();
                    reply.setError(new ErrorCode("SYS.1001", "timeout", "no reply"));
                    return reply;
                }));

        assertEquals(Collections.singleton("10.0.0.2"), c.syncToPeers(null, "net").keySet());
        c.answers.put("reconcile --json --dry-run", "{\"missing\": [{\"id\": \"net\", \"sha256\": \"" + SHA_OLD
                + "\", \"packageName\": \"net-1.0.0.zpkg\"}]}");
        c.fetchMissingPackages();

        assertEquals(2, sent.size());
        assertTrue(sent.get(0) instanceof SyncFeaturePluginPackageMsg);
        assertTrue(sent.get(1) instanceof FetchFeaturePluginPackageMsg);
        // the other node may itself wait for a plugin that does not come back
        long longest = TimeUnit.SECONDS.toMillis(120 + 30 + 30 + 47);
        for (NeedReplyMessage msg : sent) {
            assertTrue(msg.getClass().getSimpleName() + " waits " + msg.getTimeout() + " ms",
                    msg.getTimeout() > longest && msg.getTimeout() <= TimeUnit.MINUTES.toMillis(5));
        }
    }

    @Test
    public void anInstallAsksFirstWhetherTheOtherNodesAnswer() throws Exception {
        ScriptedCoordinator c = new ScriptedCoordinator();
        c.checkPeersAnswer();

        c.peerPlugins = null;
        try {
            c.checkPeersAnswer();
            fail("an install goes on although the other node does not answer");
        } catch (OperationFailureException e) {
            assertShown(c.errors.get(0), "10.0.0.2", "did not answer");
        }
        assertTrue(c.calls.isEmpty());
    }

    @Test
    public void theListAsksEachNodeForTheRoutersItManages() throws Exception {
        ScriptedCoordinator c = new ScriptedCoordinator();
        coordinator = c;
        Map<String, Map<String, Map<String, String>>> here = Collections.singletonMap("router-1", Collections.emptyMap());
        List<Object> asked = new ArrayList<>();
        FeaturePluginAgentExtensionPoint routers = new FeaturePluginAgentExtensionPoint() {
            @Override
            public void agentPartsChanged() {
            }

            @Override
            public Map<String, Map<String, Map<String, String>>> routerProblems() {
                return here;
            }

            @Override
            public Map<String, List<Map<String, String>>> deployingRouters(
                    Map<String, Map<String, Map<String, Map<String, String>>>> problemsByNode) {
                asked.add(problemsByNode);
                return Collections.emptyMap();
            }
        };
        set("pluginRgty", Proxy.newProxyInstance(getClass().getClassLoader(), new Class[]{PluginRegistry.class},
                (proxy, method, args) -> args[0] == FeaturePluginAgentExtensionPoint.class
                        ? Collections.singletonList(routers) : Collections.emptyList()));
        c.installedOnAllNodes(new APIGetFeaturePluginsReply());
        assertEquals("a node of an earlier version reported something", Collections.singletonMap("node-one", here), asked.get(0));

        c.peerRouters = Collections.singletonMap("router-2",
                Collections.singletonMap("net", Collections.singletonMap("state", "Failed")));
        c.installedOnAllNodes(new APIGetFeaturePluginsReply());
        Map<String, Object> both = new HashMap<>();
        both.put("node-one", here);
        both.put("peer", c.peerRouters);
        assertEquals(both, asked.get(1));

        c.peerPlugins = null;
        c.installedOnAllNodes(new APIGetFeaturePluginsReply());
        assertEquals("a silent node reported something", Collections.singletonMap("node-one", here), asked.get(2));
    }

    @Test
    public void aPluginLearnsWhereItDoesNotRunFromTheModuleThatDeploysIt() throws Exception {
        ScriptedCoordinator c = new ScriptedCoordinator();
        coordinator = c;
        c.peerRouters = Collections.singletonMap("router-2", Collections.emptyMap());
        List<String> asked = new ArrayList<>();
        Map<String, String> row = Collections.singletonMap("uuid", "u1");
        FeaturePluginAgentExtensionPoint module = new FeaturePluginAgentExtensionPoint() {
            @Override
            public void agentPartsChanged() {
            }

            @Override
            public List<Map<String, String>> hostsNotRunning(String pluginId, Collection<String> hostUuids) {
                asked.add("hosts " + pluginId + " " + hostUuids);
                return "net".equals(pluginId) ? Collections.singletonList(row) : null;
            }

            @Override
            public List<Map<String, String>> routersNotRunning(String pluginId, Collection<String> routerUuids,
                    Map<String, Map<String, Map<String, Map<String, String>>>> problemsByNode) {
                asked.add("routers " + pluginId + " " + routerUuids + " " + problemsByNode);
                if ("broken".equals(pluginId)) {
                    throw new IllegalStateException("inventory unavailable");
                }
                return Collections.emptyList();
            }
        };
        set("pluginRgty", Proxy.newProxyInstance(getClass().getClassLoader(), new Class[]{PluginRegistry.class},
                (proxy, method, args) -> args[0] == FeaturePluginAgentExtensionPoint.class
                        ? Arrays.asList(new FeaturePluginAgentExtensionPoint() {
                            @Override
                            public void agentPartsChanged() {
                            }
                        }, module) : Collections.emptyList()));

        List<Task<?>> submitted = new ArrayList<>();
        List<Object> outcomes = new ArrayList<>();
        ThreadFacade threads = (ThreadFacade) Proxy.newProxyInstance(getClass().getClassLoader(), new Class[]{ThreadFacade.class},
                (proxy, method, args) -> {
                    submitted.add((Task<?>) args[0]);
                    return null;
                });
        for (String[] question : new String[][]{{"net", "host"}, {"net", "router"}, {"ui-only", "host"}, {"net", "cluster"}, {"broken", "router"}}) {
            PluginDeployments query = new PluginDeployments(question[0]);
            for (Object[] field : new Object[][]{{"coordinator", c}, {"thdf", threads}}) {
                Field f = PluginDeployments.class.getDeclaredField((String) field[0]);
                f.setAccessible(true);
                f.set(query, field[1]);
            }
            query.notRunning(question[1], Arrays.asList("u1", "u2", "u1"), new ReturnValueCompletion<List<Map<String, String>>>(null) {
                @Override
                public void success(List<Map<String, String>> rows) {
                    outcomes.add(rows);
                }

                @Override
                public void fail(ErrorCode errorCode) {
                    outcomes.add(errorCode.getDetails());
                }
            });
            assertEquals("the caller waited for other nodes", submitted.size() - 1, outcomes.size());
            submitted.get(submitted.size() - 1).call();
        }
        assertEquals(Arrays.asList(Collections.singletonList(row), Collections.emptyList(), "feature plugin ui-only has no part for host",
                "feature plugin net has no part for cluster", "inventory unavailable"), outcomes);
        Map<String, Object> nodes = new HashMap<>();
        nodes.put("node-one", Collections.emptyMap());
        nodes.put("peer", c.peerRouters);
        assertEquals(Arrays.asList("hosts net [u1, u2]", "routers net [u1, u2] " + nodes, "hosts ui-only [u1, u2]",
                "routers broken [u1, u2] " + nodes), asked);
    }

    @Test
    public void aRestartRunsFromItsStartUntilItsRecordHasAnEnd() throws Exception {
        ScriptedCoordinator c = new ScriptedCoordinator();
        Map<String, String> silent = new LinkedHashMap<>();
        assertFalse(c.restartRunning(silent));

        c.restartStarted = true;
        assertTrue("started here, no record yet", c.restartRunning(silent));
        c.unitEnded = true;
        assertFalse("ended before it wrote a record", c.restartRunning(silent));

        File record = new File(FeaturePlugins.recordDir().getParentFile(), "apply-result.json");
        String now = OffsetDateTime.now().format(DateTimeFormatter.ofPattern("yyyy-MM-dd'T'HH:mm:ssxx"));
        try {
            FileUtils.writeStringToFile(record, "{\"startedAt\": \"" + now + "\", \"step\": \"peer\"}", StandardCharsets.UTF_8);
            assertTrue(c.restartRunning(silent));
            FileUtils.writeStringToFile(record, "{\"startedAt\": \"" + now + "\", \"finishedAt\": \"" + now
                    + "\", \"step\": \"done\"}", StandardCharsets.UTF_8);
            assertFalse(c.restartRunning(silent));
        } finally {
            FileUtils.deleteQuietly(record);
        }
        assertTrue(silent.isEmpty());
    }

    @Test
    public void aRestartOnTheOtherNodeIsSeenHere() throws Exception {
        ScriptedCoordinator c = new ScriptedCoordinator();
        Map<String, String> silent = new LinkedHashMap<>();
        c.peerRestart = true;
        assertTrue(c.restartRunning(silent));
        assertTrue(silent.isEmpty());
    }

    @Test
    public void aNodeThatDoesNotTellOfARestartIsNamed() throws Exception {
        ScriptedCoordinator c = new ScriptedCoordinator();
        Map<String, String> silent = new LinkedHashMap<>();
        c.peerRestart = null;
        assertFalse(c.restartRunning(silent));
        assertEquals(Collections.singletonMap("10.0.0.2", "restart state unavailable"), silent);

        silent.clear();
        c.peerPlugins = null;
        assertFalse(c.restartRunning(silent));
        assertEquals(Collections.singleton("10.0.0.2"), silent.keySet());
        assertTrue(silent.get("10.0.0.2"), silent.get("10.0.0.2").startsWith("it did not answer: "));
    }

    @Test
    public void removeRolesOnlyWithBackupAndAfterAllPeersUnload() throws Exception {
        ScriptedCoordinator c = new ScriptedCoordinator();
        coordinator = c;
        RoleProvider provider = new RoleProvider();
        set("pluginRgty", Proxy.newProxyInstance(getClass().getClassLoader(), new Class[]{PluginRegistry.class},
                (proxy, method, args) -> args[0] == FeaturePluginRoleExtensionPoint.class
                        ? Collections.singletonList(provider) : Collections.emptyList()));
        String withRoles = REMOVAL.replace("}", ", \"roleUuids\": [\"r1\"]}");
        c.answers.put("uninstall net --json", withRoles);
        c.answers.put("remove-data net --json --sha256 " + SHA_OLD, "{}");
        c.peerLoaded.add("net");
        try {
            c.uninstall("net");
            fail("peer still loaded");
        } catch (CloudRuntimeException expected) {
            assertTrue(expected.getMessage().contains("could not unload"));
        }
        c.peerLoaded.clear();
        c.answers.put("uninstall net --json", withRoles.replace("/b/net-1.0.0-t.sql.gz", ""));
        try {
            c.uninstall("net");
            fail("missing backup");
        } catch (CloudRuntimeException expected) {
            assertTrue(expected.getMessage().contains("missing role backup"));
        }
        assertTrue(provider.writes.isEmpty());
        c.answers.put("uninstall net --json", withRoles);
        c.uninstall("net");
        assertEquals(Collections.singletonList("net/" + SHA_OLD + "/[r1]"), provider.writes);
    }

    @Test
    public void anUninstallRemovesTheDataOnlyOnceEveryNodeHasUnloadedThePlugin() throws Exception {
        ScriptedCoordinator c = new ScriptedCoordinator();
        c.answers.put("uninstall net --json", REMOVAL);
        c.answers.put("remove-data net --json --sha256 " + SHA_OLD, "{\"id\": \"net\", \"backup\": \"/b/net-t.sql.gz\"}");
        // the other node runs another plugin only
        FeaturePluginInventory other = new FeaturePluginInventory();
        other.setId("other");
        other.setStatus(FeaturePluginInventory.STATUS_LOADED);
        c.peerPlugins = Collections.singletonList(other);
        assertEquals("/b/net-t.sql.gz", c.uninstall("net"));
        assertEquals(Arrays.asList("uninstall net --json", "APPLY null", "remove-data net --json --sha256 " + SHA_OLD), c.calls);
        // zstack-ctl changed no agent part
        assertEquals(Collections.singletonList(false), c.agentChanges);
    }

    private static final String EARLIER = "{\"id\": \"net\", \"agentChanged\": false, \"uiChanged\": false,"
            + " \"backup\": null, \"dataKept\": null, \"removal\": true, \"sha256\": \"" + SHA_OLD + "\","
            + " \"earlier\": true}";

    @Test
    public void anUninstallThatFinishesAnEarlierOneDeploysTheAgentParts() throws Exception {
        // the earlier uninstall took the agent part out of the index without deploying it to the hosts
        ScriptedCoordinator c = new ScriptedCoordinator();
        c.answers.put("uninstall net --json", EARLIER);
        c.answers.put("remove-data net --json --sha256 " + SHA_OLD, "{\"id\": \"net\", \"backup\": \"/b/net-t.sql.gz\"}");
        assertEquals("/b/net-t.sql.gz", c.uninstall("net"));
        assertEquals(Arrays.asList("uninstall net --json", "reconcile --json", "APPLY null",
                "remove-data net --json --sha256 " + SHA_OLD), c.calls);
        assertEquals(Collections.singletonList(true), c.agentChanges);
    }

    private static void loaded(String id) throws Exception {
        record(id, "1.0.0", SHA_OLD);
        FeaturePlugins.setState(id, FeaturePluginInventory.STATUS_LOADED, null);
    }

    private static void removeRecord(String id) {
        File dir = FeaturePlugins.recordDir();
        FileUtils.deleteQuietly(new File(dir, id + ".yaml"));
        dir.setLastModified(dir.lastModified() + 1000);
        FeaturePlugins.clearState(id);
    }

    @Test
    public void anUninstallThatFinishesAnEarlierOneOnAnotherNodeUnloadsThePluginHere() throws Exception {
        // the first phase ran by hand on the other node: this node's records still list the plugin, loaded
        loaded("net");
        try {
            ScriptedCoordinator c = new ScriptedCoordinator();
            c.answers.put("uninstall net --json", EARLIER);
            c.answers.put("remove-data net --json --sha256 " + SHA_OLD, "{\"id\": \"net\", \"backup\": \"/b/net-t.sql.gz\"}");
            // zstack-ctl brings this node's records to the desired state
            c.effects.put("reconcile --json", () -> removeRecord("net"));
            assertEquals("/b/net-t.sql.gz", c.uninstall("net"));
            assertEquals(Arrays.asList("uninstall net --json", "reconcile --json", "APPLY null",
                    "remove-data net --json --sha256 " + SHA_OLD), c.calls);
        } finally {
            removeRecord("net");
        }
    }

    @Test
    public void aNodeThatStillListsThePluginKeepsItsDataAndIsNamed() throws Exception {
        // this node: its unload was not done, though no failure was reported
        loaded("net");
        try {
            ScriptedCoordinator c = new ScriptedCoordinator();
            c.answers.put("uninstall net --json", REMOVAL);
            try {
                c.uninstall("net");
                fail("the uninstall reports the data kept");
            } catch (CloudRuntimeException e) {
                assertTrue(e.getMessage(), e.getMessage().contains("[10.0.0.1] could not unload it"));
                assertTrue(e.getMessage(), e.getMessage().contains("its data is kept (backed up to /b/net-1.0.0-t.sql.gz"));
                assertTrue(e.getMessage(), e.getMessage().contains("install the same package again, then uninstall it"));
            }
            assertEquals(Arrays.asList("uninstall net --json", "APPLY null"), c.calls);
        } finally {
            removeRecord("net");
        }

        // the other node
        ScriptedCoordinator c = new ScriptedCoordinator();
        c.answers.put("uninstall net --json", REMOVAL);
        FeaturePluginInventory inv = new FeaturePluginInventory();
        inv.setId("net");
        inv.setStatus(FeaturePluginInventory.STATUS_LOADED);
        c.peerPlugins = Collections.singletonList(inv);
        try {
            c.uninstall("net");
            fail("the uninstall reports the data kept");
        } catch (CloudRuntimeException e) {
            assertTrue(e.getMessage(), e.getMessage().contains("[10.0.0.2] could not unload it"));
            assertTrue(e.getMessage(), e.getMessage().contains("Loaded"));
        }
        assertEquals(Arrays.asList("uninstall net --json", "APPLY null"), c.calls);
    }

    @Test
    public void aNodeWhoseLoaderStillHoldsThePluginKeepsTheData() throws Exception {
        // its records no longer list the plugin, its unload has not run yet
        ScriptedCoordinator c = new ScriptedCoordinator();
        c.answers.put("uninstall net --json", REMOVAL);
        c.stubLoader.loaded.put("net", FeaturePlugins.pluginDir("net", SHA_OLD));
        try {
            c.uninstall("net");
            fail("the uninstall reports the data kept");
        } catch (CloudRuntimeException e) {
            assertTrue(e.getMessage(), e.getMessage().contains("[10.0.0.1] could not unload it"));
            assertTrue(e.getMessage(), e.getMessage().contains("still has the plugin loaded"));
        }
        assertEquals(Arrays.asList("uninstall net --json", "APPLY null"), c.calls);

        // the other node
        c = new ScriptedCoordinator();
        c.answers.put("uninstall net --json", REMOVAL);
        c.peerLoaded = Collections.singletonList("net");
        try {
            c.uninstall("net");
            fail("the uninstall reports the data kept");
        } catch (CloudRuntimeException e) {
            assertTrue(e.getMessage(), e.getMessage().contains("[10.0.0.2] could not unload it"));
        }
        assertEquals(Arrays.asList("uninstall net --json", "APPLY null"), c.calls);
    }

    @Test
    public void aReconcileThatFailsInAReRunIsNamedWithItsReason() throws Exception {
        loaded("net");
        try {
            ScriptedCoordinator c = new ScriptedCoordinator();
            c.answers.put("uninstall net --json", EARLIER);
            c.refused.put("reconcile --json", "cannot lay out plugin net: No space left on device");
            try {
                c.uninstall("net");
                fail("the uninstall reports the data kept");
            } catch (CloudRuntimeException e) {
                assertTrue(e.getMessage(), e.getMessage().contains("[10.0.0.1] could not unload it"));
                assertTrue(e.getMessage(), e.getMessage().contains("its reconcile failed: cannot lay out plugin net:"
                        + " No space left on device"));
            }
            assertEquals(Arrays.asList("uninstall net --json", "reconcile --json", "APPLY null"), c.calls);
        } finally {
            removeRecord("net");
        }
    }

    @Test
    public void theUndoOfAFirstInstallKeepsWhatItCreatedWhileANodeRunsThePlugin() throws Exception {
        ScriptedCoordinator c = new ScriptedCoordinator();
        c.stubLoader.loaded.put("net", FeaturePlugins.pluginDir("net", SHA_NEW));
        String kept = c.undoInstall("net", null, SHA_NEW, Collections.singletonList("table:NetTaskVO"));
        assertTrue(kept, kept.contains("the data the install created is kept") && kept.contains("[10.0.0.1]")
                && kept.contains("still has the plugin loaded") && kept.contains("stop every management node")
                && kept.contains("--created table:NetTaskVO"));
        assertEquals(Arrays.asList("uninstall net --json --rollback", "APPLY null"), c.calls);

        // the other node still lists it
        c = new ScriptedCoordinator();
        FeaturePluginInventory inv = new FeaturePluginInventory();
        inv.setId("net");
        inv.setStatus(FeaturePluginInventory.STATUS_LOADED);
        c.peerPlugins = Collections.singletonList(inv);
        kept = c.undoInstall("net", null, SHA_NEW, Collections.singletonList("table:NetTaskVO"));
        assertTrue(kept, kept.contains("kept") && kept.contains("[10.0.0.2]"));
        assertEquals(Arrays.asList("uninstall net --json --rollback", "APPLY null"), c.calls);
    }

    @Test
    public void aNodeThatDoesNotAnswerKeepsTheData() throws Exception {
        ScriptedCoordinator c = new ScriptedCoordinator();
        c.answers.put("uninstall net --json", REMOVAL);
        c.peerPlugins = null;
        try {
            c.uninstall("net");
            fail("the uninstall reports the data kept");
        } catch (CloudRuntimeException e) {
            assertTrue(e.getMessage(), e.getMessage().contains("[10.0.0.2] could not unload it"));
            assertTrue(e.getMessage(), e.getMessage().contains("install the same package again, then uninstall it"));
        }
        assertEquals(Arrays.asList("uninstall net --json", "APPLY null"), c.calls);
    }

    @Test
    public void aNodeThatCouldNotUnloadThePluginKeepsItsData() throws Exception {
        ScriptedCoordinator c = new ScriptedCoordinator();
        c.answers.put("uninstall net --json", REMOVAL);
        c.applyFailures = Collections.singletonMap("10.0.0.2", "timeout");
        try {
            c.uninstall("net");
            fail("the uninstall reports the data kept");
        } catch (CloudRuntimeException e) {
            assertTrue(e.getMessage(), e.getMessage().contains("[10.0.0.2] could not unload it"));
            assertTrue(e.getMessage(), e.getMessage().contains("its data is kept (backed up to /b/net-1.0.0-t.sql.gz"));
            assertTrue(e.getMessage(), e.getMessage().contains("install the same package again, then uninstall it"));
        }
        assertEquals(Arrays.asList("uninstall net --json", "APPLY null"), c.calls);
    }

    @Test
    public void aRemovalThatFailsAfterTheUnloadSaysTheDataIsKept() throws Exception {
        ScriptedCoordinator c = new ScriptedCoordinator();
        c.answers.put("uninstall net --json", REMOVAL);
        c.refused.put("remove-data net --json --sha256 " + SHA_OLD, "cannot back up the data of plugin net, nothing is removed: disk full");
        try {
            c.uninstall("net");
            fail("the uninstall reports the data kept");
        } catch (CloudRuntimeException e) {
            assertTrue(e.getMessage(), e.getMessage().contains("unloaded, but its data could not be deleted: cannot back up"));
        }
    }

    private List<Object> captureReplies(ScriptedCoordinator c) throws Exception {
        List<Object> replies = new ArrayList<>();
        Field bus = FeaturePluginCoordinator.class.getDeclaredField("bus");
        bus.setAccessible(true);
        bus.set(c, Proxy.newProxyInstance(getClass().getClassLoader(), new Class[]{CloudBus.class},
                (proxy, method, args) -> method.getName().equals("reply") ? replies.add(args[1]) : null));
        return replies;
    }

    @Test
    public void incompatibleUpgradeLeavesTheRunningPeerAlone() throws Exception {
        record("test-upgrade", "1.0.0", SHA_OLD);
        FeaturePlugins.refresh();
        try {
            ScriptedCoordinator c = new ScriptedCoordinator();
            List<Object> replies = captureReplies(c);
            SyncFeaturePluginPackageMsg msg = new SyncFeaturePluginPackageMsg();
            msg.setPluginId("test-upgrade");
            msg.setSha256(SHA_NEW);
            String preview = "reconcile --json --dry-run";
            String rejected = "{\"skipped\":[{\"id\":\"test-upgrade\",\"status\":\"Incompatible\",\"reason\":\"missing toolkit\"}]}";
            c.answers.put(preview, rejected);
            c.syncFromPeer(msg);
            assertEquals(Collections.singletonList(preview), c.calls);
            assertFalse(((MessageReply) replies.get(0)).isSuccess());
            assertTrue(((MessageReply) replies.get(0)).getError().getReadableDetails().contains("missing toolkit"));
            assertEquals(SHA_OLD, installed("test-upgrade").getSha256());

            // An unrelated refusal must not block the retry.
            c.calls.clear();
            c.answers.put(preview, rejected.replace("test-upgrade", "other"));
            c.syncFromPeer(msg);
            assertEquals(Arrays.asList(preview, "reconcile --json", "APPLY HERE"), c.calls);
            assertTrue(((MessageReply) replies.get(1)).isSuccess());
        } finally {
            FileUtils.deleteQuietly(new File(FeaturePlugins.recordDir(), "test-upgrade.yaml"));
            FeaturePlugins.refresh();
        }
    }

    // a user reads the translation of the error code, filled with the arguments of the error
    private static void assertShown(Object[] args, String... parts) throws Exception {
        for (String locale : new String[]{"zh_CN", "en_US"}) {
            String shown = String.format(TestFeaturePluginHookCalls.templates(new File(TestFeaturePluginHookCalls.LOCALES,
                    "global-error-" + locale + ".json")).get("ORG_ZSTACK_CORE_PLUGIN_10002"), args);
            for (String part : parts) {
                assertTrue(shown, shown.contains(part));
            }
        }
    }

    @Test
    public void aUserReadsWhyAnInstallIsUndoneOnEachNode() throws Exception {
        ScriptedCoordinator c = new ScriptedCoordinator();
        Map<String, String> failures = new LinkedHashMap<>();
        failures.put("10.0.0.1", "missing toolkit");
        failures.put("10.0.0.2", "no such bean");
        c.installUndone("net", failures, "its data is kept");
        assertShown(c.errors.get(0), "net", "10.0.0.1=missing toolkit", "10.0.0.2=no such bean", "its data is kept");
    }

    @Test
    public void aUserReadsWhyAPackageIsNotPassedOn() throws Exception {
        ScriptedCoordinator c = new ScriptedCoordinator();
        captureReplies(c);
        SyncFeaturePluginPackageMsg damaged = new SyncFeaturePluginPackageMsg();
        damaged.setPackageName("net-1.0.0.zpkg");
        damaged.setSha256(SHA_NEW);
        damaged.setContent(Base64.getEncoder().encodeToString("bytes".getBytes(StandardCharsets.UTF_8)));
        c.syncFromPeer(damaged);
        assertShown(c.errors.get(0), "net-1.0.0.zpkg", "damaged in transit");

        c.answers.put("list --json", "[]");
        FetchFeaturePluginPackageMsg unknown = new FetchFeaturePluginPackageMsg();
        unknown.setSha256(SHA_NEW);
        c.handle(unknown);
        assertShown(c.errors.get(1), "no feature plugin package", SHA_NEW);
    }

    @Test
    public void aPeerComparesItsAgentPartsAtEverySync() throws Exception {
        // a by-hand command changed this node's index without a push: its reconcile reports no change
        ScriptedCoordinator c = new ScriptedCoordinator();
        c.answers.put("reconcile --json", "{\"agentChanged\": false}");
        List<Object> replies = captureReplies(c);
        c.syncFromPeer(new SyncFeaturePluginPackageMsg());
        assertEquals(Arrays.asList("reconcile --json", "APPLY HERE"), c.calls);
        assertEquals(Collections.singletonList(true), c.agentChanges);
        assertEquals(1, replies.size());
        assertTrue(((MessageReply) replies.get(0)).isSuccess());
    }

    @Test
    public void anotherNodeGetsAnAnswerAlsoWhenAnErrorIsThrownHere() throws Exception {
        ScriptedCoordinator c = new ScriptedCoordinator();
        List<Object> replies = captureReplies(c);
        for (String command : Arrays.asList("reconcile --json", "list --json")) {
            c.effects.put(command, () -> {
                throw new NoClassDefFoundError("org/zstack/Missing");
            });
        }
        c.syncFromPeer(new SyncFeaturePluginPackageMsg());
        c.handle(new FetchFeaturePluginPackageMsg());
        assertEquals(2, replies.size());
        for (Object reply : replies) {
            assertTrue(((MessageReply) reply).getError().getDetails().contains("NoClassDefFoundError: org/zstack/Missing"));
        }
    }

    @Test
    public void anUninstallWithoutThePackageChecksumRemovesNothing() throws Exception {
        ScriptedCoordinator c = new ScriptedCoordinator();
        c.answers.put("uninstall net --json", "{\"id\": \"net\", \"removal\": true, \"sha256\": \"x;reboot\"}");
        try {
            c.uninstall("net");
            fail("the uninstall reports the data kept");
        } catch (CloudRuntimeException e) {
            assertTrue(e.getMessage(), e.getMessage().contains("its data is kept"));
        }
        assertEquals(Arrays.asList("uninstall net --json", "APPLY null"), c.calls);
    }

    @Test
    public void aNodeThatStartedDuringAnUninstallUnloadsThePluginWhenReady() throws Exception {
        // it laid out and loaded the plugin before the uninstall took it out of the desired state
        ScriptedCoordinator c = new ScriptedCoordinator();
        c.answers.put("reconcile --json --dry-run", "{\"missing\": [], \"removed\": [\"net\"]}");
        c.fetchMissingPackages();
        assertEquals(Arrays.asList("reconcile --json --dry-run", "reconcile --json --dry-run", "reconcile --json", "APPLY HERE"), c.calls);
        // nothing changed: nothing to do
        c = new ScriptedCoordinator();
        c.answers.put("reconcile --json --dry-run", "{\"missing\": [], \"removed\": []}");
        c.fetchMissingPackages();
        assertEquals(Collections.singletonList("reconcile --json --dry-run"), c.calls);
    }

    @Test
    public void whatAnotherNodeLeftUndoneIsDoneWhenItLeavesOrIsBack() throws Exception {
        // it changed the desired state and went away before it told this node, which has the package already
        ScriptedCoordinator c = new ScriptedCoordinator();
        c.answers.put("reconcile --json --dry-run", "{\"missing\": [], \"removed\": [], \"materialized\": [\"net\"]}");
        List<String> done = Arrays.asList("reconcile --json --dry-run", "reconcile --json --dry-run", "reconcile --json", "APPLY HERE");
        // an operation waits 5 seconds only: a look that finds nothing takes no lock
        c.effects.put("reconcile --json --dry-run", () -> assertEquals(c.calls.size() > 1, c.locked));
        c.effects.put("reconcile --json", () -> assertTrue("beside an operation of a node", c.locked));
        Field thdf = FeaturePluginCoordinator.class.getDeclaredField("thdf");
        thdf.setAccessible(true);
        thdf.set(c, Proxy.newProxyInstance(getClass().getClassLoader(), new Class[]{ThreadFacade.class}, (proxy, method, args) -> {
            ((Callable<?>) args[0]).call();
            return null;
        }));

        c.nodeJoin(null);
        c.nodeLeft(null);
        assertEquals("the ready hook of a starting node does it", Collections.emptyList(), c.calls);
        c.managementNodeReady();
        assertEquals(done, c.calls);
        c.calls.clear();
        c.nodeJoin(null);
        assertEquals(done, c.calls);
        c.calls.clear();
        c.nodeLeft(null);
        assertEquals(done, c.calls);
    }

    @Test
    public void whatRunsHereStaysWhileTheDesiredStateCannotBeReachedHere() throws Exception {
        // another node upgraded the plugin and went away; zstack-ctl would take the old version out
        ScriptedCoordinator c = new ScriptedCoordinator();
        String plan = "{\"missing\": [%s], \"removed\": [\"net\"], \"materialized\": [],"
                + " \"skipped\": [{\"id\": \"net\", \"status\": \"%s\", \"reason\": \"\"}]}";
        String missing = "{\"id\": \"net\", \"sha256\": \"" + SHA_NEW + "\", \"packageName\": \"net-1.1.0.zpkg\"}";
        c.answers.put("reconcile --json --dry-run", String.format(plan, missing, "PackageMissing"));
        MessageReply refusal = new MessageReply();
        refusal.setError(new ErrorCode("SYS.1001", "timeout", "no reply"));
        FetchFeaturePluginPackageReply content = new FetchFeaturePluginPackageReply();
        content.setPackageName("net-1.1.0.zpkg");
        content.setContent(Base64.getEncoder().encodeToString("bytes".getBytes(StandardCharsets.UTF_8)));
        MessageReply[] answer = {refusal};
        Field bus = FeaturePluginCoordinator.class.getDeclaredField("bus");
        bus.setAccessible(true);
        bus.set(c, Proxy.newProxyInstance(getClass().getClassLoader(), new Class[]{CloudBus.class}, (proxy, method, args) -> {
            if (!"call".equals(method.getName())) {
                return null;
            }
            if (answer[0] == content) {
                c.answers.put("reconcile --json --dry-run", "{\"missing\": [], \"removed\": [], \"materialized\": [\"net\"], \"skipped\": []}");
            }
            return answer[0];
        }));
        c.fetchMissingPackages();
        assertFalse(c.calls.toString(), c.calls.contains("reconcile --json"));

        // a host is being added whose system is not known yet
        c.answers.put("reconcile --json --dry-run", String.format(plan, "", "Incompatible"));
        c.fetchMissingPackages();
        assertFalse(c.calls.toString(), c.calls.contains("reconcile --json"));

        // the node is back
        c.answers.put("reconcile --json --dry-run", String.format(plan, missing, "PackageMissing"));
        answer[0] = content;
        c.fetchMissingPackages();
        assertEquals(Arrays.asList("reconcile --json", "APPLY HERE"), c.calls.subList(c.calls.size() - 2, c.calls.size()));
    }

    @Test
    public void aPluginWhoseDataStaysIsOnlyUnloaded() throws Exception {
        ScriptedCoordinator c = new ScriptedCoordinator();
        c.answers.put("uninstall net --json", "{\"id\": \"net\", \"backup\": null, \"removal\": false, \"dataKept\": \"kept\"}");
        c.applyFailures = Collections.singletonMap("10.0.0.2", "timeout");
        assertNull(c.uninstall("net"));
        assertEquals(Arrays.asList("uninstall net --json", "APPLY null"), c.calls);
    }

    @Test
    public void theUndoOfAFirstInstallRemovesWhatItCreatedOnceThePluginIsUnloaded() throws Exception {
        ScriptedCoordinator c = new ScriptedCoordinator();
        c.answers.put("remove-data net --json --sha256 " + SHA_NEW + " --created table:NetTaskVO,config:tickInterval",
                "{\"id\": \"net\", \"backup\": \"/b/net-t.sql.gz\"}");
        // the refusal says what was removed and where the backup is
        assertEquals("the data the install created was removed, backed up to /b/net-t.sql.gz on management node"
                + " 10.0.0.1", c.undoInstall("net", null, SHA_NEW, Arrays.asList("table:NetTaskVO", "config:tickInterval")));
        assertEquals(Arrays.asList("uninstall net --json --rollback", "APPLY null",
                "remove-data net --json --sha256 " + SHA_NEW + " --created table:NetTaskVO,config:tickInterval"), c.calls);
    }

    @Test
    public void theUndoOfAFirstInstallAddsNothingWhenNothingOfItWasLeftToRemove() throws Exception {
        ScriptedCoordinator c = new ScriptedCoordinator();
        c.answers.put("remove-data net --json --sha256 " + SHA_NEW + " --created table:NetTaskVO",
                "{\"id\": \"net\", \"backup\": null}");
        assertNull(c.undoInstall("net", null, SHA_NEW, Collections.singletonList("table:NetTaskVO")));
    }

    @Test
    public void theUndoKeepsWhatTheInstallCreatedWhenItCannotRemoveIt() throws Exception {
        ScriptedCoordinator c = new ScriptedCoordinator();
        c.applyFailures = Collections.singletonMap("10.0.0.2", "timeout");
        String kept = c.undoInstall("net", null, SHA_NEW, Collections.singletonList("table:NetTaskVO"));
        assertTrue(kept, kept.contains("kept") && kept.contains("10.0.0.2"));
        assertEquals(Arrays.asList("uninstall net --json --rollback", "APPLY null"), c.calls);

        c = new ScriptedCoordinator();
        c.refused.put("remove-data net --json --sha256 " + SHA_NEW + " --created table:NetTaskVO",
                "the backup of plugin net is incomplete");
        kept = c.undoInstall("net", null, SHA_NEW, Collections.singletonList("table:NetTaskVO"));
        assertTrue(kept, kept.contains("kept") && kept.contains("the backup of plugin net is incomplete"));

        // a name that is not one zstack-ctl reports is never put on the command line
        c = new ScriptedCoordinator();
        kept = c.undoInstall("net", null, SHA_NEW, Arrays.asList("table:NetTaskVO", "table:x;reboot"));
        assertTrue(kept, kept.contains("kept"));
        assertEquals(Arrays.asList("uninstall net --json --rollback", "APPLY null"), c.calls);
        c = new ScriptedCoordinator();
        kept = c.undoInstall("net", null, "x;reboot", Collections.singletonList("table:NetTaskVO"));
        assertTrue(kept, kept.contains("kept"));
        assertEquals(Arrays.asList("uninstall net --json --rollback", "APPLY null"), c.calls);

        // the undo itself fails: the refusal says what the install created is kept
        c = new ScriptedCoordinator();
        c.refused.put("uninstall net --json --rollback", "database error: ERROR 2003");
        kept = c.undoInstall("net", null, SHA_NEW, Collections.singletonList("table:NetTaskVO"));
        assertTrue(kept, kept != null && kept.contains("the data the install created is kept") && kept.contains("ERROR 2003"));
        // a failed rollback may leave the plugin installed, where remove-data refuses: no way is named
        assertFalse(kept, kept.contains("remove-data"));

        // the rollback done, applying it throws: the plugin is no longer installed, the undo's own removal is named
        c = new ScriptedCoordinator();
        c.applyError = new CloudRuntimeException("bus timeout");
        assertEquals("the data the install created is kept, the undo did not finish: bus timeout; to remove it, stop"
                + " every management node, run zstack-ctl plugin remove-data net --sha256 " + SHA_NEW + " --created"
                + " table:NetTaskVO, then start them (zsha2 stop-node and zsha2 start-node on a zsha2 pair)",
                c.undoInstall("net", null, SHA_NEW, Collections.singletonList("table:NetTaskVO")));
    }

    private static final String WITH_CLEANUP = "{\"id\": \"net\", \"activation\": \"H\", \"lifecycle\": {\"cleanup\":"
            + " [\"DELETE FROM SystemTagVO WHERE resourceUuid = 'p'\"]}}";
    private static final String KEPT = "its data is kept (its tables, settings and the rows its cleanup would delete),"
            + " nothing was backed up or deleted: to remove it with a backup, put package " + SHA_NEW + " back into the"
            + " plugin repository if it is gone, then uninstall the plugin through the platform's API"
            + " (UninstallFeaturePlugin, PUT /zstack/v1/feature-plugins/net/actions with {\"uninstallFeaturePlugin\": {}};"
            + " the License page lists installed plugins only): it unloads the plugin on every management node, then"
            + " removes its data after a backup, or stop every management node, run zstack-ctl plugin remove-data net"
            + " --sha256 " + SHA_NEW + ", then start them (zsha2 stop-node and zsha2 start-node on a zsha2 pair)";
    // zstack-ctl's json of the rollback, the quotes of its text escaped
    private static final String KEPT_ANSWER = "{\"id\": \"net\", \"dataKept\": \"" + KEPT.replace("\"", "\\\"") + "\"}";
    private static final String CLEANUP_ONLY = "remove-data net --json --sha256 " + SHA_NEW + " --created ''";

    @Test
    public void theUndoRemovesTheCleanupWhenNothingWasCreated() throws Exception {
        // what its load made in platform tables goes with the removal, after its backup, whatever the install created
        for (List<String> created : Arrays.asList(Collections.<String>emptyList(), null)) {
            ScriptedCoordinator c = new ScriptedCoordinator();
            c.descriptor = WITH_CLEANUP;
            c.answers.put(CLEANUP_ONLY, "{\"id\": \"net\", \"backup\": \"/b/net-t.sql.gz\"}");
            assertEquals("the data the plugin made in platform tables was removed, backed up to /b/net-t.sql.gz on"
                    + " management node 10.0.0.1", c.undoInstall("net", null, SHA_NEW, created));
            assertEquals(Arrays.asList("uninstall net --json --rollback", "APPLY null", CLEANUP_ONLY),
                    c.calls);
        }

        // with what the install created
        ScriptedCoordinator c = new ScriptedCoordinator();
        c.descriptor = WITH_CLEANUP;
        String both = "remove-data net --json --sha256 " + SHA_NEW + " --created table:NetTaskVO";
        c.answers.put(both, "{\"id\": \"net\", \"backup\": \"/b/net-t.sql.gz\"}");
        assertEquals("the data the install created and the data the plugin made in platform tables was removed, backed"
                + " up to /b/net-t.sql.gz on management node 10.0.0.1",
                c.undoInstall("net", null, SHA_NEW, Collections.singletonList("table:NetTaskVO")));
        assertEquals(Arrays.asList("uninstall net --json --rollback", "APPLY null", both), c.calls);

        // nothing of it was left: nothing to add
        c = new ScriptedCoordinator();
        c.descriptor = WITH_CLEANUP;
        c.answers.put(CLEANUP_ONLY, "{\"id\": \"net\", \"backup\": null}");
        assertNull(c.undoInstall("net", null, SHA_NEW, Collections.emptyList()));
        assertEquals(Arrays.asList("uninstall net --json --rollback", "APPLY null", CLEANUP_ONLY),
                c.calls);

        // a plugin taking effect with a restart and a module package: the undo of today
        for (String descriptor : new String[]{WITH_CLEANUP.replace("\"H\"", "\"R\""),
                WITH_CLEANUP.replace("\"activation\": \"H\"", "\"type\": \"module\"")}) {
            c = new ScriptedCoordinator();
            c.descriptor = descriptor;
            assertNull(c.undoInstall("net", null, SHA_NEW, Collections.emptyList()));
            assertEquals(Arrays.asList("uninstall net --json --rollback", "APPLY null"), c.calls);
        }
    }

    @Test
    public void theUndoSaysTheDataIsKeptWhenANodeDidNotUnload() throws Exception {
        // the undo's own removal with every node stopped, not zstack-ctl's rollback advice: both of its ways take the
        // whole package's data, also what an earlier install left and this undo keeps
        ScriptedCoordinator c = new ScriptedCoordinator();
        c.descriptor = WITH_CLEANUP;
        c.answers.put("uninstall net --json --rollback", KEPT_ANSWER);
        c.applyFailures = Collections.singletonMap("10.0.0.2", "timeout");
        assertEquals("the data the plugin made in platform tables is kept: management nodes [10.0.0.2] could not unload"
                + " the plugin: {10.0.0.2=timeout}; to remove it, stop every management node, run zstack-ctl plugin"
                + " remove-data net --sha256 " + SHA_NEW + " --created '', then start them (zsha2 stop-node and zsha2 start-node on a zsha2 pair)",
                c.undoInstall("net", null, SHA_NEW, Collections.emptyList()));
        assertEquals(Arrays.asList("uninstall net --json --rollback", "APPLY null"), c.calls);

        // a zstack-ctl that gives no words
        c = new ScriptedCoordinator();
        c.descriptor = WITH_CLEANUP;
        c.stubLoader.loaded.put("net", FeaturePlugins.pluginDir("net", SHA_NEW));
        assertEquals("the data the plugin made in platform tables is kept: management nodes [10.0.0.1] could not unload"
                + " the plugin: {10.0.0.1=it still has the plugin loaded}; to remove it, stop every management node,"
                + " run zstack-ctl plugin remove-data net --sha256 " + SHA_NEW + " --created '', then start them (zsha2 stop-node and zsha2 start-node on a zsha2 pair)",
                c.undoInstall("net", null, SHA_NEW, null));

        // the removal refused or failed: its cleanup statements may have run (a DROP TABLE after them failed), so the
        // answer says the data may be partly removed, quotes zstack-ctl and gives the command that finishes it, with
        // no rollback suffix (which would say nothing was backed up or deleted)
        c = new ScriptedCoordinator();
        c.descriptor = WITH_CLEANUP;
        c.answers.put("uninstall net --json --rollback", KEPT_ANSWER);
        c.refused.put(CLEANUP_ONLY, "query failed: DROP TABLE IF EXISTS `NetTaskVO`: ERROR 1051");
        assertEquals("the data the plugin made in platform tables may be partly removed: zstack-ctl plugin remove-data"
                + " failed: query failed: DROP TABLE IF EXISTS `NetTaskVO`: ERROR 1051; to finish it, stop every"
                + " management node, run zstack-ctl plugin remove-data net --sha256 " + SHA_NEW + " --created '', then"
                + " start them (zsha2 stop-node and zsha2 start-node on a zsha2 pair)",
                c.undoInstall("net", null, SHA_NEW, Collections.emptyList()));
        assertEquals(Arrays.asList("uninstall net --json --rollback", "APPLY null", CLEANUP_ONLY),
                c.calls);

        // the same with what the install created: the command sends the same names again
        c = new ScriptedCoordinator();
        c.descriptor = WITH_CLEANUP;
        String both = "remove-data net --json --sha256 " + SHA_NEW + " --created table:NetTaskVO,config:tickInterval";
        c.refused.put(both, "cannot back up the data of plugin net, nothing is removed: disk full");
        assertEquals("the data the install created and the data the plugin made in platform tables may be partly"
                + " removed: zstack-ctl plugin remove-data failed: cannot back up the data of plugin net, nothing is"
                + " removed: disk full; to finish it, stop every management node, run zstack-ctl plugin remove-data net"
                + " --sha256 " + SHA_NEW + " --created table:NetTaskVO,config:tickInterval, then start them (zsha2"
                + " stop-node and zsha2 start-node on a zsha2 pair)",
                c.undoInstall("net", null, SHA_NEW, Arrays.asList("table:NetTaskVO", "config:tickInterval")));

        // no package checksum: nothing is put on the command line
        c = new ScriptedCoordinator();
        c.descriptor = WITH_CLEANUP;
        assertEquals("the data the plugin made in platform tables is kept: zstack-ctl did not name the package of the"
                + " install", c.undoInstall("net", null, "x;reboot", Collections.emptyList()));
        assertEquals(Arrays.asList("uninstall net --json --rollback", "APPLY null"), c.calls);

        // the undo itself fails
        c = new ScriptedCoordinator();
        c.descriptor = WITH_CLEANUP;
        c.refused.put("uninstall net --json --rollback", "database error: ERROR 2003");
        assertEquals("the data the plugin made in platform tables is kept, the undo did not finish: database error:"
                + " ERROR 2003", c.undoInstall("net", null, SHA_NEW, Collections.emptyList()));
    }

    @Test
    public void aFirstInstallWithoutCleanupStillReturnsNull() throws Exception {
        for (String descriptor : new String[]{null, "{\"id\": \"net\", \"lifecycle\": {\"cleanup\": []}}",
                "{\"id\": \"net\"}", "not json"}) {
            ScriptedCoordinator c = new ScriptedCoordinator();
            c.descriptor = descriptor;
            c.applyFailures = Collections.singletonMap("10.0.0.2", "timeout");
            assertNull(descriptor, c.undoInstall("net", null, SHA_NEW, Collections.emptyList()));
            assertEquals(Arrays.asList("uninstall net --json --rollback", "APPLY null"), c.calls);
        }
    }

    @Test
    public void theCreatedPathWithoutCleanupKeepsTodaysAnswer() throws Exception {
        // a hot plugin without cleanup that created something: no "; zstack-ctl's rollback: …" suffix even with a
        // zstack-ctl whose rollback reports dataKept, and a node that did not unload gets the undo's own removal
        String noCleanup = "{\"id\": \"net\", \"activation\": \"H\"}";
        // a node did not unload
        ScriptedCoordinator c = new ScriptedCoordinator();
        c.descriptor = noCleanup;
        c.answers.put("uninstall net --json --rollback", KEPT_ANSWER);
        c.applyFailures = Collections.singletonMap("10.0.0.2", "timeout");
        assertEquals("the data the install created is kept: management nodes [10.0.0.2] could not unload the plugin:"
                + " {10.0.0.2=timeout}; to remove it, stop every management node, run zstack-ctl plugin remove-data net"
                + " --sha256 " + SHA_NEW + " --created table:NetTaskVO, then start them (zsha2 stop-node and zsha2 start-node on a zsha2 pair)",
                c.undoInstall("net", null, SHA_NEW, Collections.singletonList("table:NetTaskVO")));

        // the removal threw
        c = new ScriptedCoordinator();
        c.descriptor = noCleanup;
        c.answers.put("uninstall net --json --rollback", KEPT_ANSWER);
        String names = "remove-data net --json --sha256 " + SHA_NEW + " --created table:NetTaskVO";
        c.refused.put(names, "the backup of plugin net is incomplete, nothing is removed");
        assertEquals("the data the install created is kept: the backup of plugin net is incomplete, nothing is"
                + " removed; to remove it, stop every management node, run zstack-ctl plugin remove-data net --sha256 "
                + SHA_NEW + " --created table:NetTaskVO, then start them (zsha2 stop-node and zsha2 start-node on a"
                + " zsha2 pair)", c.undoInstall("net", null, SHA_NEW, Collections.singletonList("table:NetTaskVO")));

        // a bad checksum
        c = new ScriptedCoordinator();
        c.descriptor = noCleanup;
        c.answers.put("uninstall net --json --rollback", KEPT_ANSWER);
        assertEquals("the data the install created is kept: zstack-ctl reported names that are not tables, configs or"
                + " timeouts: [table:NetTaskVO]", c.undoInstall("net", null, "x;reboot",
                Collections.singletonList("table:NetTaskVO")));
    }

    @Test
    public void theUndoOfAnUpgradeRemovesNothingAndSyncsThePackageUnderItsStoredName() throws Exception {
        ScriptedCoordinator c = new ScriptedCoordinator();
        c.answers.put("list --json", "[{\"path\": \"/repo/net-0.9.0-good.zpkg\", \"sha256\": \"" + SHA_OLD + "\"}]");
        c.answers.put("install /repo/net-0.9.0-good.zpkg --json --rollback", "{\"package\": \"/repo/net-0.9.0.zpkg\"}");
        FeaturePluginVO previous = new FeaturePluginVO();
        previous.setSha256(SHA_OLD);
        previous.setVersion("0.9.0");
        assertNull(c.undoInstall("net", previous, SHA_NEW, Collections.singletonList("table:NetTaskVO")));
        assertEquals(Arrays.asList("list --json", "install /repo/net-0.9.0-good.zpkg --json --rollback",
                "APPLY /repo/net-0.9.0.zpkg"), c.calls);
    }

    @Test
    public void aPackageFetchedAtStartIsStoredUnderItsDesiredName() throws Exception {
        ScriptedCoordinator c = new ScriptedCoordinator();
        c.answers.put("reconcile --json --dry-run",
                "{\"missing\": [{\"id\": \"p\", \"sha256\": \"" + SHA_NEW + "\", \"packageName\": \"p-1.0.0.zpkg\"}]}");
        // the source node holds the bytes under another name
        FetchFeaturePluginPackageReply reply = new FetchFeaturePluginPackageReply();
        reply.setPackageName("p-1.0.0-good.zpkg");
        reply.setContent(Base64.getEncoder().encodeToString("bytes".getBytes(StandardCharsets.UTF_8)));
        Field bus = FeaturePluginCoordinator.class.getDeclaredField("bus");
        bus.setAccessible(true);
        bus.set(c, Proxy.newProxyInstance(getClass().getClassLoader(), new Class[]{CloudBus.class},
                (proxy, method, args) -> "call".equals(method.getName()) ? reply : null));
        c.fetchMissingPackages();
        String add = c.calls.stream().filter(a -> a.startsWith("add ")).findFirst().get();
        assertEquals("p-1.0.0.zpkg", new File(add.substring("add ".length())).getName());
    }

    public static class ReadyBean implements ManagementNodeReadyExtensionPoint {
        static final List<String> called = new CopyOnWriteArrayList<>();
        private String does;

        public void setDoes(String does) {
            this.does = does;
        }

        @Override
        public void managementNodeReady() {
            called.add(does);
            if (does.equals("fails")) {
                throw new IllegalStateException("made-up failure of a ready hook");
            }
            if (does.equals("hangs")) {
                try {
                    new CountDownLatch(1).await();
                } catch (InterruptedException e) {
                    throw new IllegalStateException(e);
                }
            }
        }
    }

    private static PluginExtension readyHook(Object bean, int order) throws Exception {
        Constructor<PluginExtension> c = PluginExtension.class.getDeclaredConstructor();
        c.setAccessible(true);
        PluginExtension ext = c.newInstance();
        ext.setInstance(bean);
        ext.setReferenceInterface(ManagementNodeReadyExtensionPoint.class.getName());
        ext.setOrder(order);
        return ext;
    }

    @Test(timeout = 60000)
    public void aReadyHookThatFailsOrDoesNotComeBackDoesNotKeepTheNodeFromGettingReady() throws Exception {
        ReadyBean.called.clear();
        PluginRegistryImpl registry = new PluginRegistryImpl();
        FeaturePluginLoader real = new FeaturePluginLoader();
        TestFeaturePluginUnloadOrder.set(real, "pluginRgty", registry);
        TestFeaturePluginUnloadOrder.set(real, "thdf", new TestFeaturePluginUnloadOrder.QuietThreadFacade());
        TestFeaturePluginUnloadOrder.limitTo(real, 20000);
        set("loader", real);
        set("pluginRgty", registry);
        set("thdf", Proxy.newProxyInstance(getClass().getClassLoader(), new Class[]{ThreadFacade.class},
                (proxy, method, args) -> null));
        // the platform's own hooks, the coordinator after them as plugin.xml orders it
        List<PluginExtension> platform = new ArrayList<>();
        platform.add(readyHook((ManagementNodeReadyExtensionPoint) () -> ReadyBean.called.add("platform"), -2));
        for (Object bean : Arrays.asList(real, coordinator)) {
            if (bean instanceof ManagementNodeReadyExtensionPoint) {
                platform.add(readyHook(bean, bean == coordinator ? -1000 : 0));
            }
        }
        registry.addExtensions(platform, getClass().getClassLoader());
        List<String> ids = Arrays.asList("fails", "hangs", "works");
        try {
            for (String id : ids) {
                record(id, "1.0.0", SHA_OLD);
                FileUtils.moveDirectory(TestFeaturePluginUnloadOrder.pluginDir("<bean id=\"ready\" class=\""
                        + ReadyBean.class.getName() + "\"><property name=\"does\" value=\"" + id + "\"/><zstack:plugin>"
                        + "<zstack:extension interface=\"" + ManagementNodeReadyExtensionPoint.class.getName()
                        + "\"/></zstack:plugin></bean>"), FeaturePlugins.pluginDir(id, SHA_OLD));
            }
            coordinator.loadInstalledPlugins();
            assertEquals(new HashSet<>(ids), real.loadedIds());
            assertTrue(ReadyBean.called.isEmpty());
            TestFeaturePluginUnloadOrder.limitTo(real, 3000);

            // as the starting node calls them: what one of them throws would end the process
            for (ManagementNodeReadyExtensionPoint hook : registry.getExtensionList(ManagementNodeReadyExtensionPoint.class)) {
                hook.managementNodeReady();
            }
            assertEquals("platform", ReadyBean.called.get(0));
            assertEquals(Arrays.asList("fails", "hangs", "platform", "works"), new ArrayList<>(new TreeSet<>(ReadyBean.called)));
            assertEquals("each hook once", 4, ReadyBean.called.size());
            assertEquals(Collections.singleton("works"), real.loadedIds());
            Field loadedSha = FeaturePluginCoordinator.class.getDeclaredField("loadedSha");
            loadedSha.setAccessible(true);
            assertEquals(Collections.singletonMap("works", SHA_OLD), loadedSha.get(coordinator));
            assertEquals(FeaturePluginInventory.STATUS_LOADED, installed("works").getStatus());
            for (String id : Arrays.asList("fails", "hangs")) {
                assertEquals(FeaturePluginInventory.STATUS_FAILED, installed(id).getStatus());
            }
            assertEquals("feature plugin fails cannot be loaded: made-up failure of a ready hook", installed("fails").getError());
            assertTrue(installed("hangs").getError(), installed("hangs").getError().endsWith("did not finish in 3 s"));
            // what the alarm names when the node joins, right after this
            assertTrue(FeaturePlugins.failedToLoad().containsAll(Arrays.asList("fails", "hangs")));
            assertFalse(FeaturePlugins.failedToLoad().contains("works"));

            // the next operation tries both again and leaves the one that works alone
            Set<String> failures = coordinator.apply().keySet();
            assertTrue(failures.containsAll(Arrays.asList("fails", "hangs")));
            assertFalse(failures.contains("works"));
            assertEquals(1, Collections.frequency(ReadyBean.called, "works"));
        } finally {
            for (String id : ids) {
                FileUtils.deleteQuietly(new File(FeaturePlugins.recordDir(), id + ".yaml"));
                FeaturePlugins.clearState(id);
            }
            FeaturePlugins.refresh();
        }
    }
}
