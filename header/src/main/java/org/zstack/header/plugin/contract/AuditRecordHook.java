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

        // Since contract 1.7. Null or empty if the platform does not know the value.
        /** The operator's name. For a failed login it is what was typed, so no such user need exist. */
        public final String operatorName;
        /** Where the platform saw the request come from. A direct API client can state any address. */
        public final String clientIp;
        /** The kind of browser, for example Chrome. */
        public final String clientBrowser;
        /** When the request was made, in milliseconds. createTime is when its row was stored. */
        public final Long startTime;
        public final String resourceName;
        /** Why a login failed. Null for every other request. */
        public final String failureReason;

        // Since contract 1.8.
        /**
         * The way of a login, for example account or ldap. Null for every other request. For a failed login it is
         * what the client sent, so it need not name a way that exists.
         */
        public final String loginType;

        public Record(long id, long createTime, String requestUuid, String apiName, boolean success,
                      String sessionAccountUuid, String operatorUuid, String resourceType, String resourceUuid) {
            this(id, createTime, requestUuid, apiName, success, sessionAccountUuid, operatorUuid, resourceType,
                    resourceUuid, null, null, null, null, null, null);
        }

        /** Since contract 1.7. */
        public Record(long id, long createTime, String requestUuid, String apiName, boolean success,
                      String sessionAccountUuid, String operatorUuid, String resourceType, String resourceUuid,
                      String operatorName, String clientIp, String clientBrowser, Long startTime,
                      String resourceName, String failureReason) {
            this(id, createTime, requestUuid, apiName, success, sessionAccountUuid, operatorUuid, resourceType,
                    resourceUuid, operatorName, clientIp, clientBrowser, startTime, resourceName, failureReason, null);
        }

        /** Since contract 1.8. */
        public Record(long id, long createTime, String requestUuid, String apiName, boolean success,
                      String sessionAccountUuid, String operatorUuid, String resourceType, String resourceUuid,
                      String operatorName, String clientIp, String clientBrowser, Long startTime,
                      String resourceName, String failureReason, String loginType) {
            boolean session = "SessionVO".equals(resourceType);
            this.id = id;
            this.createTime = createTime;
            this.requestUuid = requestUuid;
            this.apiName = apiName;
            this.success = success;
            this.sessionAccountUuid = sessionAccountUuid;
            this.operatorUuid = operatorUuid;
            this.resourceType = resourceType;
            // Login and logout auditors use the bearer token as the SessionVO resource UUID.
            this.resourceUuid = session ? null : resourceUuid;
            this.operatorName = operatorName;
            this.clientIp = clientIp;
            this.clientBrowser = clientBrowser;
            this.startTime = startTime;
            this.resourceName = resourceName;
            // An error text can repeat what the request held. Only a failed login has no session it could name:
            // a failed renewal or logout has one.
            this.failureReason = session && !success && (resourceUuid == null || resourceUuid.isEmpty())
                    ? failureReason : null;
            this.loginType = loginType;
        }
    }
}
