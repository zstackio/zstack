package org.zstack.header.plugin.contract;

import org.zstack.header.plugin.sdk.PluginSdk;

/**
 * An immutable default supplied as a Spring bean in a plugin. Only platform-defined types can be
 * registered. Each platform point has one atomic set of values and at most one loaded provider.
 */
@PluginSdk(since = "1.4")
public abstract class DeclaredDefault {
    private DeclaredDefault() {
    }

    private static void validate(String kind, long alarmBytes, long hardLimitBytes) {
        if (alarmBytes <= 0 || hardLimitBytes <= alarmBytes) {
            throw new IllegalArgumentException(kind + " defaults require 0 < alarm < hard limit");
        }
    }

    /** A byte-based alarm and hard limit. The bean id selects a published platform point. */
    @PluginSdk(since = "1.5")
    public static final class ByteThresholds extends DeclaredDefault {
        public final long alarmBytes;
        public final long hardLimitBytes;
        public final boolean warnBeforeHardLimit;

        public ByteThresholds(long alarmBytes, long hardLimitBytes, boolean warnBeforeHardLimit) {
            validate("byte threshold", alarmBytes, hardLimitBytes);
            this.alarmBytes = alarmBytes;
            this.hardLimitBytes = hardLimitBytes;
            this.warnBeforeHardLimit = warnBeforeHardLimit;
        }
    }

    /** Byte thresholds for kvmagent RSS. The soft alarm must precede automatic remediation. */
    public static final class KvmAgentMemory extends DeclaredDefault {
        public final long alarmBytes;
        public final long hardLimitBytes;
        public final boolean warnBeforeHardLimit;

        public KvmAgentMemory(long alarmBytes, long hardLimitBytes, boolean warnBeforeHardLimit) {
            validate("kvmagent memory", alarmBytes, hardLimitBytes);
            this.alarmBytes = alarmBytes;
            this.hardLimitBytes = hardLimitBytes;
            this.warnBeforeHardLimit = warnBeforeHardLimit;
        }
    }
}
