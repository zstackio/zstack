package org.zstack.kvm.memory;

import org.zstack.core.componentloader.PluginRegistry;
import org.zstack.core.config.GlobalConfig;
import org.zstack.core.config.GlobalConfigException;
import org.zstack.core.thread.Task;
import org.zstack.core.thread.ThreadFacade;
import org.zstack.kvm.KVMGlobalConfig;
import org.zstack.resourceconfig.ResourceConfig;
import org.zstack.resourceconfig.ResourceConfigFacade;
import org.zstack.resourceconfig.ResourceConfigInventory;

import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.function.BiConsumer;

/** Hooks standard memory configuration into the existing GlobalConfig/ResourceConfig extension points. */
public final class MemoryStandardConfigurationCoordinator {
    private final MemoryRepository repository;
    private final PluginRegistry registry;
    private final ThreadFacade thdf;
    private final BiConsumer<String, ZramChange> changed;
    /**
     * The effective value of each resource being written, read by its validator before the write: ResourceConfig
     * reports the global value as the old value of a first override, also when the resource inherited another one.
     */
    private final ThreadLocal<Map<String, String>> effectiveBeforeWrite = ThreadLocal.withInitial(HashMap::new);

    public MemoryStandardConfigurationCoordinator(MemoryRepository repository, PluginRegistry registry, ThreadFacade thdf,
                                                  BiConsumer<String, ZramChange> changed) {
        this.repository = repository; this.registry = registry; this.thdf = thdf; this.changed = changed;
    }

    public void install(ResourceConfigFacade rcf) {
        for (MemoryStandardField field : MemoryStandardField.values()) {
            GlobalConfig global = field.config();
            // ResourceConfig also runs the GlobalConfig validators, so keep them scope-free.
            global.installValidateExtension((category, name, oldValue, newValue) -> {
                if (!restoresDefault(field, newValue) && !(isCapacityField(field) && isBlank(newValue))) {
                    validateScalar(field, newValue);
                }
            });
            global.installLocalBeforeUpdateExtension((oldConfig, newValue) -> {
                if (!restoresDefault(field, newValue) && !(isCapacityField(field) && isBlank(newValue))) {
                    validateChange(field, null, newValue);
                }
            });
            global.installLocalUpdateExtension((oldConfig, newConfig) ->
                    changed(null, zramChange(field, oldConfig.value(), newConfig.value())));
            ResourceConfig resource = rcf.getResourceConfig(global.getIdentity());
            resource.installValidatorExtension((resourceUuid, oldValue, newValue) -> {
                validateChange(field, resourceUuid, newValue);
                if (field == MemoryStandardField.ZRAM_ENABLED) {
                    effectiveBeforeWrite.get().put(resourceUuid, resource.getResourceConfigValue(resourceUuid, String.class));
                }
            });
            resource.installLocalUpdateExtension((config, resourceUuid, resourceType, oldValue, newValue) -> {
                String effective = field == MemoryStandardField.ZRAM_ENABLED ? effectiveBeforeWrite.get().remove(resourceUuid) : null;
                if (effective != null) {
                    oldValue = effective;
                }
                // A blank legacy switch inherited its first nonblank parent before this write.
                if (isBlank(oldValue) && zramChange(field, oldValue, newValue) == ZramChange.REENABLED) {
                    oldValue = inherited(config, resourceUuid, global);
                }
                changed(resourceUuid, zramChange(field, oldValue, newValue));
            });
            // Deleting an override turns ZRAM back on when the resource now inherits on; a blank override inherited already.
            resource.installLocalDeleteExtension((config, resourceUuid, resourceType, originValue) ->
                    changed(resourceUuid, isBlank(originValue) ? ZramChange.NONE
                            : zramChange(field, originValue, inherited(config, resourceUuid, global))));
        }
    }

    /** Resetting a global setting to its default is always allowed, also when the default is blank or unlicensed. */
    static boolean restoresDefault(MemoryStandardField field, String value) {
        String defaultValue = field.config().getDefaultValue();
        return defaultValue != null && defaultValue.equals(value);
    }

    /** Pure scalar validation. Cross-field rules are checked against the stored candidate in validateChange. */
    public static void validateScalar(MemoryStandardField field, String value) {
        if (value == null || value.trim().isEmpty()) {
            throw new GlobalConfigException("Blank memory configuration is not an override; delete the resource override to inherit");
        }
        String problem = MemoryStandardConfigCodec.problem(field.path(), value);
        if (problem != null) {
            throw new GlobalConfigException(problem);
        }
        Object decoded = MemoryStandardConfigCodec.decode(field.path(), value);
        if (field == MemoryStandardField.HOT_MEMORY_INTERVAL) {
            if (!(decoded instanceof Long) || (Long) decoded < 300 || (Long) decoded > 86400) {
                throw new GlobalConfigException(field.path() + " must be between 300 and 86400 seconds");
            }
        } else if (decoded instanceof Long && ((Long) decoded < 4096 || (Long) decoded % 4096 != 0)) {
            throw new GlobalConfigException(field.path() + " must be a positive 4KiB-aligned byte count");
        }
    }

