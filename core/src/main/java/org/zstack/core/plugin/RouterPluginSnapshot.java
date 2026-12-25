package org.zstack.core.plugin;

import com.google.gson.Gson;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import org.apache.commons.codec.digest.DigestUtils;
import org.zstack.core.cloudbus.ResourceDestinationMaker;
import org.zstack.core.db.DatabaseFacade;
import org.zstack.core.db.GLock;
import org.zstack.header.core.external.plugin.FeaturePluginInventory;
import org.zstack.header.core.external.plugin.FeaturePluginPackageInventory;
import org.zstack.header.core.external.plugin.GetFeaturePluginsOnNodeReply;
import org.zstack.header.plugin.contract.ContractVersion;
import org.zstack.header.plugin.sdk.LicenseCheckPoint;
import org.zstack.header.plugin.sdk.PluginDescriptor;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.security.PublicKey;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Set;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.TreeMap;
import java.util.concurrent.TimeUnit;
import java.util.function.BooleanSupplier;
import java.util.function.Supplier;

/** One complete set per router. An incomplete view must never be sent as an uninstall. */
public final class RouterPluginSnapshot {
    private final DatabaseFacade dbf;
    private final FeaturePluginCoordinator coordinator;
    private final ResourceDestinationMaker owners;

    private final Path cuts;
    private final Supplier<Collection<PublicKey>> trust;

    /**
     * @param cuts the folder where zstack-ctl writes each package's router cuts at install: &lt;id&gt;-&lt;arch&gt;.tar.gz for a
     *             package with a program, &lt;id&gt;-noarch.tar.gz for one that only declares fill-ins
     * @param trust the publisher keys zstack-ctl trusts, without the revoked ones
     */
    public RouterPluginSnapshot(DatabaseFacade dbf, FeaturePluginCoordinator coordinator, ResourceDestinationMaker owners,
                                Path cuts, Supplier<Collection<PublicKey>> trust) {
        this.dbf = dbf;
        this.coordinator = coordinator;
        this.owners = owners;
        this.cuts = cuts;
        this.trust = trust;
    }

    // The desired set the router revision records: id to catalog sha256.
    private static String desired(Map<String, Target> targets) {
        return new Gson().toJson(hashes(targets));
    }

    public static final class Receipt {
        private final String desired;
        // a set sent differently at the same revision takes the next one (see revisionFor)
        public volatile long revision;
        private final long attempt;
        private final String owner;
        private final String router;
        private final Map<String, Target> targets;
        private final Set<String> members;
        // of the targets, those that did not run on every management node when the set was made
        private final Set<String> inactive;

        Receipt(String router, String owner, long revision, long attempt, Map<String, Target> targets, Set<String> members, Set<String> inactive, String desired) {
            this.desired = desired;
            this.router = router;
            this.owner = owner;
            this.revision = revision;
            this.attempt = attempt;
            this.targets = targets;
            this.members = members;
            this.inactive = inactive;
        }

        public boolean contains(String id) {
            return targets.containsKey(id);
        }

        /** Whether the plugin runs on every management node and may talk to its part on the router. */
        public boolean active(String id) {
            return contains(id) && !inactive.contains(id);
        }
    }

    public static final class Snapshot {
        public final Receipt receipt;
        private final Path cuts;
        private final Supplier<Collection<PublicKey>> trust;

        Snapshot(Receipt receipt, Path cuts, Supplier<Collection<PublicKey>> trust) {
            this.receipt = receipt;
            this.cuts = cuts;
            this.trust = trust;
        }

        /** The ids of the complete set; sending a subset would uninstall the others on the router. */
        public Set<String> ids() {
            return Collections.unmodifiableSet(receipt.targets.keySet());
        }

        /**
         * The signed router cut of a package for a CPU type, as zstack-ctl wrote it from the verified package, checked
         * again here before it leaves: a trusted signature over its manifest, the manifest digest of every file it
         * holds, and the id and version the catalog installed. The router checks the signature again.
         */
        public byte[] cut(String id, String architecture) throws IOException {
            Target target = receipt.targets.get(id);
            require(target != null && architecture.matches("x86_64|aarch64|loongarch64"), "Unknown router package");
            Path path = cuts.resolve(id + "-" + (target.binary ? architecture : "noarch") + ".tar.gz");
            if (!Files.isRegularFile(path, LinkOption.NOFOLLOW_LINKS)) {
                throw new Refused(Delivery.MissingExecutable);
            }
            require(Files.size(path) <= MAX_CUT, "Router cut too large");
            byte[] cut = Files.readAllBytes(path);
            Collection<PublicKey> keys = trust.get();
            // no keys verify nothing: the router is not sent a set without the plugins rather than its own
            require(keys != null && !keys.isEmpty(), "Feature plugin publisher keys unavailable");
            if (!verifiedCut(cut, id, target.version, target.binary ? architecture : null, keys)) {
                throw new Refused(Delivery.UnverifiedCut);
            }
            return cut;
        }

        /** The plugins of the set this router cannot take, with the reason for each; the others go without them. */
        public Map<String, String> unsupported(String os, String architecture, int minor) {
            Map<String, String> refused = new TreeMap<>();
            receipt.targets.forEach((id, target) -> {
                if (receipt.inactive.contains(id)) {
                    refused.put(id, Delivery.Inactive.reason);
                } else if (target.binary && !target.architectures.contains(architecture)) {
                    refused.put(id, Delivery.MissingExecutable.reason);
                } else if (!target.guestOsTypes.contains(os)) {
                    refused.put(id, Delivery.UnsupportedOS.reason);
                } else if (target.contractMinor > minor) {
                    refused.put(id, Delivery.ContractMismatch.reason);
                }
            });
            return refused;
        }
    }

