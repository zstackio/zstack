package org.zstack.header.volume.encryption;

import org.zstack.header.message.NeedReplyMessage;
import org.zstack.header.storage.primary.VolumeEncryptionOnPrimaryStorageMsg;
import org.zstack.header.storage.snapshot.VolumeSnapshotInventory;
import org.zstack.header.volume.VolumeEncryptionState;

import java.util.ArrayList;
import java.util.List;

public class ConvertVolumeEncryptionOnHostMsg extends NeedReplyMessage {
    private String primaryStorageUuid;
    private String volumeUuid;
    private LuksVolumeTarget target;
    private String taskId;
    private String runUuid;
    private transient volatile boolean canceled;
    private String sourceKeyType;
    private String sourceKeyUuid;
    private VolumeEncryptionState targetEncryptionState;
    private List<Layer> layers = new ArrayList<>();
    private String hostUuid;
    private String agentPath;
    private String vgUuid;

    public static class Layer {
        public String resourceUuid;
        public String parentUuid;
        public String source;
        public String target;
    }

    public static ConvertVolumeEncryptionOnHostMsg forSnapshots(VolumeEncryptionOnPrimaryStorageMsg msg) {
        ConvertVolumeEncryptionOnHostMsg convert = new ConvertVolumeEncryptionOnHostMsg();
        convert.setPrimaryStorageUuid(msg.getPrimaryStorageUuid());
        convert.setVolumeUuid(msg.getVolumeUuid());
        convert.setTaskId(msg.getTaskId());
        convert.setRunUuid(msg.getRunUuid());
        convert.setSourceKeyType(msg.getSourceKeyType());
        convert.setSourceKeyUuid(msg.getSourceKeyUuid());
        convert.setTargetEncryptionState(msg.getTargetEncryptionState());
        convert.setTimeout(msg.getTimeout());
        for (VolumeSnapshotInventory snapshot : msg.getSnapshots()) {
            convert.addLayer(snapshot.getUuid(), snapshot.getParentUuid(), snapshot.getPrimaryStorageInstallPath());
        }
        return convert;
    }

    private void addLayer(String uuid, String parentUuid, String source) {
        String target = source == null ? null : source.substring(0, source.lastIndexOf('/') + 1) + uuid + "." + (runUuid == null ? getId() : runUuid) +
                (source.endsWith(".qcow2") ? ".qcow2" : "");
        Layer layer = new Layer();
        layer.resourceUuid = uuid;
        layer.parentUuid = parentUuid;
        layer.source = source;
        layer.target = target;
        layers.add(layer);
    }

    public void addVolume(String source) {
        addLayer(volumeUuid, null, source);
    }

    public void addTranslatedVolume(String source, String target) {
        Layer layer = new Layer();
        layer.resourceUuid = volumeUuid;
        layer.source = source;
        layer.target = target;
        layers.add(layer);
    }

    public LuksVolumeTarget getTarget() {
        return target;
    }

    public void setTarget(LuksVolumeTarget target) {
        this.target = target;
    }

    public List<Layer> getLayers() {
        return layers;
    }

    public String getPrimaryStorageUuid() {
        return primaryStorageUuid;
    }

    public void setPrimaryStorageUuid(String primaryStorageUuid) {
        this.primaryStorageUuid = primaryStorageUuid;
    }

    public String getVolumeUuid() {
        return volumeUuid;
    }

    public void setVolumeUuid(String volumeUuid) {
        this.volumeUuid = volumeUuid;
    }

    public void cancel() {
        canceled = true;
    }

    public boolean isCanceled() {
        return canceled;
    }

    public String getRunUuid() {
        return runUuid;
    }

    public void setRunUuid(String runUuid) {
        this.runUuid = runUuid;
    }

    public String getTaskId() {
        return taskId;
    }

    public void setTaskId(String taskId) {
        this.taskId = taskId;
    }

    public String getSourceKeyType() {
        return sourceKeyType;
    }

    public void setSourceKeyType(String sourceKeyType) {
        this.sourceKeyType = sourceKeyType;
    }

    public String getSourceKeyUuid() {
        return sourceKeyUuid;
    }

    public void setSourceKeyUuid(String sourceKeyUuid) {
        this.sourceKeyUuid = sourceKeyUuid;
    }

    public VolumeEncryptionState getTargetEncryptionState() {
        return targetEncryptionState;
    }

    public void setTargetEncryptionState(VolumeEncryptionState targetEncryptionState) {
        this.targetEncryptionState = targetEncryptionState;
    }

    public String getHostUuid() {
        return hostUuid;
    }

    public void setHostUuid(String hostUuid) {
        this.hostUuid = hostUuid;
    }

    public String getAgentPath() {
        return agentPath;
    }

    public void setAgentPath(String agentPath) {
        this.agentPath = agentPath;
    }

    public String getVgUuid() {
        return vgUuid;
    }

    public void setVgUuid(String vgUuid) {
        this.vgUuid = vgUuid;
    }
}
