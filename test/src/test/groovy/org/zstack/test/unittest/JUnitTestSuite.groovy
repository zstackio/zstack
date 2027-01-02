package org.zstack.test.unittest

import com.jcraft.jsch.SshExecutionTimeoutCase
import org.junit.runner.JUnitCore
import org.junit.runner.Result
import org.junit.runner.RunWith
import org.junit.runner.notification.Failure
import org.junit.runners.Suite
import org.zstack.configuration.OfferingUserConfigUtils
import org.zstack.core.ansible.AnsibleAgentRestartCase
import org.zstack.storage.ceph.backup.CephUploadCancelRecoveryCase
import org.zstack.test.longjob.LongJobFieldQuerySecurityTest
import org.zstack.test.longjob.TestLongJobInventorySecurity
import org.zstack.test.longjob.TestLongJobAggregateSecurity
import org.zstack.test.core.rest.TestProtectedRestLogging
import org.zstack.test.core.errorcode.TestModelDownloadErrorElaboration
import org.zstack.test.unittest.compute.MigrateVmFinalizeCompletionCase
import org.zstack.test.unittest.compute.VmDataVolumeTemplateQuotaCase
import org.zstack.test.unittest.core.MessageTimeoutContextCase
import org.zstack.test.unittest.kvm.KvmAgentRestartGlobalConfigCase
import org.zstack.test.unittest.kvm.KvmAgentRestartRetryCase
import org.zstack.test.unittest.kvm.KVMHostSshCredentialTimeoutCase
import org.zstack.test.unittest.kvm.KVMHostCpuModelCheckCase
import org.zstack.test.unittest.kvm.HypervisorMetadataTimeoutCase
import org.zstack.test.unittest.rest.TestDocTemplateLocationOverrideCase
import org.zstack.test.unittest.network.sdncontroller.ZnsProxyAnsibleDeployerTest
import org.zstack.test.unittest.network.sdncontroller.ZnsProxyInstallerGroovyTest
import org.zstack.test.unittest.network.sdncontroller.ZnsProxyKvmReconnectExtensionTest
import org.zstack.test.unittest.utils.NetworkUtilsCase
import org.zstack.test.unittest.utils.OfferingUserConfigUtilsCase
import org.zstack.test.unittest.utils.SizeUnitUtilsCase
import org.zstack.test.unittest.utils.ShellTimeoutCase
import org.zstack.test.unittest.utils.SystemTagUtilsCase
import org.zstack.utils.ssh.SshExecutionDeadlineCase
import org.zstack.test.unittest.vfs.VFSMetadataReadWriteTest

import java.util.stream.Collectors

/**
 * Created by lining on 2018/3/18.
 */

import org.zstack.test.unittest.compute.VmAllocationFailureAggregationCase

import org.zstack.test.unittest.image.ImageArchitectureFilterCase
import org.zstack.kvm.memory.MemoryArbiterBoundaryTest
import org.zstack.kvm.memory.MemoryBackendPreparationRulesTest
import org.zstack.kvm.memory.MemoryBatchCursorTest
import org.zstack.kvm.memory.MemoryClusterOperationTest
import org.zstack.kvm.memory.MemoryLifecycleHooksCallbackTest
import org.zstack.kvm.memory.MemoryLifecycleHooksTest
import org.zstack.kvm.memory.MemoryMetricsPresentationTest
import org.zstack.kvm.memory.MemoryObservationRulesTest
import org.zstack.kvm.memory.MemoryOperationExceptionI18nTest
import org.zstack.kvm.memory.MemoryReadApisTest
import org.zstack.kvm.memory.MemoryReadAuthorizationTest
import org.zstack.kvm.memory.MemoryRepositoryRulesTest
import org.zstack.kvm.memory.MemoryResourceCascadeTest
import org.zstack.kvm.memory.MemoryResourceDeletionTest
import org.zstack.kvm.memory.MemoryResultRulesTest
import org.zstack.kvm.memory.MemoryRuntimeSettingsTest
import org.zstack.kvm.memory.MemoryStandardConfigAdapterTest
import org.zstack.kvm.memory.MemorySummaryRulesTest
import org.zstack.kvm.memory.MemoryWritebackBackendInventoryTest
import org.zstack.kvm.memory.MemoryWritebackManagerCallbackTest

@RunWith(Suite.class)
@Suite.SuiteClasses([
        AnsibleAgentRestartCase.class,
        KvmAgentRestartGlobalConfigCase.class,
        KvmAgentRestartRetryCase.class,
        SshExecutionTimeoutCase.class,
        SshExecutionDeadlineCase.class,
        MessageTimeoutContextCase.class,
        KVMHostSshCredentialTimeoutCase.class,
        KVMHostCpuModelCheckCase.class,
        HypervisorMetadataTimeoutCase.class,
        ShellTimeoutCase.class,
        TestDocTemplateLocationOverrideCase.class,
        MigrateVmFinalizeCompletionCase.class,
        VmDataVolumeTemplateQuotaCase.class,
        CephUploadCancelRecoveryCase.class,
        NetworkUtilsCase.class,
        ZnsProxyAnsibleDeployerTest.class,
        ZnsProxyInstallerGroovyTest.class,
        ZnsProxyKvmReconnectExtensionTest.class,
        OfferingUserConfigUtilsCase.class,
        SizeUnitUtilsCase.class,
        SystemTagUtilsCase.class,
        VFSMetadataReadWriteTest.class,
        TestLongJobInventorySecurity.class,
        LongJobFieldQuerySecurityTest.class,
        TestLongJobAggregateSecurity.class,
        TestProtectedRestLogging.class,
        TestModelDownloadErrorElaboration.class,
        ImageArchitectureFilterCase.class,
        VmAllocationFailureAggregationCase.class,
        MemoryArbiterBoundaryTest.class,
        MemoryBackendPreparationRulesTest.class,
        MemoryBatchCursorTest.class,
        MemoryClusterOperationTest.class,
        MemoryLifecycleHooksCallbackTest.class,
        MemoryLifecycleHooksTest.class,
        MemoryMetricsPresentationTest.class,
        MemoryObservationRulesTest.class,
        MemoryOperationExceptionI18nTest.class,
        MemoryReadApisTest.class,
        MemoryReadAuthorizationTest.class,
        MemoryRepositoryRulesTest.class,
        MemoryResourceCascadeTest.class,
        MemoryResourceDeletionTest.class,
        MemoryResultRulesTest.class,
        MemoryRuntimeSettingsTest.class,
        MemoryStandardConfigAdapterTest.class,
        MemorySummaryRulesTest.class,
        MemoryWritebackBackendInventoryTest.class,
        MemoryWritebackManagerCallbackTest.class
    ])
class JUnitTestSuite {

    static void runAllTestCases() {
        Result result = JUnitCore.runClasses(JUnitTestSuite.class)

        List<Failure> failures = result.getFailures()
        if (!failures.isEmpty()) {
            List<String> errors = failures.stream().map{failure -> failure.toString()}.collect(Collectors.toList())
            assert false : "JUnit test fail, " +  errors.toString()
        }
    }
}
