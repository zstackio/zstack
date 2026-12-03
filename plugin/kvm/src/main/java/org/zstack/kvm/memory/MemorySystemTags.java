package org.zstack.kvm.memory;

import org.zstack.header.host.HostVO;
import org.zstack.header.tag.TagDefinition;
import org.zstack.tag.SystemTag;

/** The memory optimization capabilities a Host reported, as Host system tags. */
@TagDefinition
public class MemorySystemTags {
    public static SystemTag MEMORY_KSM = new SystemTag("capability::memory-ksm", HostVO.class);
    public static SystemTag MEMORY_KSM_ZERO_PAGES = new SystemTag("capability::memory-ksm-zero-pages", HostVO.class);
    public static SystemTag MEMORY_ZRAM = new SystemTag("capability::memory-zram", HostVO.class);
    public static SystemTag MEMORY_ZRAM_WRITEBACK = new SystemTag("capability::memory-zram-writeback", HostVO.class);
}
