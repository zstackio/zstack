package org.zstack.core.plugin;

import org.apache.commons.io.FileUtils;
import org.zstack.core.CoreGlobalProperty;
import org.zstack.header.core.external.plugin.APIGetFeaturePluginsReply;
import org.zstack.header.core.external.plugin.FeaturePluginApplyResult;
import org.zstack.header.core.external.plugin.FeaturePluginInventory;
import org.zstack.utils.Utils;
import org.zstack.utils.YamlUtils;
import org.zstack.utils.gson.JSONObjectUtil;
import org.zstack.utils.logging.CLogger;

import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.security.CodeSource;
import java.nio.file.Paths;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import java.util.stream.Collectors;

/**
 * The feature plugins installed on this management node, from the records zstack-ctl keeps outside the war in
 * &lt;dataDir&gt;/feature-plugins/records, and how loading them went.
 */
public class FeaturePlugins {
    private static final CLogger logger = Utils.getLogger(FeaturePlugins.class);
    private static final String ROOT = "feature-plugins";

    private static List<FeaturePluginInventory> records;
    // when the records folder last changed as the records were read; zstack-ctl also changes them on its own
    private static long recordsStamp;
    // ids of the recorded plugins with a management node part; drivers and agent parts have nothing to load here
    private static volatile Set<String> mnParts = Collections.emptySet();
    private static Set<String> adopted = Collections.emptySet();
    // plugin id -> {status, error} of loading it; a record's own status (left by zstack-ctl) comes first
    private static final Map<String, String[]> states = new ConcurrentHashMap<>();
    // plugin id -> {key -> text} of its hooks a call of which hangs while what it was asked about goes on, the first first
    private static final Map<String, Map<String, String>> notResponding = new ConcurrentHashMap<>();
    // class loader -> id of the plugin loaded by it
    private static volatile Map<ClassLoader, String> classLoaders = Collections.emptyMap();
    // the same from the start of a load until the class loader is released: a plugin's beans need the id while they are
    // created; no tenant access follows from it
    private static final Map<ClassLoader, String> owners = new ConcurrentHashMap<>();
    // what the plugins taking effect with a restart had laid into the war when this node started
    private static Map<String, BootRecord> bootRecords;
    // file laid into the war -> id of the plugin taking effect with a restart
    private static Map<String, String> bootFiles;
    // id of the plugin taking effect with a restart a class of the war came with
    private static final ClassValue<Optional<String>> bootPlugins = new ClassValue<Optional<String>>() {
        @Override
        protected Optional<String> computeValue(Class<?> clz) {
            return Optional.ofNullable(bootPluginOf(clz));
        }
    };

    /**
     * What zstack-ctl laid into the war for a plugin taking effect with a restart, &lt;id&gt;.boot in the record folder.
     */
    public static class BootRecord {
        // null if the node stopped while the files were laid in
        private String sha256;
        // absolute paths of the files laid in
        private List<String> files;
        private List<String> entities;
        private String name;
        private String category;
        private String version;
        // set for a module package: the platform module whose files it replaced
        private String module;

        public String getSha256() {
            return sha256;
        }

        public List<String> getEntities() {
            return entities == null ? Collections.emptyList() : entities;
        }
    }

    public static File recordDir() {
        return Paths.get(CoreGlobalProperty.DATA_DIR, ROOT, "records").toFile();
    }

    /**
     * The folder zstack-ctl lays the management node part of a plugin package out in.
     */
    public static File pluginDir(String id, String sha256) {
        return Paths.get(CoreGlobalProperty.DATA_DIR, ROOT, "mn", id, sha256.substring(0, 12)).toFile();
    }

