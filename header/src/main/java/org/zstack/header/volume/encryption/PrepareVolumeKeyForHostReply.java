package org.zstack.header.volume.encryption;

import org.zstack.header.message.MessageReply;

import java.util.HashMap;
import java.util.Map;

public class PrepareVolumeKeyForHostReply extends MessageReply {
    private Map<String, Object> addons = new HashMap<>();
    private VolumeKeyRollbackInfo rollbackInfo;

    public Map<String, Object> getAddons() {
        return addons;
    }

    public void setAddons(Map<String, Object> addons) {
        this.addons = addons;
    }

    public VolumeKeyRollbackInfo getRollbackInfo() {
        return rollbackInfo;
    }

    public void setRollbackInfo(VolumeKeyRollbackInfo rollbackInfo) {
        this.rollbackInfo = rollbackInfo;
    }
}