    private static final String DESCRIPTOR = "plugin.yaml";
    private static final String MANIFEST = "META-INF/MANIFEST.sha256";
    private static final String SIGNATURE = "META-INF/zpkg.sig";

    /** The regular files of a gzip tar, or null for anything else in it: links, folders, extended headers, repeats. */
    static Map<String, byte[]> tarFiles(byte[] gzip) throws IOException {
        Map<String, byte[]> files = new TreeMap<>();
        byte[] tar;
        try (java.util.zip.GZIPInputStream in = new java.util.zip.GZIPInputStream(new java.io.ByteArrayInputStream(gzip))) {
            // a cut of at most 16 MiB expands to no more than the router itself takes
            java.io.ByteArrayOutputStream out = new java.io.ByteArrayOutputStream();
            byte[] buf = new byte[65536];
            for (int n; (n = in.read(buf)) > 0; ) {
                out.write(buf, 0, n);
                if (out.size() > MAX_EXPANDED_CUT) {
                    return null;
                }
            }
            tar = out.toByteArray();
        } catch (IOException e) {
            // a truncated or corrupt cut verifies nothing
            return null;
        }
        int at = 0;
        while (at + 512 <= tar.length) {
            boolean end = true;
            for (int i = at; i < at + 512; i++) {
                if (tar[i] != 0) {
                    end = false;
                    break;
                }
            }
            if (end) {
                return files;
            }
            String name = field(tar, at, 100);
            String prefix = field(tar, at + 345, 155);
            byte type = tar[at + 156];
            long size;
            try {
                size = Long.parseLong(field(tar, at + 124, 12).trim(), 8);
            } catch (NumberFormatException e) {
                return null;
            }
            if ((type != '0' && type != 0) || size < 0 || !prefix.isEmpty() || name.isEmpty()
                    || at + 512 + size > tar.length || files.containsKey(name)) {
                return null;
            }
            files.put(name, java.util.Arrays.copyOfRange(tar, at + 512, at + 512 + (int) size));
            at += 512 + (int) ((size + 511) / 512 * 512);
        }
        return null;
    }

    private static String field(byte[] tar, int off, int len) {
        int end = off;
        while (end < off + len && tar[end] != 0) {
            end++;
        }
        return new String(tar, off, end - off, java.nio.charset.StandardCharsets.UTF_8);
    }

    static boolean verifiedCut(byte[] cut, String id, String version, String architecture,
                               java.util.Collection<java.security.PublicKey> keys) throws IOException {
        Map<String, byte[]> files = tarFiles(cut);
        Set<String> expected = new HashSet<>(java.util.Arrays.asList(DESCRIPTOR, MANIFEST, SIGNATURE));
        if (architecture != null) {
            expected.add("agent/vrouter/" + architecture + "/plugin");
        }
        if (files == null || !files.keySet().equals(expected) || keys == null) {
            return false;
        }
        byte[] manifest = files.get(MANIFEST);
        boolean signed = false;
        for (java.security.PublicKey key : keys) {
            try {
                java.security.Signature verifier = java.security.Signature.getInstance(
                        "EC".equals(key.getAlgorithm()) ? "SHA256withECDSA" : "SHA256withRSA");
                verifier.initVerify(key);
                verifier.update(manifest);
                if (verifier.verify(files.get(SIGNATURE))) {
                    signed = true;
                    break;
                }
            } catch (java.security.GeneralSecurityException ignored) {
                // a key of another kind
            }
        }
        if (!signed) {
            return false;
        }
        Map<String, String> digests = new HashMap<>();
        for (String line : new String(manifest, java.nio.charset.StandardCharsets.UTF_8).split("\n")) {
            String[] entry = line.split("  ", 2);
            if (entry.length != 2 || !entry[0].matches("[0-9a-f]{64}") || digests.put(entry[1], entry[0]) != null) {
                return false;
            }
        }
        for (Map.Entry<String, byte[]> file : files.entrySet()) {
            if (!file.getKey().equals(MANIFEST) && !file.getKey().equals(SIGNATURE)
                    && !DigestUtils.sha256Hex(file.getValue()).equals(digests.get(file.getKey()))) {
                return false;
            }
        }
        // signed and listed in the manifest: the descriptor the publisher packed
        Object desc = new org.yaml.snakeyaml.Yaml(new org.yaml.snakeyaml.constructor.SafeConstructor(
                new org.yaml.snakeyaml.LoaderOptions())).load(new String(files.get(DESCRIPTOR), java.nio.charset.StandardCharsets.UTF_8));
        return desc instanceof Map && id.equals(((Map<?, ?>) desc).get("id"))
                && version.equals(String.valueOf(((Map<?, ?>) desc).get("version")));
    }

    private static void require(boolean valid, String message) {
        if (!valid) {
            throw new IllegalStateException(message);
        }
    }

    static final long MAX_CUT = 16L << 20;
    static final long MAX_EXPANDED_CUT = MAX_CUT + (3L << 20);

    static final class Target {
        final boolean binary;
        final boolean loadBalancerInstances;
        final String version;
        final String sha;
        final String addon;
        final String descriptor;
        final boolean management;
        final String contract;
        final int contractMinor;
        Set<String> architectures;
        Set<String> guestOsTypes;

