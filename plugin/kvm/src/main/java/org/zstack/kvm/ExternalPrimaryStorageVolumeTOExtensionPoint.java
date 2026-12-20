package org.zstack.kvm;

import org.zstack.header.plugin.sdk.PluginSdk;
import org.zstack.header.volume.VolumeInventory;

/** Converts only volumes on an external primary storage owned by this plugin. */
@PluginSdk(since = "1.6")
public interface ExternalPrimaryStorageVolumeTOExtensionPoint {
    String getIdentity();

    /** Must use local data only; true claims the volume and skips native TO converters. */
    boolean handles(String hostUuid, VolumeInventory volume);

    /**
     * Called only for external storage owned by this plugin. Return a platform transport type.
     * An agent command can be serialized after the plugin has been unloaded.
     */
    VolumeTO convert(String hostUuid, VolumeInventory volume, VolumeTO to);
}