    public static synchronized List<FeaturePluginInventory> installed() {
        // a rolling apply that undoes its changes reconciles a node it did not restart
        if (records == null || recordDir().lastModified() != recordsStamp) {
            records = load();
        }
        List<FeaturePluginInventory> ret = new ArrayList<>();
        Map<String, BootRecord> boots = new TreeMap<>(bootRecords());
        for (FeaturePluginInventory r : records) {
            FeaturePluginInventory inv = new FeaturePluginInventory();
            inv.setId(r.getId());
            inv.setName(r.getName());
            inv.setCategory(r.getCategory());
            inv.setVersion(r.getVersion());
            inv.setSha256(r.getSha256());
            inv.setLicenseAddon(r.getLicenseAddon());
            inv.setActivation(r.getActivation());
            inv.setType(r.getType());
            inv.setModule(r.getModule());
            inv.setRequires(r.getRequires());
            inv.setStatus(r.getStatus());
            inv.setError(r.getError());
            BootRecord boot = boots.remove(r.getId());
            if (inv.getStatus() == null && isRestart(r) && !booted(r.getId(), r.getSha256())) {
                inv.setStatus(FeaturePluginInventory.STATUS_PENDING_RESTART);
                inv.setPendingAction(boot == null ? FeaturePluginInventory.PENDING_INSTALL : FeaturePluginInventory.PENDING_UPGRADE);
            }
            String[] state = states.get(r.getId());
            if (inv.getStatus() == null && state != null) {
                inv.setStatus(state[0]);
                inv.setError(state[1]);
            }
            // a change undone on a node it did not restart: the state of the package it booted with was cleared when
            // the change came, the node still runs that package
            if (inv.getStatus() == null && isRestart(r) && booted(r.getId(), r.getSha256())) {
                inv.setStatus(FeaturePluginInventory.STATUS_LOADED);
            }
            if (inv.getError() == null && FeaturePluginInventory.STATUS_LOADED.equals(inv.getStatus())) {
                inv.setError(notResponding(r.getId()));
            }
            ret.add(inv);
        }
        // uninstalled since the node started, it runs until the next restart
        boots.forEach((id, boot) -> {
            FeaturePluginInventory inv = new FeaturePluginInventory();
            inv.setId(id);
            inv.setName(boot.name);
            inv.setCategory(boot.category);
            inv.setVersion(boot.version);
            inv.setSha256(boot.sha256);
            inv.setActivation(FeaturePluginInventory.ACTIVATION_RESTART);
            inv.setType(boot.module == null ? FeaturePluginInventory.TYPE_PLUGIN : FeaturePluginInventory.TYPE_MODULE);
            inv.setModule(boot.module);
            inv.setStatus(FeaturePluginInventory.STATUS_PENDING_RESTART);
            inv.setPendingAction(FeaturePluginInventory.PENDING_UNINSTALL);
            ret.add(inv);
        });
        return ret;
    }

    // the states a node reports, the worst first; any other state is better, Loaded without a hook that hangs the best
    private static final List<String> WORST_FIRST = Arrays.asList(FeaturePluginInventory.STATUS_FAILED,
            FeaturePluginInventory.STATUS_INCOMPATIBLE, FeaturePluginInventory.STATUS_PACKAGE_MISSING,
            FeaturePluginInventory.STATUS_UNLICENSED);

    private static int severity(FeaturePluginInventory inv) {
        int i = WORST_FIRST.indexOf(inv.getStatus());
        if (i >= 0) {
            return i;
        }
        return FeaturePluginInventory.STATUS_LOADED.equals(inv.getStatus()) && inv.getError() == null
                ? WORST_FIRST.size() + 1 : WORST_FIRST.size();
    }