        Target(String descriptor, String version, String sha, JsonObject desc) {
            this.descriptor = descriptor;
            this.version = version;
            this.sha = sha;
            require(sha.matches("[a-f0-9]{64}") && version.equals(desc.get("version").getAsString())
                    && desc.get("vrouter").isJsonObject(), "Invalid router plugin descriptor");
            JsonObject router = desc.getAsJsonObject("vrouter");
            binary = router.has("binary");
            loadBalancerInstances = router.has("loadBalancerInstances") && router.get("loadBalancerInstances").getAsBoolean();
            require((!binary || "agent/vrouter/{arch}/plugin".equals(router.get("binary").getAsString()))
                    && (binary || router.has("fillIns")), "Invalid router plugin descriptor");
            JsonObject license = desc.getAsJsonObject("license");
            addon = license == null || !license.has("addon") ? null : license.get("addon").getAsString();
            require(addon == null || !addon.trim().isEmpty(), "Invalid license");
            management = desc.has("mn");
            contract = desc.getAsJsonObject("requires").get("contract").getAsString();
            contractMinor = ContractVersion.requiredMinor(Collections.singletonMap("contract", contract));
        }
    }

    private Map<String, Target> readTargets(Connection db, boolean lock) throws SQLException {
        Map<String, Target> targets = new TreeMap<>();
        String sql = "SELECT id, version, sha256, descriptor FROM FeaturePluginVO WHERE state='Enabled' ORDER BY id"
                + (lock ? " LOCK IN SHARE MODE" : "");
        try (PreparedStatement stmt = db.prepareStatement(sql); ResultSet rows = stmt.executeQuery()) {
            while (rows.next()) {
                String id = rows.getString("id");
                JsonObject desc = new JsonParser().parse(rows.getString("descriptor")).getAsJsonObject();
                require(id.equals(desc.get("id").getAsString()), "Plugin catalog mismatch");
                if (desc.has("vrouter")) {
                    require(id.matches("[A-Za-z0-9][A-Za-z0-9._-]{0,63}"), "Invalid router plugin id");
                    targets.put(id, new Target(rows.getString("descriptor"), rows.getString("version"), rows.getString("sha256"), desc));
                }
            }
        }
        require(targets.size() <= 64, "Too many router packages");
        return targets;
    }

    // An instance of a dedicated load balancer runs the router's program too, but takes only the packages that ask for it.
    private static Map<String, Target> takenBy(String applianceVmType, Map<String, Target> targets) {
        if (!"SLB".equals(applianceVmType)) {
            return targets;
        }
        Map<String, Target> taken = new TreeMap<>(targets);
        taken.values().removeIf(target -> !target.loadBalancerInstances);
        return taken;
    }

    private static Map<String, Target> takenBy(Connection db, String router, Map<String, Target> targets) throws SQLException {
        if (targets.isEmpty()) {
            return targets;
        }
        try (PreparedStatement stmt = db.prepareStatement("SELECT applianceVmType FROM ApplianceVmVO WHERE uuid=?")) {
            stmt.setString(1, router);
            try (ResultSet row = stmt.executeQuery()) {
                return takenBy(row.next() ? row.getString(1) : null, targets);
            }
        }
    }

    private Map<String, Target> readTargets(Connection db, String router, boolean lock) throws SQLException {
        return takenBy(db, router, readTargets(db, lock));
    }

    private static Map<String, String> hashes(Map<String, Target> targets) {
        Map<String, String> result = new TreeMap<>();
        targets.forEach((id, target) -> result.put(id, target.sha));
        return result;
    }

    private Set<String> membership() {
        return new HashSet<>(owners.getManagementNodesInHashRing());
    }

    private static final class Answer {
        final long askedAt = System.nanoTime();
        final Set<String> members;
        Collection<GetFeaturePluginsOnNodeReply> nodes;

        Answer(Set<String> members) {
            this.members = members;
        }
    }

    // how long the routers of one round of polls share an answer
    long sharedNanos = TimeUnit.SECONDS.toNanos(5);
    private volatile Answer lastAnswer;
    private final Object sharing = new Object();
    private long failedAt = System.nanoTime(); // guarded by sharing

    // All routers are polled in one burst, and each poll needs the same answer. A stop, a removal and another version are
    // read from the catalog (current), never from here. An answer by which a plugin does not run everywhere is not
    // shared: the router gets the plugin as soon as it does.
    private Set<String> inactiveInRound(Receipt receipt) {
        if (receipt.targets.isEmpty() || !receipt.inactive.isEmpty()) {
            return inactive(receipt.targets, receipt.members);
        }
        long arrived = System.nanoTime();
        synchronized (sharing) {
            // a silent node costs every poll that waited here its bound only once
            require(failedAt - arrived <= 0, "Incomplete management node inventory");
            Answer last = lastAnswer;
            if (last != null && arrived - last.askedAt < sharedNanos && last.members.equals(receipt.members)
                    && inactive(receipt.targets, last).isEmpty()) {
                return Collections.emptySet();
            }
            try {
                return inactive(receipt.targets, receipt.members);
            } catch (RuntimeException failure) {
                failedAt = System.nanoTime();
                throw failure;
            }
        }
    }

    private Answer ask(Set<String> members) {
        Answer answer = new Answer(members);
        Map<String, String> silent = new HashMap<>();
        answer.nodes = coordinator.pluginsOnNodes(silent).values();
        Set<String> answered = new HashSet<>();
        answer.nodes.forEach(node -> answered.add(node.getNodeUuid()));
        require(silent.isEmpty() && answer.nodes.size() == members.size() && members.equals(answered),
                "Incomplete management node inventory");
        require(answer.nodes.stream().allMatch(node -> node.getInventories() != null && node.getLoadedIds() != null),
                "Missing node state");
        lastAnswer = answer;
        return answer;
    }

