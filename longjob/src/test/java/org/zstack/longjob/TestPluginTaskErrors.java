package org.zstack.longjob;

import org.apache.commons.io.FileUtils;
import org.junit.Before;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;
import org.zstack.core.errorcode.GlobalErrorCodeI18nServiceImpl;
import org.zstack.core.plugin.LoadedFeaturePlugin;
import org.zstack.header.errorcode.ErrorCode;
import org.zstack.header.errorcode.ErrorCodeList;
import org.zstack.header.errorcode.JobResultError;
import org.zstack.header.longjob.LongJobErrors;
import org.zstack.header.longjob.LongJobState;
import org.zstack.header.longjob.LongJobVO;
import org.zstack.utils.gson.JSONObjectUtil;

import java.io.File;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.Map;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNull;

/** What a failed task keeps of an error that a feature plugin wrote. */
public class TestPluginTaskErrors {
    private static final String CODE = "ORG_ZSTACK_PLUGIN_P_10001";

    @Rule
    public final TemporaryFolder folder = new TemporaryFolder();
    private final GlobalErrorCodeI18nServiceImpl i18n = new GlobalErrorCodeI18nServiceImpl();
    private final LongJobVO job = new LongJobVO();

    @Before
    public void aRunningTaskAndAPluginWithTexts() throws Exception {
        job.setState(LongJobState.Running);
        Map<String, File> files = new HashMap<>();
        for (String[] text : new String[][]{{"en_US", "host %1$s allows at most %2$s vCPUs"}, {"zh_CN", "物理机 %1$s 最多可分配 %2$s 个 vCPU"}}) {
            String name = "global-error-" + text[0] + ".p.json";
            File file = folder.newFile(name);
            FileUtils.writeStringToFile(file, JSONObjectUtil.toJsonString(Collections.singletonMap(CODE, text[1])), "UTF-8");
            files.put("i18n/globalErrorCodeMapping/" + name, file);
        }
        i18n.featurePluginLoaded(new LoadedFeaturePlugin("p", getClass().getClassLoader(), Collections.emptyList(), files,
                Collections.emptyList(), null));
    }

    private static ErrorCode reason(String host, String vcpus) {
        ErrorCode error = new ErrorCode("SYS.1006", "operation error", "host " + host + " allows at most " + vcpus + " vCPUs");
        error.setGlobalErrorCode(CODE);
        error.setFormatArgs(new String[]{host, vcpus});
        return error;
    }

    // as the filter of the candidate hosts makes it: without a code, the reasons as its causes
    private static ErrorCode noHostLeft() {
        ErrorCodeList error = new ErrorCodeList();
        error.setCode("SYS.1006");
        error.setDetails("feature plugin[p] failed in HostCandidateFilter: left no host: h0: no baseline; h1: ...; h2: ...");
        error.setCauses(Arrays.asList(new ErrorCode("SYS.1006", "operation error", "no baseline"), reason("h1", "4"), reason("h2", "8")));
        return error;
    }

    private void assertKept(String cn, String en, String detail, ErrorCode error) {
        JobResultError result = JSONObjectUtil.toObject(LongJobUtils.failureResult(job, error, i18n), JobResultError.class);
        assertEquals(cn, result.getMessage().getMessage_cn());
        assertEquals(en, result.getMessage().getMessage_en());
        assertEquals(detail, result.getDetail());
        assertEquals(JobResultError.valueOf(error).getCause(), result.getCause());
    }

    @Test
    public void thePluginsTextIsKeptInBothLanguages() {
        assertKept("物理机 h1 最多可分配 4 个 vCPU", "host h1 allows at most 4 vCPUs", "host h1 allows at most 4 vCPUs", reason("h1", "4"));
    }

    @Test
    public void ofSeveralReasonsTheFirstWithATextIsKept() {
        ErrorCode error = noHostLeft();
        assertKept("物理机 h1 最多可分配 4 个 vCPU", "host h1 allows at most 4 vCPUs", error.getDetails(), error);
    }

    @Test
    public void theTextIsFoundBelowAnErrorOfThePlatform() {
        ErrorCode error = new ErrorCode("SYS.1006", "operation error", "No host available for block live migration: " + noHostLeft().getDetails());
        error.setGlobalErrorCode("ORG_ZSTACK_STORAGE_MIGRATION_10036");
        error.setCause(noHostLeft());
        assertKept("物理机 h1 最多可分配 4 个 vCPU", "host h1 allows at most 4 vCPUs", error.getDetails(), error);
    }

    @Test
    public void anErrorOfThePlatformAloneIsKeptAsBefore() {
        ErrorCode error = new ErrorCode("SYS.1006", "operation error", "no host");
        error.setGlobalErrorCode("ORG_ZSTACK_COMPUTE_ALLOCATOR_10001");
        error.setCause(new ErrorCode("SYS.1006", "operation error", "no memory"));
        assertEquals(ErrorCode.getJobResult(error), LongJobUtils.failureResult(job, error, i18n));
        assertNull(LongJobUtils.failureResult(job, null, i18n));
    }

    @Test
    public void aCancelledTaskSaysThatItWasCancelled() {
        ErrorCode error = new ErrorCode(LongJobErrors.CANCELED.toString(), "canceled", "long job[uuid:j] has been canceled");
        error.setCause(reason("h1", "4"));
        job.setState(LongJobState.Canceled);
        assertEquals(ErrorCode.getJobResult(error), LongJobUtils.failureResult(job, error, i18n));
    }
}
