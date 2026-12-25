package org.zstack.header.volume.encryption;

import org.zstack.header.message.MessageReply;
import java.util.HashMap;
import java.util.Map;

public class ConvertVolumeEncryptionOnHostReply extends MessageReply {
    private String hostUuid;
    private VolumeKeyRollbackInfo rollbackInfo;
    private Map<String, String> paths = new HashMap<>();
    private Map<String, Long> sizes = new HashMap<>();

    public Map<String, String> getPaths() {
        return paths;
    }

    public Map<String, Long> getSizes() {
        return sizes;
    }

    public String getHostUuid() {
        return hostUuid;
    }

    public void setHostUuid(String hostUuid) {
        this.hostUuid = hostUuid;
    }

    public VolumeKeyRollbackInfo getRollbackInfo() {
        return rollbackInfo;
    }

    public void setRollbackInfo(VolumeKeyRollbackInfo rollbackInfo) {
        this.rollbackInfo = rollbackInfo;
    }
}
