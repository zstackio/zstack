package org.zstack.storage.primary.nfs;

import org.apache.commons.lang.StringUtils;
import org.zstack.core.cloudbus.CloudBusCallBack;
import org.zstack.core.db.Q;
import org.zstack.core.gc.GC;
import org.zstack.core.gc.GCCompletion;
import org.zstack.core.gc.TimeBasedGarbageCollector;
import org.zstack.header.message.MessageReply;
import org.zstack.header.storage.primary.DeleteVolumeBitsOnPrimaryStorageMsg;
import org.zstack.header.storage.primary.PrimaryStorageConstant;
import org.zstack.header.storage.primary.PrimaryStorageVO;
import org.zstack.header.volume.VolumeInventory;
import org.zstack.header.volume.VolumeType;
import org.zstack.header.volume.VolumeStatus;
import org.zstack.header.volume.VolumeVO;
import org.zstack.header.volume.VolumeVO_;
import org.zstack.storage.volume.VolumeErrors;
import org.zstack.utils.Utils;
import org.zstack.utils.logging.CLogger;

/**
 * Created by xing5 on 2017/3/5.
 */
public class NfsDeleteVolumeGC extends TimeBasedGarbageCollector {
    @GC
    public String primaryStorageUuid;
    @GC
    public String hypervisorType;
    @GC
    public VolumeInventory volume;
    @GC
    public boolean failedVolumeWrite;

    private static final CLogger logger = Utils.getLogger(NfsDeleteVolumeGC.class);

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

        DeleteVolumeBitsOnPrimaryStorageMsg msg = new DeleteVolumeBitsOnPrimaryStorageMsg();
        msg.setInstallPath(volume.getInstallPath());
        msg.setPrimaryStorageUuid(primaryStorageUuid);
        msg.setHypervisorType(hypervisorType);
        msg.setFolder(volume.getType().equals(VolumeType.Memory.toString()));

        bus.makeTargetServiceIdByResourceUuid(msg, PrimaryStorageConstant.SERVICE_ID, primaryStorageUuid);
        bus.send(msg, new CloudBusCallBack(completion) {
            @Override
            public void run(MessageReply reply) {
                if (!reply.isSuccess()) {
                    if (reply.getError().isError(VolumeErrors.VOLUME_IN_USE)) {
                        logger.warn(String.format("unable to delete path:%s right now, cancel this GC job because it's in use", msg.getInstallPath()));
                        completion.cancel();
                        return;
                    }
                    completion.fail(reply.getError());
                } else {
                    completion.success();
                }
            }
        });
    }
}