    /**
     * The plugins as the running management nodes report them: a plugin some node still waits a restart for is
     * PendingRestart as that node reports it, with appliedNodes naming the nodes that already run the change (a node
     * restarted on its own took it alone); a plugin all nodes report in the same state and package as the first node
     * does; any other plugin as the node reporting the worst state does (the first of them), its error naming that
     * node and appliedNodes naming the nodes that run the package it reports; a node still loading it, with no
     * status yet, is not taken for its state, and a plugin no node has a status for yet is not listed.
     *
     * @param nodes host name of a node -&gt; the plugins it reports, this node first
     */
    static List<FeaturePluginInventory> acrossNodes(Map<String, List<FeaturePluginInventory>> nodes) {
        Map<String, Map<String, FeaturePluginInventory>> byNode = new LinkedHashMap<>();
        Set<String> ids = new LinkedHashSet<>();
        nodes.forEach((node, inventories) -> {
            Map<String, FeaturePluginInventory> byId = new HashMap<>();
            for (FeaturePluginInventory inv : inventories) {
                byId.put(inv.getId(), inv);
                ids.add(inv.getId());
            }
            byNode.put(node, byId);
        });

        List<FeaturePluginInventory> ret = new ArrayList<>();
        for (String id : ids) {
            FeaturePluginInventory pending = byNode.values().stream().map(m -> m.get(id))
                    .filter(inv -> inv != null && FeaturePluginInventory.STATUS_PENDING_RESTART.equals(inv.getStatus()))
                    .findFirst().orElse(null);
            if (pending == null) {
                FeaturePluginInventory worst = worstAcrossNodes(byNode, id);
                if (worst != null) {
                    mergeHostHealth(worst, byNode, id);
                    ret.add(worst);
                }
                continue;
            }

            List<String> applied = new ArrayList<>();
            byNode.forEach((node, byId) -> {
                FeaturePluginInventory inv = byId.get(id);
                boolean done = FeaturePluginInventory.PENDING_UNINSTALL.equals(pending.getPendingAction()) ? inv == null
                        : inv != null && FeaturePluginInventory.STATUS_LOADED.equals(inv.getStatus())
                        && Objects.equals(inv.getSha256(), pending.getSha256());
                if (done) {
                    applied.add(node);
                }
            });
            pending.setAppliedNodes(applied.isEmpty() ? null : applied);
            mergeHostHealth(pending, byNode, id);
            ret.add(pending);
        }
        return ret;
    }

    private static void mergeHostHealth(FeaturePluginInventory chosen,
                                        Map<String, Map<String, FeaturePluginInventory>> byNode, String id) {
        List<Map<String, String>> rows = new ArrayList<>();
        for (Map<String, FeaturePluginInventory> node : byNode.values()) {
            FeaturePluginInventory inv = node.get(id);
            if (inv != null && Objects.equals(chosen.getVersion(), inv.getVersion())
                    && Objects.equals(chosen.getSha256(), inv.getSha256()) && inv.getHostHealth() != null) {
                rows.addAll(inv.getHostHealth());
            }
        }
        if (!rows.isEmpty()) {
            chosen.setHostHealth(orderedHealth(rows));
        }
    }

    private static FeaturePluginInventory worstAcrossNodes(Map<String, Map<String, FeaturePluginInventory>> byNode, String id) {
        FeaturePluginInventory first = null;
        String worstNode = null;
        FeaturePluginInventory worst = null;
        boolean agree = true;
        for (Map.Entry<String, Map<String, FeaturePluginInventory>> e : byNode.entrySet()) {
            FeaturePluginInventory inv = e.getValue().get(id);
            // a node without the plugin makes the nodes disagree, the state stays as the others report it; only
            // appliedNodes shows that node is missing
            if (inv == null) {
                agree = false;
                continue;
            }
            if (first == null) {
                first = inv;
            } else {
                agree = agree && Objects.equals(inv.getStatus(), first.getStatus()) && Objects.equals(inv.getSha256(), first.getSha256());
            }
            // a node reports no status from writing the record until its load returns: not applied there yet, like
            // a node without the plugin
            if (inv.getStatus() != null && (worst == null || severity(inv) < severity(worst))) {
                worst = inv;
                worstNode = e.getKey();
            }
        }
        if (worst == null) {
            // no node has applied it yet: not listed, as before its record was written
            return null;
        }
        // which node a hook hangs on is told also when all run the plugin
        if (worst.getError() != null && (!agree || FeaturePluginInventory.STATUS_LOADED.equals(worst.getStatus()))) {
            worst.setError(String.format("%s: %s", worstNode, worst.getError()));
        }
        if (agree) {
            return worst;
        }

        List<String> applied = new ArrayList<>();
        for (Map.Entry<String, Map<String, FeaturePluginInventory>> e : byNode.entrySet()) {
            FeaturePluginInventory inv = e.getValue().get(id);
            if (inv != null && FeaturePluginInventory.STATUS_LOADED.equals(inv.getStatus())
                    && Objects.equals(inv.getSha256(), worst.getSha256())) {
                applied.add(e.getKey());
            }
        }
        worst.setAppliedNodes(applied.isEmpty() ? null : applied);
        return worst;
    }

