package org.zstack.header.plugin.contract;

import org.zstack.header.message.APIMessage;
import org.zstack.header.plugin.sdk.PluginSdk;
import org.zstack.header.vo.ResourceVO;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

/**
 * A count limit for an owned plugin resource. The bean name is the persisted quota name.
 * Each create API requests one unit. Ownership transfers use the platform's owner check.
 */
@PluginSdk(since = "1.5")
public final class ResourceQuota {
    public final Class<? extends ResourceVO> resource;
    public final long defaultValue;
    public final List<Class<? extends APIMessage>> createApis;

    public ResourceQuota(Class<? extends ResourceVO> resource, long defaultValue,
                         List<Class<? extends APIMessage>> createApis) {
        this.resource = resource;
        this.defaultValue = defaultValue;
        this.createApis = Collections.unmodifiableList(new ArrayList<>(createApis));
    }
}