    // The plugins that do not run on every management node. A router keeps what it has of them; the others and the
    // removals do not wait for them.
    private Set<String> inactive(Map<String, Target> wanted, Set<String> members) {
        return wanted.isEmpty() ? new HashSet<>() : inactive(wanted, ask(members));
    }

    private static Set<String> inactive(Map<String, Target> wanted, Answer answer) {
        Set<String> inactive = new HashSet<>();
        for (GetFeaturePluginsOnNodeReply node : answer.nodes) {
            Map<String, FeaturePluginInventory> records = new HashMap<>();
            for (FeaturePluginInventory inv : node.getInventories()) {
                require(records.put(inv.getId(), inv) == null, "Duplicate node record");
            }
            wanted.forEach((id, target) -> {
                FeaturePluginInventory inv = records.get(id);
                if (inv == null || !FeaturePluginInventory.STATUS_LOADED.equals(inv.getStatus())
                        || !target.version.equals(inv.getVersion()) || !target.sha.equals(inv.getSha256())
                        || !Objects.equals(target.addon, inv.getLicenseAddon())
                        || target.management && (!node.getLoadedIds().contains(id)
                        || node.getLoadedSha256() == null || !target.sha.equals(node.getLoadedSha256().get(id)))) {
                    inactive.add(id);
                }
            });
        }
        return inactive;
    }

    private void verifyLicense(String id, Target target) {
        require(coordinator.licenseError(new PluginDescriptor(id, target.version, target.addon),
                LicenseCheckPoint.LOAD) == null, "Router plugin license unavailable");
    }

    // The packages of this node as zstack-ctl last listed them. Every router gets its complete set again every few
    // minutes, and zstack-ctl is a program of its own: it runs only for a package that is not in this list yet. The
    // checksum of a package fixes all that is taken from the list.
    private volatile List<FeaturePluginPackageInventory> catalog = Collections.emptyList();

    private static FeaturePluginPackageInventory find(List<FeaturePluginPackageInventory> catalog, String id, Target t) {
        return catalog.stream().filter(pkg -> id.equals(pkg.getId())
                && t.sha.equals(pkg.getSha256()) && t.version.equals(pkg.getVersion())
                && Objects.equals(t.addon, pkg.getLicenseAddon()) && Boolean.TRUE.equals(pkg.getDesired())
                && pkg.getError() == null && pkg.getIncompatible() == null).findFirst().orElse(null);
    }

    // Check every package against the catalog of this node; the cuts are read when a router asks for its CPU type.
    void materialize(Map<String, Target> targets) {
        if (targets.isEmpty()) {
            return;
        }
        List<FeaturePluginPackageInventory> last = catalog;
        boolean listed = targets.entrySet().stream().allMatch(e -> find(last, e.getKey(), e.getValue()) != null);
        List<FeaturePluginPackageInventory> packages = listed ? last : coordinator.packages();
        if (!listed) {
            catalog = packages;
        }
        for (Map.Entry<String, Target> e : targets.entrySet()) {
            String id = e.getKey();
            Target t = e.getValue();
            verifyLicense(id, t);
            FeaturePluginPackageInventory p = find(packages, id, t);
            require(p != null, "Missing or incompatible router package");
            require(t.contract.equals(p.getRouterContract())
                    && (!t.binary || p.getRouterArchitectures() != null && !p.getRouterArchitectures().isEmpty())
                    && p.getRouterGuestOsTypes() != null && !p.getRouterGuestOsTypes().isEmpty(),
                    "Missing or inconsistent router package capability data for " + id);
            t.architectures = p.getRouterArchitectures() == null ? new HashSet<>() : new HashSet<>(p.getRouterArchitectures());
            t.guestOsTypes = new HashSet<>(p.getRouterGuestOsTypes());
        }
    }

    // A router applies a complete set. A failed acknowledgement says nothing about
    // the running version of an individual member. Never expose a peer's error body.
    public enum Delivery {
        Unbound("Unbound", "Waiting for a trusted router binding"),
        Waiting("Waiting", "Waiting for router acknowledgement"),
        MissingExecutable("Refused", "The plugin has no executable for this CPU"),
        UnsupportedOS("Refused", "The plugin does not support this router OS"),
        ContractMismatch("Refused", "The plugin requires a newer router runtime"),
        UnverifiedCut("Refused", "The plugin's router cut failed the management node's signature check"),
        IncompatibleTarget("Refused", "Incompatible router plugin target"),
        Inactive("Refused", "The plugin does not run on every management node"),
        Unreported("Waiting", "The management node of this router has not reported the state of the plugin"),
        PackageRefused("Refused", "Router refused the plugin set"),
        Unconfirmed("Failed", "Router did not confirm the complete plugin set");

        final String state;
        final String reason;

        Delivery(String state, String reason) {
            this.state = state;
            this.reason = reason;
        }

        public String reason() {
            return reason;
        }
    }

    public static final class Refused extends IllegalStateException {
        public final Delivery delivery;
        // the router's answer stays the same until it starts or reconnects, such as that of a system without plugins
        public final boolean permanent;

        public Refused(Delivery delivery) {
            this(delivery, false);
        }

        public Refused(Delivery delivery, boolean permanent) {
            super(delivery.reason);
            this.delivery = delivery;
            this.permanent = permanent;
        }
    }

    public Map<String, List<Map<String, String>>> deployingRouters(
            Map<String, Map<String, Map<String, Map<String, String>>>> problemsByNode) throws SQLException {
        List<Map<String, String>> routers = new ArrayList<>();
        Map<String, Target> targets = read(routers);
        // A plugin callback may read resource settings. Never keep a connection while it runs.
        return deployingRouters(targets, routers, problemsByNode);
    }

