package org.zstack.rest;

import org.springframework.http.HttpHeaders;
import org.zstack.header.message.APISyncCallMessage;

/**
 * A call marked read (header X-Read-Only: true) runs only a synchronous API: the platform's reads are
 * APISyncCallMessages, answered at once and kept in no record, while an API answered by an event runs as a job.
 */
class ReadOnlyCall {
    static final String REFUSAL = "the API %s is not a read: only a synchronous API is called as a read";

    /**
     * The text refusing a call with these headers to an API of the class, null when the call is not refused.
     */
    static String refusal(HttpHeaders headers, Class<?> apiClass) {
        if (!"true".equalsIgnoreCase(headers.getFirst(RestConstants.HEADER_READ_ONLY))
                || APISyncCallMessage.class.isAssignableFrom(apiClass)) {
            return null;
        }

        return String.format(REFUSAL, apiClass.getSimpleName());
    }
}
