package org.zstack.header.apimediator;

import org.zstack.header.errorcode.ErrorCode;
import org.zstack.header.message.APIMessage;

public interface ApiMessageInterceptionFailureExtensionPoint {
    // Observe a rejected request without changing its error; startTime is the interceptor chain start.
    void afterApiMessageInterceptionFailure(APIMessage msg, ApiMessageInterceptor interceptor,
                                           ErrorCode error, long startTime);
}
