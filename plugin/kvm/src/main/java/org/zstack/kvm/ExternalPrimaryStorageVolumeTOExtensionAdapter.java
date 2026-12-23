package org.zstack.kvm;

import org.springframework.beans.factory.annotation.Autowired;
import org.zstack.core.plugin.FeaturePluginHookCalls;
import org.zstack.core.plugin.FeaturePluginRuntimeExtensionPoint;
import org.zstack.core.plugin.LoadedFeaturePlugin;
import org.zstack.core.thread.ThreadFacade;
import org.zstack.header.exception.CloudRuntimeException;
import org.zstack.header.resource.ResourceSourceConstant;
import org.zstack.header.resource.ResourceSourceRefVO;
import org.zstack.core.db.SQL;
import org.zstack.header.storage.addon.primary.ExternalPrimaryStorageVO;
import org.zstack.header.storage.addon.primary.ExternalPrimaryStorageVO_;
import org.zstack.header.storage.primary.PrimaryStorageConstant;
import org.zstack.header.storage.primary.PrimaryStorageVO;
import org.zstack.header.storage.primary.PrimaryStorageVO_;
import org.zstack.header.volume.VolumeInventory;

import java.util.*;
import java.util.concurrent.TimeUnit;
import java.util.stream.Collectors;

import static org.zstack.core.db.Q.New;

/** Routes a volume TO callback only to the plugin recorded as its external storage owner. */
public class ExternalPrimaryStorageVolumeTOExtensionAdapter implements FeaturePluginRuntimeExtensionPoint {
    static final long HOOK_BOUND_MILLIS = TimeUnit.SECONDS.toMillis(5);

    @Autowired
    private ThreadFacade thdf;
    private final FeaturePluginHookCalls calls = new FeaturePluginHookCalls("ExternalPrimaryStorageVolumeTOExtensionPoint", FeaturePluginHookCalls.CONCURRENT_CALLS);
    private final Map<String, List<Hook>> byPlugin = new TreeMap<>();
    private volatile List<Hook> hooks = Collections.emptyList();

    static class Hook {
        final LoadedFeaturePlugin plugin;
        final String identity;
        final ExternalPrimaryStorageVolumeTOExtensionPoint extension;
        final String key;

        Hook(LoadedFeaturePlugin plugin, String identity, ExternalPrimaryStorageVolumeTOExtensionPoint extension) {
            this.plugin = plugin;
            this.identity = identity;
            this.extension = extension;
            // Stable across package switches so a timed-out old call blocks the new version until it ends.
            this.key = plugin.getId().length() + ":" + plugin.getId() + ":" + identity;
        }
    }

    @Override
    public synchronized void featurePluginLoaded(LoadedFeaturePlugin plugin) {
        List<ExternalPrimaryStorageVolumeTOExtensionPoint> beans = plugin.getApplicationContext()
                .getBeansOfType(ExternalPrimaryStorageVolumeTOExtensionPoint.class).values().stream()
                .filter(ext -> ext.getClass().getClassLoader() == plugin.getClassLoader())
                .collect(Collectors.toList());
        if (!beans.isEmpty()) {
            plugin.requireContractMinor(6, ExternalPrimaryStorageVolumeTOExtensionPoint.class);
        }
        Set<String> identities = new HashSet<>();
        List<Hook> added = new ArrayList<>();
        for (ExternalPrimaryStorageVolumeTOExtensionPoint ext : beans) {
            String identity = ext.getIdentity();
            if (identity == null || identity.trim().isEmpty() || !identities.add(identity)) {
                throw new CloudRuntimeException("feature plugin has an empty or duplicate external storage volume converter identity");
            }
            if (hooks.stream().anyMatch(current -> current.identity.equals(identity)
                    && !current.plugin.getId().equals(plugin.getId()))) {
                throw new CloudRuntimeException("external storage volume converter identity is already registered: " + identity);
            }
            added.add(new Hook(plugin, identity, ext));
        }
        if (!added.isEmpty()) {
            byPlugin.put(plugin.getId(), added);
            rebuild();
        }
    }

    @Override
    public synchronized void featurePluginUnloading(LoadedFeaturePlugin plugin) {
        List<Hook> current = byPlugin.get(plugin.getId());
        if (current != null && current.get(0).plugin == plugin) {
            byPlugin.remove(plugin.getId());
            rebuild();
        }
    }

    private void rebuild() {
        List<Hook> all = new ArrayList<>();
        byPlugin.values().forEach(all::addAll);
        hooks = Collections.unmodifiableList(all);
    }

    static Hook findMatching(List<Hook> snapshot, String owner, String identity) {
        List<Hook> matching = snapshot.stream().filter(h -> h.plugin.getId().equals(owner)
                && h.identity.equals(identity)).collect(Collectors.toList());
        if (matching.size() > 1) {
            throw new CloudRuntimeException("external primary storage has multiple matching volume converters");
        }
        return matching.isEmpty() ? null : matching.get(0);
    }

    // KVMHost builds the root TO without its primary storage type.
    VolumeTO convertRootIfNeed(String hostUuid, VolumeInventory volume, VolumeTO to) {
        if (hooks.isEmpty() || volume == null || to == null) {
            return null;
        }
        String type = New(PrimaryStorageVO.class).eq(PrimaryStorageVO_.uuid, volume.getPrimaryStorageUuid())
                .select(PrimaryStorageVO_.type).findValue();
        return convertIfNeed(hostUuid, type, volume, to);
    }

