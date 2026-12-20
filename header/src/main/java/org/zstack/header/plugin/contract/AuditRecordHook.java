package org.zstack.header.plugin.contract;

import org.zstack.header.plugin.sdk.PluginSdk;

/**
 * Notification on the management node that stored a platform audit row. The session account
 * identifies the acting context, not necessarily the resource owner. It is null if unknown.
 * The database id distinguishes records of one request that affected several resources.
 */
@PluginSdk(since = "1.4")
public interface AuditRecordHook {
    void saved(Record record);

    final class Record {
        public final long id;
        public final long createTime;
        public final String requestUuid;
        public final String apiName;
        public final boolean success;
        public final String sessionAccountUuid;
        public final String operatorUuid;
        public final String resourceType;
        public final String resourceUuid;

        public Record(long id, long createTime, String requestUuid, String apiName, boolean success,
                      String sessionAccountUuid, String operatorUuid, String resourceType, String resourceUuid) {
            this.id = id;
            this.createTime = createTime;
            this.requestUuid = requestUuid;
            this.apiName = apiName;
            this.success = success;
            this.sessionAccountUuid = sessionAccountUuid;
            this.operatorUuid = operatorUuid;
            this.resourceType = resourceType;
            // Login and logout auditors use the bearer token as the SessionVO resource UUID.
            this.resourceUuid = "SessionVO".equals(resourceType) ? null : resourceUuid;
        }
    }
}
