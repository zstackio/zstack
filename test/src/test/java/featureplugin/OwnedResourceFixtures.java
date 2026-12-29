package featureplugin;

import org.zstack.header.identity.OwnedByAccount;
import org.zstack.header.vo.ResourceVO;

/**
 * Plugins' entities with an owner, for TestPluginOwnerQuery.
 */
public class OwnedResourceFixtures {
    public abstract static class OwnedRecordVO implements OwnedByAccount {}

    public static class SecondPluginResourceVO extends ResourceVO implements OwnedByAccount {
        private String accountUuid;
        @Override
        public String getAccountUuid() {
            return accountUuid;
        }
        @Override
        public void setAccountUuid(String accountUuid) {
            this.accountUuid = accountUuid;
        }
    }

    public static class PluginResourceVO extends ResourceVO implements OwnedByAccount {
        private String accountUuid;
        @Override
        public String getAccountUuid() {
            return accountUuid;
        }
        @Override
        public void setAccountUuid(String accountUuid) {
            this.accountUuid = accountUuid;
        }
    }
}
