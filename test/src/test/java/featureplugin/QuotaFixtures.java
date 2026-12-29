package featureplugin;

import org.zstack.header.identity.OwnedByAccount;
import org.zstack.header.identity.rbac.RBACDescription;
import org.zstack.header.message.APIMessage;
import org.zstack.header.vo.ResourceVO;

/**
 * A plugin's resource with a quota, for TestPluginResourceQuotas.
 */
public class QuotaFixtures {
    public static class Item extends ResourceVO implements OwnedByAccount {
        private String accountUuid;
        public String getAccountUuid() { return accountUuid; }
        public void setAccountUuid(String uuid) { accountUuid = uuid; }
    }

    public static class CreateItem extends APIMessage {
        public long size;
    }

    public static class ItemRbac implements RBACDescription {
        @Override
        public void permissions() {
            permissionBuilder().name("item-test").adminOnlyAPIs(CreateItem.class).build();
        }

        @Override
        public void contributeToRoles() {
        }

        @Override
        public void roles() {
        }

        @Override
        public void globalReadableResources() {
        }
    }
}
