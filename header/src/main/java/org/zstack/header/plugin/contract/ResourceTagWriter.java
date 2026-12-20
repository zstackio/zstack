package org.zstack.header.plugin.contract;

import org.zstack.header.message.APIMessage;
import org.zstack.header.plugin.sdk.PluginSdk;
import org.zstack.header.vo.ResourceVO;

/** Apply the tags of an authorized create request to the plugin resource it just persisted. */
@PluginSdk(since = "1.5")
public interface ResourceTagWriter {
    void createResourceTags(APIMessage request, ResourceVO resource);
}