    /** See FeaturePluginAgentExtensionPoint.routersNotRunning. */
    public List<Map<String, String>> notRunning(String id, Collection<String> routerUuids,
            Map<String, Map<String, Map<String, Map<String, String>>>> problemsByNode) throws SQLException {
        List<Map<String, String>> routers = new ArrayList<>();
        Map<String, Target> targets = read(routers);
        return notRunning(id, routerUuids, targets, routers, problemsByNode);
    }

    List<Map<String, String>> notRunning(String id, Collection<String> routerUuids, Map<String, Target> targets,
            List<Map<String, String>> routers, Map<String, Map<String, Map<String, Map<String, String>>>> problemsByNode) {
        if (!targets.containsKey(id)) {
            return null;
        }
        Map<String, Map<String, String>> outstanding = new HashMap<>();
        // the list says nothing of a router that was never reached, nor of an unknown one
        routerUuids.forEach(uuid -> outstanding.put(uuid, row(Delivery.Unbound)));
        routers.stream().filter(router -> takenBy(router.get("applianceVmType"), targets).containsKey(id))
                .forEach(router -> outstanding.remove(router.get("routerUuid")));
        deployingRouters(targets, routers, problemsByNode).getOrDefault(id, Collections.emptyList()).stream()
                .filter(router -> !router.containsKey("runs")) // the version from before runs there
                .forEach(router -> outstanding.put(router.get("routerUuid"), router));
        List<Map<String, String>> result = new ArrayList<>();
        for (String uuid : routerUuids) {
            Map<String, String> router = outstanding.get(uuid);
            if (router != null) {
                Map<String, String> row = new HashMap<>();
                row.put("uuid", uuid);
                row.put("name", router.get("routerName"));
                // a router that has nothing of it yet gets it once every node runs it
                row.put("state", Delivery.Inactive.reason.equals(router.get("reason")) ? "Waiting" : router.get("state"));
                row.put("reason", router.get("reason"));
                row.values().removeIf(Objects::isNull);
                result.add(row);
            }
        }
        return result;
    }

    // The packages with a router part, and into routers what is recorded of each router that was reached or tried.
    private Map<String, Target> read(List<Map<String, String>> routers) throws SQLException {
        // Compare the catalog even before a new attempt. A disconnected router
        // with an older successful receipt must not appear up to date.
        String sql = "SELECT r.routerUuid, v.name, a.applianceVmType, r.desired, r.delivery, r.removals FROM RouterPluginRevisionVO r "
                + "JOIN VmInstanceVO v ON v.uuid = r.routerUuid JOIN ApplianceVmVO a ON a.uuid = r.routerUuid";
        try (Connection db = dbf.getDataSource().getConnection()) {
            db.setAutoCommit(false);
            try (PreparedStatement stmt = db.prepareStatement(sql)) {
                Map<String, Target> targets = readTargets(db, false);
                try (ResultSet rows = stmt.executeQuery()) {
                    while (rows.next()) {
                        Map<String, String> router = new HashMap<>();
                        for (String field : new String[]{"routerUuid", "name", "applianceVmType", "desired", "delivery", "removals"}) {
                            router.put(field, rows.getString(field));
                        }
                        routers.add(router);
                    }
                }
                return targets;
            } finally {
                db.rollback();
            }
        }
    }

    Map<String, List<Map<String, String>>> deployingRouters(Map<String, Target> targets, List<Map<String, String>> routers,
            Map<String, Map<String, Map<String, Map<String, String>>>> problemsByNode) {
        Map<String, List<Map<String, String>>> result = new HashMap<>();
        for (Map<String, String> router : routers) {
            Map<String, Target> taken = takenBy(router.get("applianceVmType"), targets);
            Map<String, String> desired = hashes(taken);
            String sent = router.get("desired");
            String expected = desired(taken);
            String status = router.get("delivery");
            if (!expected.equals(sent) && !Delivery.Unbound.name().equals(status)) {
                status = Delivery.Waiting.name();
            } else if (status == null) {
                // delivered: show what the router reports of each plugin that does not run as it should. Only the node
                // that manages the router now counts; without its answer the state is unknown, not good.
                String uuid = router.get("routerUuid");
                Map<String, Map<String, String>> problems = problemsByNode.getOrDefault(owners.makeDestination(uuid),
                        Collections.emptyMap()).get(uuid);
                desired.forEach((id, sha) -> {
                    Map<String, String> known = problems == null ? row(Delivery.Unreported) : problems.get(id);
                    if (known != null) {
                        Map<String, String> problem = new HashMap<>(known);
                        problem.put("routerUuid", uuid);
                        problem.put("routerName", router.get("name"));
                        problem.put("pluginSha", sha);
                        result.computeIfAbsent(id, k -> new ArrayList<>()).add(problem);
                    }
                });
                continue;
            }
            Delivery delivery = Delivery.valueOf(status);
            Map<String, String> row = row(delivery);
            row.put("routerUuid", router.get("routerUuid"));
            row.put("routerName", router.get("name"));
            desired.forEach((id, sha) -> {
                Map<String, String> item = new HashMap<>(row);
                item.put("pluginSha", sha);
                result.computeIfAbsent(id, k -> new ArrayList<>()).add(item);
            });
            removals(sent, router.get("removals"), desired.keySet()).entrySet().forEach(entry -> {
                String id = entry.getKey();
                Map<String, String> item = new HashMap<>(row);
                item.put("pluginId", id);
                result.computeIfAbsent(id, k -> new ArrayList<>()).add(item);
            });
        }
        return result;
    }

