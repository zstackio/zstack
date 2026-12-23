package org.zstack.rest;

import org.springframework.http.HttpHeaders;
import org.zstack.header.longjob.APISubmitLongJobMsg;

import java.util.Arrays;
import java.util.List;
import java.util.Map;

/**
 * A call that the page of a feature plugin makes to the platform carries the operations its package declares (header
 * X-Plugin-Platform-Apis: class names, separated by commas) and runs only if its API is one of them. For a long job
 * the operation is the one it runs, its jobName, not the API that submits it. The header can only forbid.
 */
class PluginPlatformCall {
    static final String REFUSAL = "the feature plugin does not declare the operation %s of the platform";

    /**
     * The operation of the call that the header does not name, null when the call is not refused.
     */
    static String undeclared(HttpHeaders headers, Class<?> apiClass, Object parameter) {
        String header = headers.getFirst(RestConstants.HEADER_PLUGIN_PLATFORM_APIS);
        if (header == null) {
            return null;
        }

        List<String> declared = Arrays.asList(header.split("\\s*,\\s*"));
        if (apiClass != APISubmitLongJobMsg.class) {
            return declared.contains(apiClass.getName()) ? null : apiClass.getSimpleName();
        }

        Object job = parameter instanceof Map ? ((Map<?, ?>) parameter).get("jobName") : null;
        if (!(job instanceof String) || ((String) job).isEmpty()) {
            return apiClass.getSimpleName();
        }
        return declared.stream().anyMatch(name -> name.substring(name.lastIndexOf('.') + 1).equals(job))
                ? null : (String) job;
    }
}
