package org.zstack.storage.volume;

import static org.zstack.utils.clouderrorcode.CloudOperationsErrorCode.ORG_ZSTACK_CRYPTO_VOLUME_10054;

import org.zstack.core.db.Q;
import org.zstack.header.apimediator.ApiMessageInterceptionException;
import org.zstack.header.volume.VolumeProvisioningStrategy;
import org.zstack.header.volume.VolumeStatus;
import org.zstack.header.volume.VolumeVO;
import org.zstack.header.volume.VolumeVO_;
import org.zstack.tag.SystemTagCreator;

import java.util.Collection;

import static org.zstack.core.Platform.operr;
import static org.zstack.utils.CollectionDSL.e;
import static org.zstack.utils.CollectionDSL.map;

public class VolumeUtils {
    public static void rejectMigratingVolumes(Collection<String> volumeUuids) {
        if (volumeUuids.isEmpty()) {
            return;
        }
        String uuid = Q.New(VolumeVO.class).select(VolumeVO_.uuid)
                .in(VolumeVO_.uuid, volumeUuids).eq(VolumeVO_.status, VolumeStatus.Migrating).limit(1).findValue();
        if (uuid != null) {
            rejectMigratingVolume(uuid, VolumeStatus.Migrating);
        }
    }

    public static void rejectMigratingVolume(String uuid, VolumeStatus status) {
        if (status == VolumeStatus.Migrating) {
            throw new ApiMessageInterceptionException(operr(ORG_ZSTACK_CRYPTO_VOLUME_10054, "volume[uuid:%s] is Migrating", uuid));
        }
    }

    public static void SetVolumeProvisioningStrategy(String volumeUuid, VolumeProvisioningStrategy strategy) {
        SystemTagCreator tagCreator = VolumeSystemTags.VOLUME_PROVISIONING_STRATEGY.newSystemTagCreator(volumeUuid);
        tagCreator.setTagByTokens(
                map(
                        e(VolumeSystemTags.VOLUME_PROVISIONING_STRATEGY_TOKEN, strategy.toString())
                )
        );
        tagCreator.inherent = false;
        tagCreator.recreate = true;
        tagCreator.create();
    }

    /**
     *  validate name
     *  1~128 characters, support uppercase and lowercase letters,
     *  digits, underscores, and hyphens; It can only start with
     *  uppercase and lowercase letters; It does not start or end with a space
     */
    public static boolean validateString(String name) {
        String pattern = "^[a-zA-Z][\\w-]{0,127}$";
        return name.matches(pattern);
    }
}