    /**
     * Why a Host's effective ZRAM capacity can never be applied, or null. A blank logical capacity is the
     * service default, half of the Host's MemTotal; a blank RAM limit follows the logical capacity.
     */
    static String capacityRefusal(Long logical, Long ramLimit, Long hostMemory) {
        if (ramLimit == null) {
            return null;
        }
        Long envelope = logical;
        if (envelope == null) {
            if (hostMemory == null || hostMemory <= 0) {
                return null;
            }
            envelope = hostMemory / 2 / 4096 * 4096;
        }
        if (ramLimit <= envelope) {
            return null;
        }
        return String.format("%s (%d) cannot exceed the ZRAM logical capacity (%d%s)",
                MemoryStandardField.ZRAM_RAM_LIMIT.path(), ramLimit, envelope,
                logical == null ? ", the default half of the Host memory" : "");
    }

    /** The prepared backend is recorded by PrepareHostMemoryWritebackBackend, not set as configuration. */
    public static void requireConfigurable(MemoryStandardField field) {
        String refusal = configurationRefusal(field);
        if (refusal != null) {
            throw new GlobalConfigException(refusal);
        }
    }

    static String configurationRefusal(MemoryStandardField field) {
        if (field == MemoryStandardField.WRITEBACK_BACKEND_RESOURCE || field == MemoryStandardField.WRITEBACK_BACKEND_CAPACITY) {
            return field.path() + " is recorded by PrepareHostMemoryWritebackBackend and cannot be changed";
        }
        return null;
    }

    private void validateChange(MemoryStandardField field, String resourceUuid, String newValue) {
        requireConfigurable(field);
        validateScalar(field, newValue);
        // The legacy host.ksm switch predates memory optimization and stays license-free.
        if (field.config() != KVMGlobalConfig.HOST_KSM) {
            List<MemoryLicenseExtensionPoint> providers = registry.getExtensionList(MemoryLicenseExtensionPoint.class);
            if (providers.size() != 1 || providers.get(0).licenseDeadlineMillis() <= System.currentTimeMillis()) {
                throw new GlobalConfigException("A valid Cloud License is required for memory configuration changes");
            }
        }
        String refusal = repository.standardChangeRefusal(field, resourceUuid, newValue);
        if (refusal != null) {
            throw new GlobalConfigException(refusal);
        }
    }

    private static boolean isCapacityField(MemoryStandardField field) {
        return field == MemoryStandardField.ZRAM_LOGICAL_CAPACITY || field == MemoryStandardField.ZRAM_RAM_LIMIT;
    }

    private static boolean isBlank(String value) {
        return value == null || value.trim().isEmpty();
    }

    /** Whether a committed change turns ZRAM back on: a drained Host resumes only for such a change. */
    public enum ZramChange {
        REENABLED, NONE;

        /** A re-enable still waiting for its Hosts is carried by a later change. */
        ZramChange or(ZramChange pending) { return this == REENABLED || pending == REENABLED ? REENABLED : NONE; }
    }

    /** The first nonblank value the resource inherits, ignoring its own row. */
    private static String inherited(ResourceConfig config, String resourceUuid, GlobalConfig global) {
        return config.getEffectiveResourceConfigs(resourceUuid).stream()
                .filter(row -> !resourceUuid.equals(row.getResourceUuid()))
                .map(ResourceConfigInventory::getValue).filter(value -> !isBlank(value))
                .findFirst().orElse(global.value());
    }

    private static ZramChange zramChange(MemoryStandardField field, String oldValue, String newValue) {
        return field == MemoryStandardField.ZRAM_ENABLED
                && Boolean.parseBoolean(newValue == null ? null : newValue.trim())
                && !Boolean.parseBoolean(oldValue == null ? null : oldValue.trim())
                ? ZramChange.REENABLED : ZramChange.NONE;
    }

    /** The value is already committed; per-Host application is queued off the API thread. */
    private void changed(String resourceUuid, ZramChange zram) {
        thdf.submit(new Task<Void>() {
            @Override public String getName() { return "memory-standard-config-changed"; }
            @Override public Void call() {
                // standardConfigurationChanged keeps an unplanned resource for the next scan.
                changed.accept(resourceUuid, zram);
                return null;
            }
        });
    }
}
