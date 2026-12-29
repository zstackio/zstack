package featureplugin;

import org.zstack.header.tag.AdminOnlyTag;
import org.zstack.header.tag.TagDefinition;
import org.zstack.header.vm.VmInstanceVO;
import org.zstack.tag.PatternedSystemTag;
import org.zstack.tag.SystemTag;

/**
 * The system tags of plugins and of a platform, for TestPluginSystemTags.
 */
public class SystemTagFixtures {
    @TagDefinition
    public static class TpmTags {
        @AdminOnlyTag
        static PatternedSystemTag OPTION = new PatternedSystemTag("tpm::option::{value}", VmInstanceVO.class);
    }

    // public: a plugin's class, defined by another loader, extends it
    @TagDefinition
    public static class PlatformTags {
        public static SystemTag SHARED = new SystemTag("platform::shared", VmInstanceVO.class);
    }

    @TagDefinition
    public static class OtherTags {
        static PatternedSystemTag LEVEL = new PatternedSystemTag("other::level::{level}", VmInstanceVO.class);
    }

    // a plugin's tags class extending a platform one: only its own field is the plugin's
    @TagDefinition
    public static class ExtendingTags extends PlatformTags {
        static PatternedSystemTag OWN = new PatternedSystemTag("ext::own::{value}", VmInstanceVO.class);
    }

    // defects a load refuses before it registers anything; the first field of each is fine
    @TagDefinition
    public static class NullTags {
        static PatternedSystemTag GOOD = new PatternedSystemTag("good::{value}", VmInstanceVO.class);
        static SystemTag NONE = null;
    }

    @TagDefinition
    public static class NoResourceClassTags {
        static PatternedSystemTag GOOD = new PatternedSystemTag("good::{value}", VmInstanceVO.class);
        static SystemTag NO_CLASS = new SystemTag("noclass::tag", null);
    }

    @TagDefinition
    public static class EmptyFormatTags {
        static PatternedSystemTag GOOD = new PatternedSystemTag("good::{value}", VmInstanceVO.class);
        static SystemTag EMPTY = new SystemTag("", VmInstanceVO.class);
    }

    @TagDefinition
    public static class LonePlaceholderTags {
        static PatternedSystemTag ANY = new PatternedSystemTag("{anything}", VmInstanceVO.class);
    }

    @TagDefinition
    public static class PlatformFormatTags {
        static SystemTag SAME = new SystemTag("platform::shared", VmInstanceVO.class);
    }

    @org.zstack.header.tag.TagResourceType(VmInstanceVO.class)
    public static class CreateTaggedResource extends org.zstack.header.message.APICreateMessage {
    }
}
