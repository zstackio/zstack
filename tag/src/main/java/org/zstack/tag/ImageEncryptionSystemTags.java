package org.zstack.tag;

import org.zstack.header.image.ImageVO;
import org.zstack.header.tag.TagDefinition;
import org.zstack.header.volume.VolumeConstant;
import org.zstack.header.volume.VolumeEncryptionState;

@TagDefinition
public class ImageEncryptionSystemTags {
    public static SystemTag ENCRYPTED = new SystemTag(VolumeConstant.ENCRYPTED_VOLUME_TAG, ImageVO.class);

    public static VolumeEncryptionState getEncryptionState(String imageUuid) {
        return imageUuid != null && ENCRYPTED.hasTag(imageUuid)
                ? VolumeEncryptionState.Encrypted : VolumeEncryptionState.Unencrypted;
    }
}
