package org.zstack.network.service.virtualrouter;

import org.zstack.core.plugin.RouterPluginSnapshot;

import java.io.IOException;
import java.sql.SQLException;
import java.util.Collection;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;
import java.util.function.Function;

/** The trusted directory returns the same binding until it is revoked or rotated. */
class RouterPluginDeployment {
    interface Sender {
        /** Delivers the set and returns what the router reports of each plugin. */
        Map<String, Map<String, String>> reconcile(String routerUuid, RouterPluginChannel.RouterSet set, boolean lifecycle) throws IOException;

        Map<String, Map<String, String>> status(String routerUuid) throws IOException;
    }

    static RouterPluginChannel.RouterSet routerSet(RouterPluginSnapshot snapshots, RouterPluginSnapshot.Snapshot snapshot) {
        return new RouterPluginChannel.RouterSet() {
            @Override
            public long revisionFor(Map<String, String> desired, long above) {
                try {
                    return snapshots.revisionFor(snapshot.receipt, desired, above);
                } catch (SQLException e) {
                    throw new IllegalStateException("Router plugin revision unavailable", e);
                }
            }

            @Override
            public java.util.Set<String> ids() {
                return snapshot.ids();
            }

            @Override
            public byte[] cut(String id, String architecture) throws IOException {
                return snapshot.cut(id, architecture);
            }

            @Override
            public Map<String, String> unsupported(String os, String architecture, int minor) {
                return snapshot.unsupported(os, architecture, minor);
            }
        };
    }

    static final class Binding {
        private final Sender controller;
        private final RouterPluginChannel.Provider readers;
        private final AtomicReference<RouterPluginSnapshot.Receipt> acknowledged = new AtomicReference<>();
        private long deliveredAt;
        // the states of the plugins the last delivery left out: the router does not know why. Its own states name a package.
        private Map<String, Map<String, String>> refusals = Collections.emptyMap();
        // the attempt that a router refused whose system never takes plugins
        private RouterPluginSnapshot.Receipt refused;

        Binding(Sender controller, RouterPluginChannel.Provider readers) {
            this.controller = controller;
            this.readers = readers;
        }
    }

    private final RouterPluginSnapshot snapshots;
    private final Function<String, Binding> directory;
    private final Consumer<String> trust;
    // Routers whose create, start, reboot or reconnect has not delivered yet, because the operation lock was busy or a
    // node did not answer. The next delivery stands in for it: only a lifecycle delivery starts a failed program again.
    private final Set<String> lifecycleDue = ConcurrentHashMap.newKeySet();

    /** @param trust puts the publisher keys on a router before its set goes; best effort */
    RouterPluginDeployment(RouterPluginSnapshot snapshots, Function<String, Binding> directory, Consumer<String> trust) {
        this.snapshots = snapshots;
        this.directory = directory;
        this.trust = trust;
    }

    long nextFillInGeneration(String routerUuid) throws SQLException {
        return snapshots.nextFillInGeneration(routerUuid);
    }

    Map<String, String> reportedFillIns(String routerUuid, String pluginId, String digest) throws SQLException {
        return snapshots.reportedFillIns(routerUuid, pluginId, digest);
    }

    boolean takes(String routerUuid, String pluginId) {
        try {
            return snapshots.takes(routerUuid, pluginId);
        } catch (SQLException unavailable) {
            throw new IllegalStateException("Router plugin inventory unavailable", unavailable);
        }
    }

    Map<String, Map<String, Map<String, String>>> routerProblems() {
        return snapshots.routerProblems();
    }

    Map<String, List<Map<String, String>>> deployingRouters(
            Map<String, Map<String, Map<String, Map<String, String>>>> problemsByNode) {
        try {
            return snapshots.deployingRouters(problemsByNode);
        } catch (SQLException unavailable) {
            throw new IllegalStateException("Router plugin inventory unavailable", unavailable);
        }
    }

    List<Map<String, String>> notRunning(String pluginId, Collection<String> routerUuids,
            Map<String, Map<String, Map<String, Map<String, String>>>> problemsByNode) {
        try {
            return snapshots.notRunning(pluginId, routerUuids, problemsByNode);
        } catch (SQLException unavailable) {
            throw new IllegalStateException("Router plugin inventory unavailable", unavailable);
        }
    }

    void awaitOperation() {
        snapshots.awaitOperation();
    }

    boolean managedLocally(String router) {
        return snapshots.managedLocally(router);
    }

    RouterPluginChannel.Provider synchronize(String routerUuid) throws SQLException, IOException {
        return synchronize(routerUuid, false);
    }

    RouterPluginChannel.Provider poll(String routerUuid) throws SQLException, IOException {
        return synchronize(routerUuid, true);
    }

