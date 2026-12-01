package org.zstack.kvm;

import org.zstack.core.Platform;
import org.zstack.core.db.Q;
import org.zstack.header.allocator.HostAllocatorFilterExtensionPoint;
import org.zstack.header.allocator.HostAllocatorSpec;
import org.zstack.header.errorcode.OperationFailureException;
import org.zstack.header.host.HostVO;
import org.zstack.header.host.HostVO_;
import org.zstack.header.vm.VmInstanceConstant.VmOperation;
import org.zstack.header.vm.VmInstanceState;
import org.zstack.utils.Utils;
import org.zstack.utils.logging.CLogger;

import java.util.*;
import java.util.stream.Collectors;

import static org.zstack.utils.clouderrorcode.CloudOperationsErrorCode.ORG_ZSTACK_COMPUTE_ALLOCATOR_10037;

public class KVMHostAllocatorFilterExtensionPoint implements HostAllocatorFilterExtensionPoint {
    private CLogger logger = Utils.getLogger(KVMHostAllocatorFilterExtensionPoint.class);

    private static Map<KVMPropertyName, KVMPropertyChecker> propertyCheckerMap = new HashMap<>();

    public enum KVMPropertyName {
        EPT("ept"),
        LIBVIRT_VERSION("libvirt version"),
        QEMU_IMG_VERSION("qemu version"),
        CPU_MODEL_NAME("cpu mode name");

        String name;

        KVMPropertyName(String name) {
            this.name = name;
        }

        public String getName() {
            return name;
        }

        public void setName(String name) {
            this.name = name;
        }
    }

    /**
     * interface for kvm property check
     */
    interface KVMPropertyChecker {
        /**
         * String value of KVMPropertyName matched property
         * currently only system tag offers properties
         * @param hostUuid host uuid need get property of
         * @return currently only system used to record
         * change the return type if needed
         */
        String getKVMHostProperty(String hostUuid);

        /**
         * return a defined value from KVMPropertyName
         * @return value from KVMPropertyName
         */
        KVMPropertyName getPropertyName();

        /**
         * used for condition check because some property
         * check could be controlled by cluster or global config in order
         * to not break the default usage
         * @return need check this property return true else false
         */
        default boolean needCheck(String hostUuid) {
            return true;
        }
    }

    static class QemuImgVersionChecker implements KVMPropertyChecker {
        @Override
        public String getKVMHostProperty(String hostUuid) {
            return KVMSystemTags.QEMU_IMG_VERSION.getTokenByResourceUuid(hostUuid, KVMSystemTags.QEMU_IMG_VERSION_TOKEN);
        }

        @Override
        public KVMPropertyName getPropertyName() {
            return KVMPropertyName.QEMU_IMG_VERSION;
        }
    }

    static class LibvirtVersionChecker implements KVMPropertyChecker {
        @Override
        public String getKVMHostProperty(String hostUuid) {
            return KVMSystemTags.LIBVIRT_VERSION.getTokenByResourceUuid(hostUuid, KVMSystemTags.LIBVIRT_VERSION_TOKEN);
        }

        @Override
        public KVMPropertyName getPropertyName() {
            return KVMPropertyName.LIBVIRT_VERSION;
        }
    }

    static class CPUModelChecker implements KVMPropertyChecker {
        @Override
        public String getKVMHostProperty(String hostUuid) {
            return KVMSystemTags.CPU_MODEL_NAME.getTokenByResourceUuid(hostUuid, KVMSystemTags.CPU_MODEL_NAME_TOKEN);
        }

        @Override
        public KVMPropertyName getPropertyName() {
            return KVMPropertyName.CPU_MODEL_NAME;
        }

        @Override
        public boolean needCheck(String hostUuid) {
            String clusterUuid = Q.New(HostVO.class).select(HostVO_.clusterUuid)
                    .eq(HostVO_.uuid, hostUuid).findValue();
            if (KVMSystemTags.CHECK_CLUSTER_CPU_MODEL.hasTag(clusterUuid)) {
                return Boolean.parseBoolean(KVMSystemTags.CHECK_CLUSTER_CPU_MODEL.getTokenByResourceUuid(
                        clusterUuid, KVMSystemTags.CHECK_CLUSTER_CPU_MODEL_TOKEN));
            }

            return KVMGlobalConfig.CHECK_HOST_CPU_MODEL_NAME.value(Boolean.class);
        }
    }

    static class HostEPTChecker implements KVMPropertyChecker {
        @Override
        public String getKVMHostProperty(String hostUuid) {
            return KVMSystemTags.EPT_CPU_FLAG.getTokenByResourceUuid(hostUuid, KVMSystemTags.EPT_CPU_FLAG_TOKEN);
        }

        @Override
        public KVMPropertyName getPropertyName() {
            return KVMPropertyName.EPT;
        }
    }

    static {
        List<KVMPropertyChecker> checkers = new ArrayList<>();
        checkers.add(new QemuImgVersionChecker());
        checkers.add(new LibvirtVersionChecker());
        checkers.add(new CPUModelChecker());
        checkers.add(new HostEPTChecker());
        checkers.forEach(checker -> propertyCheckerMap.put(checker.getPropertyName(), checker));
    }

    public static Map<KVMPropertyName, String> getPropertyMapOfHost(String hostUuid) {
        Map<KVMPropertyName, String> hostPropertyMap = new HashMap<>();
        propertyCheckerMap.forEach((key, checker) -> {
            if (!checker.needCheck(hostUuid)) {
                return;
            }

            hostPropertyMap.put(key, checker.getKVMHostProperty(hostUuid));
        });
        return hostPropertyMap;
    }

