package org.zstack.storage.snapshot.group;

import org.zstack.core.db.Q;
import org.zstack.core.db.SQL;
import org.zstack.header.storage.snapshot.VolumeSnapshotStatus;
import org.zstack.header.storage.snapshot.group.VolumeSnapshotGroupAvailability;
import org.zstack.header.storage.snapshot.group.VolumeSnapshotGroupRefVO;
import org.zstack.header.storage.snapshot.group.VolumeSnapshotGroupRefVO_;
import org.zstack.header.storage.snapshot.group.VolumeSnapshotGroupVO;
import org.zstack.header.storage.snapshot.group.VolumeSnapshotGroupVO_;
import org.zstack.header.vo.ResourceVO;
import org.zstack.header.tag.SystemTagVO;
import org.zstack.header.tag.SystemTagVO_;
import org.zstack.header.vm.additions.VmHostBackupFileVO;
import org.zstack.header.vm.additions.VmHostBackupFileVO_;
import org.zstack.header.vm.additions.VmHostFileType;
import org.zstack.header.volume.Volume;
import org.zstack.header.volume.VolumeType;
import org.zstack.header.volume.VolumeVO;
import org.zstack.header.volume.VolumeVO_;
import org.zstack.storage.snapshot.VolumeSnapshotGroupSystemTags;

import javax.persistence.Tuple;
import java.util.*;
import java.util.stream.Collectors;

import static org.zstack.core.Platform.i18n;

/**
 * Created by MaJin on 2019/7/12.
 */
public class VolumeSnapshotGroupChecker {
    public static List<String> getSecurityProtectedGroupUuids(Collection<String> groupUuids) {
        if (groupUuids.isEmpty()) {
            return Collections.emptyList();
        }

        Set<String> protectedGroups = new HashSet<>(getHostStateProtectedGroupUuids(groupUuids));
        protectedGroups.addAll(Q.New(VolumeSnapshotGroupRefVO.class)
                .select(VolumeSnapshotGroupRefVO_.volumeSnapshotGroupUuid)
                .in(VolumeSnapshotGroupRefVO_.volumeSnapshotGroupUuid, groupUuids)
                .eq(VolumeSnapshotGroupRefVO_.volumeType, VolumeType.Memory.toString())
                .listValues());
        return protectedGroups.stream().sorted().collect(Collectors.toList());
    }

    public static List<String> getHostStateProtectedGroupUuids(Collection<String> groupUuids) {
        if (groupUuids.isEmpty()) {
            return Collections.emptyList();
        }

        Set<String> protectedGroups = new HashSet<>(Q.New(VmHostBackupFileVO.class)
                .select(VmHostBackupFileVO_.resourceUuid)
                .in(VmHostBackupFileVO_.resourceUuid, groupUuids)
                .in(VmHostBackupFileVO_.type, Arrays.asList(VmHostFileType.TpmState, VmHostFileType.NvRam))
                .listValues());
        protectedGroups.addAll(Q.New(SystemTagVO.class)
                .select(SystemTagVO_.resourceUuid)
                .in(SystemTagVO_.resourceUuid, groupUuids)
                .eq(SystemTagVO_.tag, VolumeSnapshotGroupSystemTags.WITH_TPM.getTagFormat())
                .listValues());
        return protectedGroups.stream().sorted().collect(Collectors.toList());
    }

    public static boolean isAvailable(String uuid) {
        return getAvailability(uuid).isAvailable();
    }

    public static List<VolumeSnapshotGroupAvailability> getAvailability(List<String> uuids) {
        List<VolumeSnapshotGroupAvailability> results = new ArrayList<>();
        List<VolumeSnapshotGroupVO> groups = Q.New(VolumeSnapshotGroupVO.class)
                .in(VolumeSnapshotGroupVO_.uuid, uuids)
                .list();

        Map<String, String> groupVmRef = groups.stream().collect(Collectors.toMap(ResourceVO::getUuid, VolumeSnapshotGroupVO::getVmInstanceUuid));
        Map<String, Map<String, String>> vmAttachedVols = Q.New(VolumeVO.class)
                .in(VolumeVO_.vmInstanceUuid, groupVmRef.values().stream().distinct().collect(Collectors.toList()))
                .select(VolumeVO_.vmInstanceUuid, VolumeVO_.uuid, VolumeVO_.name).listTuple().stream()
                .collect(Collectors.groupingBy(t -> t.get(0, String.class),
                        Collectors.toMap(it -> ((Tuple) it).get(1, String.class), it -> ((Tuple) it).get(2, String.class))));

        Map<String, Map<String, String>> vmAttachedVolsWithoutMemoryVolume = Q.New(VolumeVO.class)
                .notEq(VolumeVO_.type, VolumeType.Memory)
                .in(VolumeVO_.vmInstanceUuid, groupVmRef.values().stream().distinct().collect(Collectors.toList()))
                .select(VolumeVO_.vmInstanceUuid, VolumeVO_.uuid, VolumeVO_.name).listTuple().stream()
                .collect(Collectors.groupingBy(t -> t.get(0, String.class),
                        Collectors.toMap(it -> ((Tuple) it).get(1, String.class), it -> ((Tuple) it).get(2, String.class))));

        Set<String> deletingSnapshotUuids = getDeletingSnapshotUuids(groupVmRef.keySet());
        for (VolumeSnapshotGroupVO group : groups) {
            if (!hasMemorySnapshot(group)) {
                results.add(getAvailability(group, vmAttachedVolsWithoutMemoryVolume.get(group.getVmInstanceUuid()), deletingSnapshotUuids));
                continue;
            }

            results.add(getAvailability(group, vmAttachedVols.get(group.getVmInstanceUuid()), deletingSnapshotUuids));
        }

        return results;
    }