    // how many of the hosts that do not run a plugin's agent part the list names
    static final int MAX_LISTED_HOSTS = 20;

    /**
     * Gives each listed plugin the hosts that do not run its agent part: their number, and at most MAX_LISTED_HOSTS of
     * them, those that refused or failed it first; a cut list keeps one host waiting for its
     * connection when any waits, which is what the page polls for. The hosts come from the database, the same through
     * every node; a plugin not listed (uninstalled) gets none.
     *
     * @param hosts plugin id -&gt; {hostUuid, hostName, state, version, reason} of each such host
     */
    static void setHosts(List<FeaturePluginInventory> inventories, Map<String, List<Map<String, String>>> hosts) {
        for (FeaturePluginInventory inv : inventories) {
            List<Map<String, String>> list = hosts.get(inv.getId());
            if (list == null || list.isEmpty()) {
                continue;
            }
            inv.setDeployingHosts(list.size());
            inv.setHostStates(listedTargets(list, "host"));
        }
    }

    static void setRouters(List<FeaturePluginInventory> inventories, Map<String, List<Map<String, String>>> routers) {
        for (FeaturePluginInventory inv : inventories) {
            inv.setDeployingRouters(null);
            inv.setRouterStates(null);
            List<Map<String, String>> matches = routers.getOrDefault(inv.getId(), Collections.emptyList()).stream()
                    .filter(row -> inv.getSha256() != null && inv.getSha256().equals(row.get("pluginSha")))
                    .collect(Collectors.toList());
            if (!matches.isEmpty()) {
                inv.setDeployingRouters(matches.size());
                List<Map<String, String>> listed = listedTargets(matches, "router");
                listed.replaceAll(row -> {
                    Map<String, String> copy = new HashMap<>(row);
                    copy.remove("pluginSha");
                    return copy;
                });
                inv.setRouterStates(listed);
            }
        }
    }

    static void setRouterRemovals(APIGetFeaturePluginsReply reply, Map<String, List<Map<String, String>>> routers) {
        List<Map<String, String>> removals = new ArrayList<>();
        routers.forEach((id, rows) -> rows.stream()
                .filter(row -> id.equals(row.get("pluginId")) && !row.containsKey("pluginSha"))
                .forEach(removals::add));
        if (!removals.isEmpty()) {
            reply.setRouterRemovalCount(removals.size());
            reply.setRouterRemovals(listedTargets(removals, "router"));
        }
    }

    private static List<Map<String, String>> listedTargets(List<Map<String, String>> list, String target) {
        List<Map<String, String>> sorted = list.stream()
                .sorted(Comparator.comparing((Map<String, String> h) -> "Waiting".equals(h.get("state")))
                        .thenComparing(h -> String.valueOf(h.get(target + "Name")))
                        .thenComparing(h -> String.valueOf(h.get(target + "Uuid")))
                        .thenComparing(h -> String.valueOf(h.get("pluginId"))))
                .collect(Collectors.toList());
        List<Map<String, String>> listed = new ArrayList<>(sorted.subList(0, Math.min(MAX_LISTED_HOSTS, sorted.size())));
        Map<String, String> firstWaiting = sorted.stream().filter(h -> "Waiting".equals(h.get("state"))).findFirst().orElse(null);
        if (firstWaiting != null && !listed.contains(firstWaiting)) {
            listed.set(listed.size() - 1, firstWaiting);
        }
        return listed;
    }

    /** Attaches only snapshots for the exact package and version reported by this management node. */
    static void setHostHealth(List<FeaturePluginInventory> inventories, Map<String, List<Map<String, String>>> hosts) {
        for (FeaturePluginInventory inv : inventories) {
            List<Map<String, String>> matching = hosts.getOrDefault(inv.getId(), Collections.emptyList()).stream()
                    .filter(h -> Objects.equals(inv.getVersion(), h.get("version"))
                            && Objects.equals(inv.getSha256(), h.get("pluginSha")))
                    .map(FeaturePlugins::publicHealthRow).collect(Collectors.toList());
            if (!matching.isEmpty()) {
                inv.setHostHealth(orderedHealth(matching));
            }
        }
    }