    List<VolumeTO> convertVolumesIfNeed(String hostUuid, List<VolumeInventory> inventories, List<VolumeTO> volumes) {
        if (hooks.isEmpty() || volumes == null || inventories == null) {
            return volumes;
        }
        // Device ID sorting can change the order relative to the inventories.
        Map<String, VolumeInventory> byUuid = null;
        List<VolumeTO> result = volumes;
        for (int i = 0; i < volumes.size(); i++) {
            VolumeTO to = volumes.get(i);
            if (!PrimaryStorageConstant.EXTERNAL_PRIMARY_STORAGE_TYPE.equals(to.getPrimaryStorageType())) {
                continue;
            }
            if (byUuid == null) {
                byUuid = inventories.stream().collect(Collectors.toMap(VolumeInventory::getUuid, v -> v));
            }
            VolumeInventory volume = byUuid.get(to.getVolumeUuid());
            if (volume == null) {
                throw new CloudRuntimeException("missing inventory for external volume " + to.getVolumeUuid());
            }
            VolumeTO converted = convertIfNeed(hostUuid, to.getPrimaryStorageType(), volume, to);
            if (converted != null) {
                if (result == volumes) {
                    result = new ArrayList<>(volumes);
                }
                result.set(i, converted);
            }
        }
        return result;
    }

    /** @return null when no plugin owns/claims this external storage volume. */
    VolumeTO convertIfNeed(String hostUuid, String primaryStorageType, VolumeInventory volume, VolumeTO to) {
        if (!PrimaryStorageConstant.EXTERNAL_PRIMARY_STORAGE_TYPE.equals(primaryStorageType)) {
            return null;
        }
        List<Hook> snapshot = hooks;
        if (snapshot.isEmpty()) {
            return null;
        }

        ExternalPrimaryStorageVO ps = New(ExternalPrimaryStorageVO.class)
                .eq(ExternalPrimaryStorageVO_.uuid, volume.getPrimaryStorageUuid()).find();
        if (ps == null) {
            throw new CloudRuntimeException("external primary storage metadata is missing for volume " + volume.getUuid());
        }
        List<ResourceSourceRefVO> sources = SQL.New("select vo from ResourceSourceRefVO vo"
                        + " where vo.resourceUuid = :resourceUuid and vo.resourceType = :resourceType"
                        + " and vo.sourceType = :sourceType and vo.syncType = :syncType", ResourceSourceRefVO.class)
                .param("resourceUuid", ps.getUuid())
                .param("resourceType", ExternalPrimaryStorageVO.class.getSimpleName())
                .param("sourceType", ResourceSourceConstant.SOURCE_TYPE_FEATURE_PLUGIN)
                .param("syncType", ResourceSourceConstant.SYNC_TYPE_PLUGIN_INSTALL).list();
        if (sources.isEmpty()) {
            return null;
        }
        if (sources.size() != 1 || sources.get(0).getSourceName() == null) {
            throw new CloudRuntimeException("external primary storage ownership metadata is ambiguous");
        }
        String owner = sources.get(0).getSourceName();
        Hook hook = findMatching(snapshot, owner, ps.getIdentity());
        if (hook == null) {
            return null;
        }
        return calls.callOwned(thdf, hook.plugin, hook.key, "for volume[uuid:" + volume.getUuid() + "]",
                () -> hooks.contains(hook), HOOK_BOUND_MILLIS, () -> {
                    if (!hook.extension.handles(hostUuid, volume)) {
                        return null;
                    }
                    // The native converter checks startsWith(VolumeTO.CEPH), even without ://. Do not let its
                    // before-attach hook misclassify an external volume using the same URI prefix.
                    if (volume.getInstallPath() != null && volume.getInstallPath().startsWith(VolumeTO.CEPH)) {
                        throw new CloudRuntimeException("external RBD paths using the native Ceph URI require an explicit native discriminator");
                    }
                    VolumeTO converted = hook.extension.convert(hostUuid, volume, to);
                    if (converted == null) {
                        throw new CloudRuntimeException("external storage volume converter returned null");
                    }
                    // The command can outlive this call. Late serialization of a plugin type would
                    // put its retired class loader back into the platform serializer cache.
                    if (converted.getClass().getClassLoader() != VolumeTO.class.getClassLoader()) {
                        throw new CloudRuntimeException("external storage volume converter must return a platform transport type");
                    }
                    if (VolumeTO.CEPH.equals(converted.getDeviceType()) || VolumeTO.RBD.equals(converted.getDeviceType())) {
                        if (volume.getUuid() == null || !volume.getUuid().equals(converted.getVolumeUuid())) {
                            throw new CloudRuntimeException("external storage conversion changed the volume identity");
                        }
                        if (hostUuid == null || !KVMSystemTags.RBD_DISK_IDENTITY.hasTag(hostUuid)) {
                            throw new CloudRuntimeException("target host does not support exact RBD disk identification");
                        }
                        // An older agent must never interpret this as a native Ceph command.
                        converted.setDeviceType(VolumeTO.RBD);
                    }
                    // These identity/address fields live in BaseVirtualDeviceTO and are not copied by
                    // VolumeTO(VolumeTO); preserve the values supplied by KVMHost for every conversion path.
                    converted.setResourceUuid(to.getResourceUuid());
                    converted.setDeviceAddress(to.getDeviceAddress());
                    return converted;
                });
    }
}