    private RouterPluginChannel.Provider synchronize(String routerUuid, boolean poll) throws SQLException, IOException {
        if (snapshots.idle(routerUuid)) {
            return null;
        }
        Binding binding = directory.apply(routerUuid);
        if (binding == null) {
            snapshots.unbound(routerUuid, () -> directory.apply(routerUuid) == null);
            return null;
        }
        final RouterPluginSnapshot.Receipt receipt;
        synchronized (binding) {
            if (!poll) {
                lifecycleDue.add(routerUuid); // not while a poll delivers, whose end takes the mark away
            }
            boolean lifecycle = lifecycleDue.contains(routerUuid);
            if (!lifecycle && binding.refused != null && snapshots.current(binding.refused)) {
                return null; // the same answer until the wanted set changes or the router starts or reconnects
            }
            binding.refused = null;
            // Never reuse an attempt without a positive acknowledgement. Force a fresh
            // transfer on lifecycle events and periodically after a lost guest runtime.
            RouterPluginSnapshot.Receipt cached = binding.acknowledged.get();
            boolean reuse = false;
            try {
                reuse = !lifecycle && cached != null
                        && System.nanoTime() - binding.deliveredAt < TimeUnit.MINUTES.toNanos(5)
                        && snapshots.canReuse(routerUuid, cached)
                        && binding == directory.apply(routerUuid) && binding.acknowledged.get() == cached;
            } finally {
                // A failed peer or license check must retire callbacks even when it throws.
                if (!reuse) {
                    binding.acknowledged.compareAndSet(cached, null);
                }
            }
            if (reuse) {
                receipt = cached;
                try {
                    Map<String, Map<String, String>> states = new TreeMap<>(binding.controller.status(routerUuid));
                    binding.refusals.forEach((id, left) -> RouterPluginChannel.Sender.leaveOut(states, id, left.get("reason")));
                    snapshots.recordRuntime(routerUuid, states);
                } catch (IOException | RuntimeException unavailable) {
                    // the next lifecycle event or poll delivers again
                }
            } else {
                // keys first: at create, start and reboot the agent may not have been redeployed
                trust.accept(routerUuid);
                RouterPluginSnapshot.Snapshot snapshot = snapshots.prepare(routerUuid);
                receipt = snapshot.receipt;
                try {
                    if (binding != directory.apply(routerUuid) || !snapshots.current(receipt)) {
                        throw new IllegalStateException("Router plugin binding expired before deployment");
                    }
                    Map<String, Map<String, String>> states = binding.controller.reconcile(routerUuid, routerSet(snapshots, snapshot), lifecycle);
                    binding.refusals = new TreeMap<>(states);
                    binding.refusals.values().removeIf(state -> state.containsKey("sha256"));
                    snapshots.recordRuntime(routerUuid, states);
                    // The sender can lose ownership or an active peer while waiting for the guest.
                    if (!snapshots.canReuse(routerUuid, receipt) || binding != directory.apply(routerUuid)) {
                        throw new IllegalStateException("Router plugin binding expired during deployment");
                    }
                    if (!snapshots.finish(receipt, null)) {
                        throw new IllegalStateException("Superseded router plugin delivery");
                    }
                } catch (RuntimeException | IOException | SQLException failure) {
                    try {
                        if (snapshots.finish(receipt, failure) && failure instanceof RouterPluginSnapshot.Refused
                                && ((RouterPluginSnapshot.Refused) failure).permanent) {
                            binding.refused = receipt;
                            lifecycleDue.remove(routerUuid);
                        }
                    } catch (SQLException unavailable) {
                        failure.addSuppressed(unavailable);
                    }
                    throw failure;
                }
                binding.acknowledged.set(receipt);
                binding.deliveredAt = System.nanoTime();
                lifecycleDue.remove(routerUuid);
            }
        }
        // A callback may outlive an installation. Retain only the receipt, never package bytes.
        return new RouterPluginChannel.Provider() {
            @Override
            public RouterPluginChannel forInstalledPlugin(String router, String id) {
                if (!routerUuid.equals(router) || !receipt.active(id) || binding.acknowledged.get() != receipt) {
                    return null;
                }
                try {
                    if (binding == directory.apply(router) && snapshots.current(receipt)) {
                        RouterPluginChannel channel = binding.readers.forInstalledPlugin(router, id);
                        if (binding == directory.apply(router) && binding.acknowledged.get() == receipt) {
                            return channel;
                        }
                    }
                } catch (SQLException | RuntimeException unavailable) {
                    // A stale callback must never retire a newer receipt for the same revision.
                }
                binding.acknowledged.compareAndSet(receipt, null);
                return null;
            }

            @Override
            public boolean includes(String id) {
                return receipt.contains(id);
            }
        };
    }
}
