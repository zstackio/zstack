package org.zstack.kvm;

import org.zstack.core.Platform;
import org.zstack.header.allocator.HostAllocatorFilterExtensionPoint;
import org.zstack.header.allocator.HostAllocatorSpec;
import org.zstack.header.errorcode.ErrorCode;
import org.zstack.header.errorcode.OperationFailureException;
import org.zstack.header.host.HostVO;
import org.zstack.header.vm.VmInstanceConstant.VmOperation;
import org.zstack.header.vm.VmInstanceState;
import org.zstack.kvm.KvmMigrationCompatibility.KVMPropertyName;
import org.zstack.utils.Utils;
import org.zstack.utils.logging.CLogger;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;

import static org.zstack.utils.clouderrorcode.CloudOperationsErrorCode.ORG_ZSTACK_COMPUTE_ALLOCATOR_10037;

public class KVMHostAllocatorFilterExtensionPoint implements HostAllocatorFilterExtensionPoint {
    private CLogger logger = Utils.getLogger(KVMHostAllocatorFilterExtensionPoint.class);

    @Override
    public List<HostVO> filterHostCandidates(List<HostVO> candidates, HostAllocatorSpec spec) {
        if (!KvmMigrationCompatibility.isEnabled()) {
            return candidates;
        }

        if (spec.getHypervisorType() == null || !spec.getHypervisorType().equals(KVMConstant.KVM_HYPERVISOR_TYPE)) {
            return candidates;
        }

        if (!VmOperation.Migrate.toString().equals(spec.getVmOperation())
                && !VmOperation.MigrateVolume.toString().equals(spec.getVmOperation())) {
            return candidates;
        }

        if (VmInstanceState.Stopped.toString().equals(spec.getVmInstance().getState())) {
            return candidates;
        }

        List<HostVO> result = new ArrayList<>();
        String srcHostUuid = spec.getVmInstance().getHostUuid();
        Map<KVMPropertyName, String> srcProperties = KvmMigrationCompatibility.getPropertyMapOfHost(srcHostUuid);
        int cpuVendorRejectedHosts = 0;
        String cpuVendorError = null;
        for (HostVO host : candidates) {
            String mismatch = KvmMigrationCompatibility.getCpuVendorMismatchError(srcHostUuid, host.getUuid());
            if (mismatch != null) {
                cpuVendorRejectedHosts++;
                cpuVendorError = mismatch;
                logger.debug(mismatch);
                continue;
            }

            String error = KvmMigrationCompatibility.getPropertyMismatchError(srcProperties, host.getUuid(), false);
            if (error == null) {
                result.add(host);
            } else {
                logger.debug(error);
                logger.debug(String.format("cannot migrate vm[uuid:%s] to host[uuid:%s] because kvm properties mismatch detected",
                        spec.getVmInstance().getUuid(), host.getUuid()));
            }
        }

        if (cpuVendorError != null && cpuVendorRejectedHosts == candidates.size()) {
            throw new OperationFailureException(Platform.operr(ORG_ZSTACK_COMPUTE_ALLOCATOR_10037,
                    "after filtering, HostAllocatorFilterExtensionPoint[%s] returns zero candidate host, it means: %s",
                    getClass().getSimpleName(), cpuVendorError));
        }

        if (srcHostUuid == null || result.isEmpty()) {
            return result;
        }
        List<String> destinations = result.stream().map(HostVO::getUuid)
                .filter(uuid -> !srcHostUuid.equals(uuid)).collect(Collectors.toList());
        if (destinations.isEmpty()) {
            return result;
        }

        KvmMigrationCompatibility.ModuleParameters parameters = new KvmMigrationCompatibility.ModuleParameters(
                spec.getVmInstance().getUuid(), srcHostUuid, destinations);
        List<HostVO> compatible = new ArrayList<>();
        ErrorCode moduleError = null;
        for (HostVO host : result) {
            ErrorCode error = parameters.check(host.getUuid());
            if (error == null) {
                compatible.add(host);
            } else {
                moduleError = error;
                logger.debug(error.getDetails());
            }
        }
        if (compatible.isEmpty()) {
            throw new OperationFailureException(moduleError);
        }
        return compatible;
    }

    @Override
    public String filterErrorReason() {
        return Platform.i18n("cannot adapt version for the bellow rpm: libvirt / qemu / cpumodel");
    }
}
