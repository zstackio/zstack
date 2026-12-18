package org.zstack.test.unittest.utils

import org.junit.Test
import org.zstack.utils.ShellResult
import org.zstack.utils.ShellUtils
import org.zstack.utils.Utils

import static org.junit.Assert.assertThrows

class ShellTimeoutCase {
    @Test
    void returnsOutputAndExitStatus() {
        ShellResult result = ShellUtils.runAndReturn("printf 'hello'; printf 'failure' >&2; exit 7", false, 5)
        assert result.retCode == 7
        assert result.stdout == "hello\n"
        assert result.stderr == "failure\n"
    }

    @Test
    void rejectsNonPositiveTimeout() {
        for (int timeout : [0, -1]) {
            assertThrows(IllegalArgumentException) {
                ShellUtils.runAndReturn("true", false, timeout)
            }
        }
    }

    @Test(timeout = 10000L)
    void timeoutReportsMaskedCommand() {
        Utils.MaskWords mask = new Utils.MaskWords([secret: "******"])
        try {
            def error = assertThrows(ShellUtils.ShellTimeoutException) {
                ShellUtils.runAndReturn("printf '%s' 'secret'; exec sleep 60", false, 1)
            }
            assert error.message.contains("'******'")
            assert !error.message.contains("secret")
        } finally {
            mask.close()
        }
    }

    @Test(timeout = 10000L)
    void legacyOverloadStillWaitsWithoutOptIn() {
        ShellResult result = ShellUtils.runAndReturn("sleep 1.2; printf 'legacy'", false)
        assert result.retCode == 0
        assert result.stdout == "legacy\n"
    }
}