    private static Map<String, String> row(Delivery delivery) {
        Map<String, String> row = new HashMap<>();
        row.put("state", delivery.state);
        row.put("reason", delivery.reason);
        return row;
    }

    // What each router last reported of its plugins: router uuid to plugin id to its state (sha256, state, reason).
    private final Map<String, Map<String, Map<String, String>>> runtime = new java.util.concurrent.ConcurrentHashMap<>();

    /** Records what a router reported of its plugins in a reconcile or status answer. */
    public void recordRuntime(String router, Map<String, Map<String, String>> states) {
        if (states == null) {
            runtime.remove(router);
        } else {
            runtime.put(router, Collections.unmodifiableMap(new TreeMap<>(states)));
        }
    }

    /**
     * The state row of a delivered plugin the router reports Failed or Refused, or null. A program stopped on an HA
     * backup is not a problem.
     */
    static Map<String, String> runtimeProblem(Map<String, Map<String, String>> states, String id) {
        Map<String, String> state = states.get(id);
        if (state == null || !("Failed".equals(state.get("state")) || "Refused".equals(state.get("state")))) {
            return null;
        }
        Map<String, String> row = new HashMap<>();
        row.put("state", state.get("state"));
        String reason = state.get("reason");
        row.put("reason", reason == null ? "" : reason.length() > 512 ? reason.substring(0, 512) : reason);
        if (state.containsKey("runs")) {
            row.put("runs", state.get("runs"));
        }
        return row;
    }

    /** What the routers this node manages last reported, for the plugin list of any node: see the extension point. */
    public Map<String, Map<String, Map<String, String>>> routerProblems() {
        // a router another node has taken over: an old report must not come back with it
        runtime.keySet().removeIf(router -> !owners.isManagedByUs(router));
        Map<String, Map<String, Map<String, String>>> result = new HashMap<>();
        runtime.forEach((router, states) -> {
            Map<String, Map<String, String>> problems = new HashMap<>();
            states.keySet().forEach(id -> {
                Map<String, String> problem = runtimeProblem(states, id);
                if (problem != null) {
                    problems.put(id, problem);
                }
            });
            result.put(router, problems);
        });
        return result;
    }

    // Retain removals across retries until an acknowledgement of the complete set.
    // An id installed again belongs to the current deployment, never to both lists.
    private static JsonObject removals(String sent, String pending, Set<String> wanted) {
        JsonParser parser = new JsonParser();
        JsonObject result = pending == null ? new JsonObject() : parser.parse(pending).getAsJsonObject();
        parser.parse(sent).getAsJsonObject().entrySet().forEach(e -> result.addProperty(e.getKey(), true));
        wanted.forEach(result::remove);
        return result;
    }

    // The router revision stays stable on retry. The attempt must not, or a late
    // failure of the same revision could overwrite a later success.
    // A removal ends with an acknowledgement, or on a router whose system never takes plugins when it was never
    // offered a set: nothing is there. One that took a set under another system keeps its removal open.
    public boolean finish(Receipt receipt, Exception failure) throws SQLException {
        Refused refused = failure instanceof Refused ? (Refused) failure : null;
        String sql = "UPDATE RouterPluginRevisionVO SET delivery=?"
                + (failure == null ? ", removals=NULL"
                        : refused != null && refused.permanent ? ", removals=IF(sent IS NULL, NULL, removals)" : "")
                + " WHERE routerUuid=? AND ownerUuid=? AND revision=? AND attempt=? AND delivery='Waiting'";
        try (Connection db = dbf.getDataSource().getConnection();
             PreparedStatement stmt = db.prepareStatement(sql)) {
            stmt.setString(1, failure == null ? null : (refused == null ? Delivery.Unconfirmed : refused.delivery).name());
            stmt.setString(2, receipt.router);
            stmt.setString(3, receipt.owner);
            stmt.setLong(4, receipt.revision);
            stmt.setLong(5, receipt.attempt);
            return stmt.executeUpdate() == 1;
        }
    }

    private static class State {
        long attempt;
        long revision;
        String owner;
        String desired = "{}";
        String removals;
        boolean unbound;
    }

    private State state(Connection db, String router, boolean lock) throws SQLException {
        State current = new State();
        try (PreparedStatement stmt = db.prepareStatement(
                "SELECT revision, ownerUuid, desired, attempt, removals, delivery FROM RouterPluginRevisionVO WHERE routerUuid=?" + (lock ? " FOR UPDATE" : ""))) {
            stmt.setString(1, router);
            try (ResultSet row = stmt.executeQuery()) {
                if (row.next()) {
                    current.revision = row.getLong(1);
                    current.attempt = row.getLong("attempt");
                    current.owner = row.getString(2);
                    current.desired = row.getString(3);
                    current.removals = row.getString("removals");
                    current.unbound = Delivery.Unbound.name().equals(row.getString("delivery"));
                    boolean pending = current.unbound && current.revision == 0 && current.attempt == 0
                            && "{}".equals(current.desired) && current.removals == null;
                    require((current.revision > 0 || pending) && current.owner != null && current.desired != null,
                            "Invalid router revision");
                }
            }
        }
        return current;
    }

    private boolean owns(String router, String owner) {
        return owner != null && owners.isManagedByUs(router) && owner.equals(owners.makeDestination(router));
    }

    // The API event is published before the feature operation unlocks. Only the
    // asynchronous inventory worker waits here. A busy cluster falls back to pings.
    public void awaitOperation() {
        GLock lock = new GLock(PluginManagerImpl.FEATURE_PLUGIN_OPERATION_SIGNATURE, 1, dbf);
        lock.setAlsoUseMemoryLock(false);
        lock.lock();
        lock.unlock();
    }