    private static Map<String, String> publicHealthRow(Map<String, String> row) {
        Map<String, String> ret = new LinkedHashMap<>();
        for (String key : Arrays.asList("hostUuid", "hostName", "health", "version", "checkedAt")) {
            if (row.get(key) != null) {
                ret.put(key, row.get(key));
            }
        }
        return ret;
    }

    private static List<Map<String, String>> orderedHealth(List<Map<String, String>> rows) {
        Map<String, Map<String, String>> byHost = new HashMap<>();
        for (Map<String, String> row : rows) {
            String uuid = row.get("hostUuid");
            if (uuid == null) {
                continue;
            }
            Map<String, String> old = byHost.get(uuid);
            if (old == null || checkedAt(row) > checkedAt(old)) {
                byHost.put(uuid, row);
            }
        }
        return byHost.values().stream()
                .sorted(Comparator.comparing((Map<String, String> h) -> !"Unhealthy".equals(h.get("health")))
                        .thenComparing(h -> String.valueOf(h.get("hostName")))
                        .thenComparing(h -> String.valueOf(h.get("hostUuid"))))
                .limit(MAX_LISTED_HOSTS).collect(Collectors.toList());
    }

    private static long checkedAt(Map<String, String> row) {
        try {
            return Long.parseLong(row.get("checkedAt"));
        } catch (RuntimeException ignored) {
            return Long.MIN_VALUE;
        }
    }

    static boolean isRestart(FeaturePluginInventory record) {
        return FeaturePluginInventory.ACTIVATION_RESTART.equals(record.getActivation());
    }

    /** Whether the loader loads this record's package into the running node, as each start of the node does. */
    static boolean isLoadable(FeaturePluginInventory record) {
        return record.getStatus() == null && record.getSha256() != null && !isRestart(record) && hasMnPart(record.getId());
    }

    /**
     * Whether this node started with the package of a plugin taking effect with a restart.
     */
    static boolean booted(String id, String sha256) {
        BootRecord boot = bootRecords().get(id);
        return boot != null && boot.sha256 != null && boot.sha256.equals(sha256);
    }

    /**
     * What the plugins taking effect with a restart had laid into the war, read once: it is what this node started with.
     */
    public static synchronized Map<String, BootRecord> bootRecords() {
        if (bootRecords == null) {
            Map<String, BootRecord> ret = new HashMap<>();
            File[] files = recordDir().listFiles((d, n) -> n.endsWith(".boot"));
            for (File f : files == null ? new File[0] : files) {
                try {
                    BootRecord boot = JSONObjectUtil.toObject(FileUtils.readFileToString(f, StandardCharsets.UTF_8), BootRecord.class);
                    if (boot.sha256 != null) {
                        ret.put(f.getName().replaceAll("\\.boot$", ""), boot);
                    }
                } catch (Throwable t) {
                    logger.warn(String.format("failed to read the boot record of feature plugin %s", f.getAbsolutePath()), t);
                }
            }
            bootRecords = ret;
        }
        return bootRecords;
    }

    /**
     * The last restart of the management nodes to apply plugins, as zstack-ctl recorded it on this node; null if none.
     */
    public static FeaturePluginApplyResult lastApply() {
        File file = Paths.get(CoreGlobalProperty.DATA_DIR, ROOT, "apply-result.json").toFile();
        if (!file.exists()) {
            return null;
        }
        try {
            return JSONObjectUtil.toObject(FileUtils.readFileToString(file, StandardCharsets.UTF_8), FeaturePluginApplyResult.class);
        } catch (Throwable t) {
            logger.warn(String.format("failed to read %s", file.getAbsolutePath()), t);
            return null;
        }
    }

    /**
     * Reads the records again after zstack-ctl changed them.
     */
    public static synchronized void refresh() {
        records = load();
    }

    /**
     * The records as zstack-ctl wrote them; a status here is zstack-ctl's (the plugin has no files to load).
     */
    static synchronized List<FeaturePluginInventory> records() {
        if (records == null) {
            records = load();
        }
        return new ArrayList<>(records);
    }

