package org.zstack.core.plugin;

import org.apache.commons.io.FileUtils;
import org.zstack.core.CoreGlobalProperty;
import org.zstack.core.Platform;
import org.zstack.core.cloudbus.CanonicalEventEmitter;
import org.zstack.header.core.external.plugin.APIGetFeaturePluginsReply;
import org.zstack.header.core.external.plugin.FeaturePluginInventory;
import org.zstack.header.managementnode.ManagementNodeCanonicalEvent.FeaturePluginData;
import org.zstack.utils.Utils;
import org.zstack.utils.YamlUtils;
import org.zstack.utils.logging.CLogger;

import java.io.File;
import java.nio.charset.StandardCharsets;
import java.nio.file.Paths;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import java.util.stream.Collectors;
import java.util.stream.Stream;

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
    // plugin id -> {status, error} of loading it; a record's own status (left by zstack-ctl) comes first
    private static final Map<String, String[]> states = new ConcurrentHashMap<>();
    // plugin id -> {key -> text} of its hooks a call of which hangs while what it was asked about goes on, the first first
    private static final Map<String, Map<String, String>> notResponding = new ConcurrentHashMap<>();
    // class loader -> id of the plugin loaded by it
    private static volatile Map<ClassLoader, String> classLoaders = Collections.emptyMap();
    // the same from the start of a load until the class loader is released: a plugin's beans need the id while they are
    // created; no tenant access follows from it
    private static final Map<ClassLoader, String> owners = new ConcurrentHashMap<>();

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
        if (records == null || recordDir().lastModified() != recordsStamp) {
            records = load();
        }
        List<FeaturePluginInventory> ret = new ArrayList<>();
        for (FeaturePluginInventory r : records) {
            FeaturePluginInventory inv = new FeaturePluginInventory();
            inv.setId(r.getId());
            inv.setName(r.getName());
            inv.setCategory(r.getCategory());
            inv.setVersion(r.getVersion());
            inv.setSha256(r.getSha256());
            inv.setLicenseAddon(r.getLicenseAddon());
            inv.setTellsUsage(r.getTellsUsage());
            inv.setRequires(r.getRequires());
            inv.setStatus(r.getStatus());
            inv.setError(r.getError());
            String[] state = states.get(r.getId());
            if (inv.getStatus() == null && state != null) {
                inv.setStatus(state[0]);
                inv.setError(state[1]);
            }
            if (inv.getError() == null && FeaturePluginInventory.STATUS_LOADED.equals(inv.getStatus())) {
                inv.setError(notResponding(r.getId()));
            }
            ret.add(inv);
        }
        return ret;
    }

    // the states a node reports, the worst first; Disabled is better, Loaded the best, each without an error before one with
    private static final List<String> WORST_FIRST = Arrays.asList(FeaturePluginInventory.STATUS_FAILED,
            FeaturePluginInventory.STATUS_INCOMPATIBLE, FeaturePluginInventory.STATUS_PACKAGE_MISSING,
            FeaturePluginInventory.STATUS_UNLICENSED);

    private static int severity(FeaturePluginInventory inv) {
        int i = WORST_FIRST.indexOf(inv.getStatus());
        if (i >= 0) {
            return i;
        }
        return WORST_FIRST.size() + (FeaturePluginInventory.STATUS_DISABLED.equals(inv.getStatus()) ? 0 : 2)
                + (inv.getError() == null ? 1 : 0);
    }

    /**
     * The plugins as the running management nodes report them: a plugin all nodes report in the same state and package
     * as the first node does; any other plugin as the node reporting the worst state does (the first of them), its
     * error naming that node and the nodes with another version, and appliedNodes the nodes that run the package it
     * reports; a node still loading it, with no status yet, is not taken for its state, and a plugin no node has a status
     * for yet is not listed.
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
            FeaturePluginInventory worst = worstAcrossNodes(byNode, id);
            if (worst != null) {
                ret.add(worst);
            }
        }
        return ret;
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
        // which node a hook hangs on is told also when all run the plugin, or have it disabled
        if (worst.getError() != null && (!agree || FeaturePluginInventory.STATUS_LOADED.equals(worst.getStatus())
                || FeaturePluginInventory.STATUS_DISABLED.equals(worst.getStatus()))) {
            worst.setError(String.format("%s: %s", worstNode, worst.getError()));
        }
        if (agree) {
            return worst;
        }

        List<String> applied = new ArrayList<>();
        for (Map.Entry<String, Map<String, FeaturePluginInventory>> e : byNode.entrySet()) {
            FeaturePluginInventory inv = e.getValue().get(id);
            if (inv == null || inv.getStatus() == null) {
                continue;
            }
            if (!Objects.equals(inv.getSha256(), worst.getSha256())) {
                String other = String.format("%s has version %s", e.getKey(), inv.getVersion());
                worst.setError(worst.getError() == null ? other : worst.getError() + "; " + other);
            } else if (FeaturePluginInventory.STATUS_LOADED.equals(inv.getStatus())) {
                applied.add(e.getKey());
            }
        }
        worst.setAppliedNodes(applied.isEmpty() ? null : applied);
        return worst;
    }

    // how many of the hosts that do not run a plugin's agent part the list names
    static final int MAX_LISTED_HOSTS = 20;

    /**
     * Gives each listed plugin with an agent part the hosts that do not run it: their number, 0 when all do, and at most
     * MAX_LISTED_HOSTS of them, those that refused or failed it first; a cut list keeps one host waiting for its
     * connection when any waits, which is what the page polls for. The hosts come from the database, the same through
     * every node; a plugin not listed (uninstalled) gets none.
     *
     * @param hosts plugin id -&gt; {hostUuid, hostName, state, version, reason} of each such host
     */
    static void setHosts(List<FeaturePluginInventory> inventories, Map<String, List<Map<String, String>>> hosts) {
        for (FeaturePluginInventory inv : inventories) {
            List<Map<String, String>> list = hosts.get(inv.getId());
            if (list == null) {
                continue;
            }
            inv.setDeployingHosts(list.size());
            if (list.isEmpty()) {
                continue;
            }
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
                    copy.remove("runs");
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

    /** Whether the loader loads this record's package into the running node, as each start of the node does. */
    static boolean isLoadable(FeaturePluginInventory record) {
        return record.getStatus() == null && record.getSha256() != null && hasMnPart(record.getId());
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
     * missing package does not count: it is fetched after the start.
     */
    static synchronized List<String> failedToLoad() {
        return installed().stream().filter(FeaturePluginInventory::notLaidOut)
                .map(FeaturePluginInventory::getId).collect(Collectors.toList());
    }

    /** Tells every node: the one in charge of the alarm makes it, whichever node the plugins are on. */
    static void fire(String path, String pluginIds) {
        FeaturePluginData data = new FeaturePluginData();
        data.setNodeUuid(Platform.getManagementServerId());
        data.setHostname(Platform.getManagementServerIp());
        data.setPluginIds(pluginIds);
        new CanonicalEventEmitter().fire(path, data);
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

    /** The name the plugin list shows, the id for a plugin without a record. */
    static String nameOf(String id) {
        return records().stream().filter(r -> r.getId().equals(id) && r.getName() != null)
                .map(FeaturePluginInventory::getName).findFirst().orElse(id);
    }

    static boolean failed(String id) {
        String[] state = states.get(id);
        return state != null && FeaturePluginInventory.STATUS_FAILED.equals(state[0]);
    }

    /**
     * Keeps what these records say of a plugin that is not laid out (Disabled, PackageMissing and so on): when zstack-ctl
     * writes the record anew, the list goes on showing that until the plugin is loaded. A plugin without a record has no
     * state.
     */
    static void keepStates(List<FeaturePluginInventory> records) {
        states.keySet().retainAll(records.stream().map(FeaturePluginInventory::getId).collect(Collectors.toSet()));
        records.stream().filter(r -> r.getStatus() != null).forEach(r -> setState(r.getId(), r.getStatus(), r.getError()));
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
     * @return the id of the feature plugin whose class loader defined the class, null for a platform class
     */
    public static String pluginIdOf(Class<?> clz) {
        ClassLoader cl = clz.getClassLoader();
        if (cl == null) {
            return null;
        }
        return classLoaders.getOrDefault(cl, owners.get(cl));
    }

    private static List<FeaturePluginInventory> load() {
        recordsStamp = recordDir().lastModified();
        List<FeaturePluginInventory> ret = new ArrayList<>();
        Set<String> withMn = new HashSet<>();
        File[] files = recordDir().listFiles((d, n) -> n.endsWith(".yaml"));
        if (files != null) {
            for (File f : files) {
                FeaturePluginInventory inv = loadRecord(f, withMn);
                if (inv != null) {
                    ret.add(inv);
                }
            }
        }
        ret.sort(Comparator.comparing(FeaturePluginInventory::getId));
        mnParts = withMn;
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
    private static FeaturePluginInventory loadRecord(File file, Set<String> withMn) {
        FeaturePluginInventory inv = new FeaturePluginInventory();
        inv.setId(file.getName().replaceAll("\\.yaml$", ""));
        try {
            Map<String, Object> desc = (Map<String, Object>) YamlUtils.load(FileUtils.readFileToString(file, StandardCharsets.UTF_8));
            inv.setId(String.valueOf(desc.get("id")));
            inv.setName(String.valueOf(desc.get("name")));
            inv.setCategory(desc.get("category") == null ? null : String.valueOf(desc.get("category")));
            inv.setVersion(String.valueOf(desc.get("version")));
            inv.setSha256((String) desc.get("sha256"));
            inv.setRequires(requiredPlugins(desc));
            if (desc.get("mn") != null) {
                withMn.add(inv.getId());
            }
            Map<String, Object> license = (Map<String, Object>) desc.get("license");
            if (license != null && license.containsKey("addon")) {
                inv.setLicenseAddon(license.get("addon") == null ? "" : (String) license.get("addon"));
            }
            Map<String, Object> lifecycle = (Map<String, Object>) desc.get("lifecycle");
            inv.setTellsUsage(lifecycle != null && Stream.of("usedBy", "inUseQueries").map(lifecycle::get)
                    .anyMatch(entries -> entries != null && !((List<?>) entries).isEmpty()));

            // zstack-ctl leaves a record without files when a plugin cannot be brought to its desired state
            Map<String, Object> skip = (Map<String, Object>) desc.get("skip");
            if (skip != null) {
                inv.setStatus(String.valueOf(skip.get("status")));
                inv.setError(skip.get("reason") == null ? null : String.valueOf(skip.get("reason")));
            }
        } catch (Throwable t) {
            if (!file.exists()) {
                // zstack-ctl is laying the plugin out again, or removes it: it takes the record away first
                return null;
            }
            inv.setStatus(FeaturePluginInventory.STATUS_FAILED);
            inv.setError(t.toString());
            logger.warn(String.format("failed to read the record of feature plugin %s", file.getAbsolutePath()), t);
        }
        return inv;
    }
}
