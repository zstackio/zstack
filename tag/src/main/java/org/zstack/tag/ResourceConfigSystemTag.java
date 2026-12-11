package org.zstack.tag;

import org.springframework.beans.factory.annotation.Autowire;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Configurable;
import org.zstack.core.config.GlobalConfig;
import org.zstack.core.config.GlobalConfigFacade;
import org.zstack.core.config.GlobalConfigFacadeImpl;
import org.zstack.header.apimediator.ApiMessageInterceptionException;
import org.zstack.header.exception.CloudRuntimeException;
import org.zstack.header.tag.SystemTagVO;
import org.zstack.header.tag.TagConstant;
import org.zstack.resourceconfig.ResourceConfig;
import org.zstack.resourceconfig.ResourceConfigFacade;
import org.zstack.utils.TagUtils;
import org.zstack.utils.Utils;
import org.zstack.utils.logging.CLogger;

import java.util.Map;

import static org.zstack.core.Platform.argerr;
import static org.zstack.utils.clouderrorcode.CloudOperationsErrorCode.ORG_ZSTACK_RESOURCECONFIG_10010;

@Configurable(preConstruction = true, autowire = Autowire.BY_TYPE)
public class ResourceConfigSystemTag extends PatternedSystemTag {
    private static final CLogger logger = Utils.getLogger(ResourceConfigSystemTag.class);

    @Autowired
    private ResourceConfigFacade rcf;
    @Autowired
    private GlobalConfigFacade gcf;

    public ResourceConfigSystemTag() {
        super(String.format("%s::{%s}::{%s}::{%s}",
                TagConstant.RESOURCE_CONFIG_TAG_PREFIX,
                TagConstant.RESOURCE_CONFIG_CATEGORY_TOKEN,
                TagConstant.RESOURCE_CONFIG_NAME_TOKEN,
                TagConstant.RESOURCE_CONFIG_VALUE_TOKEN), SystemTagVO.class);
    }

    @Override
    public SystemTagCreator newSystemTagCreator(String resourceUuid) {
        throw new CloudRuntimeException("ResourceConfigSystemTag do not support SystemTagCreator");
    }

    @Override
    public boolean isMatch(String tag) {
        return TagUtils.isMatch(tagFormat, tag) && tag.startsWith(TagConstant.RESOURCE_CONFIG_TAG_PREFIX);
    }

    /**
     * Whether the tag names a config a feature plugin loaded at runtime declares. Such a setting has no tag form: it
     * is set through the resource config APIs only, where only the admin sets it.
     */
    boolean isPluginConfigTag(String tag) {
        Map<String, String> tokens = this.getTokensByTag(tag);
        return ((GlobalConfigFacadeImpl) gcf).isPluginConfig(GlobalConfig.produceIdentity(
                tokens.get(TagConstant.RESOURCE_CONFIG_CATEGORY_TOKEN), tokens.get(TagConstant.RESOURCE_CONFIG_NAME_TOKEN)));
    }

    public void validateResourceConfig(String tag) {
        Map<String, String> tokens = this.getTokensByTag(tag);
        if (isPluginConfigTag(tag)) {
            throw new ApiMessageInterceptionException(argerr(ORG_ZSTACK_RESOURCECONFIG_10010,
                    "the resource config[category:%s, name:%s] belongs to a feature plugin, only the admin can" +
                            " set or delete its value", tokens.get(TagConstant.RESOURCE_CONFIG_CATEGORY_TOKEN),
                    tokens.get(TagConstant.RESOURCE_CONFIG_NAME_TOKEN)));
        }

        ResourceConfig resourceConfig = rcf.getResourceConfig(String.format("%s.%s",
                tokens.get(TagConstant.RESOURCE_CONFIG_CATEGORY_TOKEN),
                tokens.get(TagConstant.RESOURCE_CONFIG_NAME_TOKEN)));

        resourceConfig.validateOnly(tokens.get(TagConstant.RESOURCE_CONFIG_VALUE_TOKEN));
    }

    public void newResourceConfig(String resourceUuid, String tag) {
        // every path from a tag to a stored value passes here, also those that skip validateResourceConfig
        if (isPluginConfigTag(tag)) {
            logger.warn(String.format("ignored the system tag[%s] of resource[uuid:%s]: its config belongs to a" +
                    " feature plugin, which is set through the resource config APIs only", tag, resourceUuid));
            return;
        }

        Map<String, String> tokens = this.getTokensByTag(tag);
        ResourceConfig resourceConfig = rcf.getResourceConfig(String.format("%s.%s",
                tokens.get(TagConstant.RESOURCE_CONFIG_CATEGORY_TOKEN),
                tokens.get(TagConstant.RESOURCE_CONFIG_NAME_TOKEN)));
        resourceConfig.updateValue(resourceUuid, tokens.get(TagConstant.RESOURCE_CONFIG_VALUE_TOKEN));
    }
}
