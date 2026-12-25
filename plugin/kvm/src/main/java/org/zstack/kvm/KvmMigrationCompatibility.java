package org.zstack.kvm;

import org.zstack.core.db.Q;
import org.zstack.core.upgrade.AgentVersionVO;
import org.zstack.core.upgrade.AgentVersionVO_;
import org.zstack.core.upgrade.UpgradeGlobalConfig;
import org.zstack.header.errorcode.ErrorCode;
import org.zstack.header.host.HostVO;
import org.zstack.header.host.HostVO_;
import org.zstack.header.tag.SystemTagInventory;
import org.zstack.tag.PatternedSystemTag;
import org.zstack.utils.VersionComparator;

import java.util.*;
import java.util.function.Function;

import static org.zstack.core.Platform.operr;
import static org.zstack.kvm.KVMSystemTags.HVM_CPU_FLAG_TOKEN;
import static org.zstack.kvm.KVMSystemTags.KVM_EPT_TOKEN;
import static org.zstack.kvm.KVMSystemTags.KVM_NESTED_TOKEN;
import static org.zstack.utils.clouderrorcode.CloudOperationsErrorCode.ORG_ZSTACK_KVM_10063;

public final class KvmMigrationCompatibility {
    private KvmMigrationCompatibility() {
    }

    public static boolean isEnabled() {
        return KVMGlobalConfig.CHECK_MIGRATION_RUNTIME_COMPATIBILITY.value(Boolean.class);
    }

    public enum KVMPropertyName {
        EPT("ept", uuid -> KVMSystemTags.EPT_CPU_FLAG.getTokenByResourceUuid(uuid, KVMSystemTags.EPT_CPU_FLAG_TOKEN)),
        LIBVIRT_VERSION("libvirt version", uuid -> KVMSystemTags.LIBVIRT_VERSION.getTokenByResourceUuid(
                uuid, KVMSystemTags.LIBVIRT_VERSION_TOKEN)),
        QEMU_IMG_VERSION("qemu version", uuid -> KVMSystemTags.QEMU_IMG_VERSION.getTokenByResourceUuid(
                uuid, KVMSystemTags.QEMU_IMG_VERSION_TOKEN)),
        CPU_MODEL_NAME("cpu mode name", uuid -> KVMSystemTags.CPU_MODEL_NAME.getTokenByResourceUuid(
                uuid, KVMSystemTags.CPU_MODEL_NAME_TOKEN));

        private final String name;
        private final Function<String, String> read;

        KVMPropertyName(String name, Function<String, String> read) {
            this.name = name;
            this.read = read;
        }
    }

    private static boolean checkCpuModel(String hostUuid) {
        String clusterUuid = Q.New(HostVO.class).select(HostVO_.clusterUuid).eq(HostVO_.uuid, hostUuid).findValue();
        if (KVMSystemTags.CHECK_CLUSTER_CPU_MODEL.hasTag(clusterUuid)) {
            return Boolean.parseBoolean(KVMSystemTags.CHECK_CLUSTER_CPU_MODEL.getTokenByResourceUuid(
                    clusterUuid, KVMSystemTags.CHECK_CLUSTER_CPU_MODEL_TOKEN));
        }

        return KVMGlobalConfig.CHECK_HOST_CPU_MODEL_NAME.value(Boolean.class);
    }

    public static Map<KVMPropertyName, String> getPropertyMapOfHost(String hostUuid) {
        Set<KVMPropertyName> properties = EnumSet.allOf(KVMPropertyName.class);
        if (!checkCpuModel(hostUuid)) {
            properties.remove(KVMPropertyName.CPU_MODEL_NAME);
        }
        return getPropertyMapOfHost(hostUuid, properties);
    }

    public static Map<KVMPropertyName, String> getPropertyMapOfHost(String hostUuid, Set<KVMPropertyName> properties) {
        Map<KVMPropertyName, String> values = new EnumMap<>(KVMPropertyName.class);
        properties.forEach(property -> values.put(property, property.read.apply(hostUuid)));
        return values;
    }

    static String getCpuVendorMismatchError(String srcHostUuid, String dstHostUuid) {
        String srcFlag = KVMSystemTags.HVM_CPU_FLAG.getTokenByResourceUuid(srcHostUuid, HVM_CPU_FLAG_TOKEN);
        String dstFlag = KVMSystemTags.HVM_CPU_FLAG.getTokenByResourceUuid(dstHostUuid, HVM_CPU_FLAG_TOKEN);
        // AMD and Hygon both use SVM. Unknown flags retain the existing checks.
        if (!("vmx".equals(srcFlag) && "svm".equals(dstFlag))
                && !("svm".equals(srcFlag) && "vmx".equals(dstFlag))) {
            return null;
        }

        return String.format("cannot live migrate between Intel (VMX) and AMD/Hygon (SVM) hosts: "
                        + "source host[uuid:%s, CPU virtualization:%s], "
                        + "destination host[uuid:%s, CPU virtualization:%s]; "
                        + "use cold migration instead",
                srcHostUuid, srcFlag, dstHostUuid, dstFlag);
    }