    /**
     * The plugins this node did not load, for the alarm at its start. Never put exception details in alarm labels. A
     * missing package counts for a module that came with the platform only: any other is fetched after the start.
     */
    public static synchronized List<String> failedToLoad() {
        return installed().stream().filter(p -> p.notLaidOut() || adopted.contains(p.getId())
                        && FeaturePluginInventory.STATUS_PACKAGE_MISSING.equals(p.getStatus()))
                .map(FeaturePluginInventory::getId).collect(Collectors.toList());
    }

    static boolean hasMnPart(String id) {
        return mnParts.contains(id);
    }

    static void setState(String id, String status, String error) {
        states.put(id, new String[]{status, error});
        notResponding.remove(id);
    }

    /**
     * @param id null for an extension that is no plugin's
     * @param text what the list says while a call of the hook hangs, null when none hangs any more
     */
    static void notResponding(String id, String key, String text) {
        if (id == null) {
            return;
        }
        notResponding.compute(id, (i, known) -> {
            Map<String, String> hooks = known == null ? new LinkedHashMap<>() : new LinkedHashMap<>(known);
            if (text == null) {
                hooks.remove(key);
            } else {
                hooks.putIfAbsent(key, text);
            }
            return hooks.isEmpty() ? null : hooks;
        });
    }

    static String notResponding(String id) {
        Map<String, String> hooks = notResponding.get(id);
        return hooks == null ? null : hooks.values().iterator().next();
    }

    static boolean failed(String id) {
        String[] state = states.get(id);
        return state != null && FeaturePluginInventory.STATUS_FAILED.equals(state[0]);
    }

    static void clearState(String id) {
        states.remove(id);
        notResponding.remove(id);
    }

    /**
     * @param loaded plugin id -> the class loader the plugin is loaded by now
     */
    static void setClassLoaders(Map<String, ClassLoader> loaded) {
        Map<ClassLoader, String> current = new HashMap<>();
        loaded.forEach((id, cl) -> current.put(cl, id));
        classLoaders = current;
    }

    static void loading(ClassLoader cl, String id) {
        owners.put(cl, id);
    }

    static void released(ClassLoader cl) {
        owners.remove(cl);
    }

    // A role can outlive a package switch. Only the published, successfully loaded class
    // may accept a tenant grant. A failed or unlicensed package retains no tenant access.
    public static boolean tenantApiReady(String id, Class<?> api) {
        if (id == null || api == null || !id.equals(classLoaders.get(api.getClassLoader()))) {
            return false;
        }
        String[] state = states.get(id);
        return state != null && FeaturePluginInventory.STATUS_LOADED.equals(state[0]);
    }

    /**
     * @return the id of the feature plugin the class came with, null for a platform class: the plugin whose class loader
     * defined it, or for a class of the war, the plugin taking effect with a restart that laid it in
     */
    public static String pluginIdOf(Class<?> clz) {
        ClassLoader cl = clz.getClassLoader();
        if (cl == null) {
            return null;
        }
        String id = classLoaders.getOrDefault(cl, owners.get(cl));
        if (id != null || cl != FeaturePlugins.class.getClassLoader()) {
            return id;
        }
        return bootPlugins.get(clz).orElse(null);
    }

    private static String bootPluginOf(Class<?> clz) {
        Map<String, String> files = bootFiles();
        if (files.isEmpty()) {
            return null;
        }
        // a Spring proxy of a plugin bean is a subclass of the plugin's class
        for (Class<?> c = clz; c != null && c != Object.class; c = c.getSuperclass()) {
            try {
                CodeSource source = c.getProtectionDomain().getCodeSource();
                if (source == null || source.getLocation() == null) {
                    continue;
                }
                // a jar in WEB-INF/lib, or a class file in WEB-INF/classes
                File f = new File(source.getLocation().toURI());
                if (f.isDirectory()) {
                    f = new File(f, c.getName().replace('.', '/') + ".class");
                }
                String id = files.get(f.getCanonicalPath());
                if (id != null) {
                    return id;
                }
            } catch (Exception e) {
                logger.debug(String.format("cannot tell where class %s comes from: %s", c.getName(), e.getMessage()));
            }
        }
        return null;
    }

    private static synchronized Map<String, String> bootFiles() {
        if (bootFiles == null) {
            Map<String, String> ret = new HashMap<>();
            bootRecords().forEach((id, boot) -> {
                for (String path : boot.files == null ? Collections.<String>emptyList() : boot.files) {
                    try {
                        ret.put(new File(path).getCanonicalPath(), id);
                    } catch (IOException e) {
                        ret.put(path, id);
                    }
                }
            });
            bootFiles = ret;
        }
        return bootFiles;
    }