    // Compare the same properties on both hosts, using the source host's check policy.
    public static Map<KVMPropertyName, String> getPropertyMapOfHost(String hostUuid, Set<KVMPropertyName> propertyNames) {
        Map<KVMPropertyName, String> hostPropertyMap = new HashMap<>();
        propertyNames.forEach(name -> hostPropertyMap.put(name, propertyCheckerMap.get(name).getKVMHostProperty(hostUuid)));
        return hostPropertyMap;
    }

    public static String getCpuVendorMismatchError(String srcHostUuid, String dstHostUuid) {
        String srcFlag = KVMSystemTags.HVM_CPU_FLAG.getTokenByResourceUuid(srcHostUuid, KVMSystemTags.HVM_CPU_FLAG_TOKEN);
        String dstFlag = KVMSystemTags.HVM_CPU_FLAG.getTokenByResourceUuid(dstHostUuid, KVMSystemTags.HVM_CPU_FLAG_TOKEN);
        // AMD and Hygon both use SVM. Unknown flags retain the existing checks.
        if (!("vmx".equals(srcFlag) && "svm".equals(dstFlag))
                && !("svm".equals(srcFlag) && "vmx".equals(dstFlag))) {
            return null;
        }

        return String.format("cannot live migrate between Intel (VMX) and AMD/Hygon (SVM) hosts: "
                        + "source host[uuid:%s, CPU virtualization:%s], destination host[uuid:%s, CPU virtualization:%s]; "
                        + "use cold migration instead",
                srcHostUuid, srcFlag, dstHostUuid, dstFlag);
    }

    private boolean allPropertiesMatched(Map<KVMPropertyName, String> srcHostProperties, Map<KVMPropertyName, String> dstHostProperties) {
        if (srcHostProperties == null || srcHostProperties.isEmpty()) {
            return true;
        }

        // find not empty property and compare with dest host
        List<Map.Entry<KVMPropertyName, String>> mismatchPropertyList = srcHostProperties.entrySet()
                .stream()
                .filter(entry -> !Objects.equals(entry.getValue(), dstHostProperties.get(entry.getKey())))
                .collect(Collectors.toList());

        if (mismatchPropertyList.isEmpty()) {
            return true;
        }

        // add debug for mismatch properties
        mismatchPropertyList.forEach(entry -> logger.debug(String.format("kvm host %s not match, src host[%s: %s], dst host [%s: %s]",
                entry.getKey().getName(),
                entry.getKey().getName(), entry.getValue(),
                entry.getKey().getName(), dstHostProperties.get(entry.getKey()))));

        return false;
    }

    @Override
    public List<HostVO> filterHostCandidates(List<HostVO> candidates, HostAllocatorSpec spec) {
        if (!KVMGlobalConfig.CHECK_MIGRATION_RUNTIME_COMPATIBILITY.value(Boolean.class)) {
            return candidates;
        }

        if (spec.getHypervisorType() == null || !spec.getHypervisorType().equals(KVMConstant.KVM_HYPERVISOR_TYPE)) {
            return candidates;
        }

        if (!VmOperation.Migrate.toString().equals(spec.getVmOperation()) && !VmOperation.MigrateVolume.toString().equals(spec.getVmOperation())) {
            return candidates;
        }

        if (VmInstanceState.Stopped.toString().equals(spec.getVmInstance().getState())) {
            return candidates;
        }

        // note: for control plane use KVMPropertyName to define kvm host related property related to
        // live migration
        // vm can only live migrate to host that have the same version of qemu/libvirt, the
        // same cpu model name and same ept state
        List<HostVO> result = new ArrayList<>();
        String srcHostUuid = spec.getVmInstance().getHostUuid();
        // nothing to check
        Map<KVMPropertyName, String> srcHostPropertyMap = getPropertyMapOfHost(srcHostUuid);
        int cpuVendorRejectedHosts = 0;
        String cpuVendorError = null;
        for (HostVO host : candidates) {
            String mismatch = getCpuVendorMismatchError(srcHostUuid, host.getUuid());
            if (mismatch != null) {
                cpuVendorRejectedHosts++;
                cpuVendorError = mismatch;
                logger.debug(mismatch);
                continue;
            }

            Map<KVMPropertyName, String> candidateHostPropertyMap = getPropertyMapOfHost(host.getUuid(), srcHostPropertyMap.keySet());
            if (allPropertiesMatched(srcHostPropertyMap, candidateHostPropertyMap)) {
                result.add(host);
            } else {
                logger.debug(String.format("cannot migrate vm[uuid:%s] to host[uuid:%s] because kvm properties mismatch detected",
                        spec.getVmInstance().getUuid(), host.getUuid()));
            }
        }

        if (cpuVendorError != null && cpuVendorRejectedHosts == candidates.size()) {
            throw new OperationFailureException(Platform.operr(ORG_ZSTACK_COMPUTE_ALLOCATOR_10037,
                    "after filtering, HostAllocatorFilterExtensionPoint[%s] returns zero candidate host, it means: %s",
                    getClass().getSimpleName(), cpuVendorError));
        }

        return result;
    }

    @Override
    public String filterErrorReason() {
        return Platform.i18n("cannot adapt version for the bellow rpm: libvirt / qemu / cpumodel");
    }
}
