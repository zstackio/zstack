package featureplugin;

import org.zstack.header.tag.TagDefinition;
import org.zstack.header.vm.VmInstanceVO;
import org.zstack.tag.PatternedSystemTag;
import org.zstack.tag.SensitiveTag;
import org.zstack.tag.SensitiveTagOutputHandler;
import org.zstack.tag.SystemTag;

/**
 * A plugin's tags with sensitive parts, for TestSensitivePluginTags.
 */
public class SensitiveTagFixtures {
    // a plugin's tags; public with a public handler: the handler is made by newInstance()
    @TagDefinition
    public static class ProbeTags {
        @SensitiveTag(tokens = {"secret"})
        public static PatternedSystemTag SECRET_TAG = new PatternedSystemTag("probeSecret::{secret}",
                VmInstanceVO.class);
        public static PatternedSystemTag PLAIN_TAG = new PatternedSystemTag("probePlain::{value}", VmInstanceVO.class);
        @SensitiveTag(tokens = {"secret"}, customizeOutput = ThrowingOutput.class)
        public static PatternedSystemTag BROKEN_TAG = new PatternedSystemTag("probeBroken::{secret}",
                VmInstanceVO.class);
    }

    public static class ThrowingOutput implements SensitiveTagOutputHandler {
        @Override
        public String desensitizeTag(SystemTag systemTag, String tag) {
            throw new IllegalStateException("cannot read " + tag);
        }
    }
}
