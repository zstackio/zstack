package org.zstack.kvm.memory;

import org.zstack.header.errorcode.ErrorCode;
import org.zstack.header.errorcode.OperationFailureException;

/** A memory business rejection; a @MessageSafe handler replies its ErrorCode, built by MemoryErrors.error. */
public class MemoryOperationException extends OperationFailureException {
    public MemoryOperationException(ErrorCode errorCode) {
        super(errorCode);
    }

    public String getCode() { return getErrorCode().getCode(); }
}