    public boolean managedLocally(String router) {
        return owners.isManagedByUs(router);
    }

    // Only the owner observes its local directory. A missing first binding is not
    // an attempted delivery, so it must not create an uninstall or consume revision 1.
    public void unbound(String router, BooleanSupplier stillMissing) throws SQLException {
        String owner = owners.makeDestination(router);
        if (!owns(router, owner)) {
            return;
        }
        try (Connection db = dbf.getDataSource().getConnection()) {
            db.setAutoCommit(false);
            try {
                State last = state(db, router, true);
                if (last.unbound || ("{}".equals(last.desired) && last.removals == null && readTargets(db, router, false).isEmpty())
                        || !owns(router, owner) || !stillMissing.getAsBoolean()) {
                    db.rollback();
                    return;
                }
                // Keep prior hashes, removals and owner. A new owner still has to advance the revision.
                String sql = last.revision == 0
                        ? "INSERT INTO RouterPluginRevisionVO (routerUuid,ownerUuid,revision,desired,delivery)"
                            + " VALUES (?,?,0,'{}','Unbound')"
                        : "UPDATE RouterPluginRevisionVO SET delivery='Unbound' WHERE routerUuid=?";
                try (PreparedStatement stmt = db.prepareStatement(sql)) {
                    stmt.setString(1, router);
                    if (last.revision == 0) {
                        stmt.setString(2, owner);
                    }
                    stmt.executeUpdate();
                }
                db.commit();
            } catch (SQLException | RuntimeException failure) {
                db.rollback();
                throw failure;
            }
        }
    }

    /**
     * True when there is nothing to deliver to the router: no router package it takes is installed and it has no set
     * to remove. Routers are then never contacted, which is every router while no plugin has a router part.
     */
    public boolean idle(String router) throws SQLException {
        try (Connection db = dbf.getDataSource().getConnection()) {
            if (!readTargets(db, router, false).isEmpty()) {
                return false;
            }
            State current = state(db, router, false);
            return current.revision == 0 || "{}".equals(current.desired) && current.removals == null;
        }
    }

    /** Whether an installed package goes to this router. */
    public boolean takes(String router, String id) throws SQLException {
        try (Connection db = dbf.getDataSource().getConnection()) {
            return readTargets(db, router, false).containsKey(id);
        }
    }

    public Snapshot prepare(String router) throws SQLException, IOException {
        String owner = owners.makeDestination(router);
        require(owns(router, owner), "Router owned by another management node");
        State before;
        Map<String, Target> wanted;
        try (Connection db = dbf.getDataSource().getConnection()) {
            before = state(db, router, false);
            wanted = readTargets(db, router, false);
        }
        JsonObject previous = removals(before.desired, before.removals, wanted.keySet());
        Set<String> members = membership();
        require(members.contains(owner), "Router owner absent from ring");
        Set<String> inactive = inactive(wanted, members);
        Map<String, Target> active = new TreeMap<>(wanted);
        active.keySet().removeAll(inactive);
        materialize(active);
        String desired = desired(wanted);
        // Never hold a GLock over a peer call, package read or router request.
        GLock lock = new GLock(PluginManagerImpl.FEATURE_PLUGIN_OPERATION_SIGNATURE, 0, dbf);
        // GLock's optional JVM lock waits indefinitely even with a zero DB timeout.
        // A busy operation should defer this poll until the next online signal.
        lock.setAlsoUseMemoryLock(false);
        lock.lock();
        try (Connection db = dbf.getDataSource().getConnection()) {
            db.setAutoCommit(false);
            try {
                State current = state(db, router, true);
                require(current.revision == before.revision && current.attempt == before.attempt
                        && Objects.equals(current.removals, before.removals) && current.desired.equals(before.desired)
                        && Objects.equals(current.owner, before.owner), "Router revision changed while preparing");
                Map<String, Target> latest = readTargets(db, router, true);
                require(matches(latest, wanted), "Router catalog changed while preparing");
                require(owns(router, owner), "Router ownership changed while preparing");
                require(members.equals(membership()), "Management node membership changed while preparing");
                long revision = before.revision;
                if (revision == 0 || !owner.equals(before.owner) || !desired.equals(before.desired)) {
                    revision = Math.addExact(revision, 1L);
                    try (PreparedStatement stmt = db.prepareStatement("INSERT INTO RouterPluginRevisionVO "
                            + "(routerUuid,revision,ownerUuid,desired) VALUES (?,?,?,?) ON DUPLICATE KEY UPDATE "
                            + "revision=VALUES(revision), ownerUuid=VALUES(ownerUuid), desired=VALUES(desired), "
                            + "sent=IF(sent IS NULL, NULL, '')")) {
                        stmt.setString(1, router);
                        stmt.setLong(2, revision);
                        stmt.setString(3, owner);
                        stmt.setString(4, desired);
                        stmt.executeUpdate();
                    }
                }
                long attempt = Math.addExact(current.attempt, 1L);
                try (PreparedStatement stmt = db.prepareStatement("UPDATE RouterPluginRevisionVO "
                        + "SET delivery='Waiting', attempt=?, removals=? WHERE routerUuid=?")) {
                    stmt.setLong(1, attempt);
                    stmt.setString(2, previous.size() == 0 ? null : previous.toString());
                    stmt.setString(3, router);
                    require(stmt.executeUpdate() == 1, "Cannot start router delivery");
                }
                db.commit();
                return new Snapshot(new Receipt(router, owner, revision, attempt, wanted, members, inactive, desired), cuts, trust);
            } catch (SQLException | RuntimeException failure) {
                db.rollback();
                throw failure;
            }
        } finally {
            lock.unlock();
        }
    }

