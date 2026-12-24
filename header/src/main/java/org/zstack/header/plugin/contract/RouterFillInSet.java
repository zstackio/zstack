package org.zstack.header.plugin.contract;

import org.zstack.header.plugin.sdk.PluginSdk;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.regex.Pattern;

/**
 * A feature plugin's complete fill-in set for one cloud router (see RouterFillIns). The builders refuse what the
 * router could never take; the router checks the rest. haproxy entries are keyed by listener uuid or * for every
 * listener; a server suffix by backend IP and port (since 1.9), backend IP or * for every server line. Firewall chains
 * are named ZSP followed by the first 8 hex digits of sha256(plugin id); jumps go into them at the observe or policy
 * position.
 */
@PluginSdk(since = "1.7")
public final class RouterFillInSet {
    private static final int MAX_LINE = 512;
    private static final int MAX_LINES = 256;
    private static final int MAX_DNS_LINES = 2000;
    private static final Pattern LISTENER = Pattern.compile("\\*|[0-9a-f]{32}");
    private static final Pattern FILE = Pattern.compile("[A-Za-z0-9][A-Za-z0-9._-]{0,63}");

    public static final class Haproxy {
        private final List<String> global = new ArrayList<>();
        private final List<String> defaults = new ArrayList<>();
        private final List<String> frontend = new ArrayList<>();
        private final List<String> backends = new ArrayList<>();
        private final Map<String, String> server = new TreeMap<>();

        public List<String> getGlobal() {
            return Collections.unmodifiableList(global);
        }

        public List<String> getDefaults() {
            return Collections.unmodifiableList(defaults);
        }

        public List<String> getFrontend() {
            return Collections.unmodifiableList(frontend);
        }

        public List<String> getBackends() {
            return Collections.unmodifiableList(backends);
        }

        public Map<String, String> getServer() {
            return Collections.unmodifiableMap(server);
        }
    }

    public static final class FirewallJump {
        public final String position;
        public final String direction;
        public final String nic;
        public final String chain;
        public final String family;

        FirewallJump(String position, String direction, String nic, String chain, String family) {
            this.position = position;
            this.direction = direction;
            this.nic = nic;
            this.chain = chain;
            this.family = family;
        }
    }

    private final Map<String, Haproxy> haproxy = new TreeMap<>();
    private final Map<String, List<String>> chains = new TreeMap<>();
    private final Map<String, List<String>> chains6 = new TreeMap<>();
    private final List<FirewallJump> jumps = new ArrayList<>();
    private final List<String> dnsmasq = new ArrayList<>();
    private final Map<String, byte[]> files = new TreeMap<>();

    private static String line(String line) {
        if (line == null || line.isEmpty() || line.length() > MAX_LINE) {
            throw new IllegalArgumentException("a fill-in line has 1 to " + MAX_LINE + " characters");
        }
        for (char c : line.toCharArray()) {
            if (c < 0x20 || c > 0x7e) {
                throw new IllegalArgumentException("a fill-in line is one line of printable ASCII");
            }
        }
        return line;
    }

    private static void add(List<String> to, String... lines) {
        add(MAX_LINES, to, lines);
    }

    private static void add(int most, List<String> to, String... lines) {
        if (to.size() + lines.length > most) {
            throw new IllegalArgumentException("more than " + most + " lines in one place");
        }
        for (String l : lines) {
            to.add(line(l));
        }
    }

    private Haproxy listener(String key) {
        if (key == null || !LISTENER.matcher(key).matches()) {
            throw new IllegalArgumentException("a haproxy fill-in is keyed by a listener uuid or *");
        }
        return haproxy.computeIfAbsent(key, k -> new Haproxy());
    }

    public RouterFillInSet haproxyGlobal(String listener, String... lines) {
        add(listener(listener).global, lines);
        return this;
    }

    public RouterFillInSet haproxyDefaults(String listener, String... lines) {
        add(listener(listener).defaults, lines);
        return this;
    }

    public RouterFillInSet haproxyFrontend(String listener, String... lines) {
        add(listener(listener).frontend, lines);
        return this;
    }

