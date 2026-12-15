package org.zstack.storage.volume;

import org.zstack.core.Platform;
import org.zstack.core.cloudbus.CloudBus;
import org.zstack.core.cloudbus.CloudBusCallBack;
import org.zstack.header.core.NoErrorCompletion;
import org.zstack.header.core.ReturnValueCompletion;
import org.zstack.header.errorcode.ErrorCode;
import org.zstack.header.image.ImageVO;
import org.zstack.header.message.MessageReply;
import org.zstack.header.message.NeedReplyMessage;
import org.zstack.header.storage.snapshot.VolumeSnapshotVO;
import org.zstack.header.volume.VolumeConstant;
import org.zstack.header.volume.VolumeEncryptionState;
import org.zstack.header.volume.VolumeVO;
import org.zstack.header.volume.encryption.CreateOrInheritVolumeKeyForHostMsg;
import org.zstack.header.volume.encryption.PrepareExistingVolumeKeyForHostMsg;
import org.zstack.header.volume.encryption.PrepareVolumeKeyForHostReply;
import org.zstack.header.volume.encryption.RollbackVolumeKeyMsg;
import org.zstack.header.volume.encryption.VolumeEncryptionConstant;
import org.zstack.header.volume.encryption.VolumeKeyPolicy;
import org.zstack.header.volume.encryption.VolumeKeyRollbackInfo;
import org.zstack.storage.snapshot.VolumeSnapshotSystemTags;
import org.zstack.tag.ImageEncryptionSystemTags;
import org.zstack.utils.Utils;
import org.zstack.utils.logging.CLogger;

import java.util.Map;

public class VolumeEncryptionKeyHelper {
    private static final CLogger logger = Utils.getLogger(VolumeEncryptionKeyHelper.class);

    private static CloudBus bus() {
        return Platform.getComponentLoader().getComponent(CloudBus.class);
    }

    public static final class VolumeKeySpec {
        private final String targetType;
        private final String targetUuid;
        private final String sourceType;
        private final String sourceUuid;
        private final VolumeKeyPolicy policy;
        private final VolumeEncryptionState targetEncryptionState;

        private VolumeKeySpec(String targetType, String targetUuid, String sourceType, String sourceUuid, VolumeKeyPolicy policy) {
            this(targetType, targetUuid, sourceType, sourceUuid, policy, null);
        }

        private VolumeKeySpec(String targetType, String targetUuid, String sourceType, String sourceUuid,
                              VolumeKeyPolicy policy, VolumeEncryptionState targetEncryptionState) {
            this.targetEncryptionState = targetEncryptionState;
            this.targetType = targetType;
            this.targetUuid = targetUuid;
            this.sourceType = sourceType;
            this.sourceUuid = sourceUuid;
            this.policy = policy;
        }

        public static VolumeKeySpec createOrInherit(String volumeUuid) {
            return new VolumeKeySpec(VolumeVO.class.getSimpleName(), volumeUuid, null, null, VolumeKeyPolicy.CREATE_OR_INHERIT);
        }

        public static VolumeKeySpec createOrInherit(String volumeUuid, Class<?> sourceType, String sourceUuid) {
            return new VolumeKeySpec(VolumeVO.class.getSimpleName(), volumeUuid, sourceType.getSimpleName(), sourceUuid, VolumeKeyPolicy.CREATE_OR_INHERIT);
        }

        public static VolumeKeySpec encryptVolume(String volumeUuid, String sourceType, String sourceUuid) {
            return new VolumeKeySpec(VolumeVO.class.getSimpleName(), volumeUuid, sourceType, sourceUuid,
                    VolumeKeyPolicy.CREATE_OR_INHERIT, VolumeEncryptionState.Encrypted);
        }

        public static VolumeKeySpec requireExisting(String resourceType, String resourceUuid) {
            return new VolumeKeySpec(resourceType, resourceUuid, null, null, VolumeKeyPolicy.REQUIRE_EXISTING);
        }

        public static VolumeKeySpec requireExisting(Class<?> resourceType, String resourceUuid) {
            return requireExisting(resourceType.getSimpleName(), resourceUuid);
        }

        public static VolumeKeySpec forSnapshotRevert(String volumeUuid, String snapshotUuid) {
            return new VolumeKeySpec(VolumeVO.class.getSimpleName(), volumeUuid,
                    VolumeSnapshotVO.class.getSimpleName(), snapshotUuid, VolumeKeyPolicy.REQUIRE_EXISTING);
        }

        public boolean isSnapshotRevert() {
            return policy == VolumeKeyPolicy.REQUIRE_EXISTING && VolumeSnapshotVO.class.getSimpleName().equals(sourceType);
        }

        public String getTargetType() {
            return targetType;
        }

        public String getTargetUuid() {
            return targetUuid;
        }

        public String getSourceType() {
            return sourceType;
        }

        public String getSourceUuid() {
            return sourceUuid;
        }

        public VolumeKeyPolicy getPolicy() {
            return policy;
        }
    }

