package org.zstack.image;

import org.zstack.core.db.Q;
import org.zstack.header.identity.rbac.ResourceTypeScopeResolverExtensionPoint;
import org.zstack.header.image.ImageVO;
import org.zstack.header.image.ImageVO_;
import org.zstack.header.vo.ResourceVO;

import javax.persistence.Tuple;
import java.util.Arrays;
import java.util.HashSet;
import java.util.Set;

public class ImageResourceTypeScopeResolver implements ResourceTypeScopeResolverExtensionPoint {
    private static final String NORMAL_IMAGE_SCOPE = "system=false";
    private static final String SYSTEM_IMAGE_SCOPE = "system=true";

    @Override
    public Class<? extends ResourceVO> getBaseResourceType() {
        return ImageVO.class;
    }

    @Override
    public Set<String> getScopeSuffixes() {
        return new HashSet<>(Arrays.asList(NORMAL_IMAGE_SCOPE, SYSTEM_IMAGE_SCOPE));
    }

    @Override
    public String resolveScopeSuffix(String resourceUuid) {
        Tuple image = Q.New(ImageVO.class)
                .eq(ImageVO_.uuid, resourceUuid)
                .select(ImageVO_.uuid, ImageVO_.system)
                .findTuple();
        if (image == null) {
            return null;
        }

        return Boolean.TRUE.equals(image.get(1, Boolean.class)) ? SYSTEM_IMAGE_SCOPE : NORMAL_IMAGE_SCOPE;
    }
}