    private static boolean matches(Map<String, Target> latest, Map<String, Target> prior) {
        return latest.keySet().equals(prior.keySet()) && latest.entrySet().stream().allMatch(e ->
                e.getValue().sha.equals(prior.get(e.getKey()).sha)
                        && e.getValue().descriptor.equals(prior.get(e.getKey()).descriptor));
    }

    /**
     * The revision for the set actually sent this attempt. The first set sent at a revision is recorded with it; a
     * different set (a plugin kept at its installed version on one attempt and updated on the next) takes the next
     * revision, so the router never sees one revision with two sets. A router that already holds a higher revision than
     * the platform gets the next one after its own. The record is NULL on a router that was never offered a set, and
     * empty on one that was, until the first offer of its present revision.
     *
     * @param above the revision the router reported when it refused the set for its number, else 0
     */
    public long revisionFor(Receipt receipt, Map<String, String> sent, long above) throws SQLException {
        String json = new Gson().toJson(new TreeMap<>(sent));
        try (Connection db = dbf.getDataSource().getConnection()) {
            db.setAutoCommit(false);
            try {
                long revision;
                String recorded;
                try (PreparedStatement stmt = db.prepareStatement("SELECT revision, attempt, ownerUuid, sent FROM "
                        + "RouterPluginRevisionVO WHERE routerUuid=? FOR UPDATE")) {
                    stmt.setString(1, receipt.router);
                    try (ResultSet row = stmt.executeQuery()) {
                        require(row.next() && row.getLong("revision") == receipt.revision
                                && row.getLong("attempt") == receipt.attempt
                                && receipt.owner.equals(row.getString("ownerUuid")), "Superseded router plugin delivery");
                        revision = row.getLong("revision");
                        recorded = row.getString("sent");
                    }
                }
                if (!json.equals(recorded) || revision <= above) {
                    if (recorded != null && !recorded.isEmpty()) {
                        revision = Math.addExact(Math.max(revision, above), 1L);
                    }
                    try (PreparedStatement stmt = db.prepareStatement(
                            "UPDATE RouterPluginRevisionVO SET revision=?, sent=? WHERE routerUuid=?")) {
                        stmt.setLong(1, revision);
                        stmt.setString(2, json);
                        stmt.setString(3, receipt.router);
                        stmt.executeUpdate();
                    }
                }
                db.commit();
                receipt.revision = revision;
                return revision;
            } catch (SQLException | RuntimeException failure) {
                db.rollback();
                throw failure;
            }
        }
    }

    /**
     * The next fill-in generation of a router. It comes from the router's row, so a set through either management node
     * is newer than every earlier one, and from the clock, so it is never below a generation a router already holds.
     */
    public long nextFillInGeneration(String router) throws SQLException {
        try (Connection db = dbf.getDataSource().getConnection();
             PreparedStatement stmt = db.prepareStatement("UPDATE RouterPluginRevisionVO SET fillInGeneration="
                     + "LAST_INSERT_ID(GREATEST(fillInGeneration+1, ?)) WHERE routerUuid=?")) {
            stmt.setLong(1, System.currentTimeMillis() * 1000);
            stmt.setString(2, router);
            require(stmt.executeUpdate() == 1, "The router has no plugin set yet");
            try (PreparedStatement last = db.prepareStatement("SELECT LAST_INSERT_ID()"); ResultSet row = last.executeQuery()) {
                require(row.next(), "No fill-in generation");
                return row.getLong(1);
            }
        }
    }

    /**
     * What a router said of a plugin's fill-in set at its last status, or null unless it named the set with this digest
     * and nobody has sent a set to the router since: every send through any management node takes the next generation.
     * With fillInRefusal the router would refuse the set again, without it the set is in effect.
     */
    public Map<String, String> reportedFillIns(String router, String id, String digest) throws SQLException {
        Map<String, String> state = runtime.getOrDefault(router, Collections.emptyMap()).get(id);
        if (state == null || !digest.equals(state.get("fillInDigest")) || !owners.isManagedByUs(router)) {
            return null;
        }
        try (Connection db = dbf.getDataSource().getConnection();
             PreparedStatement stmt = db.prepareStatement("SELECT fillInGeneration FROM RouterPluginRevisionVO WHERE routerUuid=?")) {
            stmt.setString(1, router);
            try (ResultSet row = stmt.executeQuery()) {
                return row.next() && row.getString(1).equals(state.get("fillInGeneration")) ? state : null;
            }
        }
    }

    public boolean canReuse(String router, Receipt receipt) throws SQLException {
        if (!router.equals(receipt.router) || !current(receipt)) {
            return false;
        }
        return receipt.inactive.equals(inactiveInRound(receipt)) && current(receipt);
    }

    public boolean current(Receipt receipt) throws SQLException {
        if (!owns(receipt.router, receipt.owner)) {
            return false;
        }
        try (Connection db = dbf.getDataSource().getConnection()) {
            State latest = state(db, receipt.router, false);
            if (latest.unbound || latest.revision != receipt.revision || latest.attempt != receipt.attempt
                    || !receipt.desired.equals(latest.desired) || !receipt.owner.equals(latest.owner)
                    || !matches(readTargets(db, receipt.router, false), receipt.targets)) {
                return false;
            }
        }
        if (!receipt.desired.equals(desired(receipt.targets))) {
            return false;
        }
        receipt.targets.keySet().stream().filter(receipt::active).forEach(id -> verifyLicense(id, receipt.targets.get(id)));
        return owns(receipt.router, receipt.owner) && receipt.members.equals(membership());
    }
}
