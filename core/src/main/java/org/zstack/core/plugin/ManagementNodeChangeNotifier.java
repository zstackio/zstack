package org.zstack.core.plugin;

import org.zstack.header.managementnode.ManagementNodeChangeListener;
import org.zstack.header.managementnode.ManagementNodeInventory;
import org.zstack.header.plugin.contract.ManagementNodeChangeHook;

/** Use the reconciled ring, including peer changes for which no bus event arrived. */
public class ManagementNodeChangeNotifier extends FeaturePluginNotifier<ManagementNodeChangeHook>
        implements ManagementNodeChangeListener {
    public ManagementNodeChangeNotifier() {
        super(ManagementNodeChangeHook.class);
    }

    @Override
    public void nodeJoin(ManagementNodeInventory inv) {
        String uuid = inv.getUuid();
        notifyHooks("nodeJoin", hook -> hook.nodeJoin(uuid));
    }

    @Override
    public void nodeLeft(ManagementNodeInventory inv) {
        String uuid = inv.getUuid();
        notifyHooks("nodeLeft", hook -> hook.nodeLeft(uuid));
    }

    // The local lifecycle is already covered by the loader's start, ready and stop calls.
    @Override
    public void iJoin(ManagementNodeInventory inv) {
    }

    @Override
    public void iAmDead(ManagementNodeInventory inv) {
    }
}