    /** Whole backend sections; the first line of each is backend zsp-&lt;id8&gt;-&lt;name&gt;. */
    public RouterFillInSet haproxyBackend(String listener, String... lines) {
        add(listener(listener).backends, lines);
        return this;
    }

    /**
     * Tokens added to every server line of the listener matching target: a backend IP and port such as 192.0.2.10:443 or
     * [2001:db8::10]:443 (since 1.9), a backend IP, or *. The first of these that is set for a server counts alone.
     */
    public RouterFillInSet haproxyServer(String listener, String target, String suffix) {
        if (target == null || target.isEmpty()) {
            throw new IllegalArgumentException("a server suffix is keyed by a backend IP and port, a backend IP or *");
        }
        listener(listener).server.put(target, line(suffix));
        return this;
    }

    public RouterFillInSet firewallChain(String chain, String... rules) {
        add(chains.computeIfAbsent(chain, k -> new ArrayList<>()), rules);
        return this;
    }

    public RouterFillInSet firewallChain6(String chain, String... rules) {
        add(chains6.computeIfAbsent(chain, k -> new ArrayList<>()), rules);
        return this;
    }

    /**
     * @param position observe (first rule, it cannot change a verdict) or policy (before the default action)
     * @param direction in, out or local
     * @param nic a NIC MAC address or *; never the management NIC
     * @param family ipv4 or ipv6
     */
    public RouterFillInSet firewallJump(String position, String direction, String nic, String chain, String family) {
        if (!"observe".equals(position) && !"policy".equals(position)
                || !"in".equals(direction) && !"out".equals(direction) && !"local".equals(direction)
                || !"ipv4".equals(family) && !"ipv6".equals(family) || nic == null || chain == null) {
            throw new IllegalArgumentException("invalid firewall jump");
        }
        jumps.add(new FirewallJump(position, direction, nic, chain, family));
        return this;
    }

    public RouterFillInSet dnsmasq(String... lines) {
        add(MAX_DNS_LINES, dnsmasq, lines);
        return this;
    }

    /** The router's ceilings of a plugin's files: their count, the size of each and their total size. */
    public static final int MAX_FILES = 128;
    public static final int MAX_FILE = 64 * 1024;
    public static final int MAX_FILE_BYTES = 4 * 1024 * 1024;

    /**
     * A file the lines refer to as @file:&lt;name&gt;: at most 128 of up to 64 KiB, 4 MiB in total. The router also keeps
     * the files of all plugins within 16 MiB and refuses the set that would pass it.
     */
    public RouterFillInSet file(String name, byte[] content) {
        if (name == null || !FILE.matcher(name).matches() || content == null || content.length > MAX_FILE
                || files.size() >= MAX_FILES && !files.containsKey(name)) {
            throw new IllegalArgumentException("invalid plugin file");
        }
        long total = content.length;
        for (Map.Entry<String, byte[]> e : files.entrySet()) {
            if (!e.getKey().equals(name)) {
                total += e.getValue().length;
            }
        }
        if (total > MAX_FILE_BYTES) {
            throw new IllegalArgumentException("plugin files over 4 MiB");
        }
        files.put(name, content.clone());
        return this;
    }

    public boolean isEmpty() {
        return haproxy.isEmpty() && chains.isEmpty() && chains6.isEmpty() && jumps.isEmpty() && dnsmasq.isEmpty();
    }

    public Map<String, Haproxy> getHaproxy() {
        return Collections.unmodifiableMap(haproxy);
    }

    public Map<String, List<String>> getFirewallChains() {
        return Collections.unmodifiableMap(chains);
    }

    public Map<String, List<String>> getFirewallChains6() {
        return Collections.unmodifiableMap(chains6);
    }

    public List<FirewallJump> getFirewallJumps() {
        return Collections.unmodifiableList(jumps);
    }

    public List<String> getDnsmasq() {
        return Collections.unmodifiableList(dnsmasq);
    }

    public Map<String, byte[]> getFiles() {
        return Collections.unmodifiableMap(files);
    }
}
