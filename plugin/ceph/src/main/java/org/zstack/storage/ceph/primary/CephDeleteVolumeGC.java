package org.zstack.storage.ceph.primary;

import org.apache.commons.lang.StringUtils;
import org.bouncycastle.util.Strings;
import org.zstack.core.cloudbus.CloudBusCallBack;
import org.zstack.core.db.Q;
import org.zstack.core.gc.GC;
import org.zstack.core.gc.GCCompletion;
import org.zstack.core.gc.TimeBasedGarbageCollector;
import org.zstack.header.message.MessageReply;
import org.zstack.header.storage.primary.DeleteVolumeBitsOnPrimaryStorageMsg;
import org.zstack.header.storage.primary.ImageCacheState;
import org.zstack.header.storage.primary.ImageCacheVO;
import org.zstack.header.storage.primary.ImageCacheVO_;
import org.zstack.header.storage.primary.PrimaryStorageConstant;
import org.zstack.header.storage.primary.PrimaryStorageVO;
import org.zstack.header.volume.VolumeInventory;
import org.zstack.header.volume.VolumeStatus;
import org.zstack.header.volume.VolumeVO;
import org.zstack.header.volume.VolumeVO_;
import org.zstack.storage.volume.VolumeErrors;
import org.zstack.storage.volume.VolumeSystemTags;
import org.zstack.utils.Utils;
import org.zstack.utils.logging.CLogger;

/**
 * Created by kayo on 2018/7/24.
 */
public class CephDeleteVolumeGC extends TimeBasedGarbageCollector {
    @GC
    public String primaryStorageUuid;
    @GC
    public VolumeInventory volume;
    @GC
    public boolean failedVolumeWrite;

    private static final CLogger logger = Utils.getLogger(CephDeleteVolumeGC.class);

    @Override
    protected void triggerNow(GCCompletion completion) {
        if (!dbf.isExist(primaryStorageUuid, PrimaryStorageVO.class)) {
            completion.cancel();
            return;
        }
        if (StringUtils.isEmpty(volume.getInstallPath())) {
            completion.cancel();
            return;
        }

        if (failedVolumeWrite && Q.New(VolumeVO.class)
                .eq(VolumeVO_.uuid, volume.getUuid())
                .eq(VolumeVO_.primaryStorageUuid, primaryStorageUuid)
                .eq(VolumeVO_.installPath, volume.getInstallPath())
                .eq(VolumeVO_.status, VolumeStatus.Ready).isExists()) {
            completion.cancel();
            return;
        }

        if (failedVolumeWrite && Q.New(ImageCacheVO.class)
                .eq(ImageCacheVO_.imageUuid, volume.getUuid())
                .eq(ImageCacheVO_.primaryStorageUuid, primaryStorageUuid)
                .eq(ImageCacheVO_.state, ImageCacheState.ready)
                .like(ImageCacheVO_.installUrl, volume.getInstallPath() + "@%")
                .isExists()) {
            completion.cancel();
            return;
        }

        DeleteVolumeBitsOnPrimaryStorageMsg msg = new DeleteVolumeBitsOnPrimaryStorageMsg();
        msg.setPrimaryStorageUuid(primaryStorageUuid);
        msg.setInstallPath(volume.getInstallPath());
        msg.setSize(volume.getSize());
        bus.makeTargetServiceIdByResourceUuid(msg, PrimaryStorageConstant.SERVICE_ID, primaryStorageUuid);
        bus.send(msg, new CloudBusCallBack(completion) {
            @Override
            public void run(MessageReply reply) {
                if (!reply.isSuccess()) {
                    if (reply.getError().isError(VolumeErrors.VOLUME_IN_USE) && !VolumeSystemTags.FAST_REVERT.hasTag(volume.getUuid())) {
                        logger.warn(String.format("unable to delete path:%s right now, cancel this GC job because it's in use", msg.getInstallPath()));
                        completion.cancel();
                        return;
                    }
                    completion.fail(reply.getError());
                    return;
                }

                completion.success();
            }
        });
    }
}
