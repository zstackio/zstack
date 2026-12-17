package org.zstack.test.unittest

import org.zstack.test.longjob.TestLongJobInventorySecurity
import org.zstack.test.longjob.TestLongJobFieldQuerySecurity
import org.junit.runner.JUnitCore
import org.junit.runner.Result
import org.junit.runner.RunWith
import org.junit.runner.notification.Failure
import org.junit.runners.Suite
import org.zstack.configuration.OfferingUserConfigUtils
import org.zstack.test.unittest.compute.VmDataVolumeTemplateQuotaCase
import org.zstack.test.unittest.core.DatabaseUpgradeSqlCase
import org.zstack.test.unittest.core.MessageTimeoutContextCase
import org.zstack.test.unittest.kvm.HypervisorMetadataTimeoutCase
import org.zstack.test.unittest.kvm.KVMHostCpuModelCheckCase
import org.zstack.test.unittest.kvm.KVMHostSshCredentialTimeoutCase
import org.zstack.test.unittest.utils.NetworkUtilsCase
import org.zstack.test.unittest.utils.OfferingUserConfigUtilsCase
import org.zstack.test.unittest.utils.ShellTimeoutCase
import org.zstack.test.unittest.utils.SystemTagUtilsCase
import org.zstack.test.unittest.utils.SizeUnitUtilsCase

import java.util.stream.Collectors

/**
 * Created by lining on 2018/3/18.
 */

@RunWith(Suite.class)
@Suite.SuiteClasses([
        MessageTimeoutContextCase.class,
        HypervisorMetadataTimeoutCase.class,
        KVMHostCpuModelCheckCase.class,
        KVMHostSshCredentialTimeoutCase.class,
        ShellTimeoutCase.class,
        DatabaseUpgradeSqlCase.class,
        VmDataVolumeTemplateQuotaCase.class,
        NetworkUtilsCase.class,
        OfferingUserConfigUtilsCase.class,
        SystemTagUtilsCase.class,
        TestLongJobInventorySecurity.class,
        TestLongJobFieldQuerySecurity.class,
        SizeUnitUtilsCase.class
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