    public static VolumeSnapshotGroupAvailability getAvailability(String uuid) {
        VolumeSnapshotGroupVO group = Q.New(VolumeSnapshotGroupVO.class).eq(VolumeSnapshotGroupVO_.uuid, uuid).find();
        return getAvailability(group);
    }

    private static boolean hasMemorySnapshot(VolumeSnapshotGroupVO group) {
        return group.getVolumeSnapshotRefs()
                .stream()
                .anyMatch(ref -> VolumeType.Memory.toString().equals(ref.getVolumeType()));
    }

    public static VolumeSnapshotGroupAvailability getAvailability(VolumeSnapshotGroupVO group) {
        List<Tuple> attachedVolUuids;
        if (hasMemorySnapshot(group)) {
            attachedVolUuids = Q.New(VolumeVO.class).select(VolumeVO_.uuid, VolumeVO_.name)
                    .eq(VolumeVO_.vmInstanceUuid, group.getVmInstanceUuid())
                    .listTuple();
        } else {
            attachedVolUuids = Q.New(VolumeVO.class).select(VolumeVO_.uuid, VolumeVO_.name)
                    .eq(VolumeVO_.vmInstanceUuid, group.getVmInstanceUuid()).notEq(VolumeVO_.type, VolumeType.Memory)
                    .listTuple();
        }
        return getAvailability(group, attachedVolUuids.stream().collect(
                Collectors.toMap(it -> it.get(0, String.class), it -> it.get(1, String.class))),
                getDeletingSnapshotUuids(Collections.singletonList(group.getUuid())));
    }

    private static Set<String> getDeletingSnapshotUuids(Collection<String> groupUuids) {
        if (groupUuids.isEmpty()) {
            return Collections.emptySet();
        }

        return new HashSet<>(SQL.New("select sp.uuid from VolumeSnapshotVO sp, VolumeSnapshotGroupRefVO ref" +
                " where sp.uuid = ref.volumeSnapshotUuid and ref.volumeSnapshotGroupUuid in (:uuids) and sp.status = :status", String.class)
                .param("uuids", groupUuids).param("status", VolumeSnapshotStatus.Deleting).list());
    }

    private static VolumeSnapshotGroupAvailability getAvailability(VolumeSnapshotGroupVO group, Map<String, String> attachedVolUuidName,
                                                                   Set<String> deletingSnapshotUuids) {
        List<String> reason = new ArrayList<>();
        List<String> deletedSnapshotInfos = new ArrayList<>();
        List<String> deletingSnapshotInfos = new ArrayList<>();
        List<String> detachedVolInfos = new ArrayList<>();

        Set<String> attachedUuids = new HashSet<>(attachedVolUuidName.keySet());
        Map<String, String> newAttachedVol = new HashMap<>(attachedVolUuidName);
        for (VolumeSnapshotGroupRefVO ref : group.getVolumeSnapshotRefs()) {
            if (ref.isSnapshotDeleted()) {
                deletedSnapshotInfos.add(String.format("[uuid:%s, name:%s]", ref.getVolumeSnapshotUuid(), ref.getVolumeSnapshotName()));
            } else if (deletingSnapshotUuids.contains(ref.getVolumeSnapshotUuid())) {
                deletingSnapshotInfos.add(String.format("[uuid:%s, name:%s]", ref.getVolumeSnapshotUuid(), ref.getVolumeSnapshotName()));
            } else if (!attachedUuids.contains(ref.getVolumeUuid())) {
                detachedVolInfos.add(String.format("[uuid:%s, name:%s]", ref.getVolumeUuid(), ref.getVolumeName()));
            }

            newAttachedVol.remove(ref.getVolumeUuid());
        }

        if (!deletedSnapshotInfos.isEmpty()) {
            reason.add(i18n("snapshot(s) %s in the group has been deleted, can only revert one by one.", String.join(", ", deletedSnapshotInfos)));
        }

        if (!deletingSnapshotInfos.isEmpty()) {
            reason.add(i18n("the deletion of snapshot(s) %s in the group is not finished, can only revert the others one by one. " +
                    "Please delete it again.", String.join(", ", deletingSnapshotInfos)));
        }

        if (!detachedVolInfos.isEmpty()) {
            reason.add(i18n("volume(s) %s is no longer attached, can only revert one by one. " +
                    "If you need to group revert, please re-attach it.", String.join(", ", detachedVolInfos)));
        }

        if (!newAttachedVol.isEmpty()) {
            String volInfos = String.join(", ", newAttachedVol.entrySet().stream().map(e ->
                    String.format("[uuid:%s, name:%s]", e.getKey(), e.getValue()))
                    .collect(Collectors.toList()));
            reason.add(i18n("new volume(s) %s attached after snapshot point, can only revert one by one. " +
                    "If you need to group revert, please detach it.", volInfos));
        }
        return new VolumeSnapshotGroupAvailability(group.getUuid(), String.join("\n", reason));
    }
}
