package org.zstack.tag;

import org.zstack.header.host.HostVO;
import org.zstack.header.tag.TagDefinition;

import java.util.Collections;

@TagDefinition
public class StorageNodeSystemTags {
    public static final String NODE_BLACKLIST_PRIMARY_STORAGE_UUID_TOKEN = "primaryStorageUuid";
    public static PatternedSystemTag NODE_BLACKLIST = new PatternedSystemTag(
            String.format("nodeBlacklist::{%s}", NODE_BLACKLIST_PRIMARY_STORAGE_UUID_TOKEN), HostVO.class);

    public static String blacklistTag(String psUuid) {
        return NODE_BLACKLIST.instantiateTag(
                Collections.singletonMap(NODE_BLACKLIST_PRIMARY_STORAGE_UUID_TOKEN, psUuid));
    }
}