    public static String getStorageMigrationMismatchError(String srcHostUuid, String dstHostUuid) {
        String vendorError = getCpuVendorMismatchError(srcHostUuid, dstHostUuid);
        if (vendorError != null) {
            return vendorError;
        }

        return getPropertyMismatchError(getPropertyMapOfHost(srcHostUuid), dstHostUuid, true);
    }

    static String getPropertyMismatchError(Map<KVMPropertyName, String> source, String dstHostUuid,
                                           boolean storageMigration) {
        Map<KVMPropertyName, String> target = getPropertyMapOfHost(dstHostUuid, source.keySet());
        List<String> errors = new ArrayList<>();
        source.forEach((property, src) -> {
            String dst = target.get(property);
            if (Objects.equals(src, dst) || (storageMigration && allowsVersionChange(property, src, dst))) {
                return;
            }

            String name = property.name;
            errors.add(String.format("kvm host %s not match, src host[%s: %s], dst host [%s: %s]",
                    name, name, src, name, dst));
        });
        return errors.isEmpty() ? null : String.join(",", errors);
    }

    private static boolean allowsVersionChange(KVMPropertyName property, String src, String dst) {
        if (property == KVMPropertyName.LIBVIRT_VERSION) {
            return true;
        }

        return property == KVMPropertyName.QEMU_IMG_VERSION && src != null && dst != null
                && new VersionComparator(src).compare(dst) <= 0;
    }

    static class ModuleParameters {
        private final String vmUuid;
        private final String source;
        private final Map<String, String> ept;
        private final Map<String, String> nested;
        private final Set<String> legacyHosts;

        ModuleParameters(String vmUuid, String source, List<String> destinations) {
            this.vmUuid = vmUuid;
            this.source = source;
            List<String> hosts = new ArrayList<>();
            hosts.add(source);
            hosts.addAll(destinations);
            ept = read(hosts, KVMSystemTags.KVM_MODULE_EPT, KVM_EPT_TOKEN);
            nested = read(hosts, KVMSystemTags.KVM_MODULE_NESTED, KVM_NESTED_TOKEN);
            legacyHosts = findLegacyHostsWithMissingParameters(hosts);
        }

        private Set<String> findLegacyHostsWithMissingParameters(List<String> hosts) {
            if (!Boolean.TRUE.equals(UpgradeGlobalConfig.GRAYSCALE_UPGRADE.value(Boolean.class))) {
                return Collections.emptySet();
            }

            List<String> missing = new ArrayList<>();
            for (String host : hosts) {
                if (ept.get(host) == null || nested.get(host) == null) {
                    missing.add(host);
                }
            }
            if (missing.isEmpty()) {
                return Collections.emptySet();
            }

            Set<String> legacy = new HashSet<>();
            List<AgentVersionVO> agents = Q.New(AgentVersionVO.class).in(AgentVersionVO_.uuid, missing).list();
            for (AgentVersionVO agent : agents) {
                String version = agent.getCurrentVersion();
                if (version != null && version.matches("\\d+(?:\\.\\d+)*")
                        && new VersionComparator(version).lessThan(KVMConstant.MIN_KVM_MODULE_PARAMETERS_AGENT_VERSION)) {
                    legacy.add(agent.getUuid());
                }
            }
            return legacy;
        }

        private static Map<String, String> read(List<String> hosts, PatternedSystemTag tag, String name) {
            Map<String, String> values = new HashMap<>();
            for (SystemTagInventory inv : tag.getTagInventories(hosts)) {
                if (inv.isInherent()) {
                    values.put(inv.getResourceUuid(), tag.getTokenByTag(inv.getTag(), name));
                }
            }
            return values;
        }

        ErrorCode check(String destination) {
            if (source.equals(destination)) {
                return null;
            }

            ErrorCode error = compare(destination, ept, KVM_EPT_TOKEN);
            return error != null ? error : compare(destination, nested, KVM_NESTED_TOKEN);
        }

        private ErrorCode compare(String destination, Map<String, String> values, String name) {
            String src = values.get(source);
            String dst = values.get(destination);
            if (src == null || dst == null) {
                for (String host : Arrays.asList(source, destination)) {
                    if (values.get(host) == null && !legacyHosts.contains(host)) {
                        return operr(ORG_ZSTACK_KVM_10063, "cannot live migrate vm[uuid:%s]: KVM module parameter[%s] " +
                                "is unavailable on host[uuid:%s]; reconnect the host to refresh its facts", vmUuid, name, host);
                    }
                }
                return null;
            }
            if (!src.equals(dst)) {
                return operr(ORG_ZSTACK_KVM_10063, "cannot live migrate vm[uuid:%s]: KVM module parameter[%s] differs " +
                        "between source host[uuid:%s, value:%s] and destination host[uuid:%s, value:%s]",
                        vmUuid, name, source, src, destination, dst);
            }
            return null;
        }
    }
}