    public static boolean isEncryptedResource(String resourceType, String resourceUuid) {
        if (resourceUuid == null) {
            return false;
        }
        if (VolumeSnapshotVO.class.getSimpleName().equals(resourceType)) {
            return VolumeSnapshotSystemTags.ENCRYPTED.hasTag(resourceUuid);
        }
        if (ImageVO.class.getSimpleName().equals(resourceType)) {
            return ImageEncryptionSystemTags.ENCRYPTED.hasTag(resourceUuid);
        }
        return VolumeSystemTags.ENCRYPTED.hasTag(resourceUuid);
    }

    public static void withReadKey(String hostUuid, String resourceType, String resourceUuid,
                                   Map<String, Object> addons, Runnable send, ReturnValueCompletion<?> completion) {
        withReadKey(hostUuid, resourceType, resourceUuid, VolumeConstant.VOLUME_FORMAT_QCOW2, addons, send, completion);
    }

    public static void withReadKey(String hostUuid, Class<?> resourceType, String resourceUuid,
                                   Map<String, Object> addons, Runnable send, ReturnValueCompletion<?> completion) {
        withReadKey(hostUuid, resourceType.getSimpleName(), resourceUuid, VolumeConstant.VOLUME_FORMAT_QCOW2, addons, send, completion);
    }

    private static void withReadKey(String hostUuid, String resourceType, String resourceUuid, String format,
                                   Map<String, Object> addons, Runnable send, ReturnValueCompletion<?> completion) {
        if (!isEncryptedResource(resourceType, resourceUuid)) {
            send.run();
            return;
        }

        prepareKey(hostUuid, format, VolumeKeySpec.requireExisting(resourceType, resourceUuid),
                new ReturnValueCompletion<PrepareVolumeKeyForHostReply>(completion) {
                    @Override
                    public void success(PrepareVolumeKeyForHostReply prepared) {
                        addons.putAll(prepared.getAddons());
                        send.run();
                    }

                    @Override
                    public void fail(ErrorCode error) {
                        completion.fail(error);
                    }
                });
    }

    public static void prepareKey(String hostUuid, VolumeKeySpec spec,
                                  ReturnValueCompletion<PrepareVolumeKeyForHostReply> completion) {
        prepareKey(hostUuid, VolumeConstant.VOLUME_FORMAT_QCOW2, spec, completion);
    }

    public static void prepareKey(String hostUuid, String format, VolumeKeySpec spec,
                                  ReturnValueCompletion<PrepareVolumeKeyForHostReply> completion) {
        NeedReplyMessage prepare;
        if (spec.getPolicy() == VolumeKeyPolicy.REQUIRE_EXISTING) {
            PrepareExistingVolumeKeyForHostMsg existing = new PrepareExistingVolumeKeyForHostMsg();
            existing.setHostUuid(hostUuid);
            existing.setResourceType(spec.getTargetType());
            existing.setResourceUuid(spec.getTargetUuid());
            existing.setFormat(format);
            if (spec.isSnapshotRevert()) {
                existing.setSourceSnapshotUuid(spec.getSourceUuid());
            }
            prepare = existing;
        } else {
            CreateOrInheritVolumeKeyForHostMsg create = new CreateOrInheritVolumeKeyForHostMsg();
            create.setHostUuid(hostUuid);
            create.setTargetResourceType(spec.getTargetType());
            create.setTargetResourceUuid(spec.getTargetUuid());
            create.setTargetFormat(format);
            create.setTargetEncryptionState(spec.targetEncryptionState);
            if (spec.getSourceUuid() != null) {
                create.setSourceResourceType(spec.getSourceType());
                create.setSourceResourceUuid(spec.getSourceUuid());
            }
            prepare = create;
        }

        bus().makeTargetServiceIdByResourceUuid(prepare, VolumeEncryptionConstant.SERVICE_ID, spec.getTargetUuid());
        bus().send(prepare, new CloudBusCallBack(completion) {
            @Override
            public void run(MessageReply reply) {
                if (!reply.isSuccess()) {
                    completion.fail(reply.getError());
                    return;
                }

                PrepareVolumeKeyForHostReply prepared = reply.castReply();
                completion.success(prepared);
            }
        });
    }

    public static void rollbackKey(String hostUuid, VolumeKeyRollbackInfo rollbackInfo,
                                   ErrorCode writeError, ReturnValueCompletion<?> completion) {
        rollbackKey(hostUuid, rollbackInfo, new NoErrorCompletion(completion) {
            @Override
            public void done() {
                completion.fail(writeError);
            }
        });
    }

    public static void rollbackKey(String hostUuid, VolumeKeyRollbackInfo rollbackInfo,
                                   NoErrorCompletion completion) {
        if (rollbackInfo == null) {
            completion.done();
            return;
        }

        RollbackVolumeKeyMsg rollback = new RollbackVolumeKeyMsg();
        rollback.setHostUuid(hostUuid);
        rollback.setRollbackInfo(rollbackInfo);
        bus().makeTargetServiceIdByResourceUuid(rollback, VolumeEncryptionConstant.SERVICE_ID,
                rollback.getRollbackInfo().getResourceUuid());
        bus().send(rollback, new CloudBusCallBack(completion) {
            @Override
            public void run(MessageReply reply) {
                if (!reply.isSuccess()) {
                    logger.warn(String.format("failed to roll back encryption for volume[uuid:%s] on host[uuid:%s], %s",
                            rollbackInfo.getResourceUuid(), hostUuid, reply.getError()));
                }
                completion.done();
            }
        });
    }
}
