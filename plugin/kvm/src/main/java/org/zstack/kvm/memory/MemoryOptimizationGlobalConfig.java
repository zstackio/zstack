package org.zstack.kvm.memory;

import org.zstack.core.config.GlobalConfig;
import org.zstack.core.config.GlobalConfigDef;
import org.zstack.core.config.GlobalConfigDefinition;
import org.zstack.core.config.GlobalConfigValidation;

/** The Agent communication timeout, configurable through the existing GlobalConfig APIs. */
@GlobalConfigDefinition
public class MemoryOptimizationGlobalConfig {
    public static final String CATEGORY = "memoryOptimization";

    @GlobalConfigValidation(numberGreaterThan = 1, numberLessThan = Integer.MAX_VALUE)
    @GlobalConfigDef(defaultValue = "30", type = Long.class, description = "Agent communication timeout seconds")
    public static GlobalConfig COMMUNICATION_SECONDS = new GlobalConfig(CATEGORY, "agent.communicationSeconds");

    private MemoryOptimizationGlobalConfig() { }

    static int positive(GlobalConfig config, int defaultValue) {
        String value = config.value();
        // Before platform GlobalConfig initialization (isolated tests).
        if (value == null) {
            return defaultValue;
        }
        long parsed = Long.parseLong(value);
        if (parsed <= 0 || parsed > Integer.MAX_VALUE) {
            throw new MemoryOperationException(MemoryErrors.error("MEMORY_INVALID_RUNTIME_SETTING", "Invalid value for " + config.getName()));
        }
        return (int) parsed;
    }

}
