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
import featureplugin.TestContractVersion
import featureplugin.TestPageOrder
import featureplugin.TestPluginInventories
import org.zstack.compute.allocator.TestHostCandidateFilterAdapter
import org.zstack.compute.host.TestHostSystemTags
import org.zstack.compute.vm.TestSensitivePluginTags
import org.zstack.compute.vm.TestUniqueVmNameGuard
import org.zstack.compute.vm.TestVmMigrationCheckAdapter
import org.zstack.core.cloudbus.TestResourceDestinationMaker
import org.zstack.core.config.TestDeclaredValues
import org.zstack.core.config.TestEntityRegistration
import org.zstack.core.config.TestGlobalConfigFacadeImpl
import org.zstack.core.config.TestGlobalConfigValueType
import org.zstack.core.config.TestSecretPluginSettings
import org.zstack.core.db.TestEncryptedResourceEntities
import org.zstack.core.db.TestPluginOwnerQuery
import org.zstack.core.encrypt.TestEncryptedPluginFields
import org.zstack.core.encrypt.TestPlatformEncryptionQuery
import org.zstack.core.log.TestMarkedAgentReplies
import org.zstack.core.plugin.TestDeclaredDefaults
import org.zstack.core.plugin.TestFeaturePluginCoordinator
import org.zstack.core.plugin.TestFeaturePluginDriverRemoval
import org.zstack.core.plugin.TestFeaturePluginHookCalls
import org.zstack.core.plugin.TestFeaturePluginUnloadOrder
import org.zstack.core.plugin.TestFeaturePlugins
import org.zstack.core.plugin.TestMessageDoneNotifier
import org.zstack.core.plugin.TestPluginErrorTexts
import org.zstack.core.plugin.TestRouterPluginSnapshot
import org.zstack.core.rest.TestPluginSyncHttpCallHandlers
import org.zstack.core.upgrade.TestUpgradeCheckerOfPlugins
import org.zstack.identity.TestPluginResourceQuotas
import org.zstack.kvm.TestKvmAgentCommandPayloadAdapter
import org.zstack.kvm.TestKvmAgentRestartRetry
import org.zstack.kvm.TestKvmCleanTrafficIps
import org.zstack.kvm.TestKvmFeaturePluginAgentDeployer
import org.zstack.kvm.TestKvmFeaturePluginMarks
import org.zstack.kvm.TestKvmFeaturePluginPush
import org.zstack.kvm.TestKvmHostCommandLog
import org.zstack.kvm.TestKvmHostConnectHookAdapter
import org.zstack.kvm.TestMarkedHostCallReplies
import org.zstack.longjob.TestPluginTaskErrors
import org.zstack.network.service.virtualrouter.RouterPluginDeploymentTest
import org.zstack.network.service.virtualrouter.TestRouterConnectHookAdapter
import org.zstack.network.service.virtualrouter.TestRouterPluginChannel
import org.zstack.network.service.virtualrouter.TestRouterPluginServices
import org.zstack.network.service.virtualrouter.TestRouterPluginTrustBundle
import org.zstack.portal.apimediator.TestGlobalInterceptorsOfPlugins
import org.zstack.resourceconfig.TestPluginResourceConfigs
import org.zstack.resourceconfig.TestSecretPluginResourceSettings
import org.zstack.rest.MysqlAsyncRestStoreTest
import org.zstack.rest.TestInventoryErrorLocalization
import org.zstack.rest.TestPluginPlatformCall
import org.zstack.rest.TestReadOnlyHeader
import org.zstack.rest.TestRequestDataStore
import org.zstack.rest.TestSecretConfigLogMasking
import org.zstack.tag.TestPluginSystemTags
import org.zstack.test.core.identity.TestRoleApiAuditors
import org.zstack.test.core.plugin.TestFeaturePluginApiAuditors
import org.zstack.test.core.plugin.TestFeaturePluginInventory
import org.zstack.test.core.plugin.TestRouterPluginContract
import org.zstack.utils.test.TestFeaturePluginClasses
import org.zstack.utils.test.TestGsonTypeCache
import org.zstack.utils.test.TestJpqlEntityNames

@RunWith(Suite.class)
@Suite.SuiteClasses([
        AnsibleAgentRestartCase.class,
        KvmAgentRestartGlobalConfigCase.class,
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
        MemoryWritebackManagerCallbackTest.class,
        TestHostCandidateFilterAdapter.class,
        TestHostSystemTags.class,
        TestSensitivePluginTags.class,
        TestUniqueVmNameGuard.class,
        TestVmMigrationCheckAdapter.class,
        TestResourceDestinationMaker.class,
        TestDeclaredValues.class,
        TestEntityRegistration.class,
        TestGlobalConfigFacadeImpl.class,
        TestGlobalConfigValueType.class,
        TestSecretPluginSettings.class,
        TestEncryptedResourceEntities.class,
        TestPluginOwnerQuery.class,
        TestEncryptedPluginFields.class,
        TestPlatformEncryptionQuery.class,
        TestMarkedAgentReplies.class,
        TestDeclaredDefaults.class,
        TestFeaturePluginCoordinator.class,
        TestFeaturePluginDriverRemoval.class,
        TestFeaturePluginHookCalls.class,
        TestFeaturePluginUnloadOrder.class,
        TestFeaturePlugins.class,
        TestMessageDoneNotifier.class,
        TestPluginErrorTexts.class,
        TestRouterPluginSnapshot.class,
        TestPluginSyncHttpCallHandlers.class,
        TestUpgradeCheckerOfPlugins.class,
        TestPluginResourceQuotas.class,
        TestKvmAgentCommandPayloadAdapter.class,
        TestKvmAgentRestartRetry.class,
        TestKvmCleanTrafficIps.class,
        TestKvmFeaturePluginAgentDeployer.class,
        TestKvmFeaturePluginMarks.class,
        TestKvmFeaturePluginPush.class,
        TestKvmHostCommandLog.class,
        TestKvmHostConnectHookAdapter.class,
        TestMarkedHostCallReplies.class,
        TestPluginTaskErrors.class,
        RouterPluginDeploymentTest.class,
        TestRouterConnectHookAdapter.class,
        TestRouterPluginChannel.class,
        TestRouterPluginServices.class,
        TestRouterPluginTrustBundle.class,
        TestGlobalInterceptorsOfPlugins.class,
        TestPluginResourceConfigs.class,
        TestSecretPluginResourceSettings.class,
        MysqlAsyncRestStoreTest.class,
        TestInventoryErrorLocalization.class,
        TestPluginPlatformCall.class,
        TestReadOnlyHeader.class,
        TestRequestDataStore.class,
        TestSecretConfigLogMasking.class,
        TestPluginSystemTags.class,
        TestRoleApiAuditors.class,
        TestContractVersion.class,
        TestFeaturePluginApiAuditors.class,
        TestFeaturePluginInventory.class,
        TestRouterPluginContract.class,
        TestFeaturePluginClasses.class,
        TestGsonTypeCache.class,
        TestJpqlEntityNames.class,
        TestPageOrder.class,
        TestPluginInventories.class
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
