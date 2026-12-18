package org.zstack.header.storage.snapshot;

import org.zstack.header.errorcode.ErrorCode;
import org.zstack.header.message.MessageReply;

import java.util.List;

/**
 * Create by weiwang at 2018/6/12
 */
public class TakeVolumesSnapshotOnKvmReply extends MessageReply {
    private List<TakeSnapshotsOnKvmResultStruct> snapshotsResults;
    private String hostBackupTempResourceUuid;
    private ErrorCode hostBackupError;

    public ErrorCode getHostBackupError() {
        return hostBackupError;
    }

    public void setHostBackupError(ErrorCode hostBackupError) {
        this.hostBackupError = hostBackupError;
    }

    public List<TakeSnapshotsOnKvmResultStruct> getSnapshotsResults() {
        return snapshotsResults;
    }

    public void setSnapshotsResults(List<TakeSnapshotsOnKvmResultStruct> snapshotsResults) {
        this.snapshotsResults = snapshotsResults;
    }

    public String getHostBackupTempResourceUuid() {
        return hostBackupTempResourceUuid;
    }

    public void setHostBackupTempResourceUuid(String hostBackupTempResourceUuid) {
        this.hostBackupTempResourceUuid = hostBackupTempResourceUuid;
    }
}
