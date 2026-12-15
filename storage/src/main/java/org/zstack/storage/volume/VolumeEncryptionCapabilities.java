package org.zstack.storage.volume;

import org.apache.commons.lang.StringUtils;
import org.springframework.beans.factory.annotation.Autowired;
import org.zstack.core.db.Q;
import org.zstack.header.storage.addon.primary.ExternalPrimaryStorageVO;
import org.zstack.header.storage.addon.primary.ExternalPrimaryStorageVO_;
import org.zstack.header.storage.addon.primary.PrimaryStorageControllerSvc;
import org.zstack.header.storage.primary.PrimaryStorageConstant;
import org.zstack.header.storage.primary.PrimaryStorageVO;
import org.zstack.storage.addon.primary.ExternalPrimaryStorageFactory;

import java.util.Set;
import java.util.function.Supplier;

public class VolumeEncryptionCapabilities {
    @Autowired
    private ExternalPrimaryStorageFactory externalStorageFactory;
    private final Set<String> snapshotTypes;
    private final Set<String> volumeOnlyTypes;

    public VolumeEncryptionCapabilities(Set<String> snapshotTypes, Set<String> volumeOnlyTypes) {
        this.snapshotTypes = snapshotTypes;
        this.volumeOnlyTypes = volumeOnlyTypes;
    }

    public boolean supportsSnapshotConversion(PrimaryStorageVO ps) {
        return snapshotTypes.contains(ps.getType());
    }

    public boolean supportsEncryptedVolume(PrimaryStorageVO ps, String protocol) {
        return supportsEncryptedVolume(ps, protocol, () -> ps instanceof ExternalPrimaryStorageVO
                ? ((ExternalPrimaryStorageVO) ps).getDefaultProtocol()
                : Q.New(ExternalPrimaryStorageVO.class).select(ExternalPrimaryStorageVO_.defaultProtocol)
                        .eq(ExternalPrimaryStorageVO_.uuid, ps.getUuid()).findValue());
    }

    public boolean supportsEncryptedVolume(PrimaryStorageVO ps, String protocol, Supplier<String> defaultProtocol) {
        if (!PrimaryStorageConstant.EXTERNAL_PRIMARY_STORAGE_TYPE.equals(ps.getType())) {
            return supportsSnapshotConversion(ps) || volumeOnlyTypes.contains(ps.getType());
        }

        PrimaryStorageControllerSvc controller = externalStorageFactory.getControllerSvc(ps.getUuid());
        return controller != null && controller.reportCapabilities().supportsEncryptedVolume(
                StringUtils.isEmpty(protocol) ? defaultProtocol.get() : protocol);
    }
}