    private static List<FeaturePluginInventory> load() {
        recordsStamp = recordDir().lastModified();
        List<FeaturePluginInventory> ret = new ArrayList<>();
        Set<String> withMn = new HashSet<>();
        Set<String> adoptions = new HashSet<>();
        File[] files = recordDir().listFiles((d, n) -> n.endsWith(".yaml"));
        if (files != null) {
            for (File f : files) {
                ret.add(loadRecord(f, withMn, adoptions));
            }
        }
        ret.sort(Comparator.comparing(FeaturePluginInventory::getId));
        mnParts = withMn;
        adopted = adoptions;
        return ret;
    }

    /**
     * requires.plugins of a descriptor, each written as an id or {id, version}, as [{id, version}].
     */
    @SuppressWarnings("unchecked")
    private static List<Map<String, String>> requiredPlugins(Map<String, Object> desc) {
        List<Map<String, String>> ret = new ArrayList<>();
        Map<String, Object> requires = (Map<String, Object>) desc.get("requires");
        Object plugins = requires == null ? null : requires.get("plugins");
        if (!(plugins instanceof List)) {
            return ret;
        }
        for (Object dep : (List<Object>) plugins) {
            Map<String, String> req = new HashMap<>();
            if (dep instanceof Map) {
                Map<String, Object> m = (Map<String, Object>) dep;
                req.put("id", String.valueOf(m.get("id")));
                req.put("version", m.get("version") == null ? null : String.valueOf(m.get("version")));
            } else {
                req.put("id", String.valueOf(dep));
                req.put("version", null);
            }
            ret.add(req);
        }
        return ret;
    }

    @SuppressWarnings("unchecked")
    private static FeaturePluginInventory loadRecord(File file, Set<String> withMn, Set<String> adoptions) {
        FeaturePluginInventory inv = new FeaturePluginInventory();
        inv.setId(file.getName().replaceAll("\\.yaml$", ""));
        try {
            Map<String, Object> desc = (Map<String, Object>) YamlUtils.load(FileUtils.readFileToString(file, StandardCharsets.UTF_8));
            inv.setId(String.valueOf(desc.get("id")));
            if (desc.containsKey("adopts")) {
                adoptions.add(inv.getId());
            }
            inv.setName(String.valueOf(desc.get("name")));
            // a module package has no category
            inv.setCategory(desc.get("category") == null ? null : String.valueOf(desc.get("category")));
            inv.setVersion(String.valueOf(desc.get("version")));
            inv.setSha256((String) desc.get("sha256"));
            inv.setActivation(desc.get("activation") == null ? FeaturePluginInventory.ACTIVATION_HOT : String.valueOf(desc.get("activation")));
            boolean module = FeaturePluginInventory.TYPE_MODULE.equals(desc.get("type"));
            inv.setType(module ? FeaturePluginInventory.TYPE_MODULE : FeaturePluginInventory.TYPE_PLUGIN);
            inv.setModule(module ? String.valueOf(desc.get("module")) : null);
            inv.setRequires(requiredPlugins(desc));
            if (desc.get("mn") != null) {
                withMn.add(inv.getId());
            }
            Map<String, Object> license = (Map<String, Object>) desc.get("license");
            if (license != null && license.containsKey("addon")) {
                inv.setLicenseAddon(license.get("addon") == null ? "" : (String) license.get("addon"));
            }

            // zstack-ctl leaves a record without files when a plugin cannot be brought to its desired state
            Map<String, Object> skip = (Map<String, Object>) desc.get("skip");
            if (skip != null) {
                inv.setStatus(String.valueOf(skip.get("status")));
                inv.setError(String.valueOf(skip.get("reason")));
            }
        } catch (Throwable t) {
            inv.setStatus(FeaturePluginInventory.STATUS_FAILED);
            inv.setError(t.toString());
            logger.warn(String.format("failed to read the record of feature plugin %s", file.getAbsolutePath()), t);
        }
        return inv;
    }
}
