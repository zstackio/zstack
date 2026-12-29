package featureplugin;

import org.zstack.core.config.GlobalConfig;
import org.zstack.header.vm.VmInstanceVO;
import org.zstack.header.volume.VolumeVO;
import org.zstack.resourceconfig.BindResourceConfig;

/**
 * Resource settings of plugins and of a platform, for TestPluginResourceConfigs.
 */
public class ResourceConfigFixtures {
    public static class TpmConfigs {
        @BindResourceConfig({VmInstanceVO.class})
        public static GlobalConfig FLAG = new GlobalConfig("tpm", "flag");
    }

    public static class OtherConfigs {
        @BindResourceConfig({VolumeVO.class})
        public static GlobalConfig LEVEL = new GlobalConfig("other", "level");
    }

    // public: a plugin's class, defined by another loader, reads it
    public static class PlatformConfigs {
        @BindResourceConfig({VmInstanceVO.class})
        public static GlobalConfig SHARED = new GlobalConfig("vm", "shared");

        @BindResourceConfig({VmInstanceVO.class})
        public static GlobalConfig FLAG = new GlobalConfig("tpm", "flag");
    }

    // a plugin's field on a config it does not declare
    public static class BorrowingConfigs {
        @BindResourceConfig({VmInstanceVO.class})
        public static GlobalConfig SHARED = PlatformConfigs.SHARED;
    }

    public static class TwoConfigs {
        @BindResourceConfig({VmInstanceVO.class})
        public static GlobalConfig FIRST = new GlobalConfig("two", "first");

        @BindResourceConfig({VmInstanceVO.class})
        public static GlobalConfig SECOND = new GlobalConfig("two", "second");
    }
}
